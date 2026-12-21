package forge.ai.anvil;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.function.Predicate;

import forge.StaticData;
import forge.card.CardRules;
import forge.card.ICardFace;
import forge.game.Game;

/**
 * The names a seat may name (interface version 6, point 8; Anvil's docs/design/v2-interface.md, "Card naming"): the
 * faces of the game's pool that pass the engine's test, in name order. The pool is the format's card list and is
 * public; the harness gives it one name a line (-Danvil.v2.names, the pool's names file). With no list the menu is
 * every face of the engine's database that passes the test, which is public too and counted, since it is the menu
 * of no format.
 */
final class V2Names {
    private static volatile List<String> pool;
    private static volatile String loadedFrom;

    private V2Names() {
    }

    /** The pool's names, as the harness gave them; null when none were given. */
    static List<String> pool() {
        String path = System.getProperty("anvil.v2.names");
        if (path == null || path.isEmpty()) {
            return null;
        }
        if (!path.equals(loadedFrom)) {
            synchronized (V2Names.class) {
                if (!path.equals(loadedFrom)) {
                    try {
                        List<String> out = new ArrayList<>();
                        for (String l : Files.readAllLines(Paths.get(path), StandardCharsets.UTF_8)) {
                            if (!l.trim().isEmpty()) {
                                out.add(l.trim());
                            }
                        }
                        pool = out;
                    } catch (IOException e) {
                        throw new IllegalStateException("anvil.v2.names: " + path, e);
                    }
                    loadedFrom = path;
                }
            }
        }
        return pool;
    }

    /** The menu of a name ask: every face of the pool's cards that passes `test`, each name once, in name order. */
    static List<String> menu(Game g, Predicate<ICardFace> test) {
        TreeSet<String> out = new TreeSet<>();
        List<String> names = pool();
        if (names == null) {
            V2Frame.count(g, "name_menu_unpooled");
            StaticData.instance().ensureAllCardsLoaded();
            StaticData.instance().getCommonCards().streamAllFaces().filter(f -> f != null && test.test(f))
                    .forEach(f -> out.add(f.getName()));
            return new ArrayList<>(out);
        }
        for (String n : names) {
            CardRules r = StaticData.instance().getCommonCards().getRules(n, true);
            if (r == null) {
                V2Frame.count(g, "name_unknown");
                continue;
            }
            for (ICardFace f : r.getAllFaces()) {
                if (f != null && test.test(f)) {
                    out.add(f.getName());
                }
            }
        }
        return new ArrayList<>(out);
    }
}
