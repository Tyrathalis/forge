package forge.web.campaign.rogue;

import com.google.gson.JsonElement;
import com.google.gson.JsonNull;
import forge.StaticData;
import forge.deck.CardPool;
import forge.game.GameType;
import forge.game.GameView;
import forge.gamemodes.match.HostedMatch;
import forge.gamemodes.match.PreparedMatch;
import forge.gamemodes.rogue.AetherUpgrade;
import forge.gamemodes.rogue.CodexHelper;
import forge.gamemodes.rogue.RogueConfig;
import forge.gamemodes.rogue.RogueMetaProgress;
import forge.gamemodes.rogue.RoguePlanebound;
import forge.gamemodes.rogue.RogueRun;
import forge.gamemodes.rogue.RogueRunHistoryEntry;
import forge.gamemodes.rogue.RogueWinLoseController;
import forge.gamemodes.rogue.effect.AetherEffect;
import forge.gamemodes.rogue.effect.CustomRunModification;
import forge.gamemodes.rogue.flow.RogueDecisions;
import forge.gamemodes.rogue.flow.RogueDecisions.RogueMatch;
import forge.gamemodes.rogue.flow.RogueFlow;
import forge.gamemodes.rogue.flow.RogueStart;
import forge.gamemodes.rogue.npc.NPC;
import forge.gamemodes.rogue.npc.NPCEncounterComposite;
import forge.gamemodes.rogue.npc.NPCEncounterComposite.LevelChoice;
import forge.gamemodes.rogue.path.NodePlanebound;
import forge.localinstance.achievements.RogueCommanderAchievements;
import forge.localinstance.properties.ForgePreferences;
import forge.localinstance.skin.FSkinProp;
import forge.localinstance.skin.ISkinImage;
import forge.util.IHasForgeLog;
import forge.util.Localizer;
import forge.web.Campaigns;
import forge.web.WebGuiBase;
import forge.web.WebGuiBase.CardImage;
import forge.web.WebSession.InCampaign;
import forge.web.WebSession.Menu;
import forge.web.WebSession.Stage;
import forge.web.campaign.Campaign;
import forge.web.campaign.RecordedWinLoseView;
import forge.web.campaign.rogue.RoguePages.Snapshot;
import forge.web.campaign.rogue.WebRogueDecisions.Open;
import forge.web.deck.DeckEditor;
import forge.web.deck.DeckWorkspace;
import forge.web.protocol.BrowserChannel;
import forge.web.protocol.CampaignProtocol.CampaignResult;
import forge.web.protocol.CampaignProtocol.ResultButton;
import forge.web.protocol.CampaignProtocol.RewardStep;
import forge.web.protocol.Commands;
import forge.web.protocol.FromBrowser.Bare;
import forge.web.protocol.FromBrowser.CatalogueQuery;
import forge.web.protocol.FromBrowser.Plain;
import forge.web.protocol.RogueProtocol.*;
import forge.web.protocol.ToBrowser.DeckDetails;
import forge.web.protocol.ToBrowser.DeckDetailsMessage;
import org.apache.commons.lang3.EnumUtils;

import java.io.UncheckedIOException;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * Rogue Commander. There is one per server, because the run and the progress are one per profile, and the host's session attaches to it.
 * The flow runs on a thread of its own, one job at a time: a command that arrives while a job runs is refused, not queued.
 * The pages are numbered snapshots that the flow thread publishes, so reading them never touches the model.
 */
public final class RogueGame implements Campaign, IHasForgeLog {
    public static final String MODE = "rogue";
    /** The save name of the open run. The hub has none. */
    public static final String RUN = "run";
    /** The result's buttons: on to the map or out of the run, and after the boss the two endings. */
    private static final String CONTINUE = "continue";
    private static final String COMPLETE = "complete";
    private static final String ENDLESS = "endless";

    private final Executor worker;
    private final AtomicBoolean busy = new AtomicBoolean(true);
    private final RogueFlow flow;
    /** Guards the latest snapshot and the sending of pages, so pages reach the browser in the order they were numbered. */
    private final Object pages = new Object();
    private Snapshot latest = new Snapshot(0, null, null, -1, List.of());
    /** Whether the browser's going stopped the timed run's clock, so its return starts it again. Guarded by pages. */
    private boolean paused;
    private volatile Host host;
    /** The question the flow thread waits on. It is set and sent while holding pages, so it always follows the pages it was asked over. */
    private volatile Open question;
    /** The save the host was at when the question was asked, which returning during the question opens. */
    private volatile String askedAt;
    /** What was won or unlocked and the browser has not shown yet, oldest first. Guarded by pages. */
    private final List<RogueAnnounce> announced = new ArrayList<>();
    /** How many of announced the browser was sent since it last asked for all the pages. Guarded by pages. */
    private int told;
    private int announcements;
    /** The pages last sent to the host's browser by type, so a publish leaves out those it already holds. Guarded by pages. */
    private final Map<Class<?>, Record> sent = new HashMap<>();
    private final RogueDecisions decisions;
    /** The same decisions when they are the browser's, or null when a test scripts them: a battle then asks no summary and no ending. */
    private final WebRogueDecisions web;
    private volatile Battle battle;

