package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;

/**
 * The seat aims by its own asks (v2 interface, version 5, points 2, 8 and 18): a divided target and its amounts
 * in one invocation, two stack entries alike told apart by their place, a set of targets the engine refuses as a
 * whole, and a fault at a target step.
 */
public class V2TargetsTest extends V2SeatFixture {

    private static final String CB = "chooseTargetsFor";

    // ------------------------------------------------------------------
    // case 6: a divided target

    /** Arc Lightning's three damage between the opponent and a creature of theirs: the amount of the first target
     *  is a number ask from 1 to what leaves the other its one, in the target ask's invocation; `most` picks which
     *  end of the range is answered. The damage is dealt as divided. */
    private void arcLightning(final boolean most) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Mountain", 3, p);
        final Card giant = addCard("Hill Giant", opp);
        final Card arc = addCardToZone("Arc Lightning", p, ZoneType.Hand);
        final Script script = new Script().play(arc);
        script.on(CB, "target", a -> picks(a, "\"pi\":0", e(giant)));
        script.on(CB, "divide", a -> List.of(most ? a.hi : a.lo));
        sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        round(game);

        final List<Seen> target = script.of(CB, "target");
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, target.size());
        AssertJUnit.assertEquals("set", target.get(0).form);
        AssertJUnit.assertEquals(1, target.get(0).min);
        AssertJUnit.assertEquals(3, target.get(0).max);
        AssertJUnit.assertEquals("both players and the creature: " + target.get(0).opts, 3, target.get(0).opts.size());
        final List<Seen> divide = script.of(CB, "divide");
        AssertJUnit.assertEquals("one amount is asked and the last is what is left" + script.dump(), 1, divide.size());
        final Seen d = divide.get(0);
        AssertJUnit.assertEquals("number", d.form);
        AssertJUnit.assertEquals(1, d.lo);
        AssertJUnit.assertEquals(2, d.hi);
        AssertJUnit.assertEquals("the amount is asked in the target ask's invocation", target.get(0).call, d.call);
        AssertJUnit.assertEquals(1, d.ci);
        AssertJUnit.assertNotNull("the ask names the target the amount is for", d.subj);
        final boolean playerFirst = d.subj.contains("\"pi\":0");
        AssertJUnit.assertTrue(d.subj, playerFirst || d.subj.contains(e(giant)));

        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, arc));
        resolve(game);
        final int first = most ? 2 : 1;
        AssertJUnit.assertEquals("the damage is dealt as divided", playerFirst ? first : 3 - first,
                life - opp.getLife());
        AssertJUnit.assertEquals(playerFirst ? 3 - first : first, giant.getDamage());
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void aDividedTargetIsAskedItsAmountAtTheLeast() {
        arcLightning(false);
    }

    @Test
    public void aDividedTargetIsAskedItsAmountAtTheMost() {
        arcLightning(true);
    }

    /** Three targets for three damage is one each: no amount has a choice, and none is put to the seat. */
    @Test
    public void aDivisionWithOneWayIsNoAsk() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Mountain", 3, p);
        final Card giant = addCard("Hill Giant", opp);
        final Card arc = addCardToZone("Arc Lightning", p, ZoneType.Hand);
        final Script script = new Script().play(arc);
        script.on(CB, "target", a -> picks(a, "\"pi\":0", "\"pi\":1", e(giant)));
        sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        final int mine = p.getLife();
        round(game);
        AssertJUnit.assertTrue(script.dump(), script.of(CB, "divide").isEmpty());
        resolve(game);
        AssertJUnit.assertEquals(life - 1, opp.getLife());
        AssertJUnit.assertEquals(mine - 1, p.getLife());
        AssertJUnit.assertEquals(1, giant.getDamage());
        noStock(game);
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // case 7: two stack entries alike

    private static boolean oppPlays(final Player opp, final SpellAbility sa, final Object target) {
        sa.setActivatingPlayer(opp);
        if (target != null) {
            sa.resetTargets();
            sa.getTargets().add((forge.game.GameObject) target);
        }
        return forge.ai.ComputerUtil.handlePlayingSpellAbility(opp, sa, null);
    }

    /** Two activations of one ability of one card are on the stack: a Stifle of the seat's is offered two
     *  targets, alike but for their place, and the one picked is the one countered. */
    private void stifle(final int at) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCard("Island", p);
        final Card stifle = addCardToZone("Stifle", p, ZoneType.Hand);
        final Card dragon = addCard("Shivan Dragon", opp);
        addCards("Mountain", 2, opp);
        SpellAbility pump = null;
        for (final SpellAbility sa : dragon.getSpellAbilities()) {
            if (sa.isActivatedAbility()) {
                pump = sa;
            }
        }
        AssertJUnit.assertTrue(oppPlays(opp, pump.copy(dragon, opp, false), null));
        AssertJUnit.assertTrue(oppPlays(opp, pump.copy(dragon, opp, false), null));
        final List<SpellAbilityStackInstance> entries = new ArrayList<>();
        final java.util.Iterator<SpellAbilityStackInstance> it = game.getStack().reverseIterator();
        while (it.hasNext()) {
            entries.add(it.next());          // from the bottom, as `at` counts
        }
        AssertJUnit.assertEquals(2, entries.size());

        final Script script = new Script().play(stifle);
        script.on(CB, "target", a -> picks(a, "\"at\":" + at + "}"));
        sit(game, p, script);
        frame(game);
        game.getPhaseHandler().mainLoopStep();        // the seat casts and passes

        final List<Seen> target = script.of(CB, "target");
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, target.size());
        final List<String> opts = target.get(0).opts;
        AssertJUnit.assertEquals("the two entries: " + opts, 2, opts.size());
        final String a0 = "{\"id\":{\"e\":" + dragon.getId() + ",\"ns\":\"stack\",\"at\":0}";
        final String a1 = "{\"id\":{\"e\":" + dragon.getId() + ",\"ns\":\"stack\",\"at\":1}";
        AssertJUnit.assertTrue(opts.toString(), opts.get(0).startsWith(a0) || opts.get(1).startsWith(a0));
        AssertJUnit.assertTrue(opts.toString(), opts.get(0).startsWith(a1) || opts.get(1).startsWith(a1));
        AssertJUnit.assertEquals("alike in everything but their place",
                opts.get(0).replace("\"at\":0", "\"at\":_").replace("\"at\":1", "\"at\":_"),
                opts.get(1).replace("\"at\":0", "\"at\":_").replace("\"at\":1", "\"at\":_"));
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, stifle));
        AssertJUnit.assertEquals(3, game.getStack().size());

        // the Stifle resolves: the next loop step has the opponent pass and the top of the stack resolve
        for (int i = 0; i < 6 && zone(game, stifle) == ZoneType.Stack; i++) {
            game.getPhaseHandler().mainLoopStep();
        }
        final List<SpellAbilityStackInstance> left = new ArrayList<>();
        for (final SpellAbilityStackInstance si : game.getStack()) {
            left.add(si);
        }
        AssertJUnit.assertEquals("one of the two is countered" + dumpDecs(), 1, left.size());
        AssertJUnit.assertSame("and it is the one picked: the other is left", entries.get(1 - at), left.get(0));
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void ofTwoAbilitiesAlikeOnTheStackTheLowerPickedIsCountered() {
        stifle(0);
    }

    @Test
    public void ofTwoAbilitiesAlikeOnTheStackTheUpperPickedIsCountered() {
        stifle(1);
    }

    /** Two Shocks of the opponent's at the seat: a Counterspell picks the lower by its place, and the upper alone
     *  resolves. */
    @Test
    public void ofTwoSpellsAlikeOnTheStackTheOnePickedIsCountered() {
        for (int at = 0; at < 2; at++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final Player opp = oppOf(game);
            addCards("Island", 2, p);
            final Card counter = addCardToZone("Counterspell", p, ZoneType.Hand);
            addCards("Mountain", 2, opp);
            final Card s0 = addCardToZone("Shock", opp, ZoneType.Hand);
            final Card s1 = addCardToZone("Shock", opp, ZoneType.Hand);
            AssertJUnit.assertTrue(oppPlays(opp, s0.getFirstSpellAbility(), p));
            AssertJUnit.assertTrue(oppPlays(opp, s1.getFirstSpellAbility(), p));
            final Card low = game.getStack().reverseIterator().next().getSourceCard();
            final Card high = game.getStack().iterator().next().getSourceCard();
            final Script script = new Script().play(counter);
            final int pick = at;
            script.on(CB, "target", a -> picks(a, "\"at\":" + pick + "}"));
            sit(game, p, script);
            frame(game);
            final int life = p.getLife();
            round(game);
            final List<Seen> target = script.of(CB, "target");
            AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, target.size());
            final List<String> opts = target.get(0).opts;
            AssertJUnit.assertEquals(opts.toString(), 2, opts.size());
            AssertJUnit.assertTrue("the lower spell is at 0: " + opts,
                    has(opts, "\"e\":" + low.getId() + ",\"ns\":\"stack\",\"at\":0"));
            AssertJUnit.assertTrue("the upper spell is at 1: " + opts,
                    has(opts, "\"e\":" + high.getId() + ",\"ns\":\"stack\",\"at\":1"));
            resolve(game);
            AssertJUnit.assertEquals("one Shock resolved" + dumpDecs(), life - 2, p.getLife());
            AssertJUnit.assertEquals(ZoneType.Graveyard, zone(game, low));
            AssertJUnit.assertEquals(ZoneType.Graveyard, zone(game, high));
            noStock(game);
            assertCallsConsistent();
            closeFrame();
        }
    }

    /** New targets for a spell on the stack: the opponent's Shock at the seat is turned on the opponent by a
     *  Redirect, the new target the seat's ask under the callback that changes targets. */
    @Test
    public void newTargetsForASpellAreTheSeatsAsk() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Island", 2, p);
        final Card redirect = addCardToZone("Redirect", p, ZoneType.Hand);
        addCards("Mountain", 1, opp);
        final Card shock = addCardToZone("Shock", opp, ZoneType.Hand);
        AssertJUnit.assertTrue(oppPlays(opp, shock.getFirstSpellAbility(), p));
        final Script script = new Script().play(redirect);
        script.on("chooseNewTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        script.on("", null, a -> a.form.equals("yes_no") ? List.of(1) : null);
        sit(game, p, script);
        frame(game);
        final int life = p.getLife();
        final int theirs = opp.getLife();
        round(game);
        resolve(game);
        final List<Dec> aim = decs(CB, "target");
        AssertJUnit.assertEquals("the Redirect's own target, the one spell on the stack" + dumpDecs(), 1, aim.size());
        AssertJUnit.assertTrue(aim.get(0).line, aim.get(0).line.contains("\"e\":" + shock.getId()
                + ",\"ns\":\"stack\",\"at\":0}"));
        final List<Seen> fresh = script.of("chooseNewTargetsFor", "target");
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, fresh.size());
        AssertJUnit.assertEquals(1, fresh.get(0).min);
        AssertJUnit.assertEquals(1, fresh.get(0).max);
        AssertJUnit.assertEquals("the Shock turned on its caster" + dumpDecs(), theirs - 2, opp.getLife());
        AssertJUnit.assertEquals(life, p.getLife());
        noStock(game);
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // case 12: a refused whole set

    /** Two creatures of one player's for a spell that wants them of different players: the set is refused, the
     *  refusal is a `redo`, and the ask comes again with its attempt counted. */
    @Test
    public void targetsOfOneControllerAreRefusedAndAskedAgain() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Island", 2, p);
        final Card mine = addCard("Grizzly Bears", p);
        final Card mine2 = addCard("Hill Giant", p);
        final Card theirs = addCard("Grizzly Bears", opp);
        final Card run = addCardToZone("Run Away Together", p, ZoneType.Hand);
        final Script script = new Script().play(run);
        script.on(CB, "target", a -> a.catt == 0 ? picks(a, e(mine), e(mine2)) : picks(a, e(mine), e(theirs)));
        sit(game, p, script);
        frame(game);
        round(game);
        refusedThenAsked(script, 2, 2, 3);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, run));
        resolve(game);
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, mine));
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, theirs));
        AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, mine2));
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "whole_refused:chooseTargetsFor"));
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "target_refused:"));
        assertCallsConsistent();
    }

    /** Three creature cards of total mana value 4 for a spell that takes a total of 3: refused, a `redo`, and
     *  asked again. */
    @Test
    public void targetsOfTooGreatATotalManaValueAreRefusedAndAskedAgain() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Plains", 3, p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        final Card elves = addCardToZone("Llanowar Elves", p, ZoneType.Graveyard);
        final Card goblin = addCardToZone("Raging Goblin", p, ZoneType.Graveyard);
        final Card patch = addCardToZone("Patch Up", p, ZoneType.Hand);
        final Script script = new Script().play(patch);
        script.on(CB, "target", a -> a.catt == 0 ? picks(a, e(bears), e(elves), e(goblin))
                : picks(a, e(bears), e(elves)));
        sit(game, p, script);
        frame(game);
        round(game);
        refusedThenAsked(script, 0, 3, 3);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, patch));
        resolve(game);
        AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, bears));
        AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, elves));
        AssertJUnit.assertEquals(ZoneType.Graveyard, zone(game, goblin));
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "whole_refused:chooseTargetsFor"));
        assertCallsConsistent();
    }

    /** What both refusals hold: two target asks, the first marked `whole`, a `redo` with why `refused` naming the
     *  first's invocation, and the second an invocation of its own with `catt` 1. */
    private void refusedThenAsked(final Script script, final int min, final int max, final int options) {
        final List<Seen> target = script.of(CB, "target");
        AssertJUnit.assertEquals("asked, refused, asked again" + script.dump() + dumpDecs(), 2, target.size());
        final Seen a = target.get(0);
        final Seen b = target.get(1);
        AssertJUnit.assertTrue("the ask says its sets are judged whole", a.whole);
        AssertJUnit.assertEquals(min, a.min);
        AssertJUnit.assertEquals(max, a.max);
        AssertJUnit.assertEquals(a.opts.toString(), options, a.opts.size());
        AssertJUnit.assertEquals(0, a.catt);
        AssertJUnit.assertEquals(1, b.catt);
        AssertJUnit.assertTrue(b.call != a.call);
        AssertJUnit.assertEquals("the same candidates the second time", a.opts, b.opts);
        final List<String> redo = marks("redo");
        AssertJUnit.assertEquals(dumpDecs(), 1, redo.size());
        AssertJUnit.assertEquals("refused", str(redo.get(0), "why"));
        AssertJUnit.assertEquals(String.valueOf(a.call), num(redo.get(0), "call"));
        final List<Dec> decs = decs(CB, "target");
        AssertJUnit.assertEquals(2, decs.size());
        AssertJUnit.assertEquals(0, decs.get(0).catt);
        AssertJUnit.assertEquals("the frame's second ask carries the attempt", 1, decs.get(1).catt);
    }

    /** A seat that answers the refused set every time: each refusal is a `redo`, and after the count of re-asks
     *  a declaration has the step is a fault (`reask_exhausted`) and the heuristic aims the spell. The fault has
     *  no row of its own in the frame, since no ask went unanswered: the end record's counter is what says the
     *  targets are the heuristic's. */
    @Test
    public void aSetRefusedEveryTimeIsAimedByTheHeuristic() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Island", 2, p);
        final Card mine = addCard("Grizzly Bears", p);
        final Card mine2 = addCard("Hill Giant", p);
        final Card theirs = addCard("Grizzly Bears", opp);
        final Card run = addCardToZone("Run Away Together", p, ZoneType.Hand);
        final Script script = new Script().play(run);
        script.on(CB, "target", a -> picks(a, e(mine), e(mine2)));
        final V2Controller c = sit(game, p, script);
        frame(game);
        round(game);
        final List<Seen> target = script.of(CB, "target");
        AssertJUnit.assertEquals("the ask and its re-asks" + script.dump(), 1 + V2Asks.REASKS, target.size());
        for (int i = 0; i < target.size(); i++) {
            AssertJUnit.assertEquals(i, target.get(i).catt);
        }
        final List<String> redo = marks("redo");
        AssertJUnit.assertEquals(dumpDecs(), 1 + V2Asks.REASKS, redo.size());
        for (int i = 0; i < redo.size(); i++) {
            // the last refusal is the fault the heuristic then aims for, and its mark says so
            AssertJUnit.assertEquals(i < V2Asks.REASKS ? "refused" : "fault:reask_exhausted", str(redo.get(i), "why"));
            AssertJUnit.assertEquals(String.valueOf(target.get(i).call), num(redo.get(i), "call"));
        }
        AssertJUnit.assertSame(c, p.getController());
        AssertJUnit.assertEquals("the heuristic aimed and the cast stands" + dumpDecs(), ZoneType.Stack,
                zone(game, run));
        resolve(game);
        AssertJUnit.assertEquals("the opponent's creature was one target", ZoneType.Hand, zone(game, theirs));
        AssertJUnit.assertEquals("and one of the seat's the other", 1,
                (zone(game, mine) == ZoneType.Hand ? 1 : 0) + (zone(game, mine2) == ZoneType.Hand ? 1 : 0));
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1),
                n.get("fault:chooseTargetsFor(SpellAbility):reask_exhausted"));
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // case 11: a fault at a target step

    /** The answerer returns nothing at a target step: the invocation is closed by a `redo` that names the fault,
     *  the answer record says `fault` and why, the heuristic aims the spell, and the game goes on. */
    @Test
    public void aFaultAtATargetStepIsARedoAndTheHeuristicAims() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCard("Mountain", p);
        final Card bears = addCard("Grizzly Bears", opp);
        final Card shock = addCardToZone("Shock", p, ZoneType.Hand);
        final Script script = new Script().play(shock);
        script.on(CB, "target", a -> FAULT);
        final V2Controller c = sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        round(game);
        final List<Dec> decs = decs(CB, "target");
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, decs.size());
        final String ret = ret(decs.get(0).s);
        AssertJUnit.assertEquals(ret, "fault", str(ret, "by"));
        AssertJUnit.assertEquals(ret, "model_error", str(ret, "why"));
        final List<String> redo = marks("redo");
        AssertJUnit.assertEquals(dumpDecs(), 1, redo.size());
        AssertJUnit.assertEquals("fault:model_error", str(redo.get(0), "why"));
        AssertJUnit.assertEquals(String.valueOf(decs.get(0).call), num(redo.get(0), "call"));
        AssertJUnit.assertSame(c, p.getController());
        AssertJUnit.assertEquals("the heuristic finished the cast" + dumpDecs(), ZoneType.Stack, zone(game, shock));
        resolve(game);
        AssertJUnit.assertTrue("the Shock hit one of the opponent's: " + dumpDecs(),
                opp.getLife() == life - 2 || bears.getDamage() == 2 || zone(game, bears) == ZoneType.Graveyard);
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "fault:chooseTargetsFor"));
        assertCallsConsistent();
    }

    /** A fault at a divide step. `strict`: the invocation, whose target ask was answered and is set aside, is
     *  closed by a `redo` that names the fault (point 2: "a declaration one of whose steps came to a fault"). */
    private void divideFault(final boolean strict) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Mountain", 3, p);
        final Card giant = addCard("Hill Giant", opp);
        final Card arc = addCardToZone("Arc Lightning", p, ZoneType.Hand);
        final Script script = new Script().play(arc);
        script.on(CB, "target", a -> picks(a, "\"pi\":0", e(giant)));
        script.on(CB, "divide", a -> FAULT);
        final V2Controller c = sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        round(game);
        final List<Dec> target = decs(CB, "target");
        final List<Dec> divide = decs(CB, "divide");
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, divide.size());
        AssertJUnit.assertEquals(target.get(0).call, divide.get(0).call);
        final String ret = ret(divide.get(0).s);
        AssertJUnit.assertEquals(ret, "fault", str(ret, "by"));
        AssertJUnit.assertEquals(ret, "model_error", str(ret, "why"));
        if (strict) {
            final List<String> redo = marks("redo");
            AssertJUnit.assertEquals("the invocation is closed by a redo" + dumpDecs(), 1, redo.size());
            AssertJUnit.assertEquals("fault:model_error", str(redo.get(0), "why"));
            AssertJUnit.assertEquals(String.valueOf(target.get(0).call), num(redo.get(0), "call"));
        }
        AssertJUnit.assertSame(c, p.getController());
        AssertJUnit.assertEquals("the heuristic finished the cast" + dumpDecs(), ZoneType.Stack, zone(game, arc));
        resolve(game);
        AssertJUnit.assertEquals("three damage was dealt in all" + dumpDecs(), 3,
                life - opp.getLife() + giant.getDamage());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "fault:chooseTargetsFor"));
        assertCallsConsistent();
    }

    /** As the code has it on 12-19: the answer record says `fault` and why, the heuristic aims and divides, the
     *  spell is cast and its three damage dealt, and the game goes on. */
    @Test
    public void aFaultAtADivideStepLeavesTheHeuristicToAimAndDivide() {
        divideFault(false);
    }

    /**
     * FAILS, reproduced 12-19, and disabled so that the class builds. The assertion "the invocation is closed by
     * a redo" fails (expected 1 mark, was 0): the frame holds the target ask answered by the model (picks [0,2]),
     * the divide ask in the same invocation with a `ret` of `by` `fault` and `why` `model_error`, and then the
     * payment's asks and the commit. V2Targets.choose resets the targets and takes the heuristic's, so the
     * answered target ask did not stand, and no mark says so: V2Targets.divide (and pickDivision) let the
     * StepFault through without the `asks.redo` that the target step's own fault writes.
     */
    @Test
    public void aFaultAtADivideStepIsARedoOfTheTargetAsksInvocation() {
        divideFault(true);
    }
}
