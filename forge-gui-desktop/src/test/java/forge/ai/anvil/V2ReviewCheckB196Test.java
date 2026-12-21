package forge.ai.anvil;

import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * Witnesses for the review's §4 note on O-196 and copies, at the branch tip (fda98fc0af and after): what a changed
 * face-up card writes when its last keyword or colour goes, and what an anonymous face-up copy of a face-down
 * creature writes.
 */
public class V2ReviewCheckB196Test extends V2SeatFixture {

    private String board(final Game game, final Player p) {
        sit(game, p, new Script());
        frame(game);
        round(game);
        final List<String> d = records("dec");
        return d.get(d.size() - 1);
    }

    /** Humility on Serra Angel: the angel loses flying and vigilance. It is written with `ty` and without `kw`. */
    @Test
    public void aCardThatLosesEveryKeywordWritesNoKw() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Humility", oppOf(game));
        final Card angel = ready("Serra Angel", p);
        final String e = V2ChangedTest.entity(board(game, p), angel);
        System.out.println("ENT196 humility " + e);
        AssertJUnit.assertTrue("changed: " + e, e.contains("\"ty\":"));
        AssertJUnit.assertTrue("an explicit empty keyword list: " + e, e.contains("\"kw\":[]"));
    }

    /** A token copy of a face-down creature is a nameless 2/2 creature: does it carry its type? */
    @Test
    public void anAnonymousCopyOfAFaceDownCreatureShowsItsType() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card guide = addCard("Abzan Guide", p);
        guide.turnFaceDown(true);
        guide.setSickness(false);
        addCards("Island", 3, p);
        final Card quasi = addCardToZone("Quasiduplicate", p, ZoneType.Hand);
        final Script script = new Script().play(quasi);
        script.on("chooseTargetsFor", null, a -> picks(a, "\"e\":" + guide.getId()));
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
        Card token = null;
        for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
            if (c.isToken()) {
                token = c;
            }
        }
        AssertJUnit.assertNotNull(state(game), token);
        final List<String> d = records("dec");
        final String e = V2ChangedTest.entity(d.get(d.size() - 1), token);
        System.out.println("ENT196 copy " + e);
        AssertJUnit.assertTrue("the copy's types: " + e, e.contains("\"ty\":[\"Creature\"]"));
    }

    /** Corrections table, "colourless included": Reflecting Pool beside a tapped Wastes can make {C}; Sol Ring
     *  costs {1}. */
    @Test
    public void aReflectingPoolThatCanMakeOnlyColourlessPaysSolRing() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card wastes = addCard("Wastes", p);
        wastes.setTapped(true);
        final Card pool = addCard("Reflecting Pool", p);
        pool.setTapped(false);
        final Card ring = addCardToZone("Sol Ring", p, ZoneType.Hand);
        final Script script = new Script().play(ring);
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
        final java.util.Map<String, Integer> n = counters(game);
        System.out.println("ENT196 pool " + zone(game, ring) + " " + n + script.dump());
        AssertJUnit.assertEquals("Sol Ring paid with the Pool's {C}: " + n + script.dump(), ZoneType.Battlefield,
                zone(game, ring));
    }
}
