package forge.ai.anvil;

import java.util.Set;
import java.util.TreeSet;

import forge.game.Game;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;

/**
 * Fixed stops (contracts 2.10): a priority ask of the model's seat is not put to the model at a step where the
 * seat acts under 1% of the time. A step is whose turn it is, the phase and whether the stack is empty. The list
 * is fitted on the first rung's games and is part of the recipe; until it is given, there is none and every ask
 * is put.
 *
 * <pre>-Danvil.v2.stops=own:UPKEEP:empty,other:DRAW:empty    -Danvil.v2.stops.share=0.05</pre>
 *
 * A skipped ask is written with its observation and its options and answered with the pass, as an ask that
 * offers the pass alone is (`skip` `stop`). A share of the asks at stopped steps is put all the same, drawn from
 * the game's seed, so the network is trained at every step. The frame's game record holds the list and the share.
 */
final class V2Stops {
    private static final Set<String> STEPS = new TreeSet<>();
    private static final double SHARE = Double.parseDouble(System.getProperty("anvil.v2.stops.share", "0.05"));

    static {
        for (String step : System.getProperty("anvil.v2.stops", "").split(",")) {
            if (step.isBlank()) {
                continue;
            }
            String[] part = step.trim().split(":");
            if (part.length != 3 || !(part[0].equals("own") || part[0].equals("other"))
                    || !(part[2].equals("empty") || part[2].equals("stack"))) {
                throw new IllegalArgumentException("anvil.v2.stops: a step is own|other:<PHASE>:empty|stack, not "
                        + step);
            }
            STEPS.add(step.trim());
        }
    }

    private V2Stops() {
    }

    static boolean on() {
        return !STEPS.isEmpty();
    }

    /** The list as the frame's game record holds it. */
    static String json() {
        StringBuilder sb = new StringBuilder("{\"share\":").append(SHARE).append(",\"steps\":[");
        int i = 0;
        for (String step : STEPS) {
            String[] part = step.split(":");
            sb.append(i++ > 0 ? "," : "").append("{\"own\":").append(part[0].equals("own")).append(",\"ph\":\"")
                    .append(part[1]).append("\",\"empty\":").append(part[2].equals("empty")).append('}');
        }
        return sb.append("]}").toString();
    }

    /** Whether the seat's priority ask, as the game stands, is at a stopped step. */
    static boolean at(Game g, Player p) {
        if (STEPS.isEmpty()) {
            return false;
        }
        PhaseHandler ph = g.getPhaseHandler();
        if (ph == null || ph.getPhase() == null) {
            return false;
        }
        return STEPS.contains((ph.isPlayerTurn(p) ? "own" : "other") + ":" + ph.getPhase().name() + ":"
                + (g.getStack().isEmpty() ? "empty" : "stack"));
    }

    /** A seat's draws of the share, a stream of its own from the game's seed. */
    static final class Share {
        private long x;

        Share(long seed) {
            this.x = seed;
        }

        /** Whether this ask at a stopped step is put to the model all the same. */
        boolean put() {
            x += 0x9E3779B97F4A7C15L;
            long z = x;
            z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
            z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
            z ^= z >>> 31;
            return (z >>> 11) * 0x1.0p-53 < SHARE;
        }
    }
}
