package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.SplittableRandom;

/**
 * The payment judge (Anvil's docs/design/v2-interface.md; O-187). It judges an option
 * by playing it with the seat's own procedures, its payment source by source among them, under a mark of the game, with
 * every bound of the listing and the asks turned off and the seat's asks answered by a judge in place of the model.
 * Nothing of a judged play is written to the frame or counted, and the game is put back to the mark after it. The
 * heuristic answers none of the seat's asks, so an option is judged payable where the seat could pay it, whether or not
 * the heuristic could.
 *
 * A judge is either seeded (a random answer of each ask) or a walk (every answer of every ask in turn). The audit
 * walks an option whole where its plays are few and samples it under seeds where they are not
 * ({@code V2Controller.judgeAll}); the fork's tests walk small boards whole.
 *
 * A deliberately unsound bound can be planted ({@link #PLANT}), to show that the audit catches it.
 */
final class V2Judge {
    private V2Judge() {
    }

    /**
     * A deliberately unsound bound, for showing the audit's power (O-201): null in every game that is not such a show.
     * {@code -Danvil.v2.plant=<name>} sets it at launch and a fork test sets it for its own board. "source": a mana
     * source that costs more than its tap is never offered, and one that costs its tap alone always is. "early": such a
     * source is not offered while nothing is paid. "outer": a Mountain is not offered toward a spell's cost, and is
     * offered toward a mana ability's. "combo": of several divisions of a source's mana that pay, one is not offered.
     * "colour": a source read ahead may make one colour alone. "x": an X's top is one below what the bound read. "set":
     * a convoke, improvise or waterbend set may hold one card fewer. "delve": a delve may take one card fewer. "kw": a
     * keyword cost's count is one below what the bound read. "count": the listing closes an option whose mana its
     * sources just cover. "member": a card some completion holds is left out of a convoke, improvise or waterbend set.
     * "none": such a set is read as leaving no completion. "strands": every such set that taps a card is read as
     * stranding the cost. "idle": a set of two cards or more is called one that holds a card that pays nothing.
     * "exhaust": the first refusal of an option closes it as exhausted, and every fifth action that stood is called
     * refused: few of a game's own refusals are of an option the seat could pay.
     */
    static String PLANT = System.getProperty("anvil.v2.plant");

    static boolean plant(String name) {
        return name.equals(PLANT);
    }

    /** On this thread: the depth of judged plays, and of those with every bound off. */
    private static final ThreadLocal<int[]> DEPTH = ThreadLocal.withInitial(() -> new int[2]);

    /** Whether a judged play is under way on this thread: nothing is written or counted. */
    static boolean on() {
        return DEPTH.get()[0] > 0;
    }

    /** Whether the judged play under way has every bound off, as a judge's has. A play with the bounds on (a
     *  fork test reads what the bounds offer under a mark) is quiet as well. */
    static boolean free() {
        return DEPTH.get()[1] > 0;
    }

    static void enter(boolean free) {
        DEPTH.get()[0]++;
        DEPTH.get()[1] += free ? 1 : 0;
    }

    static void exit(boolean free) {
        DEPTH.get()[0]--;
        DEPTH.get()[1] -= free ? 1 : 0;
    }

    /**
     * The audit of the cuts inside an action (O-197, O-201). While it is on, a judged play with every bound off still
     * reads each bound as the live seat would, without applying it, and notes each answer it takes that the bound would
     * have cut (a payment's source, a colour of a source, a set's member or size, a delve count, a keyword's count, a
     * value above an X's top). A cut answer is counted by its kind when it is taken ({@link #tried}), so that a pass
     * has a count of what was tried; it stands ({@link #stand}) only where the answer took part in what stood: a
     * source's mana paid the cost, inside an activation the engine did not refuse. A judged play that stands with a
     * standing cut shows that cut unsound.
     *
     * A wide play ({@link #wide}) also leaves off what the seat's own payment narrows before any bound: a source
     * the engine's eligibility test would not offer, the merge of alike sources, a reflecting land the payment
     * cannot use. Each is read as a cut of its own kind.
     */
    private static final class Cuts {
        boolean on;
        boolean wide;
        final List<String> tried = new ArrayList<>();
        final List<String> standing = new ArrayList<>();
    }

    private static final ThreadLocal<Cuts> CUT = ThreadLocal.withInitial(Cuts::new);

    /** Whether the cuts are read in the judged play under way. */
    static boolean collecting() {
        return free() && CUT.get().on;
    }

    /** Whether the judged play under way leaves off the seat's own narrowings of what may pay. */
    static boolean wide() {
        return free() && CUT.get().wide;
    }

    static void collect(boolean on) {
        collect(on, false);
    }

