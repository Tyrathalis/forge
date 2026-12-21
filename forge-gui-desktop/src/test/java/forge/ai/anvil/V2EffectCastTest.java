package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.cost.Cost;
import forge.game.player.Player;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * Interface version 6, point 5 (registry O-191): the optional choices of a cast are the seat's asks wherever the cast
 * is made. A cast an effect makes asks its optional costs in the listing's form, one option for each combination
 * with the cast with none among them, a combination the payment cannot cover left out and more than four optional
 * costs offered as none and all with `trunc`; splice, an optional reduction and an optional static (North Star's
 * conversion) are asks; and spree's modes are the mode ask's.
 */
public class V2EffectCastTest extends V2SeatFixture {

    private static boolean kicked(final String opt) {
        return opt.contains("\"opt\":[\"Kicker");
    }

    @Test
    public void aCastAnEffectMakesAsksItsOptionalCostsInTheListingsForm() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 7, p);
        final Card drake = addCardToZone("Academy Drake", p, ZoneType.Hand);
        final Script script = new Script();
        script.on("playSaFromPlayEffect", null, a -> List.of(1));
        script.on("chooseOptionalCosts", null, a -> {
            for (int i = 0; i < a.opts.size(); i++) {
                if (kicked(a.opts.get(i))) {
                    return List.of(i);
                }
            }
            return null;
        });
        final V2Controller c = sit(game, p, script);
        frame(game);
        final SpellAbility sa = drake.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        AssertJUnit.assertTrue("the cast stands" + script.dump(), c.playSaFromPlayEffect(sa));
        final List<Seen> asked = script.of("chooseOptionalCosts", null);
        AssertJUnit.assertEquals(script.dump(), 1, asked.size());
        final List<String> opts = asked.get(0).opts;
        AssertJUnit.assertEquals("the cast with none and the kicked cast: " + opts, 2, opts.size());
        AssertJUnit.assertFalse("the first is the cast with none: " + opts.get(0), opts.get(0).contains("\"opt\""));
        AssertJUnit.assertTrue("the second is kicked, named as the listing names it: " + opts.get(1),
                kicked(opts.get(1)));
        AssertJUnit.assertTrue(opts.get(1), opts.get(1).contains("\"id\":{\"ak\":"));
        resolve(game);
        AssertJUnit.assertEquals("the kicker was paid", 7, tapped(p, "Island"));
        final Card now = game.getCardState(drake);
        AssertJUnit.assertEquals(2, now.getCounters(CounterEnumType.P1P1));
        AssertJUnit.assertEquals(1, decs("chooseOptionalCosts", null).size());
        AssertJUnit.assertNull(noStock(game).get("stock:chooseOptionalCosts(SpellAbility,List)"));
    }

    @Test
    public void aCombinationThePaymentCannotCoverIsNotOffered() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 3, p);
        final Card drake = addCardToZone("Academy Drake", p, ZoneType.Hand);
        final Script script = new Script();
        script.on("playSaFromPlayEffect", null, a -> List.of(1));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final SpellAbility sa = drake.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        AssertJUnit.assertTrue(c.playSaFromPlayEffect(sa));
        final List<Dec> asked = decs("chooseOptionalCosts", null);
        AssertJUnit.assertEquals(lines.toString(), 1, asked.size());
        AssertJUnit.assertTrue("only the cast with none: forced", asked.get(0).forced);
        AssertJUnit.assertEquals(Integer.valueOf(1), noStock(game).get("optional_cost_closed"));
    }

    @Test
    public void moreThanFourOptionalCostsAreOfferedAsNoneAndAllWithTrunc() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        final Script script = new Script();
        final V2Controller c = sit(game, p, script);
        frame(game);
        final SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        final List<OptionalCostValue> five = new ArrayList<>();
        for (int i = 0; i < 5; i++) {
            five.add(new OptionalCostValue(OptionalCost.Kicker1, new Cost("0", false)));
        }
        AssertJUnit.assertTrue(c.chooseOptionalCosts(sa, five).isEmpty());
        final Dec d = decs("chooseOptionalCosts", null).get(0);
        AssertJUnit.assertTrue(d.line, d.line.contains("\"trunc\":{\"why\":\"optional_costs\"}"));
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(Integer.valueOf(1), n.get("optional_costs_capped"));
        // of the 31 combinations with a cost only `all` is tried (these made-up costs cannot be paid), not 31
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("optional_cost_closed"));
    }

    @Test
    public void spliceIsTheSeatsAsk() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Island", 3, p);
        addCard("Mountain", p);
        fillLibrary(p, 5);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        final Card everdream = addCardToZone("Everdream", p, ZoneType.Hand);
        final Script script = new Script().play(bolt);
        script.on("chooseCardsForSplice", null, a -> picks(a, e(everdream)));
        script.on("chooseTargetsFor", null, a -> a.opts.size() > 1 ? picks(a, "\"pi\":0") : null);
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        AssertJUnit.assertEquals(script.dump(), 1, script.of("chooseCardsForSplice", null).size());
        AssertJUnit.assertEquals(17, opp.getLife());
        AssertJUnit.assertEquals("Everdream's draw was spliced on; Everdream stays in hand", ZoneType.Hand,
                zone(game, everdream));
        AssertJUnit.assertEquals(2, p.getCardsIn(ZoneType.Hand).size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertNull(n.get("stock:chooseCardsForSplice(SpellAbility,List)"));
    }

    @Test
    public void spreesModesOfACastAnEffectMakesAreTheModeAsk() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 3, p);
        final Card cross = addCardToZone("Caught in the Crossfire", p, ZoneType.Hand);
        final Script script = new Script();
        script.on("playSaFromPlayEffect", null, a -> List.of(1));
        script.on("chooseModeForAbility", null, a -> List.of(1));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final SpellAbility sa = cross.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        AssertJUnit.assertTrue(script.dump(), c.playSaFromPlayEffect(sa));
        AssertJUnit.assertEquals(script.dump(), 1, script.of("chooseModeForAbility", null).size());
        AssertJUnit.assertEquals("{R}{R} and one mode's {1}", 3, tapped(p, "Mountain"));
        noStock(game);
    }

    @Test
    public void anOptionalReductionAndAnOptionalStaticAreAsks() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card star = addCard("North Star", p);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        final Script script = new Script();
        script.on("confirmStaticApplication", null, a -> List.of(1));
        script.on("chooseNumberForCostReduction", null, a -> List.of(a.hi));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        AssertJUnit.assertTrue(c.confirmStaticApplication(star, null, "spend as any type?", null));
        AssertJUnit.assertEquals(3, c.chooseNumberForCostReduction(sa, 0, 3));
        final Dec yes = decs("confirmStaticApplication", null).get(0);
        AssertJUnit.assertEquals("yes_no", yes.form);
        AssertJUnit.assertTrue(yes.line, yes.line.contains("\"host\":" + star.getId()));
        final Dec num = decs("chooseNumberForCostReduction", null).get(0);
        AssertJUnit.assertEquals(Integer.valueOf(0), num.lo);
        AssertJUnit.assertEquals(Integer.valueOf(3), num.hi);
        noStock(game);
    }
}
