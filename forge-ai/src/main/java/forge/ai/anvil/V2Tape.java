package forge.ai.anvil;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameObject;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.cost.CostPart;
import forge.game.cost.PaymentDecision;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetChoices;

/**
 * What the heuristic decided in one play of its own road, and the answers it gives when the play is made again on
 * the model's road (interface version 7, points 5 to 7; {@link V2Replay} runs both).
 *
 * While it is written ({@link #capture}) the play runs on the heuristic's road and each decision is noted where the
 * heuristic holds it: an answer of a callback where the recorded seat's ask would take it, a part of a cost and a
 * mana source where the engine is about to pay with it, and the targets, their division and X once the ability
 * holds them. While it is read ({@link #replay}) the model's controller plays the same action, and each ask it puts
 * is answered with what was noted.
 *
 * Nothing is inferred. An ask no note answers, a noted choice the ask does not offer, and a refusal by the engine
 * end the replay with their reason ({@link Failed}).
 */
public final class V2Tape {

    /** The replay cannot go on. `why` is as the frame's mark writes it: a word, and after one colon a name. */
    static final class Failed extends RuntimeException {
        private static final long serialVersionUID = 1L;
        final String why;

        Failed(String why) {
            super(why, null, false, false);
            this.why = why;
            final V2Tape t = now;
            if (t != null && t.broken == null) {
                t.broken = why;
            }
        }

        /** The one beneath `t`, where the engine threw its own over it; null where there is none. */
        static Failed beneath(Throwable t) {
            for (Throwable c = t; c != null; c = c.getCause() == c ? null : c.getCause()) {
                if (c instanceof Failed) {
                    return (Failed) c;
                }
            }
            return null;
        }
    }

    /** One step of a payment, in the order the heuristic took it. */
    private static final class Pay {
        /** What it paid for: the action, or the mana source whose own cost it was. */
        SpellAbility payer;
        /** 'a': a mana ability; 'f': floating mana of a colour; 'l': life. */
        char kind;
        SpellAbility source;
        byte color;
        /** The colours chosen as the source resolved, in order; then those of the mana it made. */
        final ArrayDeque<Byte> chosen = new ArrayDeque<>();
        final List<Byte> made = new ArrayList<>();
        Integer x;
        boolean used;
    }

    private static final class Part {
        SpellAbility payer;
        String name;
        final List<Card> cards = new ArrayList<>();
        final List<Player> players = new ArrayList<>();
        boolean used;
    }

    /** The targets of one node of an ability. */
    private static final class Aim {
        SpellAbility node;
        Card host;
        int place;          // the count of targeting nodes above it
        final List<GameObject> targets = new ArrayList<>();
        final Map<GameObject, Integer> divided = new IdentityHashMap<>();
        int given;          // the targets an earlier step took (a Flagbearer first), moved to the front of `targets`
    }

    private static volatile V2Tape now;

    final Game g;
    final Player seat;
    private boolean reading;
    /** The first reason the play could not go on. The engine or a test may catch what was thrown and go on; the play
     *  is no replay all the same. */
    private String broken;
    private final Map<String, ArrayDeque<Object>> answers = new HashMap<>();
    private final List<Pay> pays = new ArrayList<>();
    private final ArrayDeque<Pay> open = new ArrayDeque<>();
    private final List<Part> parts = new ArrayList<>();
    private Part part;
    private final List<Aim> aims = new ArrayList<>();
    private final Map<Card, ManaCostShard> convoked = new HashMap<>();
    private final Map<SpellAbility, Integer> xs = new IdentityHashMap<>();
    private Integer x;
    /** An attack: whom each attacker attacks; a block: whom each blocker blocks. By card id. */
    private final Map<Integer, Object> declared = new HashMap<>();

    V2Tape(Game g, Player seat) {
        this.g = g;
        this.seat = seat;
    }

    // ------------------------------------------------------------------
    // which one is on

    /** The tape of `g` that is being written or read; null in play. */
    static V2Tape on(Game g) {
        V2Tape t = now;
        return t != null && t.g == g ? t : null;
    }

    /** Whether the heuristic's play under way in `g` is noted: its seat's callbacks are taken as asks are. */
    static boolean capturing(Game g) {
        V2Tape t = on(g);
        return t != null && !t.reading;
    }

    boolean reading() {
        return reading;
    }