    /** Sets what the next judged play reads, and forgets the cuts of the last. */
    static void collect(boolean on, boolean wide) {
        final Cuts c = CUT.get();
        c.on = on;
        c.wide = wide;
        c.tried.clear();
        c.standing.clear();
    }

    private static boolean reading() {
        return free() && (CUT.get().on || CUT.get().wide);
    }

    /** The kind of a cut: its description up to the first colon. */
    static String kind(String what) {
        final int at = what.indexOf(':');
        return at < 0 ? what : what.substring(0, at);
    }

    /** The judged play took an answer the bound would have cut, and nothing can take it back. */
    static void cut(String what) {
        tried(kind(what));
        stand(what);
    }

    /** The judged play took a cut answer of this kind, whether or not it comes to stand. */
    static void tried(String kind) {
        if (reading()) {
            CUT.get().tried.add(kind);
        }
    }

    /** A cut answer the judged play took has come to stand. */
    static void stand(String what) {
        if (reading()) {
            CUT.get().standing.add(what);
        }
    }

    /** A place in the standing cuts, to go back to where the activation they were taken in is refused. */
    static int cutsAt() {
        return CUT.get().standing.size();
    }

    static void cutsBack(int at) {
        final List<String> st = CUT.get().standing;
        while (st.size() > at) {
            st.remove(st.size() - 1);
        }
    }

    /** The first standing cut of the judged play since {@link #collect}; null for none. */
    static String cutTaken() {
        final List<String> st = CUT.get().standing;
        return st.isEmpty() ? null : st.get(0);
    }

    /** The kinds of the cut answers the judged play took since {@link #collect}, standing or not. */
    static List<String> cutsTried() {
        return new ArrayList<>(CUT.get().tried);
    }

