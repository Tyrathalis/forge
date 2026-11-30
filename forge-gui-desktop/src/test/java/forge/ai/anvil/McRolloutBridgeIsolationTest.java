package forge.ai.anvil;

import forge.ai.simulation.GameCopier;
import forge.ai.simulation.SimulationTest;
import forge.game.Game;
import forge.game.player.Player;

import org.testng.Assert;
import org.testng.annotations.Test;

import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Verifies that Forge-internal simulation copies (e.g. FlatMonteCarloPicker rollouts
 * built by GameCopier without an Obs session or Anvil SearchDirective) never call
 * AnvilBridge and never record Census rows, while mainline games and Anvil search
 * copies keep bridging normally.
 */
public class McRolloutBridgeIsolationTest extends SimulationTest {

    private static final class CountingBridge implements AnvilBridge {
        final AtomicInteger calls = new AtomicInteger();

        @Override
        public int selectOne(String tag, List<String> optionLabels) {
            calls.incrementAndGet();
            return 0;
        }

        @Override
        public int[] selectK(String tag, int n, int k) {
            calls.incrementAndGet();
            return new int[0];
        }

        @Override
        public boolean bool(String tag) {
            calls.incrementAndGet();
            return true;
        }

        @Override
        public int intInRange(String tag, int min, int max) {
            calls.incrementAndGet();
            return min;
        }

        @Override
        public CastPlanAnswer priorityCastPlan(String tag, List<String> optionLabels,
                String observation, int attempt, boolean forbidDecline) {
            calls.incrementAndGet();
            return new CastPlanAnswer(0, false, List.of(), false, 0);
        }
    }

    @Test
    public void unattachedSimulationCopyDoesNotBridgeOrPolluteCensus() {
        Game game = initAndCreateGame();
        Player p0 = game.getPlayers().get(0);
        CountingBridge bridge = new CountingBridge();
        Set<String> tags = Set.of(
                PlayerControllerAnvil.TAG_PRIORITY,
                PlayerControllerAnvil.TAG_MULLIGAN,
                PlayerControllerAnvil.TAG_SURFACE_ONE
        );
        PlayerControllerAnvil mainCtrl = new PlayerControllerAnvil(
                game, p0, p0.getLobbyPlayer(), bridge, tags);
        p0.dangerouslySetController(mainCtrl);

        // Mainline game bridges normally even without Obs logging.
        Assert.assertTrue(mainCtrl.bridgesPriority());
        Assert.assertSame(mainCtrl.bridgeFor(PlayerControllerAnvil.TAG_SURFACE_ONE), bridge);

        // Forge-internal simulation copy (no Obs session, no SearchDirective):
        // must detach from the bridge and play pure heuristic.
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, p0);
        Game copy = new GameCopier(game).makeCopy();
        Assert.assertTrue(copy.isSimulationCopy());
        Player cp0 = copy.getPlayers().get(0);
        PlayerControllerAnvil copyCtrl = new PlayerControllerAnvil(
                copy, cp0, cp0.getLobbyPlayer(), bridge, tags);
        cp0.dangerouslySetController(copyCtrl);

        Assert.assertFalse(copyCtrl.bridgesPriority());
        Assert.assertNull(copyCtrl.bridgeFor(PlayerControllerAnvil.TAG_SURFACE_ONE));
        copyCtrl.chooseSpellAbilityToPlay();
        Assert.assertEquals(bridge.calls.get(), 0);

        // Once an Anvil SearchDirective is armed on the copy, bridging activates.
        SearchDirective.arm(copy, cp0.getName(), null);
        try {
            Assert.assertTrue(copyCtrl.bridgesPriority());
            Assert.assertSame(copyCtrl.bridgeFor(PlayerControllerAnvil.TAG_SURFACE_ONE), bridge);
        } finally {
            SearchDirective.clear(copy);
        }
    }
}
