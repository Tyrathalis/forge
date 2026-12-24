package forge.ai.anvil;

import java.io.FileOutputStream;
import java.io.FileWriter;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PrintWriter;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import com.github.luben.zstd.ZstdOutputStream;

import forge.LobbyPlayer;
import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.item.PaperCard;

/**
 * The frame writer of the v2 interface, at interface version 7 (Anvil's
 * docs/design/v2-interface.md and anvil/v2/contract/store.schema.json). It
 * writes what those files describe: the asks of a seat the model plays
 * (V2Controller) and of a seat the stock heuristic plays (V2Recorder), the
 * events between them and the marks that close an action or a call. It stands
 * beside Obs, which writes version 3 and is not touched, and it is off unless
 * AnvilRun is given -v2frame.
 *
 * <p>A frame holds no engine object id that counts up over a worker's life
 * (point 9): a game's frame is the same bytes in any two launches of one jar,
 * but for its wall time and the names a launch gives it.
 *
 * <p>One zstd frame a game, JSON lines inside, and a sidecar index, as in
 * version 3. Static and synchronized like Obs: one worker plays one game at a
 * time. Every record is written through {@link #flush()}, which first brings
 * the hidden-card tracker up to the moment and writes the events it held.
 */
public final class V2Frame {
    public static final int SCHEMA_VERSION = 7;
    public static final int INTERFACE_VERSION = 7;
    private static final int ZSTD_LEVEL = 3;
    /** The SHA-256 of Anvil's anvil/v2/contract/callbacks.yaml as this fork was built with it: the wire's hello
     *  carries it, and a server built with another catalogue ends the session (wire.proto, WorkerHello). */
    public static final String CATALOGUE_SHA256 = "dd03eb6dbf85921c215f7ae059ace8d6b1b31aaa74dd15471c997a53462c8212";

    /** The game record's `asks.plain_taps` (point 11): whether a priority ask lists every mana ability, one whose
     *  whole cost is a tap and whose whole effect is mana among them. Off unless -Danvil.v2.plain_taps=true. The
     *  setting is read when a game's frame begins and holds for that game, so that the record is true of every ask
     *  of it; with no frame open it is the property as it stands. */
    public static final String PLAIN_TAPS_PROPERTY = "anvil.v2.plain_taps";
    private static volatile boolean plainTaps;
    private static volatile boolean plainTapsHeld;

    public static boolean plainTaps() {
        return plainTapsHeld ? plainTaps : Boolean.getBoolean(PLAIN_TAPS_PROPERTY);
    }

    /** Who is handed every record of a game's frame as it is written: the wire, which sends a served seat's
     *  server the frame's own bytes (interface, point 1). */
    public interface Tap {
        /** A game's frame begins; its first record is the game's. */
        void start(String gameId);

        /** One record, as written: a JSON line with its line end. */
        void wrote(byte[] line);

        /** The game's frame is closed, its end record written. */
        void end();
    }

    public static volatile Tap tap;

    /** An event held until the tracker has resolved the moves before it. */
    static final class PendingEvent {
        long c;
        long s;
        int turn;
        String phase;
        String kind;
        int act = -1;
        int see = -1;                         // the seats that know it happened; -1: all
        /** String: JSON text. V2Know.Late: a part written when the tracker has
         *  caught up, a card's reference (V2Know.Ref) or an ability's key.
         *  Integer: a card of a showing, or one the fork itself names. */
        final List<Object> f = new ArrayList<>();
    }

    private static final class Action {
        int id;
        int seat;
        int att;
        int ai;
        boolean asked;

        Action copy() {
            Action a = new Action();
            a.id = id;
            a.seat = seat;
            a.att = att;
            a.ai = ai;
            a.asked = asked;
            return a;
        }
    }

    private static FileOutputStream file;
    private static PrintWriter idx;
    private static long fileOffset;
    private static Counting counting;
    private static OutputStream frame;
    private static Game game;
    private static V2Know know;
    private static int gameIdx;
    private static long gameSeed;
    private static long recs;
    private static long rawBytes;
    private static long seq;
    /** The seat of each ask, by its place. */
    private static final List<Integer> SEATS = new ArrayList<>();
    private static long evCount;
    private static int nextAct;
    /** The next invocation of a seat's callback (interface version 5, point 1). */
    private static int nextCall;
    /** The seat that plays first, once the engine has settled it; -1 before. */
    private static int first;
    private static boolean[] knowsList;
    private static int[] attempts;
    private static final ArrayDeque<Action> actions = new ArrayDeque<>();
    private static final Map<String, Integer> counts = new TreeMap<>();
    private static final Set<String> abilSeen = new HashSet<>();
    private static final List<String> pendingAbil = new ArrayList<>();
    private static int nAsks, nForced, nSkipped;
    private static String loopCb;
    private static int loopStreak;
    /** Set when the game is void: the frame ends on the ask it was lost in, and nothing but the end is written
     *  after it (contracts 2.2.9). The events written before it are counted apart from those raised after. */
    private static boolean shut;
    private static boolean closing;
    private static long evWritten;

    /** The frame is silent for a time: a road of the heuristic's that is run beside the one the frame holds
     *  ({@link V2Replay}). Nothing is written, counted or tracked, and a recorded seat asks nothing. */
    private static boolean muted;
    /** While a replay writes, its records are held here and not in the frame. */
    private static List<byte[]> held;

    private V2Frame() {
    }

    // ------------------------------------------------------------------
    // the recorded seat's replay (interface version 7, points 5 to 7; V2Replay)

    /** Everything of the writer that a record moves. */
    static final class State {
        private long seq, evCount, evWritten;
        private int nextAct, nextCall, nAsks, nForced, nSkipped, loopStreak;
        private String loopCb;
        private boolean shut;
        private int[] attempts;
        private Map<String, Integer> counts;
        private Set<String> abilSeen;
        private List<String> pendingAbil;
        private List<Action> actions;
        private V2Know.Saved know;
    }

    /** The records of a replay, taken out of the frame, and the writer as they leave it. */
    static final class Held {
        private List<byte[]> lines;
        private State after;
        private long asks;

        /** How many asks it holds. */
        long asks() {
            return asks;
        }
    }

