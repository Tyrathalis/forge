package forge.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import forge.gamemodes.rogue.RogueDeck;
import forge.gamemodes.rogue.RogueIO;
import forge.gamemodes.rogue.RogueMetaProgress;
import forge.gamemodes.rogue.RoguePlanebound;
import forge.gamemodes.rogue.RogueRun;
import forge.gamemodes.rogue.RogueStats;
import forge.gamemodes.rogue.effect.AetherEffect;
import forge.gamemodes.rogue.effect.ChestEffect;
import forge.gamemodes.rogue.flow.RogueDecisions.Pick;
import forge.gamemodes.rogue.path.NodeChest;
import forge.gamemodes.rogue.path.NodePlanebound;
import forge.gamemodes.rogue.path.RoguePathNode;
import forge.gui.GuiBase;
import forge.item.PaperCard;
import forge.localinstance.properties.ForgePreferences;
import forge.localinstance.skin.FSkinProp;
import forge.model.FModel;
import forge.web.WebSession.InCampaign;
import forge.web.campaign.CampaignSession;
import forge.web.campaign.rogue.RogueGame;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import java.util.stream.Collectors;

/**
 * Tests how Rogue's game runs the flow one job at a time and publishes its pages. The flow's questions are answered from a script.
 * The game's jobs wait in a queue until the test runs them, so what happens while a job is pending is decided by the test, not by timing.
 */
@Test(singleThreaded = true)
public class RogueGameTest extends WebHubTest {
    private static final Pick<ChestEffect> LOOT = new Pick<>(false, ChestEffect.BANNER_OF_CHAMPIONS);

    private final Queue<Runnable> jobs = new ConcurrentLinkedQueue<>();
    private ScriptedDecisions decisions;
    private RogueGame game;
    private WebSession session;
    private CampaignSession campaigns;

    @Override
    void afterDisconnecting() {
        jobs.clear();
        RogueFixture.clean();
    }

    /** Rogue's progress announces through Forge's own GUI, so the sessions run on it. */
    @Override
    WebGuiBase gui() {
        return (WebGuiBase) GuiBase.getInterface();
    }

    @BeforeMethod
    public void freshScript() {
        RogueFixture.clean();
        ForgePreferences.DEV_MODE = false;
        decisions = new ScriptedDecisions();
    }

    /** Runs the game's queued jobs on this thread, in order, including any a job queues. */
    private void runJobs() {
        for (Runnable job = jobs.poll(); job != null; job = jobs.poll()) {
            job.run();
        }
    }

