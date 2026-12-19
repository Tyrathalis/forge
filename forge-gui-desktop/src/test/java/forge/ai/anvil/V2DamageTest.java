package forge.ai.anvil;

import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.phase.PhaseType;
import forge.game.player.Player;

/**
 * The seat divides combat damage by its own asks (v2 interface, version 5, point 19): a number for each recipient
 * but the last, the range of each the rule, through the engine's own assignment and dealing of the damage. An
 * answer at each end of each range is dealt as answered.
 */
public class V2DamageTest extends V2SeatFixture {

    private static final String CB = "assignCombatDamage";

    private Game game;
    private Player p;
    private Player opp;
    private Card attacker;
    private Card first;
    private Card second;
    private Script script;
    private int life;

    /** An attacker of the seat's blocked by two Grizzly Bears, up to the damage step; `defender` and `blocker`
     *  answer the defender's ask and the first blocker's from the ask's own range. */
    private void fight(final String name, final java.util.function.Function<V2Ask, Integer> defender,
            final java.util.function.Function<V2Ask, Integer> blocker) {
        game = initAndCreateGame();
        p = seatOf(game);
        opp = oppOf(game);
        attacker = ready(name, p);
        first = addCard("Grizzly Bears", opp);
        second = addCard("Grizzly Bears", opp);
        script = new Script();
        script.on(CB, "amount", a -> a.subj != null && a.subj.contains("\"pi\"")
                ? (defender == null ? FAULT : List.of(defender.apply(a)))
                : (blocker == null ? FAULT : List.of(blocker.apply(a))));
        sit(game, p, script);
        frame(game);
        life = opp.getLife();
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, p);
        final Combat combat = new Combat(p);
        combat.addAttacker(attacker, opp);
        game.getPhaseHandler().setCombat(combat);
        combat.addBlocker(attacker, first);
        combat.addBlocker(attacker, second);
        combat.setBlocked(attacker, true);
        combat.orderBlockersForDamageAssignment();
        combat.orderAttackersForDamageAssignment();
        AssertJUnit.assertTrue("the engine assigned combat damage", combat.assignCombatDamage(false));
        combat.dealAssignedDamage();
    }

    private void dealt(final int toDefender, final int toFirst, final int toSecond) {
        AssertJUnit.assertEquals("to the defender" + script.dump() + dumpDecs(), toDefender, life - opp.getLife());
        AssertJUnit.assertEquals("to the first blocker" + script.dump(), toFirst, first.getDamage());
        AssertJUnit.assertEquals("to the second blocker" + script.dump(), toSecond, second.getDamage());
    }

    private Seen ask(final int at, final int of, final String subj, final int lo, final int hi) {
        final List<Seen> asks = script.of(CB, "amount");
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), of, asks.size());
        final Seen a = asks.get(at);
        AssertJUnit.assertEquals("number", a.form);
        AssertJUnit.assertEquals(a.toString(), subj, a.subj);
        AssertJUnit.assertEquals(a.toString(), lo, a.lo);
        AssertJUnit.assertEquals(a.toString(), hi, a.hi);
        AssertJUnit.assertEquals("the asks of one division are one invocation", asks.get(0).call, a.call);
        AssertJUnit.assertEquals(at, a.ci);
        return a;
    }

    private String e1() {
        return "{\"e\":" + first.getId() + "}";
    }

    // ------------------------------------------------------------------
    // a 6/6 trampler blocked by two 2/2s

    /** The defender is asked first, with at most what the blockers' lethal damage leaves (6 less 2 and 2). With
     *  none to the defender the first blocker takes anything from 0 to 6, and here 0: the second takes 6. */
    @Test
    public void aTramplerGivesTheDefenderNoneAndTheFirstBlockerNone() {
        fight("Colossal Dreadmaw", a -> a.lo, a -> a.lo);
        ask(0, 2, "{\"pi\":0}", 0, 2);
        ask(1, 2, e1(), 0, 6);
        dealt(0, 0, 6);
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void aTramplerGivesTheDefenderNoneAndTheFirstBlockerAll() {
        fight("Colossal Dreadmaw", a -> a.lo, a -> a.hi);
        ask(0, 2, "{\"pi\":0}", 0, 2);
        ask(1, 2, e1(), 0, 6);
        dealt(0, 6, 0);
        noStock(game);
        assertCallsConsistent();
    }

    /** With the most to the defender each blocker takes exactly its lethal damage: nothing is left to ask. */
    @Test
    public void aTramplerGivesTheDefenderTheMost() {
        fight("Colossal Dreadmaw", a -> a.hi, a -> a.lo);
        ask(0, 1, "{\"pi\":0}", 0, 2);
        dealt(2, 2, 2);
        noStock(game);
        assertCallsConsistent();
    }

    /** With one to the defender each blocker takes its lethal damage at the least: the first from 2 to 3. */
    @Test
    public void aTramplerGivesTheDefenderOneAndTheFirstBlockerItsLeast() {
        fight("Colossal Dreadmaw", a -> 1, a -> a.lo);
        ask(0, 2, "{\"pi\":0}", 0, 2);
        ask(1, 2, e1(), 2, 3);
        dealt(1, 2, 3);
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void aTramplerGivesTheDefenderOneAndTheFirstBlockerItsMost() {
        fight("Colossal Dreadmaw", a -> 1, a -> a.hi);
        ask(0, 2, "{\"pi\":0}", 0, 2);
        ask(1, 2, e1(), 2, 3);
        dealt(1, 3, 2);
        noStock(game);
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // a 3/3 without trample blocked by two 2/2s

    /** No defender: the first blocker takes anything from 0 to 3 and the second the rest. */
    @Test
    public void aCreatureWithoutTrampleGivesTheFirstBlockerNone() {
        fight("Hill Giant", a -> a.lo, a -> a.lo);
        ask(0, 1, e1(), 0, 3);
        dealt(0, 0, 3);
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void aCreatureWithoutTrampleGivesTheFirstBlockerAll() {
        fight("Hill Giant", a -> a.lo, a -> a.hi);
        ask(0, 1, e1(), 0, 3);
        dealt(0, 3, 0);
        noStock(game);
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // case 11: a fault at a damage step

    /** The answerer returns nothing at the first step: a `redo` that names the fault, the answer record says
     *  `fault` and why, the heuristic divides all the damage, and the game goes on. */
    @Test
    public void aFaultAtTheFirstDamageStepIsARedoAndTheHeuristicDivides() {
        fight("Colossal Dreadmaw", null, a -> a.lo);
        faulted(0);
    }

    /** The same at the second step, after the defender's amount was answered. */
    @Test
    public void aFaultAtTheSecondDamageStepIsARedoAndTheHeuristicDivides() {
        fight("Colossal Dreadmaw", a -> a.lo, null);
        faulted(1);
    }

    private void faulted(final int at) {
        final List<Dec> decs = decs(CB, "amount");
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), at + 1, decs.size());
        final String ret = ret(decs.get(at).s);
        AssertJUnit.assertEquals(ret, "fault", str(ret, "by"));
        AssertJUnit.assertEquals(ret, "model_error", str(ret, "why"));
        final List<String> redo = marks("redo");
        AssertJUnit.assertEquals(dumpDecs(), 1, redo.size());
        AssertJUnit.assertEquals("fault:model_error", str(redo.get(0), "why"));
        AssertJUnit.assertEquals(String.valueOf(decs.get(0).call), num(redo.get(0), "call"));
        AssertJUnit.assertEquals("all six damage is dealt" + dumpDecs(), 6,
                life - opp.getLife() + first.getDamage() + second.getDamage());
        AssertJUnit.assertSame(V2Controller.class, p.getController().getClass());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "fault:assignCombatDamage"));
        assertCallsConsistent();
    }
}
