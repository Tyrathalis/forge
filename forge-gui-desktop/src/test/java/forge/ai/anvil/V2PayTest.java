package forge.ai.anvil;

import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * The seat pays mana by its own asks (v2 interface, version 5, points 10 and 13 to 16): one ask a source through a
 * real cast, what the bound closes and what it leaves open, life for a Phyrexian part, convoke and delve, an
 * announced X, floating mana, and a source whose own cost is paid inside the payment (registry O-182).
 */
public class V2PayTest extends V2SeatFixture {

    private static final String U = "{\"sy\":\"U\",\"sp\":\"mana\"}";
    private static final String R = "{\"sy\":\"R\",\"sp\":\"mana\"}";
    private static final String B = "{\"sy\":\"B\",\"sp\":\"mana\"}";
    private static final String G = "{\"sy\":\"G\",\"sp\":\"mana\"}";

    private static String generic(final int n) {
        return "{\"num\":" + n + "}";
    }

    // ------------------------------------------------------------------
    // case 2: a payment that must leave a colour for a later part

    /** The payment reads a simple source's unit ahead unless a test turned that off. */
    @org.testng.annotations.AfterMethod
    public void readAheadAgain() {
        V2Pay.ahead = true;
    }

    /** {U}{R} from an Island and a Volcanic Island: the dual land's blue ability would leave no red, and the bound
     *  closes it. The seat is offered the Island and the dual land's red ability, and no other way. */
    @Test
    public void aWayOfTappingADualLandThatStrandsAColourIsNotOffered() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card island = addCard("Island", p);
        final Card volcanic = addCard("Volcanic Island", p);
        final Card goblin = addCardToZone("Goblin Electromancer", p, ZoneType.Hand);
        final Script script = new Script().play(goblin);
        script.on("payManaCost", "source", a -> picks(a, e(volcanic)));
        sit(game, p, script);
        frame(game);
        round(game);

        final List<Seen> pay = script.of("payManaCost", "source");
        AssertJUnit.assertEquals("one payment ask had a choice" + script.dump(), 1, pay.size());
        final Seen first = pay.get(0);
        AssertJUnit.assertEquals("[" + U + "," + R + "]", first.need);
        AssertJUnit.assertEquals("the Island and one way of tapping the dual land: " + first.opts, 2, first.opts.size());
        AssertJUnit.assertTrue(has(first.opts, e(island)));
        final String dual = first.opts.get(find(first.opts, e(volcanic)));
        AssertJUnit.assertTrue("the dual land is offered for red alone: " + dual, dual.contains("Add {R}"));
        AssertJUnit.assertEquals("one", first.form);

