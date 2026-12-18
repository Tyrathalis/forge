package forge.ai.anvil;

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
        super(game, p, lp);
        this.ai = new PlayerControllerAi(game, p, lp);
        this.answerer = answerer;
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
            count("coverage:" + callback);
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
            listed = V2Opt.listing(g, p);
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
        if (!opts.isEmpty()) {
            pick = answerer.one(g, p, a.cb, a.opts.size(), true);
            a.logp = answerer.logp();
        }
        long s = V2Frame.ask(g, p, a);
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
        return super.getAbilityToPlay(hostCard, abilities, triggerEvent);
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
    // what the bare controller leaves to its subclasses beside the decisions

    @Override
    public void resetAtEndOfTurn() {
        ai.resetAtEndOfTurn();      // the heuristic's memory of the turn, kept in step for the calls it answers
    }
}
