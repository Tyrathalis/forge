package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;

import forge.game.card.Card;

/** One ask of the v2 frame before it is written (store.schema.json, dec). */
final class V2Ask {
    final String cb;
    String step;
    String q;
    String form;
    int min = 1;
    int max = 1;
    int lo;
    int hi;
    boolean rep;
    boolean whole;
    boolean priority;
    final List<String> opts = new ArrayList<>();
    Card host;
    String ak;
    String subj;
    /** The observation taken before the engine moved on; null: taken when written. */
    String obs;
    /** Set when written: the ask had one legal answer or was a pass-only priority ask. */
    boolean forced;
    /** Who answers, as the store names an answerer; null is the heuristic ("stock"). */
    String by;
    /** A priority ask at a fixed stop that is not put to the model (contracts 2.10). */
    boolean stop;
    /** The reason of a fault (contracts 2.2.6), written with `by` fault. */
    String why;
    /** A model's answer: the log probability of each step of its decoder. */
    double[] logp;
    /** A model's answer: the temperature it was drawn at, and whether it was taken without a draw. */
    double temp = 1.0;
    boolean greedy;
    /** The invocation of the callback the ask belongs to, counted from 0 for the game, the ask's place in it, and
     *  how often the invocation was refused whole before (interface version 5, point 1). -1: the writer gives the
     *  ask an invocation of its own. */
    int call = -1;
    int ci;
    int catt;
    /** The invocation this ask's invocation was made inside (a colour asked while a payment is open); -1: none. */
    int par = -1;
    /** A payment ask: what is left to pay, as a list of identities (point 10). */
    String need;
    /** Why the ask's range or list is cut short of what the soundness rule allows (interface version 6, the
     *  rule under points 1 to 3); null when it is not cut. Written as {@code trunc}. */
    String trunc;
    /** Why a number ask's range would be cut at the span, where its caller knows (the bound could not read the
     *  board); null: the span alone. Not written. */
    String cutWhy;
    /** A number ask whose top is the bound's own (interface version 6, point 2): no span cuts it. Not written. */
    boolean bounded;
    /** A number ask's top as the bound read it, where the judge asks with the bound off; -1: none. Not written. */
    int boundHi = -1;

    V2Ask(String cb, String form) {
        this.cb = cb;
        this.form = form;
    }

    static V2Ask yesNo(String cb) {
        V2Ask a = new V2Ask(cb, "yes_no");
        a.opts.add("{\"id\":{\"lit\":\"no\"}}");
        a.opts.add("{\"id\":{\"lit\":\"yes\"}}");
        return a;
    }

    static V2Ask number(String cb, int lo, int hi) {
        V2Ask a = new V2Ask(cb, "number");
        a.lo = lo;
        a.hi = hi;
        return a;
    }

    static V2Ask set(String cb, int min, int max) {
        V2Ask a = new V2Ask(cb, "set");
        a.min = min;
        a.max = max;
        return a;
    }

    /**
     * Whether an answer is one the ask allows on its face: every pick an option's place, as many picks as the
     * form and its bounds take, none twice unless the ask repeats, and a number within its range. An answer that
     * is not is the fault `invalid_reply` (contracts 2.2.6). What the engine judges only whole (`whole`) is not
     * judged here.
     */
    boolean takes(List<Integer> picks, Long number) {
        if (form.equals("number")) {
            return number != null && number >= lo && number <= hi;
        }
        if (picks == null) {
            return false;
        }
        int n = opts.size();
        boolean[] seen = new boolean[n];
        for (Integer i : picks) {
            if (i == null || i < 0 || i >= n || seen[i] && !(form.equals("set") && rep)) {
                return false;
            }
            seen[i] = true;
        }
        if (form.equals("one") || form.equals("yes_no")) {
            return picks.size() == 1;
        }
        if (form.equals("order")) {
            return picks.size() == n;
        }
        return picks.size() >= min && picks.size() <= max;
    }

    /** The count of whole legal answers, up to 2: anvil/v2/contract's answers(). */
    int answers() {
        if (form.equals("number")) {
            return (int) Math.min(2L, (long) hi - lo + 1);
        }
        int n = opts.size();
        if (form.equals("one") || form.equals("yes_no")) {
            return Math.min(2, n);
        }
        if (form.equals("order")) {
            return n > 1 ? 2 : 1;
        }
        if (max == 0) {
            return min == 0 ? 1 : 0;
        }
        if (rep) {
            if (n == 0) {
                return min == 0 ? 1 : 0;
            }
            return n > 1 ? 2 : Math.min(2, max - min + 1);
        }
        int top = Math.min(max, n);
        if (min > top) {
            return 0;
        }
        return top == min && (min == 0 || min == n) ? 1 : 2;
    }
}
