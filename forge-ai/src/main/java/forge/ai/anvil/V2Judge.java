package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * The payment judge of interface version 6, point 14 (Anvil's docs/design/v2-interface.md; registry O-187). It
 * judges an option by playing it with the seat's own procedures, its payment source by source among them, under a
 * mark of the game, with every bound of the listing and the asks turned off and the seat's asks answered by a
 * judge in place of the model. Nothing of a judged play is written to the frame or counted, and the game is put
 * back to the mark after it. The heuristic answers none of the seat's asks, so an option is judged payable where
 * the seat could pay it, whether or not the heuristic could.
 *
 * A judge is either seeded (a random answer of each ask, for the served arm's read) or a walk (every answer of
 * every ask in turn, for the fork's tests on small boards, which enumerate a board whole).
 */
final class V2Judge {
    private V2Judge() {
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
     * The audit of the cuts inside an action (registry O-197): while it is on, a judged play with every bound off
     * still reads each bound as the live seat would, without applying it, and notes the first answer it takes that
     * the bound would have cut (a payment's source, a colour of a source, a set's member or size, a delve count, a
     * value above an X's top). A judged play that stands after such an answer shows that cut unsound.
     */
    private static final ThreadLocal<String[]> CUT = ThreadLocal.withInitial(() -> new String[2]);

    /** Whether the cuts are read in the judged play under way. */
    static boolean collecting() {
        return free() && CUT.get()[0] != null;
    }

    static void collect(boolean on) {
        CUT.get()[0] = on ? "on" : null;
        CUT.get()[1] = null;
    }

    /** The judged play took an answer the bound would have cut. */
    static void cut(String what) {
        if (collecting() && CUT.get()[1] == null) {
            CUT.get()[1] = what;
        }
    }

    /** The first cut answer of the judged play since {@link #collect}; null for none. */
    static String cutTaken() {
        return CUT.get()[1];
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

    /** A random answer of each ask, drawn from its own stream (never the game's). */
    static Pick seeded(long seed) {
        final Random r = new Random(seed);
        return a -> {
            if (a.form.equals("number")) {
                return List.of(a.lo + r.nextInt((int) Math.min(NUMBERS, (long) a.hi - a.lo + 1)));
            }
            final int n = a.opts.size();
            if (a.form.equals("one") || a.form.equals("yes_no")) {
                return List.of(r.nextInt(n));
            }
            final List<Integer> all = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                all.add(i);
            }
            Collections.shuffle(all, r);
            if (a.form.equals("order")) {
                return all;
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

        @Override
        public List<Integer> pick(V2Ask a) {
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
            for (long v = a.lo; v <= a.hi && out.size() < NUMBERS; v++) {
                out.add(List.of((int) v));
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
