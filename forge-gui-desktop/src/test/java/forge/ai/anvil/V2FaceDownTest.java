package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * Interface version 6, point 4 (registry O-190): a face-down card is a public object with a private face. Its public
 * characteristics (power and toughness, types, colours, keywords) are written for every seat; the key of any ability
 * of it is the face-down key for every seat, with its own key in `face` for the seats that know it; a copy of it is
 * named by its face-down characteristics; a play effect's moment face up discloses nothing; and cards shuffled face
 * down before they enter keep no link to what they were.
 */
public class V2FaceDownTest extends V2SeatFixture {

    private static final Pattern AK = Pattern.compile("\"ak\":\"([0-9a-f]{16})\"");

    /** The records a face-down spell's own key is written in as it is cast and resolves: the cast, zone and
     *  resolve events, the stack's entry, and the payment's ask, whose subject is the spell. */
    private static final java.util.Set<String> ROADS = new java.util.TreeSet<>(List.of(
            "SpellAbilityCast", "SpellResolved", "Zone", "stack", "ask:payManaCost"));

    /** Casts `name` face down for {3} and lets it resolve; returns the card. */
    private Card castFaceDown(final Game game, final Player p, final String name) {
        addCards("Plains", 3, p);
        final Card c = addCardToZone(name, p, ZoneType.Hand);
        final Script script = new Script().play(c, "face down");
        sit(game, p, script);
        frame(game);
        round(game);
        round(game);
        resolve(game);
        round(game);
        AssertJUnit.assertTrue(state(game), game.getCardState(c).isFaceDown());
        return c;
    }

    /** The key the stack entry's `face` holds: the spell's own. */
    private String ownKey() {
        for (final String l : lines) {
            final Matcher m = Pattern.compile("\"face\":\\{\"ak\":\"([0-9a-f]{16})\"").matcher(l);
            if (m.find()) {
                return m.group(1);
            }
        }
        return null;
    }