    /** A match from its start until what follows its result is done. */
    private static final class Battle {
        volatile boolean failed;
        /** Set as the player leaves, so the draw that closing the table causes is not taken for the result. */
        volatile boolean leaving;
        /** The host's view of the game whose result is taken. A match has one. */
        volatile GameView game;
        volatile CampaignResult result;
        /** Whether the battle's spoils were sent to be shown, which the run's bar waits for. Only the flow thread uses it. */
        boolean spoilsShown;
        /** What the screen showing the spoils counts into the run's bar, and that screen's question once asked, or null and 0. Only the flow thread uses them. */
        TellGains shownGains;
        int spoilsQuestion;
        /** The button the match was left by, or null. */
        final CompletableFuture<String> left = new CompletableFuture<>();
        RogueWinLoseController controller;
        RecordedWinLoseView view;
        RogueRun run;
        RoguePlanebound plane;
        /** The run's gold and the player's echoes before the result's rewards. */
        int goldBefore;
        int echoesBefore;
    }

    private static final class Shared {
        static final RogueGame GAME = answeredInTheBrowser(WebGuiBase.worker("WebRogue"));
    }

    /** A game whose questions the browser answers, as the server's own game, with its jobs run by worker. */
    public static RogueGame answeredInTheBrowser(final Executor worker) {
        return new RogueGame(WebRogueDecisions::new, worker);
    }

    public static RogueGame shared() {
        return Shared.GAME;
    }

    /** The open run, or null. Only the flow thread calls this. */
    RogueRun run() {
        return flow.run();
    }

    /** decisions is given the game, so tests can answer the flow's questions from a script. worker runs the jobs one at a time, so tests can run them by hand. */
    public RogueGame(final Function<RogueGame, RogueDecisions> decisions, final Executor worker) {
        this.worker = worker;
        this.decisions = decisions.apply(this);
        web = this.decisions instanceof WebRogueDecisions w ? w : null;
        flow = new RogueFlow(this.decisions);
        worker.execute(job(this::loadSaves));
    }

    private void loadSaves() {
        RogueMetaProgress.reload();
        flow.setRun(null);
        flow.load();
    }

    /**
     * Runs step as a job on the flow thread. It is refused while another job runs, when snapshot is not the latest,
     * or when node is not negative and is not the current node. The run's deck editor is closed first, because the step may change the deck.
     */
    public boolean submit(final long snapshot, final int node, final Runnable step) {
        if (!busy.compareAndSet(false, true)) {
            return false;
        }
        synchronized (pages) {
            if (snapshot != latest.number() || node >= 0 && node != latest.node()) {
                busy.set(false);
                return false;
            }
        }
        worker.execute(job(() -> {
            closeEditor();
            step.run();
        }));
        return true;
    }

    /** Runs work the server starts itself, such as what follows a match, as a job after any job queued. It is never refused. */
    private void follow(final Runnable step) {
        worker.execute(job(() -> {
            busy.set(true);
            step.run();
        }));
    }

    /** Closes the run's deck editor, which drops its undo. Only the flow thread calls this. */
    private void closeEditor() {
        final Host h = host;
        if (h != null) {
            h.decks().closeCollectionDeck(h.session().browser());
        }
    }

    /** Opens the run's deck in the editor, with the run's rules. Each change writes the deck back to the run and saves it, and a failed save is told. */
    private void openEditor(final BrowserChannel channel) {
        final RogueRun run = flow.run();
        final Host h = host;
        if (run == null || h == null) {
            return;
        }
        final RunDeckRules rules = new RunDeckRules(run);
        final DeckEditor.Collection collection = new DeckEditor.Collection(Localizer.getInstance().getMessage("lblRogueCommander"), CardPool::new,
                c -> false, () -> { }, deck -> run.basicLands().stream().map(c -> StaticData.instance().getEditions().get(c.getEdition()))
                .distinct().collect(Collectors.toList()), () -> { }, true, rules);
        h.decks().openCollectionDeck(run.getCurrentDeck(), new DeckEditor.Run(deck -> {
            final String failed = rules.save(deck);
            if (failed != null) {
                tell(failed);
            }
        }), GameType.RogueCommander, collection, true, channel);
    }

    /**
     * Runs a deck editor command as a job, refused while another job runs. Closing is never refused: during a job it only closes,
     * and otherwise leaving the editor evaluates the run's achievements, as desktop does.
     */
    private void deckCommand(final BrowserChannel channel, final Record command, final Host h) {
        final boolean closing = command instanceof Bare b && b.t() == Plain.editorClose;
        if (!busy.compareAndSet(false, true)) {
            if (closing) {
                DeckWorkspace.COMMANDS.run(h.decks(), channel, command);
            }
            return;
        }
        worker.execute(job(() -> {
            DeckWorkspace.COMMANDS.run(h.decks(), channel, command);
            if (closing && flow.run() != null) {
                RogueCommanderAchievements.getInstance().evaluateRunAchievements(flow.run());
            }
        }));
    }

