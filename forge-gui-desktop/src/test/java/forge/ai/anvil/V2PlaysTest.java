package forge.ai.anvil;

import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The seat's plays and payments outside a priority action (v2 interface, version 5, points 20 and 21): a trigger
 * with a target and a cost resolved through the seat's asks, a cost paid to stop an effect, a play an effect
 * allows, and two triggers at once. No heuristic decides for the seat in any of them.
 */
public class V2PlaysTest extends V2SeatFixture {

    private static final String YES = "confirmTrigger";

    /** A Drainpipe Vermin sacrificed to a Bloodthrone Vampire: "When this dies, you may pay {B}. If you do,
     *  target player discards a card." */
    private Game vermin(final Script script, final boolean lands) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        final Card vampire = addCard("Bloodthrone Vampire", p);
        final Card vermin = addCard("Drainpipe Vermin", p);
        if (lands) {
            addCard("Swamp", p);
            addCard("Badlands", p);
        }
        addCardToZone("Hill Giant", opp, ZoneType.Hand);
        script.play(vampire);
        script.on("getCostDecisionMaker", "CostSacrifice.cards", a -> picks(a, e(vermin)));
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        sit(game, p, script);
        frame(game);
        return game;
    }

    // ------------------------------------------------------------------
    // case 8

    /** The trigger goes on the stack with the target the seat picks, the seat says yes when it resolves, pays
     *  {B} from the land it picks, and the opponent discards. */
    @Test
    public void aTriggerWithATargetAndACostResolvesThroughTheSeatsAsks() {
        final Script script = new Script();
        script.on(YES, null, a -> List.of(1));
        final Game game = vermin(script, true);
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        final Card badlands = p.getCardsIn(ZoneType.Battlefield).stream()
                .filter(c -> c.getName().equals("Badlands")).findFirst().get();
        script.on("payManaCost", "source", a -> has(a.opts, e(badlands)) ? picks(a, e(badlands)) : null);
        round(game);
        resolve(game);

        final List<Seen> target = script.of("chooseTargetsFor", "target");
        AssertJUnit.assertEquals("the trigger's target is the seat's ask" + script.dump() + dumpDecs(), 1,
                target.size());
        AssertJUnit.assertEquals("both players: " + target.get(0).opts, 2, target.get(0).opts.size());
        final List<Seen> yes = script.of(YES, null);
        AssertJUnit.assertEquals(script.dump(), 1, yes.size());
        AssertJUnit.assertEquals("yes_no", yes.get(0).form);
        final List<Seen> pay = script.of("payManaCost", "source");
        AssertJUnit.assertEquals("the trigger's cost is the seat's payment" + script.dump(), 1, pay.size());
        AssertJUnit.assertEquals("[{\"sy\":\"B\",\"sp\":\"mana\"}]", pay.get(0).need);
        AssertJUnit.assertEquals("the Swamp and the dual land's black: " + pay.get(0).opts, 2, pay.get(0).opts.size());
        AssertJUnit.assertTrue(badlands.isTapped());
        AssertJUnit.assertEquals(1, tapped(p, "Badlands") + tapped(p, "Swamp"));
        AssertJUnit.assertEquals("the opponent discarded", 0, opp.getCardsIn(ZoneType.Hand).size());
        AssertJUnit.assertEquals(1, opp.getCardsIn(ZoneType.Graveyard).size());
        // the asks outside the action carry their invocation and no action
        final Dec payDec = decs("payManaCost", "source").get(0);
        AssertJUnit.assertEquals("a payment at resolution is inside no priority action: " + payDec.line, -1,
                payDec.act);
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertNull(n.toString(), n.get("pay_rest_stock"));
        assertCallsConsistent();
    }

    /** The seat says no: nothing is paid and nothing discarded. */
    @Test
    public void aTriggerTheSeatDeclinesPaysNothing() {
        final Script script = new Script();
        script.on(YES, null, a -> List.of(0));
        final Game game = vermin(script, true);
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        round(game);
        resolve(game);
        AssertJUnit.assertEquals(script.dump(), 1, script.of(YES, null).size());
        AssertJUnit.assertTrue(script.of("payManaCost", "source").isEmpty());
        AssertJUnit.assertEquals(0, tapped(p, "Badlands") + tapped(p, "Swamp"));
        AssertJUnit.assertEquals(1, opp.getCardsIn(ZoneType.Hand).size());
        noStock(game);
        assertCallsConsistent();
    }

    /** A trigger that asks to pay mana when the seat has none, and the seat says yes. `strict`: the seat is
     *  offered no yes it cannot pay for, as it is offered none for a cost that stops an effect. */
    private void noMana(final boolean strict) {
        final Script script = new Script();
        script.on(YES, null, a -> List.of(1));
        final Game game = vermin(script, false);
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        round(game);
        resolve(game);
        AssertJUnit.assertEquals("the opponent kept its card" + dumpDecs(), 1, opp.getCardsIn(ZoneType.Hand).size());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        AssertJUnit.assertEquals(0, game.getStack().size());
        AssertJUnit.assertSame(V2Controller.class, p.getController().getClass());
        final Map<String, Integer> n = noStock(game);
        if (strict) {
            AssertJUnit.assertTrue("the seat was asked a yes it could not pay for" + script.dump(),
                    script.of(YES, null).isEmpty());
            AssertJUnit.assertNull("the heuristic was handed the rest of a payment: " + n, n.get("pay_rest_stock"));
        }
        assertCallsConsistent();
    }

    /** As the code has it on 12-19: the yes is harmless. Nothing is discarded, no mana is made, the stack empties
     *  and the seat is in its place. */
    @Test
    public void aYesToATriggerTheSeatCannotPayForIsHarmless() {
        noMana(false);
    }

    /**
     * FAILS, reproduced 12-19, and disabled so that the class builds. The assertion "the seat was asked a yes it
     * could not pay for" fails: with no land the seat is put the yes-or-no of confirmTrigger for "you may pay
     * {B}", says yes, and the payment that follows reaches no source outside an action. The end record then
     * counts pay_dead_end=1, pay_rest_stock=1, pay_failed_unmarked=1 and
     * fault_stock:payManaCost(ManaCost,CostPartMana,SpellAbility,String,ManaConversionMatrix,boolean)=1, the
     * engine logs "ComputerUtilMana: payManaCost() cost was not paid for {B}", and no row of the frame says that
     * the yes did not stand (a payment with no ask has no invocation to close by a `redo`).
     * V2Controller.payOrNot closes the yes of a cost it cannot pay (`cannot_pay:`); confirmTrigger does not.
     */
    @Test
    public void aTriggerTheSeatCannotPayForOffersNoYes() {
        noMana(true);
    }

    /** The answerer returns nothing at the trigger's payment: a `redo` that names the fault, the answer record
     *  says `fault` and why, the heuristic pays, and the opponent discards. */
    @Test
    public void aFaultAtATriggersPaymentIsARedoAndTheHeuristicPays() {
        final Script script = new Script();
        script.on(YES, null, a -> List.of(1));
        script.on("payManaCost", "source", a -> FAULT);
        final Game game = vermin(script, true);
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        round(game);
        resolve(game);
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, pay.size());
        final String ret = ret(pay.get(0).s);
        AssertJUnit.assertEquals(ret, "fault", str(ret, "by"));
        AssertJUnit.assertEquals(ret, "model_error", str(ret, "why"));
        final List<String> redo = marks("redo");
        AssertJUnit.assertEquals(dumpDecs(), 1, redo.size());
        AssertJUnit.assertEquals("fault:model_error", str(redo.get(0), "why"));
        AssertJUnit.assertEquals(String.valueOf(pay.get(0).call), num(redo.get(0), "call"));
        AssertJUnit.assertEquals("the heuristic paid", 1, tapped(p, "Badlands") + tapped(p, "Swamp"));
        AssertJUnit.assertEquals(0, opp.getCardsIn(ZoneType.Hand).size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "fault:payManaCost"));
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // a cost paid to stop an effect

    /** The opponent's Mana Leak on a creature spell of the seat's. `lands`: the lands the seat has beside the two
     *  that cast the spell. */
    private Game leak(final Script script, final int lands) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Forest", 2 + lands, p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        addCards("Island", 2, opp);
        final Card leak = addCardToZone("Mana Leak", opp, ZoneType.Hand);
        script.play(bears);
        sit(game, p, script);
        frame(game);
        game.getPhaseHandler().mainLoopStep();        // the seat casts, and passes
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, bears));
        final SpellAbility spell = game.getStack().peekAbility();
        final SpellAbility counter = leak.getFirstSpellAbility();
        counter.setActivatingPlayer(opp);
        counter.resetTargets();
        counter.getTargets().add(spell);
        AssertJUnit.assertTrue(forge.ai.ComputerUtil.handlePlayingSpellAbility(opp, counter, null));
        AssertJUnit.assertEquals(2, game.getStack().size());
        for (int i = 0; i < 8 && zone(game, leak) == ZoneType.Stack; i++) {
            game.getPhaseHandler().mainLoopStep();
        }
        return game;
    }

    private static final String UNLESS = "payCostToPreventEffect";

    @Test
    public void anUnlessCostIsAYesAndThenTheSeatsPayment() {
        final Script script = new Script();
        script.on(UNLESS, null, a -> List.of(1));
        final Game game = leak(script, 3);
        final Player p = seatOf(game);
        final List<Seen> yes = script.of(UNLESS, null);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, yes.size());
        AssertJUnit.assertEquals("yes_no", yes.get(0).form);
        AssertJUnit.assertEquals("the ask says what the yes costs", "[{\"num\":3}]", yes.get(0).need);
        int paid = 0;
        for (final Dec d : decs("payManaCost", "source")) {
            paid += d.need.startsWith("[{\"num\":") && d.act == -1 ? 1 : 0;
        }
        AssertJUnit.assertEquals("three sources paid at resolution, each an ask" + dumpDecs(), 3, paid);
        AssertJUnit.assertEquals(5, tapped(p, "Forest"));
        final Card bears = p.getCardsIn(ZoneType.Stack).isEmpty() ? null : p.getCardsIn(ZoneType.Stack).get(0);
        AssertJUnit.assertNotNull("the spell was not countered", bears);
        resolve(game);
        AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, bears));
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void anUnlessCostTheSeatDeclinesCountersItsSpell() {
        final Script script = new Script();
        script.on(UNLESS, null, a -> List.of(0));
        final Game game = leak(script, 3);
        final Player p = seatOf(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, script.of(UNLESS, null).size());
        AssertJUnit.assertEquals(2, tapped(p, "Forest"));
        AssertJUnit.assertEquals(1, p.getCardsIn(ZoneType.Graveyard).size());
        AssertJUnit.assertEquals(0, game.getStack().size());
        noStock(game);
        assertCallsConsistent();
    }

    /** With two lands beside the two tapped the seat cannot pay {3}: it is offered no yes, the refusal is
     *  counted, and the spell is countered. */
    @Test
    public void anUnlessCostTheSeatCannotPayIsNoAsk() {
        final Script script = new Script();
        script.on(UNLESS, null, a -> List.of(1));
        final Game game = leak(script, 2);
        final Player p = seatOf(game);
        AssertJUnit.assertTrue("no yes is offered" + script.dump() + dumpDecs(), script.of(UNLESS, null).isEmpty());
        AssertJUnit.assertTrue(decs(UNLESS, null).isEmpty());
        AssertJUnit.assertEquals(2, tapped(p, "Forest"));
        AssertJUnit.assertEquals(1, p.getCardsIn(ZoneType.Graveyard).size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "cannot_pay:payCostToPreventEffect"));
        assertCallsConsistent();
    }

    /** With exactly three it can, and the yes is offered. */
    @Test
    public void anUnlessCostTheSeatCanJustPayIsOffered() {
        final Script script = new Script();
        script.on(UNLESS, null, a -> List.of(1));
        final Game game = leak(script, 3);
        AssertJUnit.assertEquals(1, script.of(UNLESS, null).size());
        AssertJUnit.assertEquals(1, game.getStack().size());
        noStock(game);
    }

    // ------------------------------------------------------------------
    // a cost to attack

    /** The opponent's Ghostly Prison: {2} for a creature to attack. The engine's own test of an attacker asks the
     *  seat; `lands` is what the seat has. */
    private boolean prison(final Script script, final int lands) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Forest", lands, p);
        final Card bears = ready("Grizzly Bears", p);
        addCard("Ghostly Prison", opp);
        game.getAction().checkStaticAbilities();
        sit(game, p, script);
        frame(game);
        this.prisonGame = game;
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS, p);
        final forge.game.combat.Combat combat = new forge.game.combat.Combat(p);
        combat.addAttacker(bears, opp);
        game.getPhaseHandler().setCombat(combat);
        return forge.game.combat.CombatUtil.checkPropagandaEffects(game, bears, combat, List.of(bears));
    }

    private Game prisonGame;
    private static final String ATTACK = "payCombatCost";

    @Test
    public void aCostToAttackIsAYesAndThenTheSeatsPayment() {
        final Script script = new Script();
        script.on(ATTACK, null, a -> List.of(1));
        AssertJUnit.assertTrue("the attack is paid for" + script.dump() + dumpDecs(), prison(script, 3));
        final Player p = seatOf(prisonGame);
        final List<Seen> yes = script.of(ATTACK, null);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, yes.size());
        AssertJUnit.assertEquals("yes_no", yes.get(0).form);
        AssertJUnit.assertEquals("[{\"num\":2}]", yes.get(0).need);
        AssertJUnit.assertEquals(2, tapped(p, "Forest"));
        AssertJUnit.assertEquals(2, decs("payManaCost", "source").size());
        noStock(prisonGame);
        assertCallsConsistent();
    }

    @Test
    public void aCostToAttackTheSeatDeclinesIsNotPaid() {
        final Script script = new Script();
        script.on(ATTACK, null, a -> List.of(0));
        AssertJUnit.assertFalse(prison(script, 3));
        AssertJUnit.assertEquals(1, script.of(ATTACK, null).size());
        AssertJUnit.assertEquals(0, tapped(seatOf(prisonGame), "Forest"));
        noStock(prisonGame);
        assertCallsConsistent();
    }

    @Test
    public void aCostToAttackTheSeatCannotPayIsNoAsk() {
        final Script script = new Script();
        script.on(ATTACK, null, a -> List.of(1));
        AssertJUnit.assertFalse(prison(script, 1));
        AssertJUnit.assertTrue(script.dump(), script.of(ATTACK, null).isEmpty());
        AssertJUnit.assertEquals(0, tapped(seatOf(prisonGame), "Forest"));
        final Map<String, Integer> n = noStock(prisonGame);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "cannot_pay:payCombatCost"));
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // a play an effect allows

    /** Sram's Expertise: three Servos, then a spell of mana value 3 or less from the hand without its mana cost.
     *  The seat says which and aims it by its asks, and nothing is paid for it. */
    @Test
    public void aSpellAnEffectLetsTheSeatCastIsCastByItsAsks() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Plains", 4, p);
        final Card expertise = addCardToZone("Sram's Expertise", p, ZoneType.Hand);
        final Card shock = addCardToZone("Shock", p, ZoneType.Hand);
        final Script script = new Script().play(expertise);
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        // every other ask on the way: the card where it is offered, and yes
        script.on("", null, a -> a.priority ? null : has(a.opts, e(shock)) ? picks(a, e(shock))
                : a.form.equals("yes_no") ? List.of(1) : null);
        sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        round(game);
        for (int i = 0; i < 8 && (zone(game, shock) == ZoneType.Hand || game.getStack().size() > 0); i++) {
            round(game);
        }
        AssertJUnit.assertEquals("the Shock was cast and resolved" + script.dump() + dumpDecs(), ZoneType.Graveyard,
                zone(game, shock));
        AssertJUnit.assertEquals(life - 2, opp.getLife());
        AssertJUnit.assertEquals("four lands paid the Expertise and none the Shock", 4, tapped(p, "Plains"));
        AssertJUnit.assertEquals(1, script.of("chooseTargetsFor", "target").size());
        AssertJUnit.assertEquals(3, p.getCardsIn(ZoneType.Battlefield).stream()
                .filter(c -> c.getName().contains("Servo")).count());
        noStock(game);
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // two triggers at once

    /** A creature enters beside a Soul Warden and an Impact Tremors: the order of the two triggers is the seat's
     *  ask, both go on the stack by the seat's own procedure, and both resolve. */
    @Test
    public void twoTriggersAtOnceAreOrderedAndPlayedByTheSeat() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCard("Soul Warden", p);
        addCard("Impact Tremors", p);
        addCards("Forest", 2, p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final Script script = new Script().play(bears);
        sit(game, p, script);
        frame(game);
        final int life = p.getLife();
        final int theirs = opp.getLife();
        for (int i = 0; i < 8 && (zone(game, bears) != ZoneType.Battlefield || game.getStack().size() > 0
                || p.getLife() == life); i++) {
            round(game);
        }
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Battlefield, zone(game, bears));
        AssertJUnit.assertEquals(life + 1, p.getLife());
        AssertJUnit.assertEquals(theirs - 1, opp.getLife());
        final List<Seen> order = script.of("orderSimultaneousSa", null);
        AssertJUnit.assertEquals("the order of the two is one ask" + script.dump() + dumpDecs(), 1, order.size());
        AssertJUnit.assertEquals("order", order.get(0).form);
        AssertJUnit.assertEquals(2, order.get(0).opts.size());
        noStock(game);
        assertCallsConsistent();
    }
}
