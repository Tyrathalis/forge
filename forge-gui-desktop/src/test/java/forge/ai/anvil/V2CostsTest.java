package forge.ai.anvil;

import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * The seat pays each kind of cost part by its own asks, through a real cast or activation (v2 interface, version
 * 5, point 17): the ask is filed under the callback that hands the engine the decision maker, its step is the
 * part's name and the step's, and what the seat picks is what the engine takes.
 */
public class V2CostsTest extends V2SeatFixture {

    private static final String CB = "getCostDecisionMaker";

    /** The one cost ask of a play, with the shape every cost ask has. */
    private Seen costAsk(final Script script, final String step, final int min, final int max, final int options) {
        final List<Seen> asks = script.of(CB, null);
        AssertJUnit.assertEquals("one cost ask" + script.dump() + dumpDecs(), 1, asks.size());
        final Seen a = asks.get(0);
        AssertJUnit.assertEquals(step, a.step);
        AssertJUnit.assertEquals("set", a.form);
        AssertJUnit.assertEquals(min, a.min);
        AssertJUnit.assertEquals(max, a.max);
        AssertJUnit.assertEquals(a.opts.toString(), options, a.opts.size());
        AssertJUnit.assertEquals(0, a.catt);
        return a;
    }

    @Test
    public void aSacrificeIsTheSeatsPick() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card vampire = addCard("Bloodthrone Vampire", p);
        final Card bears = addCard("Grizzly Bears", p);
        final Card giant = addCard("Hill Giant", p);
        final Script script = new Script().play(vampire);
        script.on(CB, null, a -> picks(a, e(giant)));
        sit(game, p, script);
        frame(game);
        round(game);
        final Seen a = costAsk(script, "CostSacrifice.cards", 1, 1, 3);
        AssertJUnit.assertTrue("the Vampire itself is a creature it may sacrifice", has(a.opts, e(vampire)));
        AssertJUnit.assertEquals(ZoneType.Graveyard, zone(game, giant));
        AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, bears));
        AssertJUnit.assertEquals(1, game.getStack().size());
        resolve(game);
        AssertJUnit.assertEquals(3, vampire.getNetPower());
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void aDiscardIsTheSeatsPick() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card imp = addCard("Putrid Imp", p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        final Script script = new Script().play(imp);
        script.on(CB, null, a -> picks(a, e(giant)));
        sit(game, p, script);
        frame(game);
        round(game);
        costAsk(script, "CostDiscard.cards", 1, 1, 2);
        AssertJUnit.assertEquals(ZoneType.Graveyard, zone(game, giant));
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, bears));
        AssertJUnit.assertEquals(1, game.getStack().size());
        noStock(game);
        assertCallsConsistent();
    }

    /** An exile from the graveyard beside a mana part, a tap and a target. `strict`: the ask is held to point 17
     *  (filed under the decision maker's callback, its step the part's name, its range what the part takes). */
    private void exileFromGraveyard(final boolean strict) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        final Card lavamancer = ready("Grim Lavamancer", p);
        final Card mountain = addCard("Mountain", p);
        final Card g1 = addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        final Card g2 = addCardToZone("Hill Giant", p, ZoneType.Graveyard);
        final Card g3 = addCardToZone("Shock", p, ZoneType.Graveyard);
        final Script script = new Script().play(lavamancer);
        script.on(CB, null, a -> picks(a, e(g1), e(g3)));
        script.on("chooseCardsForZoneChange", null, a -> picks(a, e(g1), e(g3)));
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        round(game);
        if (strict) {
            costAsk(script, "CostExile.cards", 2, 2, 3);
        } else {
            final List<Seen> asks = script.of("chooseCardsForZoneChange", null);
            AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, asks.size());
            AssertJUnit.assertEquals("the three cards of the graveyard: " + asks.get(0).opts, 3,
                    asks.get(0).opts.size());
            AssertJUnit.assertEquals(2, asks.get(0).max);
        }
        AssertJUnit.assertEquals(ZoneType.Exile, zone(game, g1));
        AssertJUnit.assertEquals(ZoneType.Graveyard, zone(game, g2));
        AssertJUnit.assertEquals(ZoneType.Exile, zone(game, g3));
        AssertJUnit.assertTrue(lavamancer.isTapped() && mountain.isTapped());
        resolve(game);
        AssertJUnit.assertEquals(life - 2, opp.getLife());
        noStock(game);
        assertCallsConsistent();
    }

    /** An exile from a graveyard is a cost ask of exactly what the part takes (point 17), and the two cards the
     *  seat picks are the two exiled. */
    @Test
    public void anExileFromTheGraveyardIsAskedAsACostPart() {
        exileFromGraveyard(true);
    }

    /** Crew 1: one of two creatures is tapped, and it is the one picked. */
    @Test
    public void aCrewIsTheSeatsPick() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card copter = addCard("Smuggler's Copter", p);
        final Card bears = ready("Grizzly Bears", p);
        final Card giant = ready("Hill Giant", p);
        final Script script = new Script().play(copter);
        script.on(CB, null, a -> picks(a, e(giant)));
        sit(game, p, script);
        frame(game);
        round(game);
        final List<Seen> asks = script.of(CB, null);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, asks.size());
        AssertJUnit.assertEquals("CostTapType.cards", asks.get(0).step);
        AssertJUnit.assertEquals("the two creatures: " + asks.get(0).opts, 2, asks.get(0).opts.size());
        AssertJUnit.assertTrue(giant.isTapped());
        AssertJUnit.assertFalse(bears.isTapped());
        resolve(game);
        AssertJUnit.assertTrue(copter.isCreature());
        noStock(game);
        assertCallsConsistent();
    }

    /** Crew 2 with creatures of power 1, 1 and 3: a set whose power is too little is refused as a whole, the
     *  refusal is a `redo`, and the ask comes again with its attempt counted (points 2 and 17). */
    @Test
    public void aCrewTooWeakIsRefusedAndAskedAgain() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card freighter = addCard("Renegade Freighter", p);
        final Card elves = ready("Llanowar Elves", p);
        final Card goblin = ready("Raging Goblin", p);
        final Card giant = ready("Hill Giant", p);
        final Script script = new Script().play(freighter);
        script.on(CB, null, a -> a.catt == 0 ? picks(a, e(elves)) : picks(a, e(elves), e(goblin)));
        sit(game, p, script);
        frame(game);
        round(game);
        final List<Seen> asks = script.of(CB, null);
        AssertJUnit.assertEquals("asked, refused, asked again" + script.dump() + dumpDecs(), 2, asks.size());
        AssertJUnit.assertEquals("CostTapType.cards", asks.get(0).step);
        AssertJUnit.assertTrue("the ask says its sets are judged whole", asks.get(0).whole);
        AssertJUnit.assertEquals(0, asks.get(0).catt);
        AssertJUnit.assertEquals(1, asks.get(1).catt);
        AssertJUnit.assertTrue("the second attempt is an invocation of its own", asks.get(1).call != asks.get(0).call);
        final List<String> redo = marks("redo");
        AssertJUnit.assertEquals(dumpDecs(), 1, redo.size());
        AssertJUnit.assertEquals("refused", str(redo.get(0), "why"));
        AssertJUnit.assertEquals(String.valueOf(asks.get(0).call), num(redo.get(0), "call"));
        AssertJUnit.assertTrue(elves.isTapped() && goblin.isTapped());
        AssertJUnit.assertFalse(giant.isTapped());
        AssertJUnit.assertEquals(1, game.getStack().size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "whole_refused:getCostDecisionMaker"));
        assertCallsConsistent();
    }

    /** A return to hand, with a target after it. */
    @Test
    public void AReturnToHandIsTheSeatsPick() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card ranger = addCard("Quirion Ranger", p);
        final List<Card> forests = addCards("Forest", 2, p);
        final Card swamp = addCard("Swamp", p);
        final Card bears = ready("Grizzly Bears", p);
        bears.setTapped(true);
        final Script script = new Script().play(ranger);
        script.on(CB, null, a -> picks(a, e(forests.get(1))));
        script.on("chooseTargetsFor", "target", a -> picks(a, e(bears)));
        sit(game, p, script);
        frame(game);
        round(game);
        final Seen a = costAsk(script, "CostReturn.cards", 1, 1, 2);
        AssertJUnit.assertFalse("a Swamp is no Forest", has(a.opts, e(swamp)));
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, forests.get(1)));
        AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, forests.get(0)));
        resolve(game);
        AssertJUnit.assertFalse(bears.isTapped());
        noStock(game);
        assertCallsConsistent();
    }

    /** A counter removed from one of two creatures that have one. */
    @Test
    public void aCounterIsRemovedFromTheSeatsPick() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card ghave = addCard("Ghave, Guru of Spores", p);
        ghave.addCounterInternal(CounterEnumType.P1P1, 2, p, false, null, null);
        final Card bears = addCard("Grizzly Bears", p);
        bears.addCounterInternal(CounterEnumType.P1P1, 1, p, false, null, null);
        final Card giant = addCard("Hill Giant", p);
        final Card mountain = addCard("Mountain", p);
        final Script script = new Script().play(ghave, "Saproling");
        script.on(CB, null, a -> has(a.opts, e(bears)) ? picks(a, e(bears)) : null);
        sit(game, p, script);
        frame(game);
        round(game);
        final List<Seen> asks = script.of(CB, null);
        AssertJUnit.assertFalse("a cost ask" + script.dump() + dumpDecs(), asks.isEmpty());
        AssertJUnit.assertTrue(asks.get(0).step, asks.get(0).step.startsWith("CostRemoveCounter."));
        AssertJUnit.assertEquals("the two creatures with a counter: " + asks.get(0).opts, 2, asks.get(0).opts.size());
        AssertJUnit.assertFalse(has(asks.get(0).opts, e(giant)));
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, game.getStack().size());
        AssertJUnit.assertEquals(0, bears.getCounters(CounterEnumType.P1P1));
        AssertJUnit.assertEquals(2, ghave.getCounters(CounterEnumType.P1P1));
        AssertJUnit.assertTrue(mountain.isTapped());
        resolve(game);
        AssertJUnit.assertEquals(1, p.getCardsIn(ZoneType.Battlefield).stream()
                .filter(c -> c.getName().contains("Saproling")).count());
        noStock(game);
        assertCallsConsistent();
    }

    /** Life paid as a cost: the seat chose the action, so the confirmation is no ask, and it is counted. */
    @Test
    public void lifeIsPaidAsACost() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card greed = addCard("Greed", p);
        final Card swamp = addCard("Swamp", p);
        addCardToZone("Hill Giant", p, ZoneType.Library);
        final Script script = new Script().play(greed);
        sit(game, p, script);
        frame(game);
        final int life = p.getLife();
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, game.getStack().size());
        AssertJUnit.assertEquals(life - 2, p.getLife());
        AssertJUnit.assertTrue(swamp.isTapped());
        AssertJUnit.assertTrue("no cost ask: the yes repeats the choice of the action", script.of(CB, null).isEmpty());
        resolve(game);
        AssertJUnit.assertEquals(1, p.getCardsIn(ZoneType.Hand).size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("cost_confirmed:CostPayLife"));
        assertCallsConsistent();
    }

    /** A reveal from the hand: the card revealed sets the damage, and it is the one picked. */
    @Test
    public void aRevealIsTheSeatsPick() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Forest", 3, p);
        final Card charge = addCardToZone("Charge of the Forever-Beast", p, ZoneType.Hand);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        addCardToZone("Shock", p, ZoneType.Hand);
        final Card target = addCard("Hill Giant", opp);
        final Script script = new Script().play(charge);
        script.on(CB, null, a -> picks(a, e(giant)));
        script.on("chooseTargetsFor", "target", a -> picks(a, e(target)));
        sit(game, p, script);
        frame(game);
        round(game);
        final Seen a = costAsk(script, "CostReveal.cards", 1, 1, 2);
        AssertJUnit.assertTrue("the two creature cards in hand", has(a.opts, e(bears)) && has(a.opts, e(giant)));
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, charge));
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, giant));
        resolve(game);
        AssertJUnit.assertEquals("the damage is the revealed card's power" + script.dump() + dumpDecs(), 3,
                target.getDamage());
        noStock(game);
        assertCallsConsistent();
    }

    /**
     * The answerer returns nothing at a cost step (case 11). A cost step has no stock answer of its own: the
     * invocation is closed by a `redo` that names the fault, the answer record says `fault` and why, and the
     * game goes on with the seat in its place.
     */
    @Test
    public void aFaultAtACostStepIsARedoAndTheGameGoesOn() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card vampire = addCard("Bloodthrone Vampire", p);
        final Card bears = addCard("Grizzly Bears", p);
        final Card giant = addCard("Hill Giant", p);
        final Script script = new Script().play(vampire);
        script.on(CB, null, a -> FAULT);
        final V2Controller c = sit(game, p, script);
        frame(game);
        round(game);
        final List<Seen> asks = script.of(CB, null);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, asks.size());
        final List<Dec> decs = decs(CB, null);
        final String ret = ret(decs.get(0).s);
        AssertJUnit.assertEquals(ret, "fault", str(ret, "by"));
        AssertJUnit.assertEquals(ret, "model_error", str(ret, "why"));
        final List<String> redo = marks("redo");
        AssertJUnit.assertEquals(dumpDecs(), 1, redo.size());
        AssertJUnit.assertEquals("fault:model_error", str(redo.get(0), "why"));
        AssertJUnit.assertEquals(String.valueOf(decs.get(0).call), num(redo.get(0), "call"));
        AssertJUnit.assertSame("the seat is in its place", c, p.getController());
        // the heuristic finishes the action: a creature was sacrificed and the ability is on the stack
        final int left = (zone(game, vampire) == ZoneType.Battlefield ? 1 : 0)
                + (zone(game, bears) == ZoneType.Battlefield ? 1 : 0) + (zone(game, giant) == ZoneType.Battlefield ? 1 : 0);
        AssertJUnit.assertEquals("the heuristic paid the cost" + dumpDecs(), 2, left);
        AssertJUnit.assertEquals(1, game.getStack().size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "fault:getCostDecisionMaker"));
        resolve(game);
        assertCallsConsistent();
    }
}