    /** The pages are published before the next command is accepted, so that command is checked against the state this step left. */
    private Runnable job(final Runnable step) {
        return () -> {
            try {
                step.run();
            } catch (final RuntimeException | Error e) {
                netLog.error(e, "A Rogue Commander step failed");
                tell(Localizer.getInstance().getMessage("lblWebRogueStepFailed", String.valueOf(e.getMessage())));
                reloadRun();
            } finally {
                try {
                    publish();
                } finally {
                    busy.set(false);
                }
            }
        };
    }

    /** The run in memory may be part-way through a step, so it is dropped for the one last saved. */
    private void reloadRun() {
        closeEditor();
        flow.setRun(null);
        try {
            flow.load();
        } catch (final RuntimeException e) {
            netLog.error(e, "Could not load the last Rogue Commander save");
        }
    }

    private void tell(final String error) {
        final Host h = host;
        if (h != null) {
            h.session().tell(h.error(error));
        }
    }

    /** Builds the pages from the model and sends them. Only the flow thread calls this. */
    private void publish() {
        final RogueMetaProgress progress;
        try {
            progress = RogueMetaProgress.getInstance();
        } catch (final UncheckedIOException e) {
            netLog.error(e, "Could not read Rogue Commander's progress");
            return;
        }
        synchronized (pages) {
            latest = RoguePages.build(flow, progress, latest.number() + 1, held());
            send();
        }
    }

    /**
     * Sends the latest pages if the host is at Rogue. The run's time counts while the host's browser is on the run's pages,
     * and during a new run's start-of-run questions, as on desktop. Call it holding pages.
     */
    private void send() {
        final Host h = host;
        if (h == null || !(h.session().stage() instanceof InCampaign c) || !MODE.equals(c.mode())) {
            return;
        }
        for (final Record page : latest.pages()) {
            if (!page.equals(sent.put(page.getClass(), page))) {
                h.session().tell(page);
            }
        }
        sendAnnounced(h);
        final Open asked = question;
        if (asked != null) {
            h.session().tell(asked.message());
        }
        if (h.session().browser() == null) {
            pause();
        } else if (paused) {
            resume();
        } else if (RUN.equals(c.save()) && latest.run() != null) {
            latest.run().getRunTimer().start();
        }
    }

    /** Sends what was announced and not yet sent while the host's browser is on Rogue's pages. Call it holding pages. */
    private void sendAnnounced(final Host h) {
        if (h.session().browser() != null && h.session().stage() instanceof InCampaign c && MODE.equals(c.mode())) {
            announced.subList(told, announced.size()).forEach(h.session()::tell);
            told = announced.size();
        }
    }

    /** Only announcements made while a job runs are kept, so another mode's trophies are not shown on Rogue's pages. Called on any thread. */
    void announce(final String kind, final String title, final String text, final String image) {
        if (!busy.get()) {
            return;
        }
        synchronized (pages) {
            announced.add(new RogueAnnounce(++announcements, kind, title, text, image));
            final Host h = host;
            if (h != null) {
                sendAnnounced(h);
            }
        }
    }

    private void announce(final ISkinImage image, final String message, final String title) {
        announce("unlock", title, message, image instanceof CardImage c ? c.card().getImageKey(false) : null);
    }

    private void shown(final int id) {
        synchronized (pages) {
            for (int i = 0; i < announced.size(); i++) {
                if (announced.get(i).id() == id) {
                    announced.remove(i);
                    if (i < told) {
                        told--;
                    }
                    return;
                }
            }
        }
    }

    /** Starts the clock the browser's going stopped. Call it holding pages. */
    private void resume() {
        paused = false;
        if (latest.timed() != null) {
            latest.timed().getRunTimer().start();
        }
    }

    /** Call it holding pages. */
    private void pause() {
        final RogueRun timed = latest.timed();
        if (timed != null && timed.getRunTimer().isRunning()) {
            timed.getRunTimer().stop();
            paused = true;
        }
    }

    /** Waits on the flow thread, with no timeout, for an answer the question's check accepts. A match's questions wait until its result screen is left. */
    JsonElement ask(final Open asked) {
        final Battle b = battle;
        if (b != null && b.view != null) {
            awaitLeaving(b);
        }
        final Host h = host;
        synchronized (pages) {
            question = asked;
            askedAt = h != null && h.session().stage() instanceof InCampaign c ? c.save() : null;
        }
        // The first question once the spoils are listed is the screen showing them
        if (b != null && b.shownGains != null && b.spoilsQuestion == 0) {
            b.spoilsQuestion = asked.message().id();
        }
        publish();
        try {
            return asked.answer().join();
        } finally {
            synchronized (pages) {
                question = null;
            }
        }
    }

