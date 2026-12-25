package forge.ai.anvil;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * The boards of an independent reviewer who made the audit of the payment bounds miss an unsound cut whose source
 * matters by its cost and not by its mana on the cost (Anvil's registry O-201;
 * docs/ops/opus-audit-attribution-review-2026-12-21.md). Each test runs {@code V2Audit.audit} on a board, as
 * V2AuditPowerTest and V2AuditBreakTest do, and prints what it counted on a line that begins {@code [attr]}.
 * The two boards the audit missed are turned round: the seat's own pass, walked whole, never stands where a judged
 * play does, and the audit says so ("cut:live_none").
 */
public class V2AuditAttributionTest extends V2SeatFixture {

    private static void say(final String s) {
        System.out.println("[attr] " + s);
    }

    @AfterMethod
    public void unplant() {
        V2Judge.PLANT = null;
    }

    private static void settle(final Game game) {
        game.getAction().checkStaticAbilities();
        game.getTriggerHandler().resetActiveTriggers();
    }

    private static V2Opt.Built option(final Game game, final Player p, final Card host) {
        for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
            if (b.way.base.getHostCard() == host && !b.way.base.isLandAbility()) {
                return b;
            }
        }
        throw new AssertionError("no such option of " + host);
    }

    private V2Controller seat;

    private Map<String, Integer> audit(final Game game, final Player p, final Card card) {
        seat = sit(game, p, new Script());
        frame(game);
        final V2Opt.Built b = option(game, p, card);
        try {
            final Field f = V2Audit.class.getDeclaredField("judgedOptions");
            f.setAccessible(true);
            f.setLong(seat.audit, 0);
            final Method m = V2Audit.class.getDeclaredMethod("audit", Game.class, Player.class, List.class);
            m.setAccessible(true);
            m.invoke(seat.audit, game, p, List.of(b));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        final Map<String, Integer> shown = new TreeMap<>();
        for (final Map.Entry<String, Integer> e : counters(game).entrySet()) {
            final String k = e.getKey();
            if (k.startsWith("audit") || k.startsWith("judge") || k.startsWith("cut_") || k.startsWith("planted")
                    || k.startsWith("undo")) {
                shown.put(k, e.getValue());
            }
        }
        say(card + (V2Judge.PLANT == null ? "" : " planted " + V2Judge.PLANT) + ": listed " + b.shut + " pay.open "
                + (b.pay == null ? "off" : b.pay.open) + "; " + shown);
        return shown;
    }

    private static int at(final Map<String, Integer> n, final String prefix) {
        int out = 0;
        for (final Map.Entry<String, Integer> e : n.entrySet()) {
            out += e.getKey().startsWith(prefix) ? e.getValue() : 0;
        }
        return out;
    }

    /** Whether any play of the option pays it: `free` false is the live seat's own play, bounds and plant on;
     *  `free` true is the judge's play, every bound off and the cuts read. Walked whole. */
    private boolean pays(final Game game, final Player p, final Card card, final boolean free, final boolean wide) {
        final V2Opt.Built b = option(game, p, card);
        final V2Judge.Walk walk = new V2Judge.Walk();
        boolean stood = false;
        int plays = 0;
        do {
            V2Judge.collect(free, wide);
            stood |= seat.audit.judge(b, walk, free).equals("stood");
            plays++;
        } while (walk.next() && plays < 500);
        V2Judge.collect(false, false);
        say(card + (free ? " judged" : " live") + (wide ? " wide" : "") + ": pays " + stood + " in " + plays
                + " plays");
        return stood;
    }

    // ------------------------------------------------------------------
    // 1. A cut source that matters by its cost, whose mana pays nothing of the cost. Phyrexian Tower's second
    //    ability ({T}, sacrifice a creature: {B}{B}) is offered for Kalonian Tusker ({G}{G}) because Heartbeat of
    //    Spring adds mana at a land's tap (V2Check.tapAdds), so it is a bound's source and not an eligibility cut.
    //    The planted bound "source" cuts it (two cost parts). Its sacrifice of Elvish Visionary turns Lys Alana
    //    Dignitary on, whose {G}{G} pays. The Tower's {B}{B} and Heartbeat's {B} only float.

    private Card tower(final Game game, final Player p, final boolean heartbeat, final boolean reflection) {
        ready("Phyrexian Tower", p);
        ready("Lys Alana Dignitary", p);
        ready("Elvish Visionary", p);
        if (heartbeat) {
            addCard("Heartbeat of Spring", oppOf(game));
        }
        if (reflection) {
            addCard("Mana Reflection", oppOf(game));
        }
        final Card tusker = addCardToZone("Kalonian Tusker", p, ZoneType.Hand);
        settle(game);
        return tusker;
    }

    /** The live seat cannot cast the Tusker under the plant, the judge's plays cast it through the cut answer, and
     *  the audit calls the option unsound by the seat's own pass. */
    @Test
    public void aCutSourceThatMattersByItsSacrificeIsCaught() {
        V2Judge.PLANT = "source";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card tusker = tower(game, p, true, false);
        final Map<String, Integer> n = audit(game, p, tusker);
        final boolean live = pays(game, p, tusker, false, false);
        final boolean judged = pays(game, p, tusker, true, false);
        AssertJUnit.assertFalse("the live seat, under the plant, cannot cast the Tusker", live);
        AssertJUnit.assertTrue("a judged play casts it", judged);
        AssertJUnit.assertTrue("the Tower's sacrifice was tried as a bound's cut: " + n,
                at(n, "cut_tried:pay_source") > 0);
        AssertJUnit.assertEquals("the audit calls it unsound: " + n, 1, at(n, "judge_unsound"));
        AssertJUnit.assertEquals("by the seat's own pass: " + n, 1, at(n, "judge:open>cut:live_none"));
    }

    /** The same with Mana Reflection beside Heartbeat (the board not read at all). */
    @Test
    public void aCutSourceThatMattersByItsSacrificeIsCaughtOnABoardUnread() {
        V2Judge.PLANT = "source";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card tusker = tower(game, p, true, true);
        final Map<String, Integer> n = audit(game, p, tusker);
        final boolean live = pays(game, p, tusker, false, false);
        AssertJUnit.assertFalse("the live seat, under the plant, cannot cast the Tusker", live);
        AssertJUnit.assertEquals("the audit calls it unsound: " + n, 1, at(n, "judge_unsound"));
    }

    /** Control: with no plant the real bound is read on the same board, and nothing is unsound. */
    @Test
    public void heldTheTowerBoardWithNoPlant() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card tusker = tower(game, p, true, false);
        final Map<String, Integer> n = audit(game, p, tusker);
        final boolean live = pays(game, p, tusker, false, false);
        say("no plant: the live seat casts the Tusker: " + live);
        AssertJUnit.assertEquals("nothing unsound with no plant: " + n, 0, at(n, "judge_unsound"));
    }

    /** Control: without Heartbeat the Tower is an eligibility cut and the wide pass's verdict catches the plant's
     *  board as V2AuditBreakTest's Tusker board is caught. */
    @Test
    public void heldWithoutHeartbeatTheWideVerdictCatchesIt() {
        V2Judge.PLANT = "source";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card tusker = tower(game, p, false, true);
        final Map<String, Integer> n = audit(game, p, tusker);
        say("without Heartbeat: " + n);
    }

    // ------------------------------------------------------------------
    // 2. A cut source whose mana floats and pays another source's mana cost. The planted bound "outer" cuts a
    //    Mountain toward a spell's cost and not toward a mana ability's. Heartbeat of Spring makes the Mountain a
    //    source for Kalonian Tusker ({G}{G}). A play that taps the cut Mountain first floats {R}{R}, pays Fire-Lit
    //    Thicket's {R/G} from the pool, and the Thicket's {G}{G} pays the Tusker. The Mountain's mana is on the
    //    Thicket's cost, not the Tusker's. The other order (the Thicket first, the Mountain inside its payment) is
    //    open to the live seat, so the option is not lost: the cut is unsound as an answer and costs no move.

    @Test
    public void aCutSourceWhoseManaPaysAnotherSourcesCostLosesNoMove() {
        V2Judge.PLANT = "outer";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Mountain", p);
        ready("Fire-Lit Thicket", p);
        addCard("Heartbeat of Spring", oppOf(game));
        final Card tusker = addCardToZone("Kalonian Tusker", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, tusker);
        final boolean live = pays(game, p, tusker, false, false);
        AssertJUnit.assertTrue("the live seat casts it by the other order", live);
        AssertJUnit.assertTrue("the Mountain was tried as a bound's cut: " + n, at(n, "cut_tried:pay_source") > 0);
        AssertJUnit.assertEquals("the audit prints nothing unsound: " + n, 0, at(n, "judge_unsound"));
    }

    /** Control: the same plant where the Mountain's mana can go on the spell's cost (Raging Goblin, {R}). */
    @Test
    public void heldACutMountainWhoseManaIsOnTheCostIsCaught() {
        V2Judge.PLANT = "outer";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Mountain", p);
        ready("Fire-Lit Thicket", p);
        final Card goblin = addCardToZone("Raging Goblin", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, goblin);
        AssertJUnit.assertTrue("caught: " + n, at(n, "judge_unsound") > 0);
    }
}