        final List<Dec> decs = decs("payManaCost", "source");
        AssertJUnit.assertEquals("two sources, the second forced" + dumpDecs(), 2, decs.size());
        AssertJUnit.assertEquals(decs.get(0).call, decs.get(1).call);
        AssertJUnit.assertEquals(0, decs.get(0).ci);
        AssertJUnit.assertEquals(1, decs.get(1).ci);
        AssertJUnit.assertTrue(decs.get(1).forced);
        AssertJUnit.assertEquals("the red was put on the red part", "[" + U + "]", decs.get(1).need);
        AssertJUnit.assertTrue("a payment ask inside an action carries the action", decs.get(0).act > 0);

        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, goblin));
        AssertJUnit.assertTrue(island.isTapped() && volcanic.isTapped());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals("the blue way of the dual land was closed by the bound: " + n, Integer.valueOf(1),
                n.get("pay_source_closed"));
        AssertJUnit.assertNull(n.get("pay_dead_end"));
        assertCallsConsistent();
    }

    /**
     * {G/W}{W}{W/U} from two Plains and an Island. The engine puts a white mana on {W} first and then on the first
     * hybrid part in its own order, which is {W/U}; the Island then pays nothing of {G/W}. So a second Plains is a
     * wrong pick while {W/U} is unpaid: the Island must go first. Point 15 closes a source when, "with it spent on
     * the part the engine would apply it to", the rest cannot be covered: either the Plains is not offered at
     * that ask, or the cast stands.
     *
     * FAILS, reproduced 12-19 on the dirty tree at b1d42d8011, and disabled so that the class builds. The last
     * assertion fails: at the second ask (need {W/U}{G/W}, the Island and a Plains untapped) the second Plains is
     * offered, the script picks it, the engine puts its white on {W/U}, the Island cannot pay {G/W}, and the cast
     * is undone (counters pay_dead_end=1, undo=1, no pay_source_closed). V2Check.rest tests only that the sources
     * left cover the parts left as a whole, and {G/W}{W/U} is covered by a Plains and an Island; it does not spend
     * the source on the part ManaCostBeingPaid.getPayPriority would take.
     */
    @Test
    public void aSourceTheEngineWouldPutOnTheWrongHybridPartIsNotOfferedOrTheCastStands() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final List<Card> plains = addCards("Plains", 2, p);
        final Card island = addCard("Island", p);
        final Card rigo = addCardToZone("Rigo, Streetwise Mentor", p, ZoneType.Hand);
        final Script script = new Script().play(rigo);
        // the Plains wherever one is offered
        script.on("payManaCost", "source", a -> {
            for (final Card c : plains) {
                if (has(a.opts, e(c))) {
                    return picks(a, e(c));
                }
            }
            return null;
        });
        sit(game, p, script);
        frame(game);
        final String before = state(game);
        round(game);

        final boolean stands = zone(game, rigo) == ZoneType.Stack;
        boolean wrongOffered = false;
        for (final Seen s : script.of("payManaCost", "source")) {
            // an ask at which {W} is paid and both hybrid parts are not: a Plains there strands {G/W}
            if (s.need.contains("W/U") && s.need.contains("G/W") && !s.need.contains("\"sy\":\"W\"")) {
                wrongOffered |= has(s.opts, e(plains.get(0))) || has(s.opts, e(plains.get(1)));
            }
        }
        final Map<String, Integer> n = noStock(game);
        if (!stands) {
            // whatever else, the undo is whole (case 13)
            AssertJUnit.assertEquals("the undone cast left the game as it was" + dumpDecs(), before, state(game));
        }
        AssertJUnit.assertTrue("a Plains was offered while {W/U} and {G/W} were both unpaid, the engine put its mana on"
                + " {W/U}, and the cast was undone with an Island that could have paid {W/U} first: counters " + n
                + script.dump() + dumpDecs(), stands || !wrongOffered);
    }

    /**
     * The colour of a source that makes any colour is asked beneath the payment, and the ask is not bounded:
     * {U}{R} from Birds of Paradise and an Island, the Birds tapped first and blue chosen, leaves red unpaid with
     * an Island. Either blue is not offered there, or the cast stands.
     *
     * FAILS, reproduced 12-19, and disabled so that the class builds. The last assertion fails: the colour ask
     * (chooseColor, its `par` the payment's invocation) offers U and R, the script picks U, {R} is left with an
     * Island, and the cast is undone (pay_dead_end=1, undo=1). The colour ask of a source inside a payment is
     * not held to the parts the rest can still pay.
     */
    @Test
    public void aColourThatStrandsTheRestIsNotOfferedOrTheCastStands() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card birds = ready("Birds of Paradise", p);
        final Card island = addCard("Island", p);
        final Card goblin = addCardToZone("Goblin Electromancer", p, ZoneType.Hand);
        final Script script = new Script().play(goblin);
        script.on("payManaCost", "source", a -> has(a.opts, e(birds)) ? picks(a, e(birds)) : null);
        script.on("chooseColor", null, a -> has(a.opts, "\"sy\":\"U\"") ? picks(a, "\"sy\":\"U\"") : null);
        sit(game, p, script);
        frame(game);
        final String before = state(game);
        round(game);

        final boolean stands = zone(game, goblin) == ZoneType.Stack;
        final List<Seen> colour = script.of("chooseColor", null);
        boolean blueOffered = false;
        for (final Seen s : colour) {
            blueOffered |= has(s.opts, "\"sy\":\"U\"");
        }
        final Map<String, Integer> n = noStock(game);
        if (!colour.isEmpty()) {
            final List<Dec> pay = decs("payManaCost", "source");
            final List<Dec> col = decs("chooseColor", null);
            AssertJUnit.assertEquals("the colour is asked inside the payment's invocation" + dumpDecs(),
                    pay.get(0).call, col.get(0).par);
            AssertJUnit.assertTrue("and is an invocation of its own", col.get(0).call != pay.get(0).call);
        }
        if (!stands) {
            AssertJUnit.assertEquals("the undone cast left the game as it was" + dumpDecs(), before, state(game));
            AssertJUnit.assertFalse(birds.isTapped() || island.isTapped());
        }
        AssertJUnit.assertTrue("blue was offered for the Birds with an Island left to pay {R}, and the cast was undone:"
                + " counters " + n + script.dump(), stands || !blueOffered);
    }

    /** What the two cases above come to when the wrong pick is made: the payment reaches no source inside the
     *  action, the action is undone whole, its option is closed and the seat is asked again without it
     *  (case 13). */
    @Test
    public void aPaymentThatDeadEndsInsideAnActionIsUndoneAndItsOptionClosed() {
        V2Pay.ahead = false;     // the pick that strands the rest is offered, as before the payment read ahead
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card birds = ready("Birds of Paradise", p);
        final Card island = addCard("Island", p);
        final Card goblin = addCardToZone("Goblin Electromancer", p, ZoneType.Hand);
        final Script script = new Script().play(goblin).play(goblin);
        script.on("payManaCost", "source", a -> has(a.opts, e(birds)) ? picks(a, e(birds)) : null);
        script.on("chooseColor", null, a -> has(a.opts, "\"sy\":\"U\"") ? picks(a, "\"sy\":\"U\"") : null);
        final V2Controller c = sit(game, p, script);
        frame(game);
        final String before = state(game);
        final String statics = AnvilUndo.staticsText();
        round(game);

        if (zone(game, goblin) == ZoneType.Stack) {
            throw new org.testng.SkipException("the wrong colour is no longer offered, or the payment recovers");
        }
        AssertJUnit.assertEquals(before, state(game));
        AssertJUnit.assertEquals(statics, AnvilUndo.staticsText());
        AssertJUnit.assertFalse(birds.isTapped() || island.isTapped());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        AssertJUnit.assertSame(c, p.getController());
        AssertJUnit.assertEquals("one undo mark" + dumpDecs(), 1, marks("undo").size());
        AssertJUnit.assertEquals(0, marks("commit").size());
        // the seat was asked again, and the cast was not among what it was offered: the script's second play of the
        // same card found no option, and the only priority ask put to it is the first
        int priority = 0;
        for (final Seen s : script.seen) {
            priority += s.priority ? 1 : 0;
        }
        AssertJUnit.assertEquals("the second priority ask held the pass alone and was not put" + script.dump(), 1,
                priority);
        final List<String> asks = records("dec");
        final String last = asks.get(asks.size() - 1);
        AssertJUnit.assertTrue("the ask after the undo is the pass alone: " + new Dec(last).line,
                last.contains("\"skip\":\"pass_only\"") && !last.contains(e(goblin) + "}"));
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("pay_dead_end"));
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("undo"));
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // case 3: a Phyrexian part

    @Test
    public void aPhyrexianPartIsPaidWithLife() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card mountain = addCard("Mountain", p);
        final Card skirge = addCardToZone("Vault Skirge", p, ZoneType.Hand);
        final Script script = new Script().play(skirge);
        script.on("payManaCost", "source", a -> has(a.opts, "\"lit\":\"life\"") ? picks(a, "\"lit\":\"life\"") : null);
        sit(game, p, script);
        frame(game);
        final int life = p.getLife();
        round(game);

        final List<Seen> pay = script.of("payManaCost", "source");
        AssertJUnit.assertEquals(script.dump(), 1, pay.size());
        AssertJUnit.assertEquals("[{\"sy\":\"B/P\",\"sp\":\"mana\"}," + generic(1) + "]", pay.get(0).need);
        AssertJUnit.assertEquals("the Mountain and life: " + pay.get(0).opts, 2, pay.get(0).opts.size());
        AssertJUnit.assertTrue(has(pay.get(0).opts, e(mountain)));
        final List<Dec> decs = decs("payManaCost", "source");
        AssertJUnit.assertEquals(dumpDecs(), 2, decs.size());
        AssertJUnit.assertEquals("[" + generic(1) + "]", decs.get(1).need);
        AssertJUnit.assertTrue("life is no option once no Phyrexian part is left", decs.get(1).forced);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, skirge));
        AssertJUnit.assertEquals(life - 2, p.getLife());
        AssertJUnit.assertTrue(mountain.isTapped());
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void aPhyrexianPartIsPaidWithMana() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card mountain = addCard("Mountain", p);
        final Card swamp = addCard("Swamp", p);
        final Card skirge = addCardToZone("Vault Skirge", p, ZoneType.Hand);
        final Script script = new Script().play(skirge);
        script.on("payManaCost", "source", a -> has(a.opts, e(swamp)) ? picks(a, e(swamp)) : null);
        sit(game, p, script);
        frame(game);
        final int life = p.getLife();
        round(game);

        final List<Seen> pay = script.of("payManaCost", "source");
        AssertJUnit.assertEquals(script.dump(), 1, pay.size());
        AssertJUnit.assertEquals("the two lands and life: " + pay.get(0).opts, 3, pay.get(0).opts.size());
        final List<Dec> decs = decs("payManaCost", "source");
        AssertJUnit.assertEquals(dumpDecs(), 2, decs.size());
        AssertJUnit.assertEquals("black mana goes to the Phyrexian part before the generic one", "[" + generic(1) + "]",
                decs.get(1).need);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, skirge));
        AssertJUnit.assertEquals(life, p.getLife());
        AssertJUnit.assertTrue(mountain.isTapped() && swamp.isTapped());
        noStock(game);
    }

    /** Life is an option only while the seat can pay it with what it has already chosen to pay: at 3 life the
     *  first Phyrexian part of a Dismember may be paid with life and the second may not. */
    @Test
    public void lifeIsNoOptionOnceTheLifeChosenLeavesTooLittle() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCard("Swamp", p);
        addCard("Mountain", p);
        final Card giant = addCard("Hill Giant", opp);
        final Card dismember = addCardToZone("Dismember", p, ZoneType.Hand);
        p.setLife(3, null);
        final Script script = new Script().play(dismember);
        script.on("chooseTargetsFor", "target", a -> picks(a, e(giant)));
        script.on("payManaCost", "source", a -> has(a.opts, "\"lit\":\"life\"") ? picks(a, "\"lit\":\"life\"") : null);
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, dismember));
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertTrue("life is offered for the first part: " + pay.get(0).line,
                pay.get(0).line.contains("{\"id\":{\"lit\":\"life\"}}"));
        for (int i = 1; i < pay.size(); i++) {
            AssertJUnit.assertFalse("life is offered a second time at 3 life: " + pay.get(i).line,
                    pay.get(i).line.contains("{\"id\":{\"lit\":\"life\"}}"));
        }
        AssertJUnit.assertEquals("one part was paid with life", 1, p.getLife());
        AssertJUnit.assertEquals(2, tapped(p, "Swamp") + tapped(p, "Mountain"));
        noStock(game);
        assertCallsConsistent();
    }

    /** At 1 life no Phyrexian part is paid with life: the lands are the only options. */
    @Test
    public void lifeIsNoOptionAtOneLife() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Swamp", p);
        addCard("Mountain", p);
        final Card skirge = addCardToZone("Vault Skirge", p, ZoneType.Hand);
        p.setLife(1, null);
        final Script script = new Script().play(skirge);
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, skirge));
        for (final Dec d : decs("payManaCost", "source")) {
            AssertJUnit.assertFalse(d.line, d.line.contains("\"lit\":\"life\""));
        }
        AssertJUnit.assertEquals(1, p.getLife());
        noStock(game);
    }

    // ------------------------------------------------------------------
    // case 4: convoke and delve

    @Test
    public void convokeLowersWhatIsPaid() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final List<Card> bears = addCards("Grizzly Bears", 3, p);
        final List<Card> forests = addCards("Forest", 4, p);
        final Card wurm = addCardToZone("Siege Wurm", p, ZoneType.Hand);
        final Script script = new Script().play(wurm);
        sit(game, p, script);
        frame(game);
        round(game);

        // four Forests pay four of seven, so only a set of all three creatures completes the payment (interface
        // version 6, point 3): the set is the least and the most, and the ask is forced
        AssertJUnit.assertTrue(script.dump(), script.of("chooseCardsForConvokeOrImprovise", null).isEmpty());
        final List<Dec> convoke = decs("chooseCardsForConvokeOrImprovise", null);
        AssertJUnit.assertEquals(dumpDecs(), 1, convoke.size());
        AssertJUnit.assertEquals("set", convoke.get(0).form);
        AssertJUnit.assertEquals(3, (int) convoke.get(0).min);
        AssertJUnit.assertEquals(3, (int) convoke.get(0).max);
        AssertJUnit.assertTrue(convoke.get(0).forced);
        AssertJUnit.assertEquals("the set's ask carries what the cost needs before it",
                "[" + G + "," + G + "," + generic(5) + "]", convoke.get(0).need);
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals("four lands pay what three creatures left of seven" + dumpDecs(), 4, pay.size());
        AssertJUnit.assertEquals("two green and one generic were convoked", "[" + generic(4) + "]", pay.get(0).need);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, wurm));
        for (final Card b : bears) {
            AssertJUnit.assertTrue(b.isTapped());
        }
        for (final Card f : forests) {
            AssertJUnit.assertTrue(f.isTapped());
        }
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void delveLowersWhatIsPaid() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final List<Card> swamps = addCards("Swamp", 2, p);
        final List<Card> grave = new java.util.ArrayList<>();
        for (int i = 0; i < 5; i++) {
            grave.add(addCardToZone("Grizzly Bears", p, ZoneType.Graveyard));
        }
        final Card angler = addCardToZone("Gurmag Angler", p, ZoneType.Hand);
        final Script script = new Script().play(angler);
        sit(game, p, script);
        frame(game);
        round(game);

        // two Swamps pay two of seven, so only all five cards delved complete the payment (point 3): forced
        final List<Dec> delve = decs("chooseCardsToDelve", null);
        AssertJUnit.assertEquals(dumpDecs(), 1, delve.size());
        AssertJUnit.assertEquals(5, (int) delve.get(0).min);
        AssertJUnit.assertEquals("as many as the graveyard holds and the generic part takes", 5, (int) delve.get(0).max);
        AssertJUnit.assertTrue(delve.get(0).forced);
        AssertJUnit.assertEquals("[" + B + "," + generic(6) + "]", delve.get(0).need);
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals(dumpDecs(), 2, pay.size());
        AssertJUnit.assertEquals("[" + B + "," + generic(1) + "]", pay.get(0).need);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, angler));
        for (final Card g : grave) {
            AssertJUnit.assertEquals(ZoneType.Exile, zone(game, g));
        }
        for (final Card s : swamps) {
            AssertJUnit.assertTrue(s.isTapped());
        }
        noStock(game);
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // case 5: an X spell

    /** Blaze with three Mountains and a source of two: X runs to 4, and X at 4 is paid. */
    private void blazeAtTheMost(final String two, final int most) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Mountain", 3, p);
        final Card big = addCard(two, p);
        final Card blaze = addCardToZone("Blaze", p, ZoneType.Hand);
        final Script script = new Script().play(blaze);
        script.on("announceRequirements", null, a -> List.of(a.hi));
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        // the two-mana source last, so that every order of sources is not the easy one
        script.on("payManaCost", "source", a -> has(a.opts, e(big)) && a.opts.size() > 1
                ? List.of(find(a.opts, e(big)) == 0 ? 1 : 0) : null);
        sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        round(game);

        final List<Seen> x = script.of("announceRequirements", null);
        AssertJUnit.assertEquals(script.dump(), 1, x.size());
        AssertJUnit.assertEquals("number", x.get(0).form);
        AssertJUnit.assertEquals("X", x.get(0).q);
        AssertJUnit.assertEquals(0, x.get(0).lo);
        AssertJUnit.assertEquals("five mana less the red part", most, x.get(0).hi);
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals("[" + R + "," + generic(most) + "]", pay.get(0).need);
        AssertJUnit.assertEquals("X at its most is paid" + dumpDecs(), ZoneType.Stack, zone(game, blaze));
        resolve(game);
        AssertJUnit.assertEquals(life - most, opp.getLife());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("x_bound"));
        assertCallsConsistent();
    }

    /** Interface version 6, point 6: an announcement the answerer faults on goes to the heuristic, which announces
     *  nothing for Blaze and so cancels the cast. The fault's row holds no number (at version 5 it held the least
     *  of the range for a cast that was cancelled), and the cast is undone. */
    @Test
    public void aFaultedAnnouncementTheHeuristicCancelsWritesNoNumber() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 3, p);
        final Card blaze = addCardToZone("Blaze", p, ZoneType.Hand);
        final Script script = new Script().play(blaze);
        script.on("announceRequirements", null, a -> FAULT);
        sit(game, p, script);
        frame(game);
        final String before = state(game);
        round(game);
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, blaze));
        AssertJUnit.assertEquals(before, state(game));
        final List<Dec> x = decs("announceRequirements", null);
        AssertJUnit.assertEquals(dumpDecs(), 1, x.size());
        final String ret = ret(x.get(0).s);
        AssertJUnit.assertEquals(ret, "fault", str(ret, "by"));
        AssertJUnit.assertNull("no number for a cancelled announcement: " + ret, num(ret, "num"));
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1),
                n.get("number_none:announceRequirements(SpellAbility,int,int,String)"));
        assertCallsConsistent();
    }

    /** Interface version 6, point 6 (O-189): Reflecting Pool beside an Island and a Mountain reflects blue and red,
     *  and a payment of {G}{U} with Llanowar Elves for the green can use its blue alone, so it is asked no red; at
     *  version 5 its menu was every type it could reflect, and a red so picked was wasted. */
    @Test
    public void aReflectedLandIsAskedOnlyWhatThePaymentCanUse() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card pool = addCard("Reflecting Pool", p);
        addCard("Island", p);
        addCard("Mountain", p);
        final Card elves = addCard("Llanowar Elves", p);
        elves.setSickness(false);
        final Card oracle = addCardToZone("Coiling Oracle", p, ZoneType.Hand);
        final Script script = new Script().play(oracle);
        script.on("payManaCost", "source", a -> has(a.opts, e(pool)) ? picks(a, e(pool))
                : has(a.opts, e(elves)) ? picks(a, e(elves)) : null);
        script.on("chooseColor", null, a -> has(a.opts, "\"sy\":\"R\"") ? picks(a, "\"sy\":\"R\"") : null);
        sit(game, p, script);
        frame(game);
        round(game);
        for (final Seen s : script.of("chooseColor", null)) {
            AssertJUnit.assertFalse("the pool offered red: " + script.dump(), has(s.opts, "\"sy\":\"R\""));
        }
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, oracle));
        AssertJUnit.assertTrue(script.dump() + dumpDecs(), pool.isTapped());
        AssertJUnit.assertTrue("the Elves made the green", elves.isTapped());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        noStock(game);
        assertCallsConsistent();
    }

    /** X at its least: a Blaze for 0 is paid with its red part alone. */
    @Test
    public void anXSpellIsPaidAtItsLeast() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Mountain", 3, p);
        final Card blaze = addCardToZone("Blaze", p, ZoneType.Hand);
        final Script script = new Script().play(blaze);
        script.on("announceRequirements", null, a -> List.of(a.lo));
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        round(game);
        final List<Seen> x = script.of("announceRequirements", null);
        AssertJUnit.assertEquals(0, x.get(0).lo);
        AssertJUnit.assertEquals(2, x.get(0).hi);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, blaze));
        AssertJUnit.assertEquals(1, tapped(p, "Mountain"));
        AssertJUnit.assertEquals("[" + R + "]", decs("payManaCost", "source").get(0).need);
        resolve(game);
        AssertJUnit.assertEquals(life, opp.getLife());
        noStock(game);
        assertCallsConsistent();
    }

    @Test
    public void anXSpellIsPaidAtItsMostWithASolRing() {
        blazeAtTheMost("Sol Ring", 4);
    }

    @Test
    public void anXSpellIsPaidAtItsMostWithAnAncientTomb() {
        blazeAtTheMost("Ancient Tomb", 4);
    }

    /**
     * The most X an ask offers is never below what can be paid. Beside a Goblin Electromancer a Blaze costs {1}
     * less, so three Mountains pay X = 3 ({3}{R} less {1}). The second half is the proof that 3 can be paid: an
     * answerer is not held to an ask's range in process, the script announces 3 whatever the range, and the engine
     * takes the cast.
     *
     * FAILS, reproduced 12-19, and disabled so that the class builds. The last assertion fails with "X = 3 can be
     * paid and the ask offered at most 2": both arms pass their own assertions (X = 2 is paid; X = 3 announced
     * past the range is paid by the three Mountains and the opponent loses 3), and the ask's maximum was 2.
     * V2Controller.announceRequirements adds (reach - need) / X's count to the least X, with `need` read at
     * the least X, where a reduction of {1} has no generic part to come off.
     */
    @Test
    public void theMostXOfferedIsNotBelowWhatACostReductionLetsTheSeatPay() {
        int offered = -1;
        for (int arm = 0; arm < 2; arm++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final Player opp = oppOf(game);
            addCards("Mountain", 3, p);
            addCard("Goblin Electromancer", p);
            final Card blaze = addCardToZone("Blaze", p, ZoneType.Hand);
            final Script script = new Script().play(blaze);
            final boolean beyond = arm == 1;
            script.on("announceRequirements", null, a -> List.of(beyond ? 3 : a.hi));
            script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
            sit(game, p, script);
            frame(game);
            final int life = opp.getLife();
            round(game);
            final List<Seen> x = script.of("announceRequirements", null);
            AssertJUnit.assertEquals(script.dump(), 1, x.size());
            if (arm == 0) {
                offered = x.get(0).hi;
                AssertJUnit.assertEquals("X at the most offered is paid", ZoneType.Stack, zone(game, blaze));
            } else {
                AssertJUnit.assertEquals("X = 3 is paid by three Mountains beside the Electromancer" + dumpDecs(),
                        ZoneType.Stack, zone(game, blaze));
                resolve(game);
                AssertJUnit.assertEquals(life - 3, opp.getLife());
            }
            closeFrame();
        }
        AssertJUnit.assertTrue("X = 3 can be paid and the ask offered at most " + offered, offered >= 3);
    }

    // ------------------------------------------------------------------
    // case 9: registry O-182

    /** Mana that may not be spent on the spell pays what a source costs to activate. The Artificer's mana casts no
     *  creature spell; it pays the {1} of Shimmering Grotto, whose green pays for Llanowar Elves. */
    @Test
    public void restrictedManaPaysAFilterLandsCostAndTheLandPaysTheSpell() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card artificer = ready("Automated Artificer", p);
        final Card grotto = addCard("Shimmering Grotto", p);
        final Card elves = addCardToZone("Llanowar Elves", p, ZoneType.Hand);
        final Script script = new Script().play(elves);
        sit(game, p, script);
        frame(game);
        round(game);

        boolean offered = false;
        for (final Seen s : script.seen) {
            offered |= s.priority && s.got != null && s.got.get(0) > 0;
        }
        AssertJUnit.assertTrue("the listing leaves the cast open and the seat plays it" + script.dump() + dumpDecs(),
                offered);
        AssertJUnit.assertEquals("the cast stands" + dumpDecs(), ZoneType.Stack, zone(game, elves));
        AssertJUnit.assertTrue(artificer.isTapped());
        AssertJUnit.assertTrue(grotto.isTapped());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals("the spell's payment and the land's" + dumpDecs(), 2, pay.size());
        final Dec outer = pay.get(0);
        final Dec inner = pay.get(1);
        AssertJUnit.assertEquals("[" + G + "]", outer.need);
        AssertJUnit.assertTrue(outer.line, outer.line.contains(e(grotto) + "}") && !outer.line.contains(e(artificer) + "}"));
        AssertJUnit.assertEquals("[" + generic(1) + "]", inner.need);
        AssertJUnit.assertTrue(inner.line, inner.line.contains(e(artificer) + "}"));
        AssertJUnit.assertTrue("the land's payment is an invocation of its own", inner.call != outer.call);
        AssertJUnit.assertEquals("made inside the spell's", outer.call, inner.par);
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertNull(n.toString(), n.get("pay_dead_end"));
        assertCallsConsistent();
        resolve(game);
        AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, elves));
    }

    // ------------------------------------------------------------------
    // beyond the list

    /** Mana left in the pool by a source that makes two is an option of the next payment, by its colour. */
    @Test
    public void floatingManaIsAnOptionByItsColour() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card ring = addCard("Sol Ring", p);
        final Card mountain = addCard("Mountain", p);
        final Card first = addCardToZone("Sol Ring", p, ZoneType.Hand);
        final Card second = addCardToZone("Incinerate", p, ZoneType.Hand);
        final Script script = new Script().play(first).play(second);
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        script.on("payManaCost", "source", a -> has(a.opts, e(ring)) ? picks(a, e(ring))
                : has(a.opts, "\"sy\":\"C\"") ? picks(a, "\"sy\":\"C\"") : null);
        sit(game, p, script);
        frame(game);
        round(game);

        final List<Seen> pay = script.of("payManaCost", "source");
        AssertJUnit.assertEquals(script.dump() + dumpDecs() + counters(game), 2, pay.size());
        AssertJUnit.assertEquals("the ring and the land: " + pay.get(0).opts, 2, pay.get(0).opts.size());
        AssertJUnit.assertEquals("the floating mana and the land: " + pay.get(1).opts, 2, pay.get(1).opts.size());
        AssertJUnit.assertTrue(pay.get(1).opts.toString(),
                pay.get(1).opts.contains("{\"id\":{\"sy\":\"C\",\"sp\":\"mana\"}}"));
        AssertJUnit.assertEquals("[" + R + "," + generic(1) + "]", pay.get(1).need);
        final List<Dec> decs = decs("payManaCost", "source");
        AssertJUnit.assertEquals("the floating mana, then the land forced" + dumpDecs(), 3, decs.size());
        AssertJUnit.assertEquals("the colourless mana went to the generic part", "[" + R + "]", decs.get(2).need);
        AssertJUnit.assertTrue(decs.get(2).forced);
        AssertJUnit.assertEquals(2, game.getStack().size());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        AssertJUnit.assertTrue(ring.isTapped());
        AssertJUnit.assertTrue(mountain.isTapped());
        noStock(game);
        assertCallsConsistent();
    }

    /** Floating mana that only an artifact spell may spend: a Mishra's Workshop casts a Sol Ring and leaves two.
     *  They are no option of an instant's payment, and they are an option of the next artifact spell's. */
    @Test
    public void restrictedFloatingManaIsAnOptionOnlyOfWhatItMayPay() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card workshop = addCard("Mishra's Workshop", p);
        final List<Card> mountains = addCards("Mountain", 2, p);
        final Card ring = addCardToZone("Sol Ring", p, ZoneType.Hand);
        final Card incinerate = addCardToZone("Incinerate", p, ZoneType.Hand);
        final Card second = addCardToZone("Sol Ring", p, ZoneType.Hand);
        final Script script = new Script().play(ring).play(incinerate).play(second);
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        script.on("payManaCost", "source", a -> has(a.opts, e(workshop)) ? picks(a, e(workshop))
                : has(a.opts, "\"sy\":\"C\"") ? picks(a, "\"sy\":\"C\"") : null);
        sit(game, p, script);
        frame(game);
        for (int i = 0; i < 8 && zone(game, second) == ZoneType.Hand; i++) {
            round(game);
        }
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, second));
        AssertJUnit.assertEquals(ZoneType.Graveyard, zone(game, incinerate));
        AssertJUnit.assertTrue(workshop.isTapped() && mountains.get(0).isTapped() && mountains.get(1).isTapped());
        AssertJUnit.assertEquals("one of the Workshop's three is left", 1, p.getManaPool().totalMana());
        final String floating = "{\"id\":{\"sy\":\"C\",\"sp\":\"mana\"}}";
        int at = 0;
        for (final Dec d : decs("payManaCost", "source")) {
            final boolean offered = d.line.substring(0, d.line.indexOf("\"host\":")).contains(floating);
            final String host = num(d.line, "host");
            if (host.equals(String.valueOf(incinerate.getId()))) {
                AssertJUnit.assertFalse("an instant is offered mana only an artifact spell may spend: " + d.line,
                        offered);
                at |= 1;
            } else if (host.equals(String.valueOf(second.getId()))) {
                AssertJUnit.assertTrue("the second artifact spell is offered the floating mana: " + d.line, offered);
                at |= 2;
            }
        }
        AssertJUnit.assertEquals("both payments were asked" + dumpDecs(), 3, at);
        noStock(game);
        assertCallsConsistent();
    }

    /** A creature that came this turn makes no mana: the listing counts none of it, and a cast that needs it is
     *  not offered. */
    @Test
    public void aSummoningSickCreatureIsNotCountedByTheListing() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card elves = addCard("Llanowar Elves", p);
        elves.setSickness(true);
        final Card forest = addCard("Forest", p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final Script script = new Script().play(bears);
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals("one Forest does not cast it, and the cast is not offered" + script.dump(),
                ZoneType.Hand, zone(game, bears));
        AssertJUnit.assertTrue("the seat is put no ask", script.seen.isEmpty());
        AssertJUnit.assertFalse(forest.isTapped() || elves.isTapped());
        noStock(game);
    }

    /** And it is no source of a payment: with two Forests beside it the payment's asks offer the Forests alone. */
    @Test
    public void aSummoningSickCreatureIsNoSourceOfAPayment() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card elves = addCard("Llanowar Elves", p);
        elves.setSickness(true);
        final List<Card> forests = addCards("Forest", 2, p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final Script script = new Script().play(bears);
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, bears));
        AssertJUnit.assertTrue(forests.get(0).isTapped() && forests.get(1).isTapped());
        AssertJUnit.assertFalse(elves.isTapped());
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals(dumpDecs(), 2, pay.size());
        for (final Dec d : pay) {
            AssertJUnit.assertFalse("the sick creature is offered: " + d.line, d.line.contains(e(elves) + "}"));
            AssertJUnit.assertTrue("two alike Forests are one option, and the ask is forced: " + d.line, d.forced);
        }
        noStock(game);
    }

    /** A mana ability with a cost that is not mana, picked inside a payment: a Treasure is sacrificed. */
    @Test
    public void aTreasureIsSacrificedInsideAPayment() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        final Card treasure = addToken("c_a_treasure_sac", p);
        final Card shock = addCardToZone("Shock", p, ZoneType.Hand);
        final Script script = new Script().play(shock);
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, shock));
        AssertJUnit.assertFalse("the Treasure is gone",
                p.getCardsIn(ZoneType.Battlefield).contains(treasure));
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        resolve(game);
        AssertJUnit.assertEquals(life - 2, opp.getLife());
        noStock(game);
        assertCallsConsistent();
    }

    /**
     * An ability that makes mana and draws a card is no mana ability (CR 605.1a, and the engine's
     * {@code isManaAbility}): a Chromatic Sphere is no source inside a payment, the listing does not count it, and
     * the seat plays it at priority. Its {1} is a payment of the seat's, its colour an ask at resolution, and the
     * mana it leaves floating then casts a Llanowar Elves.
     */
    @Test
    public void anAbilityThatMakesManaAndDrawsIsPlayedAtPriorityAndItsManaFloats() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card mountain = addCard("Mountain", p);
        final Card sphere = addCard("Chromatic Sphere", p);
        addCardToZone("Hill Giant", p, ZoneType.Library);
        final Card elves = addCardToZone("Llanowar Elves", p, ZoneType.Hand);
        final Script script = new Script().play(sphere).play(elves);
        script.on("chooseColor", null, a -> picks(a, "\"sy\":\"G\""));
        sit(game, p, script);
        frame(game);
        for (int i = 0; i < 6 && zone(game, elves) != ZoneType.Stack; i++) {
            round(game);
        }
        final Seen first = script.seen.get(0);
        AssertJUnit.assertTrue("the cast is not offered while the green is not made: " + first,
                first.priority && !has(first.opts, e(elves)) && has(first.opts, e(sphere)));
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, elves));
        AssertJUnit.assertTrue(mountain.isTapped());
        AssertJUnit.assertEquals(ZoneType.Graveyard, zone(game, sphere));
        AssertJUnit.assertEquals("the Sphere's card was drawn", 1, p.getCardsIn(ZoneType.Hand).size());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals("the Sphere's payment and the spell's" + dumpDecs(), 2, pay.size());
        AssertJUnit.assertEquals("[" + generic(1) + "]", pay.get(0).need);
        AssertJUnit.assertTrue(pay.get(0).line, pay.get(0).line.contains(e(mountain) + "}"));
        AssertJUnit.assertEquals("[" + G + "]", pay.get(1).need);
        AssertJUnit.assertTrue("the floating green alone: " + pay.get(1).line, pay.get(1).forced
                && pay.get(1).line.contains("\"opts\":[{\"id\":{\"sy\":\"G\",\"sp\":\"mana\"}}]"));
        final List<Seen> colour = script.of("chooseColor", null);
        AssertJUnit.assertEquals(script.dump(), 1, colour.size());
        AssertJUnit.assertEquals("every colour: " + colour.get(0).opts, 5, colour.get(0).opts.size());
        noStock(game);
        assertCallsConsistent();
    }

    /** A filter land paid by another land: a Mountain pays the {1} of Shimmering Grotto, whose green pays for a
     *  Llanowar Elves. The cast is offered, and the land's payment is an invocation inside the spell's. */
    @Test
    public void aFilterLandPaidByAnotherLandPaysAColour() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card mountain = addCard("Mountain", p);
        final Card grotto = addCard("Shimmering Grotto", p);
        final Card elves = addCardToZone("Llanowar Elves", p, ZoneType.Hand);
        final Script script = new Script().play(elves);
        script.on("chooseColor", null, a -> has(a.opts, "\"sy\":\"G\"") ? picks(a, "\"sy\":\"G\"") : null);
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs() + counters(game), ZoneType.Stack, zone(game, elves));
        AssertJUnit.assertTrue(mountain.isTapped() && grotto.isTapped());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals(dumpDecs(), 2, pay.size());
        AssertJUnit.assertEquals("[" + G + "]", pay.get(0).need);
        AssertJUnit.assertTrue("the Grotto's filter alone pays green: " + pay.get(0).line,
                pay.get(0).line.contains(e(grotto) + "}") && !pay.get(0).line.contains(e(mountain) + "}"));
        AssertJUnit.assertEquals("[" + generic(1) + "]", pay.get(1).need);
        AssertJUnit.assertEquals(pay.get(0).call, pay.get(1).par);
        noStock(game);
        assertCallsConsistent();
    }

    /** A source whose one activation makes two colours and costs {1}: an Izzet Signet paid by a Mountain pays
     *  {U}{R}, both parts by the one activation. */
    @Test
    public void aSignetPaidByALandPaysTwoColouredParts() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card mountain = addCard("Mountain", p);
        final Card signet = addCard("Izzet Signet", p);
        final Card goblin = addCardToZone("Goblin Electromancer", p, ZoneType.Hand);
        final Script script = new Script().play(goblin);
        script.on("payManaCost", "source", a -> has(a.opts, e(signet)) ? picks(a, e(signet)) : null);
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs() + counters(game), ZoneType.Stack, zone(game, goblin));
        AssertJUnit.assertTrue(mountain.isTapped() && signet.isTapped());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals("[" + U + "," + R + "]", pay.get(0).need);
        AssertJUnit.assertEquals("the spell's ask, and the Signet's forced" + dumpDecs(), 2, pay.size());
        AssertJUnit.assertEquals(pay.get(0).call, pay.get(1).par);
        noStock(game);
        assertCallsConsistent();
    }

    /**
     * On the same board the Mountain's red is wanted for the Signet's {1}: tapped for the spell's {R} it leaves
     * {U} with a Signet nothing can pay for. Either the Mountain is not offered for the spell, or the cast stands.
     *
     * FAILS, reproduced 12-19, and disabled so that the class builds. The last assertion fails: the first ask
     * (need {U}{R}) offers the Mountain beside the Signet, the script picks the Mountain, and the cast is undone.
     * V2Check.rest counts the Signet's units as there to cover {U} without taking what the Signet costs from
     * the sources left.
     */
    @Test
    public void aLandWantedForASourcesOwnCostIsNotOfferedOrTheCastStands() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card mountain = addCard("Mountain", p);
        addCard("Izzet Signet", p);
        final Card goblin = addCardToZone("Goblin Electromancer", p, ZoneType.Hand);
        final Script script = new Script().play(goblin);
        script.on("payManaCost", "source", a -> has(a.opts, e(mountain)) ? picks(a, e(mountain)) : null);
        sit(game, p, script);
        frame(game);
        final String before = state(game);
        round(game);
        final boolean stands = zone(game, goblin) == ZoneType.Stack;
        boolean offered = false;
        for (final Seen s : script.of("payManaCost", "source")) {
            offered |= s.need.equals("[" + U + "," + R + "]") && has(s.opts, e(mountain));
        }
        final Map<String, Integer> n = noStock(game);
        if (!stands) {
            AssertJUnit.assertEquals("the undone cast left the game as it was" + dumpDecs(), before, state(game));
        }
        AssertJUnit.assertTrue("the Mountain was offered for {U}{R} beside a Signet it alone could pay for, and the"
                + " cast was undone: counters " + n + script.dump() + dumpDecs(), stands || !offered);
    }

    /** The creature that pays is the spell's own target: Llanowar Elves taps for a Giant Growth on itself. */
    @Test
    public void aCreatureThatIsTheTargetPaysForTheSpell() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card elves = ready("Llanowar Elves", p);
        final Card growth = addCardToZone("Giant Growth", p, ZoneType.Hand);
        final Script script = new Script().play(growth);
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, growth));
        AssertJUnit.assertTrue(elves.isTapped());
        resolve(game);
        AssertJUnit.assertEquals(4, elves.getNetPower());
        noStock(game);
    }

    /** A cost of three parts that are each two generic or one red, with two Mountains and two Islands: red pays
     *  two parts, and the third takes both Islands. */
    @Test
    public void aTwoOrColouredPartIsPaidWithTwoOfAnotherColour() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Mountain", 2, p);
        addCards("Island", 2, p);
        final Card javelin = addCardToZone("Flame Javelin", p, ZoneType.Hand);
        final Script script = new Script().play(javelin);
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        sit(game, p, script);
        frame(game);
        final int life = opp.getLife();
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, javelin));
        AssertJUnit.assertEquals(4, tapped(p, "Mountain") + tapped(p, "Island"));
        resolve(game);
        AssertJUnit.assertEquals(life - 4, opp.getLife());
        noStock(game);
        assertCallsConsistent();
    }

    /** The same cost with two Mountains and one Island cannot be paid: a part that is two generic or one coloured
     *  takes one unit of its colour or two of any type, so the listing's bound closes the cast (interface version
     *  6, point 6; at version 5 it counted the part as one unit, and the cast was offered, reached no source and
     *  was undone). Nothing is tapped and nothing is undone. */
    @Test
    public void aTwoOrColouredCostOneUnitShortIsClosed() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 2, p);
        addCards("Island", 1, p);
        final Card javelin = addCardToZone("Flame Javelin", p, ZoneType.Hand);
        final Script script = new Script().play(javelin);
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        sit(game, p, script);
        frame(game);
        final String before = state(game);
        round(game);
        AssertJUnit.assertEquals("three lands do not pay it" + dumpDecs(), ZoneType.Hand, zone(game, javelin));
        AssertJUnit.assertEquals(before, state(game));
        AssertJUnit.assertEquals(0, tapped(p, "Mountain") + tapped(p, "Island"));
        AssertJUnit.assertEquals(0, marks("undo").size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertNull(n.toString(), n.get("pay_dead_end"));
        AssertJUnit.assertNull(n.toString(), n.get("undo"));
        assertCallsConsistent();
    }

    /** An alternative cost that is no mana: Gush by returning two of three Islands. */
    @Test
    public void anAlternativeCostIsPaidByItsOwnAsks() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final List<Card> islands = addCards("Island", 3, p);
        addCardToZone("Hill Giant", p, ZoneType.Library);
        addCardToZone("Hill Giant", p, ZoneType.Library);
        final Card gush = addCardToZone("Gush", p, ZoneType.Hand);
        final Script script = new Script().play(gush, "AltCost");
        script.on("getCostDecisionMaker", null, a -> picks(a, e(islands.get(1)), e(islands.get(2))));
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, gush));
        AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, islands.get(0)));
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, islands.get(1)));
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, islands.get(2)));
        AssertJUnit.assertFalse("no Island was tapped for it", islands.get(0).isTapped());
        final List<Seen> cost = script.of("getCostDecisionMaker", null);
        AssertJUnit.assertEquals(1, cost.size());
        AssertJUnit.assertEquals("CostReturn.cards", cost.get(0).step);
        AssertJUnit.assertEquals(2, cost.get(0).min);
        AssertJUnit.assertEquals(2, cost.get(0).max);
        noStock(game);
        assertCallsConsistent();
    }

    /** A snow part is paid by a snow source: the Snow-Covered Forest picked pays it and the plain Forest stays
     *  untapped. With a plain Forest alone the cast cannot be paid, and the game is whole after the seat tries. */
    @Test
    public void aSnowPartIsPaidByTheSnowSource() {
        for (int arm = 0; arm < 2; arm++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final Card forest = addCard("Forest", p);
            final Card snow = arm == 0 ? addCard("Snow-Covered Forest", p) : null;
            final Card golem = addCardToZone("Icehide Golem", p, ZoneType.Hand);
            final Script script = new Script().play(golem);
            script.on("payManaCost", "source", a -> snow != null && has(a.opts, e(snow)) ? picks(a, e(snow)) : null);
            sit(game, p, script);
            frame(game);
            final String before = state(game);
            round(game);
            if (arm == 0) {
                AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, golem));
                AssertJUnit.assertTrue(snow.isTapped());
                AssertJUnit.assertFalse(forest.isTapped());
                AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
                AssertJUnit.assertEquals("[{\"sy\":\"S\",\"sp\":\"mana\"}]", decs("payManaCost", "source").get(0).need);
            } else {
                // The listing's mana test does not read snow: on 12-19 the cast is offered here, its payment
                // reaches no source that pays, and it is undone. Either way the game is whole.
                AssertJUnit.assertEquals(ZoneType.Hand, zone(game, golem));
                AssertJUnit.assertEquals(before, state(game));
                AssertJUnit.assertFalse(forest.isTapped());
                AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
                System.out.println("V2PayTest snow with a plain Forest alone: offered=" + !script.seen.isEmpty()
                        + script.dump());
            }
            noStock(game);
            assertCallsConsistent();
            closeFrame();
        }
    }

    /**
     * A source that can pay no part left is not an option: a plain Forest for a cost of {S}. Reproduced failing
     * 12-19 (the Forest was offered beside the Snow-Covered Forest, tapped, and its green floated); it passes since
     * version 5's payment, and since version 6 the bound's units carry snow, so `V2Check.rest` reads it too.
     */
    @Test
    public void aPlainLandIsNotOfferedForASnowPart() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card forest = addCard("Forest", p);
        final Card snow = addCard("Snow-Covered Forest", p);
        final Card golem = addCardToZone("Icehide Golem", p, ZoneType.Hand);
        final Script script = new Script().play(golem);
        script.on("payManaCost", "source", a -> has(a.opts, e(forest)) ? picks(a, e(forest)) : null);
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, golem));
        AssertJUnit.assertTrue(snow.isTapped());
        for (final Dec d : decs("payManaCost", "source")) {
            AssertJUnit.assertFalse("the plain Forest is offered for a snow part: " + d.line,
                    d.line.contains(e(forest) + "}"));
        }
        AssertJUnit.assertFalse("the plain Forest was tapped for a snow part" + dumpDecs(), forest.isTapped());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        noStock(game);
    }

    /** A cost of {X}{X}: five lands pay X = 2 at the most, and X at the most is paid with four of them. */
    @Test
    public void aDoubleXIsOfferedToHalfTheManaAndPaid() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 5, p);
        final Card chalice = addCardToZone("Chalice of the Void", p, ZoneType.Hand);
        final Script script = new Script().play(chalice);
        script.on("announceRequirements", null, a -> List.of(a.hi));
        sit(game, p, script);
        frame(game);
        round(game);
        final List<Seen> x = script.of("announceRequirements", null);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), 1, x.size());
        AssertJUnit.assertEquals(0, x.get(0).lo);
        AssertJUnit.assertEquals(2, x.get(0).hi);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, chalice));
        AssertJUnit.assertEquals(4, tapped(p, "Island"));
        AssertJUnit.assertEquals("[" + generic(4) + "]", decs("payManaCost", "source").get(0).need);
        noStock(game);
        assertCallsConsistent();
    }

    /** Two hybrid parts and a generic one, from a Forest, a Plains and a Mountain, the Mountain first: it pays
     *  the generic part, and each of the others a hybrid part. */
    @Test
    public void hybridPartsArePaidBesideAGenericPart() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Forest", p);
        addCard("Plains", p);
        final Card mountain = addCard("Mountain", p);
        final Card finks = addCardToZone("Kitchen Finks", p, ZoneType.Hand);
        final Script script = new Script().play(finks);
        script.on("payManaCost", "source", a -> has(a.opts, e(mountain)) ? picks(a, e(mountain)) : null);
        sit(game, p, script);
        frame(game);
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, finks));
        final String gw = "{\"sy\":\"G/W\",\"sp\":\"mana\"}";
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals(3, pay.size());
        AssertJUnit.assertEquals("[" + gw + "," + gw + "," + generic(1) + "]", pay.get(0).need);
        AssertJUnit.assertEquals("[" + gw + "," + gw + "]", pay.get(1).need);
        AssertJUnit.assertEquals("[" + gw + "]", pay.get(2).need);
        AssertJUnit.assertEquals(3, tapped(p, "Forest") + tapped(p, "Plains") + tapped(p, "Mountain"));
        noStock(game);
        assertCallsConsistent();
    }

    /** A land whose tapping triggers: a City of Brass pays for a Shock, its colour the seat's ask, and its
     *  trigger resolves with the spell. */
    @Test
    public void aLandThatTriggersWhenTappedPaysAndItsTriggerResolves() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        final Card city = addCard("City of Brass", p);
        final Card shock = addCardToZone("Shock", p, ZoneType.Hand);
        final Script script = new Script().play(shock);
        script.on("chooseTargetsFor", "target", a -> picks(a, "\"pi\":0"));
        script.on("chooseColor", null, a -> picks(a, "\"sy\":\"R\""));
        sit(game, p, script);
        frame(game);
        final int life = p.getLife();
        final int theirs = opp.getLife();
        round(game);
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), ZoneType.Stack, zone(game, shock));
        AssertJUnit.assertTrue(city.isTapped());
        resolve(game);
        AssertJUnit.assertEquals(theirs - 2, opp.getLife());
        AssertJUnit.assertEquals("the City's damage", life - 1, p.getLife());
        noStock(game);
        assertCallsConsistent();
    }

    /** The undo after a sacrifice inside the payment (case 13): a Treasure is sacrificed for blue, red is left
     *  with an Island, and the undone cast puts the Treasure back where it was. */
    @Test
    public void anUndoneCastPutsBackATreasureSacrificedInsideItsPayment() {
        V2Pay.ahead = false;     // the pick that strands the rest is offered, as before the payment read ahead
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card treasure = addToken("c_a_treasure_sac", p);
        final Card island = addCard("Island", p);
        final Card goblin = addCardToZone("Goblin Electromancer", p, ZoneType.Hand);
        final Script script = new Script().play(goblin);
        script.on("payManaCost", "source", a -> has(a.opts, e(treasure)) ? picks(a, e(treasure)) : null);
        script.on("chooseColor", null, a -> has(a.opts, "\"sy\":\"U\"") ? picks(a, "\"sy\":\"U\"") : null);
        sit(game, p, script);
        frame(game);
        final String before = state(game);
        final String statics = AnvilUndo.staticsText();
        round(game);
        if (zone(game, goblin) == ZoneType.Stack) {
            throw new org.testng.SkipException("the wrong colour is no longer offered, or the payment recovers");
        }
        AssertJUnit.assertEquals(script.dump() + dumpDecs(), before, state(game));
        AssertJUnit.assertEquals(statics, AnvilUndo.staticsText());
        AssertJUnit.assertTrue("the Treasure is on the battlefield again, untapped",
                p.getCardsIn(ZoneType.Battlefield).contains(game.getCardState(treasure))
                        && !game.getCardState(treasure).isTapped());
        AssertJUnit.assertFalse(island.isTapped());
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        AssertJUnit.assertEquals(1, marks("undo").size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1), n.get("undo"));
        assertCallsConsistent();
    }

    // ------------------------------------------------------------------
    // case 11: a fault at a payment step

    /** The answerer returns nothing at a payment's first step, or at its second with the first answered: the
     *  answer record says `fault` and why and no `redo` is written (what was paid stays paid), the
     *  heuristic pays what is left, and the cast stands. */
    private void payFault(final int at) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Mountain", p);
        addCard("Forest", p);
        addCard("Island", p);
        addCard("Swamp", p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        final Script script = new Script().play(giant);
        final int[] asked = {0};
        script.on("payManaCost", "source", a -> asked[0]++ == at ? FAULT : null);
        final V2Controller c = sit(game, p, script);
        frame(game);
        round(game);
        final List<Dec> pay = decs("payManaCost", "source");
        AssertJUnit.assertEquals("the asks up to the fault" + script.dump() + dumpDecs(), at + 1, pay.size());
        for (int i = 0; i < at; i++) {
            AssertJUnit.assertEquals("model", str(ret(pay.get(i).s), "by"));
        }
        final String ret = ret(pay.get(at).s);
        AssertJUnit.assertEquals(ret, "fault", str(ret, "by"));
        AssertJUnit.assertEquals(ret, "model_error", str(ret, "why"));
        // what the seat paid before the fault stays paid, so no mark takes its answers back: the fault's own
        // row says where the seat's part ended (an independent review, 12-19)
        AssertJUnit.assertEquals(dumpDecs(), 0, marks("redo").size());
        AssertJUnit.assertSame(c, p.getController());
        AssertJUnit.assertEquals("the heuristic paid the rest and the cast stands" + dumpDecs(), ZoneType.Stack,
                zone(game, giant));
        AssertJUnit.assertEquals(4, tapped(p, "Mountain") + tapped(p, "Forest") + tapped(p, "Island")
                + tapped(p, "Swamp"));
        AssertJUnit.assertEquals(0, p.getManaPool().totalMana());
        AssertJUnit.assertEquals("the action is kept", 1, marks("commit").size());
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), 1, count(n, "fault:payManaCost"));
        assertCallsConsistent();
        resolve(game);
        AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, giant));
    }

    @Test
    public void aFaultAtAPaymentsFirstStepIsAFaultRowAndTheHeuristicPays() {
        payFault(0);
    }

    @Test
    public void aFaultAtAPaymentsSecondStepIsAFaultRowAndTheHeuristicPaysTheRest() {
        payFault(1);
    }
}