    /** A refused answer leaves the question open, and the browser is sent it again. */
    private void answer(final BrowserChannel channel, final int id, final JsonElement value) {
        final Open asked = question;
        if (asked == null) {
            return;
        }
        final JsonElement answer = value == null ? JsonNull.INSTANCE : value;
        if (asked.message().id() != id || !asked.valid().test(answer)) {
            channel.send(asked.message());
            return;
        }
        asked.answer().complete(answer);
    }

    void runStarted() {
        publish();
        final Host h = host;
        if (h != null) {
            h.opened(RUN);
        }
    }

    void runEnded() {
        publish();
        final Host h = host;
        final Stage now = h == null ? null : h.session().stage();
        if (now instanceof InCampaign c && MODE.equals(c.mode()) && RUN.equals(c.save()) && h.session().move(now, new InCampaign(MODE, null))) {
            h.show();
        }
    }

    private void stopTimer() {
        synchronized (pages) {
            paused = false;
            if (latest.timed() != null) {
                latest.timed().getRunTimer().stop();
            }
        }
    }

    @Override
    public boolean runsItself() {
        return true;
    }

    @Override
    public boolean oneGame() {
        return true;
    }

    @Override
    public boolean keepsLooks() {
        return true;
    }

    @Override
    public void becameHost(final Host h) {
        stopTimer();
        host = h;
        h.session().ui().setAnnouncer(this::announce);
    }

    @Override
    public void disconnected() {
        synchronized (pages) {
            pause();
        }
    }

    @Override
    public void reconnectedToMatch() {
        synchronized (pages) {
            if (paused) {
                resume();
            }
        }
    }

    public String current() {
        synchronized (pages) {
            return latest.run() != null ? RUN : null;
        }
    }

    @Override
    public boolean mayLeave(final String save) {
        return !busy.get() || question != null;
    }

    /**
     * Opening reads the saves again only when no job runs, because a job's run in memory is newer than its save. Back from the run saves it first,
     * and stays on the run if that fails, as desktop does. During a question, Back from the run goes to the play menu, and opening Rogue
     * goes to where the question was asked: the run, or the pages with no save open.
     */
    @Override
    public void opening(final String save, final Runnable then) {
        stopTimer();
        final Host h = host;
        final boolean fromRun = h != null && h.session().stage() instanceof InCampaign c && MODE.equals(c.mode()) && RUN.equals(c.save());
        if (question != null && h != null) {
            final Campaigns.Host session = h.session();
            final Stage now = session.stage();
            if (save == null && now instanceof InCampaign c && c.save() != null) {
                session.move(now, new Menu());
                return;
            }
            if (save == null || RUN.equals(askedAt)) {
                then.run();
                if (save == null && RUN.equals(askedAt) && current() != null) {
                    h.opened(RUN);
                }
            } else if (session.move(now, new InCampaign(MODE, null))) {
                h.show();
            }
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            then.run();
            return;
        }
        worker.execute(job(() -> {
            closeEditor();
            if (fromRun && flow.run() != null && !flow.save()) {
                tell(Localizer.getInstance().getMessage("lblSavefailed"));
                return;
            }
            try {
                loadSaves();
            } catch (final UncheckedIOException e) {
                netLog.error(e, "Could not read Rogue Commander's progress");
                tell(Localizer.getInstance().getMessage("lblRogueProgressUnreadable"));
                return;
            }
            publish();
            then.run();
            if (save == null) {
                flow.betweenRuns();
            }
        }));
    }

    @Override
    public String open(final String save) {
        return RUN.equals(save) ? current() : null;
    }

    /**
     * The pages are sent here instead of returned, so a reload's pages cannot reach the browser after a newer snapshot.
     * All of them are sent, because the browser may hold none.
     */
    @Override
    public List<Record> home() {
        synchronized (pages) {
            sent.clear();
            told = 0;
            send();
        }
        return List.of();
    }

    @Override
    public List<Record> page() {
        return home();
    }

    /**
     * Starts the match on the flow thread and returns once it has started, with the looks the flow gave the human.
     * It throws when the match does not start, so the flow goes back to the last save.
     */
    void play(final RogueMatch match) {
        final Host h = host;
        if (h == null) {
            throw new IllegalStateException("No browser to play in");
        }
        final Battle b = new Battle();
        b.run = match.run();
        b.plane = match.node() == null ? null : match.node().getRoguePlanebound();
        battle = b;
        try {
            h.startMatch(MODE, RUN, () -> new PreparedMatch(match.rules(), match.variants(), match.players(), match.human()), () -> b.failed = true);
            // The match may have started on the UI thread, but no result of it is taken
            if (Thread.interrupted()) {
                b.failed = true;
            }
        } catch (final RuntimeException | Error e) {
            b.failed = true;
            throw e;
        } finally {
            if (b.failed) {
                battle = null;
            }
        }
        if (b.failed) {
            throw new IllegalStateException("The match did not start");
        }
        match.run().setHostedMatch(h.session().local().hostedMatch());
    }

