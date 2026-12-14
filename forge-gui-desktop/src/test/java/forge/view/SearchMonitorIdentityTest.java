package forge.view;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;

import org.testng.Assert;
import org.testng.annotations.Test;

import com.github.luben.zstd.ZstdInputStream;
import com.google.common.collect.Lists;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import forge.ai.AITest;
import forge.ai.anvil.AnswerTape;
import forge.ai.anvil.AnvilBridge;
import forge.ai.anvil.AnvilLobbyPlayer;
import forge.ai.anvil.AnvilOptions;
import forge.ai.anvil.CastPlanAnswer;
import forge.ai.anvil.Obs;
import forge.ai.anvil.PlayerControllerAnvil;
import forge.ai.anvil.ReplayBridge;
import forge.ai.anvil.SearchDirective;
import forge.ai.anvil.TapeBridge;
import forge.deck.Deck;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameStage;
import forge.game.GameType;
import forge.game.Match;
import forge.game.card.Card;
import forge.game.event.GameEventPlayerPriority;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.player.RegisteredPlayer;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The lookahead search's option identity through the monitor itself:
 * AnvilRun.SearchMonitor.onPriority and its doSearch on a real board, every
 * copy made by GameCopier, determinized and played by its own main loop,
 * with a stub bridge in the model's place. What the row records for an
 * option is what each copy forced, and what the mainline then plays.
 */
public class SearchMonitorIdentityTest extends AITest {
    private static final String PLAY_LAND = "Play land";

    /** The model's place. A forced ask (one option, no pass) is answered
     *  with that option, and the host its dec record names is kept under
     *  the session's id; the mainline's natural ask is answered `natural`
     *  (0 = pass), a copy's with a pass; a leaf is valued by its copy's
     *  candidate index. */
    private static final class Stub implements AnvilBridge {
        String session = "";
        int natural = 0;
        long asks = 0;
        double[] valueOf = new double[0];
        final Map<String, Integer> forced = new LinkedHashMap<>();
        final List<String> valued = new ArrayList<>();

        @Override
        public int selectOne(String tag, List<String> optionLabels) {
            throw new UnsupportedOperationException(tag);
        }

        @Override
        public int[] selectK(String tag, int n, int k) {
            throw new UnsupportedOperationException(tag);
        }

        @Override
        public boolean bool(String tag) {
            throw new UnsupportedOperationException(tag);
        }

        @Override
        public int intInRange(String tag, int min, int max) {
            throw new UnsupportedOperationException(tag);
        }

        @Override
        public CastPlanAnswer priorityCastPlan(String tag, List<String> optionLabels, String observation,
                int attempt, boolean forbidDecline) {
            asks++;
            if (forbidDecline) {
                Assert.assertEquals(optionLabels.size(), 2, "a forced ask offers pass and one option");
                JsonArray opts = JsonParser.parseString(observation).getAsJsonObject().getAsJsonArray("opts");
                Assert.assertEquals(opts.size(), 1, "the forced ask's record holds the one option");
                Assert.assertNull(forced.put(session, opts.get(0).getAsJsonObject().get("e").getAsInt()),
                        "one forced ask per session: " + session);
                return new CastPlanAnswer(1, false, List.of(), false, 0);
            }
            return new CastPlanAnswer(session.indexOf('.') < 0 ? natural : 0, false, List.of(), false, 0);
        }

        @Override
        public double value(String tag, String observation) {
            asks++;
            Assert.assertEquals(tag, AnvilRun.TAG_VALUE);
            valued.add(session);
            // "g7.s0r1o2", or a deep copy's "g7.s0r1o2d": the candidate's index
            String o = session.substring(session.lastIndexOf('o') + 1).replaceAll("[^0-9]", "");
            return valueOf[Integer.parseInt(o)];
        }

        @Override
        public long asksSoFar() {
            return asks;
        }

        @Override
        public void gameStart(String gameId, long seed) {
            session = gameId;
        }
    }

    private static final class Board {
        Game game;
        Player p;
        Player opp;
        PlayerControllerAnvil ctrl;
        final Map<String, Card> cards = new LinkedHashMap<>();

