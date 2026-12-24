package forge.ai.anvil;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import com.google.common.collect.Lists;

import forge.ai.AITest;
import forge.ai.LobbyPlayerAi;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.model.FModel;

/**
 * The v2 frame writer at interface version 5 (Anvil's docs/design/v2-interface.md, "Interface version 5"; the
 * shapes are anvil/v2/contract/store.schema.json). What is pinned is what the frame's records hold: the game
 * record's versions and its `asks`, a phased-out permanent in the observation, commander damage by owner and
 * place, a stack entry with no engine id and a target that is another entry, an option with no engine id, the
 * `rollback` mark of a heuristic seat's play the engine returned, and a stats event's cards in id order.
 */
public class V2FrameTest extends AITest {

    /** Every record of the frame as it is written. */
    private static final class Lines implements V2Frame.Tap {
        final List<String> lines = new ArrayList<>();

        @Override
        public void start(final String gameId) {
        }

        @Override
        public void wrote(final byte[] line) {
            lines.add(new String(line, StandardCharsets.UTF_8).trim());
        }

        @Override
        public void end() {
        }

        List<String> of(final String start) {
            final List<String> out = new ArrayList<>();
            for (final String l : lines) {
                if (l.startsWith(start)) {
                    out.add(l);
                }
            }
            return out;
        }
    }

    private File file;
    private Lines lines;

    private Lines open(final Game game) throws IOException {
        file = File.createTempFile("v2frame", ".zst");
        lines = new Lines();
        V2Frame.open(file.getPath());
        V2Frame.tap = lines;
        V2Frame.startGame(0, 1L, game, "test");
        return lines;
    }

    @AfterMethod
    public void close() {
        V2Frame.close();
        V2Frame.tap = null;
        System.clearProperty(V2Frame.PLAIN_TAPS_PROPERTY);
        if (file != null) {
            file.delete();
            new File(file.getPath().substring(0, file.getPath().length() - 4) + ".idx.jsonl").delete();
            file = null;
        }
    }

    @Test
    public void aNameHoldsNoEngineIdOfEitherForm() {
        final Game game = initAndCreateGame();
        // GameAction names a static effect after its ability's id, which counts every ability the process has
        // made: the same game launched after other games names it otherwise (the restart read, 12-20)
        Card eff = new Card(game.nextCardId(), game);
        eff.setName("Static Effect #5548");
        AssertJUnit.assertEquals("Static Effect", V2Know.nameOf(eff));
        eff.setName("Siphon Insight (177)'s Effect");
        AssertJUnit.assertEquals("Siphon Insight's Effect", V2Know.nameOf(eff));
        AssertJUnit.assertEquals("a name with no id is kept", "Static Effect of Thing",
                V2Know.ENGINE_ID.matcher("Static Effect of Thing").replaceAll(""));
        AssertJUnit.assertEquals("a # elsewhere is kept", "Card #3",
                V2Know.ENGINE_ID.matcher("Card #3").replaceAll(""));
    }

    @Test
    public void theGameRecordIsAtVersionSevenAndNamesTheTwoSettingsOfTheAsks() throws IOException {
        final Game game = initAndCreateGame();
        AssertJUnit.assertFalse("off unless the property is set", V2Frame.plainTaps());
        Lines l = open(game);
        String rec = l.lines.get(0);
        AssertJUnit.assertTrue(rec, rec.startsWith("{\"k\":\"game\",\"sv\":7,\"iv\":7,"));
        AssertJUnit.assertTrue(rec, rec.contains(",\"asks\":{\"plain_taps\":false,\"cost_order\":false}"));
        AssertJUnit.assertFalse(V2Frame.plainTaps());
        // the setting holds for the game it was read for
        System.setProperty(V2Frame.PLAIN_TAPS_PROPERTY, "true");
        AssertJUnit.assertFalse("a game's setting is the one its record names", V2Frame.plainTaps());
        close();

        System.setProperty(V2Frame.PLAIN_TAPS_PROPERTY, "true");
        AssertJUnit.assertTrue("with no frame open it is the property", V2Frame.plainTaps());
        l = open(game);
        rec = l.lines.get(0);
        AssertJUnit.assertTrue(rec, rec.contains(",\"asks\":{\"plain_taps\":true,\"cost_order\":false}"));
        AssertJUnit.assertTrue(V2Frame.plainTaps());
    }

