package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.mana.Mana;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.card.mana.ManaAtom;

/**
 * Interface version 6, point 1 (registry O-181): a refusal excludes the failed continuation, not the option. The
 * failed prefix ends at the last ask the seat chose; a later ask the same answers reach carries the excluded answers
 * in `out`; an ask whose answers are all excluded passes the exclusion up; a refusal with no choice before it
 * closes the option at once; the third refused prefix closes it whole, marked `trunc`; a re-ask inside a call
 * carries its refused answers; and the window's exclusions clear on a pass and on an action that stands.
 */
public class V2RefusalTest extends V2SeatFixture {

    // ------------------------------------------------------------------
    // the menus: an ask's answers less its `out` (anvil/v2/contract's open_picks)

    private static List<Integer> l(final Integer... xs) {
        return new ArrayList<>(List.of(xs));
    }

    @Test
    public void aNumberAskWithAHoleOffersBothSidesOfIt() {
        final V2Ask a = V2Ask.number("announceRequirements", 0, 5);
        a.out.add(l(2));
        AssertJUnit.assertEquals(2, a.answers());
        AssertJUnit.assertFalse(a.takes(null, 2L));
        AssertJUnit.assertTrue(a.takes(null, 1L));
        AssertJUnit.assertTrue(a.takes(null, 3L));
        final Set<Integer> drawn = new HashSet<>();
        for (long seed = 0; seed < 300; seed++) {
            drawn.add(new V2Answerer.Random(seed).answer(null, null, a, -1).get(0));
        }
        AssertJUnit.assertEquals("every value but the hole is drawn", Set.of(0, 1, 3, 4, 5), drawn);

        final V2Ask b = V2Ask.number("announceRequirements", 0, 1);
        b.out.add(l(0));
        AssertJUnit.assertEquals("one value left: the ask is forced", 1, b.answers());
        AssertJUnit.assertEquals(l(1), V2Answerer.only(b));
    }

    @Test
    public void aSetAskClosesTheStopAtAnExcludedSetAndThePickThatWouldCompleteOneAtItsMost() {
        final V2Ask a = V2Ask.set("getCostDecisionMaker", 0, 2);
        a.opts.add("{\"o\":0}");
        a.opts.add("{\"o\":1}");
        a.opts.add("{\"o\":2}");
        a.out.add(l(0, 1));
        AssertJUnit.assertEquals("every pick is open at first", l(0, 1, 2), a.open(l()).still);
        AssertJUnit.assertEquals("at its most the pick that completes the excluded set is closed", l(2),
                a.open(l(0)).still);
        AssertJUnit.assertEquals("in either order", l(2), a.open(l(1)).still);
        AssertJUnit.assertTrue("{0} itself is open", a.open(l(0)).mayEnd);
        AssertJUnit.assertFalse("a set is one set in any pick order", a.takes(l(1, 0), null));
        AssertJUnit.assertTrue(a.takes(l(0, 2), null));
        AssertJUnit.assertEquals(2, a.answers());

        final V2Ask b = V2Ask.set("getCostDecisionMaker", 0, 2);
        b.opts.addAll(a.opts);
        b.out.add(l(0));
        AssertJUnit.assertEquals("below its most only the stop is closed", l(1, 2), b.open(l(0)).still);
        AssertJUnit.assertFalse(b.open(l(0)).mayEnd);

        final V2Ask c = V2Ask.set("chooseTargetsFor", 1, 1);
        c.opts.add("{\"o\":0}");
        c.opts.add("{\"o\":1}");
        c.out.add(l(0));
        AssertJUnit.assertEquals("one set left: the ask is forced", 1, c.answers());
        AssertJUnit.assertEquals(l(1), V2Answerer.only(c));

        for (long seed = 0; seed < 300; seed++) {
            final List<Integer> got = new V2Answerer.Random(seed).answer(null, null, a, -1);
            AssertJUnit.assertTrue("drawn " + got, a.takes(got, null));
        }
    }