        GameEventPlayerPriority priority() {
            return new GameEventPlayerPriority(PlayerView.get(p), PhaseType.MAIN1, PlayerView.get(p));
        }
    }

    /** A two-seat game whose second seat bridges priority through `bridge`
     *  on the game and, AnvilLobbyPlayer being its factory, on every copy;
     *  the first seat plays the heuristic. Main phase, the second seat's
     *  turn and priority. */
    private Board table(AnvilBridge bridge) {
        List<RegisteredPlayer> players = Lists.newArrayList();
        Deck d = new Deck();
        players.add(new RegisteredPlayer(d).setPlayer(new AnvilLobbyPlayer("opp", bridge, Set.of())));
        players.add(new RegisteredPlayer(d).setPlayer(
                new AnvilLobbyPlayer("seat", bridge, Set.of(PlayerControllerAnvil.TAG_PRIORITY))));
        GameRules rules = new GameRules(GameType.Constructed);
        Match match = new Match(rules, players, "Test");
        Board b = new Board();
        b.game = new Game(players, rules, match);
        b.opp = b.game.getPlayers().get(0);
        b.p = b.game.getPlayers().get(1);
        b.ctrl = (PlayerControllerAnvil) b.p.getController();
        Assert.assertTrue(b.ctrl.bridgesPriority());
        b.game.setAge(GameStage.Play);
        return b;
    }

