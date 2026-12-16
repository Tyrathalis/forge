package forge.ai.simulation;

import forge.game.Game;
import forge.game.ability.AbilityFactory;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * PutCounterAll with a targeted placer (Shadrix Silverquill's third mode, "Placer$ ThisTargetedPlayer").
 * A charm resolves its other mode when this mode's only target has become illegal, and the stack has
 * by then removed that target. The mode then has no placer; the contract is that it does nothing
 * (CR 608.2b), where it used to read the first of an empty list and throw.
 */
public class CountersPutAllPlacerTest extends SimulationTest {

    private static SpellAbility countersMode(Card shadrix, Player activator) {
        SpellAbility sa = AbilityFactory.getAbility(shadrix, "Counters");
        sa.setActivatingPlayer(activator);
        return sa;
    }

    @Test
    public void testModeWithoutItsTargetDoesNothing() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);

        Card shadrix = addCard("Shadrix Silverquill", p);
        Card bears = addCard("Grizzly Bears", p);
        game.getAction().checkStateEffects(true);

        SpellAbility sa = countersMode(shadrix, p);
        Assert.assertTrue(sa.usesTargeting());
        Assert.assertTrue(sa.getTargets().isEmpty());

        sa.resolve();

        Assert.assertEquals(bears.getCounters(CounterEnumType.P1P1), 0);
    }

    @Test
    public void testTargetedPlayerPutsTheCounters() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Player opp = game.getPlayers().get(0);

        Card shadrix = addCard("Shadrix Silverquill", p);
        Card mine = addCard("Grizzly Bears", p);
        Card theirs = addCard("Runeclaw Bear", opp);
        game.getAction().checkStateEffects(true);

        SpellAbility sa = countersMode(shadrix, p);
        sa.getTargets().add(opp);

        sa.resolve();

        Assert.assertEquals(theirs.getCounters(CounterEnumType.P1P1), 1);
        Assert.assertEquals(mine.getCounters(CounterEnumType.P1P1), 0);
        Assert.assertEquals(shadrix.getCounters(CounterEnumType.P1P1), 0);
    }
}
