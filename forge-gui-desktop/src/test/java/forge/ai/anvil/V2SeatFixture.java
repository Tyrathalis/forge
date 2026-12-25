package forge.ai.anvil;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;

import forge.ai.AITest;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * What the tests of interface version 5 share: a game set up by hand whose second player is a seat of v2's
 * controller, a scripted answerer that keeps every ask it was put, and the game's frame read back record by record
 * (the frame's tap hands over each line as it is written). It is no test of its own.
 */
abstract class V2SeatFixture extends AITest {

    /** A rule's way to say that the answerer does not answer: a fault with the script's reason. */
    static final List<Integer> FAULT = new ArrayList<>();

    /** One ask as the answerer was put it, copied before anything could change it. */
    static final class Seen {
        final String cb;
        final String step;
        final String form;
        final String need;
        final String subj;
        final String q;
        final List<String> opts;
        final int min;
        final int max;
        final int lo;
        final int hi;
        final int call;
        final int ci;
        final int catt;
        final int par;
        final boolean whole;
        final boolean priority;
        List<Integer> got;

        Seen(final V2Ask a) {
            cb = a.cb;
            step = a.step;
            form = a.form;
            need = a.need;
            subj = a.subj;
            q = a.q;
            opts = new ArrayList<>(a.opts);
            min = a.min;
            max = a.max;
            lo = a.lo;
            hi = a.hi;
            call = a.call;
            ci = a.ci;
            catt = a.catt;
            par = a.par;
            whole = a.whole;
            priority = a.priority;
        }

        String name() {
            return cb.substring(0, cb.indexOf('(')) + (step == null ? "" : "." + step);
        }

        @Override
        public String toString() {
            return name() + " " + form + (form.equals("number") ? "[" + lo + ".." + hi + "]"
                    : "{" + min + ".." + max + "}" + opts) + " call=" + call + " ci=" + ci + " catt=" + catt + " par="
                    + par + (need == null ? "" : " need=" + need) + (subj == null ? "" : " subj=" + subj)
                    + (whole ? " whole" : "") + " -> " + got;
        }
    }

    /** An answerer that answers nothing: a fault with a reason, or a server that is lost. The others extend it. */
    static class Silent implements V2Answerer {
        String fault;
        String lost;

        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            return null;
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
            return new double[] {0.0};
        }

        @Override
        public String by() {
            return "model";
        }

        @Override
        public String name() {
            return "test";
        }

        @Override
        public Object save() {
            return null;
        }

        @Override
        public void restore(final Object saved) {
        }
    }

    /** At priority the option at `pick` (the first after the pass, or the one a test names), elsewhere the first
     *  option alone. */
    static final class First extends Silent {
        int asked;
        int pick = 1;

        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            asked++;
            return List.of(a.priority ? pick : 0);
        }

        @Override
        public Object save() {
            return asked;
        }

        @Override
        public void restore(final Object saved) {
            asked = (Integer) saved;
        }
    }

    /**
     * Answers by rule. At a priority ask it plays the next of `plays` (a text one option holds) when that option
     * is offered, and passes otherwise. Any other ask goes to the rules in order, and the first that answers is
     * taken; with none, the least answer of the ask's form: the lowest number, the first `min` options, the first
     * option (which is `no` of a yes or no).
     */
    static final class Script extends Silent {
        final List<Seen> seen = new ArrayList<>();
        final List<Function<V2Ask, List<Integer>>> rules = new ArrayList<>();
        final Deque<Predicate<String>> plays = new ArrayDeque<>();
        String faultWhy = "model_error";

        /** Plays, at the seat's next priority asks in turn, the option whose source is this card. */
        Script play(final Card host) {
            return play(host, null);
        }

        /** The same, of the card's options the one whose label holds `label`. */
        Script play(final Card host, final String label) {
            final Pattern id = Pattern.compile("\"id\":\\{\"ak\":\"[0-9a-f]+\",\"e\":" + host.getId() + "\\}");
            plays.add(o -> id.matcher(o).find() && (label == null || o.contains(label)));
            return this;
        }

        /** A rule for the asks of a callback (by the start of its name) at a step (null: any). */
        Script on(final String cb, final String step, final Function<V2Ask, List<Integer>> rule) {
            rules.add(a -> a.cb.startsWith(cb) && (step == null || step.equals(a.step)) ? rule.apply(a) : null);
            return this;
        }

        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            final Seen sn = new Seen(a);
            seen.add(sn);
            fault = null;
            List<Integer> out = null;
            if (a.priority) {
                out = List.of(0);
                if (!plays.isEmpty()) {
                    for (int at = 1; at < a.opts.size(); at++) {
                        if (plays.peek().test(a.opts.get(at))) {
                            plays.poll();
                            out = List.of(at);
                            break;
                        }
                    }
                }
            } else {
                for (final Function<V2Ask, List<Integer>> rule : rules) {
                    out = rule.apply(a);
                    if (out != null) {
                        break;
                    }
                }
                if (out == FAULT) {
                    fault = faultWhy;
                    return null;
                }
                if (out == null) {
                    out = least(a);
                }
            }
            sn.got = out;
            return out;
        }

        static List<Integer> least(final V2Ask a) {
            if (a.form.equals("number")) {
                return List.of(a.lo);
            }
            if (a.form.equals("set") || a.form.equals("order")) {
                final List<Integer> out = new ArrayList<>();
                for (int i = 0; i < (a.form.equals("order") ? a.opts.size() : a.min); i++) {
                    out.add(i);
                }
                return out;
            }
            return List.of(0);
        }

        /** The asks put to the answerer under a callback (by the start of its name) and a step (null: any). */
        List<Seen> of(final String cb, final String step) {
            final List<Seen> out = new ArrayList<>();
            for (final Seen s : seen) {
                if (!s.priority && s.cb.startsWith(cb) && (step == null || step.equals(s.step))) {
                    out.add(s);
                }
            }
            return out;
        }

        String dump() {
            final StringBuilder sb = new StringBuilder();
            for (final Seen s : seen) {
                sb.append("\n  ").append(s);
            }
            return sb.toString();
        }

        @Override
        public String name() {
            return "script";
        }
    }

    // ------------------------------------------------------------------
    // options by what they hold

    /** The text an option that names this card holds, whatever else it holds. */
    static String e(final Card c) {
        return "\"e\":" + c.getId();
    }

    /** The place of the first option that holds `needle` as a whole reference (so "e":1 is not "e":12); -1. */
    static int find(final List<String> opts, final String needle) {
        final Pattern p = Pattern.compile(Pattern.quote(needle) + "(?![0-9A-Za-z])");
        for (int i = 0; i < opts.size(); i++) {
            if (p.matcher(opts.get(i)).find()) {
                return i;
            }
        }
        return -1;
    }

    static boolean has(final List<String> opts, final String needle) {
        return find(opts, needle) >= 0;
    }

    /** The places of the options that hold each needle, in the needles' order. A needle no option holds fails. */
    static List<Integer> picks(final V2Ask a, final String... needles) {
        final List<Integer> out = new ArrayList<>();
        for (final String n : needles) {
            final int at = find(a.opts, n);
            if (at < 0) {
                throw new AssertionError("no option of " + a.cb + (a.step == null ? "" : "." + a.step) + " holds " + n
                        + ": " + a.opts);
            }
            out.add(at);
        }
        return out;
    }

    // ------------------------------------------------------------------
    // the game

    static Player seatOf(final Game game) {
        return game.getPlayers().get(1);
    }

    static Player oppOf(final Game game) {
        return game.getPlayers().get(0);
    }

    static V2Controller sit(final Game game, final Player p, final V2Answerer answerer) {
        final V2Controller c = new V2Controller(game, p, p.getLobbyPlayer(), answerer);
        p.dangerouslySetController(c);
        return c;
    }

    /** The static abilities and triggers of a board set up by hand are the board's. */
    static void settle(final Game game) {
        game.getAction().checkStaticAbilities();
        game.getTriggerHandler().resetActiveTriggers();
    }

    /** The seat's first option of a card that is not a land play. */
    static V2Opt.Built option(final Game game, final Player p, final Card host) {
        return option(game, p, host, null);
    }

    /** The first such option that `which` takes (null: any). */
    static V2Opt.Built option(final Game game, final Player p, final Card host, final Predicate<V2Opt.Built> which) {
        for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
            if (b.way.base.getHostCard() == host && !b.way.base.isLandAbility() && (which == null || which.test(b))) {
                return b;
            }
        }
        throw new AssertionError("no such option of " + host + " passes the engine's play test");
    }

    /** A creature put in play by hand as one that has been there since the turn began. */
    protected Card ready(final String name, final Player p) {
        final Card c = addCard(name, p);
        c.setSickness(false);
        return c;
    }

    /** The same, untapped whatever the card's own entry says. */
    protected Card untapped(final String name, final Player p) {
        final Card c = ready(name, p);
        c.setTapped(false);
        return c;
    }

    /** The seat's one priority round: it plays what its script plays and passes. */
    static void round(final Game game) {
        game.getPhaseHandler().mainLoopStep();
    }

    /** Rounds until the stack is empty again (the other seat is the heuristic with nothing to play). */
    static void resolve(final Game game) {
        int n = 0;
        while (!game.isGameOver() && !game.getStack().isEmpty() && n++ < 40) {
            game.getPhaseHandler().mainLoopStep();
        }
    }

    static String state(final Game game) {
        final StringBuilder sb = new StringBuilder();
        for (final Player p : game.getPlayers()) {
            sb.append(p.getName()).append(" life=").append(p.getLife()).append(" pool=")
                    .append(p.getManaPool().totalMana()).append('\n');
            for (final ZoneType z : new ZoneType[] { ZoneType.Hand, ZoneType.Library, ZoneType.Battlefield,
                    ZoneType.Graveyard, ZoneType.Exile }) {
                sb.append(' ').append(z).append(':');
                for (final Card c : p.getCardsIn(z)) {
                    sb.append(' ').append(c.getName()).append('#').append(c.getId()).append(c.isTapped() ? "T" : "");
                }
                sb.append('\n');
            }
        }
        sb.append("stack=").append(game.getStack().size());
        return sb.toString();
    }

    /** The same, with the length of the game's log. */
    static String stateAndLog(final Game game) {
        return state(game) + " log=" + game.getGameLog().size();
    }

    static long tapped(final Player p, final String name) {
        return p.getCardsIn(ZoneType.Battlefield).stream().filter(c -> c.getName().equals(name) && c.isTapped())
                .count();
    }

    static ZoneType zone(final Game game, final Card c) {
        final Card now = game.getCardState(c);
        return now.getZone() == null ? null : now.getZone().getZoneType();
    }

    // ------------------------------------------------------------------
    // the frame

    /** Every record of the game's frame, as written. */
    protected final List<String> lines = new ArrayList<>();
    private File file;
    private Map<String, Integer> counters;

    /** Opens a frame for the game; call it once the seat is seated, so that the game's record names it. */
    protected void frame(final Game game) {
        try {
            file = File.createTempFile("v2seat", ".zst");
            V2Frame.open(file.getPath());
        } catch (final IOException e) {
            throw new AssertionError(e);
        }
        lines.clear();
        counters = null;
        V2Frame.tap = new V2Frame.Tap() {
            @Override
            public void start(final String gameId) {
            }

            @Override
            public void wrote(final byte[] line) {
                lines.add(new String(line, StandardCharsets.UTF_8).trim());
            }

            @Override
            public void end() {
            }
        };
        V2Frame.startGame(0, 1L, game, "test");
    }

    @BeforeMethod
    public void seed() {
        forge.util.MyRandom.setRandom(new java.util.Random(20261219L));
    }

    @AfterMethod
    public void closeFrame() {
        V2Controller.proof = null;
        V2Frame.SKIP.remove("pay");
        V2Frame.close();
        V2Frame.tap = null;
        if (file != null) {
            file.delete();
            new File(file.getPath().substring(0, file.getPath().length() - 4) + ".idx.jsonl").delete();
            file = null;
        }
    }

    /** One `dec` record's own fields (its observation and its options' insides are not read). */
    static final class Dec {
        final String line;
        final long s;
        final String cb;
        final String step;
        final String form;
        final int call;
        final int ci;
        final int catt;
        final int par;
        final int act;
        final String need;
        final boolean forced;
        final Integer lo;
        final Integer hi;
        final Integer min;
        final Integer max;
        final boolean whole;

        Dec(final String full) {
            final int cut = full.indexOf(",\"obs\":");
            line = cut < 0 ? full : full.substring(0, cut);
            // the fields after the options are the ask's own; the options' insides may hold the same names
            final int o = line.indexOf(",\"opts\":[");
            final String head = o < 0 ? line : line.substring(0, o);
            String tail = line;
            if (o >= 0) {
                tail = line.substring(o + 8 + balanced(line, o + 8).length());
            }
            s = Long.parseLong(num(head, "s"));
            cb = str(head, "cb");
            step = str(head, "step");
            form = str(head, "form");
            lo = integer(head, "lo");
            hi = integer(head, "hi");
            min = integer(head, "min");
            max = integer(head, "max");
            final String rest = o < 0 ? head : tail;
            call = rest.contains("\"call\":") ? Integer.parseInt(num(rest, "call")) : -1;
            ci = rest.contains("\"ci\":") ? Integer.parseInt(num(rest, "ci")) : -1;
            catt = rest.contains("\"catt\":") ? Integer.parseInt(num(rest, "catt")) : 0;
            par = rest.contains("\"par\":") ? Integer.parseInt(num(rest, "par")) : -1;
            act = rest.contains("\"act\":") ? Integer.parseInt(num(rest, "act")) : -1;
            forced = rest.contains("\"forced\":true");
            whole = rest.contains("\"cond\":{\"whole\":true}");
            final int n = rest.indexOf("\"need\":[");
            need = n < 0 ? null : rest.substring(n + 7, rest.indexOf(']', n) + 1);
        }

        String name() {
            return cb.substring(0, cb.indexOf('(')) + (step == null ? "" : "." + step);
        }

        @Override
        public String toString() {
            return line;
        }
    }

    /** The JSON object or list that begins at `at`, to the bracket that closes it (those inside strings skipped). */
    static String balanced(final String text, final int at) {
        int depth = 0;
        boolean str = false;
        for (int i = at; i < text.length(); i++) {
            final char ch = text.charAt(i);
            if (str) {
                if (ch == '\\') {
                    i++;
                } else if (ch == '"') {
                    str = false;
                }
            } else if (ch == '"') {
                str = true;
            } else if (ch == '[' || ch == '{') {
                depth++;
            } else if ((ch == ']' || ch == '}') && --depth == 0) {
                return text.substring(at, i + 1);
            }
        }
        throw new AssertionError("no end of the value at " + at + " of " + text);
    }

    /** The JSON value of the first field of this name. */
    static String field(final String text, final String key) {
        final int at = text.indexOf("\"" + key + "\":");
        AssertJUnit.assertTrue(key + " is in " + text, at >= 0);
        final int from = at + key.length() + 3;
        if (text.charAt(from) == '{' || text.charAt(from) == '[') {
            return balanced(text, from);
        }
        final Matcher m = Pattern.compile("[,}\\]]").matcher(text);
        AssertJUnit.assertTrue(text, m.find(from));
        return text.substring(from, m.start());
    }

    /** The first object of a record that begins with this card's id. */
    static String entity(final String rec, final Card c) {
        final int at = rec.indexOf("{\"e\":" + c.getId() + ",");
        AssertJUnit.assertTrue("card " + c + " is in " + rec, at >= 0);
        return balanced(rec, at);
    }

    /** The ability key a face-down spell's stack entry holds in its `face`: the spell's own. */
    protected String ownKey() {
        for (final String l : lines) {
            final Matcher m = Pattern.compile("\"face\":\\{\"ak\":\"([0-9a-f]{16})\"").matcher(l);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    /** The records that write the key `own` outside a `face` object, once for each place. */
    protected List<String> bare(final String own) {
        final List<String> out = new ArrayList<>();
        for (final String l : lines) {
            final Matcher m = Pattern.compile("(?<!\"face\":\\{)\"ak\":\"" + own + "\"").matcher(l);
            while (m.find()) {
                out.add(l);
            }
        }
        return out;
    }

    static String num(final String text, final String field) {
        final Matcher m = Pattern.compile("\"" + field + "\":(-?\\d+)").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    static Integer integer(final String text, final String field) {
        final String n = num(text, field);
        return n == null ? null : Integer.valueOf(n);
    }

    static String str(final String text, final String field) {
        final Matcher m = Pattern.compile("\"" + field + "\":\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(text);
        return m.find() ? m.group(1) : null;
    }

    /** The frame's records of one kind, whole. */
    protected List<String> records(final String kind) {
        V2Frame.flush();
        final List<String> out = new ArrayList<>();
        for (final String l : lines) {
            if (l.startsWith("{\"k\":\"" + kind + "\"")) {
                out.add(l);
            }
        }
        return out;
    }

    /** Every ask of the frame that is no priority ask, forced ones among them, in order. */
    protected List<Dec> decs() {
        final List<Dec> out = new ArrayList<>();
        for (final String l : records("dec")) {
            final Dec d = new Dec(l);
            if (!d.cb.startsWith("chooseSpellAbilityToPlay")) {
                out.add(d);
            }
        }
        return out;
    }

    protected List<Dec> decs(final String cb, final String step) {
        final List<Dec> out = new ArrayList<>();
        for (final Dec d : decs()) {
            if (d.cb.startsWith(cb) && (step == null || step.equals(d.step))) {
                out.add(d);
            }
        }
        return out;
    }

    /** The answer record of the ask at place `s`; null when the frame holds none. */
    protected String ret(final long s) {
        for (final String l : records("ret")) {
            if (l.startsWith("{\"k\":\"ret\",\"s\":" + s + ",")) {
                return l;
            }
        }
        return null;
    }

    /** The marks of one kind (`redo`, `undo`, `commit`). */
    protected List<String> marks(final String m) {
        final List<String> out = new ArrayList<>();
        for (final String l : records("mark")) {
            if (l.contains("\"m\":\"" + m + "\"")) {
                out.add(l);
            }
        }
        return out;
    }

    /** Ends the game's frame and reads the counters of its end record. After it nothing more is written. */
    protected Map<String, Integer> counters(final Game game) {
        if (counters != null) {
            return counters;
        }
        V2Frame.endGame(game, "stop", null, new ArrayList<>(), -1, game.getPhaseHandler().getTurn(), 0L);
        String end = null;
        for (final String l : lines) {
            if (l.startsWith("{\"k\":\"end\"")) {
                end = l;
            }
        }
        AssertJUnit.assertNotNull("the frame has an end record", end);
        final int from = end.indexOf("\"n\":{");
        final int to = end.indexOf("},\"faults\":");
        final Map<String, Integer> out = new LinkedHashMap<>();
        final Matcher m = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\":(-?\\d+)").matcher(end.substring(from + 4, to + 1));
        while (m.find()) {
            out.put(m.group(1), Integer.valueOf(m.group(2)));
        }
        counters = out;
        return out;
    }

    /** The tripwire of the bar: no decision of the seat's was the heuristic's outside a stamped row, the writer
     *  came to no error, and nothing was left unrepresented. Returns the counters for what else a test reads. */
    protected Map<String, Integer> noStock(final Game game) {
        final Map<String, Integer> n = counters(game);
        for (final String key : n.keySet()) {
            AssertJUnit.assertFalse("the heuristic decided for the seat: " + key + " in " + n,
                    key.startsWith("stock:"));
            AssertJUnit.assertFalse("a tracker or writer error: " + key + " in " + n,
                    key.startsWith("tracker_error") || key.startsWith("action_threw")
                            || (key.endsWith("_error") && !key.startsWith("fault")));
        }
        return n;
    }

    static int count(final Map<String, Integer> n, final String prefix) {
        int sum = 0;
        for (final Map.Entry<String, Integer> e : n.entrySet()) {
            if (e.getKey().startsWith(prefix)) {
                sum += e.getValue();
            }
        }
        return sum;
    }

    /**
     * What every frame must hold of the invocations (version 5, points 1 and 2), whatever the play: every ask
     * carries one; the ids count from 0 with none left out, in the order of their first asks; the asks of one are
     * of one callback, one attempt count and one parent, and their places count from 0; a parent is an earlier
     * invocation; every ask has its answer record; and a `redo` mark names an invocation that has asks, none of
     * them after the mark.
     */
    protected void assertCallsConsistent() {
        final Map<Integer, List<Dec>> byCall = new LinkedHashMap<>();
        int most = -1;
        for (final String l : records("dec")) {
            final Dec d = new Dec(l);
            AssertJUnit.assertTrue("an ask without an invocation: " + d.line, d.call >= 0 && d.ci >= 0);
            if (!byCall.containsKey(d.call)) {
                AssertJUnit.assertEquals("invocations are numbered in the order of their first asks: " + d.line,
                        most + 1, d.call);
                most = d.call;
                byCall.put(d.call, new ArrayList<>());
            }
            byCall.get(d.call).add(d);
            AssertJUnit.assertNotNull("an ask with no answer record: " + d.line, ret(d.s));
        }
        for (final Map.Entry<Integer, List<Dec>> en : byCall.entrySet()) {
            final List<Dec> ds = en.getValue();
            for (int i = 0; i < ds.size(); i++) {
                final Dec d = ds.get(i);
                AssertJUnit.assertEquals("the places in an invocation count from 0: " + d.line, i, d.ci);
                AssertJUnit.assertEquals("one callback an invocation: " + d.line, ds.get(0).cb, d.cb);
                AssertJUnit.assertEquals("one attempt count an invocation: " + d.line, ds.get(0).catt, d.catt);
                AssertJUnit.assertEquals("one parent an invocation: " + d.line, ds.get(0).par, d.par);
                AssertJUnit.assertTrue("a parent is an earlier invocation: " + d.line,
                        d.par == -1 || (d.par < d.call && byCall.containsKey(d.par)));
            }
        }
        for (final String m : marks("redo")) {
            final int call = Integer.parseInt(num(m, "call"));
            final long at = Long.parseLong(num(m, "s"));
            AssertJUnit.assertTrue("a redo of an invocation with no ask: " + m, byCall.containsKey(call));
            AssertJUnit.assertNotNull("a redo with no reason: " + m, str(m, "why"));
            for (final Dec d : byCall.get(call)) {
                AssertJUnit.assertTrue("an ask of a refused invocation after its redo: " + d.line + " / " + m,
                        d.s <= at);
            }
        }
    }

    protected String dumpDecs() {
        final StringBuilder sb = new StringBuilder();
        for (final String l : lines) {
            if (l.startsWith("{\"k\":\"dec\"")) {
                sb.append("\n  ").append(new Dec(l).line);
            } else if (l.startsWith("{\"k\":\"ret\"") || l.startsWith("{\"k\":\"mark\"")) {
                sb.append("\n  ").append(l);
            }
        }
        return sb.toString();
    }
}
