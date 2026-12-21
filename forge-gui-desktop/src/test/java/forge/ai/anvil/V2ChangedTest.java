package forge.ai.anvil;

import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;

/**
 * Interface version 6, point 4 (registry O-196): where an effect makes a face-up card's types, colours or keywords
 * differ from its printed card's, the card is written with `ty`, `col` and `kw` as a face-down card is, so a reader
 * takes them over the card's row; a card that is its printed self is written without them.
 */
public class V2ChangedTest extends V2SeatFixture {

    /** The seat's last observation, after one priority round with `script`. */
    private String board(final Game game, final Player p, final Script script) {
        sit(game, p, script);
        frame(game);
        round(game);
        final List<String> d = records("dec");
        AssertJUnit.assertFalse("a priority ask was written", d.isEmpty());
        return d.get(d.size() - 1);
    }

    /** The entity of card `c` in an observation, braces matched. */
    static String entity(final String dec, final Card c) {
        final String head = "{\"e\":" + c.getId() + ",";
        final int at = dec.indexOf(head);
        AssertJUnit.assertTrue("card " + c + " is in " + dec, at >= 0);
        int depth = 0;
        for (int i = at; i < dec.length(); i++) {
            final char ch = dec.charAt(i);
            if (ch == '{') {
                depth++;
            } else if (ch == '}' && --depth == 0) {
                return dec.substring(at, i + 1);
            }
        }
        throw new AssertionError(dec);
    }

    @Test
    public void aCardThatIsItsPrintedSelfIsWrittenWithoutCharacteristics() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", p);
        final Card plains = addCard("Plains", p);
        final String dec = board(game, p, new Script());
        for (final Card c : new Card[] { bear, plains }) {
            final String e = entity(dec, c);
            AssertJUnit.assertFalse(e, e.contains("\"ty\"") || e.contains("\"col\"") || e.contains("\"kw\""));
        }
    }

    @Test
    public void aLandAnEffectMakesACreatureShowsItsTypes() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Nature's Revolt", oppOf(game));
        final Card plains = addCard("Plains", p);
        final String e = entity(board(game, p, new Script()), plains);
        AssertJUnit.assertTrue(e, e.contains("\"pt\":[2,2],\"ty\":[\"Basic\",\"Creature\",\"Land\",\"Plains\"]"));
        AssertJUnit.assertFalse("a plains is colourless: " + e, e.contains("\"col\""));
    }

    @Test
    public void aCreatureAnEffectGivesFlyingShowsTheKeyword() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Levitation", p);
        final Card bear = ready("Grizzly Bears", p);
        final String e = entity(board(game, p, new Script()), bear);
        AssertJUnit.assertTrue(e, e.contains("\"ty\":[\"Bear\",\"Creature\"],\"col\":[\"G\"],\"kw\":[\"Flying\"]"));
    }

    @Test
    public void aColourAnEffectSetsIsShown() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Darkest Hour", oppOf(game));
        final Card bear = ready("Grizzly Bears", p);
        final String e = entity(board(game, p, new Script()), bear);
        AssertJUnit.assertTrue(e, e.contains("\"ty\":[\"Bear\",\"Creature\"],\"col\":[\"B\"]"));
        AssertJUnit.assertFalse(e, e.contains("\"kw\""));
    }

    @Test
    public void anAnimatedMutavaultHasEveryCreatureTypeAndLosesItWhenTheEffectEnds() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Plains", p);
        final Card vault = addCard("Mutavault", p);
        final Script script = new Script().play(vault, "becomes");
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
        AssertJUnit.assertTrue(state(game), game.getCardState(vault).isCreature());
        final List<String> d = records("dec");
        final String e = entity(d.get(d.size() - 1), vault);
        AssertJUnit.assertTrue(e, e.contains("\"ty\":[\"AllCreatureTypes\",\"Creature\",\"Land\"]"));
        AssertJUnit.assertTrue(V2Snap.changed(game.getCardState(vault)));
        game.getEndOfTurn().executeUntil();
        game.getAction().checkStateEffects(true);
        AssertJUnit.assertFalse(state(game), V2Snap.changed(game.getCardState(vault)));
    }

    @Test
    public void aKeywordIsWrittenByItsNameAndParameterAndNamesNoPlayer() {
        initAndCreateGame();
        final List<forge.game.keyword.KeywordInterface> kis = List.of(
                forge.game.keyword.Keyword.getInstance("Protection:Player.PlayerUID_1:Heur-dc-863362"),
                forge.game.keyword.Keyword.getInstance("Protection:Card.Red:red"),
                forge.game.keyword.Keyword.getInstance("Ward:2"),
                forge.game.keyword.Keyword.getInstance("Flying"),
                forge.game.keyword.Keyword.getInstance("ETBReplacement:Other:ChooseP"));
        AssertJUnit.assertEquals(List.of("Flying", "Protection:Card.Red", "Protection:Player", "Ward:2"),
                V2Snap.keywords(kis));
    }

    @Test
    public void aFaceDownCardIsWrittenAsBefore() {
        // a face-down card's characteristics are point 4's, written whether or not they differ (V2FaceDownTest)
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", p);
        bear.turnFaceDown(true);
        final String e = entity(board(game, p, new Script()), bear);
        AssertJUnit.assertTrue(e, e.contains("\"fd\":1,\"pt\":[2,2],\"ty\":[\"Creature\"]}"));
    }
}
