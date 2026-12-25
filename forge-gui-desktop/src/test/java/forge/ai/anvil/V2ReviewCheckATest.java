package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.card.mana.ManaAtom;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * A check of Astra's review of interface version 6 as built (data/runs/gpt-2026-12-20-v6-built/out.md, sections 1
 * to 3). Each test asserts what a correct seat would do; a failing assertion is a reproduced defect.
 */
public class V2ReviewCheckATest extends V2SeatFixture {

    private static List<Integer> l(final Integer... xs) {
        return new ArrayList<>(List.of(xs));
    }

    private static V2Opt.Built option(final Game game, final Player p, final Card host) {
        for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
            if (b.way.base.getHostCard() == host && !b.way.base.isLandAbility()) {
                return b;
            }
        }
        throw new AssertionError("no option of " + host + " passes the engine's play test");
    }

    private static V2BoundTest.Asked xAsk(final V2Controller seat, final V2Opt.Built opt) {
        for (final V2BoundTest.Asked a : V2BoundTest.asked(seat, opt, new HashMap<>(), null)) {
            if (a.form.equals("number") && "X".equals(a.q) && a.cb.startsWith("announceRequirements")) {
                return a;
            }
        }
        throw new AssertionError("no X ask");
    }

    private Card untapped(final String name, final Player p) {
        final Card c = addCard(name, p);
        c.setTapped(false);
        c.setSickness(false);
        return c;
    }

    // ------------------------------------------------------------------
    // section 1: payable answers that disappear

    /** 1a. Whir of Invention, three Islands, Prophetic Prism: X=1 by improvising the Prism. */
    @Test
    public void s1a_whirPrismImproviseX1() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 3, p);
        untapped("Prophetic Prism", p);
        final Card whir = addCardToZone("Whir of Invention", p, ZoneType.Hand);
        final V2Controller seat = sit(game, p, new Script());
        final V2Opt.Built opt = option(game, p, whir);
        final boolean judged1 = V2BoundTest.pays(seat, opt, Map.of("X", 1));
        final V2BoundTest.Asked x = xAsk(seat, opt);
        AssertJUnit.assertTrue("the judge pays X=1 (sanity)", judged1);
        AssertJUnit.assertTrue("X=1 is offered: " + x, x.hi >= 1);
    }

    /** 1b. Stonecoil Serpent, untapped Wizard's Rockets, Pit Automaton: Automaton's {C}{C} pays Rockets' X=2. */
    @Test
    public void s1b_serpentRocketsAutomatonX2() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        untapped("Wizard's Rockets", p);
        untapped("Pit Automaton", p);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        final V2Controller seat = sit(game, p, new Script());
        final V2Opt.Built opt = option(game, p, coil);
        final V2BoundTest.Asked x = xAsk(seat, opt);
        final boolean judged2 = V2BoundTest.pays(seat, opt, Map.of("X", 2));
        AssertJUnit.assertEquals("X=2 offered iff the judge pays it: " + x + " judged=" + judged2 + " " + seat.audit.judged,
                judged2, x.hi >= 2);
        AssertJUnit.assertTrue("X=2 is offered: " + x + " judged=" + judged2 + " " + seat.audit.judged, x.hi >= 2);
    }

    /** 1c. Lightning Bolt, Rosheen Meanderer and Wizard's Rockets: Rosheen pays Rockets' X=1, which makes red. */
    @Test
    public void s1c_boltRosheenRockets() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        untapped("Wizard's Rockets", p);
        untapped("Rosheen Meanderer", p);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        final V2Controller seat = sit(game, p, new Script());
        final V2Opt.Built opt = option(game, p, bolt);
        final boolean judged = V2BoundTest.pays(seat, opt, new HashMap<>());
        AssertJUnit.assertNull("Bolt listed open: shut=" + opt.shut + " judged=" + judged + " " + seat.audit.judged, opt.shut);
    }

    /** 1d. Sol Ring, untapped Reflecting Pool, tapped Wastes: the Pool makes {C}. */
    @Test
    public void s1d_solRingReflectingPoolColourless() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Reflecting Pool", p).setTapped(false);
        addCard("Wastes", p).setTapped(true);
        final Card ring = addCardToZone("Sol Ring", p, ZoneType.Hand);
        final V2Controller seat = sit(game, p, new Script());
        final V2Opt.Built opt = option(game, p, ring);
        AssertJUnit.assertNull("listed open: " + opt.shut, opt.shut);
        for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
            if (c.getName().equals("Reflecting Pool")) {
                for (final SpellAbility ma : c.getManaAbilities()) {
                    ma.setActivatingPlayer(p);
                    System.err.println("[check-a] reflectable " + forge.game.card.CardUtil.getReflectableManaColors(ma));
                }
            }
        }
        final boolean judged = V2BoundTest.pays(seat, opt, new HashMap<>());
        AssertJUnit.assertTrue("the Pool pays Sol Ring: " + seat.audit.judged, judged);
    }

    /** 1d (live): the seat plays Sol Ring and picks the Pool. */
    @Test
    public void s1d_solRingReflectingPoolLive() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Reflecting Pool", p).setTapped(false);
        addCard("Wastes", p).setTapped(true);
        final Card ring = addCardToZone("Sol Ring", p, ZoneType.Hand);
        final Script script = new Script().play(ring);
        final V2Controller c = sit(game, p, script);
        frame(game);
        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertNotNull(script.dump(), chosen);
        final boolean ok = c.playChosenSpellAbility(chosen.get(0));
        final Map<String, Integer> n = counters(game);
        AssertJUnit.assertTrue("Sol Ring stands: " + n + dumpDecs(), ok);
    }

    /** 1e. Whir, owned by the opponent, in exile under Tinybones (mana of any type), three Mountains, Ornithopter:
     *  X=1 by improvising the Ornithopter and spending red as blue. Gonti's permission is the same MayPlayIgnoreType. */
    @Test
    public void s1e_whirFromExileWithAnyTypeAndImprovise() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 3, p);
        final Card thopter = untapped("Ornithopter", p);
        untapped("Tinybones, Bauble Burglar", p);
        final Card whir = addCardToZone("Whir of Invention", oppOf(game), ZoneType.Exile);
        whir.addCounterInternal(CounterEnumType.STASH, 1, p, false, null, null);
        game.getAction().checkStaticAbilities();
        final Script script = new Script().play(whir);
        script.on("announceRequirements", null, a -> l(1));
        script.on("chooseCardsForConvokeOrImprovise", null, a -> has(a.opts, e(thopter)) ? picks(a, e(thopter)) : null);
        final V2Controller c = sit(game, p, script);
        frame(game);
        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertNotNull("Whir is offered" + script.dump(), chosen);
        final boolean ok = c.playChosenSpellAbility(chosen.get(0));
        final Map<String, Integer> n = counters(game);
        AssertJUnit.assertTrue("Whir at X=1 stands: " + n + script.dump(), ok);
    }

    /** 1f. Into the Roil cast by an effect, two Islands, Inspiring Statuary and Spellbook: the kicker is payable by
     *  improvising both generic mana, so the optional-cost ask offers it. */
    @Test
    public void s1f_intoTheRoilKickerWithStackGrantedImprovise() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 2, p);
        untapped("Inspiring Statuary", p);
        untapped("Spellbook", p);
        addCard("Grizzly Bears", oppOf(game));
        fillLibrary(p, 3);
        final Card roil = addCardToZone("Into the Roil", p, ZoneType.Hand);
        final Script script = new Script();
        script.on("playSaFromPlayEffect", null, a -> List.of(1));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final SpellAbility sa = roil.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        c.playSaFromPlayEffect(sa);
        final List<Dec> asked = decs("chooseOptionalCosts", null);
        AssertJUnit.assertEquals(lines.toString(), 1, asked.size());
        final Map<String, Integer> n = counters(game);
        AssertJUnit.assertFalse("the kicked cast is offered: " + n + " " + asked.get(0).line, asked.get(0).forced);
    }

    /** 1 (floating colourless): a floating {C} is in the observation's mana. */
    @Test
    public void s1g_floatingColourlessIsObserved() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        p.getManaPool().addMana(new Mana((byte) ManaAtom.COLORLESS, coil, null, p));
        sit(game, p, new Script());
        frame(game);
        final String snap = V2Frame.snapshot(game);
        AssertJUnit.assertEquals("pool holds one", 1, p.getManaPool().totalMana());
        AssertJUnit.assertTrue("the snapshot shows floating mana: " + snap, snap.contains("\"mana\":{"));
    }

    // ------------------------------------------------------------------
    // section 2: the judge

    /** 2a. A judged play whose activation fails (the Pool's reflect_none) writes a drop mark into the frame. */
    @Test
    public void s2a_aJudgedPlayWritesNoDrop() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Reflecting Pool", p).setTapped(false);
        addCard("Wastes", p).setTapped(true);
        final Card ring = addCardToZone("Sol Ring", p, ZoneType.Hand);
        final V2Controller seat = sit(game, p, new Script());
        frame(game);
        AssertJUnit.assertNull("the seat passes: a real priority ask is written first", seat.chooseSpellAbilityToPlay());
        V2Frame.flush();
        final int before = lines.size();
        AssertJUnit.assertTrue("a real ask is in the frame", V2Frame.lastAsk(game) >= 0);
        V2BoundTest.pays(seat, option(game, p, ring), new HashMap<>());
        V2Frame.flush();
        final List<String> after = new ArrayList<>(lines.subList(before, lines.size()));
        AssertJUnit.assertEquals("a judged play writes nothing: " + after, 0, after.size());
    }

    /** 2c. With the bound unread, the judge's "one past the top" play falls back to a seeded X and still reports
     *  x_above (the hundred-mana board of V2BoundTest, arm 0). */
    @Test
    public void s2c_xAboveWithoutAnAboveValue() throws Exception {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card coil = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        for (int i = 0; i < 100; i++) {
            p.getManaPool().addMana(new Mana((byte) ManaAtom.COLORLESS, coil, null, p));
        }
        addCard("Contamination", p);
        final V2Controller seat = sit(game, p, new Script());
        final V2Opt.Built opt = option(game, p, coil);
        final java.lang.reflect.Method m = V2Audit.class.getDeclaredMethod("judgeAll", V2Opt.Built.class,
                boolean.class);
        m.setAccessible(true);
        final String r = (String) m.invoke(seat.audit, opt, true);
        AssertJUnit.assertFalse("no X above a read bound was tried, yet the verdict is " + r, r.equals("x_above"));
    }

    // ------------------------------------------------------------------
    // section 3: refusals

    /** 3a. A faulted X on a payable Blaze: the option is closed `exhausted` (a sound closure). */
    @Test
    public void s3a_aFaultedAnnouncementDoesNotExhaustAPayableOption() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 3, p);
        final Card blaze = addCardToZone("Blaze", p, ZoneType.Hand);
        final Script script = new Script().play(blaze).play(blaze);
        script.on("announceRequirements", null, a -> FAULT);
        final V2Controller c = sit(game, p, script);
        frame(game);
        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertFalse(c.playChosenSpellAbility(chosen.get(0)));
        final List<SpellAbility> again = c.chooseSpellAbilityToPlay();
        final List<String> undo = marks("undo");
        final Map<String, Integer> n = counters(game);
        AssertJUnit.assertFalse("Blaze closed as exhausted after a fault: " + undo + " " + n,
                undo.toString().contains("\"closed\":\"exhausted\""));
        AssertJUnit.assertNotNull("Blaze still offered", again);
    }

    /** 3b. Reunion of the House: Craw Wurm (6), Shivan Dragon (5), Char-Rumbler (-1). Picked 6,5,-1 the set fails
     *  the running power check; picked -1,6,5 it stands. The re-ask must not exclude the set. */
    @Test
    public void s3b_reunionOrderSensitiveSet() {
        for (int arm = 1; arm >= 0; arm--) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCards("Plains", 7, p);
            final Card craw = addCardToZone("Craw Wurm", p, ZoneType.Graveyard);
            final Card shivan = addCardToZone("Shivan Dragon", p, ZoneType.Graveyard);
            final Card rumbler = addCardToZone("Char-Rumbler", p, ZoneType.Graveyard);
            final Card reunion = addCardToZone("Reunion of the House", p, ZoneType.Hand);
            final Script script = new Script().play(reunion);
            final int a0 = arm;
            final List<List<List<Integer>>> outs = new ArrayList<>();
            script.on("chooseTargetsFor", "target", a -> {
                outs.add(new ArrayList<>(a.out));
                if (a0 == 1) {
                    return picks(a, e(rumbler), e(craw), e(shivan));
                }
                return outs.size() == 1 ? picks(a, e(craw), e(shivan), e(rumbler))
                        : picks(a, e(craw), e(shivan));
            });
            final V2Controller c = sit(game, p, script);
            frame(game);
            final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
            final boolean ok = c.playChosenSpellAbility(chosen.get(0));
            // in either pick order the set's total is 10, and the set stands at once (O-181)
            resolve(game);
            AssertJUnit.assertTrue("arm " + arm + ": the cast stands" + script.dump(), ok);
            AssertJUnit.assertEquals("arm " + arm + ": asked once" + script.dump(), 1, outs.size());
            AssertJUnit.assertEquals("all three return", ZoneType.Battlefield, zone(game, craw));
            AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, shivan));
            AssertJUnit.assertEquals(ZoneType.Battlefield, zone(game, rumbler));
        }
    }

    /** Undo twin: a commander's X refused at 50 is retried at 3 from the same listing and stands, as from the hand. */
    @Test
    public void s3u_aCommandersRefusedCastIsRetriedFromTheSameListing() {
        for (int arm = 0; arm < 3; arm++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final Card coil = addCardToZone("Stonecoil Serpent", p, arm == 0 ? ZoneType.Hand : ZoneType.Command);
            if (arm >= 1) {
                p.addCommander(coil);
            }
            if (arm == 2) {
                p.incCommanderCast(coil);
            }
            for (int i = 0; i < 3; i++) {
                p.getManaPool().addMana(new Mana((byte) ManaAtom.COLORLESS, coil, null, p));
            }
            addCard("Contamination", p);
            game.getAction().checkStaticAbilities();
            final Script script = new Script().play(coil).play(coil);
            final int[] k = {0};
            final int a0 = arm;
            script.on("announceRequirements", null, a -> l(k[0]++ == 0 ? 50 : (a0 == 2 ? 1 : 3)));
            final V2Controller c = sit(game, p, script);
            frame(game);
            List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
            final SpellAbility first = chosen.get(0);
            AssertJUnit.assertFalse("arm " + arm + ": X 50 cannot be paid", c.playChosenSpellAbility(first));
            final Card hostAfterUndo = first.getHostCard();
            chosen = c.chooseSpellAbilityToPlay();
            AssertJUnit.assertNotNull("arm " + arm + ": offered again" + script.dump(), chosen);
            System.err.println("[check-a] arm " + arm + " first=" + System.identityHashCode(first) + " again="
                    + System.identityHashCode(chosen.get(0)) + " host after undo " + hostAfterUndo + " zone "
                    + (hostAfterUndo.getZone() == null ? null : hostAfterUndo.getZone().getZoneType()) + " game's "
                    + game.getCardState(coil).getZone() + " own sa " + coil.getSpellAbilities().contains(first)
                    + " copy " + first.isCopied() + " mayPlay " + first.getMayPlay());
            final boolean ok = c.playChosenSpellAbility(chosen.get(0));
            AssertJUnit.assertTrue("arm " + arm + ": the retry at X 3 stands (host after undo " + hostAfterUndo
                    + " in " + (hostAfterUndo.getZone() == null ? null : hostAfterUndo.getZone().getZoneType())
                    + ", same sa " + (chosen.get(0) == first) + ")" + script.dump() + dumpDecs(), ok);
        }
    }

    /** Undo twin, the review's witness: Fireball cast from the command zone with tax, refused at X 50, retried. */
    @Test
    public void s3v_fireballFromTheCommandZoneRetried() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card fb = addCardToZone("Fireball", p, ZoneType.Command);
        p.addCommander(fb);
        p.incCommanderCast(fb);
        for (int i = 0; i < 4; i++) {
            p.getManaPool().addMana(new Mana((byte) ManaAtom.RED, fb, null, p));
        }
        addCard("Contamination", p);
        game.getAction().checkStaticAbilities();
        final Script script = new Script().play(fb).play(fb);
        final int[] k = {0};
        script.on("announceRequirements", null, a -> l(k[0]++ == 0 ? 50 : 1));
        final V2Controller c = sit(game, p, script);
        frame(game);
        List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        final SpellAbility first = chosen.get(0);
        AssertJUnit.assertFalse(c.playChosenSpellAbility(first));
        System.err.println("[check-a] fireball own sa " + fb.getSpellAbilities().contains(first) + " host "
                + first.getHostCard() + " " + first.getHostCard().getZone());
        chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertNotNull(script.dump(), chosen);
        final boolean ok = c.playChosenSpellAbility(chosen.get(0));
        AssertJUnit.assertTrue("the retry at X 1 stands, same sa " + (chosen.get(0) == first) + script.dump()
                + dumpDecs(), ok);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, fb));
    }
}