    @Test
    public void withNothingExcludedTheMenusAreVersionFivesAndTheRandomStreamIsUnchanged() {
        final V2Ask a = V2Ask.set("getCostDecisionMaker", 1, 2);
        for (int i = 0; i < 4; i++) {
            a.opts.add("{\"o\":" + i + "}");
        }
        AssertJUnit.assertEquals(l(0, 1, 2, 3), a.open(l()).still);
        AssertJUnit.assertEquals(l(0, 1, 3), a.open(l(2)).still);
        AssertJUnit.assertTrue(a.open(l(2)).mayEnd);
        AssertJUnit.assertTrue(a.open(l(2, 3)).still.isEmpty());
        AssertJUnit.assertEquals(2, a.answers());
    }

    /** Version 5's stream, written out: the n-th draw of a seed. */
    private static long draw(final long seed, final long n) {
        long z = seed + n * 0x9E3779B97F4A7C15L;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return (z ^ (z >>> 31)) >>> 1;
    }

    /** With nothing excluded the random seat draws what version 5 drew: one draw a number, one draw a pick and the
     *  stop, from the same stream, so that games of a seed are version 5's (Astra's review of the build, 7a). */
    @Test
    public void withNothingExcludedTheRandomSeatDrawsVersionFivesStream() {
        for (long seed = 0; seed < 300; seed++) {
            final V2Ask x = x(7);
            final V2Answerer.Random r = new V2Answerer.Random(seed);
            AssertJUnit.assertEquals("number, seed " + seed, l((int) (draw(seed, 1) % 8)), r.answer(null, null, x, -1));

            final V2Ask set = V2Ask.set("getCostDecisionMaker", 1, 2);
            for (int i = 0; i < 4; i++) {
                set.opts.add("{\"o\":" + i + "}");
            }
            final List<Integer> want = new java.util.ArrayList<>();
            long n = 1;
            while (true) {
                final V2Ask.Open o = set.open(want);
                if (o.still.isEmpty()) {
                    break;
                }
                final int k = o.still.size() + (o.mayEnd ? 1 : 0);
                final int pick = (int) (draw(seed + 1, n++) % k);
                if (pick == o.still.size()) {
                    break;
                }
                want.add(o.still.get(pick));
            }
            AssertJUnit.assertEquals("set, seed " + seed, want, new V2Answerer.Random(seed + 1).answer(null, null, set, -1));
            // an exclusion outside the range changes no draw
            x.out.add(l(9));
            AssertJUnit.assertEquals(l((int) (draw(seed, 1) % 8)), new V2Answerer.Random(seed).answer(null, null, x, -1));
        }
    }

    // ------------------------------------------------------------------
    // the scope: prefixes, propagation, the empty prefix, a replay and a mismatch

    private static V2Ask x(final int hi) {
        final V2Ask a = V2Ask.number("announceRequirements", 0, hi);
        a.step = "X";
        return a;
    }

    private static V2Ask payOne() {
        final V2Ask a = new V2Ask("payManaCost", "one");
        a.step = "source";
        a.opts.add("{\"o\":0}");
        return a;
    }

    @Test
    public void aForcedAskIsNoDecisionSoTheFailureEndsAtTheChoiceBeforeIt() {
        final V2Excl ex = new V2Excl();
        final V2Ask x = x(9);
        final V2Ask yes = V2Ask.yesNo("confirmAction");
        final V2Ask pay = payOne();
        ex.begin();
        ex.record(x, l(5), true, 10);
        ex.record(yes, l(0), true, 11);
        ex.record(pay, l(0), false, 12);
        AssertJUnit.assertEquals("the forced payment is passed over", 11, ex.fail().s);
        ex.begin();
        AssertJUnit.assertTrue(ex.outAt(V2Excl.id(x)).isEmpty());
        ex.record(x, l(5), true, 20);
        AssertJUnit.assertEquals(List.of(l(0)), ex.outAt(V2Excl.id(yes)));
        ex.begin();
        ex.record(x, l(4), true, 30);
        AssertJUnit.assertTrue("another X reaches the yes with nothing excluded", ex.outAt(V2Excl.id(yes)).isEmpty());
        AssertJUnit.assertEquals(1, ex.refused);
        AssertJUnit.assertFalse(ex.exhausted);
    }

