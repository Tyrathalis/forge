package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * The failed prefixes of one scope (interface version 6, point 1; registry O-181): of one option in one priority
 * window, where a refused action is undone, or of one callback's invocations that the engine judges whole and
 * asks again (a declaration, a target set, a cost part's set).
 *
 * A scope's path is the seat's asks since the attempt began, each with the answer that was applied. A refusal
 * excludes the path up to its last choice, the last ask the model answered with more than one answer open: a
 * forced ask, a fault's and the heuristic's are no decision. The undo puts the random stream back, so the same
 * answers meet the same failure, and the exclusion is sound. When an ask's every answer is excluded, the answer
 * before it that led there is excluded in turn; when no choice is left before it, every continuation of the
 * scope is excluded ({@link #exhausted}).
 *
 * On a later attempt an ask whose earlier answers match an excluded prefix is given the prefix's last answer in
 * {@link V2Ask#out}. An ask is matched by its place among the attempt's asks and by the answers before it, and
 * its identity ({@link #id}) is checked: where it differs the scope's exclusions are dropped and counted.
 *
 * The bridge's classes are not saved by a mark, so a scope outlives the undo of the attempt it watched.
 */
final class V2Excl {
    /** How many whole answers an ask may have and still be exhausted; past it an ask is taken never to be. */
    static final long CAP = 1L << 16;

    /** One ask of a path. */
    /** A refusal no prefix is established for: {@link #fail} after a fault, or after the proof's own refusal that the
     *  attempt went on from. */
    static final String UNATTRIBUTED = "?";

    static final class Step {
        /** What the ask was ({@link #id}). */
        final String id;
        /** The answer applied, in the form {@link V2Ask#out} holds it; null where the row holds none. */
        final List<Integer> ans;
        /** The model answered it with more than one answer open. */
        final boolean choice;
        /** Its whole answers on its face, up to {@link #CAP}. */
        final long total;
        /** Its place in the frame; -1 where it was not written. */
        final long s;
        /** It came to a fault: the heuristic answered it, or nothing did. */
        final boolean fault;

        Step(String id, List<Integer> ans, boolean choice, long total, long s) {
            this(id, ans, choice, total, s, false);
        }

        Step(String id, List<Integer> ans, boolean choice, long total, long s, boolean fault) {
            this.id = id;
            this.ans = ans;
            this.choice = choice;
            this.total = total;
            this.s = s;
            this.fault = fault;
        }
    }

    /** A scope that excludes nothing: a judged play's and a recorded seat's, whose asks the model does not answer. */
    final boolean inert;

    V2Excl() {
        this(false);
    }

    V2Excl(boolean inert) {
        this.inert = inert;
    }

    private final List<List<Step>> failed = new ArrayList<>();
    private List<Step> path = new ArrayList<>();
    /** The refusals that excluded a prefix (not those that exhausted the scope at once). */
    int refused;
    /** Every continuation of the scope is excluded. */
    boolean exhausted;
    /** The last refusal, as {@link #replay} reads it: empty where it exhausted the scope at once. */
    String last;

    /** What an ask is, for a match: its callback, step, form and the shape of its menu. */
    static String id(V2Ask a) {
        // What the ask is about is part of its place: a colour or a division asked for one card is not the same
        // ask for another, whatever order the cards were picked in (O-181).
        return a.cb + "|" + a.step + "|" + a.form + "|"
                + (a.form.equals("number") ? a.lo + ".." + a.hi : a.opts.size() + ":" + a.min + ".." + a.max)
                + (a.weights == null ? "" : ":" + a.budget + java.util.Arrays.toString(a.weights))
                + "|" + a.q + "|" + a.subj + "|" + (a.host == null ? "" : a.host.getId()) + "|" + a.ak + a.aboutKey();
    }

    /** An attempt begins: its path is empty. */
    void begin() {
        path = new ArrayList<>();
        blame = -1;
        injected = false;
        wentOn = false;
    }

    /** The undo point's proof put a refusal of its own into the attempt, and whether the attempt then went on. */
    private boolean injected;
    private boolean wentOn;

    /** The undo point's proof puts a refusal of its own into the attempt here. Where the attempt goes on past it (a
     *  mana ability's cost cancelled, so that the payment asks for another source), the asks that follow are ones
     *  the seat's answers alone never lead to, and {@link #fail} excludes nothing. */
    void injected() {
        injected = true;
    }

    /** Where the failure the next {@link #fail} records is established: before the step at this place of the path,
     *  whatever choices follow it; -1 for the last choice. */
    private int blame = -1;

    /** The failure to come lies before the steps from `at` on: a payment no order of sources could make (N8). */
    void blameBefore(int at) {
        if (!inert && at >= 0 && at <= path.size()) {
            blame = at;
        }
    }

    /** The steps of the attempt begun last. */
    int steps() {
        return path.size();
    }

    /** Takes the last `n` steps off the path: an attempt of an invocation inside this scope that was refused and
     *  asked again, which no replay repeats (Neon's review of the build, N9). */
    void forget(int n) {
        if (!inert && n > 0 && path.size() >= n) {
            path.subList(path.size() - n, path.size()).clear();
        }
    }

    /** The answers excluded at the ask that comes next on the path; null where an excluded prefix that reaches
     *  this place names another ask, which is a mismatch. */
    List<List<Integer>> outAt(String id) {
        final int k = path.size();
        if (inert) {
            return new ArrayList<>();
        }
        List<List<Integer>> out = new ArrayList<>();
        for (List<Step> f : failed) {
            if (f.size() != k + 1) {
                continue;
            }
            int i = 0;
            while (i < k && f.get(i).id.equals(path.get(i).id) && Objects.equals(f.get(i).ans, path.get(i).ans)) {
                i++;
            }
            if (i < k) {
                if (!f.get(i).id.equals(path.get(i).id)) {
                    return null;        // the same answers before it led to another ask
                }
                continue;
            }
            Step at = f.get(k);
            if (!at.id.equals(id)) {
                return null;
            }
            if (at.ans != null && !out.contains(at.ans)) {
                out.add(at.ans);
            }
        }
        return out;
    }

    /** The exclusions are dropped (a mismatch): the scope offers everything again. */
    void drop() {
        failed.clear();
        exhausted = false;
    }

    /** An ask of the attempt was answered. */
    void record(V2Ask a, List<Integer> ans, boolean choice, long s) {
        if (inert) {
            return;
        }
        wentOn |= injected;
        path.add(new Step(id(a), ans == null ? null : a.form.equals("number") ? ans : a.canon(ans), choice,
                a.total(CAP), s, "fault".equals(a.by)));
    }

    /** The attempt was refused: the path up to its last choice is excluded. Returns the ask the failure is
     *  established at, or null where no choice precedes it and the scope is exhausted. */
    Step fail() {
        if (inert) {
            return null;
        }
        final int end = blame >= 0 ? blame : path.size();
        blame = -1;
        if (wentOn) {
            // the path holds what an injection led to, which no replay of the seat's answers meets
            refused++;
            last = UNATTRIBUTED;
            return null;
        }
        int j = lastChoice(path, end - 1);
        for (int i = j + 1; i < end; i++) {
            if (path.get(i).fault) {
                // A fault after the last choice establishes nothing: the heuristic's answer, or none, may be what
                // the engine refused, and an answer the seat could give may stand (O-181; Astra's review of the
                // build, 3a). Nothing is excluded, and the refusal counts toward the option's closure as a
                // truncation.
                refused++;
                last = UNATTRIBUTED;
                return null;
            }
        }
        if (j < 0) {
            exhausted = true;
            last = "";
            return null;
        }
        refused++;
        List<Step> p = new ArrayList<>(path.subList(0, j + 1));
        last = write(p);
        add(p);
        return path.get(j);
    }

    /** A refusal the run an oracle follows saw ({@link #last}), applied as {@link #fail} applied it. */
    void replay(String refusal) {
        if (UNATTRIBUTED.equals(refusal)) {
            refused++;
            last = refusal;
            return;
        }
        if (refusal == null || refusal.isEmpty()) {
            exhausted = true;
            last = "";
            return;
        }
        refused++;
        last = refusal;
        add(read(refusal));
    }

    private static int lastChoice(List<Step> p, int from) {
        for (int i = from; i >= 0; i--) {
            if (p.get(i).choice) {
                return i;
            }
        }
        return -1;
    }

    /** Excludes `p`; where that leaves its last ask no answer, the answer before it that led there goes too. */
    private void add(List<Step> p) {
        failed.add(p);
        final int k = p.size() - 1;
        Step at = p.get(k);
        if (at.total <= 0 || at.total >= CAP) {
            return;
        }
        Set<List<Integer>> gone = new HashSet<>();
        for (List<Step> f : failed) {
            if (f.size() == k + 1 && same(f, p, k) && f.get(k).id.equals(at.id) && f.get(k).ans != null) {
                gone.add(f.get(k).ans);
            }
        }
        if (gone.size() < at.total) {
            return;
        }
        int j = lastChoice(p, k - 1);
        if (j < 0) {
            exhausted = true;
            return;
        }
        add(new ArrayList<>(p.subList(0, j + 1)));
    }

    private static boolean same(List<Step> a, List<Step> b, int k) {
        for (int i = 0; i < k; i++) {
            if (!a.get(i).id.equals(b.get(i).id) || !Objects.equals(a.get(i).ans, b.get(i).ans)) {
                return false;
            }
        }
        return true;
    }

    // a refusal as the undo point's proof carries it from one arm to the other

    private static final char STEP = '\u001e';
    private static final char FIELD = '\u001f';

    private static String write(List<Step> p) {
        StringBuilder sb = new StringBuilder();
        for (Step st : p) {
            if (sb.length() > 0) {
                sb.append(STEP);
            }
            sb.append(st.id).append(FIELD).append(st.ans == null ? "-" : st.ans.toString().replace(" ", ""))
                    .append(FIELD).append(st.choice ? 1 : 0).append(FIELD).append(st.total);
        }
        return sb.toString();
    }

    private static List<Step> read(String text) {
        List<Step> p = new ArrayList<>();
        for (String one : text.split(String.valueOf(STEP), -1)) {
            String[] f = one.split(String.valueOf(FIELD), -1);
            List<Integer> ans = null;
            if (!f[1].equals("-")) {
                ans = new ArrayList<>();
                String body = f[1].substring(1, f[1].length() - 1);
                if (!body.isEmpty()) {
                    for (String x : body.split(",")) {
                        ans.add(Integer.parseInt(x));
                    }
                }
            }
            p.add(new Step(f[0], ans, f[2].equals("1"), Long.parseLong(f[3]), -1));
        }
        return p;
    }
}
