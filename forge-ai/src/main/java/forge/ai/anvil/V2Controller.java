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
 * option stays open less its failed prefix (interface version 6, point 1; {@link V2Excl}): the asks the same
 * answers reach carry the excluded answers in `out`. The option closes for the window where no continuation is
 * left, or at its third refused prefix, which is a truncation the priority asks after it name.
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

        /** With THROW or CANCEL at the opening of a step of the seat's own: only where the step puts an ask. A step
         *  that puts none is passed over, the plan is not spent, and the proof is asked again at the callbacks that
         *  follow. An arm aimed at a kind of ask plans so, since most steps of a kind ask nothing (a cost part that
         *  is a tap). */
        int ASKED = 4;

        /** A callback inside the open action, numbered from 1: what to inject there. */
        int inject(Game g, int ordinal, String callback, boolean cancellable);

        /** A plan given with ASKED met a step of `callback` that put no ask: nothing was injected, and the plan is
         *  the proof's to give again. */
        default void passed(Game g, String callback) {
        }

        /** A planned refusal at a callback of the seat's own lands (interface version 6, point 13). `mode` is THROW
         *  or CANCEL and `callback` is where it was planned. `answered` is the callback of the ask the seat
         *  answered before it landed, the first since it was planned; null where the step put no ask. `at` is
         *  where it landed. A throw that follows an answer lands when the game has gone on from that answer: at the
         *  next callback the action reaches, by its name, or at "the action's end" where it reaches none. A cancel
         *  is the step's own result and lands at "the step's end", as does a throw at a step that put no ask. */
        default void landed(Game g, int mode, String callback, String answered, String at) {
        }

        /** The action stood: the engine took it whole, with every cost paid. True refuses it all the same, an
         *  injection at the end, so that an undo is read after everything an action can do has been done. */
        boolean stood(Game g, Player p);

        /** An action was refused and undone: which continuation, by an injection or not, and whether the undo
         *  wrote everything back. Its failed prefix is excluded either way, so the play that follows an undo is
         *  never the play that was undone. */
        void undone(Game g, Player p, String option, String why, boolean injected, boolean clean);

        /** The refusal just undone, as the option's failed prefixes hold it (interface version 6, point 1): what an
         *  oracle run hands back through {@link #skipped} for the same attempt. */
        default void refusal(String option, String refusal) {
        }

        /** The refusal of the attempt just skipped (SKIP), as {@link #refusal} was given it in the run the oracle
         *  follows; null where that run gave none, and the option is then closed. */
        default String skipped(String option) {
            return null;
        }

        void committed(Game g, Player p);

        /**
         * The proof's record of where a planned refusal landed (interface version 6, point 13; registry O-192), as the
         * keys of its `at` lines; scripts/b1_ctl_proof_report.py reads them. A refusal the controller reported
         * ({@code landed}) was planned at a step of the seat's own or at an ask of it:
         * "after CB" is a throw that followed the seat's answer to an ask of CB and landed when the game had gone on
         * from it, with "landed at NAME" the callback it landed at or "landed at the action's end";
         * "cancel after CB" is a cancel given at the end of a step whose ask of CB was written and answered;
         * "no ask before throw CB" and "no ask before cancel CB" are those at a step of CB that put no ask.
         * A refusal the controller did not report was thrown or returned at a callback the heuristic answers.
         */
        static java.util.List<String> landing(final int mode, final String planned, final boolean landed, final String after,
                final String at) {
            final java.util.List<String> keys = new java.util.ArrayList<>();
            if (!landed) {
                return keys;
            }
            final boolean thrown = mode == THROW;
            if (after == null) {
                keys.add("no ask before " + (thrown ? "throw " : "cancel ") + planned);
            } else if (thrown) {
                keys.add("after " + after);
                keys.add("landed at " + (at.indexOf('(') < 0 ? at : at.substring(0, at.indexOf('('))));
            } else {
                keys.add("cancel after " + after);
            }
            return keys;
        }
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
    /** The options closed for the window, by option identity: every continuation excluded, or closed whole at the
     *  third refused prefix (interface version 6, point 1). */
    private final Set<String> closed = new HashSet<>();
    /** Of {@link #closed}, those closed short of the soundness rule: a priority ask names them in its `trunc`. */
    private final Set<String> truncated = new HashSet<>();
    /** The failed prefixes of each option refused in the window, by option identity. */
    private final java.util.Map<String, V2Excl> excl = new java.util.HashMap<>();
    /** The refused prefixes after which an option closes whole for the window (the user, 12-20). */
    static final int CLOSE_AFTER = Integer.getInteger("anvil.v2.refusals", 3);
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
        this.ai = new CensusPlayerController(game, p, lp);
        this.answerer = answerer;
        this.asks = new V2Asks(this, answerer);
        this.asks.before = this::atAsk;
        this.asks.after = this::injectAfterAsk;
    }

    /** An ask of the seat's own is put inside the open action: what a refusal of it is counted after. A throw of
     *  the proof's that waits on an answer lands here, at the next ask the action reaches. */
    private void atAsk(String callback, boolean choice) {
        if (open != null && stockDepth == 0) {
            landWaiting(callback, true);
            last = callback;
        }
    }

    /** The undo point's proof injects at the seat's own asks inside an open action as it does at the heuristic's
     *  callbacks (O-167): a throw there unwinds the engine's procedure from inside a step the model answers. It
     *  is planned once the ask is written and answered and lands when the game has gone on from the answer
     *  (interface version 6, point 13; registry O-192): at the first callback the action reaches once the answer
     *  is applied ({@link #landWaiting}), or at the action's end. A throw inside the ask's own put came before
     *  the engine had the answer, so the undo was read with nothing of the step applied. A refusal planned at the callback that opens the step
     *  ({@link #step}) takes its answer here, at the step's first ask. An ask has no cancel of its own to
     *  inject. */
    private void injectAfterAsk(String callback, boolean choice) {
        Proof pr = proof;
        if (pr == null || open == null || stockDepth != 0 || V2Probe.on()) {
            return;
        }
        if (armed != null) {
            if (answered == null) {
                answered(callback);
            }
            return;
        }
        if (choice && !injected && (pr.inject(getGame(), ++calls, callback, false) & ~Proof.ASKED) == Proof.THROW) {
            injected = true;
            armed = callback;
            armedMode = Proof.THROW;
            armedStep = 0;
            answered(callback);
        }
    }

    /** The waiting refusal has its answer: the ask of `callback`, taken in the innermost open step. */
    private void answered(String callback) {
        answered = callback;
        answeredIn = steps;
        answeredBetween = between;
    }

    /** A refusal the proof planned that has not landed: the callback it was planned at; null when none waits. */
    private String armed;
    /** Its kind, Proof.THROW or Proof.CANCEL. */
    private int armedMode;
    /** The step it was planned at the opening of, by its depth; 0 where it was planned at an ask. */
    private int armedStep;
    /** Whether it was planned for a step that puts an ask alone (Proof.ASKED). */
    private boolean armedIfAsked;
    /** The callback of the first ask the seat answered since it was planned; null while there is none. */
    private String answered;
    /** The depth of the step that answer was taken in, while that step is open; 0 once it has ended, and where
     *  the ask was put in no step. */
    private int answeredIn;
    /** Whether that step applies each answer before its next ask. */
    private boolean answeredBetween;
    /** The steps of the seat's own that are open inside the action, counted while the proof is on. */
    private int steps;
    /** Whether the innermost open step applies each answer before it puts its next ask: a payment plays the
     *  source the seat chose before it asks for the next. A cost part or a targeting node gives its answers to the
     *  engine when the step ends. */
    private boolean between;

    /** The waiting throw lands at `at`. */
    private void land(String at) {
        String planned = armed;
        String after = answered;
        armed = null;
        answered = null;
        Proof pr = proof;
        if (pr != null) {
            pr.landed(getGame(), Proof.THROW, planned, after, at);
        }
        asks.injected();
        throw new Refused("injected throw at " + planned + (after == null ? " at the step's end, which put no ask"
                : " after the answer to " + after + ", landed at " + at));
    }

    /**
     * A callback the open action reaches, an ask of the seat's own (`ask`) or another: a throw that waits on an
     * answer it has lands now where the answer is applied. It is applied once the step it was taken in has ended,
     * since the engine acts on a step's result when the step returns (a cost part is paid, a target is set). Inside
     * that step it is applied at the step's own next ask where the step applies answers between its asks (a
     * payment's next source ask follows the play of the source chosen). A callback beneath that step is part of
     * applying the answer (the cost of the mana ability a payment plays) and the throw waits past it. An ask put in
     * no step is the engine's own, and the next callback follows it.
     */
    private void landWaiting(String callback, boolean ask) {
        if (armed == null || armedMode != Proof.THROW || answered == null || open == null || stockDepth != 0
                || V2Probe.on()) {
            return;
        }
        if (answeredIn == 0 || (ask && answeredBetween && steps == answeredIn)) {
            land(callback);
        }
    }

    /**
     * A step of the seat's own that the engine reads a cancel from (a cost part declined, no number announced, no
     * target chosen, a payment given up), with the proof's injection at it (interface version 6, point 13). The
     * proof is given `callback`, the name the step's asks are filed under, so that the name it aims at an ask by
     * meets the step's opening, where a cancel can be planned as well as a throw. A cancel is `cancel` given in
     * place of the step's result at the step's end, so the step's asks are written and answered before it. A throw
     * waits for the step's first answered ask and lands once that answer is applied ({@link #landWaiting}); where
     * the step puts no ask it lands at the step's end, or is passed over where the proof planned it for a step that
     * asks (Proof.ASKED). `name` is what a refusal of the step is counted after, and
     * `applies` says whether the step applies each answer before its next ask.
     */
    private <T> T step(String name, String callback, T cancel, boolean applies, Supplier<T> body) {
        if (open != null && stockDepth == 0) {
            landWaiting(name, false);
            last = name;
        }
        Proof pr = proof;
        if (pr == null || open == null || stockDepth != 0 || V2Probe.on()) {
            return body.get();
        }
        final int mine = ++steps;
        if (!injected) {
            final int planned = pr.inject(getGame(), ++calls, callback, true);
            final int mode = planned & ~Proof.ASKED;
            if (mode == Proof.THROW || mode == Proof.CANCEL) {
                injected = true;
                armed = callback;
                armedMode = mode;
                armedStep = mine;
                armedIfAsked = (planned & Proof.ASKED) != 0;
                answered = null;
            }
        }
        final boolean outer = between;
        between = applies;
        T result;
        try {
            result = body.get();
        } finally {
            steps = mine - 1;
            between = outer;
            if (answeredIn == mine) {
                answeredIn = 0;     // the step the answer was taken in has ended
            }
        }
        if (armed == null || armedStep != mine || open == null) {
            return result;
        }
        if (answered == null && armedIfAsked) {
            // planned for a step that asks, and this one asked nothing: the plan goes on to the next callback
            armed = null;
            injected = false;
            pr.passed(getGame(), callback);
            return result;
        }
        if (armedMode == Proof.CANCEL) {
            String after = answered;
            armed = null;
            answered = null;
            pr.landed(getGame(), Proof.CANCEL, callback, after, "the step's end");
            asks.injected();
            return cancel;
        }
        if (answered == null) {
            land("the step's end");
        }
        armedStep = 0;      // the throw has its answer: it lands at the next callback, or at the action's end
        return result;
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
        if (stockDepth == 0 && asks.tape != null) {
            final String how = kind(callback);
            if (!how.equals("probe:") && !how.equals("other:")) {
                // a replay of the heuristic's action met a decision that is no ask of the seat's
                throw V2Tape.failed("unanswered", callback);
            }
        }
        if (stockDepth == 0) {
            if (open != null) {
                landWaiting(callback, false);
            }
            opening = 2;
            last = callback;
            count(kind(callback) + callback);
            Proof pr = proof;
            if (pr != null && open != null && !injected) {
                String name = callback.substring(0, callback.indexOf('('));
                boolean can = CANCEL.containsKey(name) || name.startsWith("cost:");   // no decision: a cancel
                int mode = pr.inject(g, ++calls, callback, can) & ~Proof.ASKED;
                if (mode == Proof.THROW) {
                    injected = true;
                    asks.injected();
                    throw new Refused("injected throw at " + callback);
                }
                if (mode == Proof.CANCEL && can) {
                    injected = true;
                    asks.injected();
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
            "helpPayForAssistSpell", "orderBlocker");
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
        Census.entered(getGame(), getPlayer(), "chooseSpellAbilityToPlay");
        Game g = getGame();
        Player p = getPlayer();
        stockPicked = false;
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
            window();       // the game is not what the exclusions were found on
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
        List<String> shut = null;
        for (V2Opt.Built b : listed) {
            if (!closed.contains(b.sameAs())) {
                opts.add(b);
            } else if (truncated.contains(b.sameAs())) {
                if (shut == null) {
                    shut = new ArrayList<>();
                }
                shut.add(b.json());
            }
        }
        asked = answerer.save();
        V2Ask a = new V2Ask("chooseSpellAbilityToPlay()", "one");
        a.priority = true;
        a.obs = obs;
        a.by = answerer.by();
        a.closed = shut;
        a.opts.add(V2Opt.lit("pass"));
        for (V2Opt.Built b : opts) {
            a.opts.add(b.json());
            if (b.way != null && b.way.costsCut) {
                a.trunc = "optional_costs";     // the menu is not every combination (O-168; Astra's review, 5d)
            }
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
                stockPicked = true;
                // the heuristic draws from the game's random stream, which an undo does not put back: the window
                // is stamped after it, so a refusal that follows keeps the window's exclusions (Neon's review of
                // the build, N11)
                stamp = stamp(g);
            }
        }
        V2Frame.answer(g, s, a, List.of(pick), null);
        if (pick == 0) {
            V2Frame.passed(g, p, !a.forced);
            listed = null;
            window();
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
        AnvilUndo.enter();
        try {
            return playChosen(sa);
        } finally {
            AnvilUndo.leave();
        }
    }

    /** The heuristic chose the option to be played, for a fault of the answerer. */
    private boolean stockPicked;

    private boolean playChosen(SpellAbility sa) {
        Census.entered(getGame(), getPlayer(), "playChosenSpellAbility", "sa", Census.str(sa));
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
        if (stockPicked) {
            undecided(sa, null);
        }
        if (sa.isLandAbility()) {
            // a land play asks nothing and cannot be refused once the play test passes: no mark
            V2Frame.openAction(g, p, true);
            boolean ok = PlaySpellAbility.playSpellAbility(this, p, sa);
            V2Frame.closeAction(g, ok, ok ? null : "refused");
            if (!ok) {
                count("land_refused");
            }
            listed = null;
            window();
            return ok;
        }
        Proof pr = proof;
        final int how = pr == null ? Proof.MARK : pr.marking(g, p, sa, opt.sameAs());
        if (how == Proof.SKIP) {
            // the frame holds it as it holds a refused action, so the two arms write frames of one shape
            V2Frame.openAction(g, p, true);
            V2Excl ex = scope(opt);
            ex.replay(pr.skipped(opt.sameAs()));
            V2Frame.closeRefused(g, "skipped", -1, refused(opt, ex));
            answerer.restore(asked);
            again = true;
            return false;
        }
        final boolean take = how == Proof.MARK || how == Proof.MARK_UNDO;
        final long t0 = TRACE ? System.nanoTime() : 0;
        AnvilUndo.Mark mark = take ? AnvilUndo.mark(g, opt.way.base) : null;   // the option's own ability is put back with the game (Astra's and Neon's reviews)
        final long markNs = TRACE ? System.nanoTime() - t0 : 0;
        if (take && mark == null) {
            // no mark, no action: the option is closed and the seat is asked again, as after a refusal, with
            // nothing played and the answerer as it was before the ask
            count("mark_failed");
            V2Frame.openAction(g, p, true);
            V2Frame.closeAction(g, false, "mark_failed");
            answerer.restore(asked);
            closed.add(opt.sameAs());
            truncated.add(opt.sameAs());        // closed short of the soundness rule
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
        V2Excl ex = scope(opt);
        ex.begin();
        V2Asks.Scope sc = asks.enter(ex);
        open = opt;
        opening = 0;
        last = null;
        calls = 0;
        injected = false;
        armed = null;
        answered = null;
        answeredIn = 0;
        steps = 0;
        between = false;
        String why = null;
        boolean ok = false;
        try {
            ok = how != Proof.MARK_UNDO && PlaySpellAbility.playSpellAbility(this, p, sa);
            if (!ok) {
                why = "refused after " + (last == null ? "no callback" : last.substring(0, last.indexOf('(')));
            } else if (armed != null && pr != null) {
                // the action stood with a throw waiting on its answer: it reached no callback after that answer,
                // so the throw lands here, with everything the answer led to done
                ok = false;
                why = "injected throw at " + armed + " after the answer to " + answered
                        + ", landed at the action's end";
                String planned = armed;
                armed = null;
                pr.landed(g, Proof.THROW, planned, answered, "the action's end");
            } else if (take && pr != null && pr.stood(g, p)) {
                ok = false;
                injected = true;
                why = "injected at the end";
            } else if (take && pr == null && V2Judge.plant("exhaust") && ++plantedStood % 5 == 0) {
                ok = false;         // planted: an action that stood is called refused, and its option exhausted
                count("planted_refusal");
                why = "planted at the end";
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
            sc.close();
            open = null;
            if (armed != null) {
                // the engine refused the action, or it threw, before the planned refusal landed: the refusal is
                // the game's own and is counted so
                armed = null;
                injected = false;
                count("inject_unlanded");
            }
            answered = null;
            if (stockDepth != 0) {
                stockDepth = 0;
                p.dangerouslySetController(this);
            }
        }
        if (ok) {
            V2Frame.closeAction(g, true, null);
            listed = null;
            window();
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
        // the failed prefix: the answers up to the last the seat chose (interface version 6, point 1)
        V2Excl.Step at = ex.fail();
        final String shut = refused(opt, ex);
        V2Frame.closeRefused(g, why, at == null ? -1 : at.s, shut);
        if (pr != null) {
            pr.undone(g, p, opt.sameAs(), why, injected, clean);
            pr.refusal(opt.sameAs(), ex.last);
        }
        if (!clean) {
            // the game is not what it was at the mark: it is void (the limit is the plan's hold condition)
            count("undo_void");
            g.setAnvilCapReason("undo_void");
            g.setGameOver(GameEndReason.Draw);
            return false;
        }
        if (shut != null && pr == null && CLOSURES) {
            auditClosure(g, opt, shut);
            if (g.isGameOver()) {
                return false;
            }
        }
        again = true;
        return false;
    }

    /** The option's failed prefixes in this window. */
    private V2Excl scope(V2Opt.Built opt) {
        return excl.computeIfAbsent(opt.sameAs(), k -> new V2Excl());
    }

    /** After a refusal of `opt` whose prefix `ex` holds: the option is closed where no continuation is left
     *  (sound: `exhausted`) or at its third refused prefix (a truncation: `whole`), and stays open otherwise
     *  (null). */
    private String refused(V2Opt.Built opt, V2Excl ex) {
        if (ex.exhausted || V2Judge.plant("exhaust")) {
            closed.add(opt.sameAs());
            count("closed_exhausted");
            return "exhausted";
        }
        if (ex.refused >= CLOSE_AFTER) {
            closed.add(opt.sameAs());
            truncated.add(opt.sameAs());
            count("closed_whole");
            count("trunc:closed_whole");
            return "whole";
        }
        count("excluded_prefix");
        return null;
    }

    /** A window ends (a pass, an action that stood, a game that changed): its exclusions and closures go. */
    private void window() {
        closed.clear();
        truncated.clear();
        excl.clear();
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
        if (V2Judge.PLANT != null) {
            count("planted:" + V2Judge.PLANT);      // a show of the audit's power, and no read of the bounds
        }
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
            // the judge of interface version 6, point 14: a closed option paid by the seat's own payment, and an
            // open one with an X answered one past the bound's top, or played with the cuts inside the action read
            // and not applied (the audit of the cuts, O-197). A closed option that stands, an X above the top that
            // stands and a cut answer that stands are each unsound; an open option that stands is not.
            final forge.game.cost.Cost oc = o.way.base.getPayCosts();
            final boolean hasX = oc != null && oc.getCostMana() != null && oc.getCostMana().getAmountOfX() > 0;
            if (o.shut != null || hasX || CUTS) {
                final String judged = judgeAll(o, o.shut == null && hasX, o.shut == null && CUTS);
                if (g.isGameOver()) {
                    return;
                }
                count("judge:" + (o.shut == null ? hasX ? "x" : "open" : o.shut) + ">"
                        + (judged.startsWith("cut:") ? "cut:" + judged.substring(4).split("[:=]")[0] : judged));
                if (o.shut == null && outcome.equals("stood") && judged.equals("refused")) {
                    // the heuristic made the play and no play of the seat's own does, its bounds off: something the
                    // judge shares with the seat loses it, or the heuristic pays in a way the seat has no answer for
                    // (sampled: or the plays it takes were not among the sample)
                    count(judgedWhole ? "judge_blind" : "judge_blind_sampled");
                    if (judgedWhole && unsoundPrinted++ < 60) {
                        System.err.println("[v2-check] JUDGE_BLIND " + o.way.base.getHostCard() + " | "
                                + V2Opt.trunc(String.valueOf(o.sa)).replace('\n', ' ') + " | turn "
                                + g.getPhaseHandler().getTurn() + " " + g.getPhaseHandler().getPhase());
                    }
                }
                if (o.shut != null ? judged.equals("stood") : judged.equals("x_above") || judged.startsWith("cut:")) {
                    count("judge_unsound");
                    if (unsoundPrinted++ < 60) {
                        System.err.println("[v2-check] JUDGE_UNSOUND " + judged + " " + o.shut + " | "
                                + o.way.base.getHostCard() + " | " + V2Opt.trunc(String.valueOf(o.sa)).replace('\n', ' ')
                                + " | turn " + g.getPhaseHandler().getTurn() + " " + g.getPhaseHandler().getPhase());
                    }
                }
            }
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

    /**
     * Judges an option its refusals just closed, with the game back at the mark. `exhausted` says that no
     * continuation is left, so a judged play that stands shows it unsound. `whole` is a truncation at the third
     * refused prefix and claims nothing, so what stands there is counted and is no fault. An exclusion that leaves
     * the option open (a payment called short) is not judged.
     */
    private void auditClosure(Game g, V2Opt.Built opt, String shut) {
        if (V2Judge.PLANT != null) {
            count("planted:" + V2Judge.PLANT);
        }
        final long options = judgedOptions;
        final String judged = judgeAll(opt, false);
        judgedOptions = options;        // the seeds of the listing's audit are what they are without this
        if (g.isGameOver()) {
            return;
        }
        count("judge:closed_" + shut + ">" + judged);
        if (shut.equals("exhausted") && judged.equals("stood")) {
            count("judge_unsound");
            if (unsoundPrinted++ < 60) {
                System.err.println("[v2-check] JUDGE_UNSOUND stood closed_exhausted | " + opt.way.base.getHostCard()
                        + " | " + V2Opt.trunc(String.valueOf(opt.sa)).replace('\n', ' ') + " | turn "
                        + g.getPhaseHandler().getTurn() + " " + g.getPhaseHandler().getPhase());
            }
        }
    }

    /** One option played under a mark with the heuristic answering, read, and undone: "stood", or the callback
     *  the refusal followed ("pay", "tgt", "announce", "cost", "none", "other"), or "threw". */
    private String trial(Game g, Player p, V2Opt.Built opt) {
        AnvilUndo.enter();
        try {
            return tried(g, p, opt);
        } finally {
            AnvilUndo.leave();
        }
    }

    private String tried(Game g, Player p, V2Opt.Built opt) {
        AnvilUndo.Mark mark = AnvilUndo.mark(g, opt.way.base);    // as the play and the judge mark it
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

    /** The seeded plays an option is judged under where its plays are too many to walk whole. */
    private static final int JUDGE_SEEDS = Integer.getInteger("anvil.v2.judge.seeds", 8);
    /** The most plays of an option that are walked in turn before it is sampled under seeds (registry O-201). */
    private static final int JUDGE_WALK = Integer.getInteger("anvil.v2.judge.walk", 64);
    /** Whether an option is also judged with the seat's own narrowings of what may pay left off (V2Judge.wide). */
    private static final boolean WIDE = Integer.getInteger("anvil.v2.judge.wide", 1) > 0;
    /** The audit of the cuts inside an action (O-197): each open option is judged as well, the bounds of its asks
     *  read and not applied. On wherever the audit is; -Danvil.v2.check.audit.cuts=0 turns it off. */
    private static final boolean CUTS = Integer.getInteger("anvil.v2.check.audit.cuts", 1) > 0;
    /** Whether a closure made after a refusal is judged (registry O-201): on wherever the audit is. A fork test sets
     *  it for its own board. */
    static boolean CLOSURES = AUDIT > 0 && CUTS;
    /** The actions that stood under the plant "exhaust", of which every fifth is called refused. */
    private int plantedStood;
    /** Whether the last option judged was walked whole. */
    private boolean judgedWhole;
    /** The options this seat has judged, which each option's seeds are mixed with. */
    private long judgedOptions;

    private String judgeAll(V2Opt.Built opt, boolean above) {
        return judgeAll(opt, above, false);
    }

    /**
     * Judges an option by the seat's own payment (interface version 6, point 14; registry O-187, O-197, O-201).
     * The option is played in up to three passes: with its X answered one past the top its bound read (`above`),
     * plainly, and wide (the seat's own narrowings of what may pay left off). A pass walks every answer of every
     * ask in turn where that takes at most {@link #JUDGE_WALK} plays. Where it takes more, the walk's plays share
     * their first answers and are one corner of the tree, so the pass is played again under as many seeds of this
     * option's own, and {@link #JUDGE_SEEDS} more.
     *
     * "stood" where a play stood; "x_above" where one stood on the X past the top; and with `cuts`, where each play
     * reads the bounds of its asks without applying them, "cut:<what>" where a play stood with a cut answer standing
     * in it, and "cut:wide_only" where a wide play stood and no plain play did, the plain pass walked whole: the
     * seat's own payment cannot pay what the engine lets it pay, by something a narrowing took (the mana of a
     * source it does not offer, or what tapping or sacrificing for that source turns on). Each shows a closure or
     * a bound unsound, the first for an option the listing closed. A play that stands with no cut answer is no
     * verdict on an open option. Last, where a judged play stood and none of these spoke, the seat's own pass is
     * walked with its bounds applied: "cut:live_none" where it is the whole tree and no play of it stands.
     */
    private String judgeAll(V2Opt.Built opt, boolean above, boolean cuts) {
        final long salt = 0x5eedL + (++judgedOptions) * 0x9E3779B97F4A7C15L;
        final Map<String, Integer> tried = new java.util.TreeMap<>();
        final List<boolean[]> passes = new ArrayList<>();       // {the X past its top, wide}
        if (above) {
            passes.add(new boolean[] {true, false});
        }
        passes.add(new boolean[] {false, false});
        if (WIDE) {
            passes.add(new boolean[] {false, true});
        }
        int plays = 0;
        boolean whole = true;
        boolean plainWhole = false;
        boolean plainStood = false;
        boolean wideStood = false;
        String other = "refused";       // how a play ended that neither stood nor was refused
        String verdict = null;
        passes:
        for (int at = 0; at < passes.size(); at++) {
            final boolean[] pass = passes.get(at);
            final V2Judge.Walk walk = new V2Judge.Walk();
            boolean more = true;
            boolean stood = false;
            for (int n = 0; more && n < JUDGE_WALK; n++) {
                final String[] out = {"refused"};
                verdict = judgedPlay(opt, walk, pass[0], cuts, pass[1], out, tried);
                plays++;
                stood |= out[0].equals("stood");
                other = out[0].equals("stood") || out[0].equals("refused") ? other : out[0];
                if (verdict != null) {
                    break passes;
                }
                more = walk.next();
            }
            final boolean passWhole = !more && !walk.capped;
            for (int k = 0; more && k < JUDGE_WALK + JUDGE_SEEDS; k++) {
                final String[] out = {"refused"};
                verdict = judgedPlay(opt, V2Judge.seeded(salt + at * 0xBF58476D1CE4E5B9L + k * 0x94D049BB133111EBL),
                        pass[0], cuts, pass[1], out, tried);
                plays++;
                if (verdict != null) {
                    whole = false;
                    break passes;
                }
                stood |= out[0].equals("stood");
                other = out[0].equals("stood") || out[0].equals("refused") ? other : out[0];
            }
            whole &= passWhole;
            if (pass[1]) {
                wideStood = stood;
            } else {
                plainStood |= stood;
                plainWhole = pass[0] ? plainWhole : passWhole;
            }
        }
        if (verdict == null && cuts && wideStood && !plainStood) {
            if (plainWhole) {
                verdict = "cut:wide_only";
            } else {
                count("judge_wide_only_sampled");       // not shown: the plain pass was not the whole tree
            }
        }
        if (verdict == null && cuts && (plainStood || wideStood)) {
            // the seat's own pass, its bounds applied: where it is walked whole and never stands, a bound inside the
            // action lost the seat a move a judged play makes, by whatever road (a cut source's mana on the cost,
            // or what its cost or its tap turns on: Phyrexian Tower's sacrifice for Lys Alana Dignitary). It reads
            // no mana, so it does not rest on whose mana paid (the review of 12-21, O-201)
            final V2Judge.Walk walk = new V2Judge.Walk();
            boolean more = true;
            boolean stood = false;
            String live = null;
            for (int n = 0; more && !stood && n < JUDGE_WALK; n++) {
                V2Judge.collect(false);
                live = judge(opt, walk, false);
                plays++;
                if ("void".equals(live)) {
                    verdict = live;
                    break;
                }
                if (live.equals("threw")) {
                    count("judge_threw");
                }
                stood = live.equals("stood");
                more = walk.next();
            }
            if (verdict == null && !stood) {
                if (!more && !walk.capped) {
                    verdict = "cut:live_none";
                } else {
                    count("judge_live_none_sampled");       // not shown: the seat's pass was not the whole tree
                }
            }
        }
        if (!"void".equals(verdict)) {
            for (int i = 0; i < plays; i++) {
                count("judge_plays");
            }
            count(whole ? "judge_walked" : "judge_sampled");
            if (!whole && verdict == null && !plainStood && !wideStood) {
                count("judge_no_verdict");      // no play stood and the tree was not walked whole: nothing is shown
            }
            judgedWhole = whole;
            for (Map.Entry<String, Integer> e : tried.entrySet()) {
                for (int i = 0; i < e.getValue(); i++) {
                    count("cut_tried:" + e.getKey());
                }
            }
        }
        return verdict != null ? verdict : plainStood || wideStood ? "stood" : other;
    }

    /** One play of {@link #judgeAll}: the verdict it settles, or null where the next play is to be made. */
    private String judgedPlay(V2Opt.Built opt, V2Judge.Pick base, boolean above, boolean cuts, boolean wide,
            String[] out, Map<String, Integer> tried) {
        final boolean[] took = {false};         // a value above the bound was answered (O-187)
        final boolean[] asked = {false};
        final V2Judge.Pick pick = !above ? base : new V2Judge.Pick() {
            @Override
            public List<Integer> pick(V2Ask a) {
                // the option's own X is the first X the play asks. A later one is a source's (Wizard's Rockets
                // paid for inside the payment), whose refusal the play can stand past, so it is left to the walk
                if (a.form.equals("number") && "X".equals(a.q) && !asked[0]) {
                    asked[0] = true;
                    if (a.boundHi >= 0 && a.boundHi + 1 <= a.hi) {
                        took[0] = true;
                        return List.of(a.boundHi + 1);
                    }
                }
                return base.pick(a);
            }

            @Override
            public void seen(V2Ask a) {
                base.seen(a);
            }
        };
        V2Judge.collect(cuts, wide);
        final String r;
        final String cut;
        try {
            r = judge(opt, pick);
            cut = V2Judge.cutTaken();
            for (String kind : V2Judge.cutsTried()) {
                tried.merge(kind, 1, Integer::sum);
            }
        } finally {
            V2Judge.collect(false);
        }
        if (r.equals("void")) {
            return r;
        }
        if (r.equals("threw")) {
            count("judge_threw");
        }
        if (r.equals("stood")) {
            if (took[0]) {
                return "x_above";
            }
            if (cuts && cut != null) {
                return "cut:" + cut;
            }
            if (!cuts) {
                return "stood";
            }
            out[0] = "stood";
            return null;
        }
        if (!r.equals("refused") && !out[0].equals("stood")) {
            out[0] = r;
        }
        return null;
    }

    /**
     * One judged play of `opt` (interface version 6, point 14): the game is marked, the option is played through
     * the engine's own procedure with the seat's own procedures answering and `pick` answering each of the
     * seat's asks, every bound of the listing and the asks off, and the game is put back. Nothing of it is written
     * or counted. "stood", "refused", "stop" (an ask had no answer the seat could give), "threw", or "void" where
     * the game could not be put back.
     */
    String judge(V2Opt.Built opt, V2Judge.Pick pick) {
        return judge(opt, pick, true);
    }

    /** `free`: every bound off, as the judge plays; off, the play is the seat's as the bounds make it, quiet and put
     *  back all the same (what a fork test reads the bounds' asks by). */
    String judge(V2Opt.Built opt, V2Judge.Pick pick, boolean free) {
        AnvilUndo.enter();
        try {
            return judgeOnce(opt, pick, free);
        } finally {
            AnvilUndo.leave();
        }
    }

    private String judgeOnce(V2Opt.Built opt, V2Judge.Pick pick, boolean free) {
        final Game g = getGame();
        final Player p = getPlayer();
        // the option's ability is held beside the game: a cast moves its host to the stack's copy of the card, and
        // a copy the listing made (a commander's cast from the command zone) is not the game's to put back
        AnvilUndo.Mark mark = AnvilUndo.mark(g, opt.way.base);
        if (mark == null) {
            count("judge_mark_failed");
            return "nomark";
        }
        Object tracker = V2Frame.mark(g);
        Object ans = answerer.save();
        final Object loop = Census.saveLoop(g);     // what the play's callbacks count is undone with it (N15)
        String out;
        V2Judge.enter(free);
        asks.judge = pick;
        open = opt;
        opening = 0;
        last = null;
        calls = 0;
        injected = true;        // the undo point's proof injects nothing into a judged play
        judged = null;
        try {
            out = PlaySpellAbility.playSpellAbility(this, p, opt.way.base) ? "stood" : "refused";
            judged = out + " after " + last;
        } catch (V2Judge.Stop e) {
            out = "stop";
            judged = "stop: " + e.getMessage();
        } catch (Refused e) {
            out = "refused";
            judged = "refused: " + e.getMessage();
        } catch (RuntimeException e) {
            out = refusedBeneath(e) != null ? "refused" : beneath(e) ? "stop" : "threw";
            judged = out + ": " + e;
        } finally {
            open = null;
            injected = false;
            asks.judge = null;
            if (stockDepth != 0) {
                stockDepth = 0;
                p.dangerouslySetController(this);
            }
            V2Judge.exit(free);
        }
        V2Frame.beforeUndo(g);
        boolean clean = AnvilUndo.undo(mark);
        V2Frame.afterUndo(g, tracker);
        answerer.restore(ans);
        Census.restoreLoop(g, loop);
        if (!clean) {
            count("undo_void");
            g.setAnvilCapReason("undo_void");
            g.setGameOver(GameEndReason.Draw);
            return "void";
        }
        return out;
    }

    /**
     * The seat plays the heuristic's action with the answers `tape` holds (interface version 7, points 5 to 7). The
     * caller has marked the game and undoes the play. `opt` is the option the heuristic chose at priority; null for a
     * play that is no option, which `play` makes. `x` is the X the option's ability held before the heuristic
     * weighed it.
     */
    boolean replay(V2Tape tape, V2Opt.Built opt, Integer x, java.util.function.Predicate<V2Controller> play) {
        asks.tape = tape;
        open = opt;
        opening = opt == null ? 2 : 0;
        last = null;
        calls = 0;
        injected = true;        // the undo point's proof injects nothing into it
        if (opt != null) {
            undecided(opt.way.base, x);
        }
        try {
            return opt == null ? play.test(this) : PlaySpellAbility.playSpellAbility(this, getPlayer(), opt.way.base);
        } finally {
            open = null;
            injected = false;
            asks.tape = null;
        }
    }

    /**
     * Takes off an ability what the heuristic decided as it weighed it and keeps there until it plays it: its
     * targets, its modes, X (which goes back to `x`, what it was before) and how often a keyword's cost is paid. An
     * ask that counts what can still be targeted would show how many it chose (X targets), and any other that
     * reads the ability could show the rest.
     */
    private static void undecided(SpellAbility base, Integer x) {
        if (base.getApi() == forge.game.ability.ApiType.Charm) {
            base.setSubAbility(null);       // as the engine does before it asks for the modes
            base.setChosenList(null);
        }
        base.setXManaCostPaid(x);
        base.clearOptionalKeywordAmount();
        unaimed(base);
    }

    /** Takes the targets off an ability that is to be aimed anew. */
    static void unaimed(SpellAbility base) {
        for (SpellAbility n = base; n != null; n = n.getSubAbility()) {
            if (n.usesTargeting()) {
                n.resetTargets();
            }
        }
    }

    /** In a replay: the play effect the seat agreed to just before, which is not asked again. */
    void agreed(SpellAbility effect, long at) {
        playConfirmed = effect;
        playConfirmedAt = at;
    }

    /** What ended the last judged play, for a reader of a judge's verdict. */
    String judged;

    private static boolean beneath(Throwable e) {
        for (Throwable t = e.getCause(); t != null && t != t.getCause(); t = t.getCause()) {
            if (t instanceof V2Judge.Stop) {
                return true;
            }
        }
        return false;
    }

    /** Whether the seat is inside an action it chose, which a refusal undoes. */
    boolean marked() {
        return open != null;
    }

    /** Refuses the open action from inside one of its asks: the action is undone (interface version 6, point 3,
     *  a set that strands its cost; point 1 will exclude the set and ask again in place of the undo). */
    void refuse(String why) {
        throw new Refused(why);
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
        Census.entered(getGame(), getPlayer(), "getAbilityToPlay", "hostCard", Census.str(hostCard), "abilities", Census.sz(abilities));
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
        if (abilities.size() == 1) {
            // one way to play it is no ask, as for a person: the cast procedure asks this of every play, a mana
            // ability tapped inside a payment among them
            return abilities.get(0);
        }
        return asks.getAbilityToPlay(abilities, () -> super.getAbilityToPlay(hostCard, abilities, triggerEvent));
    }

    @Override
    public List<OptionalCostValue> chooseOptionalCosts(SpellAbility choosen, List<OptionalCostValue> optionalCostValues) {
        Census.entered(getGame(), getPlayer(), "chooseOptionalCosts", "choosen", Census.str(choosen), "optionalCostValues", Census.sz(optionalCostValues));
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
        if (!live()) {
            return super.chooseOptionalCosts(choosen, optionalCostValues);
        }
        // a cast outside priority (an effect's): the seat's ask, as the listing asks it (interface version 6, point 5)
        return asks.chooseOptionalCosts(choosen, optionalCostValues, v -> payable(v.getPayCosts(), v),
                () -> super.chooseOptionalCosts(choosen, optionalCostValues));
    }

    @Override
    public List<Card> chooseCardsForSplice(SpellAbility sa, List<Card> cards) {
        Census.entered(getGame(), getPlayer(), "chooseCardsForSplice", "sa", Census.str(sa), "cards", Census.sz(cards));
        if (!live()) {
            return super.chooseCardsForSplice(sa, cards);
        }
        return asks.chooseCardsForSplice(sa, cards, () -> super.chooseCardsForSplice(sa, cards));
    }

    @Override
    public int chooseNumberForCostReduction(final SpellAbility sa, final int min, final int max) {
        Census.entered(getGame(), getPlayer(), "chooseNumberForCostReduction", "sa", Census.str(sa), "min", min, "max",
                max);
        if (!live()) {
            return super.chooseNumberForCostReduction(sa, min, max);
        }
        return asks.chooseNumberForCostReduction(sa, min, max, () -> super.chooseNumberForCostReduction(sa, min, max));
    }

    @Override
    public boolean confirmStaticApplication(Card hostCard, PlayerActionConfirmMode mode, String message, String logic) {
        Census.entered(getGame(), getPlayer(), "confirmStaticApplication", "hostCard", Census.str(hostCard), "message",
                message, "logic", logic);
        if (!live()) {
            return super.confirmStaticApplication(hostCard, mode, message, logic);
        }
        return asks.confirmStaticApplication(hostCard,
                () -> super.confirmStaticApplication(hostCard, mode, message, logic));
    }

    @Override
    public forge.game.cost.CostDecisionMakerBase getCostDecisionMaker(Player player, SpellAbility ability,
            boolean effect, String orString) {
        Census.entered(getGame(), getPlayer(), "getCostDecisionMaker", "player", Census.str(player), "ability", Census.str(ability), "effect", effect, "orString", orString);
        // the heuristic's maker decides later, when the engine pays each part: each decision takes the road
        // Making the heuristic's maker decides nothing: where the parts are the seat's own it is made off the
        // road, and each part it does decide (a fault, a probe) is counted under the part's name.
        forge.game.cost.CostDecisionMakerBase maker = !STOCK_COSTS && asksCosts()
                ? ai.getCostDecisionMaker(player, ability, effect, orString)
                : stock("getCostDecisionMaker(Player,SpellAbility,boolean,String)",
                        () -> ai.getCostDecisionMaker(player, ability, effect, orString));
        forge.game.cost.CostDecisionMakerBase mine = STOCK_COSTS ? null
                : new V2CostDecision(new V2CostAsks(asks), this, player, effect, ability, ability.getHostCard(),
                        orString);
        return new V2Costs(this, player, effect, ability, ability.getHostCard(), maker, mine);
    }

    // ------------------------------------------------------------------
    // costs, payment and targets: a person's procedures, put as asks (interface version 5)

    /** The parts of version 5 switched back to the heuristic, to find which one moves a game
     *  (-Danvil.v2.stock=costs,pay,targets,damage,plays). A frame written with any part off is not a frame. */
    private static final Set<String> STOCK = new java.util.HashSet<>(
            java.util.Arrays.asList(System.getProperty("anvil.v2.stock", "").split(",")));
    private static final boolean STOCK_COSTS = STOCK.contains("costs");
    private static final boolean STOCK_PAY = STOCK.contains("pay");
    private static final boolean STOCK_TARGETS = STOCK.contains("targets");

    /** Whether a cost part decided now is the seat's own. */
    boolean asksCosts() {
        return !V2Probe.on() && stockDepth == 0;
    }

    /** One part of a cost: the seat's own decision where the callback is an ask of the seat's, the heuristic's
     *  beneath a listing or a cost test, and at a fault of a step. */
    forge.game.cost.PaymentDecision cost(String name, Supplier<forge.game.cost.PaymentDecision> mine,
            Supplier<forge.game.cost.PaymentDecision> heuristic) {
        if (mine == null || !asksCosts()) {
            return stock(name, heuristic);
        }
        live();
        return step(name, V2CostAsks.CB, null, false, () -> {
            try {
                return mine.get();
            } catch (V2Asks.StepFault e) {
                return V2Pay.fault(asks, V2CostAsks.CB, e, () -> stock(name, heuristic));
            }
        });
    }

    /** A person's controller pays the parts of a cost in the engine's order outside full control, and so does
     *  the seat (the game record's asks.cost_order). */
    @Override
    public List<forge.game.cost.CostPart> orderCosts(List<forge.game.cost.CostPart> costs) {
        Census.entered(getGame(), getPlayer(), "orderCosts", "costs", Census.sz(costs));
        if (STOCK_COSTS || !live()) {
            return super.orderCosts(costs);
        }
        return costs;
    }

    /** The seat chose to pay before any part is decided: a part's own confirmation repeats that choice. */
    @Override
    public boolean confirmPayment(forge.game.cost.CostPart costPart, String string, SpellAbility sa) {
        Census.entered(getGame(), getPlayer(), "confirmPayment", "string", string, "sa", Census.str(sa));
        if (STOCK_COSTS || !live()) {
            return super.confirmPayment(costPart, string, sa);
        }
        count("cost_confirmed:" + V2CostDecision.name(costPart));
        return true;
    }

    @Override
    public boolean payManaCost(forge.card.mana.ManaCost toPay, forge.game.cost.CostPartMana costPartMana,
            SpellAbility sa, String prompt, forge.game.mana.ManaConversionMatrix matrix, boolean effect) {
        Census.entered(getGame(), getPlayer(), "payManaCost", PaymentTelemetry.plainKey(sa, prompt, effect));
        if (STOCK_PAY || !live()) {
            return super.payManaCost(toPay, costPartMana, sa, prompt, matrix, effect);
        }
        final SpellAbility was = paying;
        final forge.card.mana.ManaCost wasCost = payingCost;
        final forge.game.cost.CostPartMana wasPart = payingPart;
        paying = sa;
        payingCost = toPay;
        payingPart = costPartMana;
        try {
            return PlaySpellAbility.payManaCost(this, toPay, costPartMana, sa, getPlayer(), prompt, matrix, effect);
        } finally {
            paying = was;
            payingCost = wasCost;
            payingPart = wasPart;
        }
    }

    /** The ability whose mana is being paid, the cost the engine handed the payment and its part: the engine asks
     *  delve with no more than the generic amount, and its set is read against the whole cost (interface version
     *  6, point 3). */
    private SpellAbility paying;
    private forge.card.mana.ManaCost payingCost;
    private forge.game.cost.CostPartMana payingPart;

    /** The cost as the engine has adjusted it when it asks delve: the payment's cost with its X, then every
     *  adjustment before delve, the keywords' choices left out (as {@code PlaySpellAbility.payManaCost} makes it).
     *  Null where it is not known: an X the card sets itself, or a generic amount that is not the engine's. */
    private forge.game.mana.ManaCostBeingPaid atDelve(SpellAbility sa, int generic) {
        if (sa == null || payingCost == null || payingPart == null) {
            return null;
        }
        return V2Opt.quiet(getGame(), "delve_cost", () -> {
            final forge.game.mana.ManaCostBeingPaid at = new forge.game.mana.ManaCostBeingPaid(payingCost);
            final String xInCard = sa.getParamOrDefault("XAlternative", sa.getSVar("X"));
            if (payingPart.getAmountOfX() > 0 && !"Count$xPaid".equals(xInCard)) {
                return null;
            }
            if (sa.getXManaCostPaid() != null) {
                at.setXManaCostPaid(sa.getXManaCostPaid(), sa.getXColor());
            }
            if (!V2Check.bare(at, sa, getPlayer())) {
                return null;
            }
            return at.getUnpaidShards(forge.card.mana.ManaCostShard.GENERIC) == generic ? at : null;
        });
    }

    @Override
    public boolean applyManaToCost(forge.game.mana.ManaCostBeingPaid toPay, SpellAbility ability, String prompt,
            forge.game.mana.ManaConversionMatrix matrix, boolean effect) {
        Census.entered(getGame(), getPlayer(), "applyManaToCost", "ability", Census.str(ability), "prompt", prompt, "effect", effect);
        if (STOCK_PAY || !live()) {
            return super.applyManaToCost(toPay, ability, prompt, matrix, effect);
        }
        final Player p = getPlayer();
        final java.util.function.BooleanSupplier rest = () -> stock(V2Pay.CB,
                () -> forge.ai.ComputerUtilMana.payManaCost(toPay, ability, p, effect));
        // an action the seat chose is undone when its payment fails; elsewhere nothing is, and the heuristic
        // pays what is left where it can
        return step(V2Pay.CB, V2Pay.CB, false, true,
                () -> V2Pay.pay(this, asks, toPay, ability, matrix, effect, open != null, rest));
    }

    /** How far past the least X the bound reads a cost (interface version 6, point 2): a bound that reaches it says
     *  nothing about larger values, and the range is then cut and marked. */
    static final int X_ROOM = Integer.getInteger("anvil.v2.x.room", 1024);

    /**
     * An announced number, X among them (interface version 6, point 2; registry O-186). The top of an X is the
     * most the bound says the seat can pay for the option: the listing's bound read on the cost as the cast has
     * made it so far, with every effect that applies to the payer whoever controls it, commander tax, the costs the
     * cast added, the values the cast announced before X (March of Otherworldly Light's exiled cards), what delve,
     * convoke, improvise and waterbend may pay, and a source with X in its own cost read as a filter. Where the bound
     * shows that no X can be paid, nothing can be announced and the cast is refused, as a person's is. Where it
     * cannot read the board, the range is the span of a number ask and the ask carries {@code trunc} with the
     * reason. A value other than X that a part of the cost takes as a number of cards (the white cards March exiles)
     * is bounded by the cards that part may take. A judged play (point 14) asks the whole span, the bound kept on
     * the ask for the judge.
     */
    @Override
    public Integer announceRequirements(SpellAbility ability, int min, int max0, String announce) {
        Census.entered(getGame(), getPlayer(), "announceRequirements", "ability", Census.str(ability), "min", min, "max0", max0, "announce", announce);
        if (STOCK_COSTS || !live()) {
            return super.announceRequirements(ability, min, max0, announce);
        }
        return step(ANNOUNCE, ANNOUNCE, null, false, () -> announce(ability, min, max0, announce));
    }

    private static final String ANNOUNCE = "announceRequirements(SpellAbility,int,int,String)";

    private Integer announce(SpellAbility ability, int min, int max0, String announce) {
        final String cb = ANNOUNCE;
        final Player p = getPlayer();
        final Cost cost = ability.getPayCosts();
        int max = max0;
        int top = Integer.MAX_VALUE;        // the bound's top, where it reads one
        String unread = null;               // why it could not, where it could not
        if ("X".equals(announce) && cost != null) {
            final Integer costX = cost.getMaxForNonManaX(ability, p, false);
            if (costX != null) {
                max = Math.min(max, costX);
            }
            final forge.game.cost.CostPartMana mc = cost.getCostMana();
            if (mc != null && mc.getAmountOfX() > 0) {
                final V2Check.Pay pay = V2Opt.quiet(getGame(), "x_bound", () -> V2Check.pay(
                        V2Check.board(getGame(), p, V2Opt.sources(getGame(), p)), ability, X_ROOM, true));
                if (pay.open == null && pay.shut == null) {
                    final int per = mc.getAmountOfX();
                    long most = Math.max(0, (pay.reach - pay.need) / per);
                    if (pay.needFar >= 0) {
                        // read from far out, where a reduction has all of its generic mana to come off
                        final int over = pay.needFar - pay.reach;
                        most = Math.max(most, over <= 0 ? X_ROOM : X_ROOM - (over + per - 1) / per);
                    }
                    if (most >= X_ROOM) {
                        unread = "x:room";
                    } else {
                        top = (int) Math.min(Integer.MAX_VALUE, (long) min + most);
                    }
                } else if (pay.shut != null) {
                    top = min - 1;          // the least X cannot be paid: no X can
                } else {
                    unread = "x:" + pay.open;
                }
            } else if (costX != null) {
                top = max;                  // X is a count of cards or the like, which the engine bounds itself
            }
        } else if (!"X".equals(announce)) {
            final Integer most = V2Opt.quiet(getGame(), "announce_bound", () -> announcedMost(ability, announce, p));
            if (most != null) {
                top = most;
            } else {
                unread = "announce:" + announce;
            }
        }
        if (V2Judge.plant("x") && top != Integer.MAX_VALUE && top > min) {
            top--;          // a planted unsound bound: one below what the bound read
        }
        final boolean judged = V2Judge.free();
        if (!judged && top != Integer.MAX_VALUE) {
            if (top < min) {
                count("x_shut");
                return null;        // as for a person: nothing can be announced, and the cast is refused
            }
            max = Math.min(max, top);
            count("x_bound");
        } else if (!judged) {
            count("x_unbound:" + unread);
        }
        if (min > max) {
            return null;        // as for a person: nothing can be announced, and the cast is refused
        }
        final V2Ask a = asks.about(V2Ask.number(cb, min, max), ability);
        a.q = announce;
        a.bounded = !judged && top != Integer.MAX_VALUE;
        a.cutWhy = unread;
        a.boundHi = top == Integer.MAX_VALUE ? -1 : top;
        final V2Asks.Once<Integer> stock = new V2Asks.Once<>(
                () -> super.announceRequirements(ability, min, max0, announce));
        // a heuristic that announces nothing cancels the cast; its row then holds no number, where it held the
        // least of the range at version 5 for a cast that was in fact cancelled
        final int n = asks.number(a, () -> {
            final Integer r = stock.get();
            return r == null ? V2Asks.NONE : r;
        });
        if (judged && top != Integer.MAX_VALUE && n > top) {
            V2Judge.cut("announce:" + announce + "=" + n + " above " + top);     // the audit of the cuts (O-197)
        }
        return stock.taken() ? stock.get() : Integer.valueOf(n);
    }

    /** The most a value other than X may be announced as, where a part of the cost as the cast makes it takes that
     *  many cards (March of Otherworldly Light exiles that many white cards from its caster's hand): the cards the
     *  part may take. Null where no such part says. */
    private static Integer announcedMost(SpellAbility sa, String var, Player p) {
        final Cost adjusted = forge.game.cost.CostAdjustment.adjust(sa.getPayCosts(), sa, false);
        if (adjusted == null) {
            return null;
        }
        Integer most = null;
        for (forge.game.cost.CostPart part : adjusted.getCostParts()) {
            if (!names(sa, part.getAmount(), var)) {
                continue;
            }
            if (!(part instanceof forge.game.cost.CostPartWithList) || part.payCostFromSource()) {
                return null;
            }
            final Integer m = part.getMaxAmountX(sa, p, false);
            if (m == null) {
                return null;
            }
            most = most == null ? m : Math.min(most, m);
        }
        return most;
    }

    /** Whether an amount is the announced value `var`, or reads it alone through the ability's variables. */
    private static boolean names(SpellAbility sa, String amount, String var) {
        String a = amount;
        for (int depth = 0; depth < 6 && a != null; depth++) {
            if (a.equals(var)) {
                return true;
            }
            final String expr = sa.hasSVar(a) ? sa.getSVar(a) : null;
            if (expr == null || !expr.startsWith("SVar$") || expr.contains("/")) {
                return false;
            }
            a = expr.substring("SVar$".length());
        }
        return false;
    }

    @Override
    public List<Card> chooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
            CardCollection fetchList, int min, int max, DelayedReveal delayedReveal, String selectPrompt,
            Player decider) {
        Census.entered(getGame(), getPlayer(), "chooseCardsForZoneChange", "origin", Census.sz(origin), "sa", Census.str(sa), "fetchList", Census.sz(fetchList), "min", min, "max", max, "selectPrompt", selectPrompt, "decider", Census.str(decider));
        if (!live()) {
            return super.chooseCardsForZoneChange(destination, origin, sa, fetchList, min, max, delayedReveal,
                    selectPrompt, decider);
        }
        // The heuristic has no answer for several cards at once (its method returns null, and the engine asks it
        // for one card at a time): at a fault its answer is its single picks, one after another, as the engine
        // would have asked them (registry O-203; checker B's N2, 12-21)
        final V2Asks.Once<List<Card>> stock = new V2Asks.Once<>(() -> stock(
                "chooseCardsForZoneChange(ZoneType,List,SpellAbility,CardCollection,int,int,DelayedReveal,String,Player)",
                () -> {
                    final CardCollection left = new CardCollection(fetchList);
                    final List<Card> out = new ArrayList<>();
                    while (out.size() < max && !left.isEmpty()) {
                        final Card c = ai().chooseSingleCardForZoneChange(destination, origin, sa, left,
                                out.isEmpty() ? delayedReveal : null, selectPrompt, out.size() >= min, decider);
                        if (c == null) {
                            break;
                        }
                        out.add(c);
                        left.remove(c);
                    }
                    return out;
                }));
        final List<Card> picked = asks.set(
                "chooseCardsForZoneChange(ZoneType,List,SpellAbility,CardCollection,int,int,DelayedReveal,String,Player)",
                null, asks.obs(fetchList, delayedReveal), V2Asks.<Card>list(fetchList), min, max, sa, null, false,
                null, stock, destination);
        final List<Card> chosen = stock.taken() ? stock.get() : picked;
        asks.chosenFor(destination, origin, chosen);
        return chosen;
    }

    /** The cards a part of a cost paid while an effect resolves takes: exactly as many as the part needs, as a
     *  person picks them. The seat said yes to the payment before, so there is no declining here. */
    @Override
    public CardCollectionView chooseCardsForCost(CardCollectionView optionList, SpellAbility sa,
            forge.game.cost.CostPartWithList cpl, int amount, boolean isOptional, String prompt) {
        Census.entered(getGame(), getPlayer(), "chooseCardsForCost", "optionList", Census.sz(optionList), "sa", Census.str(sa), "amount", amount, "isOptional", isOptional, "prompt", prompt);
        if (STOCK_COSTS || !live()) {
            return super.chooseCardsForCost(optionList, sa, cpl, amount, isOptional, prompt);
        }
        if (optionList.size() < amount) {
            return null;
        }
        try {
            final List<Card> chosen = new V2CostAsks(asks).cards(V2CostDecision.name(cpl), "cards", sa,
                    V2Asks.<Card>list(optionList), amount, amount, false, null);
            return chosen == null ? null : new CardCollection(chosen);
        } catch (V2Asks.StepFault e) {
            return V2Pay.fault(asks, V2CostAsks.CB, e,
                    () -> super.chooseCardsForCost(optionList, sa, cpl, amount, isOptional, prompt));
        }
    }

    /** The source whose colours the seat picks as it is tapped for a payment; null: none. */
    V2Pay.Making making;

    /** The colours of a source that makes several mana in any combination: one number for each colour but the
     *  last, in the engine's order of colours, as a person's dialog divides the amount. */
    @Override
    public Map<Byte, Integer> specifyManaCombo(SpellAbility sa, ColorSet colorSet, int manaAmount,
            boolean different) {
        Census.entered(getGame(), getPlayer(), "specifyManaCombo", "sa", Census.str(sa), "manaAmount", manaAmount, "different", different);
        if (STOCK_PAY || !live()) {
            return super.specifyManaCombo(sa, colorSet, manaAmount, different);
        }
        final String cb = "specifyManaCombo(SpellAbility,ColorSet,int,boolean)";
        final List<forge.card.MagicColor.Color> colors = new ArrayList<>();
        for (forge.card.MagicColor.Color c : colorSet.getOrderedColors()) {
            if (c != forge.card.MagicColor.Color.COLORLESS) {
                colors.add(c);
            }
        }
        final int each = different ? 1 : manaAmount;
        final Map<Byte, Integer> out = new java.util.LinkedHashMap<>();
        // in a payment, the divisions that leave the rest of it coverable: each colour's range is their least to
        // their most (interface version 7, point 13)
        final V2Pay.Making m = making != null && making.ma == sa ? making : null;
        List<int[]> ways = null;
        if (m != null && (!V2Judge.free() || V2Judge.collecting())) {
            final List<Byte> masks = new ArrayList<>();
            for (forge.card.MagicColor.Color c : colors) {
                masks.add(c.getColorMask());
            }
            ways = V2Pay.ways(this, m, masks, Math.min(manaAmount, each * colors.size()), each);
        }
        try (V2Asks.Call call = asks.call(cb)) {
            try {
                int left = Math.min(manaAmount, each * colors.size());
                for (int i = 0; i < colors.size(); i++) {
                    final int after = each * (colors.size() - 1 - i);
                    int lo = Math.max(0, left - after);
                    int hi = Math.min(each, left);
                    int most = -1;
                    if (ways != null) {
                        int least = Integer.MAX_VALUE;
                        for (int[] way : ways) {
                            least = Math.min(least, way[i]);
                            most = Math.max(most, way[i]);
                        }
                        if (!V2Judge.free()) {
                            lo = least;
                            hi = most;
                        }
                    }
                    int n = lo;
                    if (hi > lo) {
                        final V2Ask a = asks.about(V2Ask.number(cb, lo, hi), sa);
                        a.subj = "{\"sy\":\"" + colors.get(i).getShortName() + "\",\"sp\":\"mana\"}";
                        a.boundHi = V2Judge.free() ? most : -1;     // a judge tries it and the one past it
                        n = asks.stepNumber(a);
                    }
                    if (ways != null) {
                        final int at = i;
                        final int took = n;
                        final List<int[]> on = new ArrayList<>(ways);
                        on.removeIf(way -> way[at] != took);
                        ways = on.isEmpty() ? null : on;
                        if (ways == null && V2Judge.collecting()) {
                            m.cut(colors.get(i).getShortName() + n + " of " + manaAmount);
                        }
                    }
                    if (n > 0) {
                        out.put(colors.get(i).getColorMask(), n);
                    }
                    left -= n;
                }
                return out;
            } catch (V2Asks.StepFault e) {
                asks.redo(call, "fault:" + (e.why == null ? "record" : e.why));
                return V2Pay.fault(asks, cb, e, () -> super.specifyManaCombo(sa, colorSet, manaAmount, different));
            }
        }
    }

    /** Which of the pool's mana pays a shard when several can: the first, as for a person outside full control
     *  (PlayerControllerHuman.chooseManaFromPool). The seat's choice is the colour, in the payment's ask. */
    @Override
    public forge.game.mana.Mana chooseManaFromPool(List<forge.game.mana.Mana> manaChoices) {
        Census.entered(getGame(), getPlayer(), "chooseManaFromPool", "manaChoices", Census.sz(manaChoices));
        if (STOCK_PAY || !live()) {
            return super.chooseManaFromPool(manaChoices);
        }
        count("pool_mana_first");
        return manaChoices.get(0);
    }

    @Override
    public Map<Card, forge.card.mana.ManaCostShard> chooseCardsForConvokeOrImprovise(SpellAbility sa,
            forge.card.mana.ManaCost manaCost, CardCollectionView untappedCards, boolean artifacts, boolean creatures,
            Integer maxReduction) {
        Census.entered(getGame(), getPlayer(), "chooseCardsForConvokeOrImprovise", "sa", Census.str(sa), "untappedCards", Census.sz(untappedCards), "artifacts", artifacts, "creatures", creatures, "maxReduction", maxReduction);
        if (STOCK_PAY || !live()) {
            return super.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures,
                    maxReduction);
        }
        return V2Pay.convoke(this, asks, sa, manaCost, untappedCards, artifacts, creatures, maxReduction,
                () -> super.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures,
                        maxReduction));
    }

    @Override
    public CardCollectionView chooseCardsToDelve(int genericAmount, forge.game.card.CardCollection grave) {
        Census.entered(getGame(), getPlayer(), "chooseCardsToDelve", "genericAmount", genericAmount, "grave", Census.sz(grave));
        if (STOCK_PAY || !live()) {
            return super.chooseCardsToDelve(genericAmount, grave);
        }
        final SpellAbility sa = paying;
        final forge.game.mana.ManaCostBeingPaid at = V2Judge.free() && !V2Judge.collecting() ? null
                : atDelve(sa, genericAmount);
        if (at == null && !V2Judge.free()) {
            count("delve_cost_unknown");
        }
        return V2Pay.delve(this, asks, sa, at, genericAmount, grave, () -> super.chooseCardsToDelve(genericAmount, grave));
    }

    // ------------------------------------------------------------------
    // plays and payments outside a priority action: a person's roads (version 5, points 20 and 21)

    private static final boolean STOCK_PLAYS = STOCK.contains("plays");
    private static final boolean STOCK_DAMAGE = STOCK.contains("damage");
    /** The count of the seat's asks when it last said yes to a confirmation of an effect. */
    /** The resolving ability a yes to a play effect was given for, and the frame place of that yes: the play it
     *  agreed to is not asked again, whatever asks come between (O-195; Astra's review of the build, 5c). */
    private SpellAbility playConfirmed;
    private long playConfirmedAt = -1;

    @Override
    public void playSpellAbilityNoStack(SpellAbility effectSA, boolean mayChoseNewTargets) {
        Census.entered(getGame(), getPlayer(), "playSpellAbilityNoStack", "effectSA", Census.str(effectSA), "mayChoseNewTargets", mayChoseNewTargets);
        if (STOCK_PLAYS || !live()) {
            super.playSpellAbilityNoStack(effectSA, mayChoseNewTargets);
            return;
        }
        final long before = V2Frame.lastAsk(getGame());
        dropIfRefused(PlaySpellAbility.playSpellAbilityNoStack(this, getPlayer(), effectSA, !mayChoseNewTargets),
                before + 1, "play_refused");
    }

    /**
     * A play the seat answered while an effect resolves (a cast it was offered, a trigger it put on the stack, a
     * play with no stack) that the engine refused: no mark of ours stands there to undo it, so every ask from
     * `from` on did not stand, and is marked `drop` with no invocation that goes on (interface version 6, point
     * 10). Returns `ok`.
     */
    boolean dropIfRefused(boolean ok, long from, String why) {
        if (!ok && from >= 0 && V2Frame.lastAsk(getGame()) >= from) {
            V2Frame.drop(getGame(), getPlayer(), -1, from, why);
        }
        return ok;
    }

    @Override
    public boolean playTrigger(Card host, WrappedAbility wrapperAbility, boolean isMandatory) {
        Census.entered(getGame(), getPlayer(), "playTrigger", "host", Census.str(host), "wrapperAbility", Census.str(wrapperAbility), "isMandatory", isMandatory);
        if (STOCK_PLAYS || !live()) {
            return super.playTrigger(host, wrapperAbility, isMandatory);
        }
        final long before = V2Frame.lastAsk(getGame());
        return dropIfRefused(PlaySpellAbility.playSpellAbilityNoStack(this, getPlayer(), wrapperAbility, false),
                before + 1, "trigger_refused");
    }

    /** A person's: the order is the seat's ask, and each is put on the stack by the engine's cast procedure,
     *  which asks the seat its targets and costs. Two-player: nothing is played by a teammate. */
    @Override
    public void orderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
        Census.entered(getGame(), getPlayer(), "orderAndPlaySimultaneousSa", "activePlayerSAs", Census.sz(activePlayerSAs));
        if (STOCK_PLAYS || !live()) {
            super.orderAndPlaySimultaneousSa(activePlayerSAs);
            return;
        }
        final Player p = getPlayer();
        final List<SpellAbility> ordered = orderSimultaneousSa(activePlayerSAs);
        for (int i = ordered.size() - 1; i >= 0; i--) {
            final SpellAbility next = ordered.get(i);
            if (next.isTrigger() && !next.isCopied()) {
                // a trigger whose targets or costs the engine refuses is not put on the stack (point 10)
                final long before = V2Frame.lastAsk(getGame());
                dropIfRefused(PlaySpellAbility.playSpellAbility(this, p, next), before + 1, "trigger_refused");
                continue;
            }
            if (next.isCopied()) {
                if (next.isSpell()) {
                    // a copied spell is always put on the stack
                    if (!next.getHostCard().isInZone(ZoneType.Stack)) {
                        next.setHostCard(p.getGame().getAction().moveToStack(next.getHostCard(), next));
                    } else {
                        p.getGame().getStackZone().add(next.getHostCard());
                    }
                }
                if (next.isMayChooseNewTargets()) {
                    next.setupNewTargets(p);
                }
            }
            p.getGame().getStack().add(next);
        }
    }

    /** An ability's root, and for a trigger on the stack the ability it wraps: the play effect of a trigger asks
     *  with the wrapped ability, and the stack resolves its wrapper (a Miracle; registry O-193). */
    private static SpellAbility bare(SpellAbility sa) {
        final SpellAbility root = sa.getRootAbility();
        return root instanceof forge.game.trigger.WrappedAbility
                ? ((forge.game.trigger.WrappedAbility) root).getWrappedAbility() : root;
    }

    /** Play it or not, then the engine's cast procedure. An effect that asked the seat whether to play just
     *  before is not asked twice. */
    @Override
    public boolean playSaFromPlayEffect(SpellAbility tgtSA) {
        Census.entered(getGame(), getPlayer(), "playSaFromPlayEffect", "tgtSA", Census.str(tgtSA));
        if (STOCK_PLAYS || !live()) {
            return super.playSaFromPlayEffect(tgtSA);
        }
        // the attempt begins at the yes: asked here, or by the play effect now resolving (confirmAction), with
        // any ask between them (the half of a split card) part of the attempt
        final SpellAbility resolving = getGame().getStack().getResolvingAbility();
        final boolean agreed = playConfirmed != null && resolving != null
                && bare(playConfirmed) == bare(resolving);
        long from = agreed ? playConfirmedAt : V2Frame.lastAsk(getGame()) + 1;
        playConfirmed = null;
        if (!agreed) {
            final V2Asks.Once<Boolean> stock = new V2Asks.Once<>(() -> super.playSaFromPlayEffect(tgtSA));
            final boolean yes = asks.decide("playSaFromPlayEffect(SpellAbility)", tgtSA, null, true, stock::get);
            if (stock.taken() || !yes) {
                return yes;         // a fault or a void game: the heuristic decided, and played
            }
        }
        return dropIfRefused(PlaySpellAbility.playSpellAbility(this, getPlayer(), tgtSA), from, "cast_refused");
    }

    /** Whether a cost can be paid, by the engine's own test of its parts and the listing's bound on its mana.
     *  True wherever neither can tell. */
    private boolean payable(Cost cost, SpellAbility sa) {
        if (V2Judge.free()) {
            return true;        // a judged play is bounded by nothing
        }
        final boolean[] bound = {false};        // the no is the mana bound's, and not the engine's own test's
        final boolean yes = payable(getGame(), getPlayer(), cost, sa, bound);
        if (!yes && bound[0] && AUDIT > 0 && !V2Probe.on() && !V2Judge.on()) {
            payableCheck(cost, sa);
        }
        return yes;
    }

    /** The same for a recorded seat, which asks nothing where a payment cannot be made (interface version 7, point
     *  7). */
    static boolean payable(Game g, Player p, Cost cost, SpellAbility sa, boolean[] bound) {
        return V2Opt.quiet(g, "payable", () -> {
            try {
                if (!cost.canPay(sa, p, true)) {
                    return false;
                }
                final forge.game.cost.CostPartMana mc = cost.getCostMana();
                if (mc == null) {
                    return true;
                }
                final forge.game.mana.ManaCostBeingPaid left = manaOf(mc, sa);
                final List<Card> cards = V2Opt.sources(g, p);
                final V2Check.Board board = V2Check.board(g, p, cards);
                // the cost is read as written: where something in play changes costs, or gives a spell a keyword
                // once it is on the stack (Inspiring Statuary's improvise), it is not known too dear (O-197;
                // Astra's review of the build, 1f). What the cost's own keywords may pay is counted.
                if (board.reducers || board.stackGrant || board.costWild || V2Check.lowersItself(sa)) {
                    return true;
                }
                final V2Check.Keys keys = V2Check.keys(board, sa, sa.getHostCard(), cost.hasTapCost(), 0);
                bound[0] = !V2Check.rest(board, sa, left.getUnpaidShards(), null, false, keys, null);
                return !bound[0];
            } catch (RuntimeException e) {
                bound[0] = false;
                return true;
            }
        });
    }

    private static int payablePrinted;

    /**
     * The audit's cross-check of a yes that {@link #payable} removes off priority (an optional cost, a payment
     * to prevent an effect, a trigger's cost; registry O-201). No judged play is made there, since nothing marks
     * the game inside a resolution. The heuristic's own test of the payment is put beside the bound's no: where it
     * would pay, the bound closed a payable answer. It is no judge: a no of both shows nothing.
     */
    private void payableCheck(Cost cost, SpellAbility sa) {
        count("payable_no");
        boolean can;
        try {
            can = V2Opt.quiet(getGame(), "payable_check", () -> forge.ai.ComputerUtilMana.canPayManaCost(
                    manaOf(cost.getCostMana(), sa), sa, getPlayer(),
                    false));
        } catch (RuntimeException e) {
            count("payable_no:error");
            return;
        }
        if (can) {
            count("payable_no:heuristic_yes");
            if (payablePrinted++ < 60) {
                System.err.println("[v2-check] PAYABLE_UNSOUND "
                        + sa.getHostCard() + " | " + V2Opt.trunc(String.valueOf(sa)).replace('\n', ' ') + " | cost "
                        + cost + " | turn " + getGame().getPhaseHandler().getTurn() + " "
                        + getGame().getPhaseHandler().getPhase());
            }
        }
    }

    /** The mana part of a cost paid at resolution, an X in it as the number the payment will take
     *  ({@code PlaySpellAbility.payManaCost}; interface version 7, point 15). */
    private static forge.game.mana.ManaCostBeingPaid manaOf(forge.game.cost.CostPartMana mc, SpellAbility sa) {
        final forge.game.mana.ManaCostBeingPaid out = new forge.game.mana.ManaCostBeingPaid(mc.getManaCostFor(sa));
        if (mc.getAmountOfX() > 0) {
            final String x = sa.getParamOrDefault("XAlternative", sa.getSVar("X"));
            if (!"Count$xPaid".equals(x) && !x.isEmpty()) {
                out.setXManaCostPaid(forge.game.ability.AbilityUtils.calculateAmount(sa.getHostCard(), x, sa),
                        sa.getXColor());
            } else if (sa.getXManaCostPaid() != null) {
                out.setXManaCostPaid(sa.getXManaCostPaid(), sa.getXColor());
            }
        }
        return out;
    }

    private static String need(Cost cost, SpellAbility sa) {
        try {
            final forge.game.cost.CostPartMana mc = cost.getCostMana();
            if (mc == null) {
                return null;
            }
            final String need = V2Pay.need(manaOf(mc, sa));
            return need.equals("[]") && mc.getAmountOfX() > 0 ? "[{\"num\":0}]" : need;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** Pay or not, then a person's payment at resolution, each part and the mana by the seat's asks. */
    private boolean payOrNot(String cb, String subj, Cost cost, SpellAbility sa, String prompt,
            java.util.function.BooleanSupplier heuristic, Object... given) {
        final V2Asks.Once<Boolean> stock = new V2Asks.Once<>(heuristic::getAsBoolean);
        final long before = V2Frame.lastAsk(getGame());
        final boolean yes = asks.decide(cb, sa, subj, need(cost, sa), payable(cost, sa), stock::get,
                given);
        if (stock.taken() || !yes) {
            return yes;
        }
        // a yes whose payment the engine refuses did not stand (point 10; Astra's review of the build, 5b)
        return dropIfRefused(PlaySpellAbility.payCostDuringAbilityResolve(this, getPlayer(), cost, sa, prompt),
                before + 1, "pay_refused");
    }

    @Override
    public boolean payCostToPreventEffect(Cost cost, SpellAbility sa, boolean alreadyPaid,
            FCollectionView<Player> allPayers) {
        Census.entered(getGame(), getPlayer(), "payCostToPreventEffect",
                ChoiceDirective.preventKey(sa, alreadyPaid, allPayers));
        if (STOCK_PLAYS || !live()) {
            return super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
        }
        if (alreadyPaid) {
            count("unless_already_paid");       // another player paid: paying again changes nothing
            return false;
        }
        return payOrNot("payCostToPreventEffect(Cost,SpellAbility,boolean,FCollectionView)", null, cost, sa, null,
                () -> super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers), V2Asks.players(allPayers));
    }

    @Override
    public boolean payCombatCost(Card card, Cost cost, SpellAbility sa, String prompt) {
        Census.entered(getGame(), getPlayer(), "payCombatCost", "card", Census.str(card), "sa", Census.str(sa), "prompt", prompt);
        if (STOCK_PLAYS || !live()) {
            return super.payCombatCost(card, cost, sa, prompt);
        }
        if (cost.isOnlyManaCost() && cost.getTotalMana().isZero()) {
            return PlaySpellAbility.payCostDuringAbilityResolve(this, getPlayer(), cost, sa, prompt);
        }
        return payOrNot("payCombatCost(Card,Cost,SpellAbility,String)",
                card == null ? null : "{\"e\":" + card.getId() + "}", cost, sa, prompt,
                () -> super.payCombatCost(card, cost, sa, prompt));
    }

    @Override
    public boolean payCostDuringRoll(Cost cost, SpellAbility sa) {
        Census.entered(getGame(), getPlayer(), "payCostDuringRoll", "sa", Census.str(sa));
        if (STOCK_PLAYS || !live()) {
            return super.payCostDuringRoll(cost, sa);
        }
        return payOrNot("payCostDuringRoll(Cost,SpellAbility)", null, cost, sa, null,
                () -> super.payCostDuringRoll(cost, sa));
    }

    @Override
    public Map<Card, Integer> assignCombatDamage(Card attacker, CardCollectionView blockers,
            CardCollectionView remaining, int damageDealt, GameEntity defender, boolean overrideOrder) {
        Census.entered(getGame(), getPlayer(), "assignCombatDamage", "attacker", Census.str(attacker), "blockers", Census.sz(blockers), "remaining", Census.sz(remaining), "damageDealt", damageDealt, "defender", Census.str(defender), "overrideOrder", overrideOrder);
        if (STOCK_DAMAGE || !live()) {
            return super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
        }
        return V2Damage.assign(asks, attacker, blockers, damageDealt, defender, overrideOrder,
                () -> super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder));
    }

    @Override
    public boolean chooseTargetsFor(SpellAbility currentAbility) {
        Census.entered(getGame(), getPlayer(), "chooseTargetsFor", "currentAbility", Census.str(currentAbility));
        if (STOCK_TARGETS || !live()) {
            return super.chooseTargetsFor(currentAbility);
        }
        return step(V2Targets.CB, V2Targets.CB, false, false,
                () -> V2Targets.choose(this, asks, currentAbility, () -> super.chooseTargetsFor(currentAbility)));
    }

    @Override
    public forge.game.spellability.TargetChoices chooseNewTargetsFor(SpellAbility ability,
            java.util.function.Predicate<GameObject> filter, boolean optional) {
        Census.entered(getGame(), getPlayer(), "chooseNewTargetsFor", "ability", Census.str(ability), "optional", optional);
        if (STOCK_TARGETS || !live()) {
            return super.chooseNewTargetsFor(ability, filter, optional);
        }
        return V2Targets.chooseNew(this, asks, ability, filter, optional,
                () -> super.chooseNewTargetsFor(ability, filter, optional));
    }

    // ------------------------------------------------------------------
    // the asks (V2Asks builds each; the stock answer is this controller's own)

    @Override
    public Object vote(SpellAbility sa, String prompt, List<Object> options,
            com.google.common.collect.ListMultimap<Object, Player> votes, Player forPlayer, boolean optional) {
        Census.entered(getGame(), getPlayer(), "vote", "sa", Census.str(sa), "prompt", prompt, "options", Census.sz(options), "votes", Census.sz(votes), "forPlayer", Census.str(forPlayer), "optional", optional);
        if (!live()) {
            return super.vote(sa, prompt, options, votes, forPlayer, optional);
        }
        return asks.vote(sa, options, optional, () -> super.vote(sa, prompt, options, votes, forPlayer, optional));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardUnlessType(int num, CardCollectionView hand, String[] unlessTypes,
            SpellAbility sa) {
        Census.entered(getGame(), getPlayer(), "chooseCardsToDiscardUnlessType", "min", num, "hand", Census.sz(hand), "sa", Census.str(sa));
        if (!live()) {
            return super.chooseCardsToDiscardUnlessType(num, hand, unlessTypes, sa);
        }
        return asks.chooseCardsToDiscardUnlessType(num, hand, unlessTypes, sa,
                () -> super.chooseCardsToDiscardUnlessType(num, hand, unlessTypes, sa));
    }

    @Override
    public List<Card> exertAttackers(List<Card> attackers) {
        Census.entered(getGame(), getPlayer(), "exertAttackers", "attackers", Census.sz(attackers));
        if (!live()) {
            return super.exertAttackers(attackers);
        }
        return asks.exertAttackers(attackers, () -> super.exertAttackers(attackers));
    }

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        Census.entered(getGame(), getPlayer(), "mulliganKeepHand", "firstPlayer", Census.str(firstPlayer), "cardsToReturn", cardsToReturn);
        if (!live()) {
            return super.mulliganKeepHand(firstPlayer, cardsToReturn);
        }
        return asks.mulliganKeepHand(firstPlayer, () -> super.mulliganKeepHand(firstPlayer, cardsToReturn));
    }

    @Override
    public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options,
            Card cardToShow, Map<String, Object> params) {
        Census.entered(getGame(), getPlayer(), "confirmAction", "sa", Census.str(sa), "message", message, "options", Census.sz(options), "cardToShow", Census.str(cardToShow), "params", Census.sz(params));
        if (!live()) {
            return super.confirmAction(sa, mode, message, options, cardToShow, params);
        }
        final boolean yes = asks.confirmAction(sa, mode, cardToShow,
                () -> super.confirmAction(sa, mode, message, options, cardToShow, params));
        if (yes && sa != null && sa.getApi() == forge.game.ability.ApiType.Play) {
            playConfirmed = sa;
            playConfirmedAt = V2Frame.lastAsk(getGame());
        }
        return yes;
    }

    @Override
    public boolean confirmTrigger(WrappedAbility wrapper) {
        Census.entered(getGame(), getPlayer(), "confirmTrigger", "wrapper", Census.str(wrapper));
        if (!live()) {
            return super.confirmTrigger(wrapper);
        }
        // a trigger that is paid for as it resolves: where the cost cannot be paid a yes is a no, so none is asked
        final SpellAbility wrapped = wrapper.getWrappedAbility();
        final Cost cost = wrapped == null || STOCK_PLAYS ? null : wrapped.getPayCosts();
        if (cost != null && !payable(cost, wrapped)) {
            count("cannot_pay:confirmTrigger(WrappedAbility)");
            return false;
        }
        return asks.confirmTrigger(wrapper, () -> super.confirmTrigger(wrapper));
    }

    @Override
    public boolean confirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA,
            GameEntity affected, String question) {
        Census.entered(getGame(), getPlayer(), "confirmReplacementEffect", "effectSA", Census.str(effectSA), "affected", Census.str(affected), "question", question);
        if (!live()) {
            return super.confirmReplacementEffect(replacementEffect, effectSA, affected, question);
        }
        return asks.confirmReplacementEffect(effectSA, affected,
                () -> super.confirmReplacementEffect(replacementEffect, effectSA, affected, question));
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultVal) {
        Census.entered(getGame(), getPlayer(), "chooseBinary", "sa", Census.str(sa), "question", question, "defaultVal", defaultVal);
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
        Census.entered(getGame(), getPlayer(), "willPutCardOnTop", "c", Census.str(c));
        if (!live()) {
            return super.willPutCardOnTop(c);
        }
        return asks.willPutCardOnTop(c, () -> super.willPutCardOnTop(c));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        Census.entered(getGame(), getPlayer(), "chooseNumber", "sa", Census.str(sa), "title", title, "min", min, "max", max);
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
        Census.entered(getGame(), getPlayer(), "chooseNumber", "sa", Census.str(sa), "title", title, "options", Census.sz(options), "relatedPlayer", Census.str(relatedPlayer));
        if (!live()) {
            return super.chooseNumber(sa, title, options, relatedPlayer);
        }
        return asks.chooseNumber(sa, options, relatedPlayer, () -> super.chooseNumber(sa, title, options, relatedPlayer));
    }

    @Override
    public int chooseNumberForKeywordCost(SpellAbility sa, Cost cost, KeywordInterface keyword, String prompt, int max) {
        Census.entered(getGame(), getPlayer(), "chooseNumberForKeywordCost", "sa", Census.str(sa), "prompt", prompt, "max", max);
        if (!live()) {
            return super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max);
        }
        return asks.chooseNumberForKeywordCost(sa, cost, max,
                () -> super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max));
    }

    @Override
    public Player chooseStartingPlayer(boolean isFirstGame) {
        Census.entered(getGame(), getPlayer(), "chooseStartingPlayer", "isFirstGame", isFirstGame);
        if (!live()) {
            return super.chooseStartingPlayer(isFirstGame);
        }
        return asks.chooseStartingPlayer(() -> super.chooseStartingPlayer(isFirstGame));
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal,
            SpellAbility sa, String title, boolean isOptional, Player targetedPlayer, Map<String, Object> params) {
        Census.entered(getGame(), getPlayer(), "chooseSingleEntityForEffect", "optionList", Census.sz(optionList), "sa", Census.str(sa), "title", title, "isOptional", isOptional, "targetedPlayer", Census.str(targetedPlayer), "params", Census.sz(params));
        if (!live()) {
            return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params);
        }
        return asks.chooseSingleEntityForEffect(optionList, delayedReveal, sa, isOptional, targetedPlayer,
                () -> super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer,
                        params));
    }

    @Override
    public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
            CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
        Census.entered(getGame(), getPlayer(), "chooseSingleCardForZoneChange", "origin", Census.sz(origin), "sa", Census.str(sa), "fetchList", Census.sz(fetchList), "selectPrompt", selectPrompt, "isOptional", isOptional, "decider", Census.str(decider));
        if (!live()) {
            return super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt,
                    isOptional, decider);
        }
        return asks.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, isOptional,
                () -> super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt,
                        isOptional, decider));
    }

    @Override
    public SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
            Map<String, Object> params) {
        Census.entered(getGame(), getPlayer(), "chooseSingleSpellForEffect", "spells", Census.sz(spells), "sa", Census.str(sa), "title", title, "params", Census.sz(params));
        if (!live()) {
            return super.chooseSingleSpellForEffect(spells, sa, title, params);
        }
        return asks.chooseSingleSpellForEffect(spells, sa, () -> super.chooseSingleSpellForEffect(spells, sa, title, params));
    }

    @Override
    public ReplacementEffect chooseSingleReplacementEffect(List<ReplacementEffect> possibleReplacers) {
        Census.entered(getGame(), getPlayer(), "chooseSingleReplacementEffect", "possibleReplacers", Census.sz(possibleReplacers));
        if (!live()) {
            return super.chooseSingleReplacementEffect(possibleReplacers);
        }
        return asks.chooseSingleReplacementEffect(possibleReplacers,
                () -> super.chooseSingleReplacementEffect(possibleReplacers));
    }

    @Override
    public StaticAbility chooseSingleStaticAbility(List<StaticAbility> possibleStatics) {
        Census.entered(getGame(), getPlayer(), "chooseSingleStaticAbility", "possibleStatics", Census.sz(possibleStatics));
        if (!live()) {
            return super.chooseSingleStaticAbility(possibleStatics);
        }
        return asks.chooseSingleStaticAbility(possibleStatics, () -> super.chooseSingleStaticAbility(possibleStatics));
    }

    @Override
    public byte chooseColor(String message, SpellAbility sa, ColorSet colors) {
        Census.entered(getGame(), getPlayer(), "chooseColor", "message", message, "sa", Census.str(sa));
        if (!live()) {
            return super.chooseColor(message, sa, colors);
        }
        final V2Pay.Making m = making != null && making.ma == sa ? making : null;
        if (m == null) {
            return asks.chooseColor(sa, colors, () -> super.chooseColor(message, sa, colors));
        }
        // a source tapped in a payment: the colours still able to pay (interface version 7, point 13)
        final ColorSet read = V2Judge.free() && !V2Judge.collecting() ? null : V2Pay.menu(this, m, colors, true);
        final ColorSet menu = V2Judge.free() ? V2Pay.menu(this, m, colors, false) : read;
        final byte color = asks.chooseColor(sa, menu, () -> super.chooseColor(message, sa, menu));
        if (V2Judge.collecting() && !read.hasAnyColor(color)) {
            m.cut(forge.card.MagicColor.toShortString(color));
        }
        return color;
    }

    @Override
    public byte chooseColorAllowColorless(String message, Card card, ColorSet colors) {
        Census.entered(getGame(), getPlayer(), "chooseColorAllowColorless", "message", message, "card", Census.str(card));
        if (!live()) {
            return super.chooseColorAllowColorless(message, card, colors);
        }
        return asks.chooseColorAllowColorless(card, colors, () -> super.chooseColorAllowColorless(message, card, colors));
    }

    /** The colour a card of several colours is tapped as for convoke, colourless among them where it pays a part. */
    byte convokeColor(Card card, ColorSet colors, boolean colorless) {
        final String message = "Convoke " + card + " for which color?";
        if (colorless || !live()) {
            return chooseColorAllowColorless(message, card, colors);
        }
        Census.entered(getGame(), getPlayer(), "chooseColorAllowColorless", "message", message, "card", Census.str(card));
        return asks.chooseColorAllowColorless(card, colors, false,
                () -> super.chooseColorAllowColorless(message, card, colors));
    }

    @Override
    public ColorSet chooseColors(String message, SpellAbility sa, int min, int max, ColorSet options) {
        Census.entered(getGame(), getPlayer(), "chooseColors", "message", message, "sa", Census.str(sa), "min", min, "max", max);
        if (!live()) {
            return super.chooseColors(message, sa, min, max, options);
        }
        return asks.chooseColors(sa, min, max, options, () -> super.chooseColors(message, sa, min, max, options));
    }

    @Override
    public CounterType chooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        Census.entered(getGame(), getPlayer(), "chooseCounterType", "options", Census.sz(options), "sa", Census.str(sa), "prompt", prompt, "params", Census.sz(params));
        if (!live()) {
            return super.chooseCounterType(options, sa, prompt, params);
        }
        return asks.chooseCounterType(options, sa, () -> super.chooseCounterType(options, sa, prompt, params));
    }

    @Override
    public String chooseProtectionType(SpellAbility sa, List<String> choices) {
        Census.entered(getGame(), getPlayer(), "chooseProtectionType", "sa", Census.str(sa), "choices", Census.sz(choices));
        if (!live()) {
            return super.chooseProtectionType(sa, choices);
        }
        return asks.chooseProtectionType(sa, choices, () -> super.chooseProtectionType(sa, choices));
    }

    @Override
    public String chooseSomeType(String kindOfType, SpellAbility sa, Collection<String> validTypes, boolean isOptional) {
        Census.entered(getGame(), getPlayer(), "chooseSomeType", "kindOfType", kindOfType, "sa", Census.str(sa), "validTypes", Census.sz(validTypes), "isOptional", isOptional);
        if (!live()) {
            return super.chooseSomeType(kindOfType, sa, validTypes, isOptional);
        }
        return asks.chooseSomeType(sa, validTypes, () -> super.chooseSomeType(kindOfType, sa, validTypes, isOptional));
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        Census.entered(getGame(), getPlayer(), "tuckCardsViaMulligan", "hand", Census.sz(hand), "cardsToReturn", cardsToReturn);
        if (!live()) {
            return super.tuckCardsViaMulligan(hand, cardsToReturn);
        }
        return asks.tuckCardsViaMulligan(hand, cardsToReturn, () -> super.tuckCardsViaMulligan(hand, cardsToReturn));
    }

    @Override
    public <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max,
            DelayedReveal delayedReveal, SpellAbility sa, String title, Player targetedPlayer, Map<String, Object> params) {
        Census.entered(getGame(), getPlayer(), "chooseEntitiesForEffect", "optionList", Census.sz(optionList), "min", min, "max", max, "sa", Census.str(sa), "title", title, "targetedPlayer", Census.str(targetedPlayer), "params", Census.sz(params));
        if (!live()) {
            return super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params);
        }
        return asks.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, targetedPlayer,
                () -> super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params));
    }

    @Override
    public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min,
            int max, boolean isOptional, Map<String, Object> params) {
        Census.entered(getGame(), getPlayer(), "chooseCardsForEffect", "sourceList", Census.sz(sourceList), "sa", Census.str(sa), "title", title, "min", min, "max", max, "isOptional", isOptional, "params", Census.sz(params));
        if (!live()) {
            return super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        }
        return asks.chooseCardsForEffect(sourceList, sa, min, max, isOptional,
                () -> super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection validCards, int min,
            int max, DelayedReveal delayedReveal) {
        // the stock seat counts this callback with the cards the effect reveals to it (CensusPlayerController)
        Census.entered(getGame(), getPlayer(), "chooseCardsToDiscardFrom", "playerDiscard", Census.str(p), "sa",
                Census.str(sa), "validCards", Census.sz(validCards), "min", min, "max", max, "revealed",
                delayedReveal == null ? 0 : delayedReveal.getCards().size());
        if (!live()) {
            return super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal);
        }
        return asks.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal,
                () -> new CardCollection(super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal)));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        Census.entered(getGame(), getPlayer(), "chooseCardsToDiscardToMaximumHandSize", "numDiscard", numDiscard);
        if (!live()) {
            return super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
        }
        return asks.chooseCardsToDiscardToMaximumHandSize(numDiscard,
                () -> super.chooseCardsToDiscardToMaximumHandSize(numDiscard));
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets,
            String message) {
        Census.entered(getGame(), getPlayer(), "choosePermanentsToSacrifice", "sa", Census.str(sa), "min", min, "max", max, "validTargets", Census.sz(validTargets), "message", message);
        if (!live()) {
            return super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        }
        return asks.choosePermanentsToSacrifice(sa, min, max, validTargets,
                () -> super.choosePermanentsToSacrifice(sa, min, max, validTargets, message));
    }

    @Override
    public CardCollectionView chooseCardsToRevealFromHand(int min, int max, CardCollectionView valid) {
        Census.entered(getGame(), getPlayer(), "chooseCardsToRevealFromHand", "min", min, "max", max, "valid", Census.sz(valid));
        if (!live()) {
            return super.chooseCardsToRevealFromHand(min, max, valid);
        }
        return asks.chooseCardsToRevealFromHand(min, max, valid,
                () -> super.chooseCardsToRevealFromHand(min, max, valid));
    }

    @Override
    public List<SpellAbility> chooseSaToActivateFromOpeningHand(List<SpellAbility> usableFromOpeningHand) {
        Census.entered(getGame(), getPlayer(), "chooseSaToActivateFromOpeningHand", "usableFromOpeningHand", Census.sz(usableFromOpeningHand));
        if (!live()) {
            return super.chooseSaToActivateFromOpeningHand(usableFromOpeningHand);
        }
        return asks.chooseSaToActivateFromOpeningHand(usableFromOpeningHand,
                () -> super.chooseSaToActivateFromOpeningHand(usableFromOpeningHand));
    }

    @Override
    public org.apache.commons.lang3.tuple.Pair<forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject>
            chooseTarget(SpellAbility sa, List<org.apache.commons.lang3.tuple.Pair<
                    forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject>> allTargets) {
        Census.entered(getGame(), getPlayer(), "chooseTarget", "sa", Census.str(sa), "allTargets", Census.sz(allTargets));
        if (!live()) {
            return super.chooseTarget(sa, allTargets);
        }
        return asks.chooseTarget(sa, allTargets, () -> super.chooseTarget(sa, allTargets));
    }

    @Override
    public String chooseKeywordForPump(List<String> options, SpellAbility sa, String prompt, Card tgtCard) {
        Census.entered(getGame(), getPlayer(), "chooseKeywordForPump", "options", Census.sz(options), "sa", Census.str(sa), "prompt", prompt, "tgtCard", Census.str(tgtCard));
        if (!live()) {
            return super.chooseKeywordForPump(options, sa, prompt, tgtCard);
        }
        return asks.chooseKeywordForPump(options, sa, tgtCard, () -> super.chooseKeywordForPump(options, sa, prompt, tgtCard));
    }

    /** A card's name over the faces of the game's pool that pass the engine's test, in name order (interface
     *  version 6, point 8). */
    @Override
    public String chooseCardName(SpellAbility sa, java.util.function.Predicate<forge.card.ICardFace> cpp, String valid,
            String message) {
        Census.entered(getGame(), getPlayer(), "chooseCardName", "sa", Census.str(sa), "valid", valid, "message",
                message);
        if (!live()) {
            return super.chooseCardName(sa, cpp, valid, message);
        }
        return asks.cardName("chooseCardName(SpellAbility,Predicate,String,String)", sa, V2Names.menu(getGame(), cpp));
    }

    /** A card's name of a list the effect gives, offered as given (interface version 6, point 8). */
    @Override
    public String chooseCardName(SpellAbility sa, List<forge.card.ICardFace> faces, String message) {
        Census.entered(getGame(), getPlayer(), "chooseCardName", "sa", Census.str(sa), "faces", Census.sz(faces),
                "message", message);
        if (!live()) {
            return super.chooseCardName(sa, faces, message);
        }
        List<String> names = new ArrayList<>();
        for (forge.card.ICardFace f : faces) {
            if (f != null && !names.contains(f.getName())) {
                names.add(f.getName());
            }
        }
        return asks.cardName("chooseCardName(SpellAbility,List,String)", sa, names);
    }

    /** Which of two piles, each shown as the effect shows it (interface version 6, point 8). */
    @Override
    public boolean chooseCardsPile(SpellAbility sa, CardCollectionView pile1, CardCollectionView pile2, String faceUp) {
        Census.entered(getGame(), getPlayer(), "chooseCardsPile", "sa", Census.str(sa), "pile1", Census.sz(pile1),
                "pile2", Census.sz(pile2), "faceUp", faceUp);
        if (!live()) {
            return super.chooseCardsPile(sa, pile1, pile2, faceUp);
        }
        return asks.chooseCardsPile(sa, pile1, pile2, faceUp, () -> super.chooseCardsPile(sa, pile1, pile2, faceUp));
    }

    @Override
    public forge.card.ICardFace chooseSingleCardFace(SpellAbility sa, List<forge.card.ICardFace> faces, String message) {
        Census.entered(getGame(), getPlayer(), "chooseSingleCardFace", "sa", Census.str(sa), "faces", Census.sz(faces), "message", message);
        if (!live()) {
            return super.chooseSingleCardFace(sa, faces, message);
        }
        return asks.chooseSingleCardFace(sa, faces, () -> super.chooseSingleCardFace(sa, faces, message));
    }

    @Override
    public List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
            int num, Map<String, Object> params) {
        Census.entered(getGame(), getPlayer(), "chooseSpellAbilitiesForEffect", "spells", Census.sz(spells), "sa", Census.str(sa), "title", title, "num", num, "params", Census.sz(params));
        if (!live()) {
            return super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params);
        }
        return asks.chooseSpellAbilitiesForEffect(spells, sa, num,
                () -> super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params));
    }

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num,
            boolean allowRepeat) {
        Census.entered(getGame(), getPlayer(), "chooseModeForAbility", "sa", Census.str(sa), "possible", Census.sz(possible), "min", min, "num", num, "allowRepeat", allowRepeat);
        if (!live()) {
            return super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
        }
        return asks.chooseModeForAbility(sa, possible, min, num, allowRepeat,
                () -> super.chooseModeForAbility(sa, possible, min, num, allowRepeat));
    }

    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        Census.entered(getGame(), getPlayer(), "orderSimultaneousSa", "activePlayerSAs", Census.sz(activePlayerSAs));
        if (!live()) {
            return super.orderSimultaneousSa(activePlayerSAs);
        }
        // the answer's first item resolves first; at a fault the heuristic's list, whose first item resolves last
        // under its own push, is turned round for the push below (registry O-202)
        return asks.orderSimultaneousSa(activePlayerSAs,
                () -> V2Asks.turned(super.orderSimultaneousSa(activePlayerSAs)));
    }

    @Override
    public CardCollectionView orderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
        Census.entered(getGame(), getPlayer(), "orderMoveToZoneList", "cards", Census.sz(cards), "source", Census.str(source));
        if (!live()) {
            return super.orderMoveToZoneList(cards, destinationZone, source);
        }
        return asks.orderMoveToZoneList(cards, destinationZone, source, () -> super.orderMoveToZoneList(cards, destinationZone, source));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN) {
        Census.entered(getGame(), getPlayer(), "arrangeForScry", "topN", Census.sz(topN));
        if (!live()) {
            return super.arrangeForScry(topN);
        }
        return asks.arrangeForScry(topN, () -> super.arrangeForScry(topN));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN) {
        Census.entered(getGame(), getPlayer(), "arrangeForSurveil", "topN", Census.sz(topN));
        if (!live()) {
            return super.arrangeForSurveil(topN);
        }
        return asks.arrangeForSurveil(topN, () -> super.arrangeForSurveil(topN));
    }

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        Census.entered(getGame(), getPlayer(), "declareAttackers", "attacker", Census.str(attacker));
        if (!live()) {
            super.declareAttackers(attacker, combat);
            return;
        }
        asks.declareAttackers(attacker, combat, () -> super.declareAttackers(attacker, combat));
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        Census.entered(getGame(), getPlayer(), "declareBlockers", "defender", Census.str(defender));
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
        Census.entered(getGame(), getPlayer(), "reveal", "cards", Census.sz(cards), "owner", Census.str(owner), "messagePrefix", messagePrefix, "addSuffix", addSuffix);
        if (V2Frame.on(getGame())) {
            asks.shown(V2Asks.<Card>list(cards), zone, asks.seat(owner), "reveal");
        }
        // the heuristic is told as well: it still answers targets and payment for the seat, from its memory
        super.reveal(cards, zone, owner, messagePrefix, addSuffix);
    }

    @Override
    public void reveal(List<CardView> cards, ZoneType zone, PlayerView owner, String messagePrefix, boolean addSuffix) {
        Census.entered(getGame(), getPlayer(), "reveal", "cards", Census.sz(cards), "messagePrefix", messagePrefix, "addSuffix", addSuffix);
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
        Census.entered(getGame(), getPlayer(), "notifyOfValue", "saSource", Census.str(saSource), "value", value);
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