    @Test
    public void anAskWhoseAnswersAreAllExcludedExcludesTheAnswerThatLedToIt() {
        final V2Excl ex = new V2Excl();
        final V2Ask x = x(1);
        final V2Ask yes = V2Ask.yesNo("confirmAction");
        ex.begin();
        ex.record(x, l(1), true, 1);
        ex.record(yes, l(0), true, 2);
        ex.fail();
        ex.begin();
        ex.record(x, l(1), true, 3);
        ex.record(yes, l(1), true, 4);
        AssertJUnit.assertEquals("the failure is at the yes", 4, ex.fail().s);
        ex.begin();
        AssertJUnit.assertEquals("both answers of the yes gone: X 1 goes", List.of(l(1)), ex.outAt(V2Excl.id(x)));
        AssertJUnit.assertFalse(ex.exhausted);
        ex.record(x, l(0), true, 5);
        ex.record(yes, l(0), true, 6);
        ex.fail();
        ex.begin();
        ex.record(x, l(0), true, 7);
        ex.record(yes, l(1), true, 8);
        ex.fail();
        AssertJUnit.assertTrue("both values of X gone: nothing is left of the option", ex.exhausted);
    }

    @Test
    public void aRefusalWithNoChoiceBeforeItExhaustsTheScopeAndCountsNoPrefix() {
        final V2Excl ex = new V2Excl();
        ex.begin();
        ex.record(payOne(), l(0), false, 3);
        AssertJUnit.assertNull(ex.fail());
        AssertJUnit.assertTrue(ex.exhausted);
        AssertJUnit.assertEquals(0, ex.refused);
        AssertJUnit.assertEquals("", ex.last);
        final V2Excl none = new V2Excl();
        none.begin();
        AssertJUnit.assertNull("nothing asked at all", none.fail());
        AssertJUnit.assertTrue(none.exhausted);
    }

    @Test
    public void aRefusalReplayedInAnotherScopeExcludesTheSame() {
        final V2Excl ex = new V2Excl();
        final V2Excl twin = new V2Excl();
        final V2Ask x = x(9);
        final V2Ask yes = V2Ask.yesNo("confirmAction");
        for (int v : new int[] {7, 3}) {
            ex.begin();
            ex.record(x, l(v), true, 1);
            ex.record(yes, l(1), true, 2);
            ex.fail();
            twin.replay(ex.last);
        }
        for (V2Excl e : List.of(ex, twin)) {
            e.begin();
            e.record(x, l(3), true, 9);
            AssertJUnit.assertEquals(List.of(l(1)), e.outAt(V2Excl.id(yes)));
            AssertJUnit.assertEquals(2, e.refused);
        }
        twin.replay("");
        AssertJUnit.assertTrue(twin.exhausted);
    }

    /** The undo point's proof cancels a mana ability's cost inside a payment, the payment asks on, and the action is
     *  refused at its end. The path then holds an ask that only the injection led to, so a replay of the same answers
     *  meets another ask. The refusal excludes nothing, in the run that saw it and in the run that replays it. */
    @Test
    public void aRefusalWhosePathWentOnPastAnInjectionExcludesNothing() {
        final V2Excl ex = new V2Excl();
        final V2Excl twin = new V2Excl();
        final V2Ask x = x(9);
        final V2Ask yes = V2Ask.yesNo("confirmAction");
        ex.begin();
        ex.record(x, l(5), true, 1);
        ex.injected();
        ex.record(yes, l(1), true, 2);
        AssertJUnit.assertNull(ex.fail());
        AssertJUnit.assertEquals(V2Excl.UNATTRIBUTED, ex.last);
        twin.replay(ex.last);
        for (V2Excl e : List.of(ex, twin)) {
            AssertJUnit.assertEquals("the refusal counts toward the option's closure", 1, e.refused);
            AssertJUnit.assertFalse(e.exhausted);
            e.begin();
            AssertJUnit.assertTrue(e.outAt(V2Excl.id(x)).isEmpty());
            e.record(x, l(5), true, 3);
            AssertJUnit.assertEquals("another ask here is no mismatch", List.of(),
                    e.outAt(V2Excl.id(V2Ask.yesNo("confirmTrigger"))));
        }
        // an injection the attempt ended at leaves a path a replay meets again, and it is excluded
        ex.injected();
        AssertJUnit.assertNotNull(ex.fail());
        ex.begin();
        AssertJUnit.assertEquals(List.of(l(5)), ex.outAt(V2Excl.id(x)));
    }

