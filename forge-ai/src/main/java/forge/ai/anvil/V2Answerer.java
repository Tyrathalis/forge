package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;

import forge.game.Game;
import forge.game.player.Player;

/**
 * Who answers the asks of a seat v2's controller holds: the model through the wire, or a stand-in. An answer is
 * whole, in the ask's form (anvil/v2/contract): the places of the picked options, in pick order.
 */
public interface V2Answerer {
    /** The answer to a `one` ask over `n` options: a place in 0..n-1. `priority` marks the ask whose first
     *  option is the pass. */
    int one(Game g, Player p, String callback, int n, boolean priority);

    /** The answer to an ask that has more than one legal answer, in the ask's form: the places of the picked
     *  options in pick order, and for a number ask the one value. */
    List<Integer> answer(Game g, Player p, V2Ask a);

    /** The one legal answer of a forced ask (the contract's answers() reads 1). */
    static List<Integer> only(V2Ask a) {
        List<Integer> out = new ArrayList<>();
        if (a.form.equals("number")) {
            out.add(a.lo);
        } else if (a.form.equals("one") || a.form.equals("yes_no")) {
            out.add(0);
        } else if (a.form.equals("order") || a.min == a.opts.size() && !a.rep) {
            for (int i = 0; i < a.opts.size(); i++) {
                out.add(i);
            }
        } else if (a.rep && a.opts.size() == 1) {
            for (int i = 0; i < a.min; i++) {
                out.add(0);
            }
        }
        return out;
    }

    /** The log probability of the answer it last gave, one for each step of its decoder (contracts 4.4). */
    double[] logp();

    /** The stamp of the answers it gives, as the store names an answerer. */
    String by();

    /** What the game's record names as the seat's generating network. */
    String name();

    /** Its own state, kept with a mark and put back when the action is undone, so that an undone action leaves
     *  no trace in the answers that follow. */
    Object save();

    void restore(Object saved);

    /** A seeded stream of uniform answers: the stand-in of the proofs, kept as their instrument. It passes
     *  priority half the time when there is something to play, so a game moves. Its state is one counter. */
    final class Random implements V2Answerer {
        private final long seed;
        private long n;
        private double[] steps = new double[0];

        public Random(long seed) {
            this.seed = seed;
        }

        private long next() {
            long z = seed + (++n) * 0x9E3779B97F4A7C15L;
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            return (z ^ (z >>> 31)) >>> 1;
        }

        @Override
        public int one(Game g, Player p, String callback, int count, boolean priority) {
            if (count <= 1) {
                steps = new double[] {0.0};
                return 0;
            }
            if (priority) {
                if (next() % 2 == 0) {
                    steps = new double[] {Math.log(0.5)};
                    return 0;
                }
                steps = new double[] {Math.log(0.5 / (count - 1))};
                return 1 + (int) (next() % (count - 1));
            }
            steps = new double[] {-Math.log(count)};
            return (int) (next() % count);
        }

        /** One pick at a time, as the contract's open_picks has it: each step is uniform over the options still
         *  open and, where the answer may end, the stop. */
        @Override
        public List<Integer> answer(Game g, Player p, V2Ask a) {
            List<Integer> picks = new ArrayList<>();
            if (a.form.equals("number")) {
                long span = (long) a.hi - a.lo + 1;
                picks.add((int) (a.lo + next() % span));
                steps = new double[] {-Math.log(span)};
                return picks;
            }
            int n = a.opts.size();
            boolean order = a.form.equals("order");
            int hi = order ? n : a.max;
            int lo = order ? n : a.min;
            boolean rep = a.form.equals("set") && a.rep;
            List<Double> lp = new ArrayList<>();
            while (picks.size() < hi) {
                List<Integer> still = new ArrayList<>();
                for (int i = 0; i < n; i++) {
                    if (rep || !picks.contains(i)) {
                        still.add(i);
                    }
                }
                if (still.isEmpty()) {
                    break;
                }
                boolean mayEnd = picks.size() >= lo;
                int k = still.size() + (mayEnd ? 1 : 0);
                int r = (int) (next() % k);
                lp.add(-Math.log(k));
                if (r == still.size()) {
                    break;      // the stop
                }
                picks.add(still.get(r));
            }
            steps = new double[lp.size()];
            for (int i = 0; i < steps.length; i++) {
                steps[i] = lp.get(i);
            }
            return picks;
        }

        @Override
        public double[] logp() {
            return steps;
        }

        @Override
        public String name() {
            return "random:" + Long.toHexString(seed);
        }

        @Override
        public String by() {
            return "model";
        }

        @Override
        public Object save() {
            return n;
        }

        @Override
        public void restore(Object saved) {
            n = (Long) saved;
        }
    }
}
