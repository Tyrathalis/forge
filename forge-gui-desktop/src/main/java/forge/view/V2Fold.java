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

    /** The priority ask of a game whose digest is printed whole; -1: none. */
    private static final int FULL = Integer.getInteger("anvil.v2.fold.full", -1);
    private static int asks;

    private static final String DIR = System.getProperty("anvil.v2.fold");
    private static PrintWriter out;
    private static Game game;
    /** How often each callback was made and each engine event was posted, those of an undone play among them. */
    private static final java.util.Map<String, Integer> CALLS = new java.util.TreeMap<>();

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
        CALLS.clear();
        asks = 0;
        Census.atCallback = (at, name) -> {
            if (at != game) {
                return;
            }
            CALLS.merge(name, 1, Integer::sum);
            if (name.equals("chooseSpellAbilityToPlay")) {
                fold(at);
            }
        };
        g.subscribeToEvents(new Object() {
            @com.google.common.eventbus.Subscribe
            public void event(final forge.game.event.GameEvent e) {
                CALLS.merge("event " + e.getClass().getSimpleName(), 1, Integer::sum);
            }
        });
    }

    static void end() {
        if (out != null) {
            fold(game);
            out.println("calls " + CALLS);
            out.close();
            out = null;
            Census.atCallback = null;
        }
    }

    /** A printed name without the engine's ids: an effect and a copy are named with them ("Static Effect #5548",
     *  "Grizzly Bears (12)"), and they count up over a worker's life, so that two arms of one game would differ. */
    static String plain(String s) {
        return s.replaceAll(" ?\\(\\d+\\)| ?#\\d+", "");
    }

    private static void fold(Game g) {
        if (g != game || out == null) {
            return;
        }
        final List<String> d = new java.util.ArrayList<>(ForkFidelityCheck.digest(g, true));
        d.replaceAll(V2Fold::plain);
        if (asks++ == FULL) {
            System.err.println("[v2-fold] ask " + FULL + "\n" + String.join("\n", d));
        }
        final StringBuilder memory = new StringBuilder();
        for (Player p : g.getRegisteredPlayers()) {
            if (p.getController() instanceof PlayerControllerAi) {
                for (AiCardMemory.MemorySet set : AiCardMemory.MemorySet.values()) {
                    final List<String> held = new java.util.ArrayList<>();
                    for (Object o : AiCardMemory.getMemorySet(p, set)) {
                        held.add(plain(String.valueOf(o)));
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
