package forge.ai.anvil;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import forge.card.ICardFace;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * Interface version 6, point 8 (registry O-185): the two choices the games reach that the heuristic answered for the
 * model's seat are asks. A card's name is asked over the faces of the game's pool that pass the engine's test, in
 * name order, and a fault takes the first of them, never the stock answer; a list the effect gives is offered as
 * given. A choice between two piles shows each pile as the effect shows it: face up by its cards, face down by its
 * count.
 */
public class V2NamePileTest extends V2SeatFixture {

    private File names;

    private void pool(final String... cards) {
        try {
            names = File.createTempFile("v2names", ".txt");
            Files.write(names.toPath(), String.join("\n", cards).getBytes(StandardCharsets.UTF_8));
        } catch (final IOException e) {
            throw new AssertionError(e);
        }
        System.setProperty("anvil.v2.names", names.getPath());
    }

    @AfterMethod
    public void noPool() {
        System.clearProperty("anvil.v2.names");
        if (names != null) {
            names.delete();
            names = null;
        }
    }

    private static String sym(final String name) {
        return "{\"id\":{\"sy\":\"" + name + "\",\"sp\":\"card\"}}";
    }

    private SpellAbility sa(final Player p) {
        final Card c = addCardToZone("Pithing Needle", p, ZoneType.Hand);
        return c.getFirstSpellAbility();
    }

    @Test
    public void aNameIsAskedOverThePoolsFacesThatPassTheTestInNameOrder() {
        pool("Lightning Bolt", "Llanowar Elves", "Island", "Fire // Ice", "Grizzly Bears", "Brazen Borrower");
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Script script = new Script();
        script.on("chooseCardName", null, a -> List.of(1));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final SpellAbility sa = sa(p);

        final String creature = c.chooseCardName(sa, f -> f.getType().isCreature(), "Creature", "name a creature");
        final List<Seen> asked = script.of("chooseCardName", null);
        AssertJUnit.assertEquals(1, asked.size());
        AssertJUnit.assertEquals("the pool's creatures in name order, each face by its own name",
                List.of(sym("Brazen Borrower"), sym("Grizzly Bears"), sym("Llanowar Elves")), asked.get(0).opts);
        AssertJUnit.assertEquals("Grizzly Bears", creature);

        final String nonland = c.chooseCardName(sa, f -> !f.getType().isLand(), "Card.nonLand", "name a nonland");
        AssertJUnit.assertEquals("a split card gives both its faces, and an adventurer its adventure",
                List.of(sym("Brazen Borrower"), sym("Fire"), sym("Grizzly Bears"), sym("Ice"), sym("Lightning Bolt"),
                        sym("Llanowar Elves"), sym("Petty Theft")), script.of("chooseCardName", null).get(1).opts);
        AssertJUnit.assertEquals("Fire", nonland);
        AssertJUnit.assertEquals("both asks are written", 2, decs("chooseCardName", null).size());
        AssertJUnit.assertNull(noStock(game).get("stock:chooseCardName(SpellAbility,Predicate,String,String)"));
    }

    @Test
    public void aFaultTakesTheFirstNameAndNotTheStockAnswer() {
        pool("Lightning Bolt", "Llanowar Elves", "Grizzly Bears");
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        // the stock answer of a naming card with a logic reads the opponent's library
        addCardToZone("Llanowar Elves", opp, ZoneType.Library);
        final Script script = new Script();
        script.on("chooseCardName", null, a -> FAULT);
        final V2Controller c = sit(game, p, script);
        frame(game);
        final String named = c.chooseCardName(sa(p), f -> f.getType().isCreature(), "Creature", "m");
        AssertJUnit.assertEquals("the first name of the menu", "Grizzly Bears", named);
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals(n.toString(), Integer.valueOf(1),
                n.get("name_fallback:chooseCardName(SpellAbility,Predicate,String,String)"));
    }

    /** The recorded heuristic seat writes the name ask too, with the heuristic's name as its answer (Neon's review
     *  of the build, N22). */
    @Test
    public void theRecordedSeatWritesItsNameAsk() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final V2Recorder rec = new V2Recorder(game, p, p.getLobbyPlayer());
        p.dangerouslySetController(rec);
        frame(game);
        final List<ICardFace> faces = List.of(
                forge.StaticData.instance().getCommonCards().getFaceByName("Island"),
                forge.StaticData.instance().getCommonCards().getFaceByName("Forest"));
        final String named = rec.chooseCardName(sa(p), faces, "m");
        final List<Dec> asked = decs("chooseCardName", null);
        AssertJUnit.assertEquals(lines.toString(), 1, asked.size());
        AssertJUnit.assertTrue(asked.get(0).line, asked.get(0).line.contains("\"" + named + "\""));
    }

    @Test
    public void aListTheEffectGivesIsOfferedAsGiven() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Script script = new Script();
        script.on("chooseCardName", null, a -> List.of(0));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final List<ICardFace> faces = List.of(
                forge.StaticData.instance().getCommonCards().getFaceByName("Island"),
                forge.StaticData.instance().getCommonCards().getFaceByName("Forest"));
        AssertJUnit.assertEquals("Island", c.chooseCardName(sa(p), faces, "m"));
        AssertJUnit.assertEquals(List.of(sym("Island"), sym("Forest")), script.of("chooseCardName", null).get(0).opts);
    }

    @Test
    public void twoPilesAreShownAsTheEffectShowsThem() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Script script = new Script();
        script.on("chooseCardsPile", null, a -> List.of(1));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final Card a1 = addCardToZone("Grizzly Bears", p, ZoneType.Library);
        final Card a2 = addCardToZone("Island", p, ZoneType.Library);
        final Card b1 = addCardToZone("Lightning Bolt", p, ZoneType.Library);
        final CardCollection one = new CardCollection(List.of(a1, a2));
        final CardCollection two = new CardCollection(List.of(b1));
        final SpellAbility sa = sa(p);

        AssertJUnit.assertFalse("the second pile", c.chooseCardsPile(sa, one, two, "False"));
        List<String> opts = script.of("chooseCardsPile", null).get(0).opts;
        AssertJUnit.assertEquals("{\"id\":{\"sy\":\"pile1\",\"sp\":\"pile\"},\"f\":{\"cards\":[{\"e\":" + a1.getId() + "},{\"e\":"
                + a2.getId() + "}]}}", opts.get(0));
        AssertJUnit.assertEquals("{\"id\":{\"sy\":\"pile2\",\"sp\":\"pile\"},\"f\":{\"cards\":[{\"e\":" + b1.getId() + "}]}}",
                opts.get(1));

        c.chooseCardsPile(sa, one, two, "True");
        opts = script.of("chooseCardsPile", null).get(1).opts;
        AssertJUnit.assertEquals("face down: the count alone", List.of("{\"id\":{\"sy\":\"pile1\",\"sp\":\"pile\"},\"f\":{\"cnt\":2}}",
                "{\"id\":{\"sy\":\"pile2\",\"sp\":\"pile\"},\"f\":{\"cnt\":1}}"), opts);

        c.chooseCardsPile(sa, one, two, "One");
        opts = script.of("chooseCardsPile", null).get(2).opts;
        AssertJUnit.assertEquals("the first pile face down, the second face up",
                List.of("{\"id\":{\"sy\":\"pile1\",\"sp\":\"pile\"},\"f\":{\"cnt\":2}}",
                        "{\"id\":{\"sy\":\"pile2\",\"sp\":\"pile\"},\"f\":{\"cards\":[{\"e\":" + b1.getId() + "}]}}"), opts);
        AssertJUnit.assertEquals(3, decs("chooseCardsPile", null).size());
    }
}
