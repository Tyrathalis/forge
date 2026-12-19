package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;
import java.util.function.Predicate;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.ai.AITest;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.cost.Cost;
import forge.game.cost.CostPart;
import forge.game.cost.CostSacrifice;
import forge.game.cost.PaymentDecision;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The cost decisions of a seat without a screen: each part asks for the candidates and the bounds a person's seat
 * is given, a decline is no decision, and a selection the person's code would turn down is turned down.
 */
public class V2CostDecisionTest extends AITest {

    /** One ask for cards, as it was made. */
    private static final class Asked {
        final String part;
        final String step;
        final List<Card> options;
        final int min;
        final int max;
        final boolean optional;
        final Predicate<List<Card>> whole;

        Asked(final String part, final String step, final List<Card> options, final int min, final int max,
                final boolean optional, final Predicate<List<Card>> whole) {
            this.part = part;
            this.step = step;
            this.options = new ArrayList<>(options);
            this.min = min;
            this.max = max;
            this.optional = optional;
            this.whole = whole;
        }
    }

    /** Records every ask and answers an ask for cards as the test says. */
    private static final class Script implements V2CostDecision.Chooser {
        final List<Asked> asked = new ArrayList<>();
        Function<Asked, List<Card>> answer;

        @Override
        public List<Card> cards(final String part, final String step, final SpellAbility sa, final List<Card> options,
                final int min, final int max, final boolean optional, final Predicate<List<Card>> whole) {
            final Asked a = new Asked(part, step, options, min, max, optional, whole);
            asked.add(a);
            return answer.apply(a);
        }

        @Override
        public boolean confirm(final String part, final String step, final SpellAbility sa) {
            return true;
        }

        @Override
        public Player player(final String part, final String step, final SpellAbility sa, final List<Player> options,
                final boolean optional) {
            return options.get(0);
        }
    }

    /** The ability of Viscera Seer ("Sacrifice a creature: Scry 1"), activated by its controller. */
    private SpellAbility seerAbility(final Card seer, final Player p) {
        for (final SpellAbility sa : seer.getSpellAbilities()) {
            if (sa.getPayCosts() != null && sa.getPayCosts().hasSpecificCostType(CostSacrifice.class)) {
                sa.setActivatingPlayer(p);
                return sa;
            }
        }
        throw new AssertionError("Viscera Seer has no ability with a sacrifice");
    }

    private static CostPart part(final String cost) {
        return new Cost(cost, true).getCostParts().get(0);
    }

    private V2CostDecision decision(final Script script, final Player p, final SpellAbility sa) {
        return new V2CostDecision(script, p.getController(), p, false, sa, sa.getHostCard());
    }

    @Test
    public void aSacrificeAsksForOneOfThePermanentsThatCanBeSacrificedAndADeclineIsNoDecision() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Card seer = addCard("Viscera Seer", p);
        final Card bears = addCard("Grizzly Bears", p);
        addCard("Forest", p);
        addCard("Grizzly Bears", game.getPlayers().get(0));
        final SpellAbility sa = seerAbility(seer, p);
        final CostPart sac = sa.getPayCosts().getCostPartByType(CostSacrifice.class);

        final Script script = new Script();
        script.answer = a -> List.of(bears);
        final PaymentDecision pd = sac.accept(decision(script, p, sa));
        AssertJUnit.assertEquals(1, script.asked.size());
        final Asked a = script.asked.get(0);
        AssertJUnit.assertEquals("CostSacrifice", a.part);
        AssertJUnit.assertEquals("cards", a.step);
        AssertJUnit.assertEquals("the seat's own creatures and no other card", List.of(seer, bears), a.options);
        AssertJUnit.assertEquals(1, a.min);
        AssertJUnit.assertEquals(1, a.max);
        AssertJUnit.assertTrue("a cost that is not mandatory may be cancelled", a.optional);
        AssertJUnit.assertNull(a.whole);
        AssertJUnit.assertEquals(List.of(bears), new ArrayList<>(pd.cards));

