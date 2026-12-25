package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostParser;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The payment and listing bounds the reviews of interface version 6 as built named and their checkers did not
 * reproduce (registry O-197; Astra's and Neon's reviews of 12-20). Each board is one a claim names; each test
 * requires that the listing leaves open what the judge, the seat's own payment with every bound off, can pay.
 */
public class V2BoundClaimsTest extends V2SeatFixture {

    private static void say(final String s) {
        System.out.println("[o197] " + s);
    }

    private V2Controller seat(final Game game) {
        final V2Controller c = sit(game, seatOf(game), new Script());
        frame(game);
        return c;
    }

    /** Neon's board 1, its second form: Reverse Engineer ({3}{U}{U}, improvise) with two Islands and three
     *  Prophetic Prisms, each of which makes nothing net by its own ability and pays a generic part by improvise. */
    @Test
    public void reverseEngineerImprovisesThreePrisms() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 2, p);
        for (int i = 0; i < 3; i++) {
            ready("Prophetic Prism", p);
        }
        for (int i = 0; i < 4; i++) {
            addCardToZone("Island", p, ZoneType.Library);
        }
        final Card re = addCardToZone("Reverse Engineer", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built b = V2ReviewCheckCTest.option(game, p, re);
        final boolean pays = V2BoundTest.pays(seat, b, new HashMap<>());
        final List<V2BoundTest.Asked> asked = V2BoundTest.asked(seat, b, new HashMap<>(), null);
        say("Reverse Engineer listed shut=" + b.shut + "; judge pays: " + pays + "; asks " + asked);
        AssertJUnit.assertTrue("the judge pays Reverse Engineer by improvising three Prisms", pays);
        AssertJUnit.assertNull("the listing closes an option the judge pays: " + b.shut, b.shut);
        for (final V2BoundTest.Asked a : asked) {
            if (a.form.equals("set") && a.cb.startsWith("chooseCardsForConvokeOrImprovise")) {
                AssertJUnit.assertTrue("the improvise set may hold all three Prisms: " + a, a.max >= 3);
            }
        }
    }

    /** Neon's board 4b: an Island, a tapped Wastes and Reflecting Pool, for a cost of {1}{C} (Warping Wail). The Pool
     *  can reflect {U} and {C}; picked first it must still be able to make the {C}. */
    @Test
    public void aReflectingPoolBesideAnIslandStillMakesColourless() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card pool = ready("Reflecting Pool", p);
        ready("Island", p);
        addCard("Wastes", p).setTapped(true);
        final Card wail = addCardToZone("Warping Wail", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built b = V2ReviewCheckCTest.option(game, p, wail);
        final boolean pays = V2BoundTest.pays(seat, b, new HashMap<>());
        say("Warping Wail listed shut=" + b.shut + "; judge pays: " + pays);
        AssertJUnit.assertNull("the listing closes Warping Wail: " + b.shut, b.shut);
        AssertJUnit.assertTrue("the judge pays {1}{C} with the Pool's {C} and the Island", pays);
        // the live seat, the Pool picked first: its colourless must be on the menu that follows
        final Script script = new Script().play(wail);
        final boolean[] first = {true};
        final List<String> after = new ArrayList<>();
        script.on("payManaCost", "source", a -> {
            if (first[0] && has(a.opts, e(pool))) {
                first[0] = false;
                return picks(a, e(pool));
            }
            return null;
        });
        final List<List<String>> colours = new ArrayList<>();
        script.on("chooseColorAllowColorless", null, a -> {
            colours.add(new ArrayList<>(a.opts));
            for (int i = 0; i < a.opts.size(); i++) {
                if (a.opts.get(i).contains("\"C\"")) {
                    return List.of(i);
                }
            }
            return null;
        });
        sit(game, p, script);
        round(game);
        final Map<String, Integer> n = counters(game);
        say("Wail colour menus " + colours);
        say("Wail live: in " + zone(game, wail) + "; counters " + n + "\n asks " + script.dump());
        AssertJUnit.assertNull("the Pool, picked first, reflects nothing usable: " + n, n.get("pay_reflect_none"));
        AssertJUnit.assertFalse("the Pool picked first was never asked its colour", colours.isEmpty());
        AssertJUnit.assertNull("the payment dead-ends after the Pool's colourless: " + n, n.get("pay_dead_end"));
        AssertJUnit.assertTrue("Warping Wail was not cast: " + zone(game, wail),
                zone(game, wail) != ZoneType.Hand);
    }

    /** A modal spell whose only castable mode reads X (Confront the Past at X=3 returns a planeswalker of mana value
     *  3): the target test must not count its modes at the X the listing holds. */
    @Test
    public void confrontThePastIsOpenWithAPlaneswalkerInTheGraveyard() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Swamp", 4, p);
        addCardToZone("Liliana of the Veil", p, ZoneType.Graveyard);
        final Card ctp = addCardToZone("Confront the Past", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built b = V2ReviewCheckCTest.option(game, p, ctp);
        final boolean pays = V2BoundTest.pays(seat, b, Map.of("X", 3));
        say("Confront the Past listed shut=" + b.shut + "; judge stands at X=3: " + pays);
        AssertJUnit.assertTrue("the judge casts Confront the Past at X=3", pays);
        AssertJUnit.assertNull("the listing closes an option the judge casts: " + b.shut, b.shut);
    }

    /** A spell with prismatic (Alchemy's perpetual keyword: a ManaConvert of its own that works on the stack) may
     *  spend mana of any type as though it were any colour: Lightning Bolt with only a Wastes. */
    @Test
    public void aPrismaticSpellIsNotBoundByColour() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Wastes", p);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        // the static the keyword makes (CardFactoryUtil, "Prismatic"), put on the card as the keyword puts it
        bolt.addStaticAbility("Mode$ ManaConvert | EffectZone$ Stack | ValidPlayer$ You | ValidCard$ Card.Self"
                + " | ValidSA$ Spell | ManaConversion$ AnyType->AnyColor");
        final V2Controller seat = seat(game);
        final V2Opt.Built b = V2ReviewCheckCTest.option(game, p, bolt);
        final boolean pays = V2BoundTest.pays(seat, b, new HashMap<>());
        say("prismatic Bolt with a Wastes: listed shut=" + b.shut + " open=" + (b.pay == null ? null : b.pay.open)
                + "; judge pays: " + pays + "; statics " + bolt.getStaticAbilities());
        // the fixture's card does not carry the static to the stack, so the judge cannot pay it here; the engine
        // applies the conversion at the payment (PlaySpellAbility, StaticAbilityManaConvert), and the listing must not
        // read the colours of a spell that may spend any type as any colour
        AssertJUnit.assertNull("the listing bounds a prismatic spell by colour: " + b.shut, b.shut);
        AssertJUnit.assertEquals("convert", b.pay == null ? null : b.pay.open);
    }

    /** Neon's board 5 on the engine's own road: the Forest under Glittering Frost tapped for mana as a person taps
     *  it, and the pool it leaves tested against {S}{S} by the engine's own payment from the pool. */
    @Test
    public void glitteringFrostsTwoUnitsOnTheEnginesRoad() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card spirit = ready("Ascendant Spirit", p);
        final Card forest = ready("Forest", p);
        final Card frost = addCard("Glittering Frost", p);
        frost.attachToEntity(forest, null);
        game.getAction().checkStaticAbilities();
        game.getTriggerHandler().resetActiveTriggers();     // a card put on the battlefield by a test is not yet seen
        // the listing against the judge, with the Aura's trigger seen
        final V2Controller seat = seat(game);
        V2Opt.Built opt = null;
        for (final V2Opt.Built x : V2Opt.listingAll(game, p)) {
            if (x.way.base.getHostCard() == spirit
                    && "{S}{S}".equals(String.valueOf(x.way.base.getPayCosts().getTotalMana()))) {
                opt = x;
            }
        }
        AssertJUnit.assertNotNull("no {S}{S} option of the Spirit", opt);
        final boolean judged = V2BoundTest.pays(seat, opt, new HashMap<>());
        say("Frost with its trigger seen: {S}{S} listed shut=" + opt.shut + "; judge pays: " + judged);
        AssertJUnit.assertEquals("the listing agrees with the judge: shut=" + opt.shut + " judged=" + judged, !judged,
                opt.shut != null);
        final SpellAbility ma = forest.getManaAbilities().get(0);
        ma.setActivatingPlayer(p);
        final boolean tapped = forge.game.player.PlaySpellAbility.playSpellAbility(p.getController(), p, ma);
        final StringBuilder sb = new StringBuilder();
        int snow = 0;
        for (final Mana m : p.getManaPool()) {
            sb.append(m).append(" snow=").append(m.isSnow()).append(" from=").append(m.getSourceCard()).append("; ");
            snow += m.isSnow() ? 1 : 0;
        }
        SpellAbility ab = null;
        for (final SpellAbility x : spirit.getSpellAbilities()) {
            if (x.getPayCosts() != null && "{S}{S}".equals(String.valueOf(x.getPayCosts().getTotalMana()))) {
                ab = x;
            }
        }
        AssertJUnit.assertNotNull(ab);
        ab.setActivatingPlayer(p);
        final ManaCostBeingPaid cost = new ManaCostBeingPaid(new ManaCost(new ManaCostParser("S S")));
        final boolean paid = p.getManaPool().payManaCostFromPool(cost, ab, true, new ArrayList<>());
        say("Frost: tapped=" + tapped + " forest snow=" + forest.isSnow() + " frost snow=" + frost.isSnow() + "; pool "
                + sb + "; the engine pays {S}{S} from it: " + paid + " (left " + cost + ")");
        AssertJUnit.assertTrue("the Forest's mana ability did not resolve", tapped);
        AssertJUnit.assertTrue("the pool holds two units after one tap: " + sb, sb.toString().split("; ").length >= 2);
        // what the engine makes of the second unit's snow is recorded here for O-197: the listing is held to the
        // judge by V2ReviewCheckCTest.n18, and this test says which side of the engine refuses
        AssertJUnit.assertEquals("the engine's pool payment of {S}{S} agrees with the snow it marked", snow >= 2,
                paid);
    }

    // ------------------------------------------------------------------
    // the audit of the cuts inside an action (V2Judge.collecting; V2Controller's audit)

    /** Every judged play of `opt` walked whole, with the cuts of its asks read and not applied: for each play, the
     *  first cut answer that came to stand in it (null: none), whether it stood, and the kinds of the cut answers it
     *  took. */
    private static List<String[]> walkCuts(final V2Controller seat, final V2Opt.Built opt,
            final Map<String, Integer> values) {
        return walkCuts(seat, opt, values, null);
    }

    private static List<String[]> walkCuts(final V2Controller seat, final V2Opt.Built opt,
            final Map<String, Integer> values, final java.util.function.Function<V2Ask, List<Integer>> also) {
        final V2Judge.Walk walk = new V2Judge.Walk();
        final List<String[]> out = new ArrayList<>();
        do {
            AssertJUnit.assertTrue("the walk is longer than 4000 plays", out.size() < 4000);
            V2Judge.collect(true);
            try {
                final String r = seat.audit.judge(opt, a -> {
                    if (a.form.equals("number") && a.q != null && values.containsKey(a.q)
                            && a.cb.startsWith("announceRequirements")) {
                        return List.of(values.get(a.q));
                    }
                    final List<Integer> f = also == null ? null : also.apply(a);
                    return f != null ? f : walk.pick(a);
                });
                out.add(new String[] {V2Judge.cutTaken(), r, String.join(",", V2Judge.cutsTried())});
            } finally {
                V2Judge.collect(false);
            }
        } while (walk.next());
        return out;
    }

    /** The plays of a walk: some took a cut, every one that took a cut was refused, and some stood. */
    private static void cutsSound(final String what, final List<String[]> plays) {
        int cut = 0;
        int stood = 0;
        final StringBuilder sb = new StringBuilder();
        for (final String[] pl : plays) {
            sb.append(pl[2]).append(pl[0] == null ? "" : " standing " + pl[0]).append(" -> ").append(pl[1])
                    .append("; ");
            stood += pl[1].equals("stood") ? 1 : 0;
            // a cut answer is counted where it is taken; it stands only where it took part in what stood
            cut += pl[2].isEmpty() ? 0 : 1;
            if (pl[0] != null) {
                AssertJUnit.assertFalse(what + ": a cut answer stood: " + pl[0], pl[1].equals("stood"));
            }
        }
        say(what + ": " + plays.size() + " plays, " + cut + " cut, " + stood + " stood: " + sb);
        AssertJUnit.assertTrue(what + ": the audit saw no cut", cut > 0);
        AssertJUnit.assertTrue(what + ": nothing stood", stood > 0);
    }

    /** A source cut: Merfolk Looter ({1}{U}) with Yavimaya Coast and a Forest; the Coast's {C} pays the {1} and
     *  leaves the {U} to the Forest. */
    @Test
    public void theCutAuditSeesASourceCut() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Yavimaya Coast", p);
        ready("Forest", p);
        final Card looter = addCardToZone("Merfolk Looter", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built opt = V2ReviewCheckCTest.option(game, p, looter);
        say("Merfolk Looter asks with the bounds on: " + V2BoundTest.asked(seat, opt, new HashMap<>(), null));
        cutsSound("Merfolk Looter", walkCuts(seat, opt, new HashMap<>()));
    }

    /** A set cut: Whir of Invention at X=2 with two Islands, two Sky Diamonds and two Spellbooks (V2BoundTest's
     *  board): both Diamonds strand the cost. */
    @Test
    public void theCutAuditSeesASetCut() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 2, p);
        final Card d1 = ready("Sky Diamond", p);
        final Card d2 = ready("Sky Diamond", p);
        final Card b1 = ready("Spellbook", p);
        ready("Spellbook", p);
        addCardToZone("Sol Ring", p, ZoneType.Library);
        final Card whir = addCardToZone("Whir of Invention", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built opt = V2ReviewCheckCTest.option(game, p, whir);
        // the set answered as given (both Diamonds, then a Diamond and a Spellbook), every other ask walked
        final List<String[]> plays = new ArrayList<>();
        for (final Card[] set : new Card[][] {{d1, d2}, {d1, b1}}) {
            plays.addAll(walkCuts(seat, opt, Map.of("X", 2), a -> {
                if (!a.cb.startsWith("chooseCardsForConvokeOrImprovise")) {
                    return null;
                }
                final List<Integer> out = new ArrayList<>();
                for (final Card c : set) {
                    out.add(find(a.opts, e(c)));
                }
                return out;
            }));
        }
        cutsSound("Whir of Invention", plays);
    }

    /** An X cut: Stonecoil Serpent with three Mountains, at X=4 above the top of 3, and at X=3. */
    @Test
    public void theCutAuditSeesAnXAboveTheTop() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 3, p);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built opt = V2ReviewCheckCTest.option(game, p, coil);
        final List<String[]> plays = new ArrayList<>(walkCuts(seat, opt, Map.of("X", 4)));
        plays.addAll(walkCuts(seat, opt, Map.of("X", 3)));
        cutsSound("Stonecoil Serpent", plays);
    }

    /** The audit's 19 lines of 12-21 (O-197): a land with {T}: Add {C} and {1}, {T}: Add one mana of any color (Capital
     *  City), alone, for a cost of {1} (Sol Ring). The bound cuts the second ability, and rightly: its own {1} can be
     *  paid only by the same land's tap, so the engine refuses it, and the play stands on {C}. The audit counted the
     *  pick before the engine answered it; a cut counts now where the pick stood. Two plays (the filter, then {C};
     *  {C} alone), no cut taken, both stood. */
    @Test
    public void aFilterLandsSecondAbilityCutForItsLastGeneric() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Capital City", p);
        final Card ring = addCardToZone("Sol Ring", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built opt = V2ReviewCheckCTest.option(game, p, ring);
        final String asked = String.valueOf(V2BoundTest.asked(seat, opt, new HashMap<>(), null));
        say("Capital City asks with the bounds on: " + asked);
        AssertJUnit.assertFalse("the bound offers the filter ability", asked.contains("one mana of any color"));
        final List<String[]> plays = walkCuts(seat, opt, new HashMap<>());
        final StringBuilder sb = new StringBuilder();
        for (final String[] pl : plays) {
            sb.append(pl[0]).append(" -> ").append(pl[1]).append("; ");
            AssertJUnit.assertNull("a refused pick counted as a cut: " + pl[0], pl[0]);
            AssertJUnit.assertEquals("a play of the walk did not stand", "stood", pl[1]);
        }
        say("Capital City: " + sb);
        AssertJUnit.assertEquals("the walk did not try the filter ability", 2, plays.size());
    }
}