    /** Runs the result's script on the flow thread. The result is sent at its first question or its end, and the rest waits until the match is left. */
    private void settle(final Battle b) {
        if (b.failed || battle != b) {
            return;
        }
        try {
            b.view = new RecordedWinLoseView();
            b.goldBefore = b.run.getCurrentGold();
            b.echoesBefore = RogueMetaProgress.getInstance().getTotalEchoes();
            b.controller = flow.matchOver(b.game, b.view);
            final Runnable script = b.view.takeScript();
            if (script != null) {
                script.run();
            }
            awaitLeaving(b);
            final String choice = b.left.join();
            // As mobile does, spoils that no card reward showed get a screen of their own
            final List<Spoil> spoils = web == null || b.spoilsShown ? null : spoils();
            if (spoils != null && !spoils.isEmpty()) {
                final boolean beaten = b.controller.hasWonMatch() && b.plane != null;
                web.showSpoils(flow.resultTitle(b.controller), spoils, beaten ? CodexHelper.getPlaneCard(b.plane) : null);
            }
            boolean endless = false;
            if (flow.offersEnding(b.controller)) {
                final boolean unlocked = RogueMetaProgress.getInstance().isEndlessModeUnlocked();
                if (ENDLESS.equals(choice) && unlocked) {
                    endless = true;
                } else if (!COMPLETE.equals(choice) && web != null) {
                    endless = web.chooseEnding(unlocked);
                }
            }
            flow.resultLeft(b.controller, endless);
        } finally {
            battle = null;
        }
    }

    /** The spoils of the battle being settled, which then count as shown, or null outside one. Only the flow thread calls this. */
    List<Spoil> spoils() {
        final Battle b = battle;
        if (b == null || b.controller == null) {
            return null;
        }
        final List<Spoil> list = b.view.steps.stream().filter(s -> "MESSAGE".equals(s.kind()))
                .map(s -> new Spoil(s.title(), s.text() != null ? s.text() : String.join(" ", s.lines()), s.icon())).toList();
        if (!b.spoilsShown && !list.isEmpty()) {
            b.shownGains = held(b);
        }
        b.spoilsShown = true;
        return list;
    }

    /**
     * What the run's bar holds back of the battle's spoils: all of them until a screen shows them, then what that screen counts in, for as long
     * as its question is open, so each page sent is right whatever order the browser reads the page and the question in. Only the flow thread calls this.
     */
    private RunBarHeld held() {
        final Battle b = battle;
        if (b == null || b.controller == null) {
            return null;
        }
        if (!b.spoilsShown) {
            return new RunBarHeld(held(b), 0);
        }
        final Open asked = question;
        return asked != null && b.spoilsQuestion != 0 && asked.message().id() == b.spoilsQuestion ? new RunBarHeld(b.shownGains, b.spoilsQuestion) : null;
    }

    /** What the run's bar holds back, and the question that counts it in, or 0 before one shows it. */
    record RunBarHeld(TellGains gains, int question) {
    }

    /**
     * A gain counts only when a spoil names it, so a gain no screen lists, such as a boss's gold, is not held back.
     * The life gained is what the run has over the life it kept from the match, which the win's effects add to.
     */
    private static TellGains held(final Battle b) {
        final Set<String> icons = b.view.steps.stream().map(RewardStep::icon).filter(Objects::nonNull).collect(Collectors.toSet());
        final int kept = b.run.getMaxLife() > 0 ? Math.min(b.run.getLastMatchRawLife(), b.run.getMaxLife()) : b.run.getLastMatchRawLife();
        return new TellGains(icons.contains(FSkinProp.ICO_QUEST_COIN.name()) ? Math.max(0, b.run.getCurrentGold() - b.goldBefore) : 0,
                icons.contains(FSkinProp.ICO_QUEST_GOLD.name()) ? Math.max(0, RogueMetaProgress.getInstance().getTotalEchoes() - b.echoesBefore) : 0,
                icons.contains(FSkinProp.ICO_QUEST_CHARM.name()) ? Math.max(0, b.run.getCurrentLife() - kept) : 0);
    }

    /** Sends the result the first time, then waits until the match is left. */
    private void awaitLeaving(final Battle b) {
        if (b.result == null) {
            b.result = result(b);
            final Host h = host;
            if (h != null && !b.left.isDone()) {
                h.session().tell(b.result);
            }
        }
        b.left.join();
    }