        script.answer = x -> null;
        AssertJUnit.assertNull(sac.accept(decision(script, p, sa)));
    }

    @Test
    public void anAnswerOutsideTheCandidatesIsRefusedLoudly() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Card seer = addCard("Viscera Seer", p);
        final Card theirs = addCard("Grizzly Bears", game.getPlayers().get(0));
        final SpellAbility sa = seerAbility(seer, p);
        final CostPart sac = sa.getPayCosts().getCostPartByType(CostSacrifice.class);

        final Script script = new Script();
        script.answer = a -> List.of(theirs);
        try {
            sac.accept(decision(script, p, sa));
            AssertJUnit.fail("a card that is not a candidate was taken");
        } catch (final IllegalStateException expected) {
            AssertJUnit.assertTrue(expected.getMessage().contains("CostSacrifice/cards"));
        }
    }

    @Test
    public void tappingForTotalPowerTakesAnyNumberAndTurnsDownTooLittlePower() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Card seer = addCard("Viscera Seer", p);
        final Card bears = addCard("Grizzly Bears", p);
        final Card memnite = addCard("Memnite", p);
        final SpellAbility sa = seerAbility(seer, p);
        final CostPart tap = part("tapXType<Any/Creature.Other+withTotalPowerGE3>");

        final Script script = new Script();
        script.answer = a -> List.of(bears);
        AssertJUnit.assertNull("power 2 is not 3", tap.accept(decision(script, p, sa)));
        final Asked a = script.asked.get(0);
        AssertJUnit.assertEquals("CostTapType", a.part);
        AssertJUnit.assertEquals("the source is not among the other creatures", List.of(bears, memnite), a.options);
        AssertJUnit.assertEquals(0, a.min);
        AssertJUnit.assertEquals(2, a.max);
        AssertJUnit.assertTrue(a.optional);
        AssertJUnit.assertFalse(a.whole.test(List.of(bears)));
        AssertJUnit.assertTrue(a.whole.test(List.of(bears, memnite)));

        script.answer = x -> List.of(memnite, bears);
        final PaymentDecision pd = tap.accept(decision(script, p, sa));
        AssertJUnit.assertEquals("in the order picked", List.of(memnite, bears), new ArrayList<>(pd.cards));
    }

    @Test
    public void aDiscardOfDifferentNamesIsOneCardAtATimeFromAListThatLosesTheNameChosen() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Card seer = addCard("Viscera Seer", p);
        final Card forest = addCardToZone("Forest", p, ZoneType.Hand);
        final Card forest2 = addCardToZone("Forest", p, ZoneType.Hand);
        final Card mountain = addCardToZone("Mountain", p, ZoneType.Hand);
        final SpellAbility sa = seerAbility(seer, p);
        final CostPart discard = part("Discard<2/Card+WithDifferentNames>");

        final Script script = new Script();
        script.answer = a -> List.of(a.options.get(0));
        final PaymentDecision pd = discard.accept(decision(script, p, sa));
        AssertJUnit.assertEquals(2, script.asked.size());
        AssertJUnit.assertEquals(List.of(forest, forest2, mountain), script.asked.get(0).options);
        AssertJUnit.assertEquals("both Forests leave with the first", List.of(mountain), script.asked.get(1).options);
        AssertJUnit.assertEquals("card", script.asked.get(1).step);
        AssertJUnit.assertEquals(1, script.asked.get(1).min);
        AssertJUnit.assertEquals(List.of(forest, mountain), new ArrayList<>(pd.cards));
    }

    @Test
    public void aRevealOfOneColorAsksForTheFirstCardAndThenForCardsThatShareItsColor() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Card seer = addCard("Viscera Seer", p);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        final Card shock = addCardToZone("Shock", p, ZoneType.Hand);
        final Card counterspell = addCardToZone("Counterspell", p, ZoneType.Hand);
        final Card charm = addCardToZone("Izzet Charm", p, ZoneType.Hand);
        addCardToZone("Forest", p, ZoneType.Hand);
        final SpellAbility sa = seerAbility(seer, p);
        final CostPart reveal = part("Reveal<2/SameColor>");

        final Script script = new Script();
        script.answer = a -> a.step.equals("first") ? List.of(counterspell) : List.of(a.options.get(0));
        final PaymentDecision pd = reveal.accept(decision(script, p, sa));
        AssertJUnit.assertEquals(2, script.asked.size());
        AssertJUnit.assertEquals("a card that shares a color with no other is not offered",
                List.of(bolt, shock, counterspell, charm), script.asked.get(0).options);
        AssertJUnit.assertEquals("rest", script.asked.get(1).step);
        AssertJUnit.assertEquals(List.of(charm), script.asked.get(1).options);
        AssertJUnit.assertEquals(List.of(counterspell, charm), new ArrayList<>(pd.cards));
    }

    @Test
    public void countersComeOffOneAtATimeAndACardIsOfferedWhileItHasOneLeft() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Card seer = addCard("Viscera Seer", p);
        final Card bears = addCard("Grizzly Bears", p);
        final Card memnite = addCard("Memnite", p);
        bears.setCounters(CounterEnumType.P1P1, 2);
        memnite.setCounters(CounterEnumType.P1P1, 1);
        final SpellAbility sa = seerAbility(seer, p);
        final CostPart remove = part("RemoveAnyCounter<3/P1P1/Creature.YouCtrl/creatures you control>");

        final Script script = new Script();
        script.answer = a -> List.of(a.options.get(0));
        final PaymentDecision pd = remove.accept(decision(script, p, sa));
        AssertJUnit.assertEquals(3, script.asked.size());
        AssertJUnit.assertEquals(List.of(bears, memnite), script.asked.get(0).options);
        AssertJUnit.assertEquals(List.of(bears, memnite), script.asked.get(1).options);
        AssertJUnit.assertEquals("a card with no counter left is not offered", List.of(memnite),
                script.asked.get(2).options);
        AssertJUnit.assertEquals(2, pd.counterTable.get(null, bears, CounterEnumType.P1P1));
        AssertJUnit.assertEquals(1, pd.counterTable.get(null, memnite, CounterEnumType.P1P1));
        AssertJUnit.assertEquals("the decision writes nothing to the game", 2, bears.getCounters(CounterEnumType.P1P1));
    }
}
