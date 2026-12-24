package forge.ai.anvil;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

import forge.game.card.Card;
import forge.game.spellability.SpellAbility;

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
    /** The objects the callback is given and the ask does not otherwise name, in the callback's order (interface
     *  version 7, point 11): cards, players and a destination zone. V2Frame writes them. */
    List<Object> about = List.of();

    /** `about` by the frame's ids, for a comparison of two asks; empty where there is none. */
    String aboutKey() {
        final StringBuilder sb = new StringBuilder();
        for (Object o : about) {
            sb.append('|').append(o instanceof forge.game.GameEntity
                    ? o.getClass().getSimpleName() + ((forge.game.GameEntity) o).getId() : o);
        }
        return sb.toString();
    }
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
    /** The answers a failed prefix excludes here (interface version 6, point 1), each in its canonical form
     *  ({@link #canon}): a number ask's value alone, a set's picks sorted, any other form's picks as they are.
     *  Written as {@code out}; an answer in it is no answer of the ask. */
    final List<List<Integer>> out = new ArrayList<>();
    /** What a replay of the heuristic's decision reads an ask by ({@link V2Tape}): the ability it is about, and the
     *  engine's object of each option, or of the one thing it is about where its form has no options. Not written. */
    SpellAbility sa;
    List<?> objs;
    /** The answer is the heuristic's and reads cards the seat does not see (interface version 7, point 6): written
     *  on the answer as {@code reads_hidden}, and no label. */
    boolean readsHidden;
    /** The options of a priority ask closed whole for the window (interface version 6, point 1), as the listing
     *  wrote them; written in its `trunc`. Null: none. */
    List<String> closed;
    /** A set ask whose options cost a part of one budget (interface version 7, point 12): the weight of each option,
     *  and the most an answer's options may weigh together, a repeated one counted each time. Null: no budget. An
     *  answer over it is no answer of the ask. Written as {@code cond.budget}. */
    int[] weights;
    int budget;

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
        if (!onFace(picks, number)) {
            return false;
        }
        return out.isEmpty() || !out.contains(form.equals("number") ? List.of(number.intValue()) : canon(picks));
    }

    /** {@link #takes} but for {@link #out}. */
    private boolean onFace(List<Integer> picks, Long number) {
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
        return picks.size() >= min && picks.size() <= max && within(picks);
    }

    /** Whether the picks together weigh no more than the budget. */
    boolean within(List<Integer> picks) {
        if (weights == null) {
            return true;
        }
        long sum = 0;
        for (int i : picks) {
            sum += weights[i];
        }
        return sum <= budget;
    }

    /** The count of whole legal answers, up to 2: anvil/v2/contract's answers(). The answers in {@link #out} are
     *  not counted. */
    int answers() {
        if (out.isEmpty()) {
            return answersOnFace();
        }
        long open = total(out.size() + 2) - outOnFace();
        return (int) Math.max(0, Math.min(2, open));
    }

    private int answersOnFace() {
        if (form.equals("number")) {
            return (int) Math.min(2L, (long) hi - lo + 1);
        }
        int n = opts.size();
        if (weights != null) {
            return (int) total(2);
        }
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

    // ------------------------------------------------------------------
    // exclusions (interface version 6, point 1): anvil/v2/contract's open_picks with `out`

    /** An answer in the form {@link #out} holds it: a set's picks sorted (a set is the same set in any pick
     *  order), any other form's as they are. */
    List<Integer> canon(List<Integer> picks) {
        List<Integer> c = new ArrayList<>(picks);
        if (form.equals("set")) {
            Collections.sort(c);
        }
        return c;
    }

    /** The answers of {@link #out} that are answers of the ask on their face. */
    private int outOnFace() {
        int k = 0;
        for (List<Integer> o : out) {
            if (form.equals("number") ? onFace(null, (long) o.get(0)) : onFace(o, null)) {
                k++;
            }
        }
        return k;
    }

    /** The count of whole answers on the ask's face, {@link #out} not taken out, up to `cap`. */
    long total(long cap) {
        BigInteger c = BigInteger.valueOf(cap);
        int n = opts.size();
        if (form.equals("number")) {
            return Math.min(cap, (long) hi - lo + 1);
        }
        if (form.equals("one") || form.equals("yes_no")) {
            return Math.min(cap, n);
        }
        if (form.equals("order")) {
            return completions(c, 0, n, n, n, false).min(c).longValue();
        }
        if (weights != null) {
            return holding(new ArrayList<>(), cap);
        }
        if (max == 0) {
            return min == 0 ? 1 : 0;
        }
        if (rep && n == 0) {
            return min == 0 ? 1 : 0;
        }
        return completions(c, 0, n, min, rep ? max : Math.min(max, n), rep).min(c).longValue();
    }

    /** The whole answers that hold a partial answer of `m` picks, up to `cap`: the sets of `lo`..`hi` of `n`
     *  options that hold `m` given ones, or with `rep` the multisets, or for an order its completions. */
    private BigInteger completions(BigInteger cap, int m, int n, int lo0, int hi0, boolean repeat) {
        if (form.equals("order")) {
            BigInteger f = BigInteger.ONE;
            for (int i = 2; i <= n - m && f.compareTo(cap) < 0; i++) {
                f = f.multiply(BigInteger.valueOf(i));
            }
            return f;
        }
        BigInteger sum = BigInteger.ZERO;
        for (int k = Math.max(lo0, m); k <= hi0 && sum.compareTo(cap) < 0; k++) {
            int r = k - m;
            sum = sum.add(repeat ? choose(n + r - 1, r, cap) : choose(n - m, r, cap));
        }
        return sum;
    }

    /** The whole answers within the budget that hold the partial answer `picks`, up to `cap`. */
    private long holding(List<Integer> picks, long cap) {
        long left = budget;
        for (int i : picks) {
            left -= weights[i];
        }
        return left < 0 ? 0 : filled(0, picks.size(), left, picks, cap);
    }

    /** The ways to go on from `k` picks with options from place `at` on and `left` of the budget, up to `cap`. */
    private long filled(int at, int k, long left, List<Integer> held, long cap) {
        if (at == opts.size() || k == max) {
            return k >= min && k <= max ? 1 : 0;
        }
        long sum = 0;
        final int most = rep ? max - k : held.contains(at) ? 0 : 1;
        for (int c = 0; c <= most && (long) c * weights[at] <= left && sum < cap; c++) {
            sum += filled(at + 1, k + c, left - (long) c * weights[at], held, cap - sum);
        }
        return Math.min(sum, cap);
    }

    private static BigInteger choose(int a, int b, BigInteger cap) {
        if (b < 0 || a < b || a < 0) {
            return b == 0 && a >= -1 ? BigInteger.ONE : BigInteger.ZERO;
        }
        b = Math.min(b, a - b);
        BigInteger r = BigInteger.ONE;
        for (int i = 1; i <= b; i++) {
            r = r.multiply(BigInteger.valueOf(a - b + i)).divide(BigInteger.valueOf(i));
            if (r.compareTo(cap.shiftLeft(64)) > 0) {
                break;      // past the cap by far: the count is only compared with it
            }
        }
        return r;
    }

    /** Whether the answer `whole` holds the partial answer `part`: a set holds its picks (as a multiset where the
     *  ask repeats), an order begins with them. */
    private boolean holds(List<Integer> whole, List<Integer> part) {
        if (form.equals("order") || form.equals("one") || form.equals("yes_no")) {
            return whole.size() >= part.size() && whole.subList(0, part.size()).equals(part);
        }
        List<Integer> left = new ArrayList<>(whole);
        for (Integer i : part) {
            if (!left.remove(i)) {
                return false;
            }
        }
        return true;
    }

    /** The options open to the next pick after `picks`, and whether the answer may end there:
     *  anvil/v2/contract's open_picks. A pick or the stop is open while some whole answer that holds it is not
     *  in {@link #out}. Not for a number ask. */
    Open open(List<Integer> picks) {
        int n = opts.size();
        boolean order = form.equals("order");
        boolean repeat = form.equals("set") && rep;
        int hi0 = order ? n : max;
        int lo0 = order ? n : min;
        if (picks.size() >= hi0) {
            return new Open(new ArrayList<>(), out.isEmpty() || !out.contains(canon(picks)));
        }
        List<Integer> still = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            if (repeat || !picks.contains(i)) {
                still.add(i);
            }
        }
        boolean mayEnd = picks.size() >= lo0;
        if (out.isEmpty() && weights == null) {
            return new Open(still, mayEnd);
        }
        mayEnd = mayEnd && !out.contains(canon(picks));
        List<Integer> kept = new ArrayList<>();
        BigInteger cap = BigInteger.valueOf(out.size() + 1L);
        for (int i : still) {
            List<Integer> next = new ArrayList<>(picks);
            next.add(i);
            int held = 0;
            for (List<Integer> o : out) {
                if ((form.equals("number") ? false : onFace(o, null)) && holds(o, next)) {
                    held++;
                }
            }
            if (weights != null) {
                if (holding(next, held + 1L) > held) {
                    kept.add(i);
                }
                continue;
            }
            int top = order ? n : repeat ? hi0 : Math.min(hi0, n);
            if (completions(cap, next.size(), n, lo0, top, repeat).compareTo(BigInteger.valueOf(held)) > 0) {
                kept.add(i);
            }
        }
        return new Open(kept, mayEnd);
    }

    /** What {@link #open} gives. */
    static final class Open {
        final List<Integer> still;
        final boolean mayEnd;

        Open(List<Integer> still, boolean mayEnd) {
            this.still = still;
            this.mayEnd = mayEnd;
        }
    }

    /** The first whole answer not in {@link #out}, by the lowest open pick at each step: the answer of an ask
     *  that out has left one. For a number ask the one value. Null: none. */
    List<Integer> firstOpen() {
        if (form.equals("number")) {
            for (long v = lo; v <= hi; v++) {
                if (!out.contains(List.of((int) v))) {
                    return new ArrayList<>(List.of((int) v));
                }
            }
            return null;
        }
        List<Integer> picks = new ArrayList<>();
        while (true) {
            Open o = open(picks);
            if (o.mayEnd) {
                return picks;
            }
            if (o.still.isEmpty()) {
                return null;
            }
            picks.add(o.still.get(0));
        }
    }
}