    private CampaignResult result(final Battle b) {
        final Localizer text = Localizer.getInstance();
        final List<ResultButton> buttons;
        if (flow.offersEnding(b.controller)) {
            final boolean unlocked = RogueMetaProgress.getInstance().isEndlessModeUnlocked();
            buttons = List.of(new ResultButton(text.getMessage("lblRogueCompleteRun"), COMPLETE, true, null),
                    new ResultButton(text.getMessage("lblRogueGoEndless"), ENDLESS, false, unlocked ? null : text.getMessage("lblRogueUnlockEndlessHint")));
        } else {
            buttons = List.of(new ResultButton(b.view.getBtnQuit().getText(), CONTINUE, true, null));
        }
        return new CampaignResult(b.controller.hasWonMatch(), true, flow.resultTitle(b.controller), resultDetail(b.controller), buttons);
    }

    private String resultDetail(final RogueWinLoseController controller) {
        final RogueRun run = flow.run();
        if (run == null) {
            return null;
        }
        final Localizer localizer = Localizer.getInstance();
        if (run.getEndlessLevel() > 0 && run.isRunWon()) {
            return localizer.getMessage("lblRogueEndlessLevel", run.getEndlessLevel());
        }
        if (controller.hasFailedRun()) {
            final List<RogueRunHistoryEntry> history = RogueMetaProgress.getInstance().getRunHistory();
            final String by = history.isEmpty() ? "" : history.get(history.size() - 1).getBossOrDefeatedBy();
            return by.isEmpty() ? null : localizer.getMessage("lblRogueHistoryDefeatedBy", by);
        }
        if (!controller.hasWonMatch()) {
            return localizer.getMessage("lblRogueContinuumRevive", run.getCurrentLife());
        }
        if (controller.hasWonRun() && run.getCurrentNode() instanceof NodePlanebound boss) {
            return localizer.getMessage("lblRogueHistoryBossSlain", boss.getRoguePlanebound().planeboundName());
        }
        return null;
    }

    /** Hands the game to the flow thread and sends the result from there, so this returns null. */
    @Override
    public CampaignResult gameOver(final GameView hostGame) {
        final Battle b = battle;
        if (b != null && hostGame != null && !b.leaving && b.game == null) {
            b.game = hostGame;
            follow(() -> settle(b));
        }
        return null;
    }

    @Override
    public CampaignResult result() {
        final Battle b = battle;
        return b == null || b.left.isDone() ? null : b.result;
    }

    /**
     * Only a game still being played when the player leaves is ended by the leaving. A game already over ended by its own play,
     * and its result may still be queued for gameOver. A second call comes with the table closed and changes nothing.
     */
    @Override
    public void leavingMatch() {
        final Battle b = battle;
        final Host h = host;
        final HostedMatch match = h == null ? null : h.session().local().hostedMatch();
        if (b != null && match != null && match.getGame() != null && !match.getGame().isGameOver()) {
            b.leaving = true;
        }
    }

    /**
     * A match left with no result loses the charges and the Wrathful and Cursed effects spent on it, as the last save has neither.
     * Where the boss's result offers the two endings, any other choice than one the result allows asks for the ending.
     */
    @Override
    public void left(final String choice) {
        final Battle b = battle;
        if (b == null) {
            return;
        }
        if (b.game == null) {
            battle = null;
            follow(this::reloadRun);
        } else {
            b.left.complete(choice);
        }
    }

    /** Runs a change to the progress as a job, as submit does. Nothing changes while Aether, Codex and History are locked. */
    private boolean change(final long snapshot, final Consumer<RogueMetaProgress> change) {
        return submit(snapshot, -1, () -> {
            final RogueMetaProgress progress = RogueMetaProgress.getInstance();
            if (RogueStart.tabsUnlocked(progress)) {
                change.accept(progress);
            }
        });
    }

    /** As change, for an Aetherwork named by the browser. An unknown name changes nothing. */
    private boolean work(final long snapshot, final String name, final BiConsumer<RogueMetaProgress, AetherEffect> change) {
        return change(snapshot, progress -> {
            final AetherEffect work = EnumUtils.getEnum(AetherEffect.class, name);
            if (work != null) {
                change.accept(progress, work);
            }
        });
    }

    private void expand(final RogueMetaProgress progress) {
        final AetherUpgrade next = AetherUpgrade.forLevel(progress.getAetherUpgradeLevel() + 1);
        if (progress.isDescensionModeUnlocked() && next != null && progress.purchaseAetherUpgrade(next.level)) {
            final Localizer text = Localizer.getInstance();
            announce("upgrade", text.getMessage("lblRogueAetherUpgradeUnlocked"), text.getMessage("lblRogueUnlockedAetherUpgrade", next.name, next.description), null);
        }
    }

    /** Desktop says how many Echoes a reset of the Aetherworks gave back. */
    private void reset(final RogueMetaProgress progress, final String kind) {
        switch (kind) {
            case "aether" -> {
                final int refunded = progress.resetAetherEffects();
                if (refunded > 0) {
                    final Localizer text = Localizer.getInstance();
                    decisions.showMessage(text.getMessage("lblRogueAetherworksReset"), text.getMessage("lblRogueRefundedEchoes", refunded));
                }
            }
            case "history" -> progress.clearRunHistory();
            case "tutorials" -> progress.resetTutorials();
            case "progress" -> progress.reset();
            default -> { }
        }
    }

