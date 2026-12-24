package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;

import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaCostShard;
import forge.game.CardTraitBase;
import forge.game.Game;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.GameObject;
import forge.game.GameEntity;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardView;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.player.PlayerController;
import forge.game.player.PlayerController.BinaryChoiceType;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollectionView;

/**
 * The asks of a seat's callbacks, built in one place for the two controllers that put them (v2 interface, the
 * callback catalogue). A recorded heuristic seat ({@link V2Recorder}) is answered by the heuristic: the stock
 * answer is taken and written as picks, {@code by} stock. The model's seat ({@link V2Controller}) is answered by
 * its {@link V2Answerer}: the picks are taken and read back into the engine's own objects.
 *
 * Every method takes the stock answer as a supplier. The model's seat calls it only at a fault (contracts
 * 2.2.3): an ask the frame cannot hold or one with no legal answer. A fault is counted as
 * {@code fault:<callback>:<reason>} and the stock answer is applied once.
 *
 * An ask is built before the stock answer is taken, from the options as the engine handed them, and its
 * observation is the caller's, taken before anything moved.
 */
final class V2Asks {
    private final PlayerController pc;
    /** Who answers the seat; null for a recorded heuristic seat. */
    private final V2Answerer who;
    /** Set while the model's seat writes a fault: the stock answer is taken and written as a recorded seat's is,
     *  stamped `fault` with this reason (contracts 2.2.3). */
    private String faulting;

    V2Asks(PlayerController pc, V2Answerer who) {
        this.pc = pc;
        this.who = who;
    }

    private Game g() {
        return pc.getGame();
    }

    private Player me() {
        return pc.getPlayer();
    }

    int seat(Player p) {
        return g().getRegisteredPlayers().indexOf(p);
    }

    void count(String key) {
        V2Frame.count(g(), key);
    }

    String obs() {
        return V2Frame.snapshot(g());
    }

    /** Notes the objects a callback was given that the ask does not otherwise name (interface version 7, point 11);
     *  a null among them is left out. */
    static V2Ask given(V2Ask a, Object... objects) {
        List<Object> l = new ArrayList<>();
        for (Object o : objects) {
            if (o != null) {
                l.add(o);
            }
        }
        a.about = l;
        return a;
    }

    /** The players of a callback's list, each an object it was given. */
    static Object[] players(Iterable<Player> ps) {
        final List<Object> l = new ArrayList<>();
        if (ps != null) {
            for (Player p : ps) {
                l.add(p);
            }
        }
        return l.toArray();
    }

    V2Ask about(V2Ask a, SpellAbility sa) {
        if (sa != null) {
            SpellAbility u = V2Opt.unwrap(sa);
            a.sa = u;
            a.host = u.getHostCard();
            a.ak = V2Opt.key(g(), u);
        }
        return a;
    }

    // ------------------------------------------------------------------
    // who answers

    /**
     * Puts a built ask. `encode` reads an answer of the engine's kind into picks (for a number ask, the one
     * value), or null when the ask cannot hold it; `decode` reads picks back. `first`: a recorded seat's ask is
     * written before the stock answer is taken, which is right where the stock answer does more than choose
     * (a yes that plays, a trigger's preparation) and the ask carries no observation of its own.
     */
    private <T> T put(V2Ask a, boolean first, Supplier<T> stock, Function<T, List<Integer>> encode,
            Function<List<Integer>, T> decode) {
        final V2Tape on = V2Tape.on(g());
        if (on != null) {
            if (on.seat != me()) {
                // another seat is asked inside the action: a road run twice would ask it twice
                throw new V2Tape.Failed("other_seat");
            }
            if (!on.reading()) {
                // the heuristic's own road, noted before it is played again as the model's: nothing is written
                final T r = stock.get();
                if (nested == 0) {
                    on.note(a, r);
                }
                return r;
            }
        }
        if (judge != null && !stockAnswers()) {
            // a judged play (interface version 6, point 14): the judge answers, and nothing is written
            if (!a.form.equals("number") && a.opts.isEmpty()) {
                a.form = "set";
                a.min = 0;
                a.max = 0;
            }
            judge.seen(a);
            final int n = a.answers();
            if (n == 0) {
                throw new V2Judge.Stop("no_answer:" + a.cb);
            }
            return decode.apply(n == 1 ? V2Answerer.only(a) : judge.pick(a));
        }
        if (Census.loopTripped(g()) && !stockAnswers()) {
            // The game is capped for a loop (interface version 6, point 7). What the engine still asks of the seat
            // on its way out is given the least answer, as the stock seat's tripped hooks give the first option,
            // so that a loop which re-asks on an empty answer ends; it is written nowhere and asks no answerer.
            count("after_cap:" + a.cb);
            if (!a.form.equals("number") && a.opts.isEmpty()) {
                a.form = "set";
                a.min = 0;
                a.max = 0;
            }
            List<Integer> least = a.firstOpen();
            return least == null ? stock.get() : decode.apply(least);
        }
        if (stockAnswers()) {
            if (faulting != null) {
                a.by = "fault";
                a.why = faulting;
            }
            long s = first ? write(a) : -1;
            T r = stock.get();
            List<Integer> p = encode.apply(r);
            if (p == null) {
                count("unrepresented:" + a.cb);
            } else if (first) {
                answer(s, a, p);
            } else {
                answer(s = write(a), a, p);
            }
            walked(a, p, s);
            return r;
        }
        if (lost()) {
            return voided(stock);
        }
        if (!a.form.equals("number") && a.opts.isEmpty()) {
            a.form = "set";             // nothing to choose: the empty forced set, as the writer has it
            a.min = 0;
            a.max = 0;
        }
        exclude(a);
        int n = a.answers();
        if (n == 0 && tape != null) {
            throw V2Tape.failed("refused", a.cb);
        }
        if (n == 0) {
            count("no_answer:" + a.cb);
            count("rowless:" + a.cb);
            return fault(a.cb, "record", stock);
        }
        puts++;
        if (before != null) {
            before.accept(a.cb, n > 1);
        }
        long s = write(a);
        List<Integer> picks;
        if (tape != null) {
            // the heuristic's decision, given as the answer (interface version 7, points 5 to 7)
            a.forced = n == 1;
            picks = tape.answer(a, o -> encode.apply(V2Asks.<T>as(o)));
        } else if (n == 1) {
            a.forced = true;
            picks = V2Answerer.only(a);
        } else {
            a.by = who.by();
            picks = who.answer(g(), me(), a, s);
            if (picks == null) {
                return lost() ? voided(stock) : unanswered(s, a, who.fault(), stock, encode);
            }
            a.logp = who.logp();
            a.temp = who.temp();
            a.greedy = who.greedy();
        }
        answer(s, a, picks);
        walked(a, picks, s);
        if (after != null) {
            after.accept(a.cb, n > 1);
        }
        return decode.apply(picks);
    }

    @SuppressWarnings("unchecked")
    private static <T> T as(Object o) {
        return (T) o;
    }

    /** What answers the seat while the heuristic's play is made again on the model's road ({@link V2Replay}); null
     *  in play. */
    V2Tape tape;

    /** The engine refused what a replay gave it: the replay ends. Nothing in play. */
    void replayRefused(String cb) {
        if (tape != null) {
            throw V2Tape.failed("refused", cb);
        }
    }

    /** How deep the seat is in a stock answer whose own callbacks are no asks: the single picks the heuristic's set
     *  is made of (interface version 7, point 7). */
    private int nested;

    /** The stock answer of a set, whose single picks are not asked beside it. */
    private <T> Supplier<T> whole(Supplier<T> stock) {
        return () -> {
            nested++;
            try {
                return stock.get();
            } finally {
                nested--;
            }
        };
    }

    /** Whether a callback of the recorded seat is part of a set that is asked whole. */
    boolean nested() {
        return nested > 0;
    }

    /**
     * An ask the answerer did not answer (contracts 2.2.3): the stock answer is applied once, and the ask's row
     * is stamped `fault` with the reason. The ask is in the frame already, as the server was sent it. A step of
     * a declaration has no stock answer of its own: the whole declaration is then the stock one, with this
     * reason.
     */
    private <T> T unanswered(long s, V2Ask a, String why, Supplier<T> stock, Function<T, List<Integer>> encode) {
        a.by = "fault";
        a.why = why == null ? "invalid_reply" : why;
        T r;
        unwritten++;
        try {
            r = stock.get();
        } catch (StepFault e) {
            // the step has no stock answer: its row says who failed it and holds no answer (version 5, point 4)
            e.why = a.why;
            V2Frame.answer(g(), s, a, null, null);
            walked(a, null, s);
            throw e;
        } finally {
            unwritten--;
        }
        count("fault:" + a.cb + ":" + a.why);
        List<Integer> p = encode.apply(r);
        if (p != null && a.out.contains(a.form.equals("number") ? p : a.canon(p))) {
            // the heuristic gave an answer a failed prefix excludes: it is played, and it is no answer of the ask
            count("fault_excluded:" + a.cb);
            p = null;
            V2Frame.answer(g(), s, a, null, null);
        } else if (p == null) {
            // the stock answer is none the ask can hold: the row says who failed it and holds no answer
            count("unrepresented:" + a.cb);
            V2Frame.answer(g(), s, a, null, null);
        } else {
            answer(s, a, p);
        }
        walked(a, p, s);
        return r;
    }

    // ------------------------------------------------------------------
    // failed prefixes (interface version 6, point 1)

    /** The scopes of failed prefixes open now, innermost first: the open action's and a re-asked invocation's. */
    private final java.util.ArrayDeque<V2Excl> scopes = new java.util.ArrayDeque<>();

    /** A scope opened by {@link #enter}: every ask of the seat until it closes is a step of its path. */
    final class Scope implements AutoCloseable {
        final V2Excl ex;

        Scope(V2Excl ex) {
            this.ex = ex;
        }

        @Override
        public void close() {
            scopes.remove(ex);
        }
    }

    Scope enter(V2Excl ex) {
        scopes.push(ex);
        return new Scope(ex);
    }

    /** A scope of an invocation the engine judges whole and the seat is asked again for. It excludes nothing in
     *  a judged play or where the heuristic answers. */
    Scope excl() {
        return enter(new V2Excl(judge != null || stockAnswers()));
    }

    /** The undo point's proof puts a refusal of its own into the attempt: every open scope is told. */
    void injected() {
        for (V2Excl ex : scopes) {
            ex.injected();
        }
    }

    /** The answers excluded at `a` by every open scope go into its `out`. Where they would leave it no answer,
     *  which the scopes' own propagation prevents for each alone, the ask is offered whole and counted. */
    private void exclude(V2Ask a) {
        if (scopes.isEmpty()) {
            return;
        }
        final String id = V2Excl.id(a);
        for (V2Excl ex : scopes) {
            List<List<Integer>> o = ex.outAt(id);
            if (o == null) {
                count("prefix_mismatch:" + a.cb);
                ex.drop();
                continue;
            }
            for (List<Integer> x : o) {
                if (!a.out.contains(x)) {
                    a.out.add(x);
                }
            }
        }
        if (!a.out.isEmpty() && a.answers() == 0) {
            count("out_exhausted_at_ask:" + a.cb);
            a.out.clear();
        }
        if (!a.out.isEmpty()) {
            count("out:" + a.cb);
        }
    }

