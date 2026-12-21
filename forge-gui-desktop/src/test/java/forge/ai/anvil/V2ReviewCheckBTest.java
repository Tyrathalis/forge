package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.card.mana.ManaAtom;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.player.PlayerController;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollection;

/**
 * Witnesses for the check of Astra's review of interface version 6 as built (sections 4 and 5). Each test asserts
 * the property the design states; a failure is the review's defect reproduced.
 */
public class V2ReviewCheckBTest extends V2SeatFixture {

    private static final Pattern AK = Pattern.compile("\"ak\":\"([0-9a-f]{16})\"");

    private String ownKey() {
        for (final String l : lines) {
            final Matcher m = Pattern.compile("\"face\":\\{\"ak\":\"([0-9a-f]{16})\"").matcher(l);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    /** Every place the face-down spell's own key is written, outside a `face` object. */
    private List<String> bare(final String own) {
        final List<String> out = new ArrayList<>();
        for (final String l : lines) {
            final Matcher m = AK.matcher(l);
            while (m.find()) {
                if (!m.group(1).equals(own)) {
                    continue;
                }
                final String before = l.substring(Math.max(0, m.start() - 8), m.start());
                if (!"\"face\":{".equals(before)) {
                    out.add(l);
                }
            }
        }
        return out;
    }

    /** §4, stack and events: a hand card the other seat was shown, cast face down beside another hand card. The
     *  other seat cannot tell which of the two was cast; the cast event must not name it by its key. */
    private void castKnownFaceDown(final boolean pool) {
        castKnownFaceDown(pool, false);
    }

    private void castKnownFaceDown(final boolean pool, final boolean free) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final int seat = game.getRegisteredPlayers().indexOf(p);
        final int other = 1 - seat;
        final Card guide = addCardToZone("Abzan Guide", p, ZoneType.Hand);
        addCardToZone("Ainok Tracker", p, ZoneType.Hand);
        if (free) {
            addCard("Kadena, Slinking Sorcerer", p);
        } else if (pool) {
            for (int i = 0; i < 3; i++) {
                p.getManaPool().addMana(new Mana((byte) ManaAtom.COLORLESS, guide, null, p));
            }
        } else {
            addCards("Plains", 3, p);
        }
        final Script script = new Script().play(guide, "face down");
        sit(game, p, script);
        frame(game);
        V2Frame.show(game, other, List.of(guide), false, "hand", seat, "reveal");
        round(game);
        round(game);
        resolve(game);
        round(game);
        AssertJUnit.assertTrue(state(game), game.getCardState(guide).isFaceDown());
        final String own = ownKey();
        AssertJUnit.assertNotNull("the stack entry holds the own key in face: " + lines, own);
        final List<String> bare = bare(own);
        AssertJUnit.assertTrue("pool=" + pool + " free=" + free + ": the face-down spell's own key written outside face, to every "
                + "seat:\n" + String.join("\n", bare), bare.isEmpty());
    }

    @Test
    public void aShownHandCardCastFaceDownFromThePoolKeepsItsKey() {
        castKnownFaceDown(true);
    }

    @Test
    public void aShownHandCardCastFaceDownForNothingKeepsItsKey() {
        castKnownFaceDown(false, true);
    }

    @Test
    public void aShownHandCardCastFaceDownWithLandsKeepsItsKey() {
        castKnownFaceDown(false);
    }

    /** §5: Chord of Calling at X 1 with three Forests, two red creatures and a green one. Both reds are answered
     *  as the convoke set; one pays the {1}, the other can pay nothing and is skipped. The set the frame records
     *  must be the set the engine applied. */
    @Test
    public void aConvokeSetIsAppliedAsItIsRecorded() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Forest", 3, p);
        final Card r1 = addCard("Raging Goblin", p);
        final Card r2 = addCard("Goblin Piker", p);
        addCard("Grizzly Bears", p);
        final Card chord = addCardToZone("Chord of Calling", p, ZoneType.Hand);
        final Script script = new Script().play(chord);
        script.on("announceRequirements", null, a -> List.of(1));
        // both red creatures first, of which only one can pay (the generic part); then the one alone
        final int[] asked = {0};
        script.on("chooseCardsForConvokeOrImprovise", null,
                a -> ++asked[0] == 1 ? picks(a, e(r1), e(r2)) : picks(a, e(r1)));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertTrue(script.dump(), c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals(script.dump(), ZoneType.Stack, zone(game, chord));
        final List<Dec> sets = decs("chooseCardsForConvokeOrImprovise", null);
        final Map<String, Integer> n = counters(game);
        // the set with a member that pays nothing is refused at the ask, and the set that stands is applied whole
        // (O-195)
        AssertJUnit.assertEquals(sets + "; counters " + n, 2, sets.size());
        AssertJUnit.assertEquals("counters " + n, 1, (int) n.getOrDefault("set_idle", 0));
        AssertJUnit.assertTrue("the set recorded last is the set applied", r1.isTapped());
        AssertJUnit.assertFalse(r2.isTapped());
    }

    /** §5: a split card a hideaway land plays. The seat says yes to the play, picks a half, and is then asked to
     *  play again, since the yes is linked to the cast only by no ask between. */
    @Test
    public void aSplitCardAPlayEffectPlaysIsAgreedOnce() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bridge = addCard("Mosswort Bridge", p);
        bridge.setTapped(false);
        addCard("Forest", p);
        addCard("Craw Wurm", p);
        addCard("Craw Wurm", p);
        addCard("Grizzly Bears", oppOf(game));
        final Card hidden = addCardToZone("Fire // Ice", p, ZoneType.Exile);
        hidden.turnFaceDown(true);
        hidden.addMayLookFaceDownExile(p);
        hidden.setExiledWith(bridge);
        bridge.addExiledCard(hidden);
        final Script script = new Script().play(bridge, "play the exiled");
        script.on("confirmAction", null, a -> List.of(1));
        script.on("playSaFromPlayEffect", null, a -> List.of(1));
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
        AssertJUnit.assertEquals(script.dump(), 1, script.of("confirmAction", null).size());
        AssertJUnit.assertEquals("the half asked: " + script.dump(), 1, script.of("getAbilityToPlay", null).size());
        AssertJUnit.assertEquals("one yes for one play: " + script.dump(), 0,
                script.of("playSaFromPlayEffect", null).size());
    }