    /** An ask of a judged play with no answer the seat could give: the play is refused there. */
    static final class Stop extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Stop(String why) {
            super(why, null, false, false);
        }
    }

    /** Who answers the seat's asks in a judged play: the picks in the ask's form, as an answerer's are (for a
     *  number ask the one value). The ask has more than one legal answer. */
    interface Pick {
        List<Integer> pick(V2Ask a);

        /** Every ask of the play as it is put, forced ones among them, before it is answered. */
        default void seen(V2Ask a) {
        }
    }

    /** The values of a number ask a judge tries, at most: a judged range is the span wide. */
    static final int NUMBERS = 13;

    /**
     * The values of a number ask a judge tries: the least {@link #NUMBERS} of its range, and where the ask carries the
     * top a bound read ({@code boundHi}), that top and the value one past it, which is where a bound that is wrong is
     * wrong (a count above twelve was never answered before; O-201).
     */
    static List<Integer> numbers(V2Ask a) {
        final List<Integer> out = new ArrayList<>();
        for (long v = a.lo; v <= a.hi && out.size() < NUMBERS; v++) {
            out.add((int) v);
        }
        for (long v = a.boundHi; a.boundHi >= 0 && v <= (long) a.boundHi + 1; v++) {
            if (v >= a.lo && v <= a.hi && !out.contains((int) v)) {
                out.add((int) v);
            }
        }
        return out;
    }

    /** Whether {@link #answers} gives every legal answer of the ask, or cuts them at one of its caps. */
    static boolean whole(V2Ask a) {
        final int n = a.opts.size();
        if (a.form.equals("number")) {
            return (long) a.hi - a.lo + 1 <= numbers(a).size();
        }
        if (a.form.equals("one") || a.form.equals("yes_no")) {
            return true;
        }
        if (a.form.equals("order")) {
            return n <= 6;
        }
        if (a.weights != null) {
            return a.total(4097) <= 4096;
        }
        return !a.rep && n <= 12;       // 2^12 subsets at most
    }

    /**
     * A random answer of each ask, drawn from its own stream (never the game's). The stream is a {@link
     * java.util.SplittableRandom}, which mixes its seed: {@code java.util.Random} only XORs it, so that the first draws
     * of consecutive seeds shared their high bits and every one of them took the first answer of a menu of 2, 4, 8 or
     * 16 (O-201).
     */
    static Pick seeded(long seed) {
        final SplittableRandom r = new SplittableRandom(seed);
        return a -> {
            if (a.form.equals("number")) {
                final List<Integer> values = numbers(a);
                return List.of(values.get(r.nextInt(values.size())));
            }
            final int n = a.opts.size();
            if (a.form.equals("one") || a.form.equals("yes_no")) {
                return List.of(r.nextInt(n));
            }
            final List<Integer> all = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                all.add(i);
            }
            for (int i = n - 1; i > 0; i--) {
                Collections.swap(all, i, r.nextInt(i + 1));
            }
            if (a.form.equals("order")) {
                return all;
            }
            if (a.weights != null) {
                // one pick at a time, each uniform over the options still open and, where it may end, the stop
                final List<Integer> out = new ArrayList<>();
                while (true) {
                    final V2Ask.Open o = a.open(out);
                    final int width = o.still.size() + (o.mayEnd ? 1 : 0);
                    final int at = width == 0 ? 0 : r.nextInt(width);
                    if (at >= o.still.size()) {
                        return out;
                    }
                    out.add(o.still.get(at));
                }
            }
            final int top = a.rep ? a.max : Math.min(a.max, n);
            final int k = a.min + r.nextInt(Math.max(1, top - a.min + 1));
            if (a.rep) {
                final List<Integer> out = new ArrayList<>();
                for (int i = 0; i < k; i++) {
                    out.add(r.nextInt(n));
                }
                return out;
            }
            return new ArrayList<>(all.subList(0, Math.min(k, n)));
        };
    }

    /**
     * Every answer of every ask, one play at a time: a play answers each ask as its place in the walk says and
     * leaves the next play its successor, as an odometer counts. The answers of a set ask are its subsets within
     * its bounds in a fixed order, and of a number ask the first {@link #NUMBERS} values. {@link #next} says whether
     * any play is left.
     */
    static final class Walk implements Pick {
        private final List<int[]> at = new ArrayList<>();
        private int depth;
        /** An ask of the walk had more answers than the walk takes: the walk, finished, is not the whole tree. */
        boolean capped;

        @Override
        public List<Integer> pick(V2Ask a) {
            capped |= !whole(a);
            final List<List<Integer>> all = answers(a);
            if (depth == at.size()) {
                at.add(new int[] {0, all.size()});
            }
            final int[] here = at.get(depth++);
            here[1] = all.size();
            return all.get(Math.min(here[0], all.size() - 1));
        }

        /** Moves to the next play; false when every play has been walked. */
        boolean next() {
            while (at.size() > depth) {
                at.remove(at.size() - 1);
            }
            depth = 0;
            while (!at.isEmpty()) {
                final int[] last = at.get(at.size() - 1);
                if (last[0] + 1 < last[1]) {
                    last[0]++;
                    return true;
                }
                at.remove(at.size() - 1);
            }
            return false;
        }
    }

    /** Every legal answer of an ask with more than one, in a fixed order. */
    static List<List<Integer>> answers(V2Ask a) {
        final List<List<Integer>> out = new ArrayList<>();
        final int n = a.opts.size();
        if (a.form.equals("number")) {
            for (int v : numbers(a)) {
                out.add(List.of(v));
            }
            return out;
        }
        if (a.form.equals("one") || a.form.equals("yes_no")) {
            for (int i = 0; i < n; i++) {
                out.add(List.of(i));
            }
            return out;
        }
        if (a.form.equals("order")) {
            permute(new ArrayList<>(), new boolean[n], out);
            return out;
        }
        if (a.weights != null) {
            budgeted(a, 0, new ArrayList<>(), out);
            return out;
        }
        if (a.rep) {
            // a set that may take an option more than once: as many of the first option as of any (a judge of
            // payments meets none)
            for (int k = a.min; k <= a.max && out.size() < 64; k++) {
                for (int i = 0; i < n; i++) {
                    out.add(Collections.nCopies(k, i));
                }
            }
            return out;
        }
        final int top = Math.min(a.max, n);
        for (int k = a.min; k <= top; k++) {
            subsets(n, k, 0, new ArrayList<>(), out);
        }
        return out;
    }

    /** The answers of an ask with a budget, each once and its picks in the options' order. */
    private static void budgeted(V2Ask a, int from, List<Integer> pre, List<List<Integer>> out) {
        if (a.takes(pre, null)) {
            out.add(new ArrayList<>(pre));
        }
        for (int i = from; i < a.opts.size() && pre.size() < a.max && out.size() < 4096; i++) {
            pre.add(i);
            if (a.within(pre)) {
                budgeted(a, a.rep ? i : i + 1, pre, out);
            }
            pre.remove(pre.size() - 1);
        }
    }

    private static void permute(List<Integer> pre, boolean[] used, List<List<Integer>> out) {
        if (pre.size() == used.length) {
            out.add(new ArrayList<>(pre));
            return;
        }
        for (int i = 0; i < used.length && out.size() < 720; i++) {
            if (!used[i]) {
                used[i] = true;
                pre.add(i);
                permute(pre, used, out);
                pre.remove(pre.size() - 1);
                used[i] = false;
            }
        }
    }

    private static void subsets(int n, int k, int from, List<Integer> pre, List<List<Integer>> out) {
        if (pre.size() == k) {
            out.add(new ArrayList<>(pre));
            return;
        }
        for (int i = from; i < n && out.size() < 4096; i++) {
            pre.add(i);
            subsets(n, k, i + 1, pre, out);
            pre.remove(pre.size() - 1);
        }
    }
}
