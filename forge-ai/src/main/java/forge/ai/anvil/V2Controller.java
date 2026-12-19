package forge.ai.anvil;

import java.util.Collection;
import java.util.Map;
import org.apache.commons.lang3.tuple.ImmutablePair;
import forge.card.ColorSet;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardView;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.cost.Cost;
import forge.game.keyword.KeywordInterface;
import forge.game.player.DelayedReveal;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.player.PlayerView;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.AbilitySub;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollectionView;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

import forge.LobbyPlayer;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.card.Card;
import forge.game.player.PlaySpellAbility;
import forge.game.player.Player;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;

/**
 * v2's controller: the seat the model plays (Anvil docs/design/v2-contracts.md, 2.2 and 2.7). It stands beside the
 * heuristic and is not one: it extends the engine's bare controller, the engine treats its seat as it treats a
 * person's, and a cast goes through the engine's own procedure (PlaySpellAbility), never the heuristic's. The
 * heuristic is reached in one place, {@link #stock}, and every call through it is counted by callback.
 *
 * An action commits whole or is undone whole (2.2.10). The mark is taken on entry to
 * {@link #playChosenSpellAbility}, the one callback that plays an action a priority ask opened. A refusal comes
 * back to that callback by one of two roads: the engine's procedure returns false after its own partial
 * rollback, or a callback below throws {@link Refused} (or anything else) and the engine's frames unwind. Either
 * way everything the engine ran beneath the mark has returned before the undo, the undo puts the game back as
 * it was at the mark, and the callback answers false. The engine's loop then asks the seat again, and the
 * continuation that was refused is closed for that ask.
 *
 * What this class answers itself is the priority ask and the two choices the engine's procedure makes again of
 * an option that already carries them (the alternative additional cost and the optional costs). Every other
 * callback is V2Base's, answered by the heuristic under a coverage count, until it is built here.
 */