    /** The attempt of a re-asked invocation was refused whole: its prefix is excluded from the attempts that
     *  follow. True where no answer is left that the engine has not refused, and nothing is asked again. */
    boolean refusedIn(Scope sc, String cb) {
        return refusedIn(sc, cb, false);
    }

    /** The same, `last` where the caller asks no more after this refusal and its action is undone: the refused
     *  attempt is then the outer scopes' last step, so their exclusion names it and not the choice before it,
     *  which other answers here could still follow (Reverse Engineer's fifth stranding set; checker B's N4, 12-21).
     *  Where this scope is exhausted no answer here stands, and the failure is the step before, as ever. */
    boolean refusedIn(Scope sc, String cb, boolean last) {
        // the refused attempt's steps are on every scope outside this one too: they are taken off there, so an
        // outer exclusion holds the steps that stood and matches the replay that skips the refused attempt
        final int n = sc.ex.steps();
        sc.ex.fail();
        for (V2Excl outer : scopes) {
            if (outer != sc.ex && (!last || sc.ex.exhausted)) {
                outer.forget(n);
            }
        }
        if (sc.ex.exhausted) {
            count("exhausted:" + cb);
            return true;
        }
        return false;
    }

    /** `a` was answered with `ans` (null: its row holds none) at frame place `s`: a step of every open scope. */
    private void walked(V2Ask a, List<Integer> ans, long s) {
        if (scopes.isEmpty()) {
            return;
        }
        final boolean choice = !a.forced && "model".equals(a.by);
        for (V2Excl ex : scopes) {
            ex.record(a, ans, choice, s);
        }
    }

    /** The path's length in each open scope now, for {@link #blameBefore}. */
    java.util.Map<V2Excl, Integer> stepsNow() {
        java.util.Map<V2Excl, Integer> at = new java.util.IdentityHashMap<>();
        for (V2Excl ex : scopes) {
            at.put(ex, ex.steps());
        }
        return at;
    }

    /** The failure to come lies before the steps taken since `at` ({@link #stepsNow}), in every scope then open. */
    void blameBefore(java.util.Map<V2Excl, Integer> at) {
        for (java.util.Map.Entry<V2Excl, Integer> e : at.entrySet()) {
            e.getKey().blameBefore(e.getValue());
        }
    }

    /** Whether the seat's answerer has lost its server, so that the game is void. */
    boolean lost() {
        return who != null && who.lost() != null;
    }

    private int voiding;

    /** Whether the heuristic is unwinding a void game for the model's seat just now. */
    boolean atVoid() {
        return voiding > 0;
    }

    /**
     * The game is void (a deadline's expiry, a lost stream: no fault, by the ruling of 12-19). It is ended, and
     * what the engine still asks of the seat on its way out is answered by the heuristic and written nowhere.
     * Called at every ask: an undo of the action the loss fell in puts the game's own flags back.
     */
    <T> T voided(Supplier<T> stock) {
        endVoid();
        voiding++;
        try {
            return stock.get();
        } finally {
            voiding--;
        }
    }

    void endVoid() {
        Game g = g();
        // Counted once a game (interface version 6, point 13): an undo of the action the loss fell in puts the
        // cap reason back, and the next ask voids the game again, but the frame stays shut across the undo.
        if (!"wire_void".equals(g.getAnvilCapReason()) && !V2Frame.isShut(g)) {
            // by the kind of loss alone: what follows the first colon is the transport's own words
            String how = String.valueOf(who.lost());
            count("wire_void:" + (how.indexOf(':') < 0 ? how : how.substring(0, how.indexOf(':'))));
        }
        g.setAnvilCapReason("wire_void");
        V2Frame.shut(g);
        if (!g.isGameOver()) {
            g.setGameOver(forge.game.GameEndReason.Draw);
        }
    }

    /** The stock answer of a fault that is asked outside `put` (the priority ask's), counted as a fault's. */
    <T> T asFault(Supplier<T> stock) {
        if (tape != null) {
            throw V2Tape.failed("unanswered", "fault");
        }
        unwritten++;
        try {
            return stock.get();
        } finally {
            unwritten--;
        }
    }

    /** The stock answer, taken once and kept: what a recorded seat's helper reads its picks from, and what a
     *  callback hands back so that the engine gets the heuristic's own object. */
    static final class Once<T> implements Supplier<T> {
        private final Supplier<? extends T> from;
        private boolean has;
        private T value;

        Once(Supplier<? extends T> from) {
            this.from = from;
        }

        @Override
        public T get() {
            if (!has) {
                value = from.get();
                has = true;
            }
            return value;
        }

        boolean taken() {
            return has;
        }
    }

    /** A recorded seat's stock answer is taken before its ask is built, as the heuristic's choice can write
     *  into what the options are read from (a spell's targets), and the frame holds the options as they then
     *  stand. The model's seat takes none. */
    private <T> Once<T> first(Supplier<? extends T> stock) {
        Once<T> once = stock instanceof Once ? cast(stock) : new Once<T>(stock);
        if (stockAnswers()) {
            once.get();
        }
        return once;
    }

    @SuppressWarnings("unchecked")
    private static <T> Once<T> cast(Supplier<? extends T> stock) {
        return (Once<T>) stock;
    }

    /** A recorded seat's ask and answer, written as they are. */
    void written(V2Ask a, List<Integer> picks) {
        answer(write(a), a, picks);
    }

    /** A fault of the model's seat that has no row: the stock answer, once, counted by callback and reason. */
    private <T> T fault(String cb, String why, Supplier<T> stock) {
        if (tape != null) {
            throw V2Tape.failed("unanswered", cb);
        }
        count("fault:" + cb + ":" + why);
        unwritten++;
        try {
            return stock.get();
        } finally {
            unwritten--;
        }
    }

    private int unwritten;

    /** Whether the heuristic is answering a fault of the model's seat just now. */
    boolean atFault() {
        return who != null && (faulting != null || unwritten > 0);
    }

    /** Runs `callback` again as a fault: the stock answer is applied and written, stamped with the reason. */
    <T> T faulted(String cb, String why, Supplier<T> callback) {
        if (tape != null) {
            throw V2Tape.failed("refused", cb);
        }
        count("fault:" + cb + ":" + why);
        faulting = why;
        try {
            return callback.get();
        } finally {
            faulting = null;
        }
    }

    /** Whether the stock answer is what is applied: a recorded seat, or the model's seat at a fault. */
    boolean stockAnswers() {
        return who == null || faulting != null;
    }

    /** An ask the frame cannot hold. A recorded seat's is counted and not written; the model's is a fault. */
    private <T> T unheld(String cb, Supplier<T> stock) {
        if (tape != null) {
            throw V2Tape.failed("unanswered", cb);
        }
        if (judge != null && !stockAnswers()) {
            throw new V2Judge.Stop("unheld:" + cb);     // a judged play takes no heuristic answer
        }
        if (stockAnswers()) {
            count("unrepresented:" + cb);
            return stock.get();
        }
        count("rowless:" + cb);         // a fault with no row: the faults read sets it beside the stamped rows
        return fault(cb, "record", stock);
    }

    // ------------------------------------------------------------------
    // calls: one invocation of a callback, which may be several asks (interface version 5, points 1 and 2)

    /** One invocation of a callback that puts several asks. Its id is taken when its first ask is written. */
    final class Call implements AutoCloseable {
        final String cb;
        final int att;
        int id = -1;
        int ci;
        int par = -1;

        Call(String cb, int att) {
            this.cb = cb;
            this.att = att;
        }

        @Override
        public void close() {
            calls.remove(this);
        }
    }

    private final java.util.ArrayDeque<Call> calls = new java.util.ArrayDeque<>();

    /** Opens an invocation of `cb`: the asks of that callback written until it is closed are its asks, in order.
     *  An ask of another callback beneath it (a colour a source makes, a cost a source has) is its own. */
    Call call(String cb) {
        return call(cb, 0);
    }

    /** `att`: how often this invocation was refused whole and asked again. */
    Call call(String cb, int att) {
        Call c = new Call(cb, att);
        calls.push(c);
        return c;
    }

    /** Opens `c` again, so that asks put after a helper closed it are still its asks (a division that follows
     *  the targets it divides among); null opens a new invocation of `cb`. */
    Call reopen(Call c, String cb) {
        if (c == null) {
            return call(cb);
        }
        calls.push(c);
        return c;
    }

    /** The invocation was refused whole (or a step of it faulted): its asks so far stand as asked, and what is
     *  asked after is a new invocation. */
    boolean redo(Call c, String why) {
        replayRefused(c.cb);
        if (c.id >= 0) {
            V2Frame.redo(g(), me(), c.id, c.att, why);
            return true;
        }
        return false;
    }

    /** The attempts a declaration made before the stock one that a fault put in its place. */
    private int stockAtt;

    private long write(V2Ask a) {
        a.readsHidden = readsHidden && (stockAnswers() || tape != null);   // a replay's answers are the heuristic's
        Call c = calls.peek();
        final boolean joins = c != null && c.cb.equals(a.cb);
        // the invocation it was made inside: the nearest open one beneath that has put an ask
        int par = -1;
        for (Call up : calls) {
            if (!(joins && up == c) && up.id >= 0) {
                par = up.id;
                break;
            }
        }
        if (joins) {
            if (c.id < 0) {
                c.id = V2Frame.newCall(g());
                c.par = par;
            }
            a.call = c.id;
            a.ci = c.ci++;
            a.catt = c.att;
            a.par = c.par;
        } else {
            a.par = par;
        }
        return V2Frame.ask(g(), me(), a);
    }

    /** Who answers the seat's asks in a judged play (interface version 6, point 14); null in play. */
    V2Judge.Pick judge;

    /** What the model's seat runs before each of its asks is put, with whether the ask is a choice (it has more
     *  than one answer): the name a refusal is counted under. */
    java.util.function.BiConsumer<String, Boolean> before;
    /** What the model's seat runs once an ask of its own is written and answered, with whether it was a choice:
     *  the undo point's proof injects there (interface version 6, point 13). */
    java.util.function.BiConsumer<String, Boolean> after;
    /** The asks of the model's seat so far, forced ones among them. */
    int puts;

    /** A yes or no that decides a payment or a play, with what the payment needs where it is mana. Where
     *  `canYes` is false the payment cannot be made: the seat has no decision, nothing is asked and the answer
     *  is no. */
    boolean decide(String cb, SpellAbility sa, String need, boolean canYes, BooleanSupplier stock) {
        return decide(cb, sa, null, need, canYes, stock);
    }

    /** The same about a subject: the creature whose attack or block is paid for. */
    boolean decide(String cb, SpellAbility sa, String subj, String need, boolean canYes, BooleanSupplier stock,
            Object... given) {
        if (!canYes && !stockAnswers() && !lost()) {
            count("cannot_pay:" + cb);
            return false;
        }
        V2Ask a = given(about(V2Ask.yesNo(cb), sa), given);
        a.subj = subj;
        a.need = need;
        return yesNo(a, stock);
    }

