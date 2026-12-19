package forge.ai.anvil;

import java.io.ByteArrayOutputStream;
import java.util.List;

import forge.game.Game;
import forge.game.player.Player;

/**
 * A worker's session with v2's server (Anvil's anvil/v2/contract/wire.proto), without its transport. The wire
 * carries the frame's records byte for byte: the session is handed each record as the frame writes it
 * ({@link V2Frame.Tap}), and an ask sends every record since the worker's last message for the game, the last of
 * them the ask's own. The game has a cursor, the count of its records sent; the server answers with the count it
 * holds, and a gap or a repeat is never patched.
 *
 * Three things can come of an ask (the ruling of 12-19 in Anvil's running record):
 *   an answer, which is checked against the ask before it is taken;
 *   a fault, of the contract's closed list, for which the seat's controller applies the stock answer once;
 *   a loss (a deadline's expiry, a stream that ended, a cursor the server does not share), which voids the
 *   game. A loss ends the session, and the worker opens another before its next game.
 * A session holds one game at a time, and every seat of the game that the model plays answers through it.
 */
public final class V2Wire implements V2Frame.Tap {
    /** The wire itself: gRPC in forge-gui-desktop, a stand-in in the tests. Every call blocks. */
    public interface Transport {
        /** Opens a session, the hello both ways. Returns null, or why there is none. */
        String connect(int interfaceVersion, int storeSchema, String catalogueSha256);

        /** GameOpen. Returns null, or why the session is lost. */
        String open(String gameId, byte[] gameRecord);

        /** An Ask and its Answer. `first` is the place of the first of `records` in the game's frame. */
        Reply ask(String gameId, long seq, byte[] records, long first);

        /** GameClose. Returns null, or why the session is lost. */
        String close(String gameId, byte[] records, long first);

        /** Ends the session's stream, after a loss. */
        void drop();

        /** Whether the server has asked the worker to finish its game and leave. */
        boolean draining();
    }

    /** What came of an ask. Exactly one of `lost`, `fault`, `picks` and `number` is set. */
    public static final class Reply {
        public String lost;
        public String fault;
        public List<Integer> picks;
        public Long number;
        public double[] logp = new double[0];
        public double temp = 1.0;
        public boolean greedy;
        /** The count of the game's records the server holds after the ask. */
        public long held;

        public static Reply lost(String why) {
            Reply r = new Reply();
            r.lost = why;
            return r;
        }
    }

    private final Transport transport;
    private final String name;
    private final ByteArrayOutputStream pending = new ByteArrayOutputStream(1 << 16);
    private int pendingRecords;
    private long sent;
    private String gameId;
    private boolean opened;
    /** The server reads the game no further (its fault `record`): no later ask of the game is sent. */
    private boolean dead;
    private String lost;
    private boolean session;
    private int lostGames;

    /** `name`: what a game's record names as the generating network of a seat this session answers. */
    public V2Wire(Transport transport, String name) {
        this.transport = transport;
        this.name = name;
    }

    /** Opens a session. Returns null, or why there is none. */
    public String connect() {
        String err = transport.connect(V2Frame.INTERFACE_VERSION, V2Frame.SCHEMA_VERSION, V2Frame.CATALOGUE_SHA256);
        session = err == null;
        return err;
    }

    public boolean ready() {
        return session;
    }

    public boolean draining() {
        return transport.draining();
    }

    /** Why the game being played, or the one last played, is void; null when it is not. */
    public String lost() {
        return lost;
    }

    public int lostGames() {
        return lostGames;
    }

    private void lose(String why) {
        if (lost == null) {
            lost = why;
            lostGames++;
            System.err.println("[v2-wire] game " + gameId + " is void: " + why);
        }
        if (session) {
            session = false;
            transport.drop();
        }
    }

    // ------------------------------------------------------------------
    // the frame's records

    @Override
    public synchronized void start(String id) {
        gameId = id;
        pending.reset();
        pendingRecords = 0;
        sent = 0;
        opened = false;
        dead = false;
        lost = null;
        if (!session) {
            lose("no_session");
        }
    }

    @Override
    public synchronized void wrote(byte[] line) {
        if (gameId == null || lost != null) {
            return;
        }
        if (!opened) {
            opened = true;
            sent = 1;
            String err = transport.open(gameId, line);
            if (err != null) {
                lose(err);
            }
            return;
        }
        pending.write(line, 0, line.length);
        pendingRecords++;
    }

    @Override
    public synchronized void end() {
        if (gameId != null && opened && lost == null) {
            String err = transport.close(gameId, pending.toByteArray(), sent);
            if (err != null && session) {
                session = false;
                transport.drop();
            }
        }
        gameId = null;
        pending.reset();
        pendingRecords = 0;
    }

    // ------------------------------------------------------------------
    // a seat's answers

    /** The answerer of one seat of the games this session plays. */
    public V2Answerer seat() {
        return new Seat();
    }

    private synchronized Reply put(V2Ask a, long s) {
        Reply r = new Reply();
        if (lost != null) {
            return Reply.lost(lost);
        }
        if (s < 0 || !opened || dead) {
            // the ask's record was not written, or the server reads the game no further: no ask is sent
            r.fault = "record";
            return r;
        }
        byte[] records = pending.toByteArray();
        long first = sent;
        sent += pendingRecords;
        pending.reset();
        pendingRecords = 0;
        r = transport.ask(gameId, s, records, first);
        if (r.lost != null) {
            lose(r.lost);
            return r;
        }
        if ("record".equals(r.fault)) {
            if (r.held != first) {
                lose("cursor");         // the server holds another count: a gap or a repeat is never patched
                return Reply.lost(lost);
            }
            dead = true;
            return r;
        }
        if (r.held != sent) {
            lose("cursor");
            return Reply.lost(lost);
        }
        if (r.fault == null && !a.takes(r.picks, r.number)) {
            Reply bad = new Reply();
            bad.fault = "invalid_reply";
            bad.held = r.held;
            return bad;
        }
        return r;
    }

    private final class Seat implements V2Answerer {
        private double[] logp = new double[0];
        private double temp = 1.0;
        private boolean greedy;
        private String fault;

        @Override
        public List<Integer> answer(Game g, Player p, V2Ask a, long s) {
            Reply r = put(a, s);
            fault = r.fault;
            if (r.lost != null || r.fault != null) {
                return null;
            }
            logp = r.logp;
            temp = r.temp;
            greedy = r.greedy;
            return a.form.equals("number") ? List.of((int) (long) r.number) : r.picks;
        }

        @Override
        public String fault() {
            return fault;
        }

        @Override
        public String lost() {
            return lost;
        }

        @Override
        public double[] logp() {
            return logp;
        }

        @Override
        public double temp() {
            return temp;
        }

        @Override
        public boolean greedy() {
            return greedy;
        }

        @Override
        public String by() {
            return "model";
        }

        @Override
        public String name() {
            return name;
        }

        /** The server draws each answer from the ask's own place, so an undone action leaves the seat no state
         *  to put back. */
        @Override
        public Object save() {
            return null;
        }

        @Override
        public void restore(Object saved) {
        }
    }
}
