package forge.ai.anvil;

import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * Interface version 6, point 10 (registry O-195): an attempt that did not stand inside an action that stood is
 * marked. A mana ability the seat chooses in a payment and the engine then refuses is marked `drop`, with the
 * payment's invocation and the first ask of the attempt, and the payment and the action go on.
 */
public class V2AttemptTest extends V2SeatFixture {

    /** Wizard's Rockets is picked to pay Lightning Bolt's {R}; its own X is announced by a fault, which the
     *  heuristic answers with no number, so the engine cancels the activation. The Mountain then pays, and the
     *  Bolt stands. The pick of the Rockets and the announcement are the attempt that did not stand. */
    @Test
    public void aMananAbilityTheEngineRefusesInsideACastThatStandsIsMarkedDrop() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        final Card mountain = addCard("Mountain", p);
        final Card rockets = addCard("Wizard's Rockets", p);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        final Script script = new Script().play(bolt);
        final boolean[] tried = {false};
        script.on("payManaCost", "source", a -> {
            if (!tried[0] && has(a.opts, e(rockets))) {
                tried[0] = true;
                return picks(a, e(rockets));
            }
            return null;
        });
        script.on("announceRequirements", null, a -> FAULT);
        script.on("chooseTargetsFor", null, a -> a.opts.size() > 1 ? picks(a, "\"pi\":0") : null);
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);

        AssertJUnit.assertTrue("the Rockets were picked" + script.dump(), tried[0]);
        AssertJUnit.assertEquals("the Bolt stood" + script.dump(), ZoneType.Graveyard, zone(game, bolt));
        AssertJUnit.assertEquals(17, opp.getLife());
        AssertJUnit.assertTrue(mountain.isTapped());
        AssertJUnit.assertEquals("the Rockets are where they were", ZoneType.Battlefield, zone(game, rockets));

        final List<String> drops = marks("drop");
        AssertJUnit.assertEquals("one attempt did not stand: " + lines, 1, drops.size());
        final String drop = drops.get(0);
        final List<Dec> sources = decs("payManaCost", "source");
        AssertJUnit.assertFalse(sources.isEmpty());
        final Dec pick = sources.get(0);
        AssertJUnit.assertTrue("the drop names the payment's invocation: " + drop, drop.contains(
                "\"call\":" + pick.call + ","));
        AssertJUnit.assertTrue("and the attempt's first ask, the pick of the Rockets: " + drop, drop.contains(
                "\"from\":" + pick.s + ","));
        AssertJUnit.assertTrue(drop, drop.contains("\"why\":\"activation_refused\""));
        AssertJUnit.assertTrue("the payment went on in the same invocation", sources.size() > 1
                && sources.get(sources.size() - 1).call == pick.call);
        AssertJUnit.assertTrue("the drop comes before the payment's next ask",
                Long.parseLong(num(drop, "s")) < sources.get(sources.size() - 1).s);
        AssertJUnit.assertEquals("the action stood", 1, marks("commit").size());
        AssertJUnit.assertTrue(marks("undo").isEmpty());
    }

    /** A payment whose every activation stands writes no drop. */
    @Test
    public void aPaymentWhoseActivationsStandWritesNoDrop() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Mountain", p);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        final Script script = new Script().play(bolt);
        script.on("chooseTargetsFor", null, a -> a.opts.size() > 1 ? picks(a, "\"pi\":0") : null);
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        AssertJUnit.assertEquals(ZoneType.Graveyard, zone(game, bolt));
        AssertJUnit.assertTrue(marks("drop").isEmpty());
    }

    /** A cast an effect offers, which the seat accepts and cannot pay: at resolution no mark of ours stands, so
     *  the engine refuses the cast by its own procedure, and the yes and every ask after it are marked `drop`. */
    @Test
    public void aCastAtResolutionTheEngineRefusesIsMarkedDropFromItsYes() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final Script script = new Script();
        script.on("playSaFromPlayEffect", null, a -> List.of(1));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final forge.game.spellability.SpellAbility sa = bears.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        AssertJUnit.assertFalse("the cast is refused" + script.dump(), c.playSaFromPlayEffect(sa));
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, bears));
        final List<Dec> yes = decs("playSaFromPlayEffect", null);
        AssertJUnit.assertEquals(lines.toString(), 1, yes.size());
        final List<String> drops = marks("drop");
        AssertJUnit.assertEquals(lines.toString(), 1, drops.size());
        AssertJUnit.assertTrue(drops.get(0), drops.get(0).contains("\"call\":-1,\"from\":" + yes.get(0).s + ","));
        AssertJUnit.assertTrue(drops.get(0), drops.get(0).contains("\"why\":\"cast_refused\""));
    }

    /** New targets the engine refuses after the seat's yes to changing them: the old targets are kept, and the yes
     *  and the asks after it are marked `drop` (point 10; Astra's review of the build, 5b). */
    @Test
    public void refusedNewTargetsAreMarkedDropFromTheYes() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player o = oppOf(game);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        final forge.game.spellability.SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        sa.getTargets().add(o);
        final Script script = new Script();
        script.on("chooseNewTargetsFor", null, a -> a.form.equals("yes_no") ? List.of(1) : a.firstOpen());
        final V2Controller c = sit(game, p, script);
        frame(game);
        AssertJUnit.assertNull("no new target passes the filter" + script.dump(),
                c.chooseNewTargetsFor(sa, x -> false, true));
        AssertJUnit.assertTrue("the old target is kept", sa.getTargets().contains(o));
        final List<Dec> yes = decs("chooseNewTargetsFor", null);
        AssertJUnit.assertFalse(lines.toString(), yes.isEmpty());
        final List<String> drops = marks("drop");
        AssertJUnit.assertEquals(lines.toString(), 1, drops.size());
        AssertJUnit.assertTrue(drops.get(0), drops.get(0).contains("\"from\":" + yes.get(0).s + ","));
        AssertJUnit.assertTrue(drops.get(0), drops.get(0).contains("\"why\":\"retarget_refused\""));
    }
}