    private static State state() {
        flush();
        State st = new State();
        st.know = know.save();
        if (st.know == null) {
            return null;
        }
        st.seq = seq;
        st.evCount = evCount;
        st.evWritten = evWritten;
        st.nextAct = nextAct;
        st.nextCall = nextCall;
        st.nAsks = nAsks;
        st.nForced = nForced;
        st.nSkipped = nSkipped;
        st.loopCb = loopCb;
        st.loopStreak = loopStreak;
        st.shut = shut;
        st.attempts = attempts.clone();
        st.counts = new TreeMap<>(counts);
        st.abilSeen = new HashSet<>(abilSeen);
        st.pendingAbil = new ArrayList<>(pendingAbil);
        st.actions = new ArrayList<>();
        for (Action a : actions) {
            st.actions.add(a.copy());
        }
        return st;
    }

    private static void put(State st) {
        seq = st.seq;
        evCount = st.evCount;
        evWritten = st.evWritten;
        nextAct = st.nextAct;
        nextCall = st.nextCall;
        nAsks = st.nAsks;
        nForced = st.nForced;
        nSkipped = st.nSkipped;
        loopCb = st.loopCb;
        loopStreak = st.loopStreak;
        shut = st.shut;
        attempts = st.attempts.clone();
        counts.clear();
        counts.putAll(st.counts);
        abilSeen.clear();
        abilSeen.addAll(st.abilSeen);
        pendingAbil.clear();
        pendingAbil.addAll(st.pendingAbil);
        actions.clear();
        for (Action a : st.actions) {
            actions.addLast(a.copy());
        }
        know.restore(st.know);
    }

    static synchronized void mute(Game g, boolean on) {
        if (frame != null && g == game) {
            muted = on;
        }
    }

    /** From here the frame's records are a replay's, held apart. Null: the writer could not be saved, and nothing
     *  is held. */
    static synchronized State begin(Game g) {
        if (!on(g) || held != null || shut) {
            return null;
        }
        State before = state();
        if (before != null) {
            held = new ArrayList<>();
        }
        return before;
    }

    /** The replay is over and the game stands as it left it: its records are taken out, and the writer is as it was
     *  at {@link #begin}. The caller puts the game back. */
    static synchronized Held take(Game g, State before) {
        Held h = new Held();
        h.after = state();          // it writes the events the replay left, among the held records
        h.lines = held;
        h.asks = seq - before.seq;
        held = null;
        put(before);
        return h.after == null ? null : h;
    }

    /** The records of a replay are the frame's: written, and the writer goes on from where they end. The game has
     *  come to the same place by the heuristic's own road. */
    static synchronized void commit(Game g, Held h) {
        if (!on(g)) {
            return;
        }
        for (byte[] line : h.lines) {
            write(line);
        }
        put(h.after);
    }

