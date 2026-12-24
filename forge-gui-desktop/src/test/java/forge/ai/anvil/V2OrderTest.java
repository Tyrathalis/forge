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

    private JsonElement seen(final JsonElement v, final int seat, final Map<String, Integer> alias) {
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
            if (byName && x.getKey().equals("e") && o.has("n")) {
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
                return String.join("\n", java.util.Arrays.copyOfRange(x, Math.max(0, i - 12), Math.min(x.length, i + 12))) + "\n=====\n" + String.join("\n", java.util.Arrays.copyOfRange(y, Math.max(0, i - 12), Math.min(y.length, i + 12))) + "\nline " + i + " at " + at + "\n  " + p.substring(from, Math.min(p.length(), at + 200)) + "\n  "
                        + q.substring(from, Math.min(q.length(), at + 200));
            }
        }
        return null;
    }

    /** What is done to a game beside what the script plays, once its frame is open; null: nothing. */
    private Runnable act;
    /** Named cards are compared by their names alone: which of several alike it is does not matter. */
    private boolean byName;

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
            act = null;
            final Script script = made.apply(game, t);
            sit(game, p, script);
            frame(game);
            if (rolls) {
                MyRandom.setRandom(new Random(t * 0x9E3779B97F4A7C15L));
            }
            if (act != null) {
                act.run();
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

    // ------------------------------------------------------------------
    // an ask between two moves of one effect

    /** Aetherspouts by the seat for its own three attackers, all put underneath in the order it chose. */
    private Script spouts(final Game game, final int t) {
        final Player p = seatOf(game);
        fillLibrary(p, 5);
        final forge.game.combat.Combat combat = new forge.game.combat.Combat(p);
        for (final String n : new String[] {"Grizzly Bears", "Hill Giant", "Gray Ogre"}) {
            combat.addAttacker(ready(n, p), oppOf(game));
        }
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.COMBAT_DECLARE_ATTACKERS, p);
        game.getPhaseHandler().setCombat(combat);
        final Card c = addCardToZone("Aetherspouts", p, ZoneType.Hand);
        addCards("Island", 5, p);
        final Script script = new Script().play(c);
        script.on("chooseSpellAbilitiesForEffect", null, a -> List.of(1));
        script.on("chooseSingleSpellForEffect", null, a -> List.of(1));
        script.on("orderMoveToZoneList", null, a -> turn(a, t));
        return script;
    }

    @Test
    public void anAskBetweenTwoCreaturesPutUnderneath() {
        same(3, false, this::spouts, game -> library(seatOf(game)), true, false);
    }

    /** One of the creatures is a commander, whose owner is asked in the middle of the others' moves. */
    private Script commander(final Game game, final int t) {
        final Player p = seatOf(game);
        fillLibrary(p, 5);
        for (final String n : new String[] {"Grizzly Bears", "Isamaru, Hound of Konda", "Hill Giant", "Gray Ogre"}) {
            final Card x = ready(n, p);
            if (n.startsWith("Isamaru")) {
                p.addCommander(x);
            }
        }
        final Card c = addCardToZone("Terminus", p, ZoneType.Hand);
        addCards("Plains", 6, p);
        final Script script = new Script().play(c);
        // the commander keeps its place, the second, and the others change theirs
        script.on("orderMoveToZoneList", null, a -> {
            final List<Integer> rest = new ArrayList<>();
            int him = -1;
            for (int i = 0; i < a.opts.size(); i++) {
                if (a.opts.get(i).contains("\"e\":" + isamaru(game) + "}")) {
                    him = i;
                } else {
                    rest.add(i);
                }
            }
            java.util.Collections.rotate(rest, t);
            rest.add(1, him);
            return rest;
        });
        return script;
    }

    private static int isamaru(final Game game) {
        for (final Card c : game.getCardsInGame()) {
            if (c.getName().startsWith("Isamaru")) {
                return c.getId();
            }
        }
        return -1;
    }

    @Test
    public void aCommanderAskedAboutBetweenTwoCreatures() {
        same(3, false, this::commander, game -> library(seatOf(game)), true, false);
    }

    /** The seat that chose the order is still told every move by name. */
    @Test
    public void theSeatThatChoseTheOrderIsToldTheMovesByName() {
        final Game game = initAndCreateGame();
        final Script script = commander(game, 0);
        sit(game, seatOf(game), script);
        frame(game);
        round(game);
        resolve(game);
        final String v = view(1);
        AssertJUnit.assertTrue(script.dump(), script.dump().contains("onfirm"));
        for (final String n : new String[] {"Grizzly Bears", "Hill Giant", "Gray Ogre"}) {
            AssertJUnit.assertTrue(v, java.util.regex.Pattern.compile("CardChangeZone [^\n]*" + n + "[^\n]*library")
                    .matcher(v).find());
        }
        AssertJUnit.assertFalse(view(0), java.util.regex.Pattern.compile("CardChangeZone [^\n]*Hill Giant[^\n]*library")
                .matcher(view(0)).find());
    }

    /** A part of a spell that is done is told as ever, though a later part asks something. */
    @Test
    public void anAskOfALaterPartHidesNothing() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        for (final String n : ONE_EACH) {
            addCardToZone(n, p, ZoneType.Graveyard);
        }
        fillLibrary(p, 5);
        final Card c = addCardToZone("Terminus", p, ZoneType.Hand);
        sit(game, p, new Script());
        frame(game);
        put(game, c, p, "DB$ ChangeZoneAll | ChangeType$ Card | Origin$ Graveyard | Destination$ Library | "
                + "LibraryPosition$ -1 | SubAbility$ DBScry", "DB$ Scry | ScryNum$ 2");
        resolve(game);
        final String v = view(0);
        for (final String n : ONE_EACH) {
            AssertJUnit.assertTrue(v, java.util.regex.Pattern.compile("CardChangeZone [^\n]*" + n + "[^\n]*library")
                    .matcher(v).find());
        }
    }

    /** Puts an ability made from a script on the stack. */
    private static void put(final Game game, final Card host, final Player p, final String text, final String scry) {
        if (scry != null) {
            host.setSVar("DBScry", scry);
        }
        final forge.game.spellability.SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(text, host);
        sa.setActivatingPlayer(p);
        game.getStack().add(sa);
    }

    // ------------------------------------------------------------------
    // the rest of the hunt

    @Test
    public void theCardsAMulliganPutsUnderneath() {
        same(3, false, (game, t) -> {
            final Player p = seatOf(game);
            for (int i = 0; i < 4; i++) {
                for (final String n : ONE_EACH) {
                    addCardToZone(n, p, ZoneType.Library);
                }
            }
            for (int i = 0; i < 7; i++) {
                addCardToZone("Forest", p, ZoneType.Hand);
            }
            act = () -> {
                final forge.game.mulligan.LondonMulligan m = new forge.game.mulligan.LondonMulligan(p, false);
                m.mulligan();
                m.mulligan();
                m.mulligan();
            };
            final Script script = new Script();
            script.on("tuckCardsViaMulligan", null, a -> a.max < 3 ? null
                    : t == 0 ? List.of(0, 1, 2) : t == 1 ? List.of(2, 1, 0) : List.of(6, 4, 5));
            return script;
        }, game -> library(seatOf(game)), true, false);
    }

    /** Two piles of cards all have seen: only the order the other seat names them in differs. */
    @Test
    public void thePilesOfFactOrFiction() {
        final int[] at = {0};
        final List<String> named = new ArrayList<>();
        same(2, false, (game, t) -> {
            final Player p = seatOf(game);
            fillLibrary(p, 5);
            onTop(game, p, ONE_EACH);
            final Script other = new Script();
            other.on("", null, a -> {
                if (a.priority || a.opts.size() != 5) {
                    return null;
                }
                named.add(a.cb);
                return t == 0 ? List.of(0, 1) : List.of(1, 0);
            });
            sit(game, oppOf(game), other);
            at[0] = t;
            addCards("Island", 4, p);
            return new Script().play(addCardToZone("Fact or Fiction", p, ZoneType.Hand));
        }, game -> named + " " + at[0], false, true);
        AssertJUnit.assertEquals(named.toString(), 2, named.size());
    }

    /** The same card is manifested, from the top or from the place under it. */
    @Test
    public void whereAManifestedCardLay() {
        final int[] at = {0};
        same(2, false, (game, t) -> {
            final Player p = seatOf(game);
            fillLibrary(p, 5);
            final Card[] two = {addCardToZone("Hill Giant", p, ZoneType.Library), addCardToZone("Shock", p, ZoneType.Library)};
            game.getAction().moveToLibrary(two[t], 0, null);
            game.getAction().moveToLibrary(two[1 - t], 0, null);
            at[0] = t;
            addCards("Forest", 2, p);
            final Script script = new Script().play(addCardToZone("Manifest Dread", p, ZoneType.Hand));
            script.on("choose", null, a -> has(a.opts, e(two[0]))
                    ? picks(a, e(two[0])) : null);
            return script;
        }, game -> {
            for (final Card c : seatOf(game).getCardsIn(ZoneType.Battlefield)) {
                if (c.isFaceDown()) {
                    AssertJUnit.assertEquals(String.join("\n", lines), "Hill Giant", c.getPaperCard().getName());
                    return "from " + at[0];
                }
            }
            throw new AssertionError(state(game));
        }, true, false);
    }

    @Test
    public void theInfiltratorAndTheCardItHidesAmong() {
        same(6, true, (game, t) -> {
            final Player p = seatOf(game);
            fillLibrary(p, 5);
            onTop(game, p, "Hill Giant");
            final Card c = ready("Jeskai Infiltrator", p);
            act = () -> {
                final forge.game.spellability.SpellAbility sa = c.getTriggers().get(0).ensureAbility().copy(p);
                game.getStack().add(sa);
            };
            return new Script();
        }, game -> {
            final StringBuilder sb = new StringBuilder();
            for (final Card c : seatOf(game).getCardsIn(ZoneType.Battlefield)) {
                sb.append(c.isFaceDown() ? c.getPaperCard().getName() + ";" : "");
            }
            AssertJUnit.assertTrue(state(game), sb.toString().split(";").length == 2);
            return sb.toString();
        }, true, false);
    }

    /** The other seat has nothing but cards alike, so that what it draws tells it nothing of the seat's cards. */
    @Test
    public void handsAndGraveyardsShuffledTogether() {
        byName = true;
        try {
            same(6, true, (game, t) -> {
                final Player p = seatOf(game);
                fillLibrary(p, 5);
                fillLibrary(oppOf(game), 20);
                for (final String n : ONE_EACH) {
                    addCardToZone(n, p, ZoneType.Graveyard);
                }
                addCardToZone("Gray Ogre", p, ZoneType.Hand);
                addCardToZone("Craw Wurm", p, ZoneType.Hand);
                addCards("Island", 3, p);
                return new Script().play(addCardToZone("Timetwister", p, ZoneType.Hand));
            }, game -> library(seatOf(game)), true, false);
        } finally {
            byName = false;
        }
    }

    /** Both owners are asked for the order of their own cards, one after the other, and then all the cards move. */
    private Script owners(final Game game, final int mine, final int theirs) {
        final Player p = seatOf(game);
        for (final Player o : new Player[] {oppOf(game), p}) {
            fillLibrary(o, 5);
            for (final String n : new String[] {"Grizzly Bears", "Hill Giant", "Gray Ogre"}) {
                addCardToZone(n, o, ZoneType.Graveyard);
            }
        }
        final Card host = addCard("Island", p);
        final Script other = new Script();
        other.on("orderMoveToZoneList", null, a -> turn(a, theirs));
        sit(game, oppOf(game), other);
        final Script script = new Script();
        script.on("orderMoveToZoneList", null, a -> turn(a, mine));
        act = () -> put(game, host, p, "DB$ ChangeZone | Defined$ ValidGraveyard Card | Origin$ Graveyard | "
                + "Destination$ Library | LibraryPosition$ -1", null);
        return script;
    }

    @Test
    public void anotherOwnersOrderIsNotTold() {
        same(3, false, (game, t) -> owners(game, t, 0), game -> library(seatOf(game)), true, false);
        same(3, false, (game, t) -> owners(game, 0, t), game -> library(oppOf(game)), false, true);
    }

    @Test
    public void eachOwnerKnowsItsOwnOrder() {
        final Game game = initAndCreateGame();
        sit(game, seatOf(game), owners(game, 1, 2));
        frame(game);
        act.run();
        resolve(game);
        final String o = V2Frame.snapshot(game);
        for (int s = 0; s < 2; s++) {
            int n = 0;
            for (final Card x : game.getPlayers().get(s).getCardsIn(ZoneType.Library)) {
                if (!x.getName().equals("Runeclaw Bear")) {
                    n++;
                    final String e = V2ChangedTest.entity(o, x);
                    AssertJUnit.assertTrue(e, e.contains("\"vis\":[" + s + "]") && e.contains("\"top\":"));
                }
            }
            AssertJUnit.assertEquals(o, 3, n);
        }
    }

    // ------------------------------------------------------------------
    // the triggers of the cards that move

    /** The seat's own creatures that trigger as they leave: whether the stack the other seat sees follows the order
     *  the seat put the cards underneath in. `stock`: the engine's heuristic orders the triggers, not the script. */
    private Set<String> triggers(final boolean stock) {
        final Set<String> stacks = new HashSet<>();
        for (int t = 0; t < 3; t++) {
            final int turn = t;
            seed();
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            fillLibrary(p, 5);
            fillLibrary(oppOf(game), 5);
            for (final String n : new String[] {"Aven Riftwatcher", "Grizzly Bears", "Raving Oni-Slave", "Hill Giant"}) {
                ready(n, p);
            }
            final Card c = addCardToZone("Terminus", p, ZoneType.Hand);
            addCards("Plains", 6, p);
            final Script script = new Script().play(c);
            script.on("orderMoveToZoneList", null, a -> turn(a, turn));
            if (stock) {
                script.on("orderSimultaneousSa", null, a -> FAULT);
            }
            sit(game, p, script);
            frame(game);
            round(game);
            int n = 0;
            while (n++ < 10 && !(game.getStack().size() > 1)) {
                round(game);
            }
            final StringBuilder sb = new StringBuilder();
            for (final forge.game.spellability.SpellAbilityStackInstance si : game.getStack()) {
                sb.append(si.getSourceCard().getName()).append(';');
            }
            stacks.add(sb.toString());
            closeFrame();
        }
        return stacks;
    }

    @Test
    public void theStockOrderOfTriggersFollowsTheMoves() {
        // a cost that is known and left: the stack is public and as the engine has it, and to put the triggers in
        // another order would change the heuristic's games
        AssertJUnit.assertEquals(2, triggers(true).size());
    }
}
