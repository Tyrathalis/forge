package forge.ai.anvil;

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
        private double last;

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
                last = 0.0;
                return 0;
            }
            if (priority) {
                if (next() % 2 == 0) {
                    last = Math.log(0.5);
                    return 0;
                }
                last = Math.log(0.5 / (count - 1));
                return 1 + (int) (next() % (count - 1));
            }
            last = -Math.log(count);
            return (int) (next() % count);
        }

        @Override
        public double[] logp() {
            return new double[] {last};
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
