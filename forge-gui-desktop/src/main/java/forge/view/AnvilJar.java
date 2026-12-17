package forge.view;

import java.io.File;
import java.util.jar.JarFile;

/**
 * The commit this jar was built from, as its manifest names it (Anvil-Commit and Anvil-Dirty, written by
 * the build from the checkout it ran in). Empty when the classes are not run from such a jar.
 */
final class AnvilJar {
    static final String COMMIT;
    static final boolean DIRTY;

    static {
        String commit = "";
        String dirty = "";
        try {
            File where = new File(AnvilJar.class.getProtectionDomain().getCodeSource().getLocation().toURI());
            if (where.isFile()) {
                try (JarFile jar = new JarFile(where)) {
                    if (jar.getManifest() != null) {
                        String c = jar.getManifest().getMainAttributes().getValue("Anvil-Commit");
                        String d = jar.getManifest().getMainAttributes().getValue("Anvil-Dirty");
                        commit = c == null ? "" : c.trim();
                        dirty = d == null ? "" : d.trim();
                    }
                }
            }
        } catch (Exception | LinkageError e) {
            // not run from a jar: no commit is named
        }
        COMMIT = commit.matches("[0-9a-f]{40}") ? commit : "";
        DIRTY = !COMMIT.isEmpty() && !"false".equals(dirty);
    }

    private AnvilJar() {
    }

    /** The jar's commit for a log line: its hash, marked when the checkout it was built in was not clean. */
    static String describe() {
        return COMMIT.isEmpty() ? "unnamed" : COMMIT + (DIRTY ? " (built from a dirty checkout)" : "");
    }

    /** Whether a commit named to the run is this jar's; a short hash is compared as a prefix. */
    static boolean is(String named) {
        String n = named.trim();
        return !n.isEmpty() && (COMMIT.startsWith(n) || n.startsWith(COMMIT));
    }
}
