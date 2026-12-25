package forge.ai.anvil;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * An independent reviewer's attempts to break the audit of the payment bounds as repaired in 0fec7ce884 (Anvil's
 * registry O-201; review of 2026-12-21, data/runs/opus-2026-12-21-audit-instrument/out.md), kept as the tests of
 * what the review found. Each test runs {@code V2Audit.audit} on a board, as V2AuditPowerTest does, and prints
 * what it counted on a line that begins {@code [break]}. The four defects the review reproduced are fixed, and
 * their tests now assert the fix: a count above twelve is answered at its bound's top, a pass whose walk does not
 * finish is played under seeds, a play the wide pass alone pays is unsound, and an X of a source's own cost is not
 * the option's. A test whose name begins "held" or "probe" asserted from the first that the audit did what it
 * claims.
 */
public class V2AuditBreakTest extends V2SeatFixture {

    private static void say(final String s) {
        System.out.println("[break] " + s);
    }

    @AfterMethod
    public void unplant() {
        V2Judge.PLANT = null;
    }

    private static void settle(final Game game) {
        game.getAction().checkStaticAbilities();
        game.getTriggerHandler().resetActiveTriggers();
    }

    private static V2Opt.Built option(final Game game, final Player p, final Card host,
            final Predicate<V2Opt.Built> which) {
        for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
            if (b.way.base.getHostCard() == host && !b.way.base.isLandAbility() && (which == null || which.test(b))) {
                return b;
            }
        }
        throw new AssertionError("no such option of " + host);
    }

    private V2Controller seat;

    /** The audit of one option, as a game runs it; `salt` is the count of options the seat has judged before. */
    private Map<String, Integer> audit(final Game game, final Player p, final Card card, final long salt,
            final Predicate<V2Opt.Built> which, final boolean quiet) {
        seat = sit(game, p, new Script());
        frame(game);
        final V2Opt.Built b = option(game, p, card, which);
        try {
            final Field f = V2Audit.class.getDeclaredField("judgedOptions");
            f.setAccessible(true);
            f.setLong(seat.audit, salt);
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
        if (!quiet) {
            say(card + (V2Judge.PLANT == null ? "" : " planted " + V2Judge.PLANT) + " salt " + salt + ": listed "
                    + b.shut + " pay.open " + (b.pay == null ? "off" : b.pay.open) + "; " + shown);
        }
        return shown;
    }

    private Map<String, Integer> audit(final Game game, final Player p, final Card card) {
        return audit(game, p, card, 0, null, false);
    }

    private static int at(final Map<String, Integer> n, final String prefix) {
        int out = 0;
        for (final Map.Entry<String, Integer> e : n.entrySet()) {
            out += e.getKey().startsWith(prefix) ? e.getValue() : 0;
        }
        return out;
    }

    // ------------------------------------------------------------------
    // 1. a count the judge never answers: a number ask is tried at its first 13 values (V2Judge.NUMBERS)

    private Map<String, Integer> chalice(final int islands) {
        V2Judge.PLANT = "kw";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", islands, p);
        final Card chalice = addCardToZone("Everflowing Chalice", p, ZoneType.Hand);
        return audit(game, p, chalice);
    }

    /** The power test's own plant on its own card with more land: the bound reads 13 and the plant 12, and the
     *  judge answers 0 to 12. */
    @Test
    public void thePlantedKeywordCountIsCaughtAboveTwelve() {
        final Map<String, Integer> small = chalice(4);
        AssertJUnit.assertTrue("with four Islands the plant is caught: " + small, at(small, "judge_unsound") > 0);
        final Map<String, Integer> big = chalice(26);
        AssertJUnit.assertTrue("with 26 Islands the planted keyword count is caught: " + big,
                at(big, "judge_unsound") > 0);
    }

    /** The X plant is caught at any size, by the pass that answers one past the top. */
    @Test
    public void heldThePlantedTopOfAnXIsCaughtAboveTwelve() {
        V2Judge.PLANT = "x";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Forest", 16, p);
        final Card one = addCardToZone("Endless One", p, ZoneType.Hand);
        final Map<String, Integer> n = audit(game, p, one);
        AssertJUnit.assertTrue("caught: " + n, at(n, "judge_unsound") > 0);
    }

    // ------------------------------------------------------------------
    // 2. the catch of a plant depends on the option's salt where the walk does not finish

    private interface Board {
        Card set(Game game, Player p);
    }

    private int[] sweep(final String plant, final int salts, final Board board, final String what) {
        int caught = 0;
        int walked = 0;
        final StringBuilder missed = new StringBuilder();
        Map<String, Integer> last = null;
        for (int salt = 0; salt < salts; salt++) {
            V2Judge.PLANT = plant;
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final Card c = board.set(game, p);
            settle(game);
            last = audit(game, p, c, salt, null, true);
            AssertJUnit.assertEquals("a play threw: " + last, 0, at(last, "judge_threw"));
            if (at(last, "judge_unsound") > 0) {
                caught++;
            } else {
                missed.append(' ').append(salt);
            }
            walked += at(last, "judge_walked");
        }
        say(what + " planted " + plant + ": caught on " + caught + " of " + salts + " salts; walked whole on " + walked
                + "; missed at salts" + missed + "; the last: " + last);
        return new int[] {caught, walked};
    }

    /** The power test's delve board exactly (Treasure Cruise, three Islands, seven cards to delve). */
    @Test
    public void thePlantedDelveIsCaughtOnEverySalt() {
        final int[] r = sweep("delve", 40, (game, p) -> {
            addCards("Island", 3, p);
            for (int i = 0; i < 7; i++) {
                addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
            }
            for (int i = 0; i < 4; i++) {
                addCardToZone("Island", p, ZoneType.Library);
            }
            return addCardToZone("Treasure Cruise", p, ZoneType.Hand);
        }, "Treasure Cruise, 7 in the graveyard");
        AssertJUnit.assertEquals("the power test's board is caught on every salt", 40, r[0]);
    }

    /** Stoke the Flames with seven creatures to convoke: the walk's 64 plays end before a set of four. */
    @Test
    public void sweepThePlantedSetBoundWithSevenCreatures() {
        sweep("set", 40, (game, p) -> {
            addCards("Mountain", 3, p);
            for (int i = 0; i < 7; i++) {
                ready("Raging Goblin", p);
            }
            addCard("Grizzly Bears", oppOf(game));
            return addCardToZone("Stoke the Flames", p, ZoneType.Hand);
        }, "Stoke the Flames, 7 Goblins");
    }

    private static final String[] PLAIN = {"Wastes", "Darksteel Citadel", "Desert", "Quicksand", "Rath's Edge",
            "Zoetic Cavern"};

    /** Mahamoti Djinn ({4}{U}{U}) is paid only by Mystic Gate's filter while the one Island can still pay for it.
     *  The reviewer's plant closes the Gate while nothing is paid. `gateFirst`: the Gate is the first source. */
    private int[] djinn(final boolean gateFirst) {
        return sweep("early", 40, (game, p) -> {
            if (gateFirst) {
                ready("Mystic Gate", p);
            }
            ready("Island", p);
            for (final String name : PLAIN) {
                ready(name, p);
            }
            if (!gateFirst) {
                ready("Mystic Gate", p);
            }
            return addCardToZone("Mahamoti Djinn", p, ZoneType.Hand);
        }, "Mahamoti Djinn, the Gate " + (gateFirst ? "first" : "last"));
    }

    @Test
    public void sweepAnEarlyCutWithTheGateFirst() {
        djinn(true);
    }

    @Test
    public void sweepAnEarlyCutWithTheGateLast() {
        djinn(false);
    }

    // ------------------------------------------------------------------
    // 3. a narrowing that matters by something other than mana: the wide play stands on a source the eligibility
    //    test removes, whose mana pays nothing and whose sacrifice turns another source on

    private Card tusker(final Game game, final Player p, final boolean unread) {
        ready("Phyrexian Tower", p);
        ready("Lys Alana Dignitary", p);
        ready("Elvish Visionary", p);
        if (unread) {
            addCard("Mana Reflection", oppOf(game));    // the opponent's: the bound reads no board with one in play
        }
        final Card tusker = addCardToZone("Kalonian Tusker", p, ZoneType.Hand);
        settle(game);
        return tusker;
    }

    /** With the board read the listing closes the Tusker, and the wide play that stands shows the closure unsound. */
    @Test
    public void heldTheTuskerIsCaughtWhereTheListingClosesIt() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Map<String, Integer> n = audit(game, p, tusker(game, p, false));
        AssertJUnit.assertTrue("caught: " + n, at(n, "judge_unsound") > 0);
    }

    /** With the board not read the Tusker is open. The seat's own payment never offers the Tower, so no play of the
     *  seat's pays it; the wide play pays it by the Tower's sacrifice; and the audit counts nothing unsound, since
     *  the Tower's mana is not on the cost. */
    @Test
    public void anEligibilityCutThatMattersByASacrificeIsCaught() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card tusker = tusker(game, p, true);
        final Map<String, Integer> n = audit(game, p, tusker);
        // the seat's own play of it, bounds and narrowings on, walked whole
        final V2Opt.Built b = option(game, p, tusker, null);
        final V2Judge.Walk walk = new V2Judge.Walk();
        boolean livePays = false;
        int plays = 0;
        do {
            V2Judge.collect(false, false);
            livePays |= seat.audit.judge(b, walk, false).equals("stood");
            plays++;
        } while (walk.next() && plays < 500);
        // and with the narrowings off
        final V2Judge.Walk wide = new V2Judge.Walk();
        boolean widePays = false;
        int widePlays = 0;
        do {
            V2Judge.collect(false, true);
            widePays |= seat.audit.judge(b, wide, true).equals("stood");
            widePlays++;
        } while (wide.next() && widePlays < 500);
        V2Judge.collect(false, false);
        say("Kalonian Tusker, board unread: the seat's own plays pay it: " + livePays + " (" + plays + " plays); a wide"
                + " play pays it: " + widePays + " (" + widePlays + " plays); listed " + b.shut);
        AssertJUnit.assertNull("the listing leaves it open", b.shut);
        AssertJUnit.assertFalse("no play of the seat's own pays it", livePays);
        AssertJUnit.assertTrue("a wide play pays it", widePays);
        AssertJUnit.assertTrue("the Tower was tried as a cut of the eligibility test: " + n,
                at(n, "cut_tried:pay_elig") > 0);
        AssertJUnit.assertTrue("the audit calls it unsound, a play the wide pass alone pays: " + n,
                at(n, "judge:open>cut:wide_only") > 0 && at(n, "judge_unsound") > 0);
    }

    // ------------------------------------------------------------------
    // 4. a false line: the pass that answers an X one past its top answers the X of a source's own cost so, the
    //    engine refuses that activation, and the play stands on other sources

    private Map<String, Integer> rockets(final String spell, final Predicate<V2Opt.Built> which, final String[] lands) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        for (final String l : lands) {
            ready(l, p);
        }
        ready("Wizard's Rockets", p);
        final Card c = addCardToZone(spell, p, ZoneType.Hand);
        settle(game);
        return audit(game, p, c, 0, which, false);
    }

    @Test
    public void probeEndlessOneBesideTheRockets() {
        rockets("Endless One", null, new String[] {"Forest", "Forest"});
    }

    @Test
    public void probeExplosionBesideTheRockets() {
        rockets("Expansion // Explosion", b -> {
            final forge.game.cost.Cost c = b.way.base.getPayCosts();
            return c != null && c.getCostMana() != null && c.getCostMana().getAmountOfX() > 0;
        }, new String[] {"Island", "Island", "Mountain", "Mountain", "Forest"});
    }

    // ------------------------------------------------------------------
    // 5. the wide play on a board of sources the eligibility test removes: nothing throws, nothing is void, and the
    //    game is what it was

    @Test
    public void probeTheWidePlayOnManyIneligibleSources() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Island", p);
        ready("Eldrazi Temple", p);
        ready("Ancient Ziggurat", p);
        ready("Mishra's Workshop", p);
        ready("Reflecting Pool", p);
        ready("City of Brass", p);
        ready("Phyrexian Tower", p);
        ready("Ashnod's Altar", p);
        ready("Llanowar Elves", p);
        ready("Lotus Petal", p);
        ready("Chromatic Sphere", p);
        ready("Springleaf Drum", p);
        ready("Kher Keep", p);
        ready("Forbidden Orchard", p);
        addCardToZone("Elvish Spirit Guide", p, ZoneType.Hand);
        addCardToZone("Simian Spirit Guide", p, ZoneType.Hand);
        for (int i = 0; i < 6; i++) {
            addCardToZone("Island", p, ZoneType.Library);
        }
        final Card lore = addCardToZone("Academy Loremaster", p, ZoneType.Hand);
        settle(game);
        final String before = state(game);
        final Map<String, Integer> n = audit(game, p, lore);
        final String after = state(game);
        say("many sources: the state is the same after the audit: " + before.equals(after) + "; game over "
                + game.isGameOver());
        AssertJUnit.assertEquals("the game is what it was", before, after);
        AssertJUnit.assertEquals("a play threw: " + n, 0, at(n, "judge_threw"));
        AssertJUnit.assertEquals("a game is void: " + n, 0, at(n, "undo_void"));
    }

    /** Kher Keep's own ability ({1}{R}, {T}) beside one Mountain: the Keep's mana ability taps the card its cost
     *  taps. A wide play must not pay it. */
    @Test
    public void probeAHostThatTapsItselfAsACost() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card keep = ready("Kher Keep", p);
        ready("Mountain", p);
        settle(game);
        final Map<String, Integer> n = audit(game, p, keep);
        AssertJUnit.assertEquals("a play threw: " + n, 0, at(n, "judge_threw"));
        AssertJUnit.assertEquals("the audit called the Keep payable: " + n, 0, at(n, "judge_unsound"));
    }

    /** What the X asks of judged plays beside the Rockets carry. */
    @Test
    public void probeTheXAsksBesideTheRockets() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        for (final String l : new String[] {"Island", "Island", "Mountain", "Mountain", "Forest"}) {
            ready(l, p);
        }
        ready("Wizard's Rockets", p);
        final Card c = addCardToZone("Expansion // Explosion", p, ZoneType.Hand);
        settle(game);
        seat = sit(game, p, new Script());
        frame(game);
        final V2Opt.Built b = option(game, p, c, o -> {
            final forge.game.cost.Cost k = o.way.base.getPayCosts();
            return k != null && k.getCostMana() != null && k.getCostMana().getAmountOfX() > 0;
        });
        final java.util.Set<String> seen = new java.util.TreeSet<>();
        final java.util.Map<String, Integer> ends = new TreeMap<>();
        for (int k = 0; k < 300; k++) {
            final V2Judge.Pick base = V2Judge.seeded(977L * k + 5);
            final boolean[] took = {false};
            final StringBuilder trail = new StringBuilder();
            V2Judge.collect(true, false);
            final String r = seat.audit.judge(b, new V2Judge.Pick() {
                @Override
                public List<Integer> pick(final V2Ask a) {
                    if (a.form.equals("number")) {
                        seen.add(a.cb + " q=" + a.q + " lo=" + a.lo + " hi=" + a.hi + " boundHi=" + a.boundHi
                                + " why=" + a.cutWhy + " host=" + a.host);
                    }
                    if (a.form.equals("number") && "X".equals(a.q) && a.boundHi >= 0 && a.boundHi + 1 <= a.hi) {
                        took[0] = true;
                        trail.append(" X").append(a.boundHi + 1).append('@').append(a.host);
                        return List.of(a.boundHi + 1);
                    }
                    return base.pick(a);
                }
            }, true);
            final String key = r + (took[0] ? " took" + trail : "") + " cut=" + V2Judge.cutTaken();
            ends.merge(key, 1, Integer::sum);
        }
        V2Judge.collect(false, false);
        for (final String x : seen) {
            say("ask " + x);
        }
        say("ends " + ends);
    }

    /** Abandon Hope ({X}{1}{B}, discard X cards) with one other card in hand and four Swamps: X is 0 or 1 by the
     *  cards, and the mana bound's top (2) is above that, so the pass that answers one past the top leaves the
     *  spell's own X to the walk. Beside it the Rockets' own X is answered one past its top, the engine refuses
     *  that activation, and the Swamps pay. No bound is wrong on this board. `rockets`: the Rockets are in play. */
    private Map<String, Integer> abandon(final boolean rockets) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Swamp", 4, p);
        if (rockets) {
            ready("Wizard's Rockets", p);
        }
        addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        addCardToZone("Grizzly Bears", oppOf(game), ZoneType.Hand);
        final Card hope = addCardToZone("Abandon Hope", p, ZoneType.Hand);
        for (int i = 0; i < 4; i++) {
            addCardToZone("Swamp", p, ZoneType.Library);
        }
        settle(game);
        return audit(game, p, hope);
    }

    @Test
    public void anXOfASourcesOwnCostIsNotReadAsTheOptionsX() {
        final Map<String, Integer> without = abandon(false);
        AssertJUnit.assertEquals("without the Rockets the board passes: " + without, 0, at(without, "judge_unsound"));
        final Map<String, Integer> with = abandon(true);
        AssertJUnit.assertEquals("with the Rockets the board passes as well: " + with, 0, at(with, "judge_unsound"));
    }

    // ------------------------------------------------------------------
    // 6. kinds of cut no board of V2AuditPowerTest tries: whether a board can try them, and whether the real bound
    //    passes there

    /** A Reflecting Pool that reflects only red beside a cost of {U}{U}. */
    @Test
    public void probeAReflectingPoolThatReflectsNothingUsable() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Reflecting Pool", p);
        ready("Mountain", p);
        addCards("Island", 2, p);
        final Card lore = addCardToZone("Academy Loremaster", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, lore);
        AssertJUnit.assertEquals("the real bound passes: " + n, 0, at(n, "judge_unsound"));
        AssertJUnit.assertEquals("a play threw: " + n, 0, at(n, "judge_threw"));
    }

    /** Reverse Engineer ({3}{U}{U}, improvise) with an Island, two Sky Diamonds and two Ornithopters: a set that
     *  holds both Diamonds strands the cost. */
    @Test
    public void probeTheSetKindsOnReverseEngineer() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Island", p);
        ready("Sky Diamond", p);
        ready("Sky Diamond", p);
        ready("Ornithopter", p);
        ready("Ornithopter", p);
        for (int i = 0; i < 4; i++) {
            addCardToZone("Island", p, ZoneType.Library);
        }
        final Card re = addCardToZone("Reverse Engineer", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, re);
        AssertJUnit.assertEquals("the real bound passes: " + n, 0, at(n, "judge_unsound"));
        AssertJUnit.assertEquals("a play threw: " + n, 0, at(n, "judge_threw"));
    }
}