    String broken() {
        return broken;
    }

    void capture() {
        reading = false;
        now = this;
    }

    void replay() {
        reading = true;
        open.clear();
        part = null;
        now = this;
    }

    static void off() {
        now = null;
    }

    // ------------------------------------------------------------------
    // writing: the hooks in the heuristic's payment. Each does nothing outside a noted play and inside a probe.

    private static V2Tape noting(SpellAbility sa) {
        V2Tape t = now;
        return t == null || t.reading || V2Probe.on() || sa == null || sa.getHostCard() == null
                || sa.getHostCard().getGame() != t.g ? null : t;
    }

    /** The heuristic is about to play the mana ability `source` toward the cost of `payer`. */
    public static void source(SpellAbility source, SpellAbility payer) {
        V2Tape t = noting(source);
        if (t != null) {
            Pay e = new Pay();
            e.payer = payer;
            e.kind = 'a';
            e.source = source;
            e.x = source.getXManaCostPaid();
            t.pays.add(e);
            t.open.push(e);
        }
    }

    /** What became of it: its mana is made, or its own cost could not be paid. */
    public static void sourced(SpellAbility source, boolean ok) {
        V2Tape t = noting(source);
        if (t == null || t.open.isEmpty() || t.open.peek().source != source) {
            return;
        }
        Pay e = t.open.pop();
        if (!ok) {
            t.pays.remove(e);
            return;
        }
        for (AbilityManaPart mp : source.getAllManaParts()) {
            if (mp.getLastManaProduced() != null) {
                for (Mana m : mp.getLastManaProduced()) {
                    e.made.add(m.getColor());
                }
            }
        }
    }

    /** Floating mana the heuristic put on the cost of `payer`: those of `spent` from `from` on. */
    public static void floated(SpellAbility payer, List<Mana> spent, int from) {
        V2Tape t = noting(payer);
        for (int i = from; t != null && i < spent.size(); i++) {
            Pay e = new Pay();
            e.payer = payer;
            e.kind = 'f';
            e.color = spent.get(i).getColor();
            t.pays.add(e);
        }
    }

    /** The heuristic paid a part of the cost of `payer` with life. */
    public static void life(SpellAbility payer) {
        V2Tape t = noting(payer);
        if (t != null) {
            Pay e = new Pay();
            e.payer = payer;
            e.kind = 'l';
            t.pays.add(e);
        }
    }

    /** The heuristic decided a part of a cost of `payer`. */
    public static void decided(SpellAbility payer, CostPart part, PaymentDecision d) {
        V2Tape t = noting(payer);
        if (t == null || d == null) {
            return;
        }
        Part e = new Part();
        e.payer = payer;
        e.name = V2CostDecision.name(part);
        e.cards.addAll(d.cards);
        if (d.players != null) {
            e.players.addAll(d.players);
        }
        t.parts.add(e);
    }

    // ------------------------------------------------------------------
    // writing: what the recorded seat and the runner note

    private static String slot(V2Ask a) {
        return a.cb + "|" + a.step;
    }

    /** The heuristic's answer of a callback, in the engine's kind. */
    void note(V2Ask a, Object answer) {
        if (a.cb.startsWith("chooseColor(") && answer instanceof Byte && a.sa != null) {
            for (Pay e : open) {
                if (same(e.source, a.sa)) {
                    e.chosen.add((Byte) answer);
                    return;
                }
            }
        }
        answers.computeIfAbsent(slot(a), k -> new ArrayDeque<>()).add(answer == null ? NOTHING : answer);
    }

    private static final Object NOTHING = new Object();
    private static final String MODES = "chooseModeForAbility(SpellAbility,List,int,int,boolean)";

    void convoked(Map<Card, ManaCostShard> by) {
        if (by != null) {
            convoked.putAll(by);
        }
    }