    /**
     * Answers with a tab of the Codex, on the flow thread after the job that runs, if any. Opening a tab evaluates the Codex achievement, as desktop does
     * on opening the Codex. It publishes nothing, because the page asks again for each new snapshot. During a question the flow waits and changes
     * nothing, so the Codex is read at once and stays open over a decision.
     */
    private void codex(final BrowserChannel channel, final RogueCodex asked) {
        if (question == null && asked.id() == null && busy.compareAndSet(false, true)) {
            worker.execute(() -> {
                try {
                    RogueCommanderAchievements.getInstance().evaluateCodexAchievements(RogueMetaProgress.getInstance());
                } finally {
                    busy.set(false);
                }
            });
        }
        read(channel, () -> RoguePages.codex(RogueMetaProgress.getInstance(), asked.tab(), asked.id()));
    }

    /**
     * Answers with what read returns, after any job that runs, or at once during a question, when the flow waits and changes nothing.
     * Null answers nothing.
     */
    private void read(final BrowserChannel channel, final Supplier<Record> read) {
        final Runnable answer = () -> {
            final Record page = read.get();
            if (page != null) {
                channel.send(page);
            }
        };
        if (question != null) {
            answer.run();
        } else {
            worker.execute(answer);
        }
    }

    /** Runs a dev mode tool as desktop's dev buttons do. Nothing happens while dev mode is off, and the run is not moved on during a battle. Only the flow thread calls this. */
    private void dev(final String tool) {
        if (!ForgePreferences.DEV_MODE) {
            return;
        }
        final RogueMetaProgress progress = RogueMetaProgress.getInstance();
        switch (tool) {
            case "unlockAll" -> progress.setDevUnlockAll(!progress.isDevUnlockAll());
            case "npcProgress" -> npcProgress(progress);
            case "maxAether" -> progress.setAetherUpgradeLevel(progress.getAetherUpgradeLevel() >= AetherUpgrade.getMaxLevel() ? 0 : AetherUpgrade.getMaxLevel());
            case "echoes" -> progress.addEchoes(10);
            case "sparks" -> progress.addSparks(10);
            case "codex" -> {
                CodexHelper.unlockCodex();
                RogueCommanderAchievements.getInstance().evaluateCodexAchievements(progress);
            }
            case "nextNode" -> {
                if (battle == null) {
                    flow.devNextNode();
                }
            }
            case "winRun" -> {
                if (battle == null) {
                    flow.devWinRun();
                }
            }
            default -> { }
        }
    }

    /** Asks every NPC's level on one page, as mobile's NPC progress screen does. Cancel keeps them all. */
    private void npcProgress(final RogueMetaProgress progress) {
        final Map<NPC, List<LevelChoice>> choices = new LinkedHashMap<>();
        for (final NPC npc : NPC.values()) {
            final List<LevelChoice> levels = NPCEncounterComposite.levelChoices(npc, progress.getNPCLevel(npc.id));
            if (!levels.isEmpty()) {
                choices.put(npc, levels);
            }
        }
        final List<Integer> picked = web == null ? null : web.npcLevels(choices);
        if (picked == null) {
            return;
        }
        int i = 0;
        for (final Map.Entry<NPC, List<LevelChoice>> entry : choices.entrySet()) {
            progress.setNPCLevel(entry.getKey().id, entry.getValue().get(picked.get(i++)).level());
        }
        final Localizer text = Localizer.getInstance();
        decisions.showMessage(text.getMessage("lblRogueDevNpcProgressTitle"), text.getMessage("lblRogueNpcProgressUpdated"));
    }

    /** Null when a name is not a modification. */
    private static Set<CustomRunModification> modifications(final List<String> names) {
        final Set<CustomRunModification> modifications = EnumSet.noneOf(CustomRunModification.class);
        for (final String name : names) {
            final CustomRunModification modification = EnumUtils.getEnum(CustomRunModification.class, name);
            if (modification == null) {
                return null;
            }
            modifications.add(modification);
        }
        return modifications;
    }

    /** The deck is read afresh, because a run changes its deck's reward pool. */
    private static RogueStart start(final RogueBegin begin) {
        final Set<CustomRunModification> modifications = modifications(begin.modifications());
        if (modifications == null) {
            return null;
        }
        return new RogueStart(RogueConfig.loadRogueDecks().stream().filter(d -> d.getName().equals(begin.deck())).findFirst().orElse(null),
                begin.custom(), modifications, begin.descension());
    }

    /** RogueStart.canBegin, and also an experimental commander only with Experiment and a roster commander only without it. */
    public static boolean canBegin(final RogueStart start, final RogueMetaProgress progress) {
        final boolean generated = start.custom() && start.modifications().stream().anyMatch(CustomRunModification::isGeneratedCommander);
        final boolean experiment = start.custom() && start.modifications().contains(CustomRunModification.EXPERIMENT);
        return start.canBegin(progress) && (generated || start.deck().isExperimental() == experiment);
    }