    @Test
    public void aPhasedOutPermanentStaysInTheObservationWithItsFlagAndTheTrackerKeepsIt() throws IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final int other = game.getRegisteredPlayers().indexOf(game.getPlayers().get(0));
        final Card bear = addCard("Runeclaw Bear", p);
        addCard("Forest", p);
        open(game);
        final String ent = "{\"e\":" + bear.getId() + ",\"n\":\"Runeclaw Bear\",\"z\":\"battlefield\"";
        String obs = V2Frame.snapshot(game);
        AssertJUnit.assertTrue(obs, obs.contains(ent));
        AssertJUnit.assertFalse(obs, obs.contains("\"ph\":1"));

        bear.phase(false);
        AssertJUnit.assertTrue(bear.isPhasedOut());
        obs = V2Frame.snapshot(game);
        final int at = obs.indexOf(ent);
        AssertJUnit.assertTrue("it is still listed in its zone: " + obs, at >= 0);
        final String card = obs.substring(at, obs.indexOf('}', at) + 1);
        AssertJUnit.assertTrue(card, card.contains(",\"ph\":1"));
        AssertJUnit.assertEquals("and no other card is marked", 1, obs.split("\"ph\":1[,}]", -1).length - 1);
        AssertJUnit.assertTrue("a seat that knew it has not lost it", V2Frame.know(game).has(other, bear.getId()));
        AssertJUnit.assertFalse(obs, obs.contains("\"rest\":[{"));
        // the listing walks no phased-out permanent, and is not broken by one
        V2Opt.listingAll(game, p);