    /** A step of the model's seat whose options its caller wrote: the picks, by place. It has no stock answer of
     *  its own, so a fault of it is a {@link StepFault} for its caller. */
    List<Integer> step(V2Ask a) {
        return put(a, false, V2Asks.<List<Integer>>noStock(), r -> r, p -> p);
    }

    int stepNumber(V2Ask a) {
        cut(a);
        return put(a, false, V2Asks.<Integer>noStock(), r -> List.of(r), p -> p.get(0));
    }

    private void answer(long s, V2Ask a, List<Integer> picks) {
        if (a.form.equals("number")) {
            V2Frame.answer(g(), s, a, null, picks.get(0));
        } else {
            V2Frame.answer(g(), s, a, picks, null);
        }
    }

    // ------------------------------------------------------------------
    // the forms

    boolean yesNo(V2Ask a, BooleanSupplier stock) {
        return put(a, true, () -> stock.getAsBoolean(), r -> List.of(r ? 1 : 0), p -> p.get(0) == 1);
    }

    /** The widest range a number ask states (contracts 2.1.3: the fork gives a finite maximum). The engine gives
     *  the largest integer for a cost that may be paid any number of times, and a seat that answered with it
     *  would have the engine add the cost that often. The payable maximum comes with the payability check. */
    static final int NUMBER_SPAN = Integer.getInteger("anvil.v2.number.span", 99);

    /** A stock answer of no number (the heuristic cancels an announcement): a recorded seat's ask and a fault's
     *  row are then written with no answer, as an answer outside the range is (interface version 6, point 6). */
    static final int NONE = Integer.MIN_VALUE;

    /** A range wider than the span is cut to it, unless its top is the bound's own; a cut is a truncation and the
     *  ask carries it (interface version 6, point 2), with the reason its caller gave where it gave one. */
    private void cut(V2Ask a) {
        if (!a.bounded && (long) a.hi - a.lo > NUMBER_SPAN) {
            a.hi = a.lo + NUMBER_SPAN;
            count("number_cut:" + a.cb);
            a.trunc = a.cutWhy != null ? a.cutWhy : "span";
            count("trunc:" + a.trunc);
        }
    }

    int number(V2Ask a, IntSupplier stock) {
        if (a.hi < a.lo) {
            // the engine asks with no number in range (casualty X with no creature: a maximum of the least int);
            // no answer is the seat's, nothing is written, and the engine's own answer stands (smoke of 12-20)
            count("number_empty:" + a.cb);
            return stock.getAsInt();
        }
        cut(a);
        // A stock answer outside the range the ask states is not written clamped (version 5, point 12): a
        // recorded seat's ask is then not written, and a fault's row holds no answer. The ask is written once
        // the stock answer is known, which a number's never changes the game before.
        return put(a, false, () -> stock.getAsInt(), r -> {
            if (r == NONE) {
                count("number_none:" + a.cb);      // the heuristic announced nothing: no number is written
                return null;
            }
            if (r < a.lo || r > a.hi) {
                count("number_outside:" + a.cb);
                return null;
            }
            return List.of(r);
        }, p -> p.get(0));
    }

    String entity(Object o) {
        if (o instanceof Card) {
            if (((Card) o).getZone() == null) {
                return null;        // a card in no zone is no card of the observation: the ask is not written
            }
            return V2Opt.card((Card) o);
        }
        if (o instanceof Player) {
            return V2Opt.player(seat((Player) o));
        }
        return null;
    }

    /** The places in `options` of `chosen`, in the order chosen; null when one is not there. */
    static List<Integer> places(List<?> options, Iterable<?> chosen, boolean repeat) {
        List<Integer> out = new ArrayList<>();
        if (chosen == null) {
            return out;
        }
        for (Object c : chosen) {
            int at = -1;
            for (int i = 0; i < options.size(); i++) {
                if ((options.get(i) == c || options.get(i).equals(c)) && (repeat || !out.contains(i))) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                return null;
            }
            out.add(at);
        }
        return out;
    }

    private boolean entities(V2Ask a, List<?> options) {
        a.objs = options;
        for (Object o : options) {
            String e = entity(o);
            if (e == null) {
                return false;
            }
            a.opts.add(e);
        }
        return true;
    }

    private static <T> List<T> at(List<T> options, List<Integer> picks) {
        List<T> out = new ArrayList<>();
        for (int i : picks) {
            out.add(options.get(i));
        }
        return out;
    }

    /** One of a list of cards or players, with `none` first when optional. */
    <T> T one(String cb, String obs, List<T> options, boolean optional, SpellAbility sa, Supplier<T> stock0) {
        return one(cb, null, null, false, obs, options, optional, sa, stock0);
    }

    /** The same as a step of a callback that is several asks, about a subject and judged whole or not. */
    <T> T one(String cb, String step, String subj, boolean whole, String obs, List<T> options,
            boolean optional, SpellAbility sa, Supplier<T> stock0, Object... given) {
        Once<T> stock = first(stock0);
        V2Ask a = given(about(new V2Ask(cb, "one"), sa), given);
        a.step = step;
        a.subj = subj;
        a.whole = whole;
        a.obs = obs;
        if (optional) {
            a.opts.add(V2Opt.lit("none"));
        }
        if (!entities(a, options)) {
            return unheld(cb, stock);
        }
        int shift = optional ? 1 : 0;
        return put(a, false, stock, chosen -> {
            if (chosen == null) {
                return !optional && !options.isEmpty() ? null : a.opts.isEmpty() ? List.of() : List.of(0);
            }
            List<Integer> p = places(options, List.of(chosen), false);
            return p == null ? null : List.of(p.get(0) + shift);
        }, p -> p.isEmpty() || p.get(0) < shift ? null : options.get(p.get(0) - shift));
    }

    /** Some of a list of cards or players, in pick order. */
    <T> List<T> set(String cb, String step, String obs, List<T> options, int min, int max, SpellAbility sa,
            String subj, boolean whole, Supplier<? extends Iterable<? extends T>> stock0) {
        return set(cb, step, obs, options, min, max, sa, subj, whole, null, stock0);
    }

    /** The same, with what a payment's set pays toward (`need`, a payment ask's list of identities). */
    <T> List<T> set(String cb, String step, String obs, List<T> options, int min, int max, SpellAbility sa,
            String subj, boolean whole, String need, Supplier<? extends Iterable<? extends T>> stock0,
            Object... given) {
        Once<Iterable<? extends T>> stock = first(stock0);
        V2Ask a = about(V2Ask.set(cb, Math.max(0, Math.min(min, options.size())),
                Math.max(0, Math.min(max, options.size()))), sa);
        given(a, given);
        a.need = need;
        a.obs = obs;
        a.step = step;
        a.subj = subj;
        a.whole = whole;
        if (!entities(a, options)) {
            return list(unheld(cb, stock));
        }
        return put(a, false, () -> V2Asks.<T>list(stock.get()), chosen -> {
            List<Integer> p = places(options, chosen, false);
            return p == null || p.size() < a.min || p.size() > a.max ? null : p;
        }, p -> at(options, p));
    }

    /** All of a list of cards or players, in an order. */
    <T> List<T> order(String cb, String step, String obs, List<T> options, SpellAbility sa,
            Supplier<? extends Iterable<? extends T>> stock0, Object... given) {
        Once<Iterable<? extends T>> stock = first(stock0);
        V2Ask a = given(about(new V2Ask(cb, "order"), sa), given);
        a.obs = obs;
        a.step = step;
        if (!entities(a, options)) {
            return list(unheld(cb, stock));
        }
        a.min = options.size();
        a.max = options.size();
        return put(a, false, () -> V2Asks.<T>list(stock.get()), chosen -> {
            List<Integer> p = places(options, chosen, false);
            return p == null || p.size() != options.size() ? null : p;
        }, p -> at(options, p));
    }

    /**
     * Abilities, as one, a set or an order. Options alike in everything the frame holds are one option, and a
     * pick of it is the first of them.
     */
    List<SpellAbility> abilities(String cb, String form, String obs, List<SpellAbility> options, int min, int max,
            boolean rep, SpellAbility sa, Supplier<? extends Iterable<? extends SpellAbility>> stock0) {
        return abilities(cb, form, obs, options, min, max, rep, sa, -1, null, stock0);
    }

    /** The same, `weight` what each option takes of `budget` (interface version 7, point 12); null: no budget. */
    private List<SpellAbility> abilities(String cb, String form, String obs, List<SpellAbility> options, int min,
            int max, boolean rep, SpellAbility sa, int budget, java.util.function.ToIntFunction<SpellAbility> weight,
            Supplier<? extends Iterable<? extends SpellAbility>> stock0) {
        Once<Iterable<? extends SpellAbility>> stock = first(stock0);
        Game g = g();
        V2Ask a = about(new V2Ask(cb, form), sa);
        a.obs = obs;
        List<V2Opt.Built> built = new ArrayList<>();
        for (SpellAbility o : options) {
            built.add(V2Opt.build(g, me(), o, false));
        }
        List<V2Opt.Built> merged = V2Opt.merge(g, built, form.equals("order"));
        for (V2Opt.Built b : merged) {
            a.opts.add(b.json());
        }
        int n = merged.size();
        a.rep = rep;
        if (form.equals("order")) {
            a.min = n;
            a.max = n;
        } else if (form.equals("set")) {
            a.min = Math.max(0, rep ? min : Math.min(min, n));
            a.max = Math.max(a.min, rep ? max : Math.min(max, n));
        }
        if (weight != null && n > 0) {
            a.budget = budget;
            a.weights = new int[n];
            for (int i = 0; i < n; i++) {
                a.weights[i] = weight.applyAsInt(merged.get(i).sa);
            }
        }
        return put(a, false, () -> V2Asks.<SpellAbility>list(stock.get()), chosen -> {
            List<Integer> p = new ArrayList<>();
            for (SpellAbility c : chosen) {
                int at = V2Opt.indexOf(g, me(), merged, c);
                if (at < 0 || (!rep && p.contains(at))) {
                    return null;
                }
                p.add(at);
            }
            if (form.equals("one") ? p.size() != 1 && n > 0 : form.equals("order") ? p.size() != n
                    : p.size() < a.min || p.size() > a.max) {
                return null;
            }
            if (!a.within(p)) {
                count("budget_over:" + cb);     // a recorded heuristic's own answer: it is played and not written
                return null;
            }
            return a.opts.isEmpty() ? List.of() : p;
        }, p -> {
            List<SpellAbility> out = new ArrayList<>();
            for (int i : p) {
                out.add(merged.get(i).sa);
            }
            return out;
        });
    }

    /** One replacement effect or static ability. Options alike in everything the frame holds are one option. */
    <T extends CardTraitBase> T trait(String cb, String tag, List<T> options0, Supplier<T> stock0) {
        // an option names its card, which can be on its way out of a library that another seat searches
        List<Card> hosts = new ArrayList<>();
        for (T t : options0) {
            if (t.getHostCard() != null && !hosts.contains(t.getHostCard())) {
                hosts.add(t.getHostCard());
            }
        }
        String obs = obs(hosts, null);
        List<T> options = new ArrayList<>(options0);
        Once<T> stock = first(stock0);
        V2Ask a = new V2Ask(cb, "one");
        a.obs = obs;
        List<String> seen = new ArrayList<>();
        List<T> firsts = new ArrayList<>();
        List<Integer> place = new ArrayList<>();
        for (T t : options) {
            String o = V2Opt.trait(g(), t, tag);
            String same = V2Opt.same(o);
            int at = seen.indexOf(same);
            if (at >= 0) {
                count("options_merged");    // alike in everything the frame holds: one option
            } else {
                at = seen.size();
                seen.add(same);
                firsts.add(t);
                a.opts.add(o);
            }
            place.add(at);
        }
        return put(a, false, stock, r -> {
            for (int i = 0; i < options.size(); i++) {
                if (options.get(i) == r) {
                    return List.of(place.get(i));
                }
            }
            return a.opts.isEmpty() ? List.of() : null;
        }, p -> p.isEmpty() ? null : firsts.get(p.get(0)));
    }

