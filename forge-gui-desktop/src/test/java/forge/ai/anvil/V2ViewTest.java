package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.function.BiConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.card.CardStateName;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * Interface version 7, what the seat is shown (docs/design/v2-interface.md, points 1 to 4 and 9 to 11): each card by
 * the face that is up and with its own characteristics where no row of the card table has them, what stands on the
 * stack as it was announced, the objects that left play, and the public marks of cards and players. Each field that
 * could hide something is played twice with another hidden card, and the other seat is shown the same.
 */
public class V2ViewTest extends V2SeatFixture {

    private static String entity(final String dec, final Card c) {
        final String e = V2ChangedTest.entity(dec, c);
        // a link to the card can stand before the card itself
        return e.contains("\"z\":") || e.contains("\"c\":") ? e : entity(dec.substring(dec.indexOf(e) + e.length()), c);
    }

    private String last() {
        final List<String> d = records("dec");
        for (int i = d.size() - 1; i >= 0; i--) {
            if (d.get(i).contains(",\"obs\":")) {
                return d.get(i);
            }
        }
        throw new AssertionError("no observation: " + lines);
    }

    private String play(final Game game, final Player p, final Script script) {
        sit(game, p, script);
        frame(game);
        round(game);
        resolve(game);
        round(game);
        return last();
    }

    private static void has(final String text, final String part) {
        AssertJUnit.assertTrue(part + " is in " + text, text.contains(part));
    }

    private static void hasNot(final String text, final String part) {
        AssertJUnit.assertFalse(part + " is not in " + text, text.contains(part));
    }

    /** The first event of a kind that names the card. */
    private String event(final String kind, final Card c) {
        V2Frame.flush();
        for (final String l : records("ev")) {
            if (l.contains("\"kind\":\"" + kind + "\"") && Pattern.compile("\"e\":" + c.getId() + "\\b").matcher(l).find()) {
                return l;
            }
        }
        throw new AssertionError("no " + kind + " of " + c + ": " + records("ev"));
    }

    /** The JSON value of a field, brackets matched. */
    private static String field(final String text, final String key) {
        final int at = text.indexOf("\"" + key + "\":");
        AssertJUnit.assertTrue(key + " is in " + text, at >= 0);
        final int from = at + key.length() + 3;
        int depth = 0;
        for (int i = from; i < text.length(); i++) {
            final char ch = text.charAt(i);
            if (ch == '{' || ch == '[') {
                depth++;
            } else if (ch == '}' || ch == ']') {
                if (--depth <= 0) {
                    return text.substring(from, depth < 0 ? i : i + 1);
                }
            } else if (ch == ',' && depth == 0) {
                return text.substring(from, i);
            }
        }
        throw new AssertionError(text);
    }

    /** The stack entry of a card in the first observation that holds one. */
    private String entry(final Card c) {
        for (final String d : records("dec")) {
            final int at = d.indexOf(",\"stack\":[");
            if (at >= 0 && d.indexOf("{\"e\":" + c.getId() + ",\"c\":", at) >= 0) {
                return entity(d.substring(d.indexOf("{\"e\":" + c.getId() + ",\"c\":", at)), c);
            }
        }
        throw new AssertionError("no entry of " + c + dumpDecs());
    }

    /** The cast's event holds the fields of the stack entry, field for field. */
    private void sameInTheEvent(final Card c, final String entry) {
        final String ev = event("SpellAbilityCast", c);
        for (final String key : new String[] {"nodes", "x", "paid", "occ"}) {
            AssertJUnit.assertEquals(key + ": " + ev, entry.contains("\"" + key + "\":"), ev.contains("\"" + key + "\":"));
            if (entry.contains("\"" + key + "\":")) {
                AssertJUnit.assertEquals(field(entry, key), field(ev, key));
            }
        }
    }

    // ------------------------------------------------------------------
    // point 1: names and characteristics