    // ------------------------------------------------------------------
    // §5, the loop cap: callbacks the stock seat counts and v2's live seat does not

    private Game game;
    private SpellAbility sa;

    private PlayerController sitLoop(final boolean v2) {
        game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        sa = bears.getFirstSpellAbility();
        final PlayerController c = v2 ? new V2Controller(game, p, p.getLobbyPlayer(), new Script())
                : new CensusPlayerController(game, p, p.getLobbyPlayer());
        p.dangerouslySetController(c);
        if (v2) {
            frame(game);
        }
        return c;
    }

    private int run(final int n, final java.util.function.Consumer<Integer> call) {
        for (int i = 1; i <= n; i++) {
            call.accept(i);
            if (game.isGameOver()) {
                return i;
            }
        }
        return 0;
    }

    private void prevent(final PlayerController c) {
        sa.setActivatingPlayer(oppOf(game));
        c.payCostToPreventEffect(new Cost("1", false), sa, true, new FCollection<>(game.getPlayers()));
    }

    @Test
    public void aRepeatedAlreadyPaidPreventionCapsV2AsTheStockSeat() {
        final StringBuilder sb = new StringBuilder();
        final int[] at = new int[2];
        for (final boolean v2 : new boolean[] {false, true}) {
            final PlayerController c = sitLoop(v2);
            at[v2 ? 1 : 0] = run(300, i -> prevent(c));
            sb.append(v2 ? "v2" : "stock").append(" capped at ").append(at[v2 ? 1 : 0]).append(" (")
                    .append(game.getAnvilCapReason()).append("); ");
            closeFrame();
        }
        AssertJUnit.assertEquals(sb.toString(), at[0], at[1]);
    }

    @Test
    public void aPreventionBetweenNumbersBreaksTheStreakOnV2AsOnTheStockSeat() {
        final StringBuilder sb = new StringBuilder();
        final int[] at = new int[2];
        for (final boolean v2 : new boolean[] {false, true}) {
            final PlayerController c = sitLoop(v2);
            at[v2 ? 1 : 0] = run(600, i -> {
                c.chooseNumber(sa, "t", 0, 3);
                if (!game.isGameOver()) {
                    prevent(c);
                }
            });
            sb.append(v2 ? "v2" : "stock").append(" capped at ").append(at[v2 ? 1 : 0]).append(" (")
                    .append(game.getAnvilCapReason()).append("); ");
            closeFrame();
        }
        AssertJUnit.assertEquals(sb.toString(), at[0], at[1]);
    }
}