    /**
     * How the replay of an action or a declaration of a recorded seat ended (interface version 7, points 5 to 7):
     * `from` is the place of its first ask (a priority ask, for an action), and every ask of the seat from there to
     * this mark is its asks. `why` null: `replay`, the two roads ended alike, and the asks are the served seat's.
     * Else `replay_failed`, and none of them is a label.
     */
    static synchronized void replayed(Game g, Player p, long opened, String why) {
        if (!on(g) || shut || opened < 0) {
            return;
        }
        // the other seat may have been asked first, in a play an effect made; a play the seat was not asked in has
        // no mark
        final int seat = g.getRegisteredPlayers().indexOf(p);
        long from = opened;
        while (from < seq && SEATS.get((int) from) != seat) {
            from++;
        }
        if (from >= seq) {
            return;
        }
        flush();
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"k\":\"mark\",\"m\":\"").append(why == null ? "replay" : "replay_failed").append("\",\"s\":")
                .append(seq - 1).append(",\"t\":").append(turn()).append(",\"from\":").append(from)
                .append(",\"p\":").append(seat);
        if (why != null) {
            sb.append(",\"why\":").append(Obs.q(why));
        }
        write(sb.append('}'));
    }

    public static synchronized boolean isOpen() {
        return file != null;
    }

    static synchronized boolean on(Game g) {
        return frame != null && g == game && !muted;
    }

    static synchronized V2Know know(Game g) {
        return on(g) ? know : null;
    }

    public static synchronized void open(String path) throws IOException {
        file = new FileOutputStream(path, true);
        fileOffset = file.getChannel().position();
        String idxPath = path.endsWith(".zst") ? path.substring(0, path.length() - 4) + ".idx.jsonl" : path + ".idx.jsonl";
        idx = new PrintWriter(new FileWriter(idxPath, true));
    }

    public static synchronized void close() {
        endFrame();
        if (idx != null) {
            idx.close();
            idx = null;
        }
        if (file != null) {
            try {
                file.close();
            } catch (IOException ignored) {
            }
            file = null;
        }
    }

    static int gameIndex() {
        return gameIdx;
    }

    public static synchronized void startGame(int idx0, long seed, Game g, String fmt) {
        if (file == null) {
            return;
        }
        endFrame();
        gameIdx = idx0;
        gameSeed = seed;
        recs = 0;
        rawBytes = 0;
        seq = 0;
        SEATS.clear();
        evCount = 0;
        evWritten = 0;
        shut = false;
        muted = false;
        held = null;
        nextAct = 1;
        nextCall = 0;
        first = -1;
        loopCb = null;
        loopStreak = 0;
        nAsks = 0;
        nForced = 0;
        nSkipped = 0;
        counts.clear();
        abilSeen.clear();
        pendingAbil.clear();
        actions.clear();
        counting = new Counting(file);
        try {
            frame = new ZstdOutputStream(counting, ZSTD_LEVEL);
        } catch (IOException e) {
            System.err.println("V2Frame: cannot open a frame for game " + idx0 + ": " + e);
            frame = null;
            return;
        }
        game = g;
        plainTaps = Boolean.getBoolean(PLAIN_TAPS_PROPERTY);
        plainTapsHeld = true;
        if (tap != null) {
            tap.start("g" + idx0);
        }
        know = new V2Know(g);
        int n = g.getRegisteredPlayers().size();
        knowsList = new boolean[n];
        attempts = new int[n];
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\"k\":\"game\",\"sv\":").append(SCHEMA_VERSION).append(",\"iv\":").append(INTERFACE_VERSION)
                .append(",\"g\":").append(idx0).append(",\"seed\":").append(seed)
                .append(",\"fmt\":").append(Obs.q(fmt))
                .append(",\"pool\":").append(Obs.q(Obs.poolId == null ? "" : Obs.poolId))
                .append(",\"fork_commit\":").append(Obs.q(Obs.forkCommit == null ? "" : Obs.forkCommit))
                .append(",\"players\":[");
        int i = 0;
        for (Player p : g.getRegisteredPlayers()) {
            knowsList[i] = true;
            sb.append(i++ > 0 ? "," : "").append("{\"name\":").append(Obs.q(p.getName()));
            RegisteredPlayer rp = p.getRegisteredPlayer();
            if (rp != null && rp.getDeck() != null) {
                sb.append(",\"deck\":").append(Obs.q(rp.getDeck().getName()));
                if (!rp.getCommanders().isEmpty()) {
                    sb.append(",\"cmd\":[");
                    int j = 0;
                    for (PaperCard pc : rp.getCommanders()) {
                        sb.append(j++ > 0 ? "," : "").append(Obs.q(pc.getName()));
                    }
                    sb.append(']');
                }
            }
            LobbyPlayer lp = p.getLobbyPlayer();
            if (lp instanceof LobbyPlayerAi && ((LobbyPlayerAi) lp).getAiProfile() != null
                    && !((LobbyPlayerAi) lp).getAiProfile().isEmpty()) {
                sb.append(",\"profile\":").append(Obs.q(((LobbyPlayerAi) lp).getAiProfile()));
            }
            if (p.getController() instanceof V2Controller) {
                // the seat's generating network, as its answerer names it: on the wire the network the server's
                // hello named, "<checkpoint>@<checkpoint_sha256>" (V2Wire.network; point 23)
                sb.append(",\"ans\":\"model\",\"ckpt\":").append(Obs.q(((V2Controller) p.getController()).answererName()))
                        .append(",\"knows_list\":true}");
            } else {
                sb.append(",\"ans\":\"stock\",\"knows_list\":true}");
            }
        }
        sb.append("],\"caps\":{\"turn\":").append(g.getRules().getAnvilTurnCap())
                .append(",\"windows\":").append(g.getRules().getAnvilWindowCap())
                .append(",\"loop\":").append(Census.loopTrip())     // the stock seat's loop cap (point 7)
                .append(",\"stack\":0},\"handover\":[],\"events\":true")
                // the two settings of what a seat is asked (point 11); the parts of a cost are paid in the engine's order
                .append(",\"asks\":{\"plain_taps\":").append(plainTaps).append(",\"cost_order\":false}");
        if (V2Stops.on()) {
            sb.append(",\"stops\":").append(V2Stops.json());
        }
        sb.append('}');
        write(sb);
        if (!SKIP.contains("bus")) {
            g.subscribeToEvents(new V2Bus(g));
        }
    }

    /** cause: win, rules_draw, cap, stop or crash; reason: the cap's or the crash's. */
    public static synchronized void endGame(Game g, String cause, String reason, List<Integer> marked, int winner,
            int turns, long ms) {
        if (!on(g)) {
            return;
        }
        flush();
        StringBuilder sb = new StringBuilder(256);
        sb.append("{\"k\":\"end\",\"cause\":").append(Obs.q(cause));
        if (reason != null) {
            sb.append(",\"reason\":").append(Obs.q(reason));
        }
        sb.append(",\"marked\":").append(marked).append(",\"winner\":").append(winner)
                .append(",\"turns\":").append(turns).append(",\"grants\":").append(g.getAnvilPriorityGrants())
                .append(",\"loop\":{\"cb\":").append(loopCb == null ? "null" : Obs.q(loopCb)).append(",\"streak\":")
                .append(loopStreak).append("},\"ms\":").append(ms)
                .append(",\"n\":{\"asks\":").append(nAsks).append(",\"forced\":").append(nForced)
                .append(",\"skipped\":").append(nSkipped).append(",\"events\":").append(shut ? evWritten : evCount);
        for (Map.Entry<String, Integer> e : know.counters().entrySet()) {
            sb.append(',').append(Obs.q(e.getKey())).append(':').append(e.getValue());
        }
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            sb.append(',').append(Obs.q(e.getKey())).append(':').append(e.getValue());
        }
        // the faults of the game by callback and reason (contracts 2.2.8), from the counter each fault raises
        // whether or not its row was written
        sb.append("},\"faults\":[");
        int nf = 0;
        for (Map.Entry<String, Integer> e : counts.entrySet()) {
            String key = e.getKey();
            int cut = key.lastIndexOf(':');
            if (key.startsWith("fault:") && cut > 6) {
                sb.append(nf++ > 0 ? "," : "").append("{\"cb\":").append(Obs.q(key.substring(6, cut)))
                        .append(",\"why\":").append(Obs.q(key.substring(cut + 1))).append(",\"n\":")
                        .append(e.getValue()).append('}');
            }
        }
        sb.append("]}");
        closing = true;
        try {
            write(sb);
        } finally {
            closing = false;
        }
        endFrame();
    }

    /**
     * The game is void: what the engine does on its way out (the undo of the action the loss fell in, the
     * events of it, the heuristic's answers) is written nowhere, and the frame ends on the ask it was lost in.
     */
    static synchronized void shut(Game g) {
        if (on(g)) {
            shut = true;
        }
    }

    /** Whether the game's frame is shut, its void already counted. An undo does not open it again. */
    static synchronized boolean isShut(Game g) {
        return on(g) && shut;
    }

    /** A seat's controller capped the game for a runaway loop: the callback it looped in and how long. */
    static synchronized void loop(Game g, String cb, int streak) {
        if (on(g)) {
            loopCb = cb;
            loopStreak = streak;
        }
    }

    static synchronized void count(Game g, String key) {
        if (on(g) && !V2Judge.on()) {
            int n = counts.merge(key, 1, Integer::sum);
            if (n <= 2 && TRACE && (key.startsWith("live:") || key.startsWith("unrepresented:")
                    || key.startsWith("stock_pick") || key.endsWith("_error"))) {
                new Throwable("V2Frame trace: " + key).printStackTrace();
            }
        }
    }

    private static final boolean TRACE = Boolean.getBoolean("anvil.v2.trace");

    /** Parts of the writer switched off, to find which one moves a game
     *  (-Danvil.v2.skip=listing,obs,know,bus,tg,key). A frame written with any
     *  part off is not a frame. */
    static final java.util.Set<String> SKIP = new java.util.HashSet<>(
            java.util.Arrays.asList(System.getProperty("anvil.v2.skip", "").split(",")));

    /** A diagnostic the driver supplies under -Danvil.v2.audit: it runs a part of the writer between two walks of
     *  the whole game and reports what the part left behind (contracts 2.9: a mask and a probe change nothing). */
    public interface Audit {
        <T> T around(Game g, String part, java.util.function.Supplier<T> body);
    }

    public static volatile Audit audit;
    private static final int AUDIT_GAME = Integer.getInteger("anvil.v2.audit.game", -1);

    static <T> T audited(Game g, String part, java.util.function.Supplier<T> body) {
        final Audit a = audit;
        if (a == null || (AUDIT_GAME >= 0 && gameIdx != AUDIT_GAME)) {
            return body.get();
        }
        return a.around(g, part, body);
    }

    /** Counts, and under -Danvil.v2.trace prints what it was the first times. */
    static synchronized void note(Game g, String key, String detail) {
        if (on(g)) {
            int n = counts.merge(key, 1, Integer::sum);
            if (n <= 3 && TRACE) {
                System.err.println("V2Frame note: " + key + " | " + detail);
            }
        }
    }

    // ------------------------------------------------------------------
    // asks and answers

    /** The observation as it stands, for an ask written after the engine has moved on. */
    static synchronized String snapshot(Game g) {
        if (!on(g)) {
            return null;
        }
        return audited(g, "obs", () -> {
            flush();
            return obs();
        });
    }

    private static String obs() {
        if (SKIP.contains("obs")) {
            return "null";
        }
        StringBuilder sb = new StringBuilder(8192);
        try {
            V2Snap.write(sb, game, know, knowsList, first);
            know.observed();
            return sb.toString();
        } catch (RuntimeException e) {
            counts.merge("obs_error", 1, Integer::sum);
            return "null";
        }
    }

    /** Writes an ask. Returns its place, or -1 when the game is not written. */
    static synchronized long ask(Game g, Player p, V2Ask a) {
        if (!on(g) || shut) {
            return -1;
        }
        flush();
        know.arranger(-1);
        int seat = g.getRegisteredPlayers().indexOf(p);
        if (!a.form.equals("number") && a.opts.isEmpty()) {
            a.form = "set";             // nothing to choose: the empty forced set
            a.min = 0;
            a.max = 0;
        }
        int n = a.answers();
        boolean passOnly = a.priority && a.opts.size() == 1;
        boolean stopped = a.stop && !passOnly;          // a fixed stop: not put, and answered with the pass
        boolean forced = n <= 1 && !passOnly;
        if (n == 0) {
            counts.merge("no_answer:" + a.cb, 1, Integer::sum);
        }
        long s = seq++;
        while (SEATS.size() > s) {      // the asks of a replay that did not stand
            SEATS.remove(SEATS.size() - 1);
        }
        SEATS.add(seat);
        nAsks++;
        StringBuilder sb = new StringBuilder(8192);
        sb.append("{\"k\":\"dec\",\"s\":").append(s);
        turnPhase(sb);
        sb.append(",\"p\":").append(seat).append(",\"cb\":").append(Obs.q(a.cb));
        if (a.step != null && !a.step.isEmpty()) {
            sb.append(",\"step\":").append(Obs.q(a.step));
        }
        if (a.q != null) {
            sb.append(",\"q\":").append(Obs.q(a.q));
        }
        sb.append(",\"form\":\"").append(a.form).append('"');
        if (a.form.equals("number")) {
            sb.append(",\"lo\":").append(a.lo).append(",\"hi\":").append(a.hi);
        } else {
            sb.append(",\"min\":").append(a.min).append(",\"max\":").append(a.max);
            if (a.rep) {
                sb.append(",\"rep\":true");
            }
            sb.append(",\"opts\":[");
            for (int i = 0; i < a.opts.size(); i++) {
                sb.append(i > 0 ? "," : "").append(a.opts.get(i));
            }
            sb.append(']');
        }
        // an ability's source the asked seat has never been able to point at is not named to it, and one that is in no
        // zone (a token sacrificed for the ability) is not among the cards the ask shows
        if (a.host != null && a.host.getId() >= 0 && know.has(seat, a.host.getId()) && know.stands(a.host.getId())) {
            sb.append(",\"host\":").append(a.host.getId());
        }
        if (a.ak != null) {
            sb.append(',').append(akField(game, a.host, a.ak));
        }
        if (a.subj != null) {
            sb.append(",\"subj\":").append(a.subj);
        }
        about(sb, a, seat);
        if (a.whole || a.weights != null) {
            sb.append(",\"cond\":{");
            if (a.weights != null) {
                // the options cost a part of one budget (interface version 7, point 12)
                sb.append("\"budget\":{\"total\":").append(a.budget).append(",\"w\":")
                        .append(java.util.Arrays.toString(a.weights).replace(" ", "")).append('}');
            }
            if (a.whole) {
                sb.append(a.weights != null ? "," : "").append("\"whole\":true");
            }
            sb.append('}');
        }
        if (a.call < 0) {
            a.call = nextCall++;        // an ask that is the whole of its callback's invocation
            a.ci = 0;
        }
        sb.append(",\"call\":").append(a.call).append(",\"ci\":").append(a.ci);
        if (a.catt > 0) {
            sb.append(",\"catt\":").append(a.catt);
        }
        if (a.par >= 0) {
            sb.append(",\"par\":").append(a.par);
        }
        if (a.need != null) {
            sb.append(",\"need\":").append(a.need);
        }
        if (a.trunc != null || a.closed != null) {
            // a range or a list cut for a reason other than the soundness rule's (interface version 6, the rule
            // under points 1 to 3): a reader never takes it for a complete one. A priority ask names the options
            // closed whole for the window (point 1)
            sb.append(",\"trunc\":{\"why\":").append(Obs.q(a.trunc != null ? a.trunc : "closed_whole"));
            if (a.closed != null) {
                sb.append(",\"closed\":[");
                for (int i = 0; i < a.closed.size(); i++) {
                    sb.append(i > 0 ? "," : "").append(a.closed.get(i));
                }
                sb.append(']');
            }
            sb.append('}');
        }
        if (!a.out.isEmpty()) {
            // the answers a failed prefix excludes here (interface version 6, point 1): no answer of the ask
            sb.append(",\"out\":[");
            for (int i = 0; i < a.out.size(); i++) {
                List<Integer> o = a.out.get(i);
                sb.append(i > 0 ? "," : "").append(a.form.equals("number") ? String.valueOf(o.get(0))
                        : o.toString().replace(" ", ""));
            }
            sb.append(']');
        }
        Action act = actions.peek();
        if (a.priority && !passOnly && !stopped) {
            sb.append(",\"act\":").append(nextAct).append(",\"ai\":0,\"att\":").append(attempts[seat]);
        } else if (act != null && act.seat == seat) {
            act.asked = true;
            sb.append(",\"act\":").append(act.id).append(",\"ai\":").append(++act.ai).append(",\"att\":").append(act.att);
        }
        if (passOnly) {
            sb.append(",\"skip\":\"pass_only\"");
            nSkipped++;
        } else if (stopped) {
            sb.append(",\"skip\":\"stop\"");
            nSkipped++;
            counts.merge("stop:" + phase(), 1, Integer::sum);
        } else if (forced) {
            sb.append(",\"forced\":true");
            nForced++;
        }
        if (!pendingAbil.isEmpty()) {
            sb.append(",\"abil\":[");
            for (int i = 0; i < pendingAbil.size(); i++) {
                sb.append(i > 0 ? "," : "").append(pendingAbil.get(i));
            }
            sb.append(']');
            pendingAbil.clear();
        }
        if (!forced) {
            sb.append(",\"obs\":").append(a.obs != null ? a.obs : obs());
        }
        sb.append('}');
        write(sb);
        a.forced = forced || passOnly || stopped;
        return s;
    }

    /** What the callback is given and the ask does not otherwise name (interface version 7, point 11): a card, a
     *  player, a destination zone, in the callback's order. */
    private static void about(StringBuilder sb, V2Ask a, int seat) {
        int n = 0;
        for (Object o : a.about) {
            StringBuilder one = new StringBuilder();
            if (o instanceof Card) {
                if (a.host != null && a.host.getId() == ((Card) o).getId() && know.has(seat, a.host.getId())
                        && know.stands(a.host.getId())) {
                    continue;           // the ask's host names it
                }
                know.ref(one, ((Card) o).getId(), null);
            } else if (o instanceof Player) {
                one.append("{\"pi\":").append(know.seatOf((Player) o)).append('}');
            } else if (o instanceof forge.game.zone.ZoneType) {
                one.append("{\"sy\":").append(Obs.q(o.toString().toLowerCase())).append(",\"sp\":\"zone\"}");
            } else {
                continue;
            }
            sb.append(n++ == 0 ? ",\"about\":[" : ",").append(one);
        }
        if (n > 0) {
            sb.append(']');
        }
    }

    /** picks: option indices in pick order; null with num for a number ask. */
    static synchronized void answer(Game g, long s, V2Ask a, List<Integer> picks, Integer num) {
        if (!on(g) || s < 0) {
            return;
        }
        flush();
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"k\":\"ret\",\"s\":").append(s).append(",\"by\":\"").append(a.forced ? "forced" : a.by != null ? a.by : "stock")
                .append('"');
        if (!a.forced && "fault".equals(a.by) && a.why != null) {
            sb.append(",\"why\":\"").append(a.why).append('"');
        }
        if (picks != null) {
            sb.append(",\"ans\":{\"picks\":").append(picks.toString().replace(" ", "")).append('}');
        } else if (num != null) {
            sb.append(",\"ans\":{\"num\":").append(num).append('}');
        }           // neither: a step that faulted and has no stock answer of its own (version 5, point 4)
        if (a.readsHidden && !a.forced) {
            sb.append(",\"reads_hidden\":true");     // the heuristic's answer read cards the seat does not see
        }
        if (!a.forced && "model".equals(a.by) && a.logp != null) {
            sb.append(",\"mdl\":{\"logp\":").append(java.util.Arrays.toString(a.logp).replace(" ", ""))
                    .append(",\"temp\":").append(a.temp).append(a.greedy ? ",\"greedy\":true}" : "}");
        }
        sb.append('}');
        write(sb);
    }

    /** The id of a new invocation of a seat's callback; -1 when the game is not written. */
    static synchronized int newCall(Game g) {
        return on(g) ? nextCall++ : -1;
    }

    /** An invocation of a callback was refused whole, or a step of it faulted: its asks stand as they were asked,
     *  and what is asked after them is another invocation (version 5, point 2). */
    static synchronized void redo(Game g, Player p, int call, int catt, String why) {
        if (!on(g) || call < 0) {
            return;
        }
        flush();
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"k\":\"mark\",\"m\":\"redo\",\"s\":").append(seq - 1).append(",\"t\":").append(turn())
                .append(",\"call\":").append(call).append(",\"p\":").append(g.getRegisteredPlayers().indexOf(p))
                .append(",\"why\":").append(Obs.q(why == null ? "refused" : why)).append('}');
        write(sb);
    }

    /** The place of the last ask written; -1 when none is, or the game is not written. */
    static synchronized long lastAsk(Game g) {
        return on(g) && !shut ? seq - 1 : -1;
    }

    /**
     * An attempt the seat answered inside an action did not stand while the action went on (interface version 6,
     * point 10): a mana ability the seat chose in a payment that the engine refused or that the seat could not
     * finish. Every ask of seat `p` from `from` to this mark is the attempt's: the pick of the source, which is an
     * ask of the payment's invocation `call`, and every ask the activation put. The invocation `call` goes on. A
     * call refused whole and asked again is marked `redo`, and an action that did not stand `undo`; what has none
     * of the three marks stood.
     */
    static synchronized void drop(Game g, Player p, int call, long from, String why) {
        if (!on(g) || shut || from < 0 || V2Judge.on()) {      // the judge writes nothing (O-187)
            return;
        }
        flush();
        counts.merge("drop:" + why, 1, Integer::sum);
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"k\":\"mark\",\"m\":\"drop\",\"s\":").append(seq - 1).append(",\"t\":").append(turn())
                .append(",\"call\":").append(call).append(",\"from\":").append(from)
                .append(",\"p\":").append(g.getRegisteredPlayers().indexOf(p))
                .append(",\"why\":").append(Obs.q(why)).append('}');
        write(sb);
    }

    // ------------------------------------------------------------------
    // actions

    /** The tracker as it stands, for the holder of a mark of the game; null when no frame is written. */
    static synchronized Object mark(Game g) {
        if (!on(g)) {
            return null;
        }
        flush();
        V2Know.Saved sv = know.save();
        if (sv == null) {
            counts.merge("tracker_mark_failed", 1, Integer::sum);
        }
        return sv;
    }

    /** Before the game is put back to a mark: what the refused action posted is written while the game still
     *  stands as the action left it. */
    static synchronized void beforeUndo(Game g) {
        if (on(g)) {
            flush();
        }
    }

    /** After the game is put back to the mark: the tracker is put back with it. */
    static synchronized void afterUndo(Game g, Object saved) {
        if (on(g) && saved != null) {
            know.restore((V2Know.Saved) saved);
        }
    }

    /** A priority ask was answered with a play: its action is the next id. */
    static synchronized int openAction(Game g, Player p, boolean fromAsk) {
        if (!on(g)) {
            return -1;
        }
        Action a = new Action();
        a.id = nextAct++;
        a.seat = g.getRegisteredPlayers().indexOf(p);
        a.att = attempts[a.seat];
        a.asked = fromAsk;
        actions.push(a);
        return a.id;
    }

    /** A priority ask that was answered with a pass: it uses up the action
     *  id it carried (`bump`; a pass-only ask carried none). */
    static synchronized void passed(Game g, Player p, boolean bump) {
        if (on(g)) {
            if (bump) {
                nextAct++;
            }
            attempts[g.getRegisteredPlayers().indexOf(p)] = 0;
        }
    }

    /** The engine tells a seat a value (notifyOfValue): a Value event that seat sees. */
    static synchronized void value(Game g, int viewer, int hostId, String value) {
        if (!on(g) || viewer < 0) {
            return;
        }
        PendingEvent pe = new PendingEvent();
        pe.c = evCount++;
        pe.s = seq - 1;
        pe.turn = turn();
        pe.phase = phase();
        pe.kind = "Value";
        pe.see = 1 << viewer;
        Action act = actions.peek();
        if (act != null) {
            pe.act = act.id;
        }
        pe.f.add("{");
        if (hostId >= 0) {
            pe.f.add("\"source\":");
            pe.f.add(hostId);
            pe.f.add(",");
        }
        pe.f.add("\"value\":" + Obs.q(value == null ? "" : (value.length() > 120 ? value.substring(0, 120) : value)));
        // `value` is the engine's printed text, for people. What a reader is given is `val`: the
        // symbols or the number the text is, when it is nothing else.
        String val = V2Value.of(g, value);
        if (val == null) {
            counts.merge("value_text_only", 1, Integer::sum);
        } else {
            pe.f.add(",\"val\":" + val);
        }
        pe.f.add("}");
        know.event(pe);
    }

    /** Closes the open action: it stood (`commit`), or it was undone whole (`undo`), which says that the game and
     *  what each seat knows are as they were before it. */
    static synchronized void closeAction(Game g, boolean committed, String why) {
        close(g, committed ? "commit" : "undo", why, -1, null);
    }

    /** Closes the open action as undone (interface version 6, point 1): `fail` is the place of the ask its
     *  failure is established at (-1: none written), and `closed` says the option closed for the window with it,
     *  `exhausted` where no continuation is left and `whole` at the third refused prefix; null: it stays open. */
    static synchronized void closeRefused(Game g, String why, long fail, String closed) {
        close(g, "undo", why, fail, closed);
    }

    /**
     * Closes the open action with the mark `rollback` (version 5, point 3): the engine returned the action to its
     * owner by its own procedure, and no undo of ours ran. The action did not happen, and what it showed stays
     * shown, so the tracker is not put back and a reader keeps its knowledge where an `undo` puts it back. A
     * recorded heuristic seat's play that failed is this (V2Recorder).
     */
    static synchronized void rollbackAction(Game g, String why) {
        close(g, "rollback", why, -1, null);
    }

    private static void close(Game g, String m, String why, long fail, String closed) {
        if (!on(g) || actions.isEmpty()) {
            return;
        }
        flush();
        Action a = actions.pop();
        if (!a.asked) {
            counts.merge("action_without_ask", 1, Integer::sum);
            return;
        }
        boolean committed = m.equals("commit");
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"k\":\"mark\",\"m\":\"").append(m).append("\",\"s\":").append(seq - 1)
                .append(",\"t\":").append(turn()).append(",\"act\":").append(a.id).append(",\"att\":").append(a.att)
                .append(",\"p\":").append(a.seat);
        if (!committed && why != null) {
            sb.append(",\"why\":").append(Obs.q(why));
        }
        if (fail >= 0) {
            sb.append(",\"fail\":").append(fail);
        }
        if (closed != null) {
            sb.append(",\"closed\":").append(Obs.q(closed));
        }
        sb.append('}');
        write(sb);
        attempts[a.seat] = committed ? 0 : a.att + 1;
    }

    // ------------------------------------------------------------------
    // events

    /** Called by the bus subscriber on the game thread: finds the moves the
     *  event stands for, then holds the event behind them. */
    static synchronized PendingEvent event(Game g, String kind, boolean detect, int shuffledOwner) {
        if (!on(g)) {
            return null;
        }
        if (detect) {
            try {
                know.detect(shuffledOwner);
            } catch (RuntimeException e) {
                counts.merge("tracker_error:" + e.getClass().getSimpleName(), 1, Integer::sum);
            }
        }
        if (shuffledOwner >= 0) {
            know.shuffled(shuffledOwner);
        }
        PendingEvent pe = new PendingEvent();
        pe.c = evCount++;
        pe.s = seq - 1;
        pe.turn = turn();
        pe.phase = phase();
        pe.kind = kind;
        Action act = actions.peek();
        if (act != null) {
            pe.act = act.id;
        }
        know.event(pe);
        return pe;
    }

    /** The engine shows cards to a seat (V2Know.show), and the frame says so. */
    static synchronized void show(Game g, int viewer, Iterable<Card> cards, boolean place, String zone, int owner,
            String how) {
        if (!on(g) || viewer < 0) {
            return;
        }
        try {
            know.detect();
        } catch (RuntimeException e) {
            counts.merge("tracker_error:" + e.getClass().getSimpleName(), 1, Integer::sum);
        }
        know.show(viewer, cards, place);
        PendingEvent pe = new PendingEvent();
        pe.c = evCount++;
        pe.s = seq - 1;
        pe.turn = turn();
        pe.phase = phase();
        pe.kind = "Shown";
        pe.see = 1 << viewer;
        Action act = actions.peek();
        if (act != null) {
            pe.act = act.id;
        }
        pe.f.add("{\"cards\":[");
        boolean first = true;
        for (Card c : cards) {
            if (c == null) {
                continue;
            }
            if (!first) {
                pe.f.add(",");
            }
            first = false;
            pe.f.add(c.getId());
        }
        pe.f.add("],\"zone\":" + Obs.q(zone) + (owner >= 0 ? ",\"owner\":{\"pi\":" + owner + "}" : "")
                + ",\"how\":" + Obs.q(how) + "}");
        know.event(pe);
    }

    /** Whether a showing of `cards` to `viewer` tells it anything: false when it
     *  already knows every one of them and where each is. */
    static synchronized boolean news(Game g, int viewer, Iterable<Card> cards) {
        if (!on(g) || viewer < 0) {
            return false;
        }
        flush();
        for (Card c : cards) {
            if (c != null && !know.has(viewer, c.getId())) {
                return true;
            }
        }
        return false;
    }

    /** A card in a hidden zone that an effect lets seats look at (the engine
     *  posts nothing for it): written when the tracker first finds it. */
    static void mayLook(int id, int mask) {
        PendingEvent pe = new PendingEvent();
        pe.c = evCount++;
        pe.s = seq - 1;
        pe.turn = turn();
        pe.phase = phase();
        pe.kind = "MayLook";
        pe.see = mask;
        pe.f.add("{\"card\":");
        pe.f.add(id);
        StringBuilder sb = new StringBuilder(",\"players\":[");
        boolean first = true;
        for (int s = 0; s < 31; s++) {
            if ((mask & (1 << s)) != 0) {
                sb.append(first ? "" : ",").append("{\"pi\":").append(s).append('}');
                first = false;
            }
        }
        pe.f.add(sb.append("]}").toString());
        writeEvent(pe, know);
    }

    /** Whether a seat has been able to point at a card. An ability's source
     *  that it never could (a spell's copy not yet on the stack) is not named
     *  to it: such options are alike, and an order tells them apart by count. */
    static synchronized boolean pointable(Game g, Player p, int id) {
        return !on(g) || know.has(g.getRegisteredPlayers().indexOf(p), id);
    }

    /** A seat was asked to put cards in an order. */
    static synchronized void ordered(Game g, int seat, Iterable<Card> asked) {
        if (on(g)) {
            flush();
            know.ordered(seat, asked);
        }
    }

    static synchronized void arranger(Game g, int seat) {
        if (on(g)) {
            flush();
            know.arranger(seat);
        }
    }

    /** The seat the engine has settled as the first to play. */
    static synchronized void first(Game g, int seat) {
        if (on(g)) {
            first = seat;
        }
    }

    /** A seat chose these cards out of a library, and the resolving ability puts them back into one. */
    static synchronized void placing(Game g, int seat, Iterable<Card> chosen) {
        if (on(g) && seat >= 0) {
            know.placing(seat, chosen);
        }
    }

    /** The engine has moved a card within its library. */
    static synchronized void placed(Game g, int id) {
        if (on(g)) {
            try {
                know.detect();
                know.placed(id);
            } catch (RuntimeException e) {
                counts.merge("tracker_error:" + e.getClass().getSimpleName(), 1, Integer::sum);
            }
        }
    }

    /** A card named by a held event: written when the tracker has caught up, under the name it shows now. */
    static synchronized Object late(Game g, int id, Object more) {
        return new V2Know.Ref(id, on(g) ? know.now(id) : null, more);
    }

    /** An object that caused a trigger. Its reference is the card's, or, where the object has since been put into a
     *  library, the one it had when it left (V2Know.refPast). */
    static synchronized V2Know.Late lateObject(Game g, Card c) {
        final int id = c.getId();
        final long stamp = c.getGameTimestamp();
        final String name = on(g) ? know.now(id) : null;
        return (sb, k) -> {
            if (k == null) {
                sb.append("{\"e\":").append(id).append('}');
            } else {
                k.refPast(sb, id, stamp, name, null);
            }
        };
    }

    /** Writes parts now, as an event writes them when the tracker has caught up. */
    static synchronized void write(Game g, StringBuilder sb, Iterable<Object> parts) {
        final V2Know k = on(g) ? know : null;
        for (Object o : parts) {
            if (o instanceof V2Know.Late) {
                ((V2Know.Late) o).write(sb, k);
            } else {
                sb.append((String) o);
            }
        }
    }

    /** A card reference as it stands now, for an ask's fields. */
    static synchronized void ref(Game g, StringBuilder sb, int id, String more) {
        if (on(g)) {
            know.ref(sb, id, more);
        } else {
            sb.append("{\"e\":").append(id).append('}');
        }
    }

    static void writeEvent(PendingEvent pe, V2Know k) {
        writeEvent(pe, fields(pe, k));
    }

    /** `fields`: what {@link #fields} wrote for it. */
    static void writeEvent(PendingEvent pe, String fields) {
        if (shut) {
            return;
        }
        evWritten++;
        StringBuilder sb = new StringBuilder(192);
        sb.append("{\"k\":\"ev\",\"c\":").append(pe.c).append(",\"s\":").append(pe.s).append(",\"t\":").append(pe.turn)
                .append(",\"ph\":").append(Obs.q(pe.phase)).append(",\"kind\":").append(Obs.q(pe.kind));
        if (pe.act >= 0) {
            sb.append(",\"act\":").append(pe.act);
        }
        if (pe.see >= 0) {
            V2Know.seatsField(sb, "see", pe.see);
        }
        write(sb.append(",\"f\":").append(fields).append('}'));
    }

    /** An event's fields as the tracker holds its cards now. */
    static String fields(PendingEvent pe, V2Know k) {
        final StringBuilder sb = new StringBuilder(128);
        if (shut) {
            return "";
        }
        // a zone's own event is posted while the card is in no zone, and takes the name it showed once it had arrived
        final boolean zone = "Zone".equals(pe.kind);
        final boolean moves = zone || "CardChangeZone".equals(pe.kind);
        for (Object o : pe.f) {
            if (o instanceof Integer && "Shown".equals(pe.kind) && pe.see >= 0) {
                k.refShown(sb, (Integer) o, pe.see);
            } else if (o instanceof Integer) {
                k.ref(sb, (Integer) o, null);
            } else if (o instanceof V2Know.Ref && moves) {
                V2Know.Ref r = (V2Know.Ref) o;
                k.refPast(sb, r.id, -1, zone ? k.arrived(r.id) : r.name, r.more(k));
            } else if (o instanceof V2Know.Late) {
                ((V2Know.Late) o).write(sb, k);
            } else {
                sb.append((String) o);
            }
        }
        return sb.toString();
    }

    /** Brings the tracker up to the moment and writes the events it held. */
    static synchronized void flush() {
        if (frame == null) {
            return;
        }
        try {
            know.detect();
            know.resolve();
        } catch (RuntimeException e) {
            counts.merge("tracker_error:" + e.getClass().getSimpleName(), 1, Integer::sum);
            if (Boolean.getBoolean("anvil.v2.trace")) {
                e.printStackTrace();
            }
        }
    }

    // ------------------------------------------------------------------
    // the ability side table

    /** The text of the face-down key (interface version 6, point 4): one key for every ability of a face-down card
     *  that some seat does not know. */
    static final String FACE_DOWN_CANON = "H:\nFaceDown";

    /**
     * An ability's key as a frame field, {@code "ak":"…"} (interface version 6, point 4). Where the ability's card is
     * face down and some seat does not know it, every seat is given the face-down key, and the ability's own key is
     * in {@code face} with the seats that know the card: {@code "ak":"<face-down>","face":{"ak":"…","see":[…]}}. The
     * object is public and its face is not, so the reference stays and only the key is held back.
     */
    static synchronized String akField(Game g, Card host, String k) {
        final StringBuilder sb = new StringBuilder(80);
        key(g, host, k, sb, know);
        return sb.toString();
    }

    /** The same as a held event writes it, a comma before it: whether the card is face down is read now, and the seats
     *  that know it when the tracker has caught up. */
    static synchronized Object lateKey(Game g, Card host, String k) {
        if (!hidden(g, host)) {
            return ",\"ak\":\"" + k + "\"";
        }
        final boolean copy = hiddenCopy(host);
        final int own = copy ? controllerBit(host) : 0;
        return new V2Know.Late() {
            @Override
            public void write(StringBuilder sb, V2Know kn) {
                sb.append(',');
                hiddenKey(g, host, k, sb, copy ? own : knowers(kn, host));
            }

            @Override
            public String toString() {
                return ",\"ak\":\"" + k + "\"";
            }
        };
    }

    private static void key(Game g, Card host, String k, StringBuilder sb, V2Know kn) {
        if (k == null || !hidden(g, host)) {
            sb.append("\"ak\":\"").append(k).append('"');
        } else {
            hiddenKey(g, host, k, sb, hiddenCopy(host) ? controllerBit(host) : knowers(kn, host));
        }
    }

    private static int knowers(V2Know kn, Card host) {
        final V2Know.K kk = kn.of(host.getId());
        return kk == null ? 0 : kk.knows;
    }

    /** A nameless face-up copy of a face-down object (Lithoform Engine's) has the hidden card's abilities: its
     *  controller knows them, and the key is held back from the others (Neon's review of the build of version 6). */
    private static boolean hiddenCopy(Card host) {
        return V2Know.copyOrClone(host) && host.getName().isEmpty();
    }

    /** Whether an ability's card is one whose face is not public: face down, or a copy of such an object. */
    static synchronized boolean hidden(Game g, Card host) {
        if (host == null || !on(g)) {
            return false;
        }
        final V2Know.K kk = know.of(host.getId());
        return host.isFaceDown() || hiddenCopy(host) || kk != null && kk.fd;
    }

    /** The key of a face-down card's ability for every seat. */
    static synchronized String faceDownKey(Game g) {
        final String fd = AbilityKey.key(FACE_DOWN_CANON);
        noteAbility(g, fd, "?", "face_down", FACE_DOWN_CANON);
        return fd;
    }

    private static void hiddenKey(Game g, Card host, String k, StringBuilder sb, int knows) {
        if (know != null && knows == know.all()) {
            sb.append("\"ak\":\"").append(k).append('"');
            return;
        }
        counts.merge("face_key", 1, Integer::sum);
        sb.append("\"ak\":\"").append(faceDownKey(g)).append("\",\"face\":{\"ak\":\"").append(k).append('"');
        V2Know.seatsField(sb, "see", knows);
        sb.append('}');
    }

    private static int controllerBit(Card host) {
        final int seat = know.seatOf(host.getController());
        return seat < 0 ? 0 : 1 << seat;
    }

    static synchronized void noteAbility(Game g, String key, String host, String kind, String canon) {
        if (on(g) && key != null && abilSeen.add(key)) {
            pendingAbil.add("{\"h\":\"" + key + "\",\"host\":" + Obs.q(host == null || host.isEmpty() ? "?" : host)
                    + ",\"kind\":\"" + kind + "\",\"txt\":" + Obs.q(canon) + "}");
        }
    }

    // ------------------------------------------------------------------
    // plumbing

    private static int turn() {
        try {
            PhaseHandler ph = game.getPhaseHandler();
            return ph == null ? 0 : ph.getTurn();
        } catch (RuntimeException e) {
            return 0;
        }
    }

    private static String phase() {
        try {
            PhaseHandler ph = game.getPhaseHandler();
            return ph == null || ph.getPhase() == null ? null : ph.getPhase().toString();
        } catch (RuntimeException e) {
            return null;
        }
    }

    private static void turnPhase(StringBuilder sb) {
        sb.append(",\"t\":").append(turn()).append(",\"ph\":").append(Obs.q(phase()));
    }

    private static void write(StringBuilder sb) {
        if (frame == null || shut && !closing) {
            return;
        }
        sb.append('\n');
        write(sb.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void write(byte[] bytes) {
        if (held != null) {
            held.add(bytes);
            return;
        }
        try {
            frame.write(bytes);
            rawBytes += bytes.length;
            recs++;
            if (tap != null) {
                tap.wrote(bytes);
            }
        } catch (IOException e) {
            System.err.println("V2Frame: write failed for game " + gameIdx + ": " + e);
            endFrame();
        }
    }

    private static void endFrame() {
        if (frame == null) {
            return;
        }
        try {
            frame.close();
        } catch (IOException e) {
            System.err.println("V2Frame: frame close failed for game " + gameIdx + ": " + e);
        }
        if (idx != null) {
            idx.println("{\"g\":" + gameIdx + ",\"off\":" + fileOffset + ",\"clen\":" + counting.count
                    + ",\"rlen\":" + rawBytes + ",\"seed\":" + gameSeed + ",\"recs\":" + recs + "}");
            idx.flush();
        }
        try {
            fileOffset = file.getChannel().position();
        } catch (IOException ignored) {
        }
        frame = null;
        counting = null;
        game = null;
        know = null;
        plainTapsHeld = false;
        if (tap != null) {
            tap.end();
        }
    }

    private static final class Counting extends OutputStream {
        private final OutputStream out;
        long count;

        Counting(OutputStream out) {
            this.out = out;
        }

        @Override
        public void write(int b) throws IOException {
            out.write(b);
            count++;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            out.write(b, off, len);
            count += len;
        }

        @Override
        public void close() throws IOException {
            out.flush();
        }
    }
}