    /** Runs on the flow thread, because it reads the progress. Null for an unknown modification. */
    private static RogueChoice choice(final RogueChoose asked) {
        final Set<CustomRunModification> asOn = modifications(asked.modifications());
        final CustomRunModification toggle = asked.toggle() == null ? null : EnumUtils.getEnum(CustomRunModification.class, asked.toggle());
        if (asOn == null || asked.toggle() != null && toggle == null) {
            return null;
        }
        final Set<CustomRunModification> on = toggle == null ? asOn : RogueStart.toggle(asOn, toggle, !asOn.contains(toggle));
        final RogueStart start = new RogueStart(RoguePages.deck(asked.deck()), true, on, asked.descension());
        final RogueMetaProgress progress = RogueMetaProgress.getInstance();
        return new RogueChoice(asked.deck(), on.stream().map(Enum::name).toList(), asked.descension(),
                on.stream().filter(m -> RogueStart.isForced(on, m)).map(Enum::name).toList(), canBegin(start, progress), RoguePages.startingTraits(start, progress));
    }

    public static final Commands<RogueGame> COMMANDS = new Commands<RogueGame>()
            .on(RogueSelect.class, (g, ch, s) -> g.submit(s.snapshot(), -1, () -> g.flow.select(s.node())))
            .on(RogueEnter.class, (g, ch, e) -> g.submit(e.snapshot(), e.node(), g.flow::enter))
            .on(RogueReroll.class, (g, ch, r) -> g.submit(r.snapshot(), r.node(), g.flow::rerollPlane))
            .on(RogueAbandon.class, (g, ch, a) -> g.submit(a.snapshot(), -1, g.flow::abandon))
            .on(RogueEditDeck.class, (g, ch, d) -> g.submit(d.snapshot(), -1, () -> g.openEditor(ch)))
            .on(RogueAnswer.class, (g, ch, a) -> g.answer(ch, a.id(), a.value()))
            .on(RogueAnnounced.class, (g, ch, a) -> g.shown(a.id()))
            .on(RogueAetherUpgrade.class, (g, ch, u) -> g.work(u.snapshot(), u.work(), RogueMetaProgress::upgradeAetherEffect))
            .on(RogueAetherToggle.class, (g, ch, a) -> g.work(a.snapshot(), a.work(), (progress, work) -> {
                if (a.on()) {
                    progress.activateAetherEffect(work);
                } else {
                    progress.deactivateAetherEffect(work);
                }
            }))
            .on(RogueAetherExpand.class, (g, ch, e) -> g.change(e.snapshot(), g::expand))
            .on(RogueReset.class, (g, ch, r) -> g.change(r.snapshot(), progress -> g.reset(progress, r.kind())))
            .on(RogueCodex.class, (g, ch, c) -> g.codex(ch, c))
            .on(RogueHistory.class, (g, ch, h) -> g.read(ch, () -> RoguePages.history(RogueMetaProgress.getInstance())))
            .on(RogueHistoryDeck.class, (g, ch, d) -> g.read(ch, () -> {
                final DeckDetails details = RoguePages.historyDeck(RogueMetaProgress.getInstance(), d.run());
                return details == null ? null : new DeckDetailsMessage(details);
            }))
            .on(RogueDev.class, (g, ch, d) -> g.submit(d.snapshot(), -1, () -> g.dev(d.tool())))
            .on(RogueStartDeck.class, (g, ch, d) -> g.read(ch, () -> {
                final DeckDetails details = RoguePages.startDeck(d.deck());
                return details == null ? null : new DeckDetailsMessage(details);
            }))
            .on(RogueChoose.class, (g, ch, c) -> g.worker.execute(() -> {
                final RogueChoice choice = choice(c);
                if (choice != null) {
                    ch.send(choice);
                }
            }))
            .on(RogueBegin.class, (g, ch, b) -> g.submit(b.snapshot(), -1, () -> {
                final RogueStart start = start(b);
                if (start != null && canBegin(start, RogueMetaProgress.getInstance())) {
                    g.flow.begin(start);
                }
            }));

    @Override
    public boolean handles(final Record command) {
        return COMMANDS.handles(command);
    }

    /** Runs on the web server's thread. Each command becomes a job, so it never waits. */
    @Override
    public void handle(final BrowserChannel channel, final Record command, final String save, final Host h) {
        if (command instanceof CatalogueQuery q && WebRogueDecisions.COMMANDERS.equals(q.source())) {
            final Open asked = question;
            if (asked != null && asked.offer() != null) {
                channel.send(asked.offer().apply(q));
            }
            return;
        }
        if (!COMMANDS.run(this, channel, command) && DeckWorkspace.COMMANDS.handles(command)) {
            deckCommand(channel, command, h);
        }
    }
}
