package forge.ai.simulation;

import forge.game.Game;
import forge.game.ability.AbilityFactory;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * A mode of a charm whose target became illegal resolves with no target while another mode keeps the spell on the
 * stack (CR 608.2b). Two effects read the missing player and threw: a counter put by a targeted placer, and a
 * hidden-zone return from a targeted player (Mikey &amp; Mona, Mutant Sitters has both).
 */
public class ModeWithoutItsTargetTest extends SimulationTest {

    private static SpellAbility mode(Card host, String svar, Player activator) {
        SpellAbility sa = AbilityFactory.getAbility(host, svar);
        sa.setActivatingPlayer(activator);
        Assert.assertTrue(sa.usesTargeting());
        Assert.assertTrue(sa.getTargets().isEmpty());
        return sa;
    }

    @Test
    public void testCounterModeWithoutItsTargetDoesNothing() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Card host = addCard("Mikey & Mona, Mutant Sitters", p);
        Card bears = addCard("Grizzly Bears", p);
        game.getAction().checkStateEffects(true);

        mode(host, "DBPutCounter", p).resolve();

        Assert.assertEquals(bears.getCounters(CounterEnumType.P1P1), 0);
        Assert.assertEquals(host.getCounters(CounterEnumType.P1P1), 0);
    }

    @Test
    public void testHiddenReturnModeWithoutItsTargetDoesNothing() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Card host = addCard("Mikey & Mona, Mutant Sitters", p);
        Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        game.getAction().checkStateEffects(true);

        mode(host, "DBReturn", p).resolve();

        Assert.assertTrue(p.getCardsIn(ZoneType.Graveyard).contains(bears));
        Assert.assertTrue(p.getCardsIn(ZoneType.Hand).isEmpty());
    }
}