public class V2Controller extends V2Base {
    /** A callback's way to refuse the action it is part of: unwinds the engine to the mark's holder. */
    static final class Refused extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Refused(String why) {
            super(why, null, false, false);
        }
    }

    /** The undo-point proof's instrument (the driver sets it; null in play). */
    public interface Proof {
        int NONE = 0;
        int CANCEL = 1;
        int THROW = 2;
        /** The proof's own plan for an action: it is refused once it has stood ({@link #stood}). */
        int END = 3;

        /** The seat is asked for priority, before anything is listed. `again` is true when the last action was
         *  refused and undone, so the game should stand exactly as it stood at that action's mark. */
        void asked(Game g, Player p, boolean again);

        /** An action is about to be played: under a mark (MARK), as play does it; with no mark (BARE), which an
         *  oracle run does for an action the run it follows saw stand, and a refusal then voids the game; or not
         *  at all (SKIP), which an oracle run does for an action that run saw refused. A skipped action is
         *  closed as a refused one is, with no mark taken, nothing played and nothing undone, so the oracle
         *  plays the engine's loop exactly as the run it follows did and never touches the undo. */
        int MARK = 0;
        int BARE = 1;
        int SKIP = 2;
        /** A diagnostic: the mark is taken and undone with nothing played between. */
        int MARK_UNDO = 3;

        int marking(Game g, Player p, SpellAbility sa, String option);

        /** The mark is taken. */
        void marked(Game g);

        /** A callback inside the open action, numbered from 1: what to inject there. */
        int inject(Game g, int ordinal, String callback, boolean cancellable);

        /** The action stood: the engine took it whole, with every cost paid. True refuses it all the same, an
         *  injection at the end, so that an undo is read after everything an action can do has been done. */
        boolean stood(Game g, Player p);

        /** An action was refused and undone: which continuation, by an injection or not, and whether the undo
         *  wrote everything back. The continuation is closed either way, so the play that follows an undo is
         *  never the play that was undone. */
        void undone(Game g, Player p, String option, String why, boolean injected, boolean clean);

        void committed(Game g, Player p);
    }

    public static volatile Proof proof;

    /** The callbacks the engine's procedure reads a cancel from, and the value that says it. */
    private static final java.util.Map<String, Object> CANCEL = new java.util.HashMap<>();
    static {
        CANCEL.put("chooseTargetsFor", Boolean.FALSE);
        CANCEL.put("payManaCost", Boolean.FALSE);
        CANCEL.put("applyManaToCost", Boolean.FALSE);
        CANCEL.put("confirmPayment", Boolean.FALSE);
        CANCEL.put("announceRequirements", null);
        CANCEL.put("chooseModeForAbility", null);
    }

    private static final boolean TRACE = Boolean.getBoolean("anvil.v2.trace");
    private static int traced;
    /** The plays a seat may make without passing, the engine's own count for its AI seats (PhaseHandler). */
    private static final int STREAK = Integer.getInteger("anvil.v2.cap.streak", 999);

    private final PlayerControllerAi ai;
    private final V2Answerer answerer;
    /** The asks, built where a recorded seat's are (V2Asks); here the answerer answers each. */
    private final V2Asks asks;
    /** The seat's draws of the share of asks at fixed stops that are put all the same (contracts 2.10). */
    private final V2Stops.Share share;
    private int stockDepth;

    /** The option the last priority answer chose, until it is played. */
    private V2Opt.Built pending;
    /** The action being played under a mark. */
    private V2Opt.Built open;
    /** How far the engine's procedure is into the two choices the option carries: 0 before it has asked for
     *  the ability, 1 before it has asked for the optional costs, 2 past both. */
    private int opening;
    private int calls;
    private boolean injected;
    /** The last callback the heuristic answered inside the open action, for the reason of a refusal. */
    private String last;
    /** The continuations refused since the seat last passed or committed, by option identity. */
    private final Set<String> closed = new HashSet<>();
    private boolean again;
    /** The last listing, the observation taken with it, and the game's stamp after it. */
    private List<V2Opt.Built> listed;
    private String listedObs;
    private long stamp;
    /** The answerer's state before it answered the last priority ask. */
    private Object asked;
    private int streak;
    private int marks;

    public V2Controller(Game game, Player p, LobbyPlayer lp, V2Answerer answerer) {
        this(game, p, lp, answerer, 0);
    }

    public V2Controller(Game game, Player p, LobbyPlayer lp, V2Answerer answerer, long seed) {
        super(game, p, lp);
        this.share = new V2Stops.Share(seed);
        this.ai = new PlayerControllerAi(game, p, lp);
        this.answerer = answerer;
        this.asks = new V2Asks(this, answerer);
    }

    @Override
    PlayerControllerAi ai() {
        return ai;
    }

    String answererName() {
        return answerer.name();
    }

    /** The heuristic's state for this seat, which a mark saves with the game. */
    public forge.ai.AiController heuristic() {
        return ai.getAi();
    }

    private void count(String key) {
        V2Frame.count(getGame(), key);
    }

    // ------------------------------------------------------------------
    // the one road to the heuristic

    @Override
    @SuppressWarnings("unchecked")
    <T> T stock(String callback, Supplier<T> call) {
        Game g = getGame();
        if (stockDepth == 0) {
            opening = 2;
            last = callback;
            count(kind(callback) + callback);
            Proof pr = proof;
            if (pr != null && open != null && !injected) {
                String name = callback.substring(0, callback.indexOf('('));
                boolean can = CANCEL.containsKey(name) || name.startsWith("cost:");   // no decision: a cancel
                int mode = pr.inject(g, ++calls, callback, can);
                if (mode == Proof.THROW) {
                    injected = true;
                    throw new Refused("injected throw at " + callback);
                }
                if (mode == Proof.CANCEL && can) {
                    injected = true;
                    return (T) CANCEL.get(name);
                }
            }
        }
        // the heuristic's classes read the seat's controller and expect their own
        Player p = getPlayer();
        stockDepth++;
        p.dangerouslySetController(ai);
        try {
            return call.get();
        } finally {
            if (--stockDepth == 0) {
                p.dangerouslySetController(this);
            }
        }
    }

    /** The catalogue's rows with no traffic at the pool (anvil/v2/contract/callbacks.yaml, `unenumerated`). */
    private static final Set<String> UNENUMERATED = Set.of("chooseCardToKeepStickers", "chooseContraptionsToCrank",
            "chooseDiceToReroll", "choosePDRollToIgnore", "choosePlayerToAssistPayment", "chooseRollSwapValue",
            "chooseRollToIgnore", "chooseRollToModify", "chooseRollToSwap", "chooseSingleCardState", "chooseSprocket",
            "chooseStartingHand", "chooseSticker", "chooseStickerNamePosition", "confirmBidAction", "divideShield",
            "helpPayForAssistSpell", "orderBlocker", "orderCosts");
    /** The rows that are no decision: what the seat is shown, the lifecycle, and what is outside a game. */
    private static final Set<String> NO_DECISION = Set.of("notifyOfValue", "reveal", "tempShowCards",
            "endTempShowCards", "autoPassCancel", "awaitNextInput", "canPlayUnlimitedLands", "cancelAwaitNextInput",
            "getFullControl", "isFullControl", "isGuiPlayer", "isOrderedZone", "orderedMoveToTopOfLibrary",
            "resetAtEndOfTurn", "cheatShuffle", "chooseCardsYouWonToAddToDeck", "complainCardsCantPlayWell",
            "getAnteResult", "getSideboardingReport", "revealAISkipCards", "revealAnte", "revealUnsupported",
            "sideboard", "sideboardsByItself");

    /**
     * What an entry into the heuristic for this seat is counted as (contracts 2.2). `stock:` is the tripwire of
     * 2.2.11: a decision the heuristic made for the model's seat outside a stamped row, which is what is left to
     * build. `fault:` is the stock answer of a fault, `coverage:` a callback the catalogue does not enumerate,
     * `probe:` a call beneath a listing or a cost test, which is no decision of the game's, and `other:` a row
     * that is no decision.
     */
    private String kind(String callback) {
        int paren = callback.indexOf('(');
        String name = paren < 0 ? callback : callback.substring(0, paren);
        if (V2Probe.on()) {
            return "probe:";
        }
        if (asks.atVoid()) {
            return "void_stock:";
        }
        if (asks.atFault()) {
            return "fault_stock:";
        }
        if (NO_DECISION.contains(name)) {
            return "other:";
        }
        return UNENUMERATED.contains(name) ? "coverage:" : "stock:";
    }

    /** Whether a callback is an ask of the seat's: not beneath a listing or a cost test. */
    private boolean live() {
        if (V2Probe.on()) {
            return false;
        }
        opening = 2;        // the engine's procedure is past the two choices an option carries
        return true;
    }

    // ------------------------------------------------------------------
    // priority and the action it opens

    /** A cheap reading of whether the game has moved: the draws of the random stream, the log, the stack and
     *  the turn's place. */
    private static long stamp(Game g) {
        long h = forge.util.MyRandom.callCount();
        h = h * 1000003L + g.getGameLog().size();
        h = h * 1000003L + g.getStack().size();
        h = h * 1000003L + g.getPhaseHandler().getTurn();
        h = h * 1000003L + (g.getPhaseHandler().getPhase() == null ? -1 : g.getPhaseHandler().getPhase().ordinal());
        return h;
    }

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        Game g = getGame();
        Player p = getPlayer();
        if (g.isGameOver()) {
            return null;
        }
        if (asks.lost()) {
            // the seat's server is lost and the game is void; an undo may have put the game's own flags back
            asks.endVoid();
            return null;
        }
        Proof pr = proof;
        if (pr != null) {
            pr.asked(g, p, again);
        }
        final boolean wasAgain = again;
        again = false;
        // The heuristic forgets its caches each time it takes priority, and they are one for the process. This
        // seat's heuristic never takes priority, so the seat forgets for it: a stock answer then reads nothing
        // older than the seat's last ask, as in a game of two heuristics.
        ai.getAi().forgetAtPriority();
        if (pending != null) {
            count("choice_not_played");
            pending = null;
        }
        if (streak > STREAK) {
            // the seat is a person's to the engine, whose own guard of a runaway priority loop is the AI's alone
            g.setAnvilCapReason("loop");
            V2Frame.loop(g, "chooseSpellAbilityToPlay()", streak);
            g.setGameOver(GameEndReason.Draw);
            return null;
        }
        // After an undone action the seat is asked the question it was asked before, less the refused
        // continuation: the game is what it was, so what was listed then is what may be played now. A second
        // listing would be the same list at the cost of ability ids and timestamps the first play never used.
        if (!(wasAgain && listed != null && stamp == stamp(g))) {
            if (wasAgain) {
                count("relisted_after_undo");
            }
            listedObs = V2Frame.snapshot(g);
            List<V2Opt.Built> all = V2Opt.listingAll(g, p);
            listed = new ArrayList<>();
            for (V2Opt.Built b : all) {
                if (b.shut == null) {
                    listed.add(b);
                }
            }
            if (AUDIT > 0 && !wasAgain && ++priorityAsks % AUDIT == 0) {
                audit(g, p, all);
                if (g.isGameOver()) {
                    return null;
                }
            }
            stamp = stamp(g);
        }
        String obs = listedObs;
        List<V2Opt.Built> opts = new ArrayList<>();
        for (V2Opt.Built b : listed) {
            if (!closed.contains(b.sameAs())) {
                opts.add(b);
            }
        }
        asked = answerer.save();
        V2Ask a = new V2Ask("chooseSpellAbilityToPlay()", "one");
        a.priority = true;
        a.obs = obs;
        a.by = answerer.by();
        a.opts.add(V2Opt.lit("pass"));
        for (V2Opt.Built b : opts) {
            a.opts.add(b.json());
        }
        int pick = 0;
        // A fixed stop: the ask is written with what it offered and answered with the pass, and the answerer is
        // not asked. An ask that follows a refused action continues one that was put, so it is put.
        a.stop = !opts.isEmpty() && !wasAgain && V2Stops.at(g, p) && !share.put();
        // the ask is written before it is put: the wire sends the answerer's server the frame's own record
        long s = V2Frame.ask(g, p, a);
        if (!opts.isEmpty() && !a.stop) {
            List<Integer> got = answerer.answer(g, p, a, s);
            if (got != null) {
                pick = got.get(0);
                a.logp = answerer.logp();
                a.temp = answerer.temp();
                a.greedy = answerer.greedy();
            } else if (asks.lost()) {
                asks.endVoid();
                return null;
            } else {
                a.by = "fault";
                a.why = answerer.fault() == null ? "invalid_reply" : answerer.fault();
                pick = stockPriority(g, p, opts, a.why);
            }
        }
        V2Frame.answer(g, s, a, List.of(pick), null);
        if (pick == 0) {
            V2Frame.passed(g, p, !a.forced);
            listed = null;
            closed.clear();
            streak = 0;
            return null;
        }
        pending = opts.get(pick - 1);
        List<SpellAbility> out = new ArrayList<>();
        out.add(pending.way.base);
        return out;
    }

    /**
     * The stock answer of a priority ask the answerer did not answer (contracts 2.2.3): the heuristic's own
     * choice, once, where it is one of the options the seat was offered, and the pass where the heuristic passes
     * or picks what the ask does not offer (a mana ability, a play the listing closed or the engine refused
     * earlier at this priority). The option is then played as any option of the seat's is, through the engine's
     * procedure under a mark. Returns the pick's place in the ask.
     */
    private int stockPriority(Game g, Player p, List<V2Opt.Built> opts, String why) {
        count("fault:chooseSpellAbilityToPlay():" + why);
        List<SpellAbility> chosen = null;
        try {
            chosen = asks.asFault(() -> stock("chooseSpellAbilityToPlay()", () -> {
                V2Probe.enterAll();     // the heuristic's own deliberation asks nothing
                try {
                    return ai.chooseSpellAbilityToPlay();
                } finally {
                    V2Probe.exitAll();
                }
            }));
        } catch (RuntimeException e) {
            count("fault_stock_threw:" + e.getClass().getSimpleName());
        }
        SpellAbility sa = chosen == null || chosen.isEmpty() ? null : chosen.get(0);
        if (sa == null) {
            return 0;
        }
        int at = V2Opt.indexOf(g, p, opts, sa);
        if (at < 0) {
            count("fault_pick_not_offered");
            return 0;
        }
        return at + 1;
    }

    @Override
    public boolean playChosenSpellAbility(SpellAbility sa) {
        Game g = getGame();
        Player p = getPlayer();
        V2Opt.Built opt = pending;
        pending = null;
        if (opt == null || opt.way.base != sa) {
            // the engine plays what a priority answer chose and nothing else
            count("play_without_choice");
            return false;
        }
        streak++;
        if (sa.isLandAbility()) {
            // a land play asks nothing and cannot be refused once the play test passes: no mark
            V2Frame.openAction(g, p, true);
            boolean ok = PlaySpellAbility.playSpellAbility(this, p, sa);
            V2Frame.closeAction(g, true, null);
            listed = null;
            closed.clear();
            return ok;
        }
        Proof pr = proof;
        final int how = pr == null ? Proof.MARK : pr.marking(g, p, sa, opt.sameAs());
        if (how == Proof.SKIP) {
            // the frame holds it as it holds a refused action, so the two arms write frames of one shape
            V2Frame.openAction(g, p, true);
            V2Frame.closeAction(g, false, "skipped");
            answerer.restore(asked);
            closed.add(opt.sameAs());
            again = true;
            return false;
        }
        final boolean take = how == Proof.MARK || how == Proof.MARK_UNDO;
        final long t0 = TRACE ? System.nanoTime() : 0;
        AnvilUndo.Mark mark = take ? AnvilUndo.mark(g) : null;
        final long markNs = TRACE ? System.nanoTime() - t0 : 0;
        if (take && mark == null) {
            // no mark, no action: the option is closed and the seat is asked again, as after a refusal, with
            // nothing played and the answerer as it was before the ask
            count("mark_failed");
            V2Frame.openAction(g, p, true);
            V2Frame.closeAction(g, false, "mark_failed");
            answerer.restore(asked);
            closed.add(opt.sameAs());
            again = true;
            if (pr != null) {
                pr.marked(g);
                pr.undone(g, p, opt.sameAs(), "mark_failed", false, true);
            }
            return false;
        }
        if (take && pr != null) {
            pr.marked(g);
        }
        if (TRACE && take && ++marks % 50 == 1) {
            System.err.println("[v2-controller] mark " + marks + " holds " + mark.objectCount() + " objects, turn "
                    + g.getPhaseHandler().getTurn() + ", cards in game " + g.getCardsInGame().size() + ", ms "
                    + markNs / 1000000);
        }
        Object tracker = take ? V2Frame.mark(g) : null;
        V2Frame.openAction(g, p, true);
        open = opt;
        opening = 0;
        last = null;
        calls = 0;
        injected = false;
        String why = null;
        boolean ok = false;
        try {
            ok = how != Proof.MARK_UNDO && PlaySpellAbility.playSpellAbility(this, p, sa);
            if (!ok) {
                why = "refused after " + (last == null ? "no callback" : last.substring(0, last.indexOf('(')));
            } else if (take && pr != null && pr.stood(g, p)) {
                ok = false;
                injected = true;
                why = "injected at the end";
            }
        } catch (Refused e) {
            why = e.getMessage();
        } catch (RuntimeException e) {
            Refused inner = refusedBeneath(e);
            if (inner != null) {
                // the engine caught the refusal on its way and threw its own over it (GameAction.moveTo)
                why = inner.getMessage();
            } else {
                why = "threw:" + e.getClass().getSimpleName();
                count("action_threw:" + e.getClass().getSimpleName());
                // a fault of the engine or the heuristic beneath the cast: the action is undone as a refusal is,
                // the fault is counted by its class, and its first stacks are printed whatever the flags
                if (traced++ < (TRACE ? 25 : 3)) {
                    System.err.println("[v2-controller] action threw, undone as a refusal: " + sa.getHostCard() + " | "
                            + sa);
                    e.printStackTrace();
                }
            }
        } finally {
            open = null;
            if (stockDepth != 0) {
                stockDepth = 0;
                p.dangerouslySetController(this);
            }
        }
        if (ok) {
            V2Frame.closeAction(g, true, null);
            listed = null;
            closed.clear();
            if (pr != null) {
                pr.committed(g, p);
            }
            return true;
        }
        if (!take) {
            // an oracle run met a refusal the run it follows did not: there is no mark to go back to
            count("oracle_refused");
            V2Frame.closeAction(g, false, why);
            g.setAnvilCapReason("undo_void");
            g.setGameOver(GameEndReason.Draw);
            return false;
        }
        V2Frame.beforeUndo(g);
        boolean clean = AnvilUndo.undo(mark);
        V2Frame.afterUndo(g, tracker);
        answerer.restore(asked);        // as it was before the priority ask was answered
        count("undo");
        // by what it followed, so that what the listing's tests left open and the engine refused is sized (O-072)
        count("undone:" + (why == null ? "null" : why.startsWith("refused after ") ? why.substring(14)
                : why.startsWith("threw:") ? "threw" : why.startsWith("injected") ? "injected" : "other"));
        V2Frame.closeAction(g, false, why);
        if (pr != null) {
            pr.undone(g, p, opt.sameAs(), why, injected, clean);
        }
        if (!clean) {
            // the game is not what it was at the mark: it is void (the limit is the plan's hold condition)
            count("undo_void");
            g.setAnvilCapReason("undo_void");
            g.setGameOver(GameEndReason.Draw);
            return false;
        }
        closed.add(opt.sameAs());
        again = true;
        return false;
    }

    // ------------------------------------------------------------------
    // the audit of the listing's two tests (O-072; contracts 2.4.4 and 2.4.6)

    /** At every nth priority ask of the seat, each option the engine's play test passes is tried (0: never). */
    private static final int AUDIT = Integer.getInteger("anvil.v2.check.audit", 0);
    /** The most options tried at one ask. */
    private static final int AUDIT_MAX = Integer.getInteger("anvil.v2.check.audit.max", 32);
    private static int unsoundPrinted;
    /** How many open options the heuristic could not pay for are printed, for reading why. */
    private static final int AUDIT_PRINT = Integer.getInteger("anvil.v2.check.audit.print", 0);
    private static int openPrinted;
    private int priorityAsks;

    /**
     * Tries every option of a listing, those its tests closed among them, and counts each verdict against what
     * came of the option. A trial is the contracts' cross-check: the game is marked, the option is played through
     * the engine's own procedure with the heuristic answering every callback and paying, what came of it is read,
     * and the game is put back to the mark. It runs as a probe, so nothing of it is written and no ask is put.
     * `audit:<verdict>><outcome>` crosses the two; a closed option that stood is a fault of the test that closed
     * it, and is printed. The ask is counted by whether any option stood and whether any was open.
     */
    private void audit(Game g, Player p, List<V2Opt.Built> all) {
        int stood = 0;
        int open = 0;
        int unsound = 0;
        int tried = 0;
        for (V2Opt.Built o : all) {
            if (o.way.base.isLandAbility()) {
                stood++;
                open++;
                continue;
            }
            if (tried++ >= AUDIT_MAX) {
                count("audit_capped");
                return;         // an ask not tried whole is not counted as an ask
            }
            String outcome = trial(g, p, o);
            if (g.isGameOver()) {
                return;
            }
            count("audit:" + (o.shut == null ? "open" : o.shut) + ">" + outcome);
            if (o.shut == null) {
                open++;
                // an open option the heuristic could not pay for, by why the bound did not close it
                if (outcome.equals("pay")) {
                    count("audit_open_unpaid:" + (o.pay == null ? "off" : o.pay.open == null ? "bound"
                            : o.pay.open));
                }
                if ((outcome.equals("pay") && o.pay != null && o.pay.open == null || outcome.equals("announce"))
                        && openPrinted++ < AUDIT_PRINT) {
                    System.err.println("[v2-check] OPEN_REFUSED " + outcome + " | " + o.way.base.getHostCard() + " | "
                            + V2Opt.trunc(String.valueOf(o.sa)).replace('\n', ' ') + " | cost " + o.cost + " | need "
                            + (o.pay == null ? -1 : o.pay.need) + " have " + (o.pay == null ? -1 : o.pay.have)
                            + " reach " + (o.pay == null ? -1 : o.pay.reach) + " | turn "
                            + g.getPhaseHandler().getTurn() + " " + g.getPhaseHandler().getPhase() + " | pool "
                            + p.getManaPool().totalMana() + " | untapped "
                            + p.getCardsIn(forge.game.zone.ZoneType.Battlefield).stream()
                                    .filter(c -> !c.isTapped() && !c.getManaAbilities().isEmpty())
                                    .map(Card::getName).collect(java.util.stream.Collectors.toList()));
                }
            }
            if (outcome.equals("stood")) {
                stood++;
                if (o.shut != null) {
                    unsound++;
                    if (unsoundPrinted++ < 60) {
                        System.err.println("[v2-check] UNSOUND " + o.shut + " | " + o.way.base.getHostCard() + " | "
                                + V2Opt.trunc(String.valueOf(o.sa)).replace('\n', ' ') + " | cost " + o.cost + " | need "
                                + (o.pay == null ? -1 : o.pay.need) + " have " + (o.pay == null ? -1 : o.pay.have)
                                + " | turn " + g.getPhaseHandler().getTurn() + " " + g.getPhaseHandler().getPhase()
                                + " | pool " + p.getManaPool().totalMana());
                    }
                }
            }
        }
        count("audit_asks");
        count(stood == 0 ? "audit_ask:nothing_stands" : "audit_ask:something_stands");
        count(open == 0 ? "audit_ask:nothing_open" : "audit_ask:something_open");
        if (stood == 0 && open > 0) {
            count("audit_ask:kept_from_forced");
        }
        if (unsound > 0) {
            count("audit_ask:unsound");
        }
    }

    /** One option played under a mark with the heuristic answering, read, and undone: "stood", or the callback
     *  the refusal followed ("pay", "tgt", "announce", "cost", "none", "other"), or "threw". */
    private String trial(Game g, Player p, V2Opt.Built opt) {
        AnvilUndo.Mark mark = AnvilUndo.mark(g);
        if (mark == null) {
            count("audit_mark_failed");
            return "nomark";
        }
        Object tracker = V2Frame.mark(g);
        Object ans = answerer.save();
        String out;
        V2Probe.enter();
        open = opt;
        opening = 0;
        last = null;
        calls = 0;
        injected = true;        // the undo point's proof injects nothing into a trial
        try {
            boolean ok = PlaySpellAbility.playSpellAbility(this, p, opt.way.base);
            if (ok) {
                out = "stood";
            } else if (last == null) {
                out = "none";
            } else {
                String name = last.substring(0, last.indexOf('('));
                out = name.equals("payManaCost") || name.equals("applyManaToCost") ? "pay"
                        : name.equals("chooseTargetsFor") ? "tgt"
                        : name.equals("announceRequirements") ? "announce"
                        : name.startsWith("cost:") ? "cost" : "other";
            }
        } catch (Refused e) {
            out = "other";
        } catch (RuntimeException e) {
            out = refusedBeneath(e) != null ? "other" : "threw";
        } finally {
            open = null;
            injected = false;
            if (stockDepth != 0) {
                stockDepth = 0;
                p.dangerouslySetController(this);
            }
            V2Probe.exit();
        }
        V2Frame.beforeUndo(g);
        boolean clean = AnvilUndo.undo(mark);
        V2Frame.afterUndo(g, tracker);
        answerer.restore(ans);
        if (!clean) {
            count("undo_void");
            g.setAnvilCapReason("undo_void");
            g.setGameOver(GameEndReason.Draw);
            return "void";
        }
        return out;
    }

    private static Refused refusedBeneath(Throwable e) {
        for (Throwable t = e.getCause(); t != null && t != t.getCause(); t = t.getCause()) {
            if (t instanceof Refused) {
                return (Refused) t;
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // the choices an option of the listing already carries

    @Override
    public SpellAbility getAbilityToPlay(Card hostCard, List<SpellAbility> abilities,
            forge.util.ITriggerEvent triggerEvent) {
        V2Opt.Built o = open;
        if (o != null && opening == 0 && stockDepth == 0) {
            opening = 1;
            if (abilities.size() != o.way.adds) {
                throw new Refused("additional_costs_changed");
            }
            return abilities.get(o.way.add);
        }
        if (!live()) {
            return super.getAbilityToPlay(hostCard, abilities, triggerEvent);
        }
        return asks.getAbilityToPlay(abilities, () -> super.getAbilityToPlay(hostCard, abilities, triggerEvent));
    }

    @Override
    public List<OptionalCostValue> chooseOptionalCosts(SpellAbility choosen, List<OptionalCostValue> optionalCostValues) {
        V2Opt.Built o = open;
        if (o != null && opening == 1 && stockDepth == 0) {
            opening = 2;
            List<OptionalCostValue> out = new ArrayList<>();
            for (OptionalCostValue v : optionalCostValues) {
                if (o.way.optional.contains(v.getType())) {
                    out.add(v);
                }
            }
            if (out.size() != o.way.optional.size()) {
                throw new Refused("optional_costs_changed");
            }
            return out;
        }
        return super.chooseOptionalCosts(choosen, optionalCostValues);
    }

    @Override
    public forge.game.cost.CostDecisionMakerBase getCostDecisionMaker(Player player, SpellAbility ability,
            boolean effect, String orString) {
        // the heuristic's maker decides later, when the engine pays each part: each decision takes the road
        forge.game.cost.CostDecisionMakerBase maker = stock("getCostDecisionMaker(Player,SpellAbility,boolean,String)",
                () -> ai.getCostDecisionMaker(player, ability, effect, orString));
        return new V2Costs(this, player, effect, ability, ability.getHostCard(), maker);
    }

    // ------------------------------------------------------------------
    // the asks (V2Asks builds each; the stock answer is this controller's own)

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        if (!live()) {
            return super.mulliganKeepHand(firstPlayer, cardsToReturn);
        }
        return asks.mulliganKeepHand(() -> super.mulliganKeepHand(firstPlayer, cardsToReturn));
    }

    @Override
    public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options,
            Card cardToShow, Map<String, Object> params) {
        if (!live()) {
            return super.confirmAction(sa, mode, message, options, cardToShow, params);
        }
        return asks.confirmAction(sa, mode, () -> super.confirmAction(sa, mode, message, options, cardToShow, params));
    }

    @Override
    public boolean confirmTrigger(WrappedAbility wrapper) {
        if (!live()) {
            return super.confirmTrigger(wrapper);
        }
        return asks.confirmTrigger(wrapper, () -> super.confirmTrigger(wrapper));
    }

    @Override
    public boolean confirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA,
            GameEntity affected, String question) {
        if (!live()) {
            return super.confirmReplacementEffect(replacementEffect, effectSA, affected, question);
        }
        return asks.confirmReplacementEffect(effectSA,
                () -> super.confirmReplacementEffect(replacementEffect, effectSA, affected, question));
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultVal) {
        if (!live()) {
            return super.chooseBinary(sa, question, kindOfChoice, defaultVal);
        }
        return asks.chooseBinary(false, sa, kindOfChoice, () -> super.chooseBinary(sa, question, kindOfChoice, defaultVal));
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Map<String, Object> params) {
        if (!live()) {
            return super.chooseBinary(sa, question, kindOfChoice, params);
        }
        return asks.chooseBinary(true, sa, kindOfChoice, () -> super.chooseBinary(sa, question, kindOfChoice, params));
    }

    @Override
    public boolean willPutCardOnTop(Card c) {
        if (!live()) {
            return super.willPutCardOnTop(c);
        }
        return asks.willPutCardOnTop(c, () -> super.willPutCardOnTop(c));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        if (!live()) {
            return super.chooseNumber(sa, title, min, max);
        }
        return asks.chooseNumber(false, sa, min, max, () -> super.chooseNumber(sa, title, min, max));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max, Map<String, Object> params) {
        if (!live()) {
            return super.chooseNumber(sa, title, min, max, params);
        }
        return asks.chooseNumber(true, sa, min, max, () -> super.chooseNumber(sa, title, min, max, params));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, List<Integer> options, Player relatedPlayer) {
        if (!live()) {
            return super.chooseNumber(sa, title, options, relatedPlayer);
        }
        return asks.chooseNumber(sa, options, () -> super.chooseNumber(sa, title, options, relatedPlayer));
    }

    @Override
    public int chooseNumberForKeywordCost(SpellAbility sa, Cost cost, KeywordInterface keyword, String prompt, int max) {
        if (!live()) {
            return super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max);
        }
        return asks.chooseNumberForKeywordCost(sa, cost, max,
                () -> super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max));
    }

    @Override
    public Player chooseStartingPlayer(boolean isFirstGame) {
        if (!live()) {
            return super.chooseStartingPlayer(isFirstGame);
        }
        return asks.chooseStartingPlayer(() -> super.chooseStartingPlayer(isFirstGame));
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal,
            SpellAbility sa, String title, boolean isOptional, Player targetedPlayer, Map<String, Object> params) {
        if (!live()) {
            return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params);
        }
        return asks.chooseSingleEntityForEffect(optionList, delayedReveal, sa, isOptional,
                () -> super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer,
                        params));
    }

    @Override
    public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
            CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
        if (!live()) {
            return super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt,
                    isOptional, decider);
        }
        return asks.chooseSingleCardForZoneChange(sa, fetchList, delayedReveal, isOptional,
                () -> super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt,
                        isOptional, decider));
    }

    @Override
    public SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
            Map<String, Object> params) {
        if (!live()) {
            return super.chooseSingleSpellForEffect(spells, sa, title, params);
        }
        return asks.chooseSingleSpellForEffect(spells, sa, () -> super.chooseSingleSpellForEffect(spells, sa, title, params));
    }

    @Override
    public ReplacementEffect chooseSingleReplacementEffect(List<ReplacementEffect> possibleReplacers) {
        if (!live()) {
            return super.chooseSingleReplacementEffect(possibleReplacers);
        }
        return asks.chooseSingleReplacementEffect(possibleReplacers,
                () -> super.chooseSingleReplacementEffect(possibleReplacers));
    }

    @Override
    public StaticAbility chooseSingleStaticAbility(List<StaticAbility> possibleStatics) {
        if (!live()) {
            return super.chooseSingleStaticAbility(possibleStatics);
        }
        return asks.chooseSingleStaticAbility(possibleStatics, () -> super.chooseSingleStaticAbility(possibleStatics));
    }

    @Override
    public byte chooseColor(String message, SpellAbility sa, ColorSet colors) {
        if (!live()) {
            return super.chooseColor(message, sa, colors);
        }
        return asks.chooseColor(sa, colors, () -> super.chooseColor(message, sa, colors));
    }

    @Override
    public byte chooseColorAllowColorless(String message, Card card, ColorSet colors) {
        if (!live()) {
            return super.chooseColorAllowColorless(message, card, colors);
        }
        return asks.chooseColorAllowColorless(card, colors, () -> super.chooseColorAllowColorless(message, card, colors));
    }

    @Override
    public ColorSet chooseColors(String message, SpellAbility sa, int min, int max, ColorSet options) {
        if (!live()) {
            return super.chooseColors(message, sa, min, max, options);
        }
        return asks.chooseColors(sa, min, max, options, () -> super.chooseColors(message, sa, min, max, options));
    }

    @Override
    public CounterType chooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        if (!live()) {
            return super.chooseCounterType(options, sa, prompt, params);
        }
        return asks.chooseCounterType(options, sa, () -> super.chooseCounterType(options, sa, prompt, params));
    }

    @Override
    public String chooseSomeType(String kindOfType, SpellAbility sa, Collection<String> validTypes, boolean isOptional) {
        if (!live()) {
            return super.chooseSomeType(kindOfType, sa, validTypes, isOptional);
        }
        return asks.chooseSomeType(sa, validTypes, () -> super.chooseSomeType(kindOfType, sa, validTypes, isOptional));
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        if (!live()) {
            return super.tuckCardsViaMulligan(hand, cardsToReturn);
        }
        return asks.tuckCardsViaMulligan(hand, cardsToReturn, () -> super.tuckCardsViaMulligan(hand, cardsToReturn));
    }

    @Override
    public <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max,
            DelayedReveal delayedReveal, SpellAbility sa, String title, Player targetedPlayer, Map<String, Object> params) {
        if (!live()) {
            return super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params);
        }
        return asks.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa,
                () -> super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params));
    }

    @Override
    public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min,
            int max, boolean isOptional, Map<String, Object> params) {
        if (!live()) {
            return super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        }
        return asks.chooseCardsForEffect(sourceList, sa, min, max, isOptional,
                () -> super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection validCards, int min,
            int max, DelayedReveal delayedReveal) {
        if (!live()) {
            return super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal);
        }
        return asks.chooseCardsToDiscardFrom(sa, validCards, min, max, delayedReveal,
                () -> new CardCollection(super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal)));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        if (!live()) {
            return super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
        }
        return asks.chooseCardsToDiscardToMaximumHandSize(numDiscard,
                () -> super.chooseCardsToDiscardToMaximumHandSize(numDiscard));
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets,
            String message) {
        if (!live()) {
            return super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        }
        return asks.choosePermanentsToSacrifice(sa, min, max, validTargets,
                () -> super.choosePermanentsToSacrifice(sa, min, max, validTargets, message));
    }

    @Override
    public List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
            int num, Map<String, Object> params) {
        if (!live()) {
            return super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params);
        }
        return asks.chooseSpellAbilitiesForEffect(spells, sa, num,
                () -> super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params));
    }

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num,
            boolean allowRepeat) {
        if (!live()) {
            return super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
        }
        return asks.chooseModeForAbility(sa, possible, min, num, allowRepeat,
                () -> super.chooseModeForAbility(sa, possible, min, num, allowRepeat));
    }

    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        if (!live()) {
            return super.orderSimultaneousSa(activePlayerSAs);
        }
        return asks.orderSimultaneousSa(activePlayerSAs, () -> super.orderSimultaneousSa(activePlayerSAs));
    }

    @Override
    public CardCollectionView orderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
        if (!live()) {
            return super.orderMoveToZoneList(cards, destinationZone, source);
        }
        return asks.orderMoveToZoneList(cards, source, () -> super.orderMoveToZoneList(cards, destinationZone, source));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN) {
        if (!live()) {
            return super.arrangeForScry(topN);
        }
        return asks.arrangeForScry(topN, () -> super.arrangeForScry(topN));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN) {
        if (!live()) {
            return super.arrangeForSurveil(topN);
        }
        return asks.arrangeForSurveil(topN, () -> super.arrangeForSurveil(topN));
    }

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        if (!live()) {
            super.declareAttackers(attacker, combat);
            return;
        }
        asks.declareAttackers(attacker, combat, () -> super.declareAttackers(attacker, combat));
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        if (!live()) {
            super.declareBlockers(defender, combat);
            return;
        }
        asks.declareBlockers(defender, combat, () -> super.declareBlockers(defender, combat));
    }

    // ------------------------------------------------------------------
    // what the seat is shown

    @Override
    public void reveal(CardCollectionView cards, ZoneType zone, Player owner, String messagePrefix, boolean addSuffix) {
        if (V2Frame.on(getGame())) {
            asks.shown(V2Asks.<Card>list(cards), zone, asks.seat(owner), "reveal");
        }
        // the heuristic is told as well: it still answers targets and payment for the seat, from its memory
        super.reveal(cards, zone, owner, messagePrefix, addSuffix);
    }

    @Override
    public void reveal(List<CardView> cards, ZoneType zone, PlayerView owner, String messagePrefix, boolean addSuffix) {
        if (V2Frame.on(getGame())) {
            List<Card> found = new ArrayList<>();
            for (CardView cv : cards) {
                Card c = getGame().findByView(cv);
                if (c != null) {
                    found.add(c);
                }
            }
            int o = -1;
            List<Player> ps = getGame().getRegisteredPlayers();
            for (int i = 0; i < ps.size(); i++) {
                if (ps.get(i).getView() == owner) {
                    o = i;
                }
            }
            asks.shown(found, zone, o, "reveal");
        }
        super.reveal(cards, zone, owner, messagePrefix, addSuffix);
    }

    @Override
    public void notifyOfValue(SpellAbility saSource, GameObject realtedTarget, String value) {
        if (V2Frame.on(getGame())) {
            Card host = saSource == null ? null : saSource.getHostCard();
            V2Frame.value(getGame(), asks.seat(getPlayer()), host == null ? -1 : host.getId(), value);
        }
        super.notifyOfValue(saSource, realtedTarget, value);
    }

    // ------------------------------------------------------------------
    // what the bare controller leaves to its subclasses beside the decisions

    @Override
    public void resetAtEndOfTurn() {
        ai.resetAtEndOfTurn();      // the heuristic's memory of the turn, kept in step for the calls it answers
    }
}
