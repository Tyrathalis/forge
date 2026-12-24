package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.function.BiFunction;
import java.util.function.Function;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;

/**
 * What an order tells (interface version 7, point 3): one game is played again and again with only a random order, or
 * the order a seat chose in private, different, and what each other seat is given of the frame is the same.
 */
public class V2OrderTest extends V2SeatFixture {
    private static final String[] ONE_EACH = {"Grizzly Bears", "Hill Giant", "Shock", "Counterspell", "Giant Growth"};

    /** What a seat is given: its asks, what it is told of the events, and no reference it may not see. A card whose
     *  name it is not given is numbered as it first meets it, and is another card once it has lost sight of it. */
    private String view(final int seat) {
        V2Frame.flush();
        final StringBuilder out = new StringBuilder();
        final Map<String, Integer> alias = new HashMap<>();
        for (final String l : lines) {
            final JsonObject r = JsonParser.parseString(l).getAsJsonObject();
            final String k = r.get("k").getAsString();
            if (k.equals("ev")) {
                if (hidden(r, seat)) {
                    continue;
                }
                out.append(r.get("kind").getAsString()).append(' ').append(seen(r.get("f"), seat, alias)).append('\n');
            } else if (k.equals("dec") && r.get("p").getAsInt() == seat) {
                for (final String drop : new String[] {"s", "call", "par", "act", "abil"}) {
                    r.remove(drop);
                }
                if (r.has("opts")) {        // the reader puts them in the order of their keys
                    final List<String> opts = new ArrayList<>();
                    for (final JsonElement o : r.remove("opts").getAsJsonArray()) {
                        opts.add(seen(o, seat, alias).toString());
                    }
                    opts.sort(null);
                    out.append(opts);
                }
                if (r.has("obs")) {
                    final JsonArray kept = new JsonArray();
                    for (final JsonElement x : r.getAsJsonObject("obs").remove("ents").getAsJsonArray()) {
                        final JsonObject c = x.getAsJsonObject();
                        final boolean knows = c.has("vis") ? holds(c.getAsJsonArray("vis"), seat)
                                : !c.has("fd") && (!c.get("z").getAsString().equals("hand") || c.get("c").getAsInt() == seat);
                        if (!knows) {
                            if (c.get("z").getAsString().equals("library")) {
                                continue;
                            }
                            c.remove("n");
                            c.remove("top");
                            if (c.get("z").getAsString().equals("hand")) {
                                c.remove("e");
                                c.remove("sg");
                            }
                        }
                        c.remove("vis");
                        kept.add(c);
                    }
                    final List<String> ents = new ArrayList<>();
                    for (final JsonElement c : kept) {
                        ents.add(seen(c, seat, alias).toString());
                    }
                    ents.sort(null);
                    out.append(ents);
                }
                out.append("ask ").append(seen(r, seat, alias)).append('\n');
            }
        }
        return out.toString();
    }

    private static boolean holds(final JsonArray a, final int seat) {
        for (final JsonElement x : a) {
            if (x.getAsInt() == seat) {
                return true;
            }
        }
        return false;
    }

    private static boolean hidden(final JsonObject o, final int seat) {
        return o.has("see") && !holds(o.getAsJsonArray("see"), seat);
    }

