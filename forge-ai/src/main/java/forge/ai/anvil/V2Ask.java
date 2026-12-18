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
