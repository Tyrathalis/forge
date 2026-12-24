package forge.view;

import java.io.IOException;
import java.io.PrintWriter;
import java.util.List;

import forge.ai.AiCardMemory;
import forge.ai.PlayerControllerAi;
import forge.ai.anvil.AnvilUndo;
import forge.ai.anvil.Census;
import forge.game.Game;
import forge.game.player.Player;

/**
 * A diagnostic, -Danvil.v2.fold=(directory): at every priority ask of a stock or a recorded seat one line is written
 * to g(game).txt, so that two arms of the same seeds can be compared ask by ask and not by their results alone. A
 * line holds the hash of the forkcheck's hidden digest (the board, both libraries in order and the count of random
 * draws), of the heuristics' memory, of the id counters and of the static counters. It reads and changes nothing.
 */
final class V2Fold {
    /** Writes the static counters by name: which are read grows with the classes an undo has walked, so two arms are
     *  compared on the names both hold. */
    private static final boolean RAW = Boolean.getBoolean("anvil.v2.fold.raw");

    private static final String DIR = System.getProperty("anvil.v2.fold");
    private static PrintWriter out;
    private static Game game;

    private V2Fold() {
    }

    static void start(int idx, Game g) {
        if (DIR == null) {
            return;
        }
        try {
            new java.io.File(DIR).mkdirs();
            out = new PrintWriter(DIR + "/g" + idx + ".txt", "UTF-8");
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
        game = g;
        Census.atPriority = V2Fold::fold;
    }

    static void end() {
        if (out != null) {
            fold(game);
            out.close();
            out = null;
            Census.atPriority = null;
        }
    }

    private static void fold(Game g) {
        if (g != game || out == null) {
            return;
        }
        final List<String> d = ForkFidelityCheck.digest(g, true);
        final StringBuilder memory = new StringBuilder();
        for (Player p : g.getRegisteredPlayers()) {
            if (p.getController() instanceof PlayerControllerAi) {
                for (AiCardMemory.MemorySet set : AiCardMemory.MemorySet.values()) {
                    final List<String> held = new java.util.ArrayList<>();
                    for (Object o : AiCardMemory.getMemorySet(p, set)) {
                        held.add(String.valueOf(o));
                    }
                    java.util.Collections.sort(held);
                    memory.append(set).append(held);
                }
            }
        }
        out.println(d.get(0) + " | " + Integer.toHexString(d.hashCode()) + " "
                + Integer.toHexString(memory.toString().hashCode()) + " "
                + Integer.toHexString(ForkUndoMeasure.PerGame.idCounters().hashCode()) + " "
                + (RAW ? AnvilUndo.staticsText().replace(' ', ';')
                        : Integer.toHexString(AnvilUndo.staticsText().hashCode())));
    }
}