    private static JsonElement seen(final JsonElement v, final int seat, final Map<String, Integer> alias) {
        if (v.isJsonArray()) {
            final JsonArray out = new JsonArray();
            for (final JsonElement x : v.getAsJsonArray()) {
                out.add(seen(x, seat, alias));
            }
            return out;
        }
        if (!v.isJsonObject()) {
            return v;
        }
        final JsonObject o = v.getAsJsonObject();
        final JsonObject out = new JsonObject();
        if (hidden(o, seat)) {
            out.addProperty("hid", 1);
            return out;
        }
        for (final Map.Entry<String, JsonElement> x : o.entrySet()) {
            if (x.getKey().equals("lbl") || x.getKey().equals("see") || x.getKey().equals("sg")) {
                continue;
            }
            if (x.getKey().equals("e") && !o.has("n")) {
                final int sg = o.has("sg") ? o.getAsJsonArray("sg").get(seat).getAsInt() : 0;
                out.addProperty("e", "#" + alias.computeIfAbsent(x.getValue() + "/" + sg, y -> alias.size()));
            } else if (x.getKey().equals("rest")) {
                final JsonArray mine = new JsonArray();
                for (final JsonElement y : x.getValue().getAsJsonArray()) {
                    if (y.getAsJsonObject().get("s").getAsInt() == seat) {
                        mine.add(y);
                    }
                }
                out.add("rest", mine);
            } else {
                out.add(x.getKey(), seen(x.getValue(), seat, alias));
            }
        }
        return out;
    }