    @Test
    public void anotherAskWhereTheSameAnswersLedBeforeIsAMismatch() {
        final V2Excl ex = new V2Excl();
        final V2Ask x = x(9);
        ex.begin();
        ex.record(x, l(5), true, 1);
        ex.record(V2Ask.yesNo("confirmAction"), l(1), true, 2);
        ex.fail();
        ex.begin();
        ex.record(x, l(5), true, 3);
        AssertJUnit.assertNull(ex.outAt(V2Excl.id(V2Ask.yesNo("confirmTrigger"))));
    }

    // ------------------------------------------------------------------
    // the seat: an X refused, three refusals, the empty prefix, a standing action and a re-asked declaration

    /** A Stonecoil Serpent with three colourless mana floating and Contamination, which the bound cannot read, so
     *  the X ask runs to 99 marked `trunc` and an X above 3 is refused at the payment. */
    private Card serpent(final Game game, final Player p) {
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        for (int i = 0; i < 3; i++) {
            p.getManaPool().addMana(new Mana((byte) ManaAtom.COLORLESS, coil, null, p));
        }
        addCard("Contamination", p);
        game.getAction().checkStaticAbilities();
        return coil;
    }

    /** The first of `xs` the ask does not exclude. */
    private static List<Integer> firstNotOut(final V2Ask a, final int... xs) {
        for (int v : xs) {
            if (!a.out.contains(l(v))) {
                return l(v);
            }
        }
        throw new AssertionError("every value excluded: " + a.out);
    }

    private List<Dec> xs() {
        return decs("announceRequirements", null);
    }

    private List<String> priority() {
        final List<String> out = new ArrayList<>();
        for (final String l : records("dec")) {
            if (l.contains("\"cb\":\"chooseSpellAbilityToPlay")) {
                final int cut = l.indexOf(",\"obs\":");
                out.add(cut < 0 ? l : l.substring(0, cut));
            }
        }
        return out;
    }

    @Test
    public void anXRefusedAtALargeXIsOfferedAgainWithThatXOutAndStandsAtAPayableX() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card coil = serpent(game, p);
        final Script script = new Script().play(coil).play(coil);
        script.on("announceRequirements", null, a -> firstNotOut(a, 50, 3));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final String before = state(game);

        List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertFalse("X 50 cannot be paid", c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals(before, state(game));
        chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertNotNull("the Serpent stays open" + script.dump(), chosen);
        AssertJUnit.assertTrue(script.dump(), c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, coil));