    /** An ability the play has put on the stack or resolved, its targets, division and X as it holds them. */
    void aimed(SpellAbility root0) {
        SpellAbility root = V2Opt.unwrap(root0);
        if (root.getApi() == ApiType.Charm && root.getChosenList() != null
                && answers.keySet().stream().noneMatch(k -> k.startsWith(MODES))) {
            // a spell an effect casts has the modes the heuristic weighed, and no callback asked for them
            answers.computeIfAbsent(MODES + "|null", k -> new ArrayDeque<>()).add(new ArrayList<>(root.getChosenList()));
        }
        int place = 0;
        for (SpellAbility n = root; n != null; n = n.getSubAbility()) {
            if (n.getXManaCostPaid() != null) {
                xs.put(n, n.getXManaCostPaid());
                x = x == null ? n.getXManaCostPaid() : x;
            }
            if (!n.usesTargeting()) {
                continue;
            }
            Aim e = new Aim();
            e.node = n;
            e.host = n.getHostCard();
            e.place = place++;
            TargetChoices tc = n.getTargets();
            for (GameObject o : tc) {
                e.targets.add(o);
                Integer v = tc.getDividedValue(o);
                if (v != null) {
                    e.divided.put(o, v);
                }
            }
            aims.add(e);
        }
    }

    void declared(Card who, Object whom) {
        declared.put(who.getId(), whom);
    }

    /** For a trace: what was noted of the payment, `*` where an ask has used it. */
    String trace() {
        final StringBuilder sb = new StringBuilder(" | paid");
        for (Pay e : pays) {
            sb.append(' ').append(e.used ? "*" : "").append(e.kind).append(e.source == null ? "" : e.source.getHostCard())
                    .append(e.made).append(e.kind == 'f' ? e.color : "").append(" for ").append(e.payer.getHostCard());
        }
        return sb.toString();
    }

    /** The cards of the board's declaration, for the one ask that takes them together. */
    void declaration(String cb, String step, List<Card> cards) {
        answers.computeIfAbsent(cb + "|" + step, k -> new ArrayDeque<>()).add(cards);
    }

    // ------------------------------------------------------------------
    // reading

    private static String name(String cb) {
        int at = cb.indexOf('(');
        return at < 0 ? cb : cb.substring(0, at);
    }

    static Failed failed(String how, String cb) {
        return new Failed(how + ":" + name(cb));
    }

    /**
     * The noted answer of an ask, as picks (a number ask's one value). `encode` reads an answer of the callback's
     * own kind. An ask with one legal answer uses up its note as any other, and is the one answer whatever it says.
     */
    List<Integer> answer(V2Ask a, Function<Object, List<Integer>> encode) {
        final int n = a.answers();
        final String earlier = broken;
        List<Integer> picks;
        try {
            picks = read(a, encode);
        } catch (Failed e) {
            if (n != 1) {
                throw e;
            }
            broken = earlier;       // one legal answer stands without a note
            picks = null;
        } catch (ClassCastException e) {
            picks = null;
        }
        if (n == 1) {
            return V2Answerer.only(a);
        }
        if (picks == null) {
            throw failed("unanswered", a.cb);
        }
        if (a.form.equals("number") ? !a.takes(null, (long) picks.get(0)) : !a.takes(picks, null)) {
            throw failed("not_offered", a.cb);
        }
        return picks;
    }

    private List<Integer> read(V2Ask a, Function<Object, List<Integer>> encode) {
        if (a.cb.equals(V2Pay.CB)) {
            return source(a);
        }
        if (a.cb.equals(V2CostAsks.CB)) {
            return cost(a, encode);
        }
        if (a.cb.equals(V2Targets.CB)) {
            return "divide".equals(a.step) ? divide(a) : aim(a);
        }
        if (a.cb.startsWith("announceRequirements(")) {
            return announced(a);
        }
        if (a.cb.startsWith("specifyManaCombo(")) {
            return combo(a);
        }
        if (a.cb.startsWith("chooseColorAllowColorless(") && a.host != null && convoked.containsKey(a.host)) {
            final byte pays = convoked.get(a.host).getColorMask();
            for (byte c : MagicColor.WUBRG) {
                if ((pays & c) != 0) {
                    final List<Integer> p = encode.apply(c);
                    if (p != null) {
                        return p;
                    }
                }
            }
            return encode.apply((byte) 0);      // it paid a generic part
        }
        if (a.cb.startsWith("chooseColor(") && a.sa != null
                || a.cb.startsWith("chooseColorAllowColorless(") && a.host != null) {
            final Pay e = a.sa != null ? active(a.sa) : active(a.host);
            if (e != null) {
                while (!e.chosen.isEmpty()) {
                    final List<Integer> p = encode.apply(e.chosen.poll());
                    if (p != null) {
                        return p;
                    }
                }
                for (int i = 0; i < e.made.size(); i++) {
                    final byte c = e.made.get(i);
                    final List<Integer> p = encode.apply(c == ManaAtom.COLORLESS ? (byte) 0 : c);
                    if (p != null) {
                        e.made.remove(i);
                        return p;
                    }
                }
                return null;
            }
        }
        if (a.cb.startsWith("declareAttackers(") && "defender".equals(a.step)
                || a.cb.startsWith("declareBlockers(") && "blocker".equals(a.step)) {
            final Object whom = declared.get(entity(a.subj));
            return whom == null ? "blocker".equals(a.step) ? List.of() : null : encode.apply(whom);
        }
        final ArrayDeque<Object> q = answers.get(slot(a));
        if (q == null || q.isEmpty()) {
            throw failed("unanswered", a.cb);
        }
        final Object o = q.poll();
        final List<Integer> p = encode.apply(o == NOTHING ? null : o);
        if (p == null) {
            throw failed("not_offered", a.cb);
        }
        return p;
    }