    /** The first line two views differ in. */
    private static String differ(final String a, final String b) {
        final String[] x = a.split("\n");
        final String[] y = b.split("\n");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            final String p = i < x.length ? x[i] : "(none)";
            final String q = i < y.length ? y[i] : "(none)";
            if (!p.equals(q)) {
                int at = 0;
                while (at < Math.min(p.length(), q.length()) && p.charAt(at) == q.charAt(at)) {
                    at++;
                }
                final int from = Math.max(0, at - 200);
                return "line " + i + " at " + at + "\n  " + p.substring(from, Math.min(p.length(), at + 200)) + "\n  "
                        + q.substring(from, Math.min(q.length(), at + 200));
            }
        }
        return null;
    }

    private static String library(final Player p) {
        final StringBuilder sb = new StringBuilder();
        for (final Card c : p.getCardsIn(ZoneType.Library)) {
            sb.append(c.getName()).append(';');
        }
        return sb.toString();
    }

    /**
     * Plays a game `times` times and compares what the seats are given. `made` sets the game up and gives its script
     * for one of the times; `rolls` sets the engine's random stream to another state for each. `hidden` reads from the
     * game what must have differed.
     */
    private void same(final int times, final boolean rolls, final BiFunction<Game, Integer, Script> made,
            final Function<Game, String> hidden, final boolean... seats) {
        final Set<String> orders = new HashSet<>();
        final String[] first = new String[2];
        final List<String> bad = new ArrayList<>();
        for (int t = 0; t < times; t++) {
            seed();
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final Script script = made.apply(game, t);
            sit(game, p, script);
            frame(game);
            if (rolls) {
                MyRandom.setRandom(new Random(1000 + t));
            }
            for (int i = 0; i < 4; i++) {
                round(game);
                resolve(game);
            }
            round(game);
            orders.add(hidden.apply(game));
            for (int s = 0; s < 2; s++) {
                final String v = view(s);
                if (t == 0) {
                    first[s] = v;
                } else if (seats[s] && differ(first[s], v) != null) {
                    bad.add("seat " + s + " time " + t + ": " + differ(first[s], v));
                }
            }
            closeFrame();
        }
        AssertJUnit.assertTrue("the order differed: " + orders, orders.size() > 1);
        AssertJUnit.assertTrue(bad.size() + ": " + (bad.isEmpty() ? "" : bad.get(0)), bad.isEmpty());
    }

    private void onTop(final Game game, final Player p, final String... names) {
        for (int i = names.length - 1; i >= 0; i--) {
            game.getAction().moveToLibrary(addCardToZone(names[i], p, ZoneType.Library), 0, null);
        }
    }

    // ------------------------------------------------------------------
    // a random order

    @Test
    public void aGraveyardPutUnderALibraryAtRandom() {
        same(6, true, (game, t) -> {
            fillLibrary(oppOf(game), 5);
            for (final String n : ONE_EACH) {
                addCardToZone(n, oppOf(game), ZoneType.Graveyard);
            }
            addCardToZone("Shock", oppOf(game), ZoneType.Graveyard);
            final Card c = addCardToZone("Endurance", seatOf(game), ZoneType.Hand);
            addCards("Forest", 3, seatOf(game));
            final Script script = new Script().play(c);
            script.on("chooseTargetsFor", null, a -> picks(a, "\"pi\":0"));
            return script;
        }, game -> library(oppOf(game)), true, true);
    }

    @Test
    public void theCardsACascadePutsBack() {
        same(6, true, (game, t) -> {
            fillLibrary(seatOf(game), 5);
            onTop(game, seatOf(game), "Forest", "Mountain", "Plains", "Island", "Swamp", "Grizzly Bears");
            final Card c = addCardToZone("Bloodbraid Elf", seatOf(game), ZoneType.Hand);
            addCards("Stomping Ground", 4, seatOf(game));
            return new Script().play(c);
        }, game -> library(seatOf(game)), true, true);
    }

    @Test
    public void theCardsADiscoverPutsBack() {
        same(6, true, (game, t) -> {
            fillLibrary(seatOf(game), 5);
            onTop(game, seatOf(game), "Forest", "Mountain", "Plains", "Island", "Swamp", "Grizzly Bears");
            final Card c = addCardToZone("Geological Appraiser", seatOf(game), ZoneType.Hand);
            addCards("Mountain", 4, seatOf(game));
            return new Script().play(c);
        }, game -> library(seatOf(game)), true, true);
    }

    @Test
    public void theRestOfALookPutBackAtRandom() {
        same(6, true, (game, t) -> {
            fillLibrary(seatOf(game), 5);
            onTop(game, seatOf(game), "Forest", "Mountain", "Plains", "Island", "Swamp", "Grizzly Bears");
            final Card c = addCardToZone("Adventure Awaits", seatOf(game), ZoneType.Hand);
            addCards("Forest", 2, seatOf(game));
            return new Script().play(c);
        }, game -> library(seatOf(game)), true, true);
    }

    @Test
    public void theCardsRevealedUntilOneIsFound() {
        same(6, true, (game, t) -> {
            fillLibrary(seatOf(game), 5);
            onTop(game, seatOf(game), "Forest", "Mountain", "Plains", "Island", "Swamp", "Grizzly Bears");
            ready("Hill Giant", seatOf(game));
            final Card c = addCard("Evolutionary Leap", seatOf(game));
            addCards("Forest", 1, seatOf(game));
            return new Script().play(c);
        }, game -> library(seatOf(game)), true, true);
    }

    @Test
    public void aGraveyardShuffledIntoItsLibrary() {
        same(6, true, (game, t) -> {
            fillLibrary(seatOf(game), 5);
            for (final String n : ONE_EACH) {
                addCardToZone(n, seatOf(game), ZoneType.Graveyard);
            }
            addCards("Island", 2, seatOf(game));
            return new Script().play(addCard("Elixir of Immortality", seatOf(game)));
        }, game -> library(seatOf(game)), true, true);
    }

    @Test
    public void aHideawaysRest() {
        same(6, true, (game, t) -> {
            fillLibrary(seatOf(game), 5);
            onTop(game, seatOf(game), "Forest", "Mountain", "Plains", "Grizzly Bears");
            return new Script().play(addCardToZone("Shelldock Isle", seatOf(game), ZoneType.Hand));
        }, game -> library(seatOf(game)), true, true);
    }

    @Test
    public void creaturesManifestedFromAShuffledPile() {
        same(6, true, (game, t) -> {
            for (final String n : new String[] {"Grizzly Bears", "Hill Giant", "Craw Wurm", "Gray Ogre"}) {
                addCardToZone(n, oppOf(game), ZoneType.Graveyard);
            }
            final Card c = addCardToZone("Ghastly Conscription", seatOf(game), ZoneType.Hand);
            addCards("Swamp", 7, seatOf(game));
            final Script script = new Script().play(c);
            script.on("chooseTargetsFor", null, a -> picks(a, "\"pi\":0"));
            return script;
        }, game -> {
            final StringBuilder sb = new StringBuilder();
            for (final Card c : seatOf(game).getCardsIn(ZoneType.Battlefield)) {
                sb.append(c.isFaceDown() ? c.getPaperCard().getName() + ";" : "");
            }
            return sb.toString();
        }, true, false);
    }

    // ------------------------------------------------------------------
    // an order one seat chose

    private static final List<List<Integer>> TURNS = List.of(List.of(0, 1, 2, 3), List.of(2, 0, 3, 1), List.of(3, 2, 1, 0));

    private static List<Integer> turn(final V2Ask a, final int t) {
        final List<Integer> out = new ArrayList<>(TURNS.get(t));
        out.removeIf(i -> i >= a.opts.size());
        return out;
    }

    @Test
    public void creaturesPutUnderTheirLibraryInAChosenOrder() {
        same(3, false, (game, t) -> {
            fillLibrary(seatOf(game), 5);
            for (final String n : new String[] {"Grizzly Bears", "Hill Giant", "Ainok Tracker", "Abzan Guide"}) {
                ready(n, seatOf(game));
            }
            final Card c = addCardToZone("Terminus", seatOf(game), ZoneType.Hand);
            addCards("Plains", 6, seatOf(game));
            final Script script = new Script().play(c);
            script.on("orderMoveToZoneList", null, a -> turn(a, t));
            return script;
        }, game -> library(seatOf(game)), true, false);
    }

    @Test
    public void theSeatThatChoseTheOrderKnowsIt() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 5);
        final Card bear = ready("Grizzly Bears", p);
        final Card giant = ready("Hill Giant", p);
        final Card c = addCardToZone("Terminus", p, ZoneType.Hand);
        addCards("Plains", 6, p);
        sit(game, p, new Script().play(c));
        frame(game);
        round(game);
        resolve(game);
        final String o = V2Frame.snapshot(game);
        for (final Card x : new Card[] {bear, giant}) {
            AssertJUnit.assertEquals(o, ZoneType.Library, zone(game, x));
            final String e = V2ChangedTest.entity(o, x);
            AssertJUnit.assertTrue(e, e.contains("\"vis\":[1]") && e.contains("\"top\":"));
        }
    }

    /** The engine asks the spell's controller for the order of all the creatures, its opponent's too. */
    @Test
    public void theSeatThatOrdersAnothersCardsKnowsTheirPlaces() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final List<List<Card>> cards = List.of(new ArrayList<>(), new ArrayList<>());
        for (final Player o : new Player[] {oppOf(game), p}) {
            fillLibrary(o, 5);
            for (final String n : new String[] {"Grizzly Bears", "Hill Giant"}) {
                cards.get(o == p ? 1 : 0).add(ready(n, o));
            }
        }
        final Card c = addCardToZone("Terminus", p, ZoneType.Hand);
        addCards("Plains", 6, p);
        sit(game, p, new Script().play(c));
        frame(game);
        round(game);
        resolve(game);
        final String o = V2Frame.snapshot(game);
        for (int s = 0; s < 2; s++) {
            for (final Card x : cards.get(s)) {
                AssertJUnit.assertEquals(o, ZoneType.Library, zone(game, x));
                final String e = V2ChangedTest.entity(o, x);
                AssertJUnit.assertTrue(e, e.contains("\"vis\":[1]"));
            }
        }
    }

    @Test
    public void oneCardPutUnderALibraryIsPlacedForAll() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 5);
        final Card bear = ready("Grizzly Bears", p);
        final Card c = addCardToZone("Terminus", p, ZoneType.Hand);
        addCards("Plains", 6, p);
        sit(game, p, new Script().play(c));
        frame(game);
        round(game);
        resolve(game);
        final String e = V2ChangedTest.entity(V2Frame.snapshot(game), bear);
        AssertJUnit.assertTrue(e, e.contains("\"vis\":[0,1]") && e.contains("\"top\":5"));
    }

    /** The other seat's view of a spell of one's own library or hand, with the cards ordered another way each time. */
    private void ownOrder(final String spell, final String land, final int lands, final String cb, final String step,
            final Function<V2Ask, List<Integer>> first) {
        same(3, false, (game, t) -> {
            fillLibrary(seatOf(game), 5);
            onTop(game, seatOf(game), "Grizzly Bears", "Hill Giant", "Shock", "Counterspell");
            final Card c = addCardToZone(spell, seatOf(game), ZoneType.Hand);
            addCardToZone("Giant Growth", seatOf(game), ZoneType.Hand);
            addCards(land, lands, seatOf(game));
            final Script script = new Script().play(c);
            script.on(cb, step, a -> a.form.equals("order") ? turn(a, t) : null);
            if (first != null) {
                script.on(cb, null, a -> a.form.equals("order") ? null : first.apply(a));
            }
            return script;
        }, game -> library(seatOf(game)), true, false);
    }

    @Test
    public void aScryToTheBottom() {
        ownOrder("Preordain", "Island", 1, "arrangeForScry", null, a -> List.of());
    }

    @Test
    public void aLookPutBackOnTop() {
        ownOrder("Ponder", "Island", 1, "orderMoveToZoneList", null, null);
    }

    @Test
    public void aSurveilKeptOnTop() {
        ownOrder("Curate", "Island", 2, "arrangeForSurveil", null, a -> List.of(0, 1));
    }

    @Test
    public void theRestOfALookPutUnderneath() {
        ownOrder("See the Truth", "Island", 2, "orderMoveToZoneList", null, null);
    }

    @Test
    public void cardsOfAHandPutOnTop() {
        same(2, false, (game, t) -> {
            fillLibrary(seatOf(game), 5);
            onTop(game, seatOf(game), "Grizzly Bears", "Hill Giant", "Shock", "Counterspell");
            final Card c = addCardToZone("Brainstorm", seatOf(game), ZoneType.Hand);
            addCards("Island", 1, seatOf(game));
            final Script script = new Script().play(c);
            script.on("chooseSingleCardForZoneChange", null, a -> List.of(t == 0 ? 0 : a.opts.size() - 1));
            script.on("chooseCardsForZoneChange", null, a -> t == 0 ? List.of(0, 1) : List.of(1, 0));
            script.on("orderMoveToZoneList", null, a -> turn(a, t));
            return script;
        }, game -> library(seatOf(game)), true, false);
    }

    /** Each card's place is asked for on its own, so that a record stands between two moves. The events then stand as
     *  the cards went; where they lie is still the chooser's alone. */
    @Test
    public void creaturesPutUnderTheirLibraryOneByOne() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 5);
        final List<Card> cards = new ArrayList<>();
        final forge.game.combat.Combat combat = new forge.game.combat.Combat(p);
        for (final String n : new String[] {"Grizzly Bears", "Hill Giant", "Gray Ogre"}) {
            cards.add(ready(n, p));
            combat.addAttacker(cards.get(cards.size() - 1), oppOf(game));
        }
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS, p);
        game.getPhaseHandler().setCombat(combat);
        final Card c = addCardToZone("Aetherspouts", p, ZoneType.Hand);
        addCards("Island", 5, p);
        final Script script = new Script().play(c);
        script.on("chooseSpellAbilitiesForEffect", null, a -> List.of(1));
        script.on("chooseSingleSpellForEffect", null, a -> List.of(1));
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        final String o = V2Frame.snapshot(game);
        for (final Card x : cards) {
            AssertJUnit.assertEquals(state(game) + script.dump(), ZoneType.Library, zone(game, x));
            final String e = V2ChangedTest.entity(o, x);
            AssertJUnit.assertTrue(library(p) + e + String.join("\n", lines), e.contains("\"vis\":[1]") && e.contains("\"top\":"));
        }
    }
}