    @Test
    public void aFaceDownSpellsOwnKeyIsHeldInFaceForTheSeatsThatKnowIt() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final int seat = game.getRegisteredPlayers().indexOf(p);
        castFaceDown(game, p, "Abzan Guide");
        final String own = ownKey();
        AssertJUnit.assertNotNull("the spell's own key is in face: " + lines, own);
        int faced = 0;
        final java.util.Set<String> roads = new java.util.TreeSet<>();
        final Pattern kind = Pattern.compile("^\\{\"k\":\"ev\".*?\"kind\":\"([A-Za-z]+)\"");
        for (final String l : lines) {
            final Matcher m = AK.matcher(l);
            while (m.find()) {
                if (!m.group(1).equals(own)) {
                    continue;
                }
                final String before = l.substring(Math.max(0, m.start() - 8), m.start());
                AssertJUnit.assertEquals("the own key stands only in face: " + l, "\"face\":{", before);
                AssertJUnit.assertTrue(l, l.startsWith("\"see\":[" + seat + "]", m.end() + 1));
                faced++;
                final Matcher km = kind.matcher(l);
                final Matcher cb = Pattern.compile("\"cb\":\"([A-Za-z]+)\\(").matcher(l);
                roads.add(km.find() ? km.group(1) : l.contains("\"stack\":[") ? "stack"
                        : cb.find() ? "ask:" + cb.group(1) : l);
            }
        }
        AssertJUnit.assertEquals("each road the own key goes by, each at least once (Astra's review, 7b): " + faced,
                ROADS, roads);
        final String stack = records("dec").stream().filter(l -> l.contains("\"stack\":[")).findFirst().orElse("");
        AssertJUnit.assertTrue(stack, stack.contains("\"z\":\"stack\",\"c\":" + seat + ",\"fd\":1"));
        AssertJUnit.assertTrue(stack, stack.contains("\"pt\":[2,2],\"ty\":[\"Creature\"]"));
        final String last = records("dec").get(records("dec").size() - 1);
        AssertJUnit.assertTrue(last, last.contains("\"z\":\"battlefield\",\"c\":" + seat
                + ",\"sick\":1,\"fd\":1,\"pt\":[2,2],\"ty\":[\"Creature\"],\"col\":[],\"kw\":[]}"));
        AssertJUnit.assertTrue(noStock(game).get("face_key") > 0);
    }

    /** What a seat that does not know the face is shown: the frame's events with the faces taken out. */
    private List<String> publicPart() {
        final List<String> out = new ArrayList<>();
        for (final String l : lines) {
            if (!l.startsWith("{\"k\":\"ev\"")) {
                continue;
            }
            // only the face and the names written for the seats that know them (`see`) are taken out: a name,
            // label or text of the card left anywhere else differs between the two cards and fails the test
            // (Astra's review of the build, 7b)
            out.add(l.replaceAll(",\"face\":\\{\"ak\":\"[0-9a-f]+\",\"see\":\\[[0-9,]*\\]\\}", "")
                    .replaceAll("\"n\":\"[^\"]*\",\"see\":\\[[0-9,]*\\],?", ""));
        }
        return out;
    }

    @Test
    public void twoMorphsCastFaceDownShowTheSameEvents() {
        final Game g1 = initAndCreateGame();
        castFaceDown(g1, seatOf(g1), "Abzan Guide");
        final List<String> a = publicPart();
        final Game g2 = initAndCreateGame();
        castFaceDown(g2, seatOf(g2), "Ainok Tracker");
        final List<String> b = publicPart();
        AssertJUnit.assertEquals(String.join("\n", a), String.join("\n", b));
    }

    @Test
    public void aDisguisedCardShowsItsWard() {
        final Game game = initAndCreateGame();
        castFaceDown(game, seatOf(game), "Alley Assailant");
        final String last = records("dec").get(records("dec").size() - 1);
        AssertJUnit.assertTrue(last, last.contains("\"fd\":1,\"pt\":[2,2],\"ty\":[\"Creature\"],\"col\":[],\"kw\":[\"Ward:2\"]"));
    }

    @Test
    public void aCopyOfAFaceDownCreatureIsNamedByItsFaceDownCharacteristics() {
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
        AssertJUnit.assertEquals("", V2Know.nameOf(token));
        final String last = records("dec").get(records("dec").size() - 1);
        AssertJUnit.assertTrue(last, last.contains("{\"e\":" + token.getId() + ",\"n\":\"\""));
        AssertJUnit.assertFalse(last, last.contains("\"n\":\"Abzan Guide\",\"z\":\"battlefield\",\"c\":1,\"tok\""));
    }

    @Test
    public void aPlayEffectsMomentFaceUpDisclosesNothing() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final int seat = game.getRegisteredPlayers().indexOf(p);
        final Card bridge = addCard("Mosswort Bridge", p);
        bridge.setTapped(false);
        addCard("Forest", p);
        addCard("Craw Wurm", p);
        addCard("Craw Wurm", p);
        final Card hidden = addCardToZone("Grizzly Bears", p, ZoneType.Exile);
        hidden.turnFaceDown(true);
        hidden.addMayLookFaceDownExile(p);
        hidden.setExiledWith(bridge);
        bridge.addExiledCard(hidden);
        final Script script = new Script().play(bridge, "play the exiled");
        script.on("confirmAction", null, a -> List.of(0));
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
        AssertJUnit.assertTrue(state(game), game.getCardState(hidden).isFaceDown());
        AssertJUnit.assertEquals(script.dump(), 1, script.of("confirmAction", null).size());
        final String ent = "{\"e\":" + hidden.getId() + ",\"n\":\"Grizzly Bears\",\"z\":\"exile\",\"c\":" + seat
                + ",\"fd\":1,\"vis\":[" + seat + "]";
        int seen = 0;
        for (final String l : records("dec")) {
            if (l.contains("\"obs\":") && l.contains("{\"e\":" + hidden.getId() + ",")) {
                AssertJUnit.assertTrue("face down and known to its owner alone: " + l, l.contains(ent));
                seen++;
            }
        }
        AssertJUnit.assertTrue(lines.toString(), seen >= 2);
        AssertJUnit.assertTrue(noStock(game).get("fd_play_window") > 0);
    }

    @Test
    public void cardsShuffledFaceDownBeforeTheyEnterKeepNoLink() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final int seat = game.getRegisteredPlayers().indexOf(p);
        addCards("Swamp", 7, p);
        addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        addCardToZone("Llanowar Elves", p, ZoneType.Graveyard);
        final Card ghastly = addCardToZone("Ghastly Conscription", p, ZoneType.Hand);
        final Script script = new Script().play(ghastly);
        script.on("chooseTargetsFor", null, a -> picks(a, "\"pi\":" + seat));
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
        int down = 0;
        for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
            down += c.isFaceDown() ? 1 : 0;
        }
        AssertJUnit.assertEquals(state(game), 2, down);
        final String last = records("dec").get(records("dec").size() - 1);
        AssertJUnit.assertFalse("no face-down card is known to both seats: " + last,
                last.contains("\"fd\":1,\"pt\":[2,2],\"ty\":[\"Creature\"],\"vis\":[0,1]"));
        // each card, for each seat, as the pile is made face down and as it enters
        AssertJUnit.assertEquals(Integer.valueOf(8), noStock(game).get("know_lost_mixed"));
    }

    // ------------------------------------------------------------------
    // the exchange on each road (the bar of interface version 6, Face-down cards): the same game with another
    // hidden card shows the other seat the same thing, record for record

    /** The faces and names of a line that the seat `other` may not see, taken out by its own lists of who may. A face
     *  or name it may see, or one written with no list, stays, and differs between the two games. */
    private static String shown(final String line, final int other) {
        final Matcher m = Pattern.compile(",\"face\":\\{\"ak\":\"[0-9a-f]+\",\"see\":\\[([0-9,]*)\\]\\}"
                + "|\"n\":\"[^\"]*\",\"see\":\\[([0-9,]*)\\]").matcher(line);
        final StringBuilder out = new StringBuilder();
        while (m.find()) {
            final String see = m.group(1) != null ? m.group(1) : m.group(2);
            final boolean may = List.of(see.split(",")).contains(String.valueOf(other));
            m.appendReplacement(out, Matcher.quoteReplacement(may ? m.group() : "HIDDEN[" + see + "]"));
        }
        return m.appendTail(out).toString();
    }

    /** The events of the frame from the first one that holds `from` (null: all), as the seat `other` is shown them,
     *  and the last board: a face-down card's name is taken out unless its `vis` names the seat. */
    private List<String> shownTo(final int other, final String from) {
        V2Frame.flush();
        final List<String> out = new ArrayList<>();
        boolean on = from == null;
        String board = null;
        for (final String l : lines) {
            on |= l.contains(from == null ? "" : from);
            if (on && l.startsWith("{\"k\":\"ev\"")) {
                out.add(shown(l, other));
            }
            if (l.startsWith("{\"k\":\"dec\"") && l.contains(",\"obs\":")) {
                board = l.substring(l.indexOf(",\"obs\":"));
            }
        }
        AssertJUnit.assertFalse("there is something to compare", out.isEmpty());
        final Matcher m = Pattern.compile("\\{\"e\":\\d+,\"n\":\"[^\"]*\"[^{}]*\"fd\":1[^{}]*\\}").matcher(board);
        final StringBuilder b = new StringBuilder();
        while (m.find()) {
            final Matcher vis = Pattern.compile("\"vis\":\\[([0-9,]*)\\]").matcher(m.group());
            final boolean may = vis.find() && List.of(vis.group(1).split(",")).contains(String.valueOf(other));
            m.appendReplacement(b, Matcher.quoteReplacement(may ? m.group()
                    : m.group().replaceFirst("\"n\":\"[^\"]*\"", "\"n\":HIDDEN")));
        }
        out.add(shown(m.appendTail(b).toString(), other));
        return out;
    }

    /** Plays the scene with each hidden card and compares what the other seat is shown. `held` is a text that the
     *  scene must have written, so that a scene that did nothing fails; neither card's name may be shown. */
    private void exchange(final String a, final String b, final String held, final String from,
            final java.util.function.BiConsumer<Game, String> scene) {
        final List<List<String>> got = new ArrayList<>();
        for (final String name : List.of(a, b)) {
            seed();
            final Game game = initAndCreateGame();
            scene.accept(game, name);
            final int other = game.getRegisteredPlayers().indexOf(oppOf(game));
            final List<String> shown = shownTo(other, from);
            final String all = String.join("\n", shown);
            AssertJUnit.assertTrue("the scene took place (" + held + "): " + state(game) + all,
                    Pattern.compile(held).matcher(all).find());
            AssertJUnit.assertTrue("the frame holds the card for the seat that knows it: " + lines,
                    String.join("\n", lines).contains(name));
            AssertJUnit.assertFalse(name + " is shown: " + all, all.contains(name));
            got.add(shown);
            closeFrame();
        }
        AssertJUnit.assertEquals(String.join("\n", got.get(0)), String.join("\n", got.get(1)));
    }

    private void play(final Game game, final Player p, final Script script) {
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
    }

    @Test
    public void aTriggerWhoseCauseIsAFaceDownCardShowsNoFace() {
        exchange("Abzan Guide", "Ainok Tracker", "Soul Warden", null, (game, name) -> {
            final Player p = seatOf(game);
            final int life = p.getLife();
            ready("Soul Warden", p);
            castFaceDown(game, p, name);
            resolve(game);
            round(game);
            AssertJUnit.assertEquals("the trigger resolved: " + state(game), life + 1, p.getLife());
        });
    }

    @Test
    public void aCopyOfAFaceDownCardShowsNoFace() {
        exchange("Abzan Guide", "Ainok Tracker", "Quasiduplicate", null, (game, name) -> {
            final Player p = seatOf(game);
            final Card down = addCard(name, p);
            down.turnFaceDown(true);
            down.setSickness(false);
            addCards("Island", 3, p);
            final Script script = new Script().play(addCardToZone("Quasiduplicate", p, ZoneType.Hand));
            script.on("chooseTargetsFor", null, x -> picks(x, e(down)));
            play(game, p, script);
            AssertJUnit.assertEquals(state(game), 1,
                    p.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isToken).count());
        });
    }

    @Test
    public void aCardForetoldShowsNoFace() {
        exchange("Behold the Multiverse", "Saw It Coming", "exile", null, (game, name) -> {
            final Player p = seatOf(game);
            addCards("Island", 2, p);
            final Card c = addCardToZone(name, p, ZoneType.Hand);
            play(game, p, new Script().play(c, "oretell"));
            AssertJUnit.assertEquals(state(game), ZoneType.Exile, zone(game, c));
            AssertJUnit.assertTrue(state(game), game.getCardState(c).isFaceDown());
        });
    }

    @Test
    public void aCardHiddenInExileAndOfferedToItsOwnerShowsNoFace() {
        exchange("Grizzly Bears", "Hill Giant", "exile", null, (game, name) -> {
            final Player p = seatOf(game);
            final Card bridge = addCard("Mosswort Bridge", p);
            bridge.setTapped(false);
            addCard("Forest", p);
            addCard("Craw Wurm", p);
            addCard("Craw Wurm", p);
            final Card hidden = addCardToZone(name, p, ZoneType.Exile);
            hidden.turnFaceDown(true);
            hidden.addMayLookFaceDownExile(p);
            hidden.setExiledWith(bridge);
            bridge.addExiledCard(hidden);
            final Script script = new Script().play(bridge, "play the exiled");
            script.on("confirmAction", null, x -> List.of(0));
            play(game, p, script);
            AssertJUnit.assertEquals(script.dump(), 1, script.of("confirmAction", null).size());
        });
    }

    @Test
    public void aManifestedCardShowsNoFace() {
        exchange("Hill Giant", "Swamp", "Soul Summons", null, (game, name) -> {
            final Player p = seatOf(game);
            addCards("Plains", 2, p);
            final Card top = addCardToZone(name, p, ZoneType.Library);
            play(game, p, new Script().play(addCardToZone("Soul Summons", p, ZoneType.Hand)));
            AssertJUnit.assertEquals(state(game), ZoneType.Battlefield, zone(game, top));
            AssertJUnit.assertTrue(state(game), game.getCardState(top).isFaceDown());
        });
    }

    @Test
    public void aLookAtAFaceDownCardShowsItsFaceToTheLookerAlone() {
        exchange("Abzan Guide", "Ainok Tracker", "Smoke Teller", null, (game, name) -> {
            final Player p = seatOf(game);
            addCards("Island", 2, p);
            final Card teller = ready("Smoke Teller", p);
            final Card down = addCard(name, p);
            down.turnFaceDown(true);
            down.setSickness(false);
            final Script script = new Script().play(teller);
            script.on("chooseTargetsFor", null, x -> picks(x, e(down)));
            play(game, p, script);
            AssertJUnit.assertEquals(state(game), 2, tapped(p, "Island"));
        });
    }

    @Test
    public void cardsShuffledFaceDownShowTheSameWhicheverIsWhich() {
        // the pile is public before it is mixed, so the comparison begins where the mixing does
        final List<List<String>> got = new ArrayList<>();
        for (final List<String> pile : List.of(List.of("Hill Giant", "Llanowar Elves"),
                List.of("Llanowar Elves", "Hill Giant"))) {
            seed();
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCards("Swamp", 7, p);
            for (final String name : pile) {
                addCardToZone(name, p, ZoneType.Graveyard);
            }
            final Script script = new Script().play(addCardToZone("Ghastly Conscription", p, ZoneType.Hand));
            script.on("chooseTargetsFor", null, x -> picks(x, "\"pi\":" + game.getRegisteredPlayers().indexOf(p)));
            play(game, p, script);
            final List<String> shown = shownTo(game.getRegisteredPlayers().indexOf(oppOf(game)), null);
            final int at = java.util.stream.IntStream.range(0, shown.size())
                    .filter(i -> shown.get(i).contains("\"battlefield\"") && shown.get(i).contains("\"fd\":1"))
                    .findFirst().orElse(-1);
            AssertJUnit.assertTrue("a card enters face down: " + String.join("\n", shown), at >= 0);
            final String all = String.join("\n", shown.subList(at, shown.size()));
            AssertJUnit.assertFalse(all, all.contains("Hill Giant") || all.contains("Llanowar Elves"));
            got.add(shown.subList(at, shown.size()));
            closeFrame();
        }
        AssertJUnit.assertEquals(String.join("\n", got.get(0)), String.join("\n", got.get(1)));
    }
}