    /** The card a subject {@code {"e":id}} names. */
    private static int entity(String subj) {
        return Integer.parseInt(subj.substring(subj.indexOf(':') + 1, subj.length() - 1));
    }

    /** Whether two abilities are one: the same object, or one mana ability of one card, or, of two that make no
     *  mana, of one card (the cast is played as another object than the one the heuristic holds). */
    private boolean same(SpellAbility a0, SpellAbility b0) {
        final SpellAbility a = V2Opt.unwrap(a0);
        final SpellAbility b = V2Opt.unwrap(b0);
        if (a == b) {
            return true;
        }
        if (a == null || b == null || a.isManaAbility() != b.isManaAbility() || a.getHostCard() == null
                || !a.getHostCard().equals(b.getHostCard())) {
            return false;
        }
        return !a.isManaAbility() || String.valueOf(V2Opt.key(g, a)).equals(V2Opt.key(g, b));
    }

    /** The source last chosen that is `sa`, whose own asks these are. */
    private Pay active(SpellAbility sa) {
        for (Pay e : open) {
            if (same(e.source, sa)) {
                return e;
            }
        }
        return null;
    }

    /** The same by its card, where an ask names no ability (a land that reflects). */
    private Pay active(Card host) {
        for (Pay e : open) {
            if (host.equals(e.source.getHostCard())) {
                return e;
            }
        }
        return null;
    }

    private List<Integer> source(V2Ask a) {
        for (Pay e : pays) {
            if (e.used || !same(e.payer, a.sa)) {
                continue;
            }
            for (int i = 0; i < a.objs.size(); i++) {
                final V2Pay.Opt o = (V2Pay.Opt) a.objs.get(i);
                if (e.kind == 'l' ? o.kind == 'l' || o.kind == 'b' : e.kind == 'f' ? o.kind == 'f' && o.color == e.color
                        : o.kind == 'a' && o.take(ma -> same(ma, e.source))) {
                    e.used = true;
                    if (e.kind == 'a') {
                        open.push(e);
                    }
                    return List.of(i);
                }
            }
            if (e.kind == 'f') {
                e.used = true;      // a source's mana, which this road put on the cost as it was made
                continue;
            }
            throw failed("not_offered", a.cb);
        }
        throw failed("unanswered", a.cb);
    }

    /** The colours of `mask` a source makes where the engine would take the first of them without asking: the one
     *  the heuristic made with it, so that the mana spent is what the game's own play spends. */
    int makes(SpellAbility source, int mask) {
        final Pay e = reading ? active(source) : null;
        int made = 0;
        for (byte c : e == null ? List.<Byte>of() : e.made) {
            made |= c;
        }
        return Integer.bitCount(made) == 1 && (mask & made) != 0 ? made : mask;     // of more, each is asked for
    }

    /** The colours of a source's mana, one number for each colour ({@code specifyManaCombo}). */
    private List<Integer> combo(V2Ask a) {
        final Pay e = a.sa == null ? null : active(a.sa);
        if (e == null) {
            return null;
        }
        final String sy = a.subj.substring(a.subj.indexOf(":\"") + 2, a.subj.indexOf("\","));
        final byte color = MagicColor.fromName(sy);
        int n = 0;
        for (byte c : e.chosen.isEmpty() ? e.made : e.chosen) {
            n += c == color ? 1 : 0;
        }
        return List.of(n);
    }

