package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.card.mana.ManaAtom;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The bounds of interface version 6 (Anvil's docs/design/v2-interface.md, points 2, 3 and 14, and the bar's line
 * "The bounds"), on the small boards of Astra's review (docs/ops/gpt-v6-design-review-2026-12-20.md, section 4).
 * Each board is enumerated whole by the payment judge, which plays an option with the seat's own payment and every
 * bound off and walks every answer of every ask: a value the bound offers is one the judge can pay, and a value it
 * does not offer is one the judge cannot. The bound is read from a play of the same option with the bounds on,
 * under a mark and put back.
 */
public class V2BoundTest extends V2SeatFixture {

    /** -Danvil.test.judge.debug: each play the judge could not pay is printed with its asks. */
    private static final boolean DEBUG = Boolean.getBoolean("anvil.test.judge.debug");

    /** The most plays one walk of the judge takes. */
    private static final int WALK = 6000;

    // ------------------------------------------------------------------
    // the judge and the bound, as a test reads them

    /** One ask a play put, as it stood when put. */
    static final class Asked {
        final String cb;
        final String q;
        final String form;
        final int lo;
        final int hi;
        final int min;
        final int max;
        final String trunc;
        final String need;
        final List<String> opts;

        Asked(final V2Ask a) {
            cb = a.cb;
            q = a.q;
            form = a.form;
            lo = a.lo;
            hi = a.hi;
            min = a.min;
            max = a.max;
            trunc = a.trunc;
            need = a.need;
            opts = new ArrayList<>(a.opts);
        }

        @Override
        public String toString() {
            return cb.substring(0, cb.indexOf('(')) + (q == null ? "" : "(" + q + ")") + " " + form
                    + (form.equals("number") ? "[" + lo + ".." + hi + "]" : "{" + min + ".." + max + "}x" + opts.size())
                    + (trunc == null ? "" : " trunc=" + trunc) + (need == null ? "" : " need=" + need) + (cb.startsWith("payMana") ? opts.toString() : "");
        }
    }

