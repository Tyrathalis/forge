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
    /**
     * The answer to an ask that has more than one legal answer, in the ask's form: the places of the picked
     * options in pick order, and for a number ask the one value. `s` is the place of the ask's record in the
     * game's frame, which is written before the answerer is asked (the wire sends it), or -1 when it could not be
     * written. Null when the ask is not answered: {@link #lost()} says the game is void, and otherwise
     * {@link #fault()} names the fault, for which the stock answer is applied once (contracts 2.2.3).
     */
    List<Integer> answer(Game g, Player p, V2Ask a, long s);

    /** The reason the last ask was not answered, of the contract's closed list; null when it was. */
    default String fault() {
        return null;
    }

    /** Why the answerer can answer nothing more of this game, which is then void (a deadline's expiry, a lost
     *  stream, a record the server does not hold); null while it can. */
    default String lost() {
        return null;
    }

    /** The temperature the last answer was drawn at, and whether it was the most likely answer taken without a
     *  draw (the frame's `mdl`). */
    default double temp() {
        return 1.0;
    }

    default boolean greedy() {
        return false;
    }

    /** The one legal answer of a forced ask (the contract's answers() reads 1). */
    static List<Integer> only(V2Ask a) {
        if (!a.out.isEmpty() || a.weights != null) {
            return a.firstOpen();       // the one answer the exclusions or a budget leave
        }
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

        /** A `one` ask over `count` options; `priority` marks the ask whose first option is the pass. */
        private int one(int count, boolean priority) {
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
        public List<Integer> answer(Game g, Player p, V2Ask a, long s) {
            List<Integer> picks = new ArrayList<>();
            if (a.priority) {
                picks.add(one(a.opts.size(), true));
                return picks;
            }
            if (a.form.equals("number")) {
                // uniform over the range less the values a failed prefix excludes (interface version 6, point 1)
                List<Long> gone = new ArrayList<>();
                for (List<Integer> o : a.out) {
                    long v = o.get(0);
                    if (v >= a.lo && v <= a.hi && !gone.contains(v)) {
                        gone.add(v);
                    }
                }
                gone.sort(null);
                long span = (long) a.hi - a.lo + 1 - gone.size();
                long v = a.lo + next() % span;
                for (long g0 : gone) {
                    if (g0 <= v) {
                        v++;
                    }
                }
                picks.add((int) v);
                steps = new double[] {-Math.log(span)};
                return picks;
            }
            List<Double> lp = new ArrayList<>();
            while (true) {
                V2Ask.Open o = a.open(picks);
                if (o.still.isEmpty()) {
                    break;
                }
                int k = o.still.size() + (o.mayEnd ? 1 : 0);
                int r = (int) (next() % k);
                lp.add(-Math.log(k));
                if (r == o.still.size()) {
                    break;      // the stop
                }
                picks.add(o.still.get(r));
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
