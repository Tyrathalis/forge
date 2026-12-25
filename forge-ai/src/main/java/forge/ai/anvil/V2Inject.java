package forge.ai.anvil;

import java.util.function.Supplier;

import forge.ai.anvil.V2Controller.Proof;
import forge.ai.anvil.V2Controller.Refused;

/**
 * Where a refusal of the undo point's proof ({@link Proof}) lands inside an action of the model's seat: at
 * an ask of the seat's own, at a step the engine reads a cancel from, or once the answer it waits on is applied. In
 * play there is no proof and nothing is injected.
 */
final class V2Inject {
    private final V2Controller seat;
    /** The callbacks met inside the open action, by which the proof plans. */
    int calls;
    /** Whether a refusal is planned for the open action or has landed in it, so that no other is. */
    boolean injected;

    V2Inject(V2Controller seat) {
        this.seat = seat;
    }

    /** An ask of the seat's own is put inside the open action: what a refusal of it is counted after. A throw of
     *  the proof's that waits on an answer lands here, at the next ask the action reaches. */
    void atAsk(String callback) {
        if (seat.open != null && seat.stockDepth == 0) {
            landWaiting(callback, true);
            seat.last = callback;
        }
    }

    /** The undo point's proof injects at the seat's own asks inside an open action as it does at the heuristic's
     *  callbacks (O-167): a throw there unwinds the engine's procedure from inside a step the model answers. It is
     *  planned once the ask is written and answered and lands when the game has gone on from the answer (O-192): at the
     *  first callback the action reaches once the answer is applied ({@link #landWaiting}), or at the action's end. A
     *  throw inside the ask's own put came before the engine had the answer, so the undo was read with nothing of the
     *  step applied. A refusal planned at the callback that opens the step ({@link #step}) takes its answer here, at
     *  the step's first ask. An ask has no cancel of its own to inject. */
    void injectAfterAsk(String callback, boolean choice) {
        Proof pr = V2Controller.proof;
        if (pr == null || seat.open == null || seat.stockDepth != 0 || V2Probe.on()) {
            return;
        }
        if (armed != null) {
            if (answered == null) {
                answered(callback);
            }
            return;
        }
        if (choice && !injected && (pr.inject(seat.getGame(), ++calls, callback, false) & ~Proof.ASKED) == Proof.THROW) {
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
    String armed;
    /** Its kind, Proof.THROW or Proof.CANCEL. */
    private int armedMode;
    /** The step it was planned at the opening of, by its depth; 0 where it was planned at an ask. */
    private int armedStep;
    /** Whether it was planned for a step that puts an ask alone (Proof.ASKED). */
    private boolean armedIfAsked;
    /** The callback of the first ask the seat answered since it was planned; null while there is none. */
    String answered;
    /** The depth of the step that answer was taken in, while that step is open; 0 once it has ended, and where
     *  the ask was put in no step. */
    int answeredIn;
    /** Whether that step applies each answer before its next ask. */
    private boolean answeredBetween;
    /** The steps of the seat's own that are open inside the action, counted while the proof is on. */
    int steps;
    /** Whether the innermost open step applies each answer before it puts its next ask: a payment plays the
     *  source the seat chose before it asks for the next. A cost part or a targeting node gives its answers to the
     *  engine when the step ends. */
    boolean between;

    /** The waiting throw lands at `at`. */
    private void land(String at) {
        String planned = armed;
        String after = answered;
        armed = null;
        answered = null;
        Proof pr = V2Controller.proof;
        if (pr != null) {
            pr.landed(seat.getGame(), Proof.THROW, planned, after, at);
        }
        seat.asks.injected();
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
    void landWaiting(String callback, boolean ask) {
        if (armed == null || armedMode != Proof.THROW || answered == null || seat.open == null || seat.stockDepth != 0
                || V2Probe.on()) {
            return;
        }
        if (answeredIn == 0 || (ask && answeredBetween && steps == answeredIn)) {
            land(callback);
        }
    }

    /**
     * A step of the seat's own that the engine reads a cancel from (a cost part declined, no number announced, no
     * target chosen, a payment given up), with the proof's injection at it. The proof is given `callback`, the name the
     * step's asks are filed under, so that the name it aims at an ask by meets the step's opening, where a cancel can
     * be planned as well as a throw. A cancel is `cancel` given in place of the step's result at the step's end, so the
     * step's asks are written and answered before it. A throw waits for the step's first answered ask and lands once
     * that answer is applied ({@link #landWaiting}); where the step puts no ask it lands at the step's end, or is
     * passed over where the proof planned it for a step that asks (Proof.ASKED). `name` is what a refusal of the step
     * is counted after, and `applies` says whether the step applies each answer before its next ask.
     */
    <T> T step(String name, String callback, T cancel, boolean applies, Supplier<T> body) {
        if (seat.open != null && seat.stockDepth == 0) {
            landWaiting(name, false);
            seat.last = name;
        }
        Proof pr = V2Controller.proof;
        if (pr == null || seat.open == null || seat.stockDepth != 0 || V2Probe.on()) {
            return body.get();
        }
        final int mine = ++steps;
        if (!injected) {
            final int planned = pr.inject(seat.getGame(), ++calls, callback, true);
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
        if (armed == null || armedStep != mine || seat.open == null) {
            return result;
        }
        if (answered == null && armedIfAsked) {
            // planned for a step that asks, and this one asked nothing: the plan goes on to the next callback
            armed = null;
            injected = false;
            pr.passed(seat.getGame(), callback);
            return result;
        }
        if (armedMode == Proof.CANCEL) {
            String after = answered;
            armed = null;
            answered = null;
            pr.landed(seat.getGame(), Proof.CANCEL, callback, after, "the step's end");
            seat.asks.injected();
            return cancel;
        }
        if (answered == null) {
            land("the step's end");
        }
        armedStep = 0;      // the throw has its answer: it lands at the next callback, or at the action's end
        return result;
    }
}