    private static V2Opt.Built option(final Game game, final Player p, final Card host) {
        for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
            if (b.way.base.getHostCard() == host && !b.way.base.isLandAbility()) {
                return b;
            }
        }
        throw new AssertionError("no option of " + host + " passes the engine's play test");
    }

    /** The answer a test gives an ask itself, or null to leave it to the judge or the least answer. */
    private static List<Integer> fixed(final V2Ask a, final Map<String, Integer> values,
            final Function<V2Ask, List<Integer>> also) {
        if (a.form.equals("number") && a.q != null && values.containsKey(a.q)
                && a.cb.startsWith("announceRequirements")) {
            return List.of(values.get(a.q));
        }
        return also == null ? null : also.apply(a);
    }

    /** Whether the judge pays `opt` with the values named answered as given: every other ask is walked whole. */
    static boolean pays(final V2Controller seat, final V2Opt.Built opt, final Map<String, Integer> values,
            final Function<V2Ask, List<Integer>> also) {
        final V2Judge.Walk walk = new V2Judge.Walk();
        int plays = 0;
        do {
            AssertJUnit.assertTrue("the judge's walk is longer than " + WALK + " plays", ++plays <= WALK);
            final List<Asked> seen = new ArrayList<>();
            final String r = seat.audit.judge(opt, new V2Judge.Pick() {
                @Override
                public List<Integer> pick(final V2Ask a) {
                    final List<Integer> f = fixed(a, values, also);
                    return f != null ? f : walk.pick(a);
                }

                @Override
                public void seen(final V2Ask a) {
                    seen.add(new Asked(a));
                }
            });
            AssertJUnit.assertFalse("a judged play could not be put back", r.equals("void") || r.equals("nomark"));
            AssertJUnit.assertFalse("a judged play threw", r.equals("threw"));
            if (r.equals("stood")) {
                return true;
            }
            if (DEBUG) {
                System.err.println("[judge] " + opt.way.base.getHostCard() + " " + values + " -> " + seat.audit.judged + " " + seen);
            }
        } while (walk.next());
        return false;
    }

    static boolean pays(final V2Controller seat, final V2Opt.Built opt, final Map<String, Integer> values) {
        return pays(seat, opt, values, null);
    }

    /** The asks of one play of `opt` with the bounds on, under a mark and put back: values named are answered as
     *  given, and every other ask with its least answer. */
    static List<Asked> asked(final V2Controller seat, final V2Opt.Built opt, final Map<String, Integer> values,
            final Function<V2Ask, List<Integer>> also) {
        final List<Asked> out = new ArrayList<>();
        seat.audit.judge(opt, new V2Judge.Pick() {
            @Override
            public List<Integer> pick(final V2Ask a) {
                final List<Integer> f = fixed(a, values, also);
                return f != null ? f : Script.least(a);
            }

            @Override
            public void seen(final V2Ask a) {
                out.add(new Asked(a));
            }
        }, false);
        return out;
    }

    private static Asked number(final List<Asked> asks, final String q) {
        for (final Asked a : asks) {
            if (a.form.equals("number") && q.equals(a.q) && a.cb.startsWith("announceRequirements")) {
                return a;
            }
        }
        throw new AssertionError("no announcement of " + q + " among " + asks);
    }

    private static Map<String, Integer> with(final Map<String, Integer> values, final String q, final int v) {
        final Map<String, Integer> out = new HashMap<>(values);
        out.put(q, v);
        return out;
    }

    /**
     * The bar's line for an announced value: the range the bounded seat is asked holds every value the judge can
     * pay up to `beyond`, and no other, and it is not marked cut.
     */
    private static void exact(final V2Controller seat, final V2Opt.Built opt, final String q,
            final Map<String, Integer> before, final int lo, final int hi, final int beyond) {
        final Asked a = number(asked(seat, opt, before, null), q);
        AssertJUnit.assertEquals(q + " " + before + ": " + a, lo, a.lo);
        AssertJUnit.assertEquals(q + " " + before + ": " + a, hi, a.hi);
        AssertJUnit.assertNull(q + " " + before + ": a bound read is no truncation: " + a, a.trunc);
        for (int v = 0; v <= beyond; v++) {
            AssertJUnit.assertEquals(q + "=" + v + " " + before + ", offered " + a.lo + ".." + a.hi,
                    v >= a.lo && v <= a.hi, pays(seat, opt, with(before, q, v)));
        }
    }

    private static void exact(final V2Controller seat, final V2Opt.Built opt, final int lo, final int hi,
            final int beyond) {
        exact(seat, opt, "X", new HashMap<>(), lo, hi, beyond);
    }

    /** The listing's verdict on an option agrees with the judge's: open where the judge pays it, closed where not. */
    private static void listed(final V2Controller seat, final Game game, final Player p, final Card host,
            final boolean payable) {
        final V2Opt.Built b = option(game, p, host);
        AssertJUnit.assertEquals(host + " judged", payable, pays(seat, b, new HashMap<>()));
        AssertJUnit.assertEquals(host + " listed " + b.shut, payable, b.shut == null);
    }

    private V2Controller seat(final Game game) {
        return sit(game, seatOf(game), new Script());
    }

    private Card untapped(final String name, final Player p) {
        final Card c = addCard(name, p);
        c.setTapped(false);
        c.setSickness(false);
        return c;
    }

    // ------------------------------------------------------------------
    // the judge

    /** A judged play writes nothing to the frame and counts nothing, and the game is put back after it. */
    @Test
    public void aJudgedPlayWritesNothingAndIsPutBack() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 3, p);
        final Card blaze = addCardToZone("Blaze", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        frame(game);
        V2Frame.flush();
        final int before = lines.size();
        final String state = state(game);
        AssertJUnit.assertTrue(pays(seat, option(game, p, blaze), Map.of("X", 2)));
        AssertJUnit.assertFalse(pays(seat, option(game, p, blaze), Map.of("X", 3)));
        V2Frame.flush();
        AssertJUnit.assertEquals("nothing written", before, lines.size());
        AssertJUnit.assertEquals(state, state(game));
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, blaze));
        final Map<String, Integer> n = counters(game);
        AssertJUnit.assertEquals("nothing counted: " + n, 0, count(n, "pay_") + count(n, "x_") + count(n, "set_"));
    }

    // ------------------------------------------------------------------
    // point 2: an announced X

    /** The opponent's Helm of Awakening takes {1} off the seat's spells: one Forest pays Stonecoil Serpent at 2. */
    @Test
    public void anOpponentsHelmLowersTheSeatsX() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Helm of Awakening", oppOf(game));
        addCards("Forest", 1, p);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        exact(seat(game), option(game, p, coil), 0, 2, 4);
    }

    /** The opponent's Heartbeat of Spring doubles what a land the seat taps makes. */
    @Test
    public void anOpponentsHeartbeatDoublesTheSeatsLand() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Heartbeat of Spring", oppOf(game));
        addCards("Forest", 1, p);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        game.getTriggerHandler().resetActiveTriggers();     // a card put on the battlefield by a test is not yet seen
        exact(seat(game), option(game, p, coil), 0, 2, 4);
    }

    /** The opponent's Thalia raises a noncreature spell by {1}: three Mountains pay Fireball at 1, its raise for
     *  targets beyond the first read at its least (no targets are chosen when X is announced). */
    @Test
    public void anOpponentsThaliaRaisesTheSeatsX() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Thalia, Guardian of Thraben", oppOf(game));
        addCards("Mountain", 3, p);
        final Card fireball = addCardToZone("Fireball", p, ZoneType.Hand);
        exact(seat(game), option(game, p, fireball), 0, 1, 3);
    }

    /** Fireball from the hand, and from the command zone with commander tax: the tax is in the bound. */
    @Test
    public void fireballFromTheHandAndTheCommandZone() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 3, p);
        final Card fireball = addCardToZone("Fireball", p, ZoneType.Hand);
        exact(seat(game), option(game, p, fireball), 0, 2, 4);

        final Game g2 = initAndCreateGame();
        final Player p2 = seatOf(g2);
        addCards("Mountain", 5, p2);
        final Card commander = addCardToZone("Fireball", p2, ZoneType.Command);
        p2.addCommander(commander);
        p2.incCommanderCast(commander);
        g2.getAction().checkStaticAbilities();
        exact(seat(g2), option(g2, p2, commander), 0, 2, 4);
    }

    /** The listing holds the option open, and the delve set the bounded seat is asked holds k cards for every k
     *  the judge can pay with, and no other. */
    private static void delves(final V2Controller seat, final V2Opt.Built opt, final int lo, final int hi,
            final int grave) {
        AssertJUnit.assertNull("listed open: " + opt.shut, opt.shut);
        Asked delve = null;
        final List<Asked> asks = asked(seat, opt, new HashMap<>(), null);
        for (final Asked a : asks) {
            delve = a.cb.startsWith("chooseCardsToDelve") ? a : delve;
        }
        AssertJUnit.assertNotNull(asks.toString(), delve);
        AssertJUnit.assertEquals(delve.toString(), lo, delve.min);
        AssertJUnit.assertEquals(delve.toString(), hi, delve.max);
        for (int k = 0; k <= grave; k++) {
            final int n = k;
            final boolean judged = pays(seat, opt, new HashMap<>(), q -> {
                if (!q.cb.startsWith("chooseCardsToDelve")) {
                    return null;
                }
                final List<Integer> first = new ArrayList<>();
                for (int i = 0; i < n && i < q.opts.size(); i++) {
                    first.add(i);
                }
                return first;
            });
            AssertJUnit.assertEquals("delving " + k + " of " + grave, k >= lo && k <= hi, judged);
        }
    }

    private void graveyard(final Player p, final int n) {
        for (int i = 0; i < n; i++) {
            addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        }
    }

    /**
     * Tasigur, the Golden Fang ({5}{B}, delve) with three Swamps, from the hand, from exile under Grolnok's
     * permission, and from the command zone with {2} of tax. With four cards in the graveyard the hand and exile
     * delve 3 or 4; from the command zone four cards leave {7}{B} one short and the cast is closed, and five delve
     * 5 alone.
     */
    @Test
    public void tasigurFromTheHandExileAndTheCommandZone() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Swamp", 3, p);
        graveyard(p, 4);
        final Card hand = addCardToZone("Tasigur, the Golden Fang", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        delves(seat, option(game, p, hand), 3, 4, 4);

        final Game g2 = initAndCreateGame();
        final Player p2 = seatOf(g2);
        addCards("Swamp", 3, p2);
        graveyard(p2, 4);
        untapped("Grolnok, the Omnivore", p2);
        final Card exiled = addCardToZone("Tasigur, the Golden Fang", p2, ZoneType.Exile);
        exiled.addCounterInternal(forge.game.card.CounterEnumType.CROAK, 1, p2, false, null, null);
        g2.getAction().checkStaticAbilities();
        delves(seat(g2), option(g2, p2, exiled), 3, 4, 4);

        for (int grave = 4; grave <= 5; grave++) {
            final Game g3 = initAndCreateGame();
            final Player p3 = seatOf(g3);
            addCards("Swamp", 3, p3);
            graveyard(p3, grave);
            final Card commander = addCardToZone("Tasigur, the Golden Fang", p3, ZoneType.Command);
            p3.addCommander(commander);
            p3.incCommanderCast(commander);
            g3.getAction().checkStaticAbilities();
            final V2Controller s3 = seat(g3);
            if (grave == 4) {
                listed(s3, g3, p3, commander, false);
            } else {
                delves(s3, option(g3, p3, commander), 5, 5, 5);
            }
        }
    }

    /** Fireball from exile under Grolnok's permission: three Mountains pay X up to 2, as from the hand. */
    @Test
    public void fireballFromExile() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 3, p);
        untapped("Grolnok, the Omnivore", p);
        final Card exiled = addCardToZone("Fireball", p, ZoneType.Exile);
        exiled.addCounterInternal(forge.game.card.CounterEnumType.CROAK, 1, p, false, null, null);
        game.getAction().checkStaticAbilities();
        exact(seat(game), option(game, p, exiled), 0, 2, 4);
    }

    /** March of Otherworldly Light: the number of white cards exiled is bounded by the white cards in hand, and X
     *  is bounded after it, {2} less for each card exiled. One Plains pays X at 2 with one card exiled. */
    @Test
    public void marchIsBoundedAfterItsExileIsAnnounced() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Plains", 1, p);
        addCardToZone("Savannah Lions", p, ZoneType.Hand);
        addCard("Memnite", oppOf(game));
        final Card march = addCardToZone("March of Otherworldly Light", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built opt = option(game, p, march);
        exact(seat, opt, "Exiled", new HashMap<>(), 0, 1, 3);
        exact(seat, opt, "X", Map.of("Exiled", 0), 0, 0, 3);
        exact(seat, opt, "X", Map.of("Exiled", 1), 0, 2, 4);
    }

    /** Piracy: the seat may tap the opponent's Island for a spell, so it pays Stonecoil Serpent at 1. */
    @Test
    public void anOpponentsIslandUnderPiracy() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 1, oppOf(game));
        p.addChangedKeywords(List.of("Piracy"), null, game.getNextTimestamp(), 0);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        exact(seat(game), option(game, p, coil), 0, 1, 3);
    }

    /** Rosheen Meanderer's four colourless pay only a cost with X: Stonecoil Serpent at 4, and no Hill Giant. */
    @Test
    public void rosheensManaPaysOnlyAnX() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        untapped("Rosheen Meanderer", p);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        exact(seat, option(game, p, coil), 0, 4, 6);
        listed(seat, game, p, giant, false);
    }

    /** Wizard's Rockets has X in its own cost: it is read as a filter and not left out. With an Island it turns
     *  blue into red for Lightning Bolt; without it the Island cannot pay {R}. Its own X is bounded inside the
     *  payment by what the Island can pay. */
    @Test
    public void wizardsRocketsFilters() {
        for (int arm = 0; arm < 2; arm++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCards("Island", 1, p);
            if (arm == 1) {
                untapped("Wizard's Rockets", p);
            }
            final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
            final V2Controller seat = seat(game);
            listed(seat, game, p, bolt, arm == 1);
            if (arm == 1) {
                // the payment's own announcement of the Rockets' X: the Island pays at most one
                final List<Asked> asks = asked(seat, option(game, p, bolt), new HashMap<>(), a ->
                        a.cb.startsWith("payManaCost") && find(a.opts, "Rockets") >= 0
                                ? List.of(find(a.opts, "Rockets")) : null);
                final Asked x = number(asks, "X");
                AssertJUnit.assertEquals(asks.toString(), 1, x.hi);
                AssertJUnit.assertNull(x.trunc);
            }
        }
    }

    /** Azorius Chancery makes {W}{U} together, not a choice: it pays a {W}{U} creature and not a {W}{W} one, and
     *  Stonecoil Serpent at 2. */
    @Test
    public void azoriusChanceryMakesBothColours() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        untapped("Azorius Chancery", p);
        final Card wing = addCardToZone("Azorius First-Wing", p, ZoneType.Hand);
        final Card sunstriker = addCardToZone("Ajani's Sunstriker", p, ZoneType.Hand);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        listed(seat, game, p, wing, true);
        listed(seat, game, p, sunstriker, false);
        exact(seat, option(game, p, coil), 0, 2, 4);
    }

    /** Mystic Gate filters {W/U} into two of white and blue: with an Island it pays {W}{W}; alone it makes only
     *  its colourless. */
    @Test
    public void mysticGateChargesItsFilter() {
        for (int arm = 0; arm < 2; arm++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            untapped("Mystic Gate", p);
            if (arm == 1) {
                addCards("Island", 1, p);
            }
            final Card sunstriker = addCardToZone("Ajani's Sunstriker", p, ZoneType.Hand);
            final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
            final V2Controller seat = seat(game);
            listed(seat, game, p, sunstriker, arm == 1);
            exact(seat, option(game, p, coil), 0, arm + 1, 4);
        }
    }

    /** Logic Knot by delve: two Islands and two cards in the graveyard pay X at 2. */
    @Test
    public void logicKnotByDelve() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Island", 2, p);
        addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        final Card knot = addCardToZone("Logic Knot", p, ZoneType.Hand);
        final Card shock = addCardToZone("Shock", opp, ZoneType.Hand);
        final SpellAbility shockSa = shock.getFirstSpellAbility();
        shockSa.setActivatingPlayer(opp);
        shockSa.getTargets().add(p);
        game.getStack().add(shockSa);
        exact(seat(game), option(game, p, knot), 0, 2, 4);
    }

    /** Chord of Calling by convoke with no lands: three green creatures, summoning sick, pay {G}{G}{G} and no X. */
    @Test
    public void chordOfCallingByConvokeWithNoLands() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Grizzly Bears", 3, p);
        final Card chord = addCardToZone("Chord of Calling", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built opt = option(game, p, chord);
        exact(seat, opt, 0, 0, 2);
        final List<Asked> asks = asked(seat, opt, new HashMap<>(), null);
        Asked set = null;
        for (final Asked a : asks) {
            set = a.cb.startsWith("chooseCardsForConvokeOrImprovise") ? a : set;
        }
        AssertJUnit.assertNotNull(asks.toString(), set);
        AssertJUnit.assertEquals("every creature, and all three", 3, set.opts.size());
        AssertJUnit.assertEquals(3, set.min);
        AssertJUnit.assertEquals(3, set.max);
    }

    /** With 100 mana and an effect the bound cannot read, X is cut at the span and the ask says so; X at 100 can be
     *  paid. Without the effect X runs to 100 uncut, and 101 cannot be paid. */
    @Test
    public void aHundredManaWithAnUnreadEffect() {
        for (int arm = 0; arm < 2; arm++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
            for (int i = 0; i < 100; i++) {
                p.getManaPool().addMana(new Mana((byte) ManaAtom.COLORLESS, coil, null, p));
            }
            if (arm == 0) {
                addCard("Contamination", p);
            }
            final V2Controller seat = seat(game);
            final V2Opt.Built opt = option(game, p, coil);
            final Asked x = number(asked(seat, opt, new HashMap<>(), null), "X");
            AssertJUnit.assertEquals(x.toString(), 0, x.lo);
            if (arm == 0) {
                AssertJUnit.assertEquals(x.toString(), 99, x.hi);
                AssertJUnit.assertEquals(x.toString(), "x:board:replace", x.trunc);
            } else {
                AssertJUnit.assertEquals(x.toString(), 100, x.hi);
                AssertJUnit.assertNull(x.trunc);
                AssertJUnit.assertFalse(pays(seat, opt, Map.of("X", 101)));
            }
            AssertJUnit.assertTrue(pays(seat, opt, Map.of("X", 100)));
        }
    }

    // ------------------------------------------------------------------
    // point 3: the sets

    /**
     * Whir of Invention at X 2 ({2}{U}{U}{U}) with two Islands, two Sky Diamonds and two Spellbooks, which make no
     * mana. A set of k artifacts with d Diamonds among them leaves 4 - d sources for 5 - k mana, so a set pays only
     * when it holds a Spellbook: the empty set and a Diamond alone are a source short, and both Diamonds leave
     * {U}{U}{U} to two Islands. The ask offers 1 to 2 cards; every set the judge can pay is one the seat may
     * answer, and every set it cannot is refused at the ask.
     */
    @Test
    public void whirOfInventionImprovisesNotBothDiamonds() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 2, p);
        final Card d1 = untapped("Sky Diamond", p);
        final Card d2 = untapped("Sky Diamond", p);
        final Card b1 = untapped("Spellbook", p);
        final Card b2 = untapped("Spellbook", p);
        final Card whir = addCardToZone("Whir of Invention", p, ZoneType.Hand);
        final V2Controller seat = seat(game);
        final V2Opt.Built opt = option(game, p, whir);
        exact(seat, opt, 0, 3, 5);
        final Map<String, Integer> x2 = Map.of("X", 2);
        final List<Asked> asks = asked(seat, opt, x2, null);
        Asked set = null;
        for (final Asked a : asks) {
            set = a.cb.startsWith("chooseCardsForConvokeOrImprovise") ? a : set;
        }
        AssertJUnit.assertNotNull(asks.toString(), set);
        AssertJUnit.assertEquals(set.toString(), 4, set.opts.size());
        AssertJUnit.assertEquals(set.toString(), 1, set.min);
        AssertJUnit.assertEquals(set.toString(), 2, set.max);
        AssertJUnit.assertNotNull("the set's ask says what the cost needs", set.need);
        final Card[] all = {d1, d2, b1, b2};
        // every set of at most two: i == -1 is the empty set, i == j a set of one
        for (int i = -1; i < all.length; i++) {
            for (int j = Math.max(i, 0); j < all.length; j++) {
                final List<Card> chosen = new ArrayList<>();
                if (i >= 0) {
                    chosen.add(all[i]);
                    if (j != i) {
                        chosen.add(all[j]);
                    }
                }
                if (i < 0 && j > 0) {
                    break;
                }
                final String[] names = new String[chosen.size()];
                for (int k = 0; k < names.length; k++) {
                    names[k] = e(chosen.get(k));
                }
                final Function<V2Ask, List<Integer>> pick = q -> q.cb.startsWith("chooseCardsForConvokeOrImprovise")
                        ? picks(q, names) : null;
                final boolean book = chosen.contains(b1) || chosen.contains(b2);
                AssertJUnit.assertEquals(chosen.toString(), book, pays(seat, opt, x2, pick));
                // with the bounds on: a stranding set is refused at its ask, and no payment is asked after it
                final List<Asked> bounded = asked(seat, opt, x2, pick);
                boolean paid = false;
                for (final Asked q : bounded) {
                    paid |= q.cb.startsWith("payManaCost");
                }
                AssertJUnit.assertEquals(chosen + ": " + bounded, book, paid);
                if (!chosen.isEmpty()) {
                    AssertJUnit.assertEquals(chosen + ": " + seat.audit.judged, !book,
                            seat.audit.judged.equals("refused: set_strands"));
                }
            }
        }
    }

    /** Delve's set at Logic Knot's X 2 with two Islands: both cards must be delved, and the ask is forced. */
    @Test
    public void delvesSetIsWhatTheRestLeaves() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCards("Island", 2, p);
        addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        final Card knot = addCardToZone("Logic Knot", p, ZoneType.Hand);
        final Card shock = addCardToZone("Shock", opp, ZoneType.Hand);
        final SpellAbility shockSa = shock.getFirstSpellAbility();
        shockSa.setActivatingPlayer(opp);
        shockSa.getTargets().add(p);
        game.getStack().add(shockSa);
        final V2Controller seat = seat(game);
        final V2Opt.Built opt = option(game, p, knot);
        for (int x = 0; x <= 3; x++) {
            final List<Asked> asks = asked(seat, opt, Map.of("X", x), null);
            Asked delve = null;
            for (final Asked a : asks) {
                delve = a.cb.startsWith("chooseCardsToDelve") ? a : delve;
            }
            if (x == 0) {
                AssertJUnit.assertNull("nothing generic to delve at 0: " + asks, delve);
                continue;
            }
            AssertJUnit.assertNotNull(asks.toString(), delve);
            AssertJUnit.assertEquals("X " + x + ": " + delve, x, delve.min);
            AssertJUnit.assertEquals("X " + x + ": " + delve, x, delve.max);
            for (int k = 0; k <= x; k++) {
                final int n = k;
                final boolean judged = pays(seat, opt, Map.of("X", x), q -> {
                    if (!q.cb.startsWith("chooseCardsToDelve")) {
                        return null;
                    }
                    final List<Integer> first = new ArrayList<>();
                    for (int i = 0; i < n; i++) {
                        first.add(i);
                    }
                    return first;
                });
                AssertJUnit.assertEquals("X " + x + " delving " + k, k == x, judged);
            }
        }
    }

    // ------------------------------------------------------------------
    // the listing's verdict against the judge, on the boards of point 6

    /** Snow, 2-brid, a reflected land, Cemetery Prowler and the opponent's Cauldron: each listed verdict is the
     *  judge's. */
    @Test
    public void theListingAgreesWithTheJudge() {
        for (int arm = 0; arm < 2; arm++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCard(arm == 0 ? "Forest" : "Snow-Covered Forest", p);
            final Card golem = addCardToZone("Icehide Golem", p, ZoneType.Hand);
            listed(seat(game), game, p, golem, arm == 1);
        }
        final int[][] boards = {{3, 0}, {0, 3}, {0, 6}, {1, 4}, {1, 3}};
        final boolean[] open = {true, false, true, true, false};
        for (int i = 0; i < boards.length; i++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCards("Swamp", boards[i][0], p);
            addCards("Mountain", boards[i][1], p);
            final Card beseech = addCardToZone("Beseech the Queen", p, ZoneType.Hand);
            listed(seat(game), game, p, beseech, open[i]);
        }
        for (int arm = 0; arm < 2; arm++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCards("Island", 1, p);
            untapped("Reflecting Pool", p);
            final Card card = addCardToZone(arm == 0 ? "Academy Loremaster" : "Ajani's Sunstriker", p, ZoneType.Hand);
            listed(seat(game), game, p, card, arm == 0);
        }
        for (int forests = 2; forests <= 3; forests++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCards("Forest", forests, p);
            final Card prowler = addCardToZone("Cemetery Prowler", p, ZoneType.Hand);
            listed(seat(game), game, p, prowler, forests == 3);
        }
        for (int mountains = 3; mountains <= 4; mountains++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCard("Agatha's Soul Cauldron", oppOf(game));
            addCards("Mountain", mountains, p);
            final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
            listed(seat(game), game, p, giant, mountains == 4);
        }
    }
}