    /** Waits for the commands the campaign thread holds, which may queue jobs. Its work runs in order, so a job queued behind it runs last. */
    private void campaignThreadDone() {
        final CountDownLatch done = new CountDownLatch(1);
        campaigns.run(done::countDown);
        try {
            Assert.assertTrue(done.await(60, TimeUnit.SECONDS), "the campaign thread never reached the end of its work");
        } catch (final InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Handles every command sent so far and runs every job they queue, until neither thread has work left. */
    private void settle() {
        campaignThreadDone();
        while (!jobs.isEmpty()) {
            runJobs();
            campaignThreadDone();
        }
    }

    /** Connects the host with a new game in its table of modes, in place of the server's own, and opens it. */
    private TestBrowser open(final boolean run) {
        game = new RogueGame(g -> decisions, jobs::add);
        runJobs();
        final TestBrowser host = connect("host");
        sessions.onMessage(host, TestBrowser.action("claimHost"));
        sessions.onMessage(host, message("setName", "name", "Host"));
        session = sessions.host;
        campaigns = session.addCampaign(RogueGame.MODE, game);
        send(host, message("campaignOpen", "mode", RogueGame.MODE));
        if (run) {
            settle();
            send(host, message("campaignLoad", "name", RogueGame.RUN));
        }
        settle();
        final JsonObject hello = host.last("hello");
        Assert.assertEquals(str(hello, "campaign"), RogueGame.MODE, "Rogue did not open");
        Assert.assertEquals(str(hello, "campaignSave"), run ? RogueGame.RUN : null, "Rogue opened the wrong save");
        Assert.assertNotNull(host.last(run ? "rogueMap" : "rogueHome"), "the pages were not sent");
        return host;
    }

    private TestBrowser openRun(final Class<? extends RoguePathNode> at) {
        RogueFixture.run(at);
        return open(true);
    }

    private static long snapshot(final TestBrowser host) {
        return host.last("rogueHome").get("snapshot").getAsLong();
    }

    private static RogueRun saved() {
        return RogueIO.loadMostRecentContinuableRun().orElseThrow(AssertionError::new);
    }

    private long asked(final String question) {
        return decisions.asked.stream().filter(question::equals).count();
    }

    /** The runs page opens with a first story in a new profile. */
    private void betweenRuns() {
        decisions.then("chooseBoon", new Pick<>(false, null));
    }

    private void begin(final TestBrowser host, final String deck) {
        final JsonObject begin = message("rogueBegin", "snapshot", snapshot(host), "deck", deck, "custom", false, "descension", 0);
        begin.add("modifications", new JsonArray());
        sessions.onMessage(host, begin);
        settle();
    }

    /** Opens the chest with what runs, while the step that asks is still going, then takes the chest's loot. */
    private static Function<Object[], Object> loot(final Runnable during) {
        return args -> {
            during.run();
            return LOOT;
        };
    }

    // Fails if a run changes the deck the commanders were read from, so the next run with that commander lacks the cards the first one took
    @Test
    public void eachRunStartsWithAFullRewardPool() {
        betweenRuns();
        final TestBrowser host = open(false);
        final String deck = host.last("rogueRoster").getAsJsonArray("commanders").get(0).getAsJsonObject().get("deck").getAsString();
        final List<RogueRun> runs = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            decisions.then("runStarted", args -> runs.add((RogueRun) args[0]));
        }
        begin(host, deck);
        final RogueDeck first = runs.get(0).getSelectedRogueDeck();
        final int full = first.getRewardPoolCards().size();
        Assert.assertTrue(game.submit(snapshot(host), -1, () -> first.removeFromCardPools(List.of(first.getRewardPoolCards().get(0)))));
        settle();
        decisions.then("confirmReplaceRun", true);
        begin(host, deck);
        Assert.assertEquals(runs.get(1).getSelectedRogueDeck().getRewardPoolCards().size(), full);
    }

    // Fails if a double click on Enter runs the node twice, or the second Enter is queued behind the first
    @Test
    public void aSecondEnterWhileBusyIsRefused() {
        decisions.then("chooseChest", LOOT).then("chooseChest", LOOT);
        final TestBrowser host = openRun(NodeChest.class);
        final JsonObject enter = message("rogueEnter", "snapshot", snapshot(host), "node", 9);
        sessions.onMessage(host, enter);
        sessions.onMessage(host, enter);
        campaignThreadDone();
        Assert.assertEquals(jobs.size(), 1, "the second Enter was queued behind the first");
        settle();
        Assert.assertEquals(asked("chooseChest"), 1, "the second Enter opened the chest again");
        Assert.assertTrue(saved().getPath().getNode(9).isCompleted());
    }

    // Fails if a command made from a page the player no longer sees runs against the newer state
    @Test
    public void aCommandFromAnOldSnapshotIsRefused() {
        final RogueRun run = RogueFixture.run(NodePlanebound.class);
        final RogueMetaProgress progress = RogueMetaProgress.getInstance();
        progress.setAetherUpgradeLevel(3);
        progress.setTotalEchoes(100);
        Assert.assertTrue(progress.upgradeAetherEffect(AetherEffect.PLANEBENDER));
        progress.activateAetherEffect(AetherEffect.PLANEBENDER);
        progress.save();
        run.snapshotAetherEffects(progress);
        RogueIO.saveRun(run);
        final RoguePlanebound before = ((NodePlanebound) run.getCurrentNode()).getRoguePlanebound();
        final TestBrowser host = open(true);

        final long old = snapshot(host);
        sessions.onMessage(host, message("rogueSelect", "snapshot", old, "node", 5));
        settle();
        final long now = snapshot(host);
        Assert.assertTrue(now > old, "the selection published no pages");
        sessions.onMessage(host, message("rogueReroll", "snapshot", old, "node", 5));
        settle();
        Assert.assertEquals(((NodePlanebound) saved().getCurrentNode()).getRoguePlanebound(), before, "a reroll from the old page ran");
        Assert.assertEquals(snapshot(host), now);

        sessions.onMessage(host, message("rogueReroll", "snapshot", now, "node", 5));
        settle();
        Assert.assertNotEquals(((NodePlanebound) saved().getCurrentNode()).getRoguePlanebound(), before, "a reroll from the current page was refused");
    }

    // Fails if Back leaves a run while a job is part-way through it
    @Test
    public void backIsRefusedWhileAJobRuns() {
        betweenRuns();
        final TestBrowser host = openRun(NodeChest.class);
        Assert.assertTrue(game.submit(snapshot(host), -1, () -> { }));
        send(host, TestBrowser.action("campaignLeave"));
        campaignThreadDone();
        Assert.assertEquals(session.stage(), new InCampaign(RogueGame.MODE, RogueGame.RUN));

        settle();
        send(host, TestBrowser.action("campaignLeave"));
        settle();
        Assert.assertNull(str(host.last("hello"), "campaignSave"), "Back was refused once the job had ended");
    }

    // Fails if a step that fails keeps its half-done run, or leaves the game refusing every command
    @Test
    public void anErrorInAJobLoadsTheLastSave() {
        decisions.then("chooseChest", args -> {
            ((RogueRun) args[1]).setCurrentGold(99);
            throw new AssertionError("a scripted failure");
        }).then("chooseChest", LOOT);
        final TestBrowser host = openRun(NodeChest.class);
        final long before = snapshot(host);
        sessions.onMessage(host, message("rogueEnter", "snapshot", before, "node", 9));
        settle();
        Assert.assertTrue(host.all("error").stream().anyMatch(e -> str(e, "message").contains("a scripted failure")), "the failure was not shown");
        final JsonObject home = host.last("rogueHome");
        Assert.assertTrue(home.get("snapshot").getAsLong() > before, "no pages followed the failure");
        // The fixture's run has 8 gold
        Assert.assertEquals(home.getAsJsonObject("run").get("gold").getAsInt(), 8);

        sessions.onMessage(host, message("rogueEnter", "snapshot", snapshot(host), "node", 9));
        settle();
        Assert.assertEquals(asked("chooseChest"), 2, "the next command was refused");
        Assert.assertTrue(saved().getPath().getNode(9).isCompleted());
    }

    // Fails if opening Rogue while a step runs replaces the progress the step is changing, or opening when idle does not read it again
    @Test
    public void openingReadsProgressOnlyWhileIdle() {
        final List<Integer> echoesWhileBusy = new ArrayList<>();
        final RogueMetaProgress[] inMemory = new RogueMetaProgress[1];
        decisions.then("chooseChest", loot(() -> {
            inMemory[0] = RogueMetaProgress.getInstance();
            final int echoes = inMemory[0].getTotalEchoes();
            inMemory[0].setTotalEchoes(echoes + 77);
            inMemory[0].save();
            inMemory[0].setTotalEchoes(echoes);
            game.opening(RogueGame.RUN, () -> echoesWhileBusy.add(RogueMetaProgress.getInstance().getTotalEchoes() - echoes));
            Assert.assertSame(RogueMetaProgress.getInstance(), inMemory[0], "opening during the step read the progress again");
        }));
        final TestBrowser host = openRun(NodeChest.class);
        sessions.onMessage(host, message("rogueEnter", "snapshot", snapshot(host), "node", 9));
        settle();
        Assert.assertEquals(echoesWhileBusy, List.of(0), "opening during the step did not go ahead with the progress in memory");

        // Completing the chest saved the progress over the change
        final int echoes = RogueMetaProgress.getInstance().getTotalEchoes();
        RogueMetaProgress.getInstance().setTotalEchoes(echoes + 77);
        RogueMetaProgress.getInstance().save();
        RogueMetaProgress.getInstance().setTotalEchoes(echoes);
        final List<Integer> echoesWhileIdle = new ArrayList<>();
        game.opening(RogueGame.RUN, () -> echoesWhileIdle.add(RogueMetaProgress.getInstance().getTotalEchoes()));
        runJobs();
        Assert.assertEquals(echoesWhileIdle, List.of(echoes + 77), "opening when idle did not read the progress again");
    }

    // Fails if the run's time keeps counting with nobody there, or a step that ends after the browser left starts it again
    @Test
    public void theTimerStopsWhenTheBrowserGoes() {
        final RogueRun[] inMemory = new RogueRun[1];
        final TestBrowser[] host = new TestBrowser[1];
        decisions.then("chooseChest", args -> {
            inMemory[0] = (RogueRun) args[1];
            Assert.assertTrue(inMemory[0].getRunTimer().isRunning(), "the timer did not run on the run's pages");
            sessions.disconnected(host[0]);
            Assert.assertFalse(inMemory[0].getRunTimer().isRunning(), "the timer ran on with nobody there");
            return LOOT;
        });
        host[0] = openRun(NodeChest.class);
        sessions.onMessage(host[0], message("rogueEnter", "snapshot", snapshot(host[0]), "node", 9));
        settle();
        Assert.assertNotNull(inMemory[0], "the chest was not opened");
        Assert.assertFalse(inMemory[0].getRunTimer().isRunning(), "the finished step started the timer");
    }

    private static List<String> announced(final TestBrowser host, final String field) {
        return host.all("rogueAnnounce").stream().map(a -> str(a, field)).collect(Collectors.toList());
    }

    // Fails if an unlock Forge announces while Rogue's flow runs never reaches the page, or arrives without its card
    @Test
    public void anUnlockIsAnnounced() {
        final TestBrowser host = openRun(NodeChest.class);
        final RogueRun run = saved();
        Assert.assertTrue(game.submit(snapshot(host), -1, () -> RogueMetaProgress.getInstance().updateStat(RogueStats.NONBASIC_LANDS, 15, run)));
        settle();
        final String muldrotha = FModel.getMagicDb().getCommonCards().getCard("Muldrotha, the Gravetide").getImageKey(false);
        Assert.assertEquals(announced(host, "image").stream().filter(muldrotha::equals).count(), 1, "Muldrotha's unlock was not announced once");
    }

    // Fails if an announcement the page has not shown is lost when the pages are sent again, as after a reload, or one it has shown comes back
    @Test
    public void anAnnouncementIsSentAgainUntilShown() {
        final TestBrowser host = openRun(NodeChest.class);
        Assert.assertTrue(game.submit(snapshot(host), -1, () -> GuiBase.getInterface().showImageDialog(null, "Rogue's own", "Rogue")));
        settle();
        Assert.assertEquals(announced(host, "title"), List.of("Rogue"), "the announcement did not arrive");
        final int id = host.last("rogueAnnounce").get("id").getAsInt();
        game.home();
        Assert.assertEquals(announced(host, "title"), List.of("Rogue", "Rogue"));
        sessions.onMessage(host, message("rogueAnnounced", "id", id));
        game.home();
        Assert.assertEquals(announced(host, "title"), List.of("Rogue", "Rogue"));
    }

    // Fails if another mode's trophy, announced while Rogue's flow is idle, is shown on Rogue's pages
    @Test
    public void anotherModesTrophyIsNotAnnounced() {
        final TestBrowser host = openRun(NodeChest.class);
        final PaperCard card = FModel.getMagicDb().getCommonCards().getCard("Lightning Helix");
        GuiBase.getInterface().showImageDialog(GuiBase.getInterface().createLayeredImage(card, FSkinProp.IMG_SPECIAL_TROPHY, "quest.png", 1f),
                "A Quest trophy", "Achievement Earned");
        Assert.assertTrue(game.submit(snapshot(host), -1, () -> GuiBase.getInterface().showImageDialog(null, "Rogue's own", "Rogue")));
        settle();
        Assert.assertEquals(announced(host, "title"), List.of("Rogue"));
    }
}
