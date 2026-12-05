package forge.web;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import com.google.gson.JsonObject;
import com.google.gson.JsonPrimitive;
import forge.gamemodes.rogue.RogueIO;
import forge.gamemodes.rogue.RogueRun;
import forge.gamemodes.rogue.path.RoguePathNode;
import forge.localinstance.properties.ForgePreferences;
import forge.web.campaign.CampaignSession;
import forge.web.campaign.rogue.RogueGame;
import org.testng.Assert;
import org.testng.annotations.BeforeMethod;

import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Opens the fixture's run in a Rogue game for a browser, and answers the flow's questions as a browser would. The game is the server's own kind,
 * with its jobs counted, so a test waits for the game to be idle or to ask, which lasts until the test acts, and never for a moment in between.
 */
abstract class RogueSessionTest extends WebHubTest {
    private static RogueGame game;
    final Set<Integer> handled = ConcurrentHashMap.newKeySet();
    /** The jobs of this test's game that have not ended. Each game has its own, so a job an earlier test left waiting is not counted. */
    private AtomicInteger jobs;
    private CampaignSession campaigns;
    RogueRun run;

    /**
     * The host's session outlives the test, so it is put back at the menu. Otherwise the next test's opening would leave the run's pages,
     * and Back from them saves the run in memory over the run that test saved.
     */
    @Override
    void afterDisconnecting() {
        final WebSession host = sessions.host;
        if (host != null && host.stage() instanceof WebSession.InCampaign c) {
            host.move(c, new WebSession.Menu());
        }
        RogueFixture.clean();
    }

    @BeforeMethod
    public void clean() {
        RogueFixture.clean();
        ForgePreferences.DEV_MODE = false;
        // Each game numbers its questions from the start, so the earlier game's answers are forgotten
        handled.clear();
        jobs = new AtomicInteger();
        game = RogueGame.answeredInTheBrowser(counted(jobs, WebGuiBase.worker("WebRogueTest")));
    }

    static RogueGame game() {
        return game;
    }

    /** Runs each job on worker, counted in running, and wakes the browsers' waits when it ends. */
    private Executor counted(final AtomicInteger running, final Executor worker) {
        return job -> {
            running.incrementAndGet();
            worker.execute(() -> {
                try {
                    job.run();
                } finally {
                    running.decrementAndGet();
                    browsers.forEach(TestBrowser::signal);
                }
            });
        };
    }

    /** Seats the browser as the host, with this test's game in its table of modes. */
    TestBrowser seat(final String id) throws InterruptedException {
        final TestBrowser browser = connect(id);
        sessions.onMessage(browser, TestBrowser.action("claimHost"));
        sessions.onMessage(browser, message("setName", "name", id));
        campaigns = sessions.host.addCampaign(RogueGame.MODE, game);
        idle(browser);
        return browser;
    }

    /** Waits for the commands the campaign thread holds, which may start jobs. Its work runs in order, so this ends after theirs. */
    void campaignThreadDone() throws InterruptedException {
        final CountDownLatch done = new CountDownLatch(1);
        campaigns.run(done::countDown);
        Assert.assertTrue(done.await(60, TimeUnit.SECONDS), "the campaign thread never reached the end of its work");
    }

    /** The newest question the browser was sent and nobody has answered, or null. */
    private JsonObject unanswered(final TestBrowser browser) {
        final JsonObject question = browser.last("rogueQuestion");
        return question != null && !handled.contains(question.get("id").getAsInt()) ? question : null;
    }

    /** Waits until no job runs or the job waits on a question, after the commands sent so far have started theirs. Either lasts until the test acts. */
    void idle(final TestBrowser browser) throws InterruptedException {
        campaignThreadDone();
        browser.await(() -> game.mayLeave(null), "the game's job never finished");
    }

    /** Opens the fixture's run at a node of the given type, with 3 removal credits and the gold given, with every question on the way answered. */
    TestBrowser atRun(final Class<? extends RoguePathNode> at, final int gold) throws InterruptedException {
        run = RogueFixture.run(at);
        run.setRemovalCredits(3);
        run.setCurrentGold(gold);
        return openRun();
    }

    /** Saves run and opens it, with every question on the way answered. */
    TestBrowser openRun() throws InterruptedException {
        RogueIO.saveRun(run);
        final TestBrowser host = seat("host");
        send(host, message("campaignOpen", "mode", RogueGame.MODE));
        host.awaitMatching("hello", h -> RogueGame.MODE.equals(str(h, "campaign")), "Rogue did not open");
        settle(host);
        send(host, message("campaignLoad", "name", RogueGame.RUN));
        host.awaitMatching("hello", h -> RogueGame.RUN.equals(str(h, "campaignSave")), "the run did not open");
        settle(host);
        return host;
    }

    static long snapshot(final TestBrowser browser) {
        return browser.last("rogueHome").get("snapshot").getAsLong();
    }

    JsonObject enter(final TestBrowser host, final int node) throws InterruptedException {
        sessions.onMessage(host, message("rogueEnter", "snapshot", snapshot(host), "node", node));
        return host.awaitMatching("rogueQuestion", q -> !handled.contains(q.get("id").getAsInt()), "the node asked nothing");
    }

    static JsonObject answer(final int id, final JsonElement value) {
        final JsonObject m = message("rogueAnswer", "id", id);
        m.add("value", value);
        return m;
    }

    /** An answer each shape accepts: the first enabled choice, the fewest cards, leaving a shop. A Tell is answered with null. */
    static JsonElement acceptable(final JsonObject question) {
        if (question.has("choice")) {
            final JsonArray options = question.getAsJsonObject("choice").getAsJsonArray("options");
            for (int i = 0; i < options.size(); i++) {
                if (options.get(i).getAsJsonObject().get("enabled").getAsBoolean()) {
                    return new JsonPrimitive(i);
                }
            }
            return options.isEmpty() ? JsonNull.INSTANCE : new JsonPrimitive("skip");
        }
        if (question.has("cards")) {
            final JsonArray picked = new JsonArray();
            for (int i = 0; i < question.getAsJsonObject("cards").get("min").getAsInt(); i++) {
                picked.add(i);
            }
            return picked;
        }
        if (question.has("shop")) {
            return leaveTheShop();
        }
        return JsonNull.INSTANCE;
    }

    static JsonObject leaveTheShop() {
        final JsonObject leave = new JsonObject();
        leave.add("selected", new JsonArray());
        leave.addProperty("reroll", false);
        leave.addProperty("tab", 0);
        return leave;
    }

    /** Answers every question until no job runs. A job either ends or stops at a question, which stays open until answered. */
    void settle(final TestBrowser browser) throws InterruptedException {
        for (;;) {
            campaignThreadDone();
            browser.await(() -> jobs.get() == 0 || unanswered(browser) != null, "the game's job neither ended nor asked anything");
            final JsonObject question = unanswered(browser);
            if (question == null) {
                return;
            }
            handled.add(question.get("id").getAsInt());
            sessions.onMessage(browser, answer(question.get("id").getAsInt(), acceptable(question)));
        }
    }
}