    @Test
    public void aTokenShowsWhatItIs() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card raise = addCardToZone("Raise the Alarm", p, ZoneType.Hand);
        addCards("Plains", 2, p);
        final String dec = play(game, p, new Script().play(raise));
        has(dec, "\"tok\":1");
        for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
            if (c.isToken()) {
                has(entity(dec, c), "\"ty\":[\"Creature\",\"Soldier\"],\"col\":[\"W\"],\"kw\":[]");
            }
        }
    }

    @Test
    public void aTransformedCardHasItsFacesNameAndCharacteristics() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card c = ready("Reckless Waif", p);
        c.setState(CardStateName.Backside, true);
        final String e = entity(play(game, p, new Script()), c);
        has(e, "\"n\":\"Merciless Predator\"");
        has(e, "\"ty\":[\"Creature\",\"Werewolf\"],\"col\":[\"R\"],\"kw\":[]");
    }

    @Test
    public void aCloneIsNamedByWhatItCopiesInEveryRecord() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Grizzly Bears", oppOf(game));
        final Card clone = addCardToZone("Clone", p, ZoneType.Hand);
        addCards("Island", 4, p);
        final Script script = new Script().play(clone);
        script.on("confirm", null, a -> List.of(1));
        script.on("choose", null, a -> has(a.opts, "\"id\"") ? List.of(a.opts.size() - 1) : null);
        final String dec = play(game, p, script);
        AssertJUnit.assertEquals(state(game), "Grizzly Bears", game.getCardState(clone).getName());
        final String e = entity(dec, clone);
        has(e, "\"n\":\"Grizzly Bears\"");
        has(e, "\"ty\":[\"Bear\",\"Creature\"],\"col\":[\"G\"],\"kw\":[]");
        // and a reference written now has that one name
        final StringBuilder sb = new StringBuilder();
        V2Frame.ref(game, sb, clone.getId(), null);
        has(sb.toString(), "\"n\":\"Grizzly Bears\"");
    }

    @Test
    public void aPrototypeShowsTheCharacteristicsItWasCastWith() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card c = addCardToZone("Blitz Automaton", p, ZoneType.Hand);
        addCards("Mountain", 3, p);
        final String e = entity(play(game, p, new Script().play(c)), c);
        has(e, "\"n\":\"Blitz Automaton\"");
        has(e, "\"col\":[\"R\"],\"kw\":[\"Haste\",\"Prototype:2 R\"]");
    }

    @Test
    public void aRoomShowsTheDoorThatIsOpen() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card room = addCard("Dollmaker's Shop", p);
        room.setUnlockedRooms(new java.util.HashSet<>(List.of(CardStateName.LeftSplit)));
        room.updateRooms();
        final String e = entity(play(game, p, new Script()), room);
        has(e, "\"n\":\"Dollmaker's Shop\"");
        has(e, "\"ty\":[\"Enchantment\",\"Room\"]");
        has(e, "\"st\":[\"door:Dollmaker's Shop\"]");
    }

    // ------------------------------------------------------------------
    // point 2: the stack

    @Test
    public void aModalSpellShowsItsModesWithTheirTargets() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        final Card bear = ready("Grizzly Bears", opp);
        addCard("Sol Ring", opp);       // a third mode has a target, so the choice is one
        final Card command = addCardToZone("Kolaghan's Command", p, ZoneType.Hand);
        addCards("Badlands", 3, p);
        final List<String> modes = new ArrayList<>();
        final Script script = new Script().play(command);
        script.on("chooseModeForAbility", null, a -> {
            for (final String o : a.opts) {
                modes.add(o);
            }
            final List<Integer> out = new ArrayList<>();
            for (int i = 0; i < a.opts.size(); i++) {
                if (a.opts.get(i).contains("discards") || a.opts.get(i).contains("damage")) {
                    out.add(i);
                }
            }
            return out;
        });
        script.on("chooseTargetsFor", null, a -> has(a.opts, e(bear)) ? picks(a, e(bear))
                : picks(a, "\"pi\":" + game.getRegisteredPlayers().indexOf(opp)));
        play(game, p, script);
        final String entry = entry(command);
        final String nodes = field(entry, "nodes");
        AssertJUnit.assertEquals("the root and two modes: " + nodes, 3, nodes.split("\\{\"ak\":").length - 1);
        // the discard is printed before the damage, and the root has no target of its own
        AssertJUnit.assertTrue(nodes, Pattern.compile("^\\[\\{\"ak\":\"[0-9a-f]{16}\"\\},\\{\"ak\":\"[0-9a-f]{16}\",\"tgt\":"
                + "\\[\\{\"pi\":0\\}\\]\\},\\{\"ak\":\"[0-9a-f]{16}\",\"tgt\":\\[\\{\"e\":" + bear.getId()
                + ",\"n\":\"Grizzly Bears\"\\}\\]\\}\\]$").matcher(nodes).matches());
        // a mode's node has the key its option had
        final Matcher m = Pattern.compile("\"ak\":\"([0-9a-f]{16})\"").matcher(nodes);
        m.find();
        while (m.find()) {
            final String ak = m.group(1);
            AssertJUnit.assertTrue(ak + " is an option of " + modes, modes.stream().anyMatch(o -> o.contains(ak)));
        }
        hasNot(entry.replace(nodes, ""), "\"tgt\"");
        has(entry, "\"paid\":{\"B\":");
        sameInTheEvent(command, entry);
        noStock(game);
    }

    @Test
    public void aModeChosenTwiceStandsTwice() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 5);
        final Card spell = addCardToZone("Mystic Confluence", p, ZoneType.Hand);
        addCards("Island", 5, p);
        final Script script = new Script().play(spell);
        script.on("chooseModeForAbility", null, a -> {
            for (int i = 0; i < a.opts.size(); i++) {
                if (a.opts.get(i).contains("raw a card")) {
                    return List.of(i, i, i);
                }
            }
            return null;
        });
        play(game, p, script);
        final String nodes = field(entry(spell), "nodes");
        final Matcher m = Pattern.compile("^\\[\\{\"ak\":\"([0-9a-f]{16})\"\\},(\\{\"ak\":\"[0-9a-f]{16}\"\\}),\\2,\\2\\]$")
                .matcher(nodes);
        AssertJUnit.assertTrue(nodes, m.matches());
        AssertJUnit.assertFalse(nodes, m.group(2).contains(m.group(1)));
    }

    @Test
    public void aDividedSpellShowsEachShare() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card a1 = ready("Grizzly Bears", oppOf(game));
        final Card a2 = ready("Hill Giant", oppOf(game));
        final Card arc = addCardToZone("Arc Lightning", p, ZoneType.Hand);
        addCards("Mountain", 3, p);
        final Script script = new Script().play(arc);
        script.on("chooseTargetsFor", null, a -> {
            if (a.form.equals("number")) {
                return List.of(Math.min(a.hi, 1));
            }
            final int at = find(a.opts, e(a2));
            final int at1 = find(a.opts, e(a1));
            return a.form.equals("set") && at >= 0 && at1 >= 0 && a.max >= 2 ? List.of(at, at1)
                    : at >= 0 ? List.of(at) : at1 >= 0 ? List.of(at1) : null;
        });
        play(game, p, script);
        final String entry = entry(arc);
        final String nodes = field(entry, "nodes");
        final int targets = nodes.split("\"e\":").length - 1;
        AssertJUnit.assertTrue(nodes, targets >= 1);
        final String[] div = field(nodes, "div").replaceAll("[\\[\\]]", "").split(",");
        AssertJUnit.assertEquals(nodes, targets, div.length);
        int sum = 0;
        for (final String d : div) {
            sum += Integer.parseInt(d);
        }
        AssertJUnit.assertEquals(nodes, 3, sum);
        sameInTheEvent(arc, entry);
    }

    @Test
    public void anAnnouncedXAndThePaymentAreShown() {
        for (final int x : new int[] {2, 0}) {
            seed();
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final Card blaze = addCardToZone("Blaze", p, ZoneType.Hand);
            addCards("Mountain", 3, p);
            final Script script = new Script().play(blaze);
            script.on("announceRequirements", null, a -> List.of(x));
            script.on("chooseTargetsFor", null, a -> picks(a, "\"pi\":0"));
            play(game, p, script);
            final String entry = entry(blaze);
            has(entry, "\"x\":" + x + ",\"paid\":{\"R\":" + (x + 1) + "}");
            sameInTheEvent(blaze, entry);
            closeFrame();
        }
    }

    /** Every entry of the card's in the observations, in their order and without repeats. */
    private java.util.Set<String> entries(final Card c) {
        final java.util.Set<String> out = new java.util.LinkedHashSet<>();
        for (final String d : records("dec")) {
            final int at = d.indexOf(",\"stack\":[");
            final int from = at < 0 ? -1 : d.indexOf("{\"e\":" + c.getId() + ",\"c\":", at);
            if (from >= 0) {
                out.add(entity(d.substring(from), c));
            }
        }
        return out;
    }

    /** The other seat counters the seat's Divination unless it pays, which it does. */
    private void unless(final String counter, final int islands, final int x, final String own) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        fillLibrary(p, 5);
        fillLibrary(opp, 5);
        final Card draw = addCardToZone("Divination", p, ZoneType.Hand);
        addCards("Island", 3, p);
        addCards("Swamp", 3, p);
        addCards("Mountain", 3, p);     // a choice at every step: a forced ask holds no observation
        final Card leak = addCardToZone(counter, opp, ZoneType.Hand);
        addCards("Island", islands, opp);
        final Script other = new Script().play(leak);
        other.on("announceRequirements", null, a -> List.of(x));
        sit(game, opp, other);
        final Script script = new Script().play(draw);
        script.on("payManaCost", "source", a -> a.opts.stream().anyMatch(o -> o.contains("{B}")) && a.host == draw
                ? List.of(find(a.opts, "\\{U\\}")) : null);
        script.on("payManaCost", null, a -> a.form.equals("yes_no") ? List.of(1) : null);
        script.on("payCostToPreventEffect", null, a -> List.of(1));
        play(game, p, script);
        int asked = 0;
        for (final String d : records("dec")) {
            asked += d.contains(",\"obs\":") && d.contains("\"cb\":\"payManaCost") && d.contains("\"host\":" + leak.getId() + ",")
                    && d.contains("\"p\":1") ? 1 : 0;
        }
        AssertJUnit.assertTrue("the running payment is asked about " + asked + dumpDecs(), asked > 1);
        final java.util.Set<String> seen = entries(leak);
        AssertJUnit.assertEquals(seen.toString(), 1, seen.size());
        has(seen.iterator().next(), own);
        sameInTheEvent(leak, seen.iterator().next());
        closeFrame();
    }

    @Test
    public void aPaymentAsASpellResolvesIsNotTheSpellsOwn() {
        unless("Mana Leak", 2, 0, "\"paid\":{\"U\":2}");
    }

    @Test
    public void norIsItsX() {
        unless("Condescend", 4, 3, "\"x\":3,\"paid\":{\"U\":4}");
        // the engine puts the X that is paid now over the spell's
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 5);
        final Card leak = addCardToZone("Divination", p, ZoneType.Hand);
        addCards("Island", 3, p);
        sit(game, p, new Script().play(leak));
        frame(game);
        round(game);
        hasNot(entity(field(V2Frame.snapshot(game), "stack"), leak), "\"x\"");
        game.getStack().peekAbility().setXManaCostPaid(5);
        hasNot(entity(field(V2Frame.snapshot(game), "stack"), leak), "\"x\"");
    }

    @Test
    public void aCopyHasTheXAndNoPayment() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card blaze = addCardToZone("Blaze", p, ZoneType.Hand);
        final Card fork = addCardToZone("Fork", p, ZoneType.Hand);
        addCards("Mountain", 5, p);
        final Script script = new Script().play(blaze).play(fork);
        script.on("announceRequirements", null, a -> List.of(2));
        script.on("chooseTargetsFor", null, a -> has(a.opts, "\"pi\":0") ? picks(a, "\"pi\":0") : null);
        play(game, p, script);
        final java.util.Set<String> of = entries(blaze);
        AssertJUnit.assertEquals(of.toString(), 1, of.size());
        has(of.iterator().next(), "\"x\":2,\"paid\":{\"R\":3}");
        String copy = null;
        for (final String l : records("ev")) {
            copy = l.contains("\"kind\":\"SpellAbilityCast\"") && l.contains("\"n\":\"Blaze\"")
                    && !l.contains("\"e\":" + blaze.getId() + ",") ? l : copy;
        }
        AssertJUnit.assertNotNull(records("ev").toString(), copy);
        has(copy, "\"x\":2");
        hasNot(copy, "\"paid\"");
    }

    @Test
    public void anXChangedOnTheStackIsTheNewOne() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Unbound Flourishing", p);
        final Card snake = addCardToZone("Stonecoil Serpent", p, ZoneType.Hand);
        addCards("Forest", 2, p);
        final Script script = new Script().play(snake);
        script.on("announceRequirements", null, a -> List.of(2));
        play(game, p, script);
        final List<String> of = new java.util.ArrayList<>(entries(snake));
        has(of.get(0), "\"x\":2,\"paid\":{\"G\":2}");
        has(of.get(of.size() - 1), "\"x\":4,\"paid\":{\"G\":2}");
    }

    @Test
    public void aSpellTargetThatHasLeftTheStackIsNamedByItsCard() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        fillLibrary(p, 5);
        final Card draw = addCardToZone("Divination", p, ZoneType.Hand);
        addCards("Island", 3, p);
        final Card leak = addCardToZone("Mana Leak", opp, ZoneType.Hand);
        final Card counter = addCardToZone("Counterspell", opp, ZoneType.Hand);
        addCards("Island", 4, opp);
        final Script other = new Script().play(leak).play(counter);
        other.on("chooseTargetsFor", null, a -> has(a.opts, e(draw)) ? picks(a, e(draw)) : null);
        sit(game, opp, other);
        final Script script = new Script().play(draw);
        play(game, p, script);
        final List<String> of = new java.util.ArrayList<>(entries(leak));
        has(of.get(0), "\"tgt\":[{\"e\":" + draw.getId() + ",\"ns\":\"stack\",\"at\":0}]");
        has(of.get(of.size() - 1), "\"tgt\":[{\"e\":" + draw.getId() + ",\"n\":\"Divination\"}]");
    }

    @Test
    public void aMultikickerIsNamedOnceForEachTime() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card chalice = addCardToZone("Everflowing Chalice", p, ZoneType.Hand);
        addCards("Island", 5, p);
        final Script script = new Script().play(chalice);
        script.on("chooseNumberForKeywordCost", null, a -> List.of(2));
        play(game, p, script);
        final String entry = entry(chalice);
        has(entry, "\"paid\":{\"U\":4},\"occ\":{\"opt\":[\"Multikicker\",\"Multikicker\"]}");
        sameInTheEvent(chalice, entry);
    }

    @Test
    public void aFaceDownSpellShowsItsRootAloneUnderTheFaceDownKey() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Plains", 3, p);
        final Card c = addCardToZone("Abzan Guide", p, ZoneType.Hand);
        play(game, p, new Script().play(c, "face down"));
        final String entry = entry(c);
        AssertJUnit.assertEquals("[{\"ak\":\"" + AbilityKey.key(V2Frame.FACE_DOWN_CANON) + "\"}]", field(entry, "nodes"));
        for (final String key : new String[] {"\"x\":", "\"occ\":"}) {
            hasNot(entry, key);
        }
        has(entry, "\"paid\":{\"W\":3}");     // all saw the mana leave the pool
        sameInTheEvent(c, entry);
    }

    /** A trigger whose cause is a card another seat may not see. */
    private void drawn(final Game game, final String name) {
        final Player p = seatOf(game);
        ready("The Locust God", p);
        final Card top = addCardToZone(name, p, ZoneType.Library);
        final Card opt = addCardToZone("Reach Through Mists", p, ZoneType.Hand);
        addCard("Island", p);
        play(game, p, new Script().play(opt));
        resolve(game);
        round(game);
        AssertJUnit.assertEquals(state(game), ZoneType.Hand, zone(game, top));
        int causes = 0;
        for (final String l : records("ev")) {
            if (l.contains("\"kind\":\"SpellAbilityCast\"") && l.contains("\"cause\"")) {
                has(field(l, "cause"), "{\"e\":" + top.getId() + ",\"n\":\"" + name + "\",\"see\":[1]}");
                causes++;
            }
        }
        AssertJUnit.assertEquals(1, causes);
    }

    @Test
    public void aDrawnCardThatCausesATriggerIsTheDrawersAlone() {
        exchange("Craw Wurm", "Hill Giant", this::drawn);
    }

    // ------------------------------------------------------------------
    // point 3: what leaves play

    @Test
    public void aDyingTokenKeepsItsNameInItsMoveAndInTheCause() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card artist = ready("Blood Artist", p);
        final Card token = addToken("w_1_1_soldier", oppOf(game));
        final Card shock = addCardToZone("Shock", p, ZoneType.Hand);
        addCard("Mountain", p);
        final Script script = new Script().play(shock);
        script.on("chooseTargetsFor", null, a -> has(a.opts, e(token)) ? picks(a, e(token)) : null);
        play(game, p, script);
        final String name = "{\"e\":" + token.getId() + ",\"n\":\"" + token.getName() + "\"";
        has(event("CardChangeZone", token), name);
        final String cast = event("SpellAbilityCast", artist);
        has(field(cast, "occ"), name);
        noStock(game);
    }

    @Test
    public void aZonesOwnEventNamesTheFaceTheCardArrivedWith() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card waif = ready("Reckless Waif", p);
        sit(game, p, new Script());
        frame(game);
        round(game);
        final int from = lines.size();
        final Card gone = game.getAction().exile(waif, null, null);
        gone.changeToState(CardStateName.Backside);
        game.getAction().moveToPlay(gone, p, null, null);
        V2Frame.flush();
        final List<String> got = new ArrayList<>();
        final Pattern name = Pattern.compile("\"zoneType\":\"([A-Za-z]+)\".*\"mode\":\"([A-Za-z]+)\",\"card\":\\{\"e\":"
                + waif.getId() + ",\"n\":\"([^\"]*)\"");
        for (final String l : lines.subList(from, lines.size())) {
            final Matcher m = name.matcher(l);
            if (l.contains("\"kind\":\"Zone\"") && m.find()) {
                got.add(m.group(1) + " " + m.group(2) + " " + m.group(3));
            }
        }
        AssertJUnit.assertEquals(List.of("Battlefield Removed Reckless Waif", "Exile Added Reckless Waif",
                "Exile Removed Merciless Predator", "Battlefield Added Merciless Predator"), got);
    }

    @Test
    public void anObjectThatWasGoneFromAFrameComesBackAsANewOne() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        sit(game, p, new Script());
        frame(game);
        game.getAction().becomeMonarch(p, null);
        round(game);
        final Card crown = p.getCardsIn(ZoneType.Command).get(0);
        hasNot(entity(last(), crown), "\"sg\"");
        game.getAction().becomeMonarch(oppOf(game), null);
        V2Frame.snapshot(game);
        game.getAction().becomeMonarch(p, null);
        AssertJUnit.assertEquals(crown.getId(), p.getCardsIn(ZoneType.Command).get(0).getId());
        has(entity(V2Frame.snapshot(game), crown), "\"sg\":[1,1]");
    }

    @Test
    public void anAsksHostIsOneOfTheCardsItShows() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", p);
        final Card food = addToken("c_a_food_sac", p);
        final V2Controller c = sit(game, p, new Script());
        frame(game);
        round(game);
        final forge.game.spellability.SpellAbility sa = food.getSpellAbilities().get(0);
        sa.setActivatingPlayer(p);
        c.confirmAction(sa, null, "?", List.of(), bear, null);
        has(decs("confirmAction", null).get(0).line, "\"host\":" + food.getId());
        game.getAction().moveToGraveyard(food, null);
        game.getAction().checkStateEffects(true);
        c.confirmAction(sa, null, "?", List.of(), bear, null);
        hasNot(decs("confirmAction", null).get(1).line, "\"host\"");
    }

    /** A creature with a trigger for leaving play is put second from the top of its owner's library. */
    private Card oust(final Game game, final String name) {
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        fillLibrary(opp, 5);
        final Card beast = ready(name, opp);
        final Card oust = addCardToZone("Oust", p, ZoneType.Hand);
        addCard("Plains", p);
        final Script script = new Script().play(oust);
        script.on("chooseTargetsFor", null, a -> picks(a, e(beast)));
        play(game, p, script);
        AssertJUnit.assertEquals(state(game), ZoneType.Library, zone(game, beast));
        return beast;
    }

    @Test
    public void aCardPutIntoALibraryKeepsItsNameInItsMoveAndInTheCause() {
        final Game game = initAndCreateGame();
        final Card beast = oust(game, "Thragtusk");
        final String name = "{\"e\":" + beast.getId() + ",\"n\":\"Thragtusk\"";
        has(event("CardChangeZone", beast), name);
        String cause = null;
        for (final String l : records("ev")) {
            if (l.contains("\"kind\":\"SpellAbilityCast\"") && l.contains("\"cause\"")) {
                cause = field(l, "cause");
            }
        }
        AssertJUnit.assertNotNull("its trigger went on the stack: " + records("ev"), cause);
        has(cause, name);
    }

    @Test
    public void theCardInTheLibraryIsHiddenAgainFromTheNextEventOn() {
        final Game game = initAndCreateGame();
        final Card beast = oust(game, "Hill Giant");
        final int from = lines.size();
        final Player opp = oppOf(game);
        opp.shuffle(null);
        opp.drawCards(6);
        AssertJUnit.assertEquals(ZoneType.Hand, zone(game, beast));
        V2Frame.flush();
        final StringBuilder sb = new StringBuilder();
        V2Frame.ref(game, sb, beast.getId(), null);
        lines.add(sb.toString());
        int seen = 0;
        for (final String l : lines.subList(from, lines.size())) {
            final Matcher m = Pattern.compile("\\{\"e\":" + beast.getId() + "(,\"n\":\"[^\"]*\")?(,\"see\":\\[[0-9,]*\\])?")
                    .matcher(l);
            while (m.find()) {
                seen++;
                AssertJUnit.assertTrue("the drawn card is the drawer's alone: " + l,
                        m.group(2) != null && !m.group(2).contains("1"));
            }
        }
        AssertJUnit.assertTrue(seen > 0);
    }

    /** What the frame shows a seat, names it may not see taken out by the references' own lists. */
    private List<String> shownTo(final int other) {
        V2Frame.flush();
        final List<String> out = new ArrayList<>();
        final Pattern ref = Pattern.compile("\\{\"e\":\\d+(,\"n\":\"[^\"]*\")?,\"see\":\\[([0-9,]*)\\]");
        for (final String l : lines) {
            if (!l.startsWith("{\"k\":\"ev\"")) {
                continue;
            }
            final Matcher to = Pattern.compile("\"kind\":\"[A-Za-z]+\"(?:,\"act\":\\d+)?,\"see\":\\[([0-9,]*)\\]").matcher(l);
            if (to.find() && !List.of(to.group(1).split(",")).contains(String.valueOf(other))) {
                continue;       // it is not told that this happened
            }
            final Matcher m = ref.matcher(l);
            final StringBuilder sb = new StringBuilder();
            while (m.find()) {
                m.appendReplacement(sb, Matcher.quoteReplacement(
                        List.of(m.group(2).split(",")).contains(String.valueOf(other)) ? m.group() : "{HIDDEN"));
            }
            out.add(m.appendTail(sb).toString());
        }
        return out;
    }

    /** Plays the scene with each card in the hidden place and compares the other seat's events. */
    private void exchange(final String a, final String b, final BiConsumer<Game, String> scene) {
        final List<String> got = new ArrayList<>();
        for (final String name : List.of(a, b)) {
            seed();
            final Game game = initAndCreateGame();
            scene.accept(game, name);
            final String shown = String.join("\n", shownTo(game.getRegisteredPlayers().indexOf(oppOf(game))));
            hasNot(shown, name);
            has(String.join("\n", lines), name);
            got.add(shown);
            closeFrame();
        }
        AssertJUnit.assertEquals(got.get(0), got.get(1));
    }

    /** A face-down creature is put into its owner's library: the move and the trigger's cause name it to no other. */
    @Test
    public void aFaceDownCardPutIntoALibraryIsNotNamed() {
        exchange("Abzan Guide", "Ainok Tracker", (game, name) -> {
            final Player p = seatOf(game);
            fillLibrary(p, 5);
            final Card down = ready(name, p);
            down.turnFaceDown(true);
            final Card oust = addCardToZone("Oust", p, ZoneType.Hand);
            addCard("Plains", p);
            final Script script = new Script().play(oust);
            script.on("chooseTargetsFor", null, a -> picks(a, e(down)));
            play(game, p, script);
            AssertJUnit.assertEquals(state(game), ZoneType.Library, zone(game, down));
            hasNot(event("CardChangeZone", down), name);
        });
    }

    private Card tutor(final Game game, final String name) {
        return tutor(game, name, 8);
    }

    private Card tutor(final Game game, final String name, final int others) {
        final Player p = seatOf(game);
        fillLibrary(p, others);
        final Card found = addCardToZone(name, p, ZoneType.Library);
        final Card seal = addCardToZone("Imperial Seal", p, ZoneType.Hand);
        addCard("Swamp", p);
        final Script script = new Script().play(seal);
        script.on("chooseSingleCardForZoneChange", null, a -> picks(a, e(found)));
        final String dec = play(game, p, script);
        AssertJUnit.assertEquals(state(game), found.getId(), p.getCardsIn(ZoneType.Library).get(0).getId());
        final String e = entity(dec, found);
        has(e, "\"n\":\"" + name + "\",\"z\":\"library\"");
        has(e, "\"vis\":[1],\"top\":0");
        return found;
    }

    @Test
    public void aSeatThatTutoredToTheTopKnowsTheCardThere() {
        final Game game = initAndCreateGame();
        final Card found = tutor(game, "Craw Wurm");
        String ask = null;
        for (final String l : records("dec")) {
            if (l.contains("\"cb\":\"chooseSingleCardForZoneChange")) {
                ask = l;
            }
        }
        AssertJUnit.assertEquals("[{\"sy\":\"library\",\"sp\":\"zone\"}]", field(ask, "about"));
        // and loses it at the next shuffle
        seatOf(game).shuffle(null);
        V2Frame.flush();
        AssertJUnit.assertFalse(V2Frame.know(game).has(1, found.getId()));
        noStock(game);
    }

    @Test
    public void theTutoredCardIsTheSeatsAlone() {
        // with 8 cards beside it the shuffle leaves this seed's card on top by itself, with 11 it does not
        exchange("Craw Wurm", "Hill Giant", (game, name) -> tutor(game, name, 8));
        exchange("Craw Wurm", "Hill Giant", (game, name) -> tutor(game, name, 11));
    }

    // ------------------------------------------------------------------
    // point 4: told values

    @Test
    public void aToldValueKeepsColoursTypesAndPlayers() {
        final Game game = initAndCreateGame();
        final Player a = game.getRegisteredPlayers().get(0);
        final Player b = game.getRegisteredPlayers().get(1);
        AssertJUnit.assertEquals("[{\"num\":3}]", V2Value.of(game, "3"));
        AssertJUnit.assertEquals("[{\"sy\":\"R\"},{\"sy\":\"G\"}]", V2Value.of(game, "{R}{G}"));
        AssertJUnit.assertEquals("[{\"sy\":\"R\"}]", V2Value.of(game, "red"));
        AssertJUnit.assertEquals("[{\"sy\":\"W\"},{\"sy\":\"U\"}]", V2Value.of(game,
                forge.util.Lang.joinHomogenous(List.of("white", "blue"))));
        AssertJUnit.assertEquals("[{\"sy\":\"W\"},{\"sy\":\"U\"},{\"sy\":\"G\"}]", V2Value.of(game,
                forge.util.Lang.joinHomogenous(List.of("white", "blue", "green"))));
        AssertJUnit.assertEquals("[{\"sy\":\"Island\"}]", V2Value.of(game, "Island"));
        AssertJUnit.assertEquals("[{\"sy\":\"Goblin\"}]", V2Value.of(game, "Goblin"));
        final String picked = forge.util.Localizer.getInstance().getMessage("lblPlayerPickedChosen", a, b);
        AssertJUnit.assertEquals("[{\"pi\":1}]", V2Value.of(game, picked));
        AssertJUnit.assertEquals("[{\"pi\":0}]", V2Value.of(game, a.toString()));
        for (final String free : new String[] {"redo the red", "a red card", "", "Attack declaration invalid", "red and"}) {
            AssertJUnit.assertNull(free, V2Value.of(game, free));
        }
    }

    @Test
    public void theEventOfAToldValueHoldsWhatItNames() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card ring = addCard("Sol Ring", p);
        final V2Controller c = sit(game, p, new Script());
        frame(game);
        c.notifyOfValue(ring.getSpellAbilities().get(0), p, "red");
        has(event("Value", ring), "\"value\":\"red\",\"val\":[{\"sy\":\"R\"}]");
    }

    // ------------------------------------------------------------------
    // points 9 and 10: the board

    @Test
    public void theFirstSeatSpeedRingAndTiedManaAreShown() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        sit(game, p, new Script());
        frame(game);
        final Card cavern = addCard("Cavern of Souls", p);
        cavern.setChosenType("Goblin");
        for (final forge.game.spellability.SpellAbility sa : cavern.getManaAbilities()) {
            if (sa.getManaPart().isCannotCounterPaidWith()) {
                sa.setActivatingPlayer(p);
                sa.getManaPart().produceMana("R", p, sa);
            }
        }
        p.setSpeed(2);
        p.incrementRingTemptedYou();
        game.fireEvent(new forge.game.event.GameEventGameStarted(forge.game.GameType.Constructed,
                p.getView(), List.of()));
        final String obs = V2Frame.snapshot(game);
        final int first = game.getStartingPlayer() == null ? 1 : game.getRegisteredPlayers().indexOf(game.getStartingPlayer());
        has(field(obs, "glob"), "\"first\":" + first);
        has(obs, "\"mana\":{\"R\":1},\"manar\":[{\"m\":\"R\",\"n\":1,\"r\":\"");
        has(field(obs, "manar"), "AddsNoCounter");
        has(field(obs, "manar"), "Spell.Creature");
        has(obs, "\"speed\":2,\"ring\":1");
    }

    @Test
    public void aCurseNamesThePlayerItEnchants() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card curse = addCard("Curse of Opulence", p);
        curse.attachToEntity(oppOf(game), null, true);
        has(entity(play(game, p, new Script()), curse), "\"attp\":0");
    }

    @Test
    public void aPermanentIsLinkedToTheCardItExiled() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", oppOf(game));
        final Card priest = addCardToZone("Banisher Priest", p, ZoneType.Hand);
        addCards("Plains", 3, p);
        final Script script = new Script().play(priest);
        script.on("chooseTargetsFor", null, a -> picks(a, e(bear)));
        play(game, p, script);
        resolve(game);
        round(game);
        final String dec = last();
        AssertJUnit.assertEquals(state(game), ZoneType.Exile, zone(game, bear));
        has(entity(dec, priest), "\"link\":[{\"e\":" + bear.getId() + ",\"n\":\"Grizzly Bears\"}]");
    }

    /** The bridge's hidden card is in exile face down: the link names the object and not its face. */
    private void hideaway(final Game game, final String name) {
        final Player p = seatOf(game);
        final Card bridge = addCard("Mosswort Bridge", p);
        final Card hidden = addCardToZone(name, p, ZoneType.Exile);
        hidden.turnFaceDown(true);
        hidden.addMayLookFaceDownExile(p);
        hidden.setExiledWith(bridge);
        bridge.addExiledCard(hidden);
        final String dec = play(game, p, new Script());
        AssertJUnit.assertEquals("[{\"e\":" + hidden.getId() + "}]", field(entity(dec, bridge), "link"));
        has(entity(dec, hidden), "\"vis\":[1]");
    }

    @Test
    public void aLinkToAFaceDownCardDoesNotNameIt() {
        for (final String name : new String[] {"Grizzly Bears", "Craw Wurm"}) {
            seed();
            hideaway(initAndCreateGame(), name);
            closeFrame();
        }
    }

    @Test
    public void marksLevelsAndGoadsAreShown() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card wizard = addCard("Wizard Class", p);
        wizard.setClassLevel(2);
        final Card dungeon = addCard("Sol Ring", p);
        dungeon.setCurrentRoom("Trap!");
        final Card bear = ready("Grizzly Bears", p);
        bear.setMonstrous(true);
        bear.setRenowned(true);
        bear.setRingBearer(true);
        bear.addGoad(1L, oppOf(game));
        bear.addGoad(2L, oppOf(game));
        final Card plain = ready("Hill Giant", p);
        final String dec = play(game, p, new Script());
        has(entity(dec, wizard), "\"lvl\":2");
        has(entity(dec, dungeon), "\"room\":\"Trap!\"");
        has(entity(dec, bear), "\"st\":[\"monstrous\",\"renowned\",\"ringbearer\"],\"goad\":[0]");
        for (final String key : new String[] {"\"st\"", "\"goad\"", "\"lvl\"", "\"link\"", "\"room\"", "\"attp\""}) {
            hasNot(entity(dec, plain), key);
        }
    }

    // ------------------------------------------------------------------
    // point 11: what a callback is given

    @Test
    public void aMulliganAskNamesWhoPlaysFirstAndAConfirmationTheCardShown() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", oppOf(game));
        final V2Controller c = sit(game, p, new Script());
        frame(game);
        c.mulliganKeepHand(oppOf(game), 0);
        AssertJUnit.assertEquals("[{\"pi\":0}]", field(decs("mulliganKeepHand", null).get(0).line, "about"));
        final Card priest = addCard("Banisher Priest", p);
        c.confirmReplacementEffect(null, priest.getTriggers().get(0).ensureAbility(), bear, "?");
        AssertJUnit.assertEquals("[{\"e\":" + bear.getId() + ",\"n\":\"Grizzly Bears\"}]",
                field(decs("confirmReplacementEffect", null).get(0).line, "about"));
        // the host stands in the ask already
        c.confirmReplacementEffect(null, priest.getTriggers().get(0).ensureAbility(), priest, "?");
        hasNot(decs("confirmReplacementEffect", null).get(1).line, "\"about\"");
    }

    /** A card in the seat's opponent's library, which no seat has seen, given to an ask of the seat's. */
    private void shownByTheAsk(final String cb, final java.util.function.BiConsumer<V2Controller, Card> ask) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(oppOf(game), 3);
        final Card hidden = addCardToZone("Hill Giant", oppOf(game), ZoneType.Library);
        final V2Controller c = sit(game, p, new Script());
        frame(game);
        final String before = V2Frame.snapshot(game);
        hasNot(before, "{" + e(hidden).replaceAll("[^\"e:0-9]", ""));
        ask.accept(c, hidden);
        V2Frame.flush();
        String dec = "";
        for (final String r : records("dec")) {
            dec = r.contains("\"cb\":\"" + cb) ? r : dec;
        }
        AssertJUnit.assertTrue(dumpDecs(), dec.contains(",\"obs\":"));
        final String x = entity(dec.substring(dec.indexOf(",\"obs\":")), hidden);
        has(x, "\"n\":\"Hill Giant\"");
        has(x, "\"vis\":[1]");
    }

    @Test
    public void aConfirmationsCardIsShownToTheSeatThatIsAsked() {
        shownByTheAsk("confirmAction", (c, x) -> c.confirmAction(new forge.game.spellability.SpellAbility.EmptySa(
                addCard("Island", c.getPlayer()), c.getPlayer()), null, "?", null, x, null));
    }

    @Test
    public void aCardToBePlayedByAnEffectIsShownToTheSeatThatIsAsked() {
        shownByTheAsk("playSaFromPlayEffect", (c, x) -> {
            final forge.game.spellability.SpellAbility sa = x.getFirstSpellAbility();
            sa.setActivatingPlayer(c.getPlayer());
            c.playSaFromPlayEffect(sa);
        });
    }

    @Test
    public void theCardsOfAVoteAreShownToTheSeatThatVotes() {
        shownByTheAsk("vote", (c, x) -> c.vote(new forge.game.spellability.SpellAbility.EmptySa(
                addCard("Island", c.getPlayer()), c.getPlayer()), "?", new java.util.ArrayList<>(List.of(x,
                ready("Grizzly Bears", c.getPlayer()))), com.google.common.collect.ArrayListMultimap.create(), null, false));
    }

    @Test
    public void aPermissionIsNamedWhereItsCardCanBePointedAt() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 3);
        final Card courser = ready("Courser of Kruphix", p);
        final Card land = addCardToZone("Forest", p, ZoneType.Exile);
        sit(game, p, new Script());
        frame(game);
        final forge.game.spellability.SpellAbility sa = land.getFirstSpellAbility() == null
                ? new forge.game.spellability.SpellAbility.EmptySa(land, p) : land.getFirstSpellAbility().copy(p);
        sa.setMayPlay(new forge.game.card.CardPlayOption(new forge.game.player.PlayerCollection(p),
                courser.getStaticAbilities().get(1), false, null, false, false));
        V2Frame.flush();
        has(V2Opt.build(game, p, sa, false).json(), "\"perm\":{\"e\":" + courser.getId() + "}");
        // the card has gone into another's library, where the seat cannot follow it
        game.getAction().moveToLibrary(courser, 0, null);
        p.shuffle(null);
        V2Frame.flush();
        hasNot(V2Opt.build(game, p, sa, false).json(), "\"perm\"");
    }

    @Test
    public void aCombatCostNamesItsCreature() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", p);
        final Card propaganda = addCard("Propaganda", oppOf(game));
        addCards("Island", 2, p);
        final V2Controller c = sit(game, p, new Script());
        frame(game);
        final forge.game.spellability.SpellAbility sa = new forge.game.spellability.SpellAbility.EmptySa(propaganda, p);
        c.payCombatCost(bear, new forge.game.cost.Cost("2", true), sa, "?");
        AssertJUnit.assertEquals("{\"e\":" + bear.getId() + "}", field(decs("payCombatCost", null).get(0).line, "subj"));
    }

    // ------------------------------------------------------------------
    // several cards tutored to the top

    /** Insidious Dreams for two: the seat finds them, the library is shuffled, and it puts them on top in its order. */
    private void dream(final Game game, final String one, final String two, final int others) {
        final Player p = seatOf(game);
        fillLibrary(p, others);
        final Card a1 = addCardToZone(one, p, ZoneType.Library);
        final Card a2 = addCardToZone(two, p, ZoneType.Library);
        final Card dreams = addCardToZone("Insidious Dreams", p, ZoneType.Hand);
        addCardToZone("Sol Ring", p, ZoneType.Hand);
        addCardToZone("Sol Ring", p, ZoneType.Hand);
        addCards("Swamp", 4, p);
        final Script script = new Script().play(dreams);
        script.on("announceRequirements", null, a -> List.of(2));
        script.on("chooseSingleCardForZoneChange", null, a -> has(a.opts, e(a1)) ? picks(a, e(a1)) : picks(a, e(a2)));
        script.on("orderMoveToZoneList", null, a -> picks(a, e(a2), e(a1)));
        final String dec = play(game, p, script);
        AssertJUnit.assertEquals("it was asked the order" + script.dump(), 1, script.of("orderMoveToZoneList", null).size());
        final List<Integer> tops = new ArrayList<>();
        for (final Card c : p.getCardsIn(ZoneType.Library)) {
            if (tops.size() < 2) {
                tops.add(c.getId());
            }
        }
        AssertJUnit.assertEquals(state(game), 2, tops.stream().filter(i -> i == a1.getId() || i == a2.getId()).count());
        for (final Card c : new Card[] {a1, a2}) {
            final String e = entity(dec, c);
            has(e, "\"n\":\"" + (c == a1 ? one : two) + "\",\"z\":\"library\"");
            has(e, "\"vis\":[1],\"top\":" + tops.indexOf(c.getId()));
        }
        noStock(game);
    }

    @Test
    public void severalCardsTutoredToTheTopAreKnownInTheirOrder() {
        for (final int others : new int[] {0, 8, 11}) {
            seed();
            dream(initAndCreateGame(), "Craw Wurm", "Hill Giant", others);
            closeFrame();
        }
    }

    @Test
    public void severalTutoredCardsAreTheSeatsAlone() {
        exchange("Craw Wurm", "Hill Giant", (game, name) -> dream(game, name, "Air Elemental", 8));
    }

    /** The cards are revealed as they are found: the other seat knows which they are, and not in which order. */
    @Test
    public void theOtherSeatIsNotShownTheOrderOfRevealedCards() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 8);
        final Card a1 = addCardToZone("Craw Wurm", p, ZoneType.Library);
        final Card a2 = addCardToZone("Hill Giant", p, ZoneType.Library);
        final Card dawn = addCardToZone("Congregation at Dawn", p, ZoneType.Hand);
        addCards("Forest", 2, p);
        addCard("Plains", p);
        final Script script = new Script().play(dawn);
        script.on("chooseSingleCardForZoneChange", null, a -> has(a.opts, e(a1)) ? picks(a, e(a1))
                : has(a.opts, e(a2)) ? picks(a, e(a2)) : null);
        final String dec = play(game, p, script);
        // three are allowed and two are there: the third ask is answered with none, and that ends the search
        AssertJUnit.assertEquals(script.dump(), 0, script.of("confirmAction", null).size());
        for (final Card c : new Card[] {a1, a2}) {
            has(entity(dec, c), "\"vis\":[1],\"top\":" + p.getCardsIn(ZoneType.Library).indexOf(c));
        }
    }

    // ------------------------------------------------------------------
    // names of the other kinds of face

    @Test
    public void aMutatedCreatureHasTheNameAndCharacteristicsOfItsTop() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", p);
        final Card beast = addCardToZone("Gemrazer", p, ZoneType.Hand);
        addCards("Forest", 3, p);
        final Script script = new Script().play(beast, "utate");
        script.on("chooseTargetsFor", null, a -> has(a.opts, e(bear)) ? picks(a, e(bear)) : null);
        script.on("chooseSingleEntityForEffect", null, a -> has(a.opts, e(beast)) ? picks(a, e(beast)) : null);
        final String e = entity(play(game, p, script), bear);
        has(e, "\"n\":\"Gemrazer\"");
        has(e, "\"ty\":[\"Beast\",\"Creature\"],\"col\":[\"G\"]");
        noStock(game);
    }

    private static void act(final Card host, final String svar, final Player p) {
        final forge.game.spellability.SpellAbility sa = forge.game.ability.AbilityFactory.getAbility(host, svar);
        sa.setActivatingPlayer(p);
        forge.game.ability.AbilityUtils.resolve(sa);
    }

    @Test
    public void aMeldedPairHasTheNameOfWhatItMeldedInto() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card gisela = ready("Gisela, the Broken Blade", p);
        ready("Bruna, the Fading Light", p);
        sit(game, p, new Script());
        frame(game);
        act(gisela, "Meld", p);
        round(game);
        final Card now = game.getCardState(gisela);
        AssertJUnit.assertEquals(state(game), ZoneType.Battlefield, zone(game, gisela));
        final String e = entity(last(), now);
        has(e, "\"n\":\"Brisela, Voice of Nightmares\"");
        has(e, "\"ty\":[\"Angel\",\"Creature\",\"Eldrazi\",\"Legendary\"],\"col\":[]");
    }

    @Test
    public void aFlippedCardHasItsOtherName() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card rat = ready("Nezumi Graverobber", p);
        final Card theirs = addCardToZone("Shock", oppOf(game), ZoneType.Graveyard);
        addCards("Swamp", 2, p);
        final Script script = new Script().play(rat);
        script.on("chooseTargetsFor", null, a -> has(a.opts, e(theirs)) ? picks(a, e(theirs)) : null);
        final String e = entity(play(game, p, script), rat);
        has(e, "\"n\":\"Nighteyes the Desecrator\"");
        has(e, "\"ty\":[\"Creature\",\"Legendary\",\"Rat\",\"Wizard\"],\"col\":[\"B\"]");
    }

    @Test
    public void anAdventureIsNamedOnTheStackAndTheCreatureAfterIt() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", oppOf(game));
        final Card faerie = addCardToZone("Brazen Borrower", p, ZoneType.Hand);
        addCards("Island", 2, p);
        final Script script = new Script().play(faerie);
        script.on("chooseTargetsFor", null, a -> has(a.opts, e(bear)) ? picks(a, e(bear)) : null);
        final String dec = play(game, p, script);
        has(event("SpellAbilityCast", faerie), "{\"e\":" + faerie.getId() + ",\"n\":\"Petty Theft\"");
        AssertJUnit.assertEquals(state(game), ZoneType.Exile, zone(game, faerie));
        has(entity(dec, faerie), "\"n\":\"Brazen Borrower\"");
    }

    // ------------------------------------------------------------------
    // links by rule

    @Test
    public void anImprintedCardIsLinked() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card scepter = addCardToZone("Isochron Scepter", p, ZoneType.Hand);
        final Card shock = addCardToZone("Shock", p, ZoneType.Hand);
        addCards("Island", 2, p);
        final Script script = new Script().play(scepter);
        script.on("confirm", null, a -> List.of(1));
        script.on("choose", null, a -> has(a.opts, e(shock)) ? picks(a, e(shock)) : null);
        play(game, p, script);
        resolve(game);
        round(game);
        AssertJUnit.assertEquals(state(game) + script.dump(), ZoneType.Exile, zone(game, shock));
        has(entity(last(), scepter), "\"link\":[{\"e\":" + shock.getId() + ",\"n\":\"Shock\"}]");
    }

    /** Clone Shell's card lies face down: all see that it is linked, and none but the seat may be told its name. */
    @Test
    public void aCardImprintedFaceDownIsLinkedWithoutItsName() {
        exchange("Craw Wurm", "Hill Giant", (game, name) -> {
            final Player p = seatOf(game);
            fillLibrary(p, 6);
            final Card found = addCardToZone(name, p, ZoneType.Library);
            p.getZone(ZoneType.Library).reorder(game.getCardState(found), 0);
            final Card shell = addCardToZone("Clone Shell", p, ZoneType.Hand);
            addCards("Island", 5, p);
            final Script script = new Script().play(shell);
            script.on("choose", null, a -> has(a.opts, e(found)) ? picks(a, e(found)) : null);
            play(game, p, script);
            resolve(game);
            round(game);
            final String dec = last();
            AssertJUnit.assertEquals(state(game) + script.dump(), ZoneType.Exile, zone(game, found));
            AssertJUnit.assertEquals("[{\"e\":" + found.getId() + "}]", field(entity(dec, shell), "link"));
            has(entity(dec, found), "\"vis\":[1]");
        });
    }

    @Test
    public void anEncodedCardIsLinkedToItsCreature() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", p);
        final Card strings = addCardToZone("Hidden Strings", p, ZoneType.Hand);
        addCards("Island", 2, p);
        final Script script = new Script().play(strings);
        script.on("chooseTargetsFor", null, a -> has(a.opts, e(bear)) ? picks(a, e(bear)) : null);
        script.on("confirmAction", null, a -> List.of(1));
        script.on("chooseSingleEntityForEffect", null, a -> has(a.opts, e(bear)) ? picks(a, e(bear)) : null);
        final String dec = play(game, p, script);
        AssertJUnit.assertEquals(state(game) + script.dump(), ZoneType.Exile, zone(game, strings));
        has(entity(dec, bear), "\"link\":[{\"e\":" + strings.getId() + ",\"n\":\"Hidden Strings\"}]");
        // the card it was asked about is the ability's own, which stands in the ask already
        String asked = null;
        for (final String l : records("dec")) {
            if (l.contains("\"cb\":\"confirmAction") && l.contains("Hidden Strings")) {
                asked = l;
            }
        }
        AssertJUnit.assertNotNull(asked);
    }

    @Test
    public void aHauntingCardAndItsCreatureAreLinked() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card giant = ready("Hill Giant", p);
        final Card killer = ready("Orzhov Euthanist", p);
        final Card murder = addCardToZone("Murder", p, ZoneType.Hand);
        addCards("Swamp", 3, p);
        final Script script = new Script().play(murder);
        script.on("chooseTargetsFor", null, a -> has(a.opts, e(killer)) ? picks(a, e(killer))
                : has(a.opts, e(giant)) ? picks(a, e(giant)) : null);
        play(game, p, script);
        resolve(game);
        round(game);
        AssertJUnit.assertEquals(state(game) + script.dump(), ZoneType.Exile, zone(game, killer));
        has(entity(last(), giant), "\"link\":[{\"e\":" + killer.getId() + ",\"n\":\"Orzhov Euthanist\"}]");
        has(entity(last(), killer), "\"link\":[{\"e\":" + giant.getId() + ",\"n\":\"Hill Giant\"}]");
    }

    @Test
    public void aPairIsLinkedBothWays() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", p);
        final Card paladin = addCardToZone("Silverblade Paladin", p, ZoneType.Hand);
        addCards("Plains", 3, p);
        final Script script = new Script().play(paladin);
        script.on("confirm", null, a -> List.of(1));
        script.on("choose", null, a -> has(a.opts, e(bear)) ? picks(a, e(bear)) : null);
        play(game, p, script);
        resolve(game);
        round(game);
        has(entity(last(), paladin), "\"link\":[{\"e\":" + bear.getId() + ",\"n\":\"Grizzly Bears\"}]");
        has(entity(last(), bear), "\"link\":[{\"e\":" + paladin.getId() + ",\"n\":\"Silverblade Paladin\"}]");
    }

    // ------------------------------------------------------------------
    // rooms and marks

    @Test
    public void aDungeonShowsTheRoomItsPlayerIsIn() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 3);
        final Card door = ready("Secret Door", p);
        addCards("Island", 5, p);
        final Script script = new Script().play(door);
        script.on("chooseSingleCardFace", null, a -> {
            final int at = find(a.opts, "Lost Mine of Phandelver");
            return at < 0 ? null : List.of(at);
        });
        final String dec = play(game, p, script);
        Card dungeon = null;
        for (final Card c : p.getCardsIn(ZoneType.Command)) {
            if (c.getType().isDungeon()) {
                dungeon = c;
            }
        }
        AssertJUnit.assertNotNull(state(game) + script.dump(), dungeon);
        final String e = entity(dec, dungeon);
        has(e, "\"n\":\"" + dungeon.getName() + "\"");
        has(e, "\"room\":\"" + dungeon.getCurrentRoom() + "\"");
        has(e, "\"n\":\"Lost Mine of Phandelver\"");
        has(e, "\"room\":\"Cave Entrance\"");
    }

    @Test
    public void theOtherMarksOfAPermanentAreShown() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", p);
        AssertJUnit.assertTrue(bear.setSuspected(true));
        final Card mount = ready("Autarch Mammoth", p);
        mount.setSaddled(true);
        final Card masks = addCard("Case of the Burning Masks", p);
        masks.setSolved(true);
        final Card stone = addCard("Sol Ring", p);
        stone.setHarnessed(true);
        final String dec = play(game, p, new Script());
        has(entity(dec, bear), "\"st\":[\"suspected\"]");
        has(entity(dec, mount), "\"st\":[\"saddled\"]");
        has(entity(dec, masks), "\"st\":[\"solved\"]");
        has(entity(dec, stone), "\"st\":[\"harnessed\"]");
    }

    @Test
    public void aForetoldCardIsMarkedAndNotNamedToTheOther() {
        exchange("Doomskar", "Behold the Multiverse", (game, name) -> {
            final Player p = seatOf(game);
            final Card c = addCardToZone(name, p, ZoneType.Hand);
            addCards("Island", 2, p);
            final Script script = new Script().play(c, "oretell");
            final String dec = play(game, p, script);
            AssertJUnit.assertEquals(state(game) + script.dump(), ZoneType.Exile, zone(game, c));
            final String e = entity(dec, c);
            has(e, "\"st\":[\"foretold\"]");
            has(e, "\"vis\":[1]");
        });
    }

    @Test
    public void aPlottedCardIsMarked() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card c = addCardToZone("Beastbond Outcaster", p, ZoneType.Hand);
        addCards("Forest", 2, p);
        final Script script = new Script().play(c, "lot");
        final String dec = play(game, p, script);
        AssertJUnit.assertEquals(state(game) + script.dump(), ZoneType.Exile, zone(game, c));
        has(entity(dec, c), "\"st\":[\"plotted\"]");
    }

    // ------------------------------------------------------------------
    // the limits and turns of a player, and the choices made as a permanent entered

    /** A seat's own fields in an observation. */
    private static String player(final String dec, final int seat) {
        final String all = field(dec, "players");
        int depth = 0;
        int at = 0;
        int from = -1;
        for (int i = 0; i < all.length(); i++) {
            final char ch = all.charAt(i);
            if (ch == '{' && depth++ == 0) {
                from = i;
            } else if (ch == '}' && --depth == 0 && at++ == seat) {
                return all.substring(from, i + 1);
            }
        }
        throw new AssertionError(all);
    }

    @Test
    public void aPlayersLimitsAreShownWhereTheyAreNotTheRulesOwn() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final int me = game.getRegisteredPlayers().indexOf(p);
        String dec = play(game, p, new Script());
        for (final String key : new String[] {"\"landmax\"", "\"handmax\"", "\"xturns\"", "\"xt\""}) {
            hasNot(dec, key);
        }
        addCard("Exploration", p);
        addCard("Reliquary Tower", p);
        addCard("Gnat Miser", p);           // each opponent's maximum hand size is reduced by one
        game.getAction().checkStateEffects(true);
        dec = V2Frame.snapshot(game);
        has(player(dec, me), "\"landmax\":2,\"handmax\":-1");
        hasNot(player(dec, 1 - me), "\"landmax\"");
        has(player(dec, 1 - me), "\"handmax\":6");
        addCard("Fastbond", p);
        game.getAction().checkStateEffects(true);
        has(player(V2Frame.snapshot(game), me), "\"landmax\":-1,\"handmax\":-1");
    }

    @Test
    public void theLandPlaysOfATurnCountThoseMade() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final int me = game.getRegisteredPlayers().indexOf(p);
        addCard("Exploration", p);
        final Card forest = addCardToZone("Forest", p, ZoneType.Hand);
        final String dec = play(game, p, new Script().play(forest));
        AssertJUnit.assertEquals(state(game), ZoneType.Battlefield, zone(game, forest));
        has(player(dec, me), "\"lands\":1,\"landmax\":2");
        // none at all is written, as is a hand of none
        p.addMaxLandPlays(-7L, -2);
        p.setMaxHandSize(0);
        has(player(V2Frame.snapshot(game), me), "\"lands\":1,\"landmax\":0,\"handmax\":0");
        // and the rules' own one and seven are not
        p.addMaxLandPlays(-7L, -1);
        p.setMaxHandSize(7);
        hasNot(player(V2Frame.snapshot(game), me), "max");
    }

    @Test
    public void anExtraTurnIsOwedAndThenIsThePresentOne() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final int me = game.getRegisteredPlayers().indexOf(p);
        fillLibrary(p, 5);
        fillLibrary(oppOf(game), 5);
        final Card warp = addCardToZone("Time Warp", p, ZoneType.Hand);
        addCards("Island", 5, p);
        final Script script = new Script().play(warp);
        script.on("chooseTargetsFor", null, a -> picks(a, "\"pi\":" + me));
        String dec = play(game, p, script);
        has(player(dec, me), "\"xturns\":1");
        hasNot(player(dec, 1 - me), "\"xturns\"");
        hasNot(field(dec, "glob"), "\"xt\"");
        // one owed to the other seat after it stands before it in the order, and both are owed
        game.getPhaseHandler().addExtraTurn(oppOf(game));
        dec = V2Frame.snapshot(game);
        has(player(dec, me), "\"xturns\":1");
        has(player(dec, 1 - me), "\"xturns\":1");
        playUntilNextTurn(game);
        dec = V2Frame.snapshot(game);
        has(field(dec, "glob"), "\"ap\":" + (1 - me) + ",\"xt\":1");
        hasNot(player(dec, 1 - me), "\"xturns\"");
        has(player(dec, me), "\"xturns\":1");
        playUntilNextTurn(game);
        dec = V2Frame.snapshot(game);
        has(field(dec, "glob"), "\"ap\":" + me + ",\"xt\":1");
        hasNot(dec, "\"xturns\"");
        playUntilNextTurn(game);
        hasNot(field(V2Frame.snapshot(game), "glob"), "\"xt\"");
    }

    @Test
    public void theModeChosenAsACardEnteredIsShown() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card siege = addCardToZone("Outpost Siege", p, ZoneType.Hand);
        addCards("Mountain", 4, p);
        final Card bear = ready("Grizzly Bears", p);
        final String dec = play(game, p, new Script().play(siege));
        AssertJUnit.assertEquals(state(game), ZoneType.Battlefield, zone(game, siege));
        final Card now = game.getCardState(siege);
        AssertJUnit.assertTrue(now.getChosenMode(), List.of("Khans", "Dragons").contains(now.getChosenMode()));
        has(entity(dec, siege), "\"cho\":{\"mode\":[\"" + now.getChosenMode() + "\"]}");
        hasNot(entity(dec, bear), "\"cho\"");
        // not of a card that lies face down, whose mode would say which it is
        now.turnFaceDown(true);
        hasNot(entity(V2Frame.snapshot(game), siege), "\"cho\"");
        now.turnFaceUp(null);
        has(entity(V2Frame.snapshot(game), siege), "\"mode\"");
        // nor one the script chooses in secret, which the engine keeps in the same place
        now.setSVar("Hidden", "DB$ GenericChoice | Choices$ A,B | SetChosenMode$ True | Secretly$ True");
        hasNot(entity(V2Frame.snapshot(game), siege), "\"mode\"");
    }

    @Test
    public void oddOrEvenIsShown() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card gollum = addCardToZone("Gollum, Riddle Master", p, ZoneType.Hand);
        addCards("Swamp", 2, p);
        play(game, p, new Script().play(gollum));
        final Card now = game.getCardState(gollum);
        AssertJUnit.assertNotNull(state(game), now.getChosenEvenOdd());
        now.setChosenEvenOdd(forge.game.EvenOdd.Odd);
        has(entity(V2Frame.snapshot(game), gollum), "\"cho\":{\"parity\":\"odd\"}");
        now.setChosenEvenOdd(forge.game.EvenOdd.Even);
        has(entity(V2Frame.snapshot(game), gollum), "\"cho\":{\"parity\":\"even\"}");
    }

    @Test
    public void aBattleNamesTheSeatThatProtectsIt() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card battle = addCardToZone("Invasion of Zendikar", p, ZoneType.Hand);
        addCards("Forest", 4, p);
        final String dec = play(game, p, new Script().play(battle));
        AssertJUnit.assertEquals(state(game), ZoneType.Battlefield, zone(game, battle));
        has(entity(dec, battle), "\"prot\":" + game.getRegisteredPlayers().indexOf(oppOf(game)));
    }

    @Test
    public void exertedAndDetainedCreaturesAreMarked() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 5);
        fillLibrary(oppOf(game), 5);
        final Card bear = ready("Grizzly Bears", oppOf(game));
        final Card giant = ready("Hill Giant", p);
        final Card arrester = addCardToZone("Azorius Arrester", p, ZoneType.Hand);
        addCards("Plains", 2, p);
        final Script script = new Script().play(arrester);
        script.on("chooseTargetsFor", null, a -> picks(a, e(bear)));
        play(game, p, script);
        resolve(game);              // the trigger of its entering
        AssertJUnit.assertTrue(state(game) + script.dump(), game.getCardState(bear).isDetained());
        String dec = V2Frame.snapshot(game);
        has(entity(dec, bear), "\"st\":[\"detained\"]");
        hasNot(entity(dec, giant), "\"st\"");
        giant.exert();
        has(entity(V2Frame.snapshot(game), giant), "\"st\":[\"exerted\"]");
        // still so in the other seat's turn, and over once its own untap step has passed it over
        playUntilNextTurn(game);
        has(entity(V2Frame.snapshot(game), giant), "\"st\":[\"exerted\"]");
        playUntilNextTurn(game);
        playUntilPhase(game, forge.game.phase.PhaseType.MAIN1);
        dec = V2Frame.snapshot(game);
        hasNot(dec, "\"exerted\"");
        hasNot(dec, "\"detained\"");
    }

    @Test
    public void anEffectIsLinkedToWhatItIsAbout() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", oppOf(game));
        ready("Hill Giant", oppOf(game));
        final Card dodge = addCardToZone("Artful Dodge", p, ZoneType.Hand);
        addCard("Island", p);
        final Script script = new Script().play(dodge);
        script.on("chooseTargetsFor", null, a -> picks(a, e(bear)));
        play(game, p, script);
        final Card effect = effect(p);
        has(entity(V2Frame.snapshot(game), effect), "\"link\":[{\"e\":" + bear.getId() + ",\"n\":\"Grizzly Bears\"}]");
        // a card it remembers that is in a hand now is not named by it
        game.getAction().moveToHand(bear, null);
        for (final Card c : p.getCardsIn(ZoneType.Command)) {
            hasNot(entity(V2Frame.snapshot(game), c), "\"link\"");
        }
    }

    private static Card effect(final Player p) {
        for (final Card c : p.getCardsIn(ZoneType.Command)) {
            if (c.isImmutable()) {
                return c;
            }
        }
        throw new AssertionError(state(p.getGame()));
    }

    @Test
    public void anEffectIsLinkedToThePlayerItIsAimedAt() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card spell = addCardToZone("Exhaustion", p, ZoneType.Hand);
        addCards("Island", 3, p);
        final Script script = new Script().play(spell);
        final String dec = play(game, p, script);
        has(entity(dec, effect(p)), "\"link\":[{\"pi\":0}]");
    }

    @Test
    public void aReplacementsCardIsShownToTheSeatThatIsAsked() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        ready("Opposition Agent", opp);
        fillLibrary(p, 5);
        final Card vents = addCardToZone("Steam Vents", p, ZoneType.Library);
        final Card tarn = addCard("Scalding Tarn", p);
        play(game, p, new Script().play(tarn));
        final List<Dec> l = decs("chooseSingleReplacementEffect", null);
        AssertJUnit.assertFalse(dumpDecs(), l.isEmpty());
        V2Frame.flush();
        String ask = "";
        for (final String r : records("dec")) {
            ask = r.contains("chooseSingleReplacementEffect") ? r : ask;
        }
        has(ask, "\"e\":" + vents.getId());
        final String c = entity(ask.substring(ask.indexOf(",\"obs\":")), vents);
        AssertJUnit.assertTrue(c, !c.contains("\"vis\"") || Pattern.compile("\"vis\":\\[(0,)?1\\]").matcher(c).find());
    }

    @Test
    public void whatAPlayerCastAndDrewThisTurnIsShown() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final int me = game.getRegisteredPlayers().indexOf(p);
        fillLibrary(p, 5);
        final Card c = addCardToZone("Divination", p, ZoneType.Hand);
        addCards("Island", 3, p);
        sit(game, p, new Script().play(c));
        frame(game);
        for (final String key : new String[] {"\"cast\"", "\"drawn\""}) {
            hasNot(field(V2Frame.snapshot(game), "players"), key);
        }
        round(game);
        resolve(game);
        final String dec = V2Frame.snapshot(game);
        has(player(dec, me), "\"cast\":1,\"drawn\":2");
        hasNot(player(dec, 1 - me), "\"cast\"");
        hasNot(player(dec, 1 - me), "\"drawn\"");
    }

    @Test
    public void aCopyAShieldAndAKickAreMarked() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", oppOf(game));
        final Card clone = addCardToZone("Clone", p, ZoneType.Hand);
        final Card bones = ready("Drudge Skeletons", p);
        final Card lancer = addCardToZone("Benalish Lancer", p, ZoneType.Hand);
        addCards("Island", 4, p);
        addCards("Plains", 6, p);
        addCards("Swamp", 2, p);
        final Script script = new Script().play(clone).play(lancer, "Kicker").play(bones).play(bones);
        script.on("confirm", null, a -> List.of(1));
        script.on("choose", null, a -> has(a.opts, e(bear)) ? picks(a, e(bear)) : null);
        play(game, p, script);
        for (int i = 0; i < 4; i++) {
            round(game);
            resolve(game);
        }
        final String dec = V2Frame.snapshot(game);
        AssertJUnit.assertEquals(state(game) + script.dump(), ZoneType.Battlefield, zone(game, lancer));
        has(entity(dec, clone), "\"cp\":1");
        hasNot(entity(dec, bear), "\"cp\"");
        has(entity(dec, bones), "\"shield\":2");
        hasNot(entity(dec, bear), "\"shield\"");
        has(entity(dec, lancer), "\"st\":[\"kicked\"]");
        // a card that lies face down does not say that it was kicked
        game.getCardState(lancer).turnFaceDown(true);
        hasNot(entity(V2Frame.snapshot(game), lancer), "\"st\"");
    }

    @Test
    public void anAbilityWhoseUsesAreSpentIsNamed() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card walla = ready("Basking Rootwalla", p);
        final Card other = ready("Basking Rootwalla", p);
        final Card ajani = addCard("Ajani Goldmane", p);
        ajani.setCounters(forge.game.card.CounterEnumType.LOYALTY, 4);
        final Card duelist = ready("Dusk Legion Duelist", p);
        final Card growth = addCardToZone("Battlegrowth", p, ZoneType.Hand);
        fillLibrary(p, 5);
        addCards("Forest", 3, p);
        final Script script = new Script().play(walla).play(ajani, "gain 2 life").play(growth);
        script.on("chooseTargetsFor", null, a -> has(a.opts, e(duelist)) ? picks(a, e(duelist)) : null);
        play(game, p, script);
        for (int i = 0; i < 4; i++) {
            round(game);
            resolve(game);
        }
        final String dec = V2Frame.snapshot(game);
        final String key = V2Opt.key(game, walla.getSpellAbilities().stream().filter(s -> s.isActivatedAbility())
                .findFirst().get());
        AssertJUnit.assertEquals("[\"" + key + "\"]", field(entity(dec, walla), "used"));
        hasNot(entity(dec, other), "\"used\"");
        AssertJUnit.assertEquals("three loyalty abilities: " + entity(dec, ajani), 3,
                field(entity(dec, ajani), "used").split(",").length);
        // the trigger's key is the one its ability had on the stack
        final String drew = field(entity(dec, duelist), "used").replaceAll("[\\[\\]\"]", "");
        boolean cast = false;
        for (final String l : records("ev")) {
            cast |= l.contains("\"kind\":\"SpellAbilityCast\"") && l.contains(drew);
        }
        AssertJUnit.assertTrue(drew + " was put on the stack", cast);
        game.getCardState(walla).turnFaceDown(true);
        hasNot(entity(V2Frame.snapshot(game), walla), "\"used\"");
        playUntilNextTurn(game);
        hasNot(V2Frame.snapshot(game), "\"used\"");
    }

    @Test
    public void whatBindsAPermanentAndIsNoKeywordIsShown() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = ready("Grizzly Bears", oppOf(game));
        final Card giant = ready("Hill Giant", oppOf(game));
        final Card hook = addCardToZone("Kor Hookmaster", p, ZoneType.Hand);
        addCards("Plains", 3, p);
        final Script script = new Script().play(hook);
        script.on("chooseTargetsFor", null, a -> picks(a, e(bear)));
        play(game, p, script);
        resolve(game);
        final String dec = V2Frame.snapshot(game);
        has(entity(dec, bear), "\"kw\":[\"This card doesn't untap during your next untap step.\"]");
        hasNot(entity(dec, giant), "\"kw\"");
        giant.addHiddenExtrinsicKeywords(5L, 0, List.of("CARDNAME can't block."));
        has(entity(V2Frame.snapshot(game), giant), "\"ty\":[\"Creature\",\"Giant\"],\"col\":[\"R\"],"
                + "\"kw\":[\"CARDNAME can't block.\"]");
    }

    // ------------------------------------------------------------------
    // point 11: the other callbacks

    private String about(final String cb) {
        final List<Dec> l = decs(cb, null);
        AssertJUnit.assertFalse(cb + dumpDecs(), l.isEmpty());
        return field(l.get(l.size() - 1).line, "about");
    }

    @Test
    public void anAskNamesTheObjectsAndPlayersItsCallbackWasGiven() {
        for (final boolean recorded : new boolean[] {false, true}) {
            seed();
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final Player opp = oppOf(game);
            final Card bear = ready("Grizzly Bears", opp);
            final Card wurm = addCardToZone("Craw Wurm", opp, ZoneType.Hand);
            final Card giant = addCardToZone("Hill Giant", opp, ZoneType.Hand);
            final Card ring = addCard("Sol Ring", p);
            addCards("Island", 3, p);
            final forge.game.player.PlayerController c;
            if (recorded) {
                c = new V2Recorder(game, p, p.getLobbyPlayer());
                p.dangerouslySetController(c);
            } else {
                c = sit(game, p, new Script());
            }
            frame(game);
            final forge.game.spellability.SpellAbility sa = ring.getSpellAbilities().get(0);
            sa.setActivatingPlayer(p);
            final String theBear = "[{\"e\":" + bear.getId() + ",\"n\":\"Grizzly Bears\"}]";
            c.confirmAction(sa, null, "?", List.of(), bear, null);
            AssertJUnit.assertEquals(theBear, about("confirmAction"));
            c.chooseKeywordForPump(List.of("Flying", "Trample"), sa, "?", bear);
            AssertJUnit.assertEquals(theBear, about("chooseKeywordForPump"));
            c.chooseNumber(sa, "?", List.of(1, 2), opp);
            AssertJUnit.assertEquals("[{\"pi\":0}]", about("chooseNumber"));
            c.chooseSingleEntityForEffect(new forge.game.card.CardCollection(List.of(ring, bear)), null, sa, "?", false,
                    opp, null);
            AssertJUnit.assertEquals("[{\"pi\":0}]", about("chooseSingleEntityForEffect"));
            c.chooseCardsToDiscardFrom(opp, sa, new forge.game.card.CardCollection(List.of(wurm, giant)), 1, 1);
            AssertJUnit.assertEquals("[{\"pi\":0}]", about("chooseCardsToDiscardFrom"));
            c.payCostToPreventEffect(new forge.game.cost.Cost("1", true), sa, false,
                    new forge.game.player.PlayerCollection(List.of(p, opp)));
            AssertJUnit.assertEquals("[{\"pi\":1},{\"pi\":0}]", about("payCostToPreventEffect"));
            closeFrame();
        }
    }

    /** A creature that entered among cards shuffled face down and has since been turned up is public again: its own
     *  ability's resolution names it (the second review, finding 3). */
    @Test
    public void aManifestTurnedUpIsNamedAsItsAbilityResolves() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        fillLibrary(p, 5);
        fillLibrary(oppOf(game), 5);
        final Card tim = addCardToZone("Prodigal Sorcerer", p, ZoneType.Graveyard);
        addCardToZone("Hill Giant", p, ZoneType.Graveyard);
        final Card c = addCardToZone("Ghastly Conscription", p, ZoneType.Hand);
        addCards("Swamp", 7, p);
        final Script s = new Script().play(c);
        s.on("chooseTargetsFor", null, a -> has(a.opts, "\"pi\":1") ? picks(a, "\"pi\":1") : List.of(0));
        sit(game, p, s);
        frame(game);
        round(game);
        resolve(game);
        final Card now = game.getCardState(tim);
        AssertJUnit.assertTrue(state(game), now.isInPlay() && now.isFaceDown());
        V2Frame.snapshot(game);
        now.turnFaceUp(null);
        now.setSickness(false);
        s.play(now);
        round(game);
        AssertJUnit.assertEquals(state(game) + s.dump(), 1, game.getStack().size());
        resolve(game);
        V2Frame.flush();
        String last = null;
        for (final String l : lines) {
            last = l.contains("\"kind\":\"SpellResolved\"") ? l : last;
        }
        AssertJUnit.assertTrue(last, last != null && last.contains("Prodigal Sorcerer") && !last.contains("\"see\":[]"));
    }

    /** A card merged with a permanent is a public part of it: it is shown with what it is a part of, it is none of its
     *  owner's cards that are not placed, and as the permanent dies its owner is asked about cards it is shown. */
    @Test
    public void aMergedCardIsShown() {
        for (final boolean top : new boolean[] {true, false}) {
            seed();
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            fillLibrary(p, 5);
            fillLibrary(oppOf(game), 5);
            final Card goat = ready("Hill Giant", p);
            final Card cat = addCardToZone("Sawtusk Demolisher", p, ZoneType.Hand);
            addCards("Forest", 6, p);
            final Script script = new Script().play(cat, "Mutate");
            script.on("chooseTargetsFor", null, a -> has(a.opts, e(goat)) ? picks(a, e(goat)) : null);
            script.on("chooseSingleEntityForEffect", null, a -> picks(a, e(top ? cat : goat)));
            play(game, p, script);
            resolve(game);
            round(game);
            final String dec = last();
            AssertJUnit.assertEquals(state(game) + script.dump(), 1, p.getCardsIn(ZoneType.Merged).size());
            has(entity(dec, cat), "\"n\":\"Sawtusk Demolisher\",\"z\":\"merged\",\"c\":1");
            has(entity(dec, cat), "\"att\":" + goat.getId());
            AssertJUnit.assertFalse(entity(dec, cat), entity(dec, cat).contains("\"sg\""));
            game.getAction().destroy(game.getCardState(goat), null, true, forge.game.ability.AbilityKey.newMap());
            for (final String d : records("dec")) {
                if (d.contains("orderMoveToZoneList") && d.contains("\"obs\"")) {
                    has(d, "\"id\":{\"e\":" + cat.getId() + "}");
                    has(entity(d, cat), "\"z\":\"merged\"");
                }
            }
            final String after = entity(V2Frame.snapshot(game), cat);
            has(after, "\"z\":\"graveyard\"");
            AssertJUnit.assertFalse(after, after.contains("\"sg\""));
            closeFrame();
        }
    }

    /** What a card's back reads of the cards its front exiled is a link, also once the back is a copy of one. */
    @Test
    public void theCardsTheOtherFaceReadsAreLinked() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bear = addCardToZone("Grizzly Bears", p, ZoneType.Graveyard);
        final Card ludevic = ready("Ludevic, Necrogenius", p);
        addCards("Island", 3, p);
        addCards("Swamp", 2, p);
        final Script script = new Script().play(ludevic);
        script.on("announceRequirements", null, a -> List.of(1));
        play(game, p, script);
        final String link = "\"link\":[{\"e\":" + bear.getId();
        resolve(game);
        round(game);
        AssertJUnit.assertTrue(state(game), game.getCardState(ludevic).getName().startsWith("Olag"));
        has(entity(V2Frame.snapshot(game), ludevic), link);
    }
}