    private static final String[] COLOR_NAMES = {"W", "U", "B", "R", "G"};

    private static List<Byte> colors(ColorSet set, V2Ask a, boolean colorless) {
        List<Byte> out = new ArrayList<>();
        for (int i = 0; i < MagicColor.WUBRG.length; i++) {
            if (set == null || set.hasAnyColor(MagicColor.WUBRG[i])) {
                out.add(MagicColor.WUBRG[i]);
                a.opts.add(V2Opt.sym("color", COLOR_NAMES[i]));
            }
        }
        if (colorless) {
            out.add((byte) 0);
            a.opts.add(V2Opt.sym("color", "C"));
        }
        return out;
    }

    /** One colour of a set, with colourless as an option where the engine allows it. */
    byte color(String cb, SpellAbility sa, Card host, ColorSet set, boolean colorless, Supplier<Byte> stock0) {
        String obs = obs();
        Once<Byte> stock = first(stock0);
        V2Ask a = about(new V2Ask(cb, "one"), sa);
        a.obs = obs;
        if (host != null) {
            a.host = host;
        }
        List<Byte> opts = colors(set, a, colorless);
        Byte r = put(a, false, stock, c -> opts.contains(c) ? List.of(opts.indexOf(c)) : null,
                p -> p.isEmpty() ? (byte) 0 : opts.get(p.get(0)));
        return r;
    }

    /** Some colours of a set. */
    ColorSet colors(String cb, SpellAbility sa, int min, int max, ColorSet set, Supplier<ColorSet> stock0) {
        String obs = obs();
        Once<ColorSet> stock = first(stock0);
        V2Ask a = about(V2Ask.set(cb, 0, 0), sa);
        a.obs = obs;
        List<Byte> opts = colors(set, a, false);
        a.min = Math.max(0, Math.min(min, opts.size()));
        a.max = Math.max(a.min, Math.min(max, opts.size()));
        return put(a, false, stock, r -> {
            List<Integer> picks = new ArrayList<>();
            for (int i = 0; i < opts.size(); i++) {
                if (r != null && r.hasAnyColor(opts.get(i))) {
                    picks.add(i);
                }
            }
            return picks.size() < a.min || picks.size() > a.max ? null : picks;
        }, p -> {
            byte mask = 0;
            for (int i : p) {
                mask |= opts.get(i);
            }
            return ColorSet.fromMask(mask);
        });
    }

    /** One of a vocabulary the engine publishes: a counter type, a card type. Options of one name are one. */
    <T> T symbol(String cb, String sp, Collection<T> options, SpellAbility sa, Supplier<T> stock0, Object... given) {
        String obs = obs();
        Once<T> stock = first(stock0);
        V2Ask a = given(about(new V2Ask(cb, "one"), sa), given);
        a.obs = obs;
        List<String> names = new ArrayList<>();
        List<T> firsts = new ArrayList<>();
        for (T o : options) {
            String n = String.valueOf(o);
            if (!names.contains(n)) {
                names.add(n);
                firsts.add(o);
                a.opts.add(V2Opt.sym(sp, n));
            }
        }
        return put(a, false, stock, r -> {
            int at = r == null ? -1 : names.indexOf(String.valueOf(r));
            return at < 0 ? names.isEmpty() ? List.of() : null : List.of(at);
        }, p -> p.isEmpty() ? null : firsts.get(p.get(0)));
    }

    /** One of a list of numbers the engine names. */
    int numberOf(String cb, SpellAbility sa, List<Integer> options, IntSupplier stock0, Object... given) {
        String obs = obs();
        Once<Integer> stock = first(() -> stock0.getAsInt());
        V2Ask a = given(about(new V2Ask(cb, "one"), sa), given);
        a.obs = obs;
        List<Integer> distinct = new ArrayList<>();
        for (Integer o : options) {
            if (!distinct.contains(o)) {
                distinct.add(o);
                a.opts.add(V2Opt.num(o));
            }
        }
        return put(a, false, stock, r -> distinct.contains(r) ? List.of(distinct.indexOf(r)) : null,
                p -> distinct.get(p.get(0)));
    }

    /**
     * The top cards of a library, arranged: the set kept on top, then the order of those, then, where the engine
     * orders them, the order of the rest. An order is asked over the cards in id order.
     */
    ImmutablePair<CardCollection, CardCollection> arrange(String cb, CardCollection topN, boolean orderRest,
            Supplier<ImmutablePair<CardCollection, CardCollection>> stock) {
        List<Card> opts = list(topN);
        if (!opts.isEmpty() && opts.get(0).getZone() != null) {
            shown(opts, ZoneType.Library, seat(opts.get(0).getZone().getPlayer()), "look");
        }
        String obs = obs();
        try (Call call = call(cb)) {
            return arrange(cb, opts, obs, orderRest, stock);
        }
    }

    private ImmutablePair<CardCollection, CardCollection> arrange(String cb, List<Card> opts, String obs,
            boolean orderRest, Supplier<ImmutablePair<CardCollection, CardCollection>> stock) {
        // the stock answer is taken once, at the first step that wants it, and serves the steps that follow
        Once<ImmutablePair<CardCollection, CardCollection>> once = new Once<>(stock);
        List<Card> top = set(cb, "keep", obs, opts, 0, opts.size(), null, null, false,
                () -> once.get() == null ? new ArrayList<Card>() : V2Asks.<Card>list(once.get().getLeft()));
        if (who != null && once.taken()) {
            V2Frame.arranger(g(), seat(me()));
            return once.get();          // a fault at the first step: the stock arrangement, whole
        }
        List<Card> rest = new ArrayList<>();
        if (once.taken()) {
            rest = once.get() == null ? rest : list(once.get().getRight());
        } else {
            for (Card c : opts) {
                if (!top.contains(c)) {
                    rest.add(c);
                }
            }
        }
        if (top.size() > 1) {
            List<Card> asTaken = top;
            top = order(cb, "order", null, byId(top), null, () -> asTaken);
        }
        if (orderRest && rest.size() > 1) {
            List<Card> asTaken = rest;
            rest = order(cb, "order", null, byId(rest), null, () -> asTaken);
        }
        V2Frame.arranger(g(), seat(me()));
        return once.taken() ? once.get() : ImmutablePair.of(new CardCollection(top), new CardCollection(rest));
    }

    private static List<Card> byId(List<Card> cards) {
        List<Card> sorted = new ArrayList<>(cards);
        sorted.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
        return sorted;
    }

    // ------------------------------------------------------------------
    // the callbacks, by the catalogue's names. Each takes what the ask is built from and the stock answer; what
    // it returns is the stock answer itself where that was taken, and the answerer's picks as the engine's
    // objects otherwise.

    boolean mulliganKeepHand(Player firstPlayer, BooleanSupplier stock) {
        return yesNo(given(V2Ask.yesNo("mulliganKeepHand(Player,int)"), firstPlayer), stock);
    }

    /** The search whose last ask for a card the seat answered with none, and that ask. */
    private SpellAbility declined;
    private long declinedAt;

    boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, Card cardToShow, BooleanSupplier stock) {
        if (mode == PlayerActionConfirmMode.ChangeZoneGeneral && sa != null && declined == sa
                && declinedAt == V2Frame.lastAsk(g())) {
            // The engine asks whether a declined search is really over, and on a no asks for the card again without
            // end. The seat has just answered that it takes none, so nothing is asked. The heuristic always says yes.
            declined = null;
            return true;
        }
        V2Ask a = about(V2Ask.yesNo("confirmAction(SpellAbility,PlayerActionConfirmMode,String,List,Card,Map)"), sa);
        a.q = mode == null ? null : String.valueOf(mode);
        if (cardToShow != null) {
            a.obs = obs(List.of(cardToShow), null);     // the engine shows the seat this card with the question
        }
        return yesNo(given(a, cardToShow), stock);
    }

    boolean confirmTrigger(WrappedAbility wrapper, BooleanSupplier stock) {
        return yesNo(about(V2Ask.yesNo("confirmTrigger(WrappedAbility)"), wrapper), stock);
    }

    boolean confirmReplacementEffect(SpellAbility effectSA, GameEntity affected, BooleanSupplier stock) {
        return yesNo(given(about(V2Ask.yesNo(
                "confirmReplacementEffect(ReplacementEffect,SpellAbility,GameEntity,String)"), effectSA), affected),
                stock);
    }

    boolean payCostToPreventEffect(SpellAbility sa, Iterable<Player> allPayers, BooleanSupplier stock) {
        final String cb = "payCostToPreventEffect(Cost,SpellAbility,boolean,FCollectionView)";
        // a recorded seat's yes pays inside this answer: what the payment asks is made inside the call (O-208)
        try (Call call = call(cb)) {
            return yesNo(given(about(V2Ask.yesNo(cb), sa), players(allPayers)), stock);
        }
    }

    /** The cost of a creature's attack or block; the recorded seat's yes pays inside the answer, as above. */
    boolean payCombatCost(Card card, SpellAbility sa, BooleanSupplier stock) {
        final String cb = "payCombatCost(Card,Cost,SpellAbility,String)";
        try (Call call = call(cb)) {
            final V2Ask a = about(V2Ask.yesNo(cb), sa);
            a.subj = card == null ? null : "{\"e\":" + card.getId() + "}";
            return yesNo(a, stock);
        }
    }

    boolean playSaFromPlayEffect(SpellAbility tgtSA, BooleanSupplier stock) {
        final V2Ask a = about(V2Ask.yesNo("playSaFromPlayEffect(SpellAbility)"), tgtSA);
        if (a.host != null) {
            a.obs = obs(List.of(a.host), null);         // the seat is to play this card
        }
        return yesNo(a, stock);
    }

    /** `params`: the overload that takes a map of parameters. */
    boolean chooseBinary(boolean params, SpellAbility sa, BinaryChoiceType kindOfChoice, BooleanSupplier stock) {
        V2Ask a = about(V2Ask.yesNo(params ? "chooseBinary(SpellAbility,String,BinaryChoiceType,Map)"
                : "chooseBinary(SpellAbility,String,BinaryChoiceType,Boolean)"), sa);
        a.q = String.valueOf(kindOfChoice);
        return yesNo(a, stock);
    }

    boolean willPutCardOnTop(Card c, BooleanSupplier stock) {
        V2Ask a = V2Ask.yesNo("willPutCardOnTop(Card)");
        a.host = c;
        return yesNo(a, stock);
    }

    /** `params`: the overload that takes a map of parameters. */
    int chooseNumber(boolean params, SpellAbility sa, int min, int max, IntSupplier stock) {
        return number(about(V2Ask.number(params ? "chooseNumber(SpellAbility,String,int,int,Map)"
                : "chooseNumber(SpellAbility,String,int,int)", min, max), sa), stock);
    }

    int chooseNumber(SpellAbility sa, List<Integer> options, Player relatedPlayer, IntSupplier stock) {
        return numberOf("chooseNumber(SpellAbility,String,List,Player)", sa, options, stock, relatedPlayer);
    }

    /** The count of a keyword's cost: the engine gives no maximum, and the ask's is the most the seat's mana
     *  can pay beside the ability's own cost, where the payability bound says (O-072). */
    int chooseNumberForKeywordCost(SpellAbility sa, forge.game.cost.Cost cost, int max, IntSupplier stock) {
        final int read0 = V2Judge.free() && !V2Judge.collecting() ? -1 : V2Opt.most(g(), me(), sa, cost);
        final int read = V2Judge.plant("kw") && read0 > 0 ? read0 - 1 : read0;     // planted: one fewer
        final int most = V2Judge.free() ? -1 : read;    // the audit of the cuts reads it and does not apply it
        if (most >= 0 && most < max) {
            count("number_bound");
            max = most;
        }
        final V2Ask ask = about(V2Ask.number(
                "chooseNumberForKeywordCost(SpellAbility,Cost,KeywordInterface,String,int)", 0, max), sa);
        if (V2Judge.collecting()) {
            ask.boundHi = read;         // the judge answers the bound's top and one past it
        }
        final int n = number(ask, stock);
        if (read >= 0 && n > read) {
            V2Judge.cut("keyword_count:" + n + " above " + read);
        }
        return n;
    }

    Player chooseStartingPlayer(Supplier<Player> stock) {
        return one("chooseStartingPlayer(boolean)", obs(), new ArrayList<Player>(g().getRegisteredPlayers()), false,
                null, stock);
    }

    <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal,
            SpellAbility sa, boolean isOptional, Player targetedPlayer, Supplier<T> stock) {
        // the headings the engine puts between the kinds of source it lists are no source: they are not offered
        // (interface version 7, point 14; ChooseSourceEffect asks again for a heading, so none is an answer)
        List<T> options = new ArrayList<>();
        for (T o : optionList) {
            if (!(o instanceof Card && ((Card) o).getZone() == null && ((Card) o).getName().startsWith("--"))) {
                options.add(o);
            }
        }
        String obs = obs(options, delayedReveal);
        Once<T> once = new Once<>(stock);
        if (stockAnswers()) {
            once.get();     // the options are read once the heuristic has answered, as they were recorded
        }
        return one("chooseSingleEntityForEffect(FCollectionView,DelayedReveal,SpellAbility,String,boolean,Player,Map)",
                null, null, false, obs, options, isOptional, sa, once, targetedPlayer);
    }

    Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
            CardCollection fetchList, DelayedReveal delayedReveal, boolean isOptional, Supplier<Card> stock) {
        String obs = obs(fetchList, delayedReveal);
        Card c = one("chooseSingleCardForZoneChange(ZoneType,List,SpellAbility,CardCollection,DelayedReveal,String,"
                + "boolean,Player)", null, null, false, obs, V2Asks.<Card>list(fetchList), isOptional, sa, stock,
                destination);
        chosenFor(destination, origin, c == null ? List.of() : List.of(c));
        declined = c == null ? sa : null;
        declinedAt = V2Frame.lastAsk(g());
        return c;
    }

    /** The seat chose these cards for a zone: where they go from a library back into it, the effect shuffles and then
     *  puts them in a known place, and the seat still knows where they are (interface version 7, point 3). */
    void chosenFor(ZoneType destination, List<ZoneType> origin, Iterable<Card> chosen) {
        if (judge == null && destination == ZoneType.Library && origin != null && origin.contains(ZoneType.Library)
                && chosen != null) {
            V2Frame.placing(g(), seat(me()), chosen);
        }
    }

    private SpellAbility oneAbility(String cb, List<SpellAbility> options, SpellAbility sa,
            Supplier<SpellAbility> stock) {
        String obs = obs();
        Once<SpellAbility> once = new Once<>(stock);
        List<SpellAbility> r = abilities(cb, "one", obs, new ArrayList<>(options), 1, 1, false, sa,
                () -> once.get() == null ? null : List.of(once.get()));
        return once.taken() ? once.get() : r.isEmpty() ? null : r.get(0);
    }

    SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, Supplier<SpellAbility> stock) {
        return oneAbility("chooseSingleSpellForEffect(List,SpellAbility,String,Map)", spells, sa, stock);
    }

    SpellAbility getAbilityToPlay(List<SpellAbility> abilities, Supplier<SpellAbility> stock) {
        return oneAbility("getAbilityToPlay(Card,List,ITriggerEvent)", abilities, null, stock);
    }

    ReplacementEffect chooseSingleReplacementEffect(List<ReplacementEffect> possible,
            Supplier<ReplacementEffect> stock) {
        return trait("chooseSingleReplacementEffect(List)", "R", possible, stock);
    }

    StaticAbility chooseSingleStaticAbility(List<StaticAbility> possible, Supplier<StaticAbility> stock) {
        return trait("chooseSingleStaticAbility(List)", "S", possible, stock);
    }

    byte chooseColor(SpellAbility sa, ColorSet colors, Supplier<Byte> stock) {
        return color("chooseColor(String,SpellAbility,ColorSet)", sa, null, colors, false, stock);
    }

    byte chooseColorAllowColorless(Card card, ColorSet colors, Supplier<Byte> stock) {
        return chooseColorAllowColorless(card, colors, true, stock);
    }

    /** `colorless`: whether colourless is an option (a convoked card pays as colourless only where a generic part is
     *  left; interface version 7, point 15). */
    byte chooseColorAllowColorless(Card card, ColorSet colors, boolean colorless, Supplier<Byte> stock) {
        return color("chooseColorAllowColorless(String,Card,ColorSet)", null, card, colors, colorless, stock);
    }

    ColorSet chooseColors(SpellAbility sa, int min, int max, ColorSet options, Supplier<ColorSet> stock) {
        return colors("chooseColors(String,SpellAbility,int,int,ColorSet)", sa, min, max, options, stock);
    }

    CounterType chooseCounterType(List<CounterType> options, SpellAbility sa, Supplier<CounterType> stock) {
        return symbol("chooseCounterType(List,SpellAbility,String,Map)", "counter", new ArrayList<>(options), sa, stock);
    }

    String chooseSomeType(SpellAbility sa, Collection<String> validTypes, Supplier<String> stock) {
        return symbol("chooseSomeType(String,SpellAbility,Collection,boolean)", "type", new ArrayList<>(validTypes), sa,
                stock);
    }

    /** What a permanent gets protection from: one of the names the effect lists. */
    String chooseProtectionType(SpellAbility sa, List<String> choices, Supplier<String> stock) {
        return symbol("chooseProtectionType(SpellAbility,List)", "protection", new ArrayList<>(choices), sa, stock);
    }

    /** A set of cards: the stock answer itself where it was taken, the picks as a collection otherwise. */
    private <R extends Iterable<Card>> R cards(String cb, String obs, List<Card> options, int min, int max,
            SpellAbility sa, Supplier<R> stock, Function<List<Card>, R> made, Object... given) {
        Once<R> once = new Once<>(stock);
        List<Card> picked = set(cb, null, obs, options, min, max, sa, null, false, null, once, given);
        return once.taken() ? once.get() : made.apply(picked);
    }

    CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn,
            Supplier<CardCollectionView> stock) {
        String obs = obs();
        return cards("tuckCardsViaMulligan(CardCollectionView,int)", obs, V2Asks.<Card>list(hand), cardsToReturn,
                cardsToReturn, null, stock, CardCollection::new);
    }

    <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max,
            DelayedReveal delayedReveal, SpellAbility sa, Player targetedPlayer, Supplier<List<T>> stock) {
        String obs = obs(optionList, delayedReveal);
        Once<List<T>> once = new Once<>(whole(stock));
        List<T> picked = set("chooseEntitiesForEffect(FCollectionView,int,int,DelayedReveal,SpellAbility,String,Player,"
                + "Map)", null, obs, new ArrayList<T>(optionList), min, max, sa, null, false, null, once,
                targetedPlayer);
        return once.taken() ? once.get() : picked;
    }

    CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, int min, int max,
            boolean isOptional, Supplier<CardCollectionView> stock) {
        String cb = "chooseCardsForEffect(CardCollectionView,SpellAbility,String,int,int,boolean,Map)";
        String obs = obs(sourceList, null);
        List<Card> options = list(sourceList);
        if (!isOptional || min < 2 || upTo(sa)) {
            return cards(cb, obs, options, isOptional ? 0 : min, max, sa, stock, CardCollection::new);
        }
        // An optional choice of two or more is none or a count the engine takes (interface version 7, point 14; The
        // Mimeoplasm exiles two cards or none): a yes or no whether to choose, and on a yes the set with the
        // engine's own least count.
        Once<CardCollectionView> once = new Once<>(stock);
        if (stockAnswers()) {
            int n = once.get() == null ? 0 : once.get().size();
            if (n > 0 && (n < min || n > max)) {
                count("all_or_none_short");
                count("unrepresented:" + cb);
                return once.get();
            }
        }
        if (options.size() < min) {
            count("all_or_none_few");       // no legal count is there to choose: none, and nothing is asked
            return stockAnswers() ? once.get() : new CardCollection();
        }
        V2Ask a = about(V2Ask.yesNo("confirmAction(SpellAbility,PlayerActionConfirmMode,String,List,Card,Map)"), sa);
        a.q = String.valueOf(PlayerActionConfirmMode.OptionalChoose);
        a.obs = obs;
        boolean yes = yesNo(a, () -> once.get() != null && !once.get().isEmpty());
        if (!yes || once.taken() && !stockAnswers()) {
            return once.taken() ? once.get() : new CardCollection();
        }
        return cards(cb, null, options, min, max, sa, once, CardCollection::new);
    }

    /** Whether an optional choice of cards is printed as "up to" a number, for which the scripts give the engine no
     *  least count of their own (Mount Doom, Bound): any smaller count is then an answer too. The choice's title
     *  says it where it has one, and the text of the ability otherwise. */
    private static boolean upTo(SpellAbility sa) {
        if (sa == null) {
            return false;
        }
        String said = sa.hasParam("ChoiceTitle") ? sa.getParam("ChoiceTitle")
                : sa.getRootAbility().getParamOrDefault("SpellDescription", "");
        return said.toLowerCase(java.util.Locale.ROOT).contains("up to");
    }

    /** The cards of a hand an effect has its player reveal. */
    CardCollectionView chooseCardsToRevealFromHand(int min, int max, CardCollectionView valid,
            Supplier<CardCollectionView> stock) {
        String obs = obs(valid, null);
        int most = Math.min(max, valid.size());
        return cards("chooseCardsToRevealFromHand(int,int,CardCollectionView)", obs, V2Asks.<Card>list(valid),
                Math.min(min, most), most, null, stock, CardCollection::new);
    }

    /** The abilities of an opening hand the seat uses before the first turn, in the order it picks them. */
    List<SpellAbility> chooseSaToActivateFromOpeningHand(List<SpellAbility> usable,
            Supplier<List<SpellAbility>> stock) {
        String obs = obs();
        Once<List<SpellAbility>> once = new Once<>(stock);
        List<SpellAbility> r = abilities("chooseSaToActivateFromOpeningHand(List)", "set", obs,
                new ArrayList<>(usable), 0, usable.size(), false, null, once);
        return once.taken() ? once.get() : r;
    }

    /** Which target of a spell an effect changes: one of the objects the spell targets. Two nodes of the spell
     *  that target one object are not told apart by an id, and there the heuristic answers. */
    Pair<SpellAbilityStackInstance, GameObject> chooseTarget(SpellAbility sa,
            List<Pair<SpellAbilityStackInstance, GameObject>> all,
            Supplier<Pair<SpellAbilityStackInstance, GameObject>> stock) {
        String cb = "chooseTarget(SpellAbility,List)";
        // a spell or an ability that is a target is shown as its card
        List<Object> objects = new ArrayList<>();
        for (Pair<SpellAbilityStackInstance, GameObject> t : all) {
            Object shown = t.getValue() instanceof SpellAbility ? ((SpellAbility) t.getValue()).getHostCard()
                    : t.getValue();
            if (objects.contains(shown)) {
                return unheld(cb, stock);
            }
            objects.add(shown);
        }
        String obs = obs();
        Once<Pair<SpellAbilityStackInstance, GameObject>> once = new Once<>(stock);
        Object r = one(cb, obs, objects, false, sa, () -> {
            int at = all.indexOf(once.get());
            return at < 0 ? null : objects.get(at);
        });
        if (once.taken()) {
            return once.get();
        }
        int i = objects.indexOf(r);
        return i < 0 ? null : all.get(i);
    }

    /** One of the card faces an effect offers, by its name. */
    forge.card.ICardFace chooseSingleCardFace(SpellAbility sa, List<forge.card.ICardFace> faces,
            Supplier<forge.card.ICardFace> stock) {
        List<String> names = new ArrayList<>();
        for (forge.card.ICardFace f : faces) {
            names.add(f.getName());
        }
        String r = symbol("chooseSingleCardFace(SpellAbility,List,String)", "card", names, sa, () -> {
            forge.card.ICardFace f = stock.get();
            return f == null ? null : f.getName();
        });
        for (forge.card.ICardFace f : faces) {
            if (f.getName().equals(r)) {
                return f;
            }
        }
        return null;
    }

    /**
     * A card's name (interface version 6, point 8; v2-interface.md, "Card naming"), one of `names` as a symbol in
     * the space `card`. A fault, a void game and an answer outside the menu take the first name, counted, and never
     * the stock answer, which reads hidden cards. With no name to give the answer is the empty name, which names
     * nothing, counted.
     */
    /** A recorded seat's name ask: the heuristic's answer, written where the menu holds it (Neon's review of the
     *  build, N22). */
    String cardName(String cb, SpellAbility sa, List<String> names, Supplier<String> stock) {
        if (names.isEmpty()) {
            count("name_menu_empty:" + cb);
            return stock.get();
        }
        readsHidden = true;
        try {
            return symbol(cb, "card", names, sa, stock);
        } finally {
            readsHidden = false;
        }
    }

    /** The ask being built is answered by a heuristic that reads hidden cards (interface version 7, point 6). */
    private boolean readsHidden;

    String cardName(String cb, SpellAbility sa, List<String> names) {
        if (names.isEmpty()) {
            count("name_menu_empty:" + cb);
            return "";
        }
        String r;
        readsHidden = true;
        try {
            r = symbol(cb, "card", names, sa, () -> {
                count("name_fallback:" + cb);
                return names.get(0);
            });
        } finally {
            readsHidden = false;
        }
        return r == null ? names.get(0) : r;
    }

    /**
     * Which of two piles the seat takes (interface version 6, point 8), each shown as the effect shows it: a pile
     * face up by its cards, a pile face down by its count alone (the effect's FaceDown: True for both, One for the
     * first). The answer is the first pile or the second.
     */
    boolean chooseCardsPile(SpellAbility sa, CardCollectionView pile1, CardCollectionView pile2, String faceDown,
            BooleanSupplier stock) {
        final boolean down1 = "True".equals(faceDown) || "One".equals(faceDown);
        final boolean down2 = "True".equals(faceDown);
        List<Card> up = new ArrayList<>();
        if (!down1) {
            up.addAll(list(pile1));
        }
        if (!down2) {
            up.addAll(list(pile2));
        }
        for (Card c : up) {
            if (c.getZone() == null) {
                return unheld("chooseCardsPile(SpellAbility,CardCollectionView,CardCollectionView,String)",
                        first(() -> stock.getAsBoolean()));
            }
        }
        String obs = obs(up, null);
        V2Ask a = about(new V2Ask("chooseCardsPile(SpellAbility,CardCollectionView,CardCollectionView,String)",
                "one"), sa);
        a.obs = obs;
        a.opts.add(pile("pile1", pile1, down1));
        a.opts.add(pile("pile2", pile2, down2));
        return put(a, false, first(() -> stock.getAsBoolean()), r -> r == null ? null : List.of(r ? 0 : 1),
                p -> p.get(0) == 0);
    }

    private static String pile(String which, CardCollectionView cards, boolean down) {
        // the catalogue's row: a symbol in the space `pile`, with the pile's cards or, face down, its count beside it
        // (`cnt`; `n` is the count of options alike, which a pile is not)
        StringBuilder sb = new StringBuilder("{\"id\":{\"sy\":\"").append(which).append("\",\"sp\":\"pile\"},\"f\":{");
        if (down) {
            sb.append("\"cnt\":").append(cards.size());
        } else {
            sb.append("\"cards\":[");
            int i = 0;
            for (Card c : cards) {
                sb.append(i++ > 0 ? "," : "").append("{\"e\":").append(c.getId()).append('}');
            }
            sb.append(']');
        }
        return sb.append("}}").toString();
    }

    /**
     * The optional costs of a cast outside priority (an effect's cast: cascade, discover, a play effect; interface
     * version 6, point 5), asked as the listing asks them at priority: one option for each combination, the cast
     * with none of them among them, each written as the listing writes the way it plays, its optional costs named
     * in `occ`. A combination the payment cannot cover is not offered, counted; the cast with none always is. A
     * cast with more than four optional costs is offered with none and with all of them, and the ask carries
     * `trunc` (O-168).
     */
    List<forge.game.spellability.OptionalCostValue> chooseOptionalCosts(SpellAbility chosen,
            List<forge.game.spellability.OptionalCostValue> costs, java.util.function.Predicate<SpellAbility> payable,
            Supplier<List<forge.game.spellability.OptionalCostValue>> stock) {
        String cb = "chooseOptionalCosts(SpellAbility,List)";
        String obs = obs();
        V2Ask a = about(new V2Ask(cb, "one"), chosen);
        a.obs = obs;
        final int n = costs.size();
        final boolean cut = n > V2Opt.MAX_OPTIONAL;
        final List<Integer> masks = new ArrayList<>();
        for (int mask = 0; mask < (1 << n); mask = cut && mask == 0 ? (1 << n) - 1 : mask + 1) {
            List<forge.game.spellability.OptionalCostValue> pick = optionalPick(costs, mask);
            SpellAbility v = forge.game.GameActionUtil.addOptionalCosts(chosen, pick);
            v.setActivatingPlayer(me());
            if (mask != 0 && !payable.test(v)) {
                count("optional_cost_closed");
                continue;
            }
            masks.add(mask);
            a.opts.add(V2Opt.build(g(), me(), v, false).json());
        }
        if (cut) {
            a.trunc = "optional_costs";
            count("optional_costs_capped");
        }
        return put(a, false, first(stock), r -> {
            if (r == null) {
                return null;
            }
            int mask = 0;
            for (forge.game.spellability.OptionalCostValue v : r) {
                int at = costs.indexOf(v);
                if (at < 0) {
                    return null;
                }
                mask |= 1 << at;
            }
            int at = masks.indexOf(mask);
            return at < 0 ? null : List.of(at);
        }, p -> optionalPick(costs, masks.get(p.get(0))));
    }

    private static List<forge.game.spellability.OptionalCostValue> optionalPick(
            List<forge.game.spellability.OptionalCostValue> costs, int mask) {
        List<forge.game.spellability.OptionalCostValue> out = new ArrayList<>();
        for (int i = 0; i < costs.size(); i++) {
            if ((mask & (1 << i)) != 0) {
                out.add(costs.get(i));
            }
        }
        return out;
    }

    /** The cards of the seat's hand it splices onto a spell (interface version 6, point 5). */
    List<Card> chooseCardsForSplice(SpellAbility sa, List<Card> cards, Supplier<List<Card>> stock) {
        return cards("chooseCardsForSplice(SpellAbility,List)", obs(cards, null), new ArrayList<>(cards), 0,
                cards.size(), sa, stock, ArrayList::new);
    }

    /** How much of a reduction that may be taken in part is taken (interface version 6, point 5). */
    int chooseNumberForCostReduction(SpellAbility sa, int min, int max, IntSupplier stock) {
        return number(about(V2Ask.number("chooseNumberForCostReduction(SpellAbility,int,int)", min, max), sa), stock);
    }

    /** Whether an optional static applies: an optional mana conversion (North Star), an optional count, an
     *  alternative assignment of combat damage (interface version 6, point 5). */
    boolean confirmStaticApplication(Card hostCard, BooleanSupplier stock) {
        V2Ask a = V2Ask.yesNo("confirmStaticApplication(Card,PlayerActionConfirmMode,String,String)");
        a.host = hostCard;
        return yesNo(a, stock);
    }

    /** The keyword an effect gives, of those it offers. */
    String chooseKeywordForPump(List<String> options, SpellAbility sa, Card tgtCard, Supplier<String> stock) {
        return symbol("chooseKeywordForPump(List,SpellAbility,String,Card)", "keyword", new ArrayList<>(options), sa,
                stock, tgtCard);
    }

    CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection validCards, int min, int max,
            DelayedReveal delayedReveal, Supplier<CardCollection> stock) {
        String obs = obs(validCards, delayedReveal);
        return cards("chooseCardsToDiscardFrom(Player,SpellAbility,CardCollection,int,int,DelayedReveal)", obs,
                V2Asks.<Card>list(validCards), min, max, sa, stock, CardCollection::new, p);
    }

    CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard, Supplier<CardCollectionView> stock) {
        String obs = obs();
        return cards("chooseCardsToDiscardToMaximumHandSize(int)", obs,
                V2Asks.<Card>list(me().getCardsIn(ZoneType.Hand)), numDiscard, numDiscard, null, stock,
                CardCollection::new);
    }

    CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets,
            Supplier<CardCollectionView> stock) {
        String obs = obs();
        return cards("choosePermanentsToSacrifice(SpellAbility,int,int,CardCollectionView,String)", obs,
                V2Asks.<Card>list(validTargets), min, max, sa, stock, CardCollection::new);
    }

    CardCollectionView chooseCardsToDelve(int genericAmount, CardCollection grave,
            Supplier<CardCollectionView> stock) {
        String obs = obs();
        return cards("chooseCardsToDelve(int,CardCollection)", obs, V2Asks.<Card>list(grave), 0, genericAmount, null,
                stock, CardCollection::new);
    }

    /** A recorded seat's alone: the answer is cards and the mana each pays, and the frame holds the cards. */
    Map<Card, ManaCostShard> chooseCardsForConvokeOrImprovise(SpellAbility sa, CardCollectionView untappedCards,
            Supplier<Map<Card, ManaCostShard>> stock) {
        String obs = obs();
        List<Card> opts = list(untappedCards);
        Map<Card, ManaCostShard> r = stock.get();
        if (V2Tape.capturing(g())) {
            V2Tape.on(g()).convoked(r);
        }
        set("chooseCardsForConvokeOrImprovise(SpellAbility,ManaCost,CardCollectionView,boolean,boolean,Integer)", null,
                obs, opts, 0, opts.size(), sa, null, false, () -> r == null ? null : r.keySet());
        return r;
    }

    List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, int num,
            Supplier<List<SpellAbility>> stock) {
        String obs = obs();
        Once<List<SpellAbility>> once = new Once<>(whole(stock));
        // exactly `num` of them, as the engine asks a person (PlayerControllerHuman): an answer of fewer makes the
        // effect do nothing, or lets a seat take none of the choices an opponent's effect puts to it
        List<SpellAbility> r = abilities("chooseSpellAbilitiesForEffect(List,SpellAbility,String,int,Map)", "set", obs,
                new ArrayList<>(spells), num, num, false, sa, once);
        return once.taken() ? once.get() : r;
    }

    List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num,
            boolean allowRepeat, Supplier<List<AbilitySub>> stock) {
        String obs = obs();
        List<SpellAbility> opts = new ArrayList<SpellAbility>(possible);
        // Modes that each cost a part of one total (pawprints): the engine gives the count alone and tests no total,
        // so the budget is the ask's, and at a fault of the model's seat the heuristic's modes past it are left out
        // (its last optional pass does not read the total). A recorded heuristic's answer is played as it is.
        final boolean paws = sa.hasParam("Pawprint");
        final int budget = paws ? AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("Pawprint"), sa) : -1;
        final java.util.function.ToIntFunction<SpellAbility> weight = !paws ? null
                : m -> m.hasParam("Pawprint") ? AbilityUtils.calculateAmount(m.getHostCard(), m.getParam("Pawprint"), m)
                        : 0;
        Once<List<AbilitySub>> once = new Once<>(who == null ? stock : () -> {
            final List<AbilitySub> chosen = stock.get();
            // the heuristic, asked for modes it had not weighed, has put them on the spell already (CharmAi), and
            // the engine puts the answer there again: they are taken off, or each mode would resolve twice
            sa.setSubAbility(null);
            if (chosen == null || !paws) {
                return chosen;
            }
            final List<AbilitySub> kept = new ArrayList<>();
            int left = budget;
            for (AbilitySub m : chosen) {
                final int w = weight.applyAsInt(m);
                if (w <= left) {
                    kept.add(m);
                    left -= w;
                }
            }
            if (kept.size() < chosen.size()) {
                count("budget_cut");
            }
            return kept;
        });
        // a stock answer of no mode is the heuristic's way to cancel: the ask's least count stands, and the answer,
        // which it does not hold, is counted and not written (interface version 7, bar line 18)
        List<SpellAbility> r = abilities("chooseModeForAbility(SpellAbility,List,int,int,boolean)", "set", obs,
                opts, min, num, allowRepeat, sa, budget, weight,
                () -> once.get() == null ? null : new ArrayList<SpellAbility>(once.get()));
        if (once.taken()) {
            return once.get();
        }
        List<AbilitySub> out = new ArrayList<>();
        for (SpellAbility m : r) {
            out.add((AbilitySub) m);
        }
        return out;
    }

    /** A list in the opposite order, as a new list; null for null. */
    static <T> List<T> turned(List<T> l) {
        if (l == null) {
            return null;
        }
        final List<T> out = new ArrayList<>(l);
        java.util.Collections.reverse(out);
        return out;
    }

    /** The order simultaneous abilities are put on the stack in, as the answer's convention has it on every seat:
     *  the first item of the answer resolves first (registry O-202). */
    List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs, Supplier<List<SpellAbility>> stock) {
        String obs = obs();
        List<SpellAbility> opts = new ArrayList<>(activePlayerSAs);
        Once<List<SpellAbility>> once = new Once<>(stock);
        List<SpellAbility> r = abilities("orderSimultaneousSa(List)", "order", obs, opts, opts.size(), opts.size(),
                false, null, once);
        return once.taken() ? once.get() : r;
    }

    CardCollectionView orderMoveToZoneList(CardCollectionView cards, ZoneType destination, SpellAbility source,
            Supplier<CardCollectionView> stock) {
        String obs = obs(cards, null);
        Once<CardCollectionView> once = new Once<>(stock);
        List<Card> r = order("orderMoveToZoneList(CardCollectionView,ZoneType,SpellAbility)", null, obs,
                V2Asks.<Card>list(cards), source, once, destination);
        V2Frame.ordered(g(), seat(me()), cards);
        return once.taken() ? once.get() : new CardCollection(r);
    }

    ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN,
            Supplier<ImmutablePair<CardCollection, CardCollection>> stock) {
        return arrange("arrangeForScry(CardCollection)", topN, true, stock);
    }

    ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN,
            Supplier<ImmutablePair<CardCollection, CardCollection>> stock) {
        return arrange("arrangeForSurveil(CardCollection)", topN, false, stock);
    }

    // ------------------------------------------------------------------
    // combat: a declaration is several asks and the engine judges it whole

    /** How often the model's seat is asked again for a declaration the engine refused, before the fault. */
    static final int REASKS = Integer.getInteger("anvil.v2.reasks", 4);

    /** A step of a declaration could not be put: the whole declaration is the stock one, as a fault. */
    static final class StepFault extends RuntimeException {
        private static final long serialVersionUID = 1L;
        /** The reason of the fault that raised it, where an answerer gave one. */
        String why;

        StepFault() {
            super("a step of a declaration has no stock answer of its own", null, false, false);
        }
    }

    static <T> Supplier<T> noStock() {
        return () -> {
            throw new StepFault();
        };
    }

    private static List<Card> byIdOf(Iterable<Card> cards) {
        return byId(V2Asks.<Card>list(cards));
    }

    /**
     * An attack: the set of attackers, then a defender for each attacker that has more than one (interface, point
     * 6). A recorded seat's is written from the heuristic's whole declaration. The model's seat declares step by
     * step; a declaration the engine refuses is taken out of the combat and counted, and the seat is asked again.
     */
    void declareAttackers(Player attacker, Combat combat, Runnable stock) {
        String cb = "declareAttackers(Player,Combat)";
        String obs = obs();
        List<Card> can = new ArrayList<>();
        for (Card c : attacker.getCreaturesInPlay()) {
            if (CombatUtil.canAttack(c)) {
                can.add(c);
            }
        }
        can = byId(can);
        List<GameEntity> defenders = new ArrayList<>(combat.getDefenders());
        if (stockAnswers()) {
            stock.run();
            List<Card> chosen = new ArrayList<>();
            for (Card c : combat.getAttackers()) {
                if (c.getController() == attacker) {
                    chosen.add(c);
                }
            }
            chosen = byId(chosen);
            if (!can.containsAll(chosen)) {
                count("unrepresented:" + cb);
                return;
            }
            List<Card> declared = chosen;
            try (Call call = call(cb, stockAtt)) {
                set(cb, "attackers", obs, can, 0, can.size(), null, null, true, () -> declared);
                if (defenders.size() < 2) {
                    return;
                }
                for (Card c : chosen) {
                    List<GameEntity> may = mayAttack(c, defenders);
                    GameEntity d = combat.getDefenderByAttacker(c);
                    if (may.size() < 2 || !may.contains(d)) {
                        continue;
                    }
                    one(cb, "defender", "{\"e\":" + c.getId() + "}", true, obs, may, false, null, () -> d);
                }
            }
            return;
        }
        String why = "reask_exhausted";
        int att = 0;
        try (Scope sc = excl()) {
        for (int tries = 0; tries <= REASKS; tries++) {
            List<Card> declared = new ArrayList<>();
            sc.ex.begin();
            try (Call call = call(cb, att)) {
              try {
                List<Card> chosen = byId(set(cb, "attackers", tries == 0 ? obs : null, can, 0, can.size(), null, null,
                        true, V2Asks.<List<Card>>noStock()));
                for (Card c : chosen) {
                    List<GameEntity> may = mayAttack(c, defenders);
                    if (may.isEmpty()) {
                        continue;       // it can attack and has nobody to attack: it stays home
                    }
                    GameEntity d = may.size() < 2 ? may.get(0)
                            : one(cb, "defender", "{\"e\":" + c.getId() + "}", true, null, may, false, null,
                                    V2Asks.<GameEntity>noStock());
                    combat.addAttacker(c, d);
                    declared.add(c);
                }
                if (CombatUtil.validateAttackers(combat)) {
                    return;
                }
                count("whole_refused:" + cb);
                if (refusedIn(sc, cb)) {
                    tries = REASKS;
                    why = "exhausted";
                }
                att += redo(call, "refused") ? 1 : 0;
              } catch (StepFault e) {
                tries = REASKS;
                why = e.why == null ? why : e.why;
                att += !lost() && redo(call, "fault:" + (e.why == null ? "record" : e.why)) ? 1 : 0;
              }
            }
            for (Card c : declared) {
                combat.removeFromCombat(c);
            }
        }
        }
        if (lost()) {
            voided(() -> {
                stock.run();
                return null;
            });
            return;
        }
        stockAtt = att;
        try {
            faulted(cb, why, () -> {
                declareAttackers(attacker, combat, stock);
                return null;
            });
        } finally {
            stockAtt = 0;
        }
    }

    private static List<GameEntity> mayAttack(Card c, List<GameEntity> defenders) {
        List<GameEntity> may = new ArrayList<>();
        for (GameEntity d : defenders) {
            if (CombatUtil.canAttack(c, d)) {
                may.add(d);
            }
        }
        return may;
    }

    /** A vote: one ask for each, among what may be voted for, with `none` where the effect lets the seat vote for
     *  fewer (interface version 7, point 8). */
    Object vote(SpellAbility sa, List<Object> options, boolean optional, Supplier<Object> stock0) {
        String cb = "vote(SpellAbility,String,List,ListMultimap,Player,boolean)";
        String obs = obs(options, null);
        Once<Object> stock = first(stock0);
        V2Ask a = about(new V2Ask(cb, "one"), sa);
        a.obs = obs;
        a.objs = options;
        if (optional) {
            a.opts.add(V2Opt.lit("none"));
        }
        for (Object o : options) {
            String one = o instanceof SpellAbility ? V2Opt.build(g(), me(), (SpellAbility) o, false).json()
                    : o instanceof GameEntity ? entity(o) : V2Opt.sym("vote", String.valueOf(o));
            if (one == null) {
                return unheld(cb, stock);
            }
            a.opts.add(one);
        }
        int shift = optional ? 1 : 0;
        return put(a, false, stock, chosen -> {
            if (chosen == null) {
                return optional ? List.of(0) : null;
            }
            List<Integer> p = places(options, List.of(chosen), false);
            return p == null ? null : List.of(p.get(0) + shift);
        }, p -> p.isEmpty() || p.get(0) < shift ? null : options.get(p.get(0) - shift));
    }

    /** The attackers to exert, once the attack is declared; none is an answer (interface version 7, point 8). */
    List<Card> exertAttackers(List<Card> attackers, Supplier<List<Card>> stock) {
        return set("exertAttackers(List)", null, obs(), attackers, 0, attackers.size(), null, null, false, stock);
    }

    /** A discard of `num` cards, or of one that has a type: a person picks cards until they are the one or the
     *  other. Another set is refused whole and asked again (interface version 7, point 8). */
    CardCollectionView chooseCardsToDiscardUnlessType(int num, CardCollectionView hand, String[] types,
            SpellAbility sa, Supplier<CardCollectionView> stock) {
        String cb = "chooseCardsToDiscardUnlessType(int,CardCollectionView,String[],SpellAbility)";
        String obs = obs();
        List<Card> can = list(hand);
        if (stockAnswers()) {
            Once<CardCollectionView> once = new Once<>(stock);
            try (Call call = call(cb, stockAtt)) {
                set(cb, null, obs, can, 1, num, sa, null, true, once);
            }
            return once.get();
        }
        String why = "reask_exhausted";
        int att = 0;
        try (Scope sc = excl()) {
            for (int tries = 0; tries <= REASKS; tries++) {
                sc.ex.begin();
                try (Call call = call(cb, att)) {
                    try {
                        List<Card> chosen = set(cb, null, tries == 0 ? obs : null, can, 1, num, sa, null, true,
                                V2Asks.<List<Card>>noStock());
                        boolean typed = false;
                        for (Card c : chosen) {
                            typed |= c.isValid(types, sa.getActivatingPlayer(), sa.getHostCard(), sa);
                        }
                        if (chosen.size() >= Math.min(num, can.size()) || typed && chosen.size() == 1) {
                            return new CardCollection(chosen);
                        }
                        count("whole_refused:" + cb);
                        if (refusedIn(sc, cb)) {
                            tries = REASKS;
                            why = "exhausted";
                        }
                        att += redo(call, "refused") ? 1 : 0;
                    } catch (StepFault e) {
                        tries = REASKS;
                        why = e.why == null ? why : e.why;
                        att += !lost() && redo(call, "fault:" + (e.why == null ? "record" : e.why)) ? 1 : 0;
                    }
                }
            }
        }
        if (lost()) {
            return voided(stock);
        }
        stockAtt = att;
        try {
            return faulted(cb, why, () -> chooseCardsToDiscardUnlessType(num, hand, types, sa, stock));
        } finally {
            stockAtt = 0;
        }
    }

    /** Whether a declaration has a choice in it: a creature that can attack, or one that can block an attacker. */
    boolean canAttack(Player attacker) {
        for (Card c : attacker.getCreaturesInPlay()) {
            if (CombatUtil.canAttack(c)) {
                return true;
            }
        }
        return false;
    }

    boolean canBlock(Player defender, Combat combat) {
        for (Card b : defender.getCreaturesInPlay()) {
            if (!mayBlock(b, combat).isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /** The attackers a creature may be given to block, with the blocks of `combat` so far. An attacker that must be
     *  blocked closes the others to a creature only where no other creature can meet that requirement; where one
     *  can, the whole block is judged once it is declared (the review of 12-23). */
    private List<Card> mayBlock(Card b, Combat combat) {
        List<Card> may = new ArrayList<>();
        if (CombatUtil.canBlock(b, combat)) {
            final boolean own = mustItself(b, combat);
            for (Card a : combat.getAttackers()) {
                if (CombatUtil.canBlock(a, b, combat) || !own && !combat.isBlocking(b, a)
                        && CombatUtil.canBeBlocked(a, combat, b.getController()) && CombatUtil.canBlock(a, b)) {
                    may.add(a);
                }
            }
        }
        return byId(may);
    }

    /** Whether a requirement to block is this creature's own: it must block an attacker, or all of its kind must. */
    private static boolean mustItself(Card b, Combat combat) {
        for (Card a : combat.getAttackers()) {
            if (b.getMustBlockCards().contains(a) || a.hasStartOfKeyword("All creatures able to block CARDNAME do so.")
                    || a.getKeywords().stream().anyMatch(k -> k.getOriginal().startsWith("MustBeBlockedByAll"))) {
                return true;
            }
        }
        return false;
    }

    private static int mostBlocked(Card b, List<Card> may) {
        return b.canBlockAny() ? may.size() : 1 + Math.max(0, b.canBlockAdditional());
    }

    /** A block: one ask for each creature that can block, whose answer is the attackers it blocks. */
    void declareBlockers(Player defender, Combat combat, Runnable stock) {
        String cb = "declareBlockers(Player,Combat)";
        String obs = obs();
        List<Card> blockers = byIdOf(defender.getCreaturesInPlay());
        if (stockAnswers()) {
            // the heuristic's whole block, written with no replay of it (a fault, or a block whose replay did not
            // stand and which is no label): every ask shows the board before the block, and none of the others'
            List<List<Card>> may = new ArrayList<>();
            for (Card b : blockers) {
                may.add(mayBlock(b, combat));
            }
            stock.run();
            try (Call call = call(cb, stockAtt)) {
                for (int i = 0; i < blockers.size(); i++) {
                    Card b = blockers.get(i);
                    if (may.get(i).isEmpty()) {
                        continue;
                    }
                    List<Card> blocked = list(combat.getAttackersBlockedBy(b));
                    if (!may.get(i).containsAll(blocked)) {
                        count("unrepresented:" + cb);
                        continue;
                    }
                    set(cb, "blocker", obs, may.get(i), 0, mostBlocked(b, may.get(i)), null,
                            "{\"e\":" + b.getId() + "}", true, () -> blocked);
                }
            }
            return;
        }
        String why = "reask_exhausted";
        int att = 0;
        try (Scope sc = excl()) {
        for (int tries = 0; tries <= REASKS; tries++) {
            List<Card> declared = new ArrayList<>();
            sc.ex.begin();
            try (Call call = call(cb, att)) {
              try {
                boolean firstAsk = tries == 0;
                for (Card b : blockers) {
                    // read from the block as it stands so far: a blocker given before may meet a requirement that
                    // closed the other attackers to this one, or be the most an attacker may be blocked by
                    // (interface version 7, point 14)
                    List<Card> may = mayBlock(b, combat);
                    if (may.isEmpty()) {
                        continue;
                    }
                    List<Card> blocked = set(cb, "blocker", firstAsk ? obs : null, may, 0, mostBlocked(b, may), null,
                            "{\"e\":" + b.getId() + "}", true, V2Asks.<List<Card>>noStock());
                    firstAsk = false;
                    for (Card a : blocked) {
                        combat.addBlocker(a, b);
                    }
                    if (!blocked.isEmpty()) {
                        declared.add(b);
                    }
                }
                if (CombatUtil.validateBlocks(combat, defender) == null) {
                    return;
                }
                count("whole_refused:" + cb);
                if (refusedIn(sc, cb)) {
                    tries = REASKS;
                    why = "exhausted";
                }
                att += redo(call, "refused") ? 1 : 0;
              } catch (StepFault e) {
                tries = REASKS;
                why = e.why == null ? why : e.why;
                att += !lost() && redo(call, "fault:" + (e.why == null ? "record" : e.why)) ? 1 : 0;
              }
            }
            for (Card b : declared) {
                combat.undoBlockingAssignment(b);
            }
        }
        }
        if (lost()) {
            voided(() -> {
                stock.run();
                return null;
            });
            return;
        }
        stockAtt = att;
        try {
            faulted(cb, why, () -> {
                declareBlockers(defender, combat, stock);
                return null;
            });
        } finally {
            stockAtt = 0;
        }
    }

    /** A number row of a recorded seat whose answer its caller holds. */
    void recorded(V2Ask a, int n) {
        long s = write(a);
        V2Frame.answer(g(), s, a, null, n);
    }

    // ------------------------------------------------------------------
    // what the seat is shown

    static <T> List<T> list(Iterable<? extends T> items) {
        List<T> out = new ArrayList<>();
        if (items != null) {
            for (T c : items) {
                out.add(c);
            }
        }
        return out;
    }

    /** Whether `cards` are the top cards of one library in their order: a seat shown them learns their places. */
    private static boolean isTop(List<Card> cards) {
        if (cards.isEmpty() || cards.get(0) == null || cards.get(0).getZone() == null
                || !cards.get(0).getZone().is(ZoneType.Library)) {
            return false;
        }
        Player owner = cards.get(0).getZone().getPlayer();
        List<Card> lib = list(owner.getCardsIn(ZoneType.Library));
        if (lib.size() < cards.size()) {
            return false;
        }
        for (int i = 0; i < cards.size(); i++) {
            if (lib.get(i).getId() != cards.get(i).getId()) {
                return false;
            }
        }
        return true;
    }

    void shown(List<Card> cards, ZoneType zone, int owner, String how) {
        shown(cards, zone, owner, how, isTop(cards));
    }

    /** `place`: the seat also learns where in a library the cards are. A showing of cards the seat knows already
     *  is not written. */
    void shown(List<Card> cards, ZoneType zone, int owner, String how, boolean place) {
        if (!V2Frame.news(g(), seat(me()), cards)) {
            return;
        }
        V2Frame.show(g(), seat(me()), cards, place, zone == null ? "none" : zone.toString().toLowerCase(), owner, how);
    }

    /**
     * The observation of an ask that chooses among cards. A choice among cards shows them to the seat that
     * chooses, and the engine posts nothing for it: the cards a delayed reveal holds and the options in a library
     * or a hand are shown first, so that the observation holds every card an option names, and so that the seat
     * has been shown what it is asked about before it answers (O-102). A seat that searches a library sees it in
     * its order (rule 701.19), so it learns the places too.
     */
    String obs(Iterable<?> options, DelayedReveal dr) {
        if (dr != null) {
            List<Card> found = new ArrayList<>();
            for (CardView cv : dr.getCards()) {
                Card c = g().findByView(cv);
                if (c != null) {
                    found.add(c);
                }
            }
            disclose(found, "look");
        }
        List<Card> cards = new ArrayList<>();
        if (options != null) {
            for (Object o : options) {
                if (o instanceof Card) {
                    cards.add((Card) o);
                }
            }
        }
        disclose(cards, "choice");
        return obs();
    }

    private void disclose(List<Card> cards, String how) {
        List<Card> left = new ArrayList<>(cards);
        while (!left.isEmpty()) {
            Zone z = left.get(0).getZone();
            List<Card> group = new ArrayList<>();
            for (Card c : left) {
                if (c.getZone() == z) {
                    group.add(c);
                }
            }
            left.removeAll(group);
            if (z != null && (z.is(ZoneType.Library) || z.is(ZoneType.Hand))) {
                shown(group, z.getZoneType(), seat(z.getPlayer()), how, z.is(ZoneType.Library));
            }
        }
    }
}
