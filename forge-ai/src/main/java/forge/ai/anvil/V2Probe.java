package forge.ai.anvil;

/**
 * The probe mark of the v2 interface (Anvil's docs/design/v2-interface.md,
 * "The second draft's review"): a callback the engine reaches while it lists
 * options or tests a cost is a probe and never an ask. The depth is raised
 * around a test-mode cost calculation (ComputerUtilMana.calculateManaCost),
 * around the v2 option listing and around a stock seat's own deliberation.
 */
public final class V2Probe {
    private static final ThreadLocal<int[]> DEPTH = ThreadLocal.withInitial(() -> new int[1]);

    private V2Probe() {
    }

    public static void enter() {
        DEPTH.get()[0]++;
    }

    public static void exit() {
        DEPTH.get()[0]--;
    }

    /** A probe of a cost or of the listing on this thread (the heuristic's payability test among them), and not a
     *  stock seat's deliberation as a whole: the probes the loop tripwire names apart (Census, point 7). */
    public static boolean probing() {
        return DEPTH.get()[0] > 0;
    }

    public static boolean on() {
        return DEPTH.get()[0] > 0 || DELIBERATING.get() > 0;
    }

    /** A stock seat's own deliberation, which the heuristic runs on a thread
     *  of its own while the game thread waits: the mark holds on every thread. */
    private static final java.util.concurrent.atomic.AtomicInteger DELIBERATING =
            new java.util.concurrent.atomic.AtomicInteger();

    public static void enterAll() {
        DELIBERATING.incrementAndGet();
    }

    public static void exitAll() {
        DELIBERATING.decrementAndGet();
    }
}