    private List<Integer> announced(V2Ask a) {
        if (!"X".equals(a.q)) {
            return null;
        }
        if (a.sa != null && a.sa.isManaAbility()) {
            final Pay e = active(a.sa);
            return e == null || e.x == null ? null : List.of(e.x);
        }
        for (Map.Entry<SpellAbility, Integer> e : xs.entrySet()) {
            if (e.getKey() == a.sa) {
                return List.of(e.getValue());
            }
        }
        return x == null ? null : List.of(x);
    }

    /** A new part of a cost is about to be decided. */
    void nextPart() {
        part = null;
    }

    /** The picks of one step of a cost part: of the cards the heuristic pays it with, those not given yet. */
    private List<Integer> cost(V2Ask a, Function<Object, List<Integer>> encode) {
        final String named = a.step.substring(0, a.step.indexOf('.'));
        if (part == null || !part.name.equals(named)) {
            part = null;
            for (Part e : parts) {
                // a part that names its own cards is no ask, and may be of the same kind (craft: exile this, exile
                // another), so the part is the first that pays with something offered here
                if (!e.used && e.name.equals(named) && same(e.payer, a.sa)
                        && (e.cards.isEmpty() || a.objs == null || e.cards.stream().anyMatch(a.objs::contains))) {
                    e.used = true;
                    part = e;
                    break;
                }
            }
            if (part == null) {
                // forage asks for a Food before the graveyard, none of them where the heuristic exiles
                if (a.step.equals("CostForage.food") && a.min == 0
                        && parts.stream().anyMatch(e -> !e.used && e.name.equals(named) && same(e.payer, a.sa))) {
                    return List.of();
                }
                return null;
            }
        }
        if (a.form.equals("one")) {
            return part.players.isEmpty() ? null : encode.apply(part.players.remove(0));
        }
        final List<Integer> picks = new ArrayList<>();
        final List<Card> given = new ArrayList<>();
        for (Card c : part.cards) {
            if (picks.size() < a.max) {
                final int at = a.objs.indexOf(c);
                if (at >= 0) {
                    picks.add(at);
                    given.add(c);
                }
            }
        }
        if (picks.size() < a.max && given.size() < part.cards.size()) {
            throw failed("not_offered", a.cb);
        }
        part.cards.removeAll(given);
        return picks;
    }

    private Aim aimOf(SpellAbility node) {
        for (Aim e : aims) {
            if (e.node == node) {
                return e;
            }
        }
        int place = 0;
        for (SpellAbility up = node.getParent(); up != null; up = up.getParent()) {
            place += up.usesTargeting() ? 1 : 0;
        }
        for (Aim e : aims) {
            if (e.place == place && e.host != null && e.host.equals(node.getHostCard())) {
                return e;
            }
        }
        return null;
    }

    private List<Integer> aim(V2Ask a) {
        final Aim e = aimOf(a.sa);
        if (e == null) {
            throw failed("unanswered", a.cb);
        }
        final List<Integer> picks = new ArrayList<>();
        final List<GameObject> left = e.targets.subList(e.given, e.targets.size());
        final List<GameObject> taken = new ArrayList<>();
        for (GameObject t : left) {
            final int at = a.objs.indexOf(t);
            if (at >= 0 && taken.size() < a.max) {
                picks.add(at);
                taken.add(t);
            } else if (at < 0 && a.max >= left.size()) {
                throw new Failed("illegal");        // the rules do not let the ability be aimed so
            }
        }
        // What this step has no room for is a later step's: one of the Flagbearers is asked for before the rest.
        // Where none comes, the two roads' stacks are unlike.
        if (!a.takes(picks, null)) {
            throw new Failed("illegal");
        }
        final List<GameObject> after = new ArrayList<>(left);
        after.removeAll(taken);
        final List<GameObject> order = new ArrayList<>(taken);
        order.addAll(after);
        for (int i = 0; i < order.size(); i++) {
            e.targets.set(e.given + i, order.get(i));
        }
        e.given += taken.size();
        return picks;
    }

    private List<Integer> divide(V2Ask a) {
        final Aim e = aimOf(a.sa);
        final Integer v = e == null ? null : e.divided.get(a.objs.get(0));
        return v == null ? null : Arrays.asList(v);
    }
}