        final List<Dec> xs = xs();
        AssertJUnit.assertEquals(xs.toString(), 2, xs.size());
        AssertJUnit.assertFalse(xs.get(0).line, xs.get(0).line.contains("\"out\":"));
        AssertJUnit.assertTrue(xs.get(1).line, xs.get(1).line.contains("\"out\":[50]"));
        AssertJUnit.assertEquals("the range is the same", xs.get(0).hi, xs.get(1).hi);
        AssertJUnit.assertTrue(ret(xs.get(1).s), ret(xs.get(1).s).contains("\"num\":3"));
        final List<String> undo = marks("undo");
        AssertJUnit.assertEquals(undo.toString(), 1, undo.size());
        AssertJUnit.assertTrue("the close row names the X ask: " + undo, undo.get(0).contains("\"fail\":" + xs.get(0).s));
        AssertJUnit.assertFalse(undo.get(0).contains("\"closed\""));
        final Map<String, Integer> n = counters(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("excluded_prefix"));
        AssertJUnit.assertNull(n.toString(), n.get("closed_whole"));
    }

    @Test
    public void theThirdRefusedPrefixClosesTheOptionWholeAndAPassClearsTheWindow() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card coil = serpent(game, p);
        final Script script = new Script().play(coil).play(coil).play(coil).play(coil);
        script.on("announceRequirements", null, a -> firstNotOut(a, 50, 40, 30, 20));
        final V2Controller c = sit(game, p, script);
        frame(game);

        for (int i = 0; i < 3; i++) {
            final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
            AssertJUnit.assertNotNull("attempt " + i + script.dump(), chosen);
            AssertJUnit.assertFalse(c.playChosenSpellAbility(chosen.get(0)));
        }
        AssertJUnit.assertNull("the Serpent is closed whole, so the seat passes", c.chooseSpellAbilityToPlay());
        final List<Dec> xs = xs();
        AssertJUnit.assertEquals(3, xs.size());
        AssertJUnit.assertTrue(xs.get(1).line, xs.get(1).line.contains("\"out\":[50]"));
        AssertJUnit.assertTrue(xs.get(2).line, xs.get(2).line.contains("\"out\":[50,40]"));
        final List<String> undo = marks("undo");
        AssertJUnit.assertEquals(3, undo.size());
        AssertJUnit.assertFalse(undo.get(1).contains("\"closed\""));
        AssertJUnit.assertTrue(undo.get(2), undo.get(2).contains("\"closed\":\"whole\""));
        final List<String> asks = priority();
        final String last = asks.get(asks.size() - 1);
        AssertJUnit.assertTrue("the ask after the closure names it: " + last,
                last.contains("\"trunc\":{\"why\":\"closed_whole\",\"closed\":[") && last.contains(e(coil)));
        for (int i = 0; i < asks.size() - 1; i++) {
            AssertJUnit.assertFalse(asks.get(i), asks.get(i).contains("\"trunc\""));
        }

        // the pass ends the window: the Serpent is open again with nothing excluded
        final List<SpellAbility> again = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertNotNull(script.dump(), again);
        AssertJUnit.assertFalse(c.playChosenSpellAbility(again.get(0)));
        final List<Dec> after = xs();
        AssertJUnit.assertFalse(after.get(3).line, after.get(3).line.contains("\"out\":"));
        final Map<String, Integer> n = counters(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("closed_whole"));
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("trunc:closed_whole"));
    }

    @Test
    public void aRefusalWithNoChoiceBeforeItClosesTheOptionAtOnceAndUnmarked() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 2, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        final Script script = new Script().play(giant);
        final V2Controller c = sit(game, p, script);
        frame(game);
        V2Frame.SKIP.add("pay");
        final List<SpellAbility> chosen;
        try {
            chosen = c.chooseSpellAbilityToPlay();
        } finally {
            V2Frame.SKIP.remove("pay");
        }
        AssertJUnit.assertFalse(c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertNull(c.chooseSpellAbilityToPlay());
        final List<String> undo = marks("undo");
        AssertJUnit.assertEquals(1, undo.size());
        AssertJUnit.assertTrue(undo.get(0), undo.get(0).contains("\"closed\":\"exhausted\""));
        AssertJUnit.assertFalse(undo.get(0), undo.get(0).contains("\"fail\""));
        for (final String a : priority()) {
            AssertJUnit.assertFalse("a sound closure is no truncation: " + a, a.contains("\"trunc\""));
        }
        final Map<String, Integer> n = counters(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("closed_exhausted"));
        AssertJUnit.assertNull(n.toString(), n.get("closed_whole"));
    }

    @Test
    public void anActionThatStandsClearsTheWindow() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card coil = serpent(game, p);
        final Card land = addCardToZone("Wastes", p, ZoneType.Hand);
        final Script script = new Script().play(coil).play(land).play(coil);
        script.on("announceRequirements", null, a -> firstNotOut(a, 50, 3));
        final V2Controller c = sit(game, p, script);
        frame(game);

        List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertFalse(c.playChosenSpellAbility(chosen.get(0)));
        chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertTrue("the land" + script.dump(), chosen.get(0).isLandAbility());
        AssertJUnit.assertTrue(c.playChosenSpellAbility(chosen.get(0)));
        chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertFalse(c.playChosenSpellAbility(chosen.get(0)));
        final List<Dec> xs = xs();
        AssertJUnit.assertEquals(2, xs.size());
        AssertJUnit.assertFalse("after the land nothing is excluded: " + xs.get(1).line,
                xs.get(1).line.contains("\"out\":"));
    }

    @Test
    public void aReAskAfterARefusedDeclarationCarriesItInOut() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        ready("Mogg Flunkies", p);
        final Script script = new Script();
        script.on("declareAttackers", "attackers", a -> a.out.isEmpty() ? l(0) : null);
        final V2Controller c = sit(game, p, script);
        frame(game);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, p);
        final Combat combat = new Combat(p);
        game.getPhaseHandler().setCombat(combat);
        c.declareAttackers(p, combat);

        AssertJUnit.assertTrue("the Flunkies stay home: " + combat.getAttackers(), combat.getAttackers().isEmpty());
        final List<Dec> att = decs("declareAttackers", "attackers");
        AssertJUnit.assertEquals(att.toString(), 2, att.size());
        AssertJUnit.assertTrue(att.get(1).line, att.get(1).line.contains("\"out\":[[0]]"));
        AssertJUnit.assertTrue("the empty attack is all that is left: " + att.get(1).line, att.get(1).forced);
        AssertJUnit.assertEquals(1, marks("redo").size());
        AssertJUnit.assertEquals("the script was asked once", 1, script.of("declareAttackers", "attackers").size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("whole_refused:declareAttackers(Player,Combat)"));
        AssertJUnit.assertNull(n.toString(), n.get("fault:declareAttackers(Player,Combat):reask_exhausted"));
        AssertJUnit.assertNotNull(opp);
    }

    /** Whir of Invention at X 2 with two Islands, two Sky Diamonds and two Spellbooks (V2BoundTest): both
     *  Diamonds strand the cost, so the set is refused at its ask and asked again with it in `out`, without an
     *  undo; a Diamond and a Spellbook pay, and the cast stands. */
    @Test
    public void aStrandingImproviseSetIsAskedAgainWithTheSetOut() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 2, p);
        final Card d1 = addCard("Sky Diamond", p);
        final Card d2 = addCard("Sky Diamond", p);
        final Card b1 = addCard("Spellbook", p);
        addCard("Spellbook", p);
        d1.setTapped(false);
        d2.setTapped(false);
        final Card whir = addCardToZone("Whir of Invention", p, ZoneType.Hand);
        final Script script = new Script().play(whir);
        script.on("announceRequirements", null, a -> l(2));
        script.on("chooseCardsForConvokeOrImprovise", null,
                a -> a.out.isEmpty() ? picks(a, e(d1), e(d2)) : picks(a, e(d1), e(b1)));
        final V2Controller c = sit(game, p, script);
        frame(game);

        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertTrue(script.dump(), c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, whir));
        final List<Dec> sets = decs("chooseCardsForConvokeOrImprovise", null);
        AssertJUnit.assertEquals(sets.toString(), 2, sets.size());
        final List<Integer> both = new ArrayList<>(picks(new Seen0(sets.get(0).line).ask(), e(d1), e(d2)));
        both.sort(null);
        AssertJUnit.assertTrue(sets.get(1).line, sets.get(1).line.contains("\"out\":[" + both.toString().replace(" ", "")
                + "]"));
        AssertJUnit.assertEquals("one call refused in place", 1, marks("redo").size());
        AssertJUnit.assertTrue("no undo", marks("undo").isEmpty());
        final Map<String, Integer> n = counters(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("set_strands"));
    }

    /** An ask rebuilt from its record's options, to find places by what they hold. */
    private static final class Seen0 {
        final List<String> opts = new ArrayList<>();

        Seen0(final String line) {
            final int o = line.indexOf(",\"opts\":[") + 9;
            int depth = 0;
            int start = o;
            boolean str = false;
            for (int i = o; i < line.length(); i++) {
                final char ch = line.charAt(i);
                if (str) {
                    if (ch == '\\') {
                        i++;
                    } else if (ch == '"') {
                        str = false;
                    }
                } else if (ch == '"') {
                    str = true;
                } else if (ch == '{' || ch == '[') {
                    if (depth++ == 0) {
                        start = i;
                    }
                } else if (ch == '}' || ch == ']') {
                    if (depth == 0) {
                        break;
                    }
                    if (--depth == 0) {
                        opts.add(line.substring(start, i + 1));
                    }
                }
            }
        }

        V2Ask ask() {
            final V2Ask a = V2Ask.set("x", 0, opts.size());
            a.opts.addAll(opts);
            return a;
        }
    }
}