        bear.phase(false);
        obs = V2Frame.snapshot(game);
        AssertJUnit.assertTrue(obs, obs.contains(ent));
        AssertJUnit.assertFalse(obs, obs.contains("\"ph\":1"));
    }

    private Game commanderGame() {
        final List<RegisteredPlayer> players = Lists.newArrayList();
        for (final String[] cmd : new String[][] {{"Thrasios, Triton Hero", "Tymna the Weaver"}, {"Isamaru, Hound of Konda"}}) {
            final Deck deck = new Deck();
            for (final String name : cmd) {
                deck.getOrCreate(DeckSection.Commander).add(FModel.getMagicDb().getCommonCards().getCard(name));
            }
            players.add(RegisteredPlayer.forCommander(deck).setPlayer(new LobbyPlayerAi("p" + players.size(), null)));
        }
        final GameRules rules = new GameRules(GameType.Commander);
        final Game game = new Game(players, rules, new Match(rules, players, "Test"));
        game.setAge(GameStage.Play);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, game.getPlayers().get(1));
        game.getPhaseHandler().onStackResolved();
        return game;
    }

    @Test
    public void commanderDamageNamesTheCommanderByItsOwnerAndItsPlaceAndNoCard() throws IOException {
        final Game game = commanderGame();
        final Lines l = open(game);         // the frame begins before the engine makes the commanders' cards
        final List<Player> seats = game.getRegisteredPlayers();
        for (final Player p : seats) {
            p.initVariantsZones(p.getRegisteredPlayer());
        }
        final String rec = l.lines.get(0);
        final List<String> named = new ArrayList<>();
        seats.get(0).getRegisteredPlayer().getCommanders().forEach(pc -> named.add(pc.getName()));
        AssertJUnit.assertTrue(rec, rec.contains("\"cmd\":[\"" + named.get(0) + "\",\"" + named.get(1) + "\"]"));
        String obs = V2Frame.snapshot(game);
        AssertJUnit.assertFalse("a commander that has dealt none has no entry: " + obs, obs.contains("cdmg"));

        // seat 1 takes 5 from the second commander of seat 0's list, and seat 0 takes 3 from seat 1's
        Card second = null;
        for (final Card c : seats.get(0).getCommanders()) {
            if (c.getPaperCard().getName().equals(named.get(1))) {
                second = c;
            }
        }
        AssertJUnit.assertNotNull(second);
        seats.get(1).addCommanderDamage(second, 5);
        seats.get(0).addCommanderDamage(seats.get(1).getCommanders().get(0), 3);
        obs = V2Frame.snapshot(game);
        AssertJUnit.assertTrue(obs, obs.contains(",\"cdmg\":[{\"o\":1,\"k\":0,\"n\":3}]"));
        AssertJUnit.assertTrue(obs, obs.contains(",\"cdmg\":[{\"o\":0,\"k\":1,\"n\":5}]"));

        // wherever the commander goes, and whichever seat can see it there, the entry is the same
        game.getAction().moveToHand(second, null);
        game.getAction().moveToLibrary(seats.get(1).getCommanders().get(0), null);
        seats.get(1).addCommanderDamage(seats.get(0).getCommanders().get(0).getPaperCard().getName().equals(named.get(0))
                ? seats.get(0).getCommanders().get(0) : seats.get(0).getCommanders().get(1), 2);
        obs = V2Frame.snapshot(game);
        AssertJUnit.assertTrue(obs, obs.contains(",\"cdmg\":[{\"o\":1,\"k\":0,\"n\":3}]"));
        AssertJUnit.assertTrue("in the order of owner and place: " + obs,
                obs.contains(",\"cdmg\":[{\"o\":0,\"k\":0,\"n\":2},{\"o\":0,\"k\":1,\"n\":5}]"));
    }

    @Test
    public void aStackEntryHoldsNoEngineIdAndNamesATargetThatIsAnotherEntryByItsPlace() throws IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Player opp = game.getPlayers().get(0);
        addCards("Island", 4, p);
        addCards("Mountain", 2, opp);
        final Card bolt = addCardToZone("Lightning Bolt", opp, ZoneType.Hand);
        final Card shock = addCardToZone("Shock", opp, ZoneType.Hand);
        final Card counter = addCardToZone("Counterspell", p, ZoneType.Hand);
        open(game);

        final SpellAbility shockSa = shock.getFirstSpellAbility();
        shockSa.setActivatingPlayer(opp);
        shockSa.getTargets().add(p);
        game.getStack().add(shockSa);
        final SpellAbility boltSa = bolt.getFirstSpellAbility();
        boltSa.setActivatingPlayer(opp);
        boltSa.getTargets().add(p);
        game.getStack().add(boltSa);
        final SpellAbility counterSa = counter.getFirstSpellAbility();
        counterSa.setActivatingPlayer(p);
        counterSa.getTargets().add(shockSa);        // the entry at the bottom
        game.getStack().add(counterSa);
        AssertJUnit.assertEquals(3, game.getStack().size());

        final String obs = V2Frame.snapshot(game);
        final int at = obs.indexOf(",\"stack\":[");
        AssertJUnit.assertTrue(obs, at >= 0);
        final String stack = obs.substring(at, obs.indexOf(",\"rest\":", at));
        AssertJUnit.assertFalse("no engine id of an entry: " + stack, stack.contains("\"si\""));
        final int seat = game.getRegisteredPlayers().indexOf(p);
        // from the top: the counterspell, whose target is the entry at place 0 from the bottom, the Shock
        AssertJUnit.assertTrue(stack, stack.startsWith(",\"stack\":[{\"e\":" + counter.getId() + ",\"c\":" + seat + ","));
        AssertJUnit.assertTrue(stack, stack.contains(",\"tgt\":[{\"e\":" + shock.getId() + ",\"ns\":\"stack\",\"at\":0}]"));
        AssertJUnit.assertTrue(stack, stack.contains("{\"e\":" + bolt.getId() + ",\"c\":"));
        AssertJUnit.assertTrue(stack, stack.contains(",\"tgt\":[{\"pi\":" + seat + "}]"));
        AssertJUnit.assertTrue("the Shock is the last listed, the bottom of the stack: " + stack,
                stack.lastIndexOf("{\"e\":" + shock.getId() + ",\"c\":") > stack.indexOf("{\"e\":" + bolt.getId() + ",\"c\":"));
    }

    @Test
    public void anOptionHoldsNoEngineId() throws IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Mountain", 4, p);
        addCardToZone("Hill Giant", p, ZoneType.Hand);
        final Card rod = addCard("Rod of Ruin", p);
        open(game);
        final List<V2Opt.Built> opts = V2Opt.listing(game, p);
        AssertJUnit.assertFalse(opts.isEmpty());
        for (final V2Opt.Built b : opts) {
            final String o = b.json();
            AssertJUnit.assertFalse(o, o.contains("\"eng\""));
            AssertJUnit.assertTrue(o, o.startsWith("{\"id\":{\"ak\":\"") && o.contains(",\"lbl\":"));
        }
        // a static ability as an option: its identity and its label, and what a seat is given of it is the identity
        final Card anthem = addCard("Glorious Anthem", p);
        final String t = V2Opt.trait(game, anthem.getStaticAbilities().get(0), "static");
        AssertJUnit.assertFalse(t, t.contains("\"eng\""));
        AssertJUnit.assertTrue(t, t.matches("\\{\"id\":\\{\"ak\":\"[0-9a-f]{16}\",\"e\":" + anthem.getId() + "\\},\"lbl\":\".*\"\\}"));
        AssertJUnit.assertEquals(t.substring(0, t.indexOf(",\"lbl\"")), V2Opt.same(t));
        AssertJUnit.assertNotNull(rod);
    }

    /** O-169: a heuristic seat's play that the engine returns to its owner is closed by `rollback`, not `undo`:
     *  no undo of ours ran, and what the play showed stays shown. */
    @Test
    public void aHeuristicSeatsPlayThatFailedIsClosedByARollbackMark() throws IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Swamp", 2, p);
        final Card blade = addCardToZone("Doom Blade", p, ZoneType.Hand);
        final V2Recorder rec = new V2Recorder(game, p, p.getLobbyPlayer());
        p.dangerouslySetController(rec);
        final Lines l = open(game);
        final int seat = game.getRegisteredPlayers().indexOf(p);

        // no creature to aim at: the heuristic's play does not go on the stack
        final SpellAbility sa = blade.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        rec.playChosenSpellAbility(sa);
        AssertJUnit.assertEquals(0, game.getStack().size());
        AssertJUnit.assertEquals(ZoneType.Hand, game.getCardState(blade).getZone().getZoneType());

        final List<String> marks = l.of("{\"k\":\"mark\"");
        AssertJUnit.assertEquals(l.lines.toString(), 2, marks.size());
        AssertJUnit.assertTrue(marks.get(0), marks.get(0).startsWith("{\"k\":\"mark\",\"m\":\"replay_failed\",\"s\":0,"));
        marks.remove(0);
        AssertJUnit.assertEquals("{\"k\":\"mark\",\"m\":\"rollback\",\"s\":0,\"t\":" + game.getPhaseHandler().getTurn()
                + ",\"act\":1,\"att\":0,\"p\":" + seat + ",\"why\":\"not_played\"}", marks.get(0));
        final String ask = l.of("{\"k\":\"dec\"").get(0);
        AssertJUnit.assertTrue(ask, ask.contains(",\"act\":1,\"ai\":0,\"att\":0"));
        AssertJUnit.assertTrue("every ask names its call: " + ask, ask.contains(",\"call\":0,\"ci\":0"));
        AssertJUnit.assertFalse(ask, ask.contains("\"eng\""));

        // the model seat's undo keeps its own mark, and a play that stands its commit
        V2Frame.openAction(game, p, true);
        V2Frame.closeAction(game, false, "refused");
        V2Frame.openAction(game, p, true);
        V2Frame.closeAction(game, true, null);
        final List<String> all = l.of("{\"k\":\"mark\"");
        all.remove(0);
        AssertJUnit.assertTrue(all.get(1), all.get(1).startsWith("{\"k\":\"mark\",\"m\":\"undo\",")
                && all.get(1).endsWith(",\"att\":1,\"p\":" + seat + ",\"why\":\"refused\"}"));
        AssertJUnit.assertTrue(all.get(2), all.get(2).startsWith("{\"k\":\"mark\",\"m\":\"commit\",")
                && all.get(2).endsWith(",\"att\":2,\"p\":" + seat + "}"));
    }

    /** O-173: the engine fills a stats event's list of cards from a hash set; the frame writes it in id order. */
    @Test
    public void aStatsEventsCardsAreWrittenInTheOrderOfTheirIds() throws IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final List<Card> bears = addCards("Runeclaw Bear", 40, p);
        final Lines l = open(game);
        // a hash set's own order of these ids is not the ids' order: 17 comes before 1 in a table of 16
        final java.util.Set<Card> set = new java.util.HashSet<>(16);
        final int[] order = {17, 1, 33, 2, 18};
        final List<Integer> ids = new ArrayList<>();
        for (final int i : order) {
            set.add(bears.get(i));
            ids.add(bears.get(i).getId());
        }
        game.fireEvent(new forge.game.event.GameEventCardStatsChanged(set));
        V2Frame.flush();
        java.util.Collections.sort(ids);
        final StringBuilder want = new StringBuilder("\"f\":{\"cards\":[");
        for (int i = 0; i < ids.size(); i++) {
            want.append(i > 0 ? "," : "").append("{\"e\":").append(ids.get(i)).append(",\"n\":\"Runeclaw Bear\"}");
        }
        want.append("],\"transform\":false}}");
        final List<String> evs = l.of("{\"k\":\"ev\"");
        final String ev = evs.get(evs.size() - 1);
        AssertJUnit.assertTrue(ev, ev.contains("\"kind\":\"CardStatsChanged\""));
        AssertJUnit.assertTrue(ev + "\nwanted " + want, ev.endsWith(want.toString()));
    }
}