    private void start(Board b) {
        b.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, b.p);
        b.game.getPhaseHandler().setPriority(b.p);
        b.game.getPhaseHandler().onStackResolved();
        b.game.getAction().checkStateEffects(true);
    }

    /** A Forest in play (its mana ability heads the scan), then Island,
     *  Mountain, Island in hand: three options that print "Play land", two
     *  of them on cards with one name. */
    private Board landBoard(AnvilBridge bridge) {
        Board b = table(bridge);
        b.cards.put("forest", addCard("Forest", b.p));
        b.cards.put("island1", addCardToZone("Island", b.p, ZoneType.Hand));
        b.cards.put("mountain", addCardToZone("Mountain", b.p, ZoneType.Hand));
        b.cards.put("island2", addCardToZone("Island", b.p, ZoneType.Hand));
        for (int i = 0; i < 6; i++) {
            addCardToZone("Runeclaw Bear", b.p, ZoneType.Library);
            addCardToZone(i % 2 == 0 ? "Swamp" : "Runeclaw Bear", b.opp, ZoneType.Library);
        }
        addCardToZone("Swamp", b.opp, ZoneType.Hand);
        start(b);
        return b;
    }

    private static AnvilRun.SearchMonitor monitor(Board b, long seed, AnvilBridge bridge, StringWriter rows,
            ScheduledExecutorService watchdogs, int rolls, double actBar) {
        return new AnvilRun.SearchMonitor(b.game, 7, seed, bridge, "Constructed", new PrintWriter(rows),
                watchdogs, 1.0, rolls, 0, false, 0, 1, actBar, 0.0, null, 0, "next", "next");
    }

    private static JsonObject onlyRow(StringWriter rows) {
        String[] lines = rows.toString().trim().split("\n");
        Assert.assertEquals(lines.length, 1, rows.toString());
        return JsonParser.parseString(lines[0]).getAsJsonObject();
    }

    private static List<String> strings(JsonArray a) {
        List<String> out = new ArrayList<>();
        for (JsonElement e : a) {
            out.add(e.isJsonNull() ? null : e.getAsString());
        }
        return out;
    }

    private static List<String> frameLines(File f) throws Exception {
        try (InputStream in = new ZstdInputStream(new FileInputStream(f))) {
            ByteArrayOutputStream bo = new ByteArrayOutputStream();
            byte[] buf = new byte[1 << 16];
            int n;
            while ((n = in.read(buf)) > 0) {
                bo.write(buf, 0, n);
            }
            List<String> out = new ArrayList<>();
            for (String line : bo.toString(StandardCharsets.UTF_8).split("\n")) {
                if (!line.isEmpty()) {
                    out.add(line);
                }
            }
            return out;
        }
    }

    /**
     * The searched window, recorded live and replayed. A mana ability heads
     * the scan, so a land's index in the scan (oi) is not its index among
     * the candidates less one; three options print "Play land". Each copy
     * must force the host its option's entry names, the natural pick must be
     * placed on its own host, and the mainline must play the host of the
     * option the rule samples. The verdict is taped as the game is played
     * (AnswerTape.recording, a TapeBridge around the stub, a store frame),
     * and the tape replays to the same card on a board built again.
     */
    @Test
    public void theSearchedWindowForcesRecordsAndReplaysTheIndexedHost() throws Exception {
        final long seed = 42L;
        Stub stub = new Stub();
        TapeBridge tape = new TapeBridge(stub);
        Board b = landBoard(tape);
        final Card[] host = { null, b.cards.get("island1"), b.cards.get("mountain"), b.cards.get("island2") };
        List<SpellAbility> scan = AnvilOptions.priorityOptions(b.game, b.p);
        Assert.assertEquals(scan.size(), 4, scan.toString());
        Assert.assertTrue(scan.get(0).isManaAbility(), "a mana ability heads the scan: " + scan);
        Assert.assertSame(scan.get(0).getHostCard(), b.cards.get("forest"));
        // the second Island is the best option; the natural pick is the first Island
        stub.valueOf = new double[] { 0.40, 0.45, 0.50, 0.90 };
        stub.natural = 2; // the natural ask's labels: pass, the mana ability, then the lands
        final int leaks0 = AnvilRun.SearchMonitor.LEAKS.get();

        File dir = Files.createTempDirectory("searchid").toFile();
        File store = new File(dir, "obs.jsonl.zst");
        StringWriter rows = new StringWriter();
        ScheduledExecutorService watchdogs = Executors.newSingleThreadScheduledExecutor();
        List<SpellAbility> played;
        final boolean recording0 = AnswerTape.recording;
        try {
            Obs.open(store.getPath());
            Obs.startGame(7, seed, b.game, "Constructed");
            AnswerTape.recording = true;
            tape.gameStart("g7", seed);
            AnvilRun.SearchMonitor mon = monitor(b, seed, tape, rows, watchdogs, 2, 0.05);
            mon.onPriority(b.priority());
            Assert.assertEquals(rows.toString(), "", "the row waits for the natural pick");
            // every copy forced the host its candidate was indexed on
            for (int r = 0; r < 2; r++) {
                for (int c = 1; c <= 3; c++) {
                    String wid = "g7.s0r" + r + "o" + c;
                    Assert.assertEquals(stub.forced.get(wid), Integer.valueOf(host[c].getId()), wid);
                    Assert.assertTrue(stub.valued.contains(wid), wid + " reached its leaf");
                }
                Assert.assertTrue(stub.valued.contains("g7.s0r" + r + "o0"), "the pass copy reached its leaf");
            }
            Assert.assertEquals(stub.forced.size(), 6, stub.forced.toString());
            Assert.assertEquals(stub.session, "g7", "the mainline's session is announced again");
            played = b.ctrl.chooseSpellAbilityToPlay();
            Obs.endGame("ok", 0, 1, 1, false);
        } finally {
            AnswerTape.recording = recording0;
            Obs.close();
            watchdogs.shutdownNow();
        }
        Assert.assertEquals(AnvilRun.SearchMonitor.LEAKS.get(), leaks0, "no copy reached back into the game");
        // the mainline played the sampled option's own card
        Assert.assertNotNull(played);
        Assert.assertSame(played.get(0).getHostCard(), host[3]);
        Assert.assertEquals(stub.forced.get("g7"), Integer.valueOf(host[3].getId()), "the mainline's forced ask");

        // ---- the row
        JsonObject row = onlyRow(rows);
        Assert.assertEquals(row.get("ev").getAsString(), "search");
        Assert.assertEquals(row.get("n_opts").getAsInt(), 4);
        Assert.assertEquals(row.get("mana_skipped").getAsInt(), 1);
        Assert.assertEquals(row.get("rolls").getAsInt(), 2);
        JsonArray opts = row.getAsJsonArray("opts");
        Assert.assertEquals(opts.size(), 4);
        JsonObject pass = opts.get(0).getAsJsonObject();
        Assert.assertEquals(pass.get("label").getAsString(), "pass");
        Assert.assertFalse(pass.has("e") || pass.has("ak") || pass.has("oi"), pass.toString());
        for (int c = 1; c <= 3; c++) {
            JsonObject o = opts.get(c).getAsJsonObject();
            Assert.assertEquals(o.get("o").getAsInt(), c);
            Assert.assertEquals(o.get("label").getAsString(), PLAY_LAND);
            Assert.assertEquals(o.get("e").getAsInt(), host[c].getId(), o.toString());
            Assert.assertEquals(o.get("oi").getAsInt(), c, "the scan index, past the mana ability: " + o);
            Assert.assertSame(scan.get(o.get("oi").getAsInt()).getHostCard(), host[c]);
            Assert.assertEquals(o.get("ak").getAsString(), SearchDirective.OptionId.of(scan)[c].ak);
            Assert.assertEquals(strings(o.getAsJsonArray("kind")), List.of("leaf", "leaf"), o.toString());
            Assert.assertEquals(o.getAsJsonArray("v").get(0).getAsDouble(), stub.valueOf[c], 1e-9);
            Assert.assertEquals(o.getAsJsonArray("v").get(1).getAsDouble(), stub.valueOf[c], 1e-9);
            Assert.assertFalse(o.has("vr") || o.has("vr_r"), o.toString());
        }
        Assert.assertEquals(opts.get(1).getAsJsonObject().get("ak"), opts.get(3).getAsJsonObject().get("ak"),
                "the two Islands are one ability on two hosts");
        Assert.assertEquals(row.get("nat").getAsString(), PLAY_LAND);
        Assert.assertEquals(row.get("nat_e").getAsInt(), host[1].getId());
        Assert.assertEquals(row.get("nat_k"), opts.get(1).getAsJsonObject().get("ak"));
        Assert.assertEquals(row.get("nat_o").getAsInt(), 1);
        Assert.assertFalse(row.has("nat_amb"));
        Assert.assertEquals(row.get("scan_mis").getAsInt(), 0, "the natural ask listed what the monitor scanned");
        Assert.assertEquals(row.get("by").getAsString(), "search");
        Assert.assertEquals(row.get("margin").getAsDouble(), 0.45, 1e-9);
        Assert.assertEquals(row.get("act_o").getAsInt(), 3);
        Assert.assertEquals(row.get("act").getAsString(), PLAY_LAND);
        Assert.assertEquals(row.get("act_e").getAsInt(), host[3].getId());
        Assert.assertEquals(row.get("act_k"), opts.get(3).getAsJsonObject().get("ak"));
        Assert.assertEquals(row.get("applied").getAsString(), "act");
        Assert.assertFalse(row.has("act_vr"));

        // ---- the tape, as the store holds it
        List<String> taped = new ArrayList<>();
        for (String line : frameLines(store)) {
            JsonObject rec = JsonParser.parseString(line).getAsJsonObject();
            if ("ans".equals(rec.get("k").getAsString())) {
                taped.add(rec.get("a").getAsString());
            }
        }
        Assert.assertEquals(taped.size(), 3, taped.toString());
        Assert.assertTrue(taped.get(0).startsWith("plan\t" + PlayerControllerAnvil.TAG_PRIORITY + "\t2\t"), taped.get(0));
        Assert.assertEquals(taped.get(1), "srch\t1\tact\t" + PLAY_LAND + "\t-\t\t" + host[3].getId() + ",0,"
                + opts.get(3).getAsJsonObject().get("ak").getAsString());
        Assert.assertTrue(taped.get(2).startsWith("plan\t" + PlayerControllerAnvil.TAG_PRIORITY + "\t1\t"), taped.get(2));

        // ---- the replay: the same board built again, the tape in the model's place
        File tsv = new File(dir, "tape.tsv");
        List<String> file = new ArrayList<>();
        file.add("G\t7\t" + seed + "\t" + PlayerControllerAnvil.TAG_PRIORITY);
        file.addAll(taped);
        Files.write(tsv.toPath(), file, StandardCharsets.UTF_8);
        ReplayBridge rb = new ReplayBridge(AnswerTape.read(tsv.getPath()));
        Board again = landBoard(rb);
        Assert.assertEquals(again.cards.get("island2").getId(), host[3].getId(), "a board built again has its ids");
        rb.gameStart("g7", seed);
        StringWriter rows2 = new StringWriter();
        ScheduledExecutorService watchdogs2 = Executors.newSingleThreadScheduledExecutor();
        try {
            // the replay's monitor plays no copy and leaves no record to complete
            monitor(again, seed, rb, rows2, watchdogs2, 2, 0.05).onPriority(again.priority());
            Assert.assertNull(SearchDirective.takePending(again.game));
            List<SpellAbility> replayed = again.ctrl.chooseSpellAbilityToPlay();
            Assert.assertNotNull(replayed);
            Assert.assertSame(replayed.get(0).getHostCard(), again.cards.get("island2"));
            Assert.assertEquals(rb.used(), 3);
            Assert.assertEquals(rows2.toString(), "");
        } finally {
            watchdogs2.shutdownNow();
        }
    }

    /**
     * A modal spell carrying the modes the heuristic chained onto it when it
     * evaluated the spell and did not cast it (Abzan Charm, CharmAi inside
     * canPlaySa). The row writes the option's key as the natural ask's dec
     * entry does (the spell as it stands), and beside it, as ak_u, the key
     * the copies resolve it by (the spell without the chain, as a copy built
     * from the card has it): every copy finds the Charm.
     */
    @Test
    public void aModalSpellsLeftoverModesKeepTheDecKeyOnTheRow() throws Exception {
        final long seed = 9L;
        Stub stub = new Stub();
        stub.valueOf = new double[16];
        java.util.Arrays.fill(stub.valueOf, 0.40);
        Board b = table(stub);
        Card charm = addCardToZone("Abzan Charm", b.p, ZoneType.Hand);
        for (String land : new String[] { "Plains", "Swamp", "Forest" }) {
            addCard(land, b.p);
        }
        addCard("Runeclaw Bear", b.p).setSickness(false);
        addCard("Hill Giant", b.opp);
        for (int i = 0; i < 6; i++) {
            addCardToZone("Runeclaw Bear", b.p, ZoneType.Library);
            addCardToZone("Runeclaw Bear", b.opp, ZoneType.Library);
        }
        start(b);
        SpellAbility sa = null;
        for (SpellAbility o : AnvilOptions.priorityOptions(b.game, b.p)) {
            if (o.getHostCard() == charm) {
                sa = o;
            }
        }
        Assert.assertNotNull(sa, "the Charm is offered");
        final SearchDirective.OptionId clean = SearchDirective.OptionId.ofPick(sa);
        b.ctrl.getAi().canPlaySa(sa); // an earlier evaluation, not followed by a cast
        Assert.assertNotNull(sa.getSubAbility(), "the heuristic left its modes chained on the spell");

        File dir = Files.createTempDirectory("searchcharm").toFile();
        File store = new File(dir, "obs.jsonl.zst");
        StringWriter rows = new StringWriter();
        ScheduledExecutorService watchdogs = Executors.newSingleThreadScheduledExecutor();
        try {
            Obs.open(store.getPath());
            Obs.startGame(7, seed, b.game, "Constructed");
            stub.gameStart("g7", seed);
            monitor(b, seed, stub, rows, watchdogs, 2, Double.NaN).onPriority(b.priority());
            Assert.assertNull(b.ctrl.chooseSpellAbilityToPlay(), "the natural pick (a pass) stands");
            Obs.endGame("ok", 0, 1, 1, false);
        } finally {
            Obs.close();
            watchdogs.shutdownNow();
        }
        // the natural ask's dec entry for the Charm
        String decAk = null;
        int decs = 0;
        for (String line : frameLines(store)) {
            JsonObject rec = JsonParser.parseString(line).getAsJsonObject();
            if (!"dec".equals(rec.get("k").getAsString()) || !rec.has("opts")) {
                continue;
            }
            for (JsonElement e : rec.getAsJsonArray("opts")) {
                JsonObject o = e.getAsJsonObject();
                if (o.get("e").getAsInt() == charm.getId()) {
                    Assert.assertTrue(decAk == null || decAk.equals(o.get("ak").getAsString()), line);
                    decAk = o.get("ak").getAsString();
                    decs++;
                }
            }
        }
        Assert.assertTrue(decs > 0, "the natural ask's dec lists the Charm");
        Assert.assertNotEquals(decAk, clean.ak, "the dec key carries the chained modes");

        JsonObject row = onlyRow(rows);
        Assert.assertEquals(row.get("scan_mis").getAsInt(), 0, row.toString());
        JsonObject opt = null;
        for (JsonElement e : row.getAsJsonArray("opts")) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("e") && o.get("e").getAsInt() == charm.getId()) {
                opt = o;
            }
        }
        Assert.assertNotNull(opt, row.toString());
        Assert.assertEquals(opt.get("ak").getAsString(), decAk, "the row's key is the dec's: " + opt);
        Assert.assertTrue(opt.has("ak_u"), opt.toString());
        Assert.assertEquals(opt.get("ak_u").getAsString(), clean.ak, "the key a copy resolves it by");
        // every copy found the Charm (whatever its realization did)
        Assert.assertFalse(opt.has("vr") && SearchDirective.OptionId.isIdentityVoid(opt.get("vr").getAsString()),
                opt.toString());
        Assert.assertFalse(opt.has("vr_r"), opt.toString());
        for (JsonElement e : row.getAsJsonArray("opts")) {
            JsonObject o = e.getAsJsonObject();
            if (o != opt) {
                Assert.assertFalse(o.has("ak_u"), "only the Charm carries a chain: " + o);
            }
        }
    }

    /** Courser of Kruphix in play (lands may be played from the top of the
     *  library), an Island in hand, and a four-card library of two Forests
     *  and two creatures with a Forest on top: the scan offers the Island
     *  and, under a label of its own, the top Forest. A determinized copy
     *  has that Forest on top one time in four, the other Forest (the same
     *  label on another host) one time in four, and no land there otherwise. */
    private Board topdeckBoard(AnvilBridge bridge) {
        Board b = table(bridge);
        b.cards.put("courser", addCard("Courser of Kruphix", b.p));
        b.cards.put("island", addCardToZone("Island", b.p, ZoneType.Hand));
        for (int i = 0; i < 2; i++) {
            addCardToZone("Runeclaw Bear", b.p, ZoneType.Library);
        }
        b.cards.put("other", addCardToZone("Forest", b.p, ZoneType.Library));
        Card top = addCardToZone("Forest", b.p, ZoneType.Library);
        b.p.getZone(ZoneType.Library).remove(top);
        b.p.getZone(ZoneType.Library).add(top, 0);
        b.cards.put("top", top);
        for (int i = 0; i < 6; i++) {
            addCardToZone(i % 2 == 0 ? "Swamp" : "Runeclaw Bear", b.opp, ZoneType.Library);
        }
        addCardToZone("Swamp", b.opp, ZoneType.Hand);
        start(b);
        return b;
    }

    /**
     * An option whose host is the library's top card resolves on the copies
     * where the reshuffle left that card on top and on no other. Where the
     * other Forest is on top, the label is offered on another host: the copy
     * is void (id_unresolved) and that Forest is never forced in its place.
     * Where no land is on top, the label is not offered: void (no_option).
     * Such a void depends on the roll, so the candidate's later rolls are
     * run where its first voided (no "skip"), each void carries its reason,
     * and no rescue copy is played for it.
     */
    @Test
    public void aHostOnTopOfTheLibraryIsTriedOnEveryRoll() {
        final int rolls = 4;
        final boolean rescue0 = AnvilRun.SearchMonitor.VOID_RESCUE;
        final boolean skip0 = AnvilRun.SearchMonitor.VOID_SKIP;
        ScheduledExecutorService watchdogs = Executors.newSingleThreadScheduledExecutor();
        boolean voidThenLeaf = false;
        int voids = 0, leaves = 0;
        Map<String, Integer> reasons = new LinkedHashMap<>();
        try {
            AnvilRun.SearchMonitor.VOID_RESCUE = true;
            AnvilRun.SearchMonitor.VOID_SKIP = true;
            for (long seed = 1; seed <= 12; seed++) {
                Stub stub = new Stub();
                stub.valueOf = new double[] { 0.40, 0.45, 0.50 };
                Board b = topdeckBoard(stub);
                Card island = b.cards.get("island"), top = b.cards.get("top");
                Assert.assertNotEquals(b.cards.get("other").getId(), top.getId());
                List<SpellAbility> scan = AnvilOptions.priorityOptions(b.game, b.p);
                Assert.assertEquals(scan.size(), 2, scan.toString());
                Assert.assertSame(scan.get(0).getHostCard(), island);
                Assert.assertSame(scan.get(1).getHostCard(), top);
                StringWriter rows = new StringWriter();
                stub.gameStart("g7", seed);
                // telemetry only: the natural pick (a pass) completes the row
                monitor(b, seed, stub, rows, watchdogs, rolls, Double.NaN).onPriority(b.priority());
                Assert.assertNull(b.ctrl.chooseSpellAbilityToPlay());
                JsonObject row = onlyRow(rows);
                Assert.assertEquals(row.get("scan_mis").getAsInt(), 0);
                JsonArray opts = row.getAsJsonArray("opts");
                Assert.assertEquals(opts.size(), 3);
                // the Island is in hand on every copy
                JsonObject inHand = opts.get(1).getAsJsonObject();
                Assert.assertEquals(inHand.get("e").getAsInt(), island.getId());
                Assert.assertFalse(strings(inHand.getAsJsonArray("kind")).contains("void"), inHand.toString());
                // the Forest is on top on some
                JsonObject onTop = opts.get(2).getAsJsonObject();
                Assert.assertEquals(onTop.get("e").getAsInt(), top.getId());
                Assert.assertEquals(onTop.get("oi").getAsInt(), 1);
                List<String> kinds = strings(onTop.getAsJsonArray("kind"));
                Assert.assertEquals(kinds.size(), rolls);
                Assert.assertFalse(kinds.contains("skip"), "seed " + seed + ": " + onTop);
                Assert.assertFalse(onTop.has("h"), "no rescue copy on an identity void: " + onTop);
                List<String> later = onTop.has("vr_r") ? strings(onTop.getAsJsonArray("vr_r")) : null;
                for (int r = 0; r < rolls; r++) {
                    String wid = "g7.s0r" + r + "o2";
                    // the Island's copy of this roll forced the Island, whatever the Forest's did
                    Assert.assertEquals(stub.forced.get("g7.s0r" + r + "o1"), Integer.valueOf(island.getId()));
                    if ("void".equals(kinds.get(r))) {
                        voids++;
                        Assert.assertFalse(stub.forced.containsKey(wid), "nothing was forced in its place: " + wid);
                        Assert.assertTrue(onTop.getAsJsonArray("v").get(r).isJsonNull());
                        String why;
                        if (r == 0) {
                            why = onTop.get("vr").getAsString();
                        } else {
                            Assert.assertNotNull(later, "a later roll's void carries its reason: " + onTop);
                            why = later.get(r);
                        }
                        Assert.assertTrue(SearchDirective.OptionId.isIdentityVoid(why), onTop.toString());
                        reasons.merge(why, 1, Integer::sum);
                    } else {
                        leaves++;
                        Assert.assertEquals(kinds.get(r), "leaf", onTop.toString());
                        Assert.assertEquals(stub.forced.get(wid), Integer.valueOf(top.getId()), wid);
                        Assert.assertEquals(onTop.getAsJsonArray("v").get(r).getAsDouble(), 0.50, 1e-9);
                        if (later != null) {
                            Assert.assertNull(later.get(r), onTop.toString());
                        }
                    }
                }
                if (!"void".equals(kinds.get(0))) {
                    Assert.assertFalse(onTop.has("vr"), onTop.toString());
                }
                voidThenLeaf |= "void".equals(kinds.get(0)) && kinds.contains("leaf");
            }
        } finally {
            AnvilRun.SearchMonitor.VOID_RESCUE = rescue0;
            AnvilRun.SearchMonitor.VOID_SKIP = skip0;
            watchdogs.shutdownNow();
        }
        Assert.assertTrue(voids > 0 && leaves > 0, "the Forest was on top on some copies and not on others: "
                + voids + " void, " + leaves + " leaf");
        Assert.assertTrue(voidThenLeaf, "a candidate void on its first roll was valued on a later one");
        Assert.assertTrue(reasons.containsKey("id_unresolved") && reasons.containsKey("no_option"),
                "both refusals were met and told apart: " + reasons);
        System.out.println("[SearchMonitorIdentityTest] top-of-library option over 12 seeds x " + rolls
                + " rolls: " + leaves + " leaf, void " + reasons);
    }
    /**
     * The deep round's copies force by the same identity and carry their
     * void reasons per roll. Its rolls share the first ply's
     * determinizations, so the top-of-library option is void on the same
     * rolls, for the same reasons, and is valued by the rolls that are left.
     */
    @Test
    public void theDeepRoundsCopiesCarryTheirVoidReasons() {
        final int rolls = 4;
        ScheduledExecutorService watchdogs = Executors.newSingleThreadScheduledExecutor();
        int mixed = 0;
        try {
            for (long seed = 1; seed <= 12; seed++) {
                Stub stub = new Stub();
                stub.valueOf = new double[] { 0.40, 0.45, 0.50 };
                Board b = topdeckBoard(stub);
                Card top = b.cards.get("top");
                StringWriter rows = new StringWriter();
                stub.gameStart("g7", seed);
                // the acting bar out of reach and the band open from 0: the
                // deep round runs on the two best options and the natural pick
                new AnvilRun.SearchMonitor(b.game, 7, seed, stub, "Constructed", new PrintWriter(rows), watchdogs,
                        1.0, rolls, 0, false, 0, 1, 0.9, 0.0, null, 0, "next", "next", null, 0L,
                        2, "eot", rolls, 0.0, 0.0, 0.9, Double.NaN, 0.0).onPriority(b.priority());
                Assert.assertNull(b.ctrl.chooseSpellAbilityToPlay(), "the natural pick (a pass) stands");
                JsonObject row = onlyRow(rows);
                JsonObject first = row.getAsJsonArray("opts").get(2).getAsJsonObject();
                List<String> kinds = strings(first.getAsJsonArray("kind"));
                JsonObject deep = row.getAsJsonObject("deep");
                Assert.assertEquals(deep.get("by").getAsString(), "band", row.toString());
                JsonObject copies = null;
                for (JsonElement e : deep.getAsJsonArray("copies")) {
                    if (e.getAsJsonObject().get("o").getAsInt() == 2) {
                        copies = e.getAsJsonObject();
                    }
                }
                if (!kinds.contains("leaf")) {
                    Assert.assertNull(copies, "an option no roll valued is not in the deep set: " + row);
                    continue;
                }
                Assert.assertNotNull(copies, row.toString());
                List<String> deepKinds = strings(copies.getAsJsonArray("kind"));
                List<String> why = copies.has("vr") ? strings(copies.getAsJsonArray("vr")) : null;
                List<String> firstWhy = first.has("vr_r") ? strings(first.getAsJsonArray("vr_r")) : null;
                for (int r = 0; r < rolls; r++) {
                    String wid = "g7.s0r" + r + "o2d";
                    Assert.assertEquals("void".equals(deepKinds.get(r)), "void".equals(kinds.get(r)),
                            "roll " + r + " is void on both plies or neither: " + row);
                    if ("void".equals(deepKinds.get(r))) {
                        Assert.assertNotNull(why, copies.toString());
                        String firstReason = r == 0 ? first.get("vr").getAsString() : firstWhy.get(r);
                        Assert.assertEquals(why.get(r), firstReason, copies.toString());
                        Assert.assertTrue(SearchDirective.OptionId.isIdentityVoid(why.get(r)));
                        Assert.assertFalse(stub.forced.containsKey(wid), wid);
                    } else {
                        Assert.assertEquals(stub.forced.get(wid), Integer.valueOf(top.getId()), wid);
                        if (why != null) {
                            Assert.assertNull(why.get(r), copies.toString());
                        }
                    }
                }
                if (deepKinds.contains("void")) {
                    mixed++;
                }
            }
        } finally {
            watchdogs.shutdownNow();
        }
        Assert.assertTrue(mixed > 0, "a deep set held the top-of-library option with a void roll");
    }
}
