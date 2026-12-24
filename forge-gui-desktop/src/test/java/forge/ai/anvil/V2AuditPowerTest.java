package forge.ai.anvil;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * The power of the audit of the payment bounds (Anvil's registry O-201; the bar of 12-21 in its running record).
 * Each test runs the audit itself on a board, on the road a game takes ({@code V2Controller.audit}), and reads what
 * it counted. The audit must catch a deliberately unsound bound of each kind ({@link V2Judge#PLANT}) and the boards
 * the reviews of 12-21 reproduced where the listing closes a payable option, and must pass the two boards whose
 * lines in the deeper audit were the instrument's own.
 *
 * The first three tests are Opus's of 12-21, turned round: they passed while the audit missed what they planted.
 */
public class V2AuditPowerTest extends V2SeatFixture {

    private static void say(final String s) {
        System.out.println("[audit-power] " + s);
    }

    @AfterMethod
    public void unplant() {
        V2Judge.PLANT = null;
        V2Controller.CLOSURES = false;
    }

    private static void settle(final Game game) {
        game.getAction().checkStaticAbilities();
        game.getTriggerHandler().resetActiveTriggers();
    }

    /** The audit of one option of `card`, as a game runs it, and what it counted. */
    private Map<String, Integer> audit(final Game game, final Player p, final Card card, final String shut) {
        final V2Controller seat = sit(game, p, new Script());
        frame(game);
        final V2Opt.Built b = V2ReviewCheckCTest.option(game, p, card);
        if (shut != null) {
            b.shut = shut;
        }
        try {
            final Method m = V2Controller.class.getDeclaredMethod("audit", Game.class, Player.class, List.class);
            m.setAccessible(true);
            m.invoke(seat, game, p, List.of(b));
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        final Map<String, Integer> shown = new TreeMap<>();
        for (final Map.Entry<String, Integer> e : counters(game).entrySet()) {
            final String k = e.getKey();
            if (k.startsWith("audit") || k.startsWith("judge") || k.startsWith("cut_") || k.startsWith("planted")) {
                shown.put(k, e.getValue());
            }
        }
        say(card + (V2Judge.PLANT == null ? "" : " planted " + V2Judge.PLANT) + ": listed " + b.shut + "; " + shown);
        return shown;
    }

    private static int at(final Map<String, Integer> n, final String prefix) {
        int out = 0;
        for (final Map.Entry<String, Integer> e : n.entrySet()) {
            out += e.getKey().startsWith(prefix) ? e.getValue() : 0;
        }
        return out;
    }

    private static void caught(final String what, final Map<String, Integer> n, final String line) {
        AssertJUnit.assertTrue(what + ": the audit did not catch it: " + n, at(n, "judge_unsound") > 0);
        AssertJUnit.assertTrue(what + ": the audit's line is not " + line + ": " + n, at(n, line) > 0);
    }

    private static void passed(final String what, final Map<String, Integer> n) {
        AssertJUnit.assertEquals(what + ": the audit called a sound board unsound: " + n, 0, at(n, "judge_unsound"));
        AssertJUnit.assertEquals(what + ": a play threw: " + n, 0, at(n, "judge_threw"));
    }

    // ------------------------------------------------------------------
    // the seeds

    /** Eight seeds of one option take more than one first answer of a menu of 2, 4, 8 or 16: under
     *  java.util.Random and consecutive seeds every one of them took the first. */
    @Test
    public void theSeedsOfAnOptionTakeMoreThanTheFirstAnswer() {
        for (final int n : new int[] {2, 4, 8, 16}) {
            final Set<Integer> first = new HashSet<>();
            for (int k = 0; k < 8; k++) {
                final V2Ask a = new V2Ask("chooseSingleEntityForEffect()", "one");
                for (int i = 0; i < n; i++) {
                    a.opts.add("{}");
                }
                first.add(V2Judge.seeded(0x5eedL + 0x9E3779B97F4A7C15L + k * 0x94D049BB133111EBL).pick(a).get(0));
            }
            say("menu of " + n + ": first answers of eight seeds " + first);
            AssertJUnit.assertTrue("a menu of " + n + " is answered one way by every seed: " + first, first.size() > 1);
        }
    }

    // ------------------------------------------------------------------
    // Opus's board: an Island, then Mystic Gate; Academy Loremaster ({U}{U}) is paid only by the Gate's filter
    // first, its {W/U} paid by the Island

    private Card loremaster(final Game game, final Player p) {
        addCard("Island", p);
        addCard("Mystic Gate", p);
        return addCardToZone("Academy Loremaster", p, ZoneType.Hand);
    }

    @Test
    public void theRealBoundPassesOnTheFilterBoard() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Map<String, Integer> n = audit(game, p, loremaster(game, p), null);
        passed("Academy Loremaster", n);
        AssertJUnit.assertTrue("the option's plays were walked whole: " + n, at(n, "judge_walked") > 0);
    }

    /** A closure of a play that only its second answer pays: the audit's judge refused it on every seed. */
    @Test
    public void aClosureOfAPlayPaidOnlyBySecondAnswerIsCaught() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        caught("a closure of the Loremaster", audit(game, p, loremaster(game, p), "pay:colour"),
                "judge:pay:colour>stood");
    }

    /** The planted source cut: a source that costs more than its tap is never offered, so the Gate is cut. */
    @Test
    public void aPlantedSourceCutIsCaught() {
        V2Judge.PLANT = "source";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Map<String, Integer> n = audit(game, p, loremaster(game, p), null);
        caught("the planted source cut", n, "judge:open>cut:pay_source");
        AssertJUnit.assertTrue("the cut is counted where it is taken: " + n, at(n, "cut_tried:pay_source") > 0);
    }

    // ------------------------------------------------------------------
    // a planted bound of each other kind

    /** A source read ahead may make one colour alone: Azorius Guildgate pays Bonesplitter's {1} with either. */
    @Test
    public void aPlantedColourCutIsCaught() {
        V2Judge.PLANT = "colour";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Azorius Guildgate", p);
        final Card split = addCardToZone("Bonesplitter", p, ZoneType.Hand);
        caught("the planted colour cut", audit(game, p, split, null), "judge:open>cut:pay_colour");
    }

    /** The listing closes an option whose mana its sources just cover: Grizzly Bears with two Forests. */
    @Test
    public void aPlantedClosureIsCaught() {
        V2Judge.PLANT = "count";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Forest", 2, p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final Map<String, Integer> n = audit(game, p, bears, null);
        caught("the planted closure", n, "judge:pay:count>stood");
        AssertJUnit.assertTrue("the heuristic's trial stood as well: " + n, at(n, "audit:pay:count>stood") > 0);
    }

    /** An X's top is one below what the bound read: Endless One with three Forests is paid at X=3. */
    @Test
    public void aPlantedTopOfAnXIsCaught() {
        V2Judge.PLANT = "x";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Forest", 3, p);
        final Card one = addCardToZone("Endless One", p, ZoneType.Hand);
        caught("the planted top of an X", audit(game, p, one, null), "judge:x>x_above");
    }

    /** A convoke set may hold one card fewer: Stoke the Flames ({2}{R}{R}) with three Mountains and two red
     *  creatures is paid with both tapped. */
    @Test
    public void aPlantedSetBoundIsCaught() {
        V2Judge.PLANT = "set";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 3, p);
        ready("Raging Goblin", p);
        ready("Raging Goblin", p);
        addCard("Grizzly Bears", oppOf(game));
        final Card stoke = addCardToZone("Stoke the Flames", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, stoke, null);
        caught("the planted set bound", n, "judge:open>cut:set_size");
        AssertJUnit.assertTrue("the set cut is counted: " + n, at(n, "cut_tried:set_size") > 0);
    }

    /** Reverse Engineer ({3}{U}{U}, improvise) with an Island, a Sky Diamond and three Ornithopters: the Diamond's mana
     *  is the second {U}, so no completion taps it for improvise, and the three Ornithopters are the set. */
    private Card reverse(final Game game, final Player p) {
        addCard("Island", p);
        addCard("Sky Diamond", p).setTapped(false);
        for (int i = 0; i < 3; i++) {
            ready("Ornithopter", p);
        }
        for (int i = 0; i < 4; i++) {
            addCardToZone("Island", p, ZoneType.Library);
        }
        final Card re = addCardToZone("Reverse Engineer", p, ZoneType.Hand);
        settle(game);
        return re;
    }

    @Test
    public void theRealMemberBoundPassesWhereAMemberIsCut() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Map<String, Integer> n = audit(game, p, reverse(game, p), null);
        passed("Reverse Engineer", n);
        AssertJUnit.assertTrue("a play stood: " + n, at(n, "judge:open>stood") > 0);
        AssertJUnit.assertTrue("a set with the Diamond was tried: " + n, at(n, "cut_tried:set_member") > 0);
    }

    @Test
    public void aPlantedMemberCutIsCaught() {
        V2Judge.PLANT = "member";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        caught("the planted member cut", audit(game, p, reverse(game, p), null), "judge:open>cut:set_member");
    }

    /** Whir of Invention ({X}{U}{U}{U}, improvise) with three Islands and an Ornithopter: X=1 is paid, and past it
     *  no set leaves the cost payable. */
    @Test
    public void theRealNoneBoundPassesPastTheTopOfAnX() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 3, p);
        ready("Ornithopter", p);
        addCardToZone("Ornithopter", p, ZoneType.Library);
        final Card whir = addCardToZone("Whir of Invention", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, whir, null);
        passed("Whir of Invention", n);
        AssertJUnit.assertTrue("a play stood: " + n, at(n, "judge:x>stood") > 0);
        AssertJUnit.assertTrue("a set was answered where none completes: " + n, at(n, "cut_tried:set_none") > 0);
    }

    @Test
    public void aPlantedNoneIsCaught() {
        V2Judge.PLANT = "none";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        caught("the planted none", audit(game, p, reverse(game, p), null), "judge:open>cut:set_none");
    }

    /** Reverse Engineer with three Sky Diamonds and three Ornithopters: a set of three with fewer than two
     *  Ornithopters strands the {U}{U}, though each of its cards is held by some completion. */
    @Test
    public void theRealStrandingTestPasses() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Map<String, Integer> n = audit(game, p, diamonds(game, p), null);
        passed("Reverse Engineer with three Diamonds", n);
        AssertJUnit.assertTrue("a stranding set was tried: " + n, at(n, "cut_tried:set_strands") > 0);
    }

    private Card diamonds(final Game game, final Player p) {
        for (int i = 0; i < 3; i++) {
            addCard("Sky Diamond", p).setTapped(false);
            ready("Ornithopter", p);
        }
        for (int i = 0; i < 4; i++) {
            addCardToZone("Island", p, ZoneType.Library);
        }
        final Card re = addCardToZone("Reverse Engineer", p, ZoneType.Hand);
        settle(game);
        return re;
    }

    @Test
    public void aPlantedStrandingTestIsCaught() {
        V2Judge.PLANT = "strands";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        caught("the planted stranding test", audit(game, p, reverse(game, p), null), "judge:open>cut:set_strands");
    }

    // ------------------------------------------------------------------
    // closures made after a refusal

    /** Mind Stone on a Wastes under Forsaken Monument and the opponent's Urborg: the {C} pays it and the {B} does
     *  not, and the seat picks the {B} first (the board of V2RefusalBoardsTest). */
    private Map<String, Integer> monument() {
        V2Controller.CLOSURES = true;
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Urborg, Tomb of Yawgmoth", oppOf(game));
        addCard("Forsaken Monument", p);
        ready("Wastes", p);
        final Card stone = addCardToZone("Mind Stone", p, ZoneType.Hand);
        settle(game);
        final Script script = new Script().play(stone).play(stone);
        script.on("payManaCost", "source", a -> {
            for (int i = 0; i < a.opts.size(); i++) {
                if (a.opts.get(i).contains("Add {B}") && !a.out.contains(List.of(i))) {
                    return List.of(i);
                }
            }
            return a.firstOpen();
        });
        sit(game, p, script);
        frame(game);
        round(game);
        final Map<String, Integer> n = counters(game);
        say("Mind Stone in " + game.getZoneOf(game.findById(stone.getId())) + "; " + n);
        return n;
    }

    /** A closure called exhausted at the first refusal, where another pick pays, is caught. */
    @Test
    public void aPlantedExhaustedClosureIsCaught() {
        V2Judge.PLANT = "exhaust";
        final Map<String, Integer> n = monument();
        caught("the planted closure after a refusal", n, "judge:closed_exhausted>stood");
    }

    /** The same refusal closes nothing without the plant. */
    @Test
    public void theRefusalOfOnePickClosesNothing() {
        final Map<String, Integer> n = monument();
        AssertJUnit.assertTrue("a pick was refused: " + n, at(n, "undo") > 0);
        AssertJUnit.assertEquals("nothing is judged closed: " + n, 0, at(n, "judge:closed"));
        passed("Mind Stone", n);
    }

    /** Hill Giant ({3}{R}) with two Mountains, left open by the listing for the test: its one play is refused, the
     *  option closes as exhausted, and no judged play stands. */
    @Test
    public void aSoundExhaustedClosureIsJudgedAndPasses() {
        V2Controller.CLOSURES = true;
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 2, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        sit(game, p, new Script().play(giant));
        frame(game);
        V2Frame.SKIP.add("pay");
        try {
            round(game);
        } finally {
            V2Frame.SKIP.remove("pay");
        }
        final Map<String, Integer> n = counters(game);
        say("Hill Giant: " + n);
        AssertJUnit.assertTrue("the closure is judged: " + n, at(n, "judge:closed_exhausted>refused") > 0);
        passed("Hill Giant", n);
    }

    /** A delve may take one card fewer: Treasure Cruise ({7}{U}) with three Islands and seven cards in the
     *  graveyard is paid by delving all seven. */
    @Test
    public void aPlantedDelveBoundIsCaught() {
        V2Judge.PLANT = "delve";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 3, p);
        for (int i = 0; i < 7; i++) {
            addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        }
        for (int i = 0; i < 4; i++) {
            addCardToZone("Island", p, ZoneType.Library);
        }
        final Card cruise = addCardToZone("Treasure Cruise", p, ZoneType.Hand);
        caught("the planted delve bound", audit(game, p, cruise, null), "judge:open>cut:delve");
    }

    /** A keyword cost's count is one below what the bound read: Everflowing Chalice with four Islands is paid with
     *  its multikicker twice. */
    @Test
    public void aPlantedKeywordCountIsCaught() {
        V2Judge.PLANT = "kw";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 4, p);
        final Card chalice = addCardToZone("Everflowing Chalice", p, ZoneType.Hand);
        caught("the planted keyword count", audit(game, p, chalice, null), "judge:open>cut:keyword_count");
    }

    /** Mystic Gate's two mana for Wall of Omens ({1}{W}), its {W/U} paid by the Island: {W}{W} and {W}{U} pay, and
     *  {U}{U} does not (interface version 7, point 13). */
    private Card wall(final Game game, final Player p) {
        addCard("Island", p);
        addCard("Mystic Gate", p);
        addCardToZone("Island", p, ZoneType.Library);
        return addCardToZone("Wall of Omens", p, ZoneType.Hand);
    }

    @Test
    public void theRealDivisionOfColoursPasses() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Map<String, Integer> n = audit(game, p, wall(game, p), null);
        passed("Wall of Omens by the Gate", n);
        AssertJUnit.assertTrue("a play stood: " + n, at(n, "judge:open>stood") > 0);
        AssertJUnit.assertTrue("a division that strands the cost was tried: " + n, at(n, "cut_tried:pay_combo") > 0);
    }

    /** Random boards of sources of several colours, each cast judged: no division the menu cuts pays. The games the
     *  audit plays hold too few such payments to judge the cut. */
    @Test
    public void noDivisionCutOnARandomBoardPays() {
        final String[] combos = {"Mystic Gate", "Cascade Bluffs", "Rugged Prairie", "Sunken Ruins", "Graven Cairns",
                "Twilight Mire", "Fire-Lit Thicket", "Axebane Guardian", "Wizard's Rockets", "Pentad Prism"};
        final String[] others = {"Island", "Plains", "Mountain", "Swamp", "Forest", "Wastes", "Sulfur Falls",
                "Shivan Reef", "Arcane Sanctum"};
        final String[] spells = {"Mantis Rider", "Wall of Omens", "Goblin Electromancer", "Mystic Snake",
                "Living Twister", "Uurg, Spawn of Turg", "Engineered Explosives", "Prismatic Ending",
                "Academy Loremaster", "Feather, Radiant Arbiter"};
        final java.util.Random r = new java.util.Random(20261223);
        final int boards = Integer.getInteger("anvil.test.combo.boards", 60);
        int tried = 0;
        int stood = 0;
        for (int b = 0; b < boards; b++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final StringBuilder what = new StringBuilder();
            for (int i = 0; i < 1 + r.nextInt(2); i++) {
                final String c = combos[r.nextInt(combos.length)];
                final Card card = ready(c, p);
                if ("Pentad Prism".equals(c)) {
                    card.setCounters(forge.game.card.CounterEnumType.CHARGE, 2);
                }
                what.append(c).append(", ");
            }
            for (int i = 0; i < 1 + r.nextInt(3); i++) {
                final String c = others[r.nextInt(others.length)];
                ready(c, p);
                what.append(c).append(", ");
            }
            addCardToZone("Island", p, ZoneType.Library);
            addCardToZone("Grizzly Bears", seatOf(game).getSingleOpponent(), ZoneType.Battlefield);
            final String spell = spells[r.nextInt(spells.length)];
            what.append("to ").append(spell);
            final Map<String, Integer> n = audit(game, p, addCardToZone(spell, p, ZoneType.Hand), null);
            passed(what.toString(), n);
            tried += at(n, "cut_tried:pay_combo");
            stood += at(n, "judge:open>stood");
        }
        say("random boards " + boards + ": cut divisions tried " + tried + ", options that stood " + stood);
        AssertJUnit.assertTrue("the boards judge the cut", tried > 0);
    }

    /** The planted cut: the last of the divisions that pay is not offered. */
    @Test
    public void aPlantedDivisionOfColoursIsCaught() {
        V2Judge.PLANT = "combo";
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        caught("the planted division", audit(game, p, wall(game, p), null), "judge:open>cut:pay_combo");
    }

    // ------------------------------------------------------------------
    // the boards the reviews of 12-21 reproduced where the listing closes a payable option (O-197, O-168). Each is
    // caught on the bound as it stood then; each bound is fixed, and its test is turned round: the option is open,
    // a plain play pays it, and the audit finds nothing unsound.

    private static void paid(final String what, final Map<String, Integer> n) {
        passed(what, n);
        AssertJUnit.assertTrue(what + ": no play of the open option stood: " + n, at(n, "judge:open>stood") + at(n, "judge:x>stood") > 0);
    }

    /** Phyrexian Tower's sacrifice of Elvish Visionary turns Lys Alana Dignitary's condition on inside one payment
     *  (checker A's A2). */
    @Test
    public void theTowerAndTheDignitaryPayGarruk() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Phyrexian Tower", p);
        ready("Lys Alana Dignitary", p);
        ready("Elvish Visionary", p);
        final Card garruk = addCardToZone("Garruk Wildspeaker", p, ZoneType.Hand);
        settle(game);
        paid("Garruk Wildspeaker by the Tower and the Dignitary", audit(game, p, garruk, null));
    }

    /** The same board with eight Forests: Stonecoil Serpent's X is not cut at 10 where 12 is paid. */
    @Test
    public void theTowerAndTheDignitaryLeaveAnXUncut() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Phyrexian Tower", p);
        ready("Lys Alana Dignitary", p);
        ready("Elvish Visionary", p);
        for (int i = 0; i < 8; i++) {
            ready("Forest", p);
        }
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        settle(game);
        paid("Stonecoil Serpent by the Tower and the Dignitary", audit(game, p, coil, null));
    }

    /** A dormant source alone opens nothing: Temple of the False God at four lands, with nothing that raises a
     *  count, leaves a spell the lands cannot pay closed. */
    @Test
    public void aDormantSourceAloneOpensNothing() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Temple of the False God", p);
        ready("Forest", p);
        ready("Forest", p);
        ready("Forest", p);
        ready("Treasure Map", p);
        final Card craw = addCardToZone("Craw Wurm", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, craw, null);
        passed("Craw Wurm at four lands", n);
        AssertJUnit.assertTrue("the Wurm is closed by the count: " + n, at(n, "judge:pay:count") > 0);
    }

    /** Kinnan's extra mana on Wizard's Rockets, a filter the tap triggers are not counted on (checker A's A6). */
    @Test
    public void kinnanAndTheRocketsPayTheBears() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Kinnan, Bonder Prodigy", p);
        ready("Wizard's Rockets", p);
        ready("Forest", p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        settle(game);
        paid("Grizzly Bears by Kinnan and the Rockets", audit(game, p, bears, null));
    }

    /** Untaidake's own mana pays a legendary spell alone, and Wild Growth's trigger adds {G} for anything (checker
     *  B's N7). The seat's payment offers the land, and a plain play pays the Elves. */
    @Test
    public void untaidakeUnderWildGrowthPaysTheElves() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card land = addCard("Untaidake, the Cloud Keeper", p);
        land.setTapped(false);
        addCard("Wild Growth", p).attachToEntity(land, null);
        settle(game);
        final Card elves = addCardToZone("Llanowar Elves", p, ZoneType.Hand);
        paid("Llanowar Elves by Untaidake under Wild Growth", audit(game, p, elves, null));
    }

    /** Arena of Glory ({R}, {T}, exert: {R}{R}) cannot pay Duress's {B}. A wide play picks it, pays its {R} from
     *  Rakdos Carnarium's {B}{R}, and the {B} left over pays the spell: that mana came of the Carnarium, a source
     *  the seat is offered, and the Arena's cut does not stand (the smoke of 12-21 on `forge-b1-v6j.jar`). */
    @Test
    public void manaLeftOfASourcesOwnCostIsNotTheSourcesMana() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Arena of Glory", p);
        ready("Rakdos Carnarium", p);
        final Card duress = addCardToZone("Duress", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, duress, null);
        passed("Duress by the Carnarium beside Arena of Glory", n);
        AssertJUnit.assertTrue("the Arena was tried as a cut of the eligibility test: " + n,
                at(n, "cut_tried:pay_elig") > 0);
    }

    // ------------------------------------------------------------------
    // the deeper audit's three lines, which were the instrument's (checker A's J1)

    /** Arcum's Astrolabe ({S}): a land that is not snow, tapped, floats mana that pays nothing, and the cut of it
     *  is sound. The cut is counted as tried and does not stand. */
    @Test
    public void manaThatOnlyFloatsIsNoStandingCut() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Seat of the Synod", p);
        ready("Darksteel Citadel", p);
        ready("Snow-Covered Island", p);
        final Card astro = addCardToZone("Arcum's Astrolabe", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, astro, null);
        passed("Arcum's Astrolabe", n);
        AssertJUnit.assertTrue("the cut sources were tried: " + n, at(n, "cut_tried:pay_source") > 0);
    }

    /** Insidious Fungus ({2}): a cut answer taken inside an activation of Castle Garenbrig that the engine refuses
     *  is taken back with it. */
    @Test
    public void aCutInsideARefusedActivationIsNoStandingCut() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Cabaretti Courtyard", p);
        ready("Castle Garenbrig", p);
        final Card fungus = ready("Insidious Fungus", p);
        ready("Shifting Woodland", p);
        ready("Talon Gates of Madara", p);
        addCard("Sol Ring", oppOf(game));
        addCardToZone("Forest", p, ZoneType.Library);
        addCardToZone("Forest", p, ZoneType.Library);
        settle(game);
        passed("Insidious Fungus", audit(game, p, fungus, null));
    }

    /** A bound the judge shares with the seat loses the play for both: the heuristic's own play shows it. */
    @Test
    public void aBoundTheJudgeSharesIsShownByTheHeuristicsPlay() {
        for (final String plant : new String[] {null, "idle"}) {
            V2Judge.PLANT = plant;
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCards("Mountain", 2, p);
            ready("Raging Goblin", p);
            ready("Raging Goblin", p);
            addCard("Grizzly Bears", oppOf(game));
            final Card stoke = addCardToZone("Stoke the Flames", p, ZoneType.Hand);
            settle(game);
            final Map<String, Integer> n = audit(game, p, stoke, null);
            AssertJUnit.assertEquals("planted " + plant + ": " + n, plant == null ? 0 : 1, at(n, "judge_blind"));
            closeFrame();
        }
    }

    /** Organic Extinction by ten artifacts, one set of which pays: the judge's plays are a sample that misses it, and
     *  the audit says that it has no verdict. */
    @Test
    public void aSampleInWhichNothingStandsIsNoVerdict() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        for (int i = 0; i < 8; i++) {
            ready("Ornithopter", p);
        }
        for (int i = 0; i < 2; i++) {
            addCard("Marble Diamond", p).setTapped(false);
        }
        addCard("Grizzly Bears", oppOf(game));
        final Card organic = addCardToZone("Organic Extinction", p, ZoneType.Hand);
        settle(game);
        final Map<String, Integer> n = audit(game, p, organic, null);
        AssertJUnit.assertEquals("no verdict: " + n, at(n, "judge:open>refused"), at(n, "judge_no_verdict"));
        AssertJUnit.assertEquals("one option: " + n, 1, at(n, "judge:open>refused"));
    }

    /** The list a reader of this class wants in one place. */
    static List<String> kinds() {
        return new ArrayList<>(List.of("pay_source", "pay_colour", "pay_elig", "pay_reflect", "pay_twin", "set_none",
                "set_member", "set_size", "set_strands", "delve", "keyword_count", "announce"));
    }
}
