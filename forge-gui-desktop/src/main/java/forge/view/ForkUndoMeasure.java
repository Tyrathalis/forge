package forge.view;

import java.io.File;
import java.io.FileWriter;
import java.io.PrintWriter;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.apache.commons.lang3.tuple.Pair;
import org.apache.commons.lang3.tuple.Triple;

import com.google.common.collect.Multimap;
import com.google.common.collect.Multiset;
import com.google.common.collect.Table;
import com.google.common.eventbus.Subscribe;

import forge.ai.AiCardMemory;
import forge.ai.RunawayLoop;
import forge.ai.anvil.AnvilUndo;
import forge.ai.simulation.GameCopier;
import forge.game.CardTraitBase;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.ability.SpellAbilityEffect;
import forge.game.card.CounterType;
import forge.game.event.GameEvent;
import forge.game.event.GameEventPlayerPriority;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.undo.GameMemento;
import forge.game.undo.UndoManager;
import forge.game.zone.Zone;
import forge.trackable.TrackableObject;
import forge.util.MyRandom;

/**
 * Measurements that ride the forkcheck, all off by default (Anvil O-095 and O-100). None is for a proof run.
 *
 * <ul>
 * <li>{@code -Dforkcheck.undo=on}: at every priority ask of the mainline (each {@code GameEventPlayerPriority},
 * fired after state-based actions and before the controller is asked) the game is saved and put back twice with
 * nothing in between: once by the memento alone ({@code GameMemento.capture} and {@code restore}), once by the
 * undo manager ({@code markForRollback} and {@code rollbackTo}, which add the log's cut, the views' refresh and
 * two events). A snapshot of the game and the forkcheck's hidden digest are taken around each and compared; the
 * random draws and the wall time of each mark and each restore are recorded.</li>
 * <li>{@code -Dforkcheck.undo.real=N}: at every Nth priority ask of the mainline a copy of the game is made
 * (GameCopier, with its stack, which gives priority to the active player). In the copy a step of one, two or
 * three priority asks (by turns) is marked, played, rolled back and compared with the snapshot taken at the mark.
 * Then the random stream and the AI's card memory are put back, the step is played again, and the state it
 * reaches is compared, by the hidden digest, with the state it reached the first time. The mainline's random
 * stream is saved before the copy and put back after it.</li>
 * <li>{@code -Dforkcheck.copydiff=on}: where the forkcheck makes its copy, the copy is compared with the mainline
 * field by field, walking both games in parallel.</li>
 * <li>{@code -Dforkcheck.undo.main=N}: the proof of Anvil's undo of an action ({@code AnvilUndo}, O-095), in the
 * mainline itself. At every Nth priority ask that no step is in flight at, the game is marked, a step of one, two
 * or three priority asks (by turns) is played by the game's own controllers, and the step is undone. The game is
 * then compared with the snapshot taken at the mark, and the random stream, the static counters, the log's
 * length and the heuristic's loop counts with what they were. The step then plays again, as the game's own
 * play: the state it reaches is compared, by the hidden digest, with the state the undone play reached, and the
 * mainline goes on from there. With N of 1 every step of the game is played, undone and played again. A game
 * whose undo is exact plays the game the baseline plays, so its trace hashes are the baseline's.</li>
 * </ul>
 *
 * The snapshot walks what the memento walks, by the memento's own rule, and then goes on into what the memento
 * treats as a value: immutable and unmodifiable containers, JDK and Guava nested-class containers (a multimap
 * from MultimapBuilder is one) and what a memoizing supplier has made. A difference found there is named with
 * "blind:", since no rollback can put it back; a difference in a view class is named with "view:". Static fields,
 * the controllers, the AI's state and the bridge are not in the snapshot. The static counters of the walked
 * classes are read on their own around a played step.
 */
final class ForkUndoMeasure {
    static final boolean NOOP = "on".equals(System.getProperty("forkcheck.undo"));
    static final int REAL_EVERY = Integer.getInteger("forkcheck.undo.real", 0);
    static final boolean COPYDIFF = "on".equals(System.getProperty("forkcheck.copydiff"));
    /**
     * With {@code -Dforkcheck.undo.statics=restore} the static counters are put back after a copy has been made
     * and played, and before a rolled-back step is played again: a diagnostic for what an id counter that moved
     * changes in the play that follows.
     */
    static final boolean RESTORE_STATICS = "restore".equals(System.getProperty("forkcheck.undo.statics"));
    /**
     * With {@code -Dforkcheck.undo.real.play=off} the copy is made, ended and dropped and nothing is played in it: a
     * diagnostic for whether the making of a copy or the play in it is what the mainline's later play feels.
     */
    static final boolean PLAY_COPY = !"off".equals(System.getProperty("forkcheck.undo.real.play"));
    /**
     * With {@code -Dforkcheck.undo.real.rollback=off} the step is played in the copy and the copy is dropped, with
     * no mark, no rollback and no second play: the same diagnostic for play alone.
     */
    static final boolean ROLL_BACK = !"off".equals(System.getProperty("forkcheck.undo.real.rollback"));
    /**
     * With {@code -Dforkcheck.undo.real.stack=off} the copy is made without the stack, as the search's copies are:
     * the same diagnostic for whether the copied stack is what carries a copy's play into the mainline.
     */
    static final boolean COPY_STACK = !"off".equals(System.getProperty("forkcheck.undo.real.stack"));
    /**
     * With {@code -Dforkcheck.undo.real.maindiff=on} the mainline is snapshotted before each copy is made and after
     * the copy is dropped, and what differs is named: what a copy and its play leave in the mainline's own objects.
     * The AI's card memory of the mainline's players is compared as well.
     */
    static final boolean MAIN_DIFF = "on".equals(System.getProperty("forkcheck.undo.real.maindiff"));
    /**
     * With {@code -Dforkcheck.undo.real.unshare=on} every list in the hidden-keyword table of the copy's cards is
     * replaced by a list of its own before the copy plays. {@code Card.copyFrom} puts the mainline's own lists
     * into the copy's table, and the untap step removes a keyword from such a list in place: the diagnostic for
     * whether that is what carries a copy's play into the mainline.
     */
    static final boolean UNSHARE = "on".equals(System.getProperty("forkcheck.undo.real.unshare"));
    static final int MAIN_EVERY = Integer.getInteger("forkcheck.undo.main", 0);
    /**
     * The control of the mainline proof: {@code -Dforkcheck.undo.main.damage=rng,static,memory,log} changes, after
     * each undo and before the comparison, the kinds of state it names (a draw from the random stream, an ability
     * id taken, a card put in a heuristic's memory, a line added to the log). A run with it shows that the
     * comparison sees each kind; its games are not the baseline's.
     */
    static final String MAIN_DAMAGE = System.getProperty("forkcheck.undo.main.damage", "");
    /**
     * {@code -Dforkcheck.undo.main.perturb=on}: the step that is undone plays from another random stream than the
     * game's, so it is not the play that follows the undo. Without it the replay writes again what the undone
     * step wrote, and a residue of exactly that is hidden end to end. The replay is then not compared with the
     * undone play; the comparison at the undo and the mainline's trace hashes are the read. The forkcheck's own
     * copy can be made inside a perturbed step, so the copy's hashes are not the baseline's in this mode.
     */
    static final boolean MAIN_PERTURB = "on".equals(System.getProperty("forkcheck.undo.main.perturb"));
    static final boolean ANY = NOOP || REAL_EVERY > 0 || COPYDIFF || MAIN_EVERY > 0;
    /** The measurements stall the mainline, so its draw clocks are stretched while one is on. */
    static final long CLOCK_SCALE = ANY ? Long.getLong("forkcheck.undo.clockscale", 40L) : 1L;
    private static final long COPY_CLOCK_S = 60;
    private static final int NAMES_CAP = 600;

    private static PrintWriter moments;
    private static String outBase;
    /** Fields that hold a value the walk does not look into, by field and class of value, with a count. */
    private static final Map<Field, Map<Class<?>, int[]>> OPAQUE = new IdentityHashMap<>();
    /** Fields that hold a container the memento does not walk and this measurement does, the same way. */
    private static final Map<Field, Map<Class<?>, int[]>> BEYOND = new IdentityHashMap<>();
    /** One example for each named difference of the copy comparison. */
    private static final Map<String, String> SAMPLES = new TreeMap<>();

    private ForkUndoMeasure() {
    }

    static void open(final String outPath) {
        if (!ANY) {
            return;
        }
        outBase = outPath;
        if (NOOP || REAL_EVERY > 0 || MAIN_EVERY > 0) {
            try {
                final File f = new File(outPath + ".undo-moments.csv");
                final boolean fresh = !f.exists() || f.length() == 0;
                moments = new PrintWriter(new FileWriter(f, true));
                if (fresh) {
                    moments.println("mode,seed,idx,turn,phase,stack,objects,mark_ns,restore_ns,raw_mark_ns,"
                            + "raw_restore_ns,draws,ndiff,ngame,nblind,nraw,textdiff,clean,kind,replay,names");
                }
            } catch (final Exception e) {
                throw new RuntimeException("cannot open the moments file", e);
            }
        }
        System.out.println("[forkcheck] measurements on: undo=" + NOOP + " undo.real=" + REAL_EVERY
                + " undo.main=" + MAIN_EVERY + (MAIN_PERTURB ? " perturbed" : "") + " copydiff=" + COPYDIFF + " clockscale=" + CLOCK_SCALE);
    }

    static void close() {
        if (!ANY) {
            return;
        }
        if (moments != null) {
            moments.close();
        }
        try (PrintWriter w = new PrintWriter(new FileWriter(outBase + ".undo-opaque.txt"))) {
            final Map<String, Integer> lines = new TreeMap<>();
            for (final Map.Entry<Field, Map<Class<?>, int[]>> e : OPAQUE.entrySet()) {
                for (final Map.Entry<Class<?>, int[]> c : e.getValue().entrySet()) {
                    lines.put("opaque\t" + fieldName(e.getKey()) + " : " + c.getKey().getName(), c.getValue()[0]);
                }
            }
            for (final Map.Entry<Field, Map<Class<?>, int[]>> e : BEYOND.entrySet()) {
                for (final Map.Entry<Class<?>, int[]> c : e.getValue().entrySet()) {
                    lines.put("beyond\t" + fieldName(e.getKey()) + " : " + c.getKey().getName(), c.getValue()[0]);
                }
            }
            for (final Map.Entry<String, Integer> e : lines.entrySet()) {
                w.println(e.getValue() + "\t" + e.getKey());
            }
        } catch (final Exception e) {
            e.printStackTrace();
        }
        if (COPYDIFF) {
            try (PrintWriter w = new PrintWriter(new FileWriter(outBase + ".copydiff-samples.txt"))) {
                for (final Map.Entry<String, String> e : SAMPLES.entrySet()) {
                    w.println(e.getKey() + "\t" + e.getValue());
                }
            } catch (final Exception e) {
                e.printStackTrace();
            }
        }
    }

    // ------------------------------------------------------------------
    // Which objects are walked: GameMemento's own rule at the pin (it is private there, so it is repeated here).
    // ------------------------------------------------------------------
    private enum Kind { LEAF, OBJECT, ARRAY, COLLECTION, MAP, MULTIMAP, TABLE }

    // forge.ai is walked as the memento walks it since Anvil's undo (O-095), so the heuristic's state is compared.
    // The memento's two other additions of that work are left out here on purpose: a multimap from MultimapBuilder
    // and a memoizing supplier are still read as containers beyond the walk, and a difference in one is still named.
    private static final String[] WALK = { "forge.game.", "forge.trackable.", "forge.card.CardType", "forge.ai." };
    private static final String[] SKIP = { "forge.game.undo.", "forge.game.event.", "forge.game.Match",
            "forge.game.GameRules", "forge.game.GameLog", "forge.game.player.PlayerController",
            "forge.game.player.RegisteredPlayer", "forge.ai.anvil.", "forge.ai.simulation." };
    private static final Map<Class<?>, Kind> KINDS = new IdentityHashMap<>();
    private static final Map<Class<?>, Info> INFOS = new IdentityHashMap<>();

    private static Kind kindOf(final Class<?> c) {
        Kind k = KINDS.get(c);
        if (k == null) {
            k = computeKind(c);
            KINDS.put(c, k);
        }
        return k;
    }

    private static boolean walked(final String n) {
        for (final String s : SKIP) {
            if (n.startsWith(s)) {
                return false;
            }
        }
        for (final String p : WALK) {
            if (n.startsWith(p)) {
                return true;
            }
        }
        return false;
    }

    private static Kind computeKind(final Class<?> c) {
        if (Enum.class.isAssignableFrom(c) || CharSequence.class.isAssignableFrom(c)
                || Number.class.isAssignableFrom(c) || c == Boolean.class || c == Character.class || c == Class.class) {
            return Kind.LEAF;
        }
        if (c.isArray()) {
            return Kind.ARRAY;
        }
        final String n = c.getName();
        final boolean isMap = Map.class.isAssignableFrom(c);
        final boolean isMulti = Multimap.class.isAssignableFrom(c);
        final boolean isTable = Table.class.isAssignableFrom(c);
        final boolean isCol = Collection.class.isAssignableFrom(c);
        if (isMap || isMulti || isTable || isCol) {
            if (com.google.common.collect.ForwardingObject.class.isAssignableFrom(c) && walked(n)) {
                return Kind.OBJECT; // a forge container that forwards to a field of its own: its fields are compared
            }
            if (n.contains("Immutable") || n.contains("Unmodifiable")) {
                return Kind.LEAF;
            }
            if ((n.startsWith("java.util.") || n.startsWith("com.google.common.")) && n.contains("$")
                    && !n.contains("Synchronized")) {
                return Kind.LEAF;
            }
            if (isMap) {
                return Kind.MAP;
            }
            if (isMulti) {
                return Kind.MULTIMAP;
            }
            if (isTable) {
                return Kind.TABLE;
            }
            return Kind.COLLECTION;
        }
        if (c.isAnonymousClass() || c.isSynthetic() || n.contains("$$")) {
            return Kind.LEAF;
        }
        for (final String s : SKIP) {
            if (n.startsWith(s)) {
                return Kind.LEAF;
            }
        }
        for (final String p : WALK) {
            if (n.startsWith(p)) {
                return Kind.OBJECT;
            }
        }
        return Kind.LEAF;
    }

    /** Every instance field of the forge part of a class's hierarchy, final ones included. */
    private static final class Info {
        final Field[] refs;
        final String[] refNames;
        final Field[] prims;
        final String[] primNames;

        Info(final Class<?> c) {
            final List<Field> r = new ArrayList<>();
            final List<Field> p = new ArrayList<>();
            for (Class<?> t = c; t != null && t.getName().startsWith("forge."); t = t.getSuperclass()) {
                for (final Field f : t.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) {
                        continue;
                    }
                    f.setAccessible(true);
                    if (f.getType().isPrimitive()) {
                        p.add(f);
                    } else {
                        r.add(f);
                    }
                }
            }
            refs = r.toArray(new Field[0]);
            prims = p.toArray(new Field[0]);
            refNames = new String[refs.length];
            primNames = new String[prims.length];
            for (int i = 0; i < refs.length; i++) {
                refNames[i] = fieldName(refs[i]);
            }
            for (int i = 0; i < prims.length; i++) {
                primNames[i] = fieldName(prims[i]);
            }
        }
    }

    /** A field's name; one declared by a view class (forge.trackable, or a TrackableObject) is marked "view:". */
    private static String fieldName(final Field f) {
        final Class<?> d = f.getDeclaringClass();
        final boolean view = d.getName().startsWith("forge.trackable.") || TrackableObject.class.isAssignableFrom(d);
        return (view ? VIEW : "") + d.getSimpleName() + "." + f.getName();
    }

    private static final String VIEW = "view:";
    /** Marks a difference in what the memento does not walk, so that no rollback can put it back. */
    private static final String BLIND = "blind:";

    /** How many of the named differences are outside the view layer and inside the memento's walk. */
    private static int outsideViews(final Map<String, Integer> diff) {
        int n = 0;
        for (final String name : diff.keySet()) {
            if (!name.contains(VIEW) && !name.startsWith(BLIND)) {
                n++;
            }
        }
        return n;
    }

    /** How many of the named differences are outside the view layer and beyond the memento's walk. */
    private static int beyondWalk(final Map<String, Integer> diff) {
        int n = 0;
        for (final String name : diff.keySet()) {
            if (!name.contains(VIEW) && name.startsWith(BLIND) && !name.startsWith(BLIND + "lazy ")) {
                n++;
            }
        }
        return n;
    }

    private static Info infoOf(final Class<?> c) {
        Info i = INFOS.get(c);
        if (i == null) {
            i = new Info(c);
            INFOS.put(c, i);
        }
        return i;
    }

    private static long readPrim(final Field f, final Object o) {
        try {
            final Class<?> t = f.getType();
            if (t == int.class) {
                return f.getInt(o);
            }
            if (t == boolean.class) {
                return f.getBoolean(o) ? 1L : 0L;
            }
            if (t == long.class) {
                return f.getLong(o);
            }
            if (t == double.class) {
                return Double.doubleToRawLongBits(f.getDouble(o));
            }
            if (t == float.class) {
                return Float.floatToRawIntBits(f.getFloat(o));
            }
            if (t == byte.class) {
                return f.getByte(o);
            }
            if (t == short.class) {
                return f.getShort(o);
            }
            return f.getChar(o);
        } catch (final IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean isValue(final Object o) {
        return o instanceof String || o instanceof Boolean || o instanceof Character || o instanceof Enum
                || o instanceof Class || (o instanceof Number && !isMutableLeaf(o));
    }

    private static boolean isMutableLeaf(final Object o) {
        return o instanceof AtomicInteger || o instanceof AtomicLong || o instanceof AtomicBoolean
                || o instanceof StringBuilder || o instanceof StringBuffer;
    }

    /**
     * A container the memento treats as a value and so neither saves nor walks: an immutable or unmodifiable one,
     * or a JDK or Guava nested class (a custom multimap from MultimapBuilder is one). A memoizing supplier, which
     * holds a lazily made container, is the other case.
     */
    private static boolean isBlindContainer(final Object v) {
        return v instanceof Collection || v instanceof Map || v instanceof Multimap || v instanceof Table
                || supplierValueField(v.getClass()) != null;
    }

    private static final Map<Class<?>, Object> SUPPLIER_FIELDS = new IdentityHashMap<>();
    private static final Object NONE = new Object();

    /** The field of a Guava memoizing supplier that holds what it made, or null for any other class. */
    private static Field supplierValueField(final Class<?> c) {
        Object f = SUPPLIER_FIELDS.get(c);
        if (f == null) {
            f = NONE;
            if (c.getName().startsWith("com.google.common.base.Suppliers$") && c.getName().contains("Memoizing")) {
                try {
                    final Field v = c.getDeclaredField("value");
                    v.setAccessible(true);
                    f = v;
                } catch (final ReflectiveOperationException | RuntimeException e) {
                    f = NONE;
                }
            }
            SUPPLIER_FIELDS.put(c, f);
        }
        return f == NONE ? null : (Field) f;
    }

    /** What a memoizing supplier has made so far, read without asking it to make anything. */
    private static Object supplied(final Object supplier) {
        try {
            return supplierValueField(supplier.getClass()).get(supplier);
        } catch (final IllegalAccessException e) {
            return null;
        }
    }

    private static void tallyOpaque(final Field f, final Object v) {
        tally(OPAQUE, f, v);
    }

    private static void tally(final Map<Field, Map<Class<?>, int[]>> into, final Field f, final Object v) {
        Map<Class<?>, int[]> m = into.get(f);
        if (m == null) {
            m = new IdentityHashMap<>();
            into.put(f, m);
        }
        int[] n = m.get(v.getClass());
        if (n == null) {
            n = new int[1];
            m.put(v.getClass(), n);
        }
        n[0]++;
    }

    // ------------------------------------------------------------------
    // A snapshot of one game, for comparing the game with itself across a mark and a rollback.
    // ------------------------------------------------------------------
    private static final class ObjSnap {
        final Info info;
        final Object[] refs;
        final long[] prims;

        ObjSnap(final Info info, final Object[] refs, final long[] prims) {
            this.info = info;
            this.refs = refs;
            this.prims = prims;
        }
    }

    static final class Shadow {
        private static final Object PENDING = new Object();
        private static int sizeHint = 1 << 14;

        final IdentityHashMap<Object, Object> data = new IdentityHashMap<>(sizeHint + sizeHint / 2);
        final ArrayList<Object> order = new ArrayList<>(sizeHint + sizeHint / 4);
        /** The atomics and string builders reached, which the memento treats as values: field and text. */
        final IdentityHashMap<Object, String[]> leaves = new IdentityHashMap<>();
        int unreadable;
        /** The hash table size of each container that has one (GameMemento.hashTableSize). */
        final IdentityHashMap<Object, Integer> tableSizes = new IdentityHashMap<>();
        /** The objects before this index of {@link #order} are the memento's walk; the rest lie beyond it. */
        int core;
        private final ArrayList<Object> blind = new ArrayList<>();
        private final IdentityHashMap<Object, Boolean> blindSeen = new IdentityHashMap<>();
        private IdentityHashMap<Object, Boolean> beyond;
        private final boolean tally;
        private IdentityHashMap<Object, String> labels;
        private IdentityHashMap<Object, Object> parents;

        private Shadow(final boolean tally) {
            this.tally = tally;
        }

        static Shadow of(final Object root, final boolean tally) {
            final Shadow s = new Shadow(tally);
            s.enqueue(root, null);
            int done = s.drain(0);
            s.core = done; // everything so far is what the memento walks
            for (int b = 0; b < s.blind.size(); b++) {
                final Object c = s.blind.get(b);
                if (!s.data.containsKey(c)) {
                    s.data.put(c, PENDING);
                    s.order.add(c);
                    done = s.drain(done);
                }
            }
            sizeHint = Math.max(sizeHint, s.order.size());
            return s;
        }

        private int drain(final int from) {
            int i = from;
            for (; i < order.size(); i++) {
                final Object o = order.get(i);
                data.put(o, snap(o));
                final int tableSize = GameMemento.hashTableSize(o);
                if (tableSize > 0) {
                    tableSizes.put(o, tableSize);
                }
            }
            return i;
        }

        private boolean beyond(final Object o) {
            return beyondSet().containsKey(o);
        }

        private IdentityHashMap<Object, Boolean> beyondSet() {
            if (beyond == null) {
                beyond = new IdentityHashMap<>();
                for (int i = core; i < order.size(); i++) {
                    beyond.put(order.get(i), Boolean.TRUE);
                }
            }
            return beyond;
        }

        private void enqueue(final Object v, final Field from) {
            if (v == null) {
                return;
            }
            if (kindOf(v.getClass()) == Kind.LEAF) {
                if (isMutableLeaf(v)) {
                    leaves.put(v, new String[] { from == null ? "?" : fieldName(from), v.toString() });
                } else if (isBlindContainer(v)) {
                    if (blindSeen.put(v, Boolean.TRUE) == null) {
                        blind.add(v);
                    }
                    if (tally && from != null) {
                        tally(BEYOND, from, v);
                    }
                } else if (tally && from != null && !isValue(v)) {
                    tallyOpaque(from, v);
                }
                return;
            }
            if (data.containsKey(v)) {
                return;
            }
            data.put(v, PENDING);
            order.add(v);
        }

        private Object snap(final Object o) {
            final Kind k = kindOf(o.getClass());
            try {
                if (k == Kind.LEAF) { // a container the memento does not walk, read through its interface
                    if (o instanceof Map) {
                        final Map<?, ?> m = (Map<?, ?>) o;
                        final List<Object> out = new ArrayList<>(m.size() * 2);
                        for (final Map.Entry<?, ?> e : m.entrySet()) {
                            out.add(e.getKey());
                            out.add(e.getValue());
                        }
                        return seq(out.toArray());
                    }
                    if (o instanceof Multimap) {
                        final List<Object> out = new ArrayList<>();
                        for (final Map.Entry<?, ?> e : ((Multimap<?, ?>) o).entries()) {
                            out.add(e.getKey());
                            out.add(e.getValue());
                        }
                        return seq(out.toArray());
                    }
                    if (o instanceof Table) {
                        final List<Object> out = new ArrayList<>();
                        for (final Table.Cell<?, ?, ?> c : ((Table<?, ?, ?>) o).cellSet()) {
                            out.add(c.getRowKey());
                            out.add(c.getColumnKey());
                            out.add(c.getValue());
                        }
                        return seq(out.toArray());
                    }
                    if (o instanceof Collection) {
                        return seq(((Collection<?>) o).toArray());
                    }
                    return seq(new Object[] { supplied(o) });
                }
                switch (k) {
                    case OBJECT: {
                        final Info info = infoOf(o.getClass());
                        final Object[] refs = new Object[info.refs.length];
                        final long[] prims = new long[info.prims.length];
                        for (int i = 0; i < refs.length; i++) {
                            final Object v = info.refs[i].get(o);
                            refs[i] = v;
                            enqueue(v, info.refs[i]);
                        }
                        for (int i = 0; i < prims.length; i++) {
                            prims[i] = readPrim(info.prims[i], o);
                        }
                        return new ObjSnap(info, refs, prims);
                    }
                    case ARRAY: {
                        if (o.getClass().getComponentType().isPrimitive()) {
                            final int len = Array.getLength(o);
                            final Object copy = Array.newInstance(o.getClass().getComponentType(), len);
                            System.arraycopy(o, 0, copy, 0, len);
                            return copy;
                        }
                        return seq(((Object[]) o).clone());
                    }
                    case MAP: {
                        final Map<?, ?> m = (Map<?, ?>) o;
                        final Object[] out = new Object[m.size() * 2];
                        int i = 0;
                        for (final Map.Entry<?, ?> e : m.entrySet()) {
                            out[i++] = e.getKey();
                            out[i++] = e.getValue();
                        }
                        return seq(out);
                    }
                    case MULTIMAP: {
                        final List<Object> out = new ArrayList<>();
                        for (final Map.Entry<?, ?> e : ((Multimap<?, ?>) o).entries()) {
                            out.add(e.getKey());
                            out.add(e.getValue());
                        }
                        return seq(out.toArray());
                    }
                    case TABLE: {
                        final List<Object> out = new ArrayList<>();
                        for (final Table.Cell<?, ?, ?> c : ((Table<?, ?, ?>) o).cellSet()) {
                            out.add(c.getRowKey());
                            out.add(c.getColumnKey());
                            out.add(c.getValue());
                        }
                        return seq(out.toArray());
                    }
                    default: {
                        return seq(((Collection<?>) o).toArray());
                    }
                }
            } catch (final RuntimeException | IllegalAccessException e) {
                unreadable++;
                return new Seq(new Object[0]);
            }
        }

        private Seq seq(final Object[] items) {
            for (final Object x : items) {
                enqueue(x, null);
            }
            return new Seq(items);
        }

        /** How many game objects (not containers) the walk reached, the ones beyond the memento's included. */
        int objects() {
            int n = 0;
            for (final Object o : order) {
                if (data.get(o) instanceof ObjSnap) {
                    n++;
                }
            }
            return n;
        }

        /** The field that first reaches each object, for naming a container or an object that came or went. */
        private String label(final Object o) {
            if (labels == null) {
                labels = new IdentityHashMap<>();
                parents = new IdentityHashMap<>();
                if (!order.isEmpty()) {
                    labels.put(order.get(0), "Game");
                }
                for (final Object p : order) {
                    final Object d = data.get(p);
                    if (d instanceof ObjSnap) {
                        final ObjSnap s = (ObjSnap) d;
                        for (int i = 0; i < s.refs.length; i++) {
                            final Object v = s.refs[i];
                            if (v != null && data.containsKey(v) && !labels.containsKey(v)) {
                                labels.put(v, s.info.refNames[i]);
                                parents.put(v, p);
                            }
                        }
                    } else if (d instanceof Seq) {
                        final String mine = labels.get(p) + (supplierValueField(p.getClass()) != null ? "()" : "[]");
                        for (final Object v : ((Seq) d).items) {
                            if (v != null && data.containsKey(v) && !labels.containsKey(v)) {
                                labels.put(v, mine);
                                parents.put(v, p);
                            }
                        }
                    }
                }
            }
            final String l = labels.get(o);
            return l == null ? "?" : l;
        }

        /** By the road the walk first took to each card: how many cards it reached that way. For reading what holds
         *  the cards of a mark that has grown past the cards in the game. */
        Map<String, Integer> cardRoads(final int depth) {
            final Map<String, Integer> roads = new TreeMap<>();
            for (final Object o : order) {
                if (!(o instanceof forge.game.card.Card)) {
                    continue;
                }
                final StringBuilder sb = new StringBuilder();
                Object at = o;
                for (int i = 0; i < depth && at != null; i++) {
                    sb.insert(0, (i == 0 ? "" : " > ") .length() == 0 ? label(at) : label(at) + " > ");
                    at = parent(at);
                }
                roads.merge(sb.toString(), 1, Integer::sum);
            }
            return roads;
        }

        /** The object through which the walk first reached this one. */
        private Object parent(final Object o) {
            label(o);
            return parents.get(o);
        }

        private static boolean emptyContainer(final Object o) {
            return (o instanceof Collection && ((Collection<?>) o).isEmpty()) || (o instanceof Map && ((Map<?, ?>) o).isEmpty())
                    || (o instanceof Multimap && ((Multimap<?, ?>) o).isEmpty())
                    || (o instanceof Table && ((Table<?, ?, ?>) o).isEmpty());
        }

        /**
         * What differs between this snapshot and a later one of the same game: name to occurrences. An object that
         * came or went is named only where an object both snapshots hold refers to it, not again for everything
         * under it. A memoizing supplier that made its empty container in between is named "lazy".
         */
        Map<String, Integer> diff(final Shadow after) {
            final Map<String, Integer> out = new TreeMap<>();
            final IdentityHashMap<Object, Boolean> lazy = new IdentityHashMap<>();
            for (int n = 0; n < order.size(); n++) {
                final Object o = order.get(n);
                final Object a = data.get(o);
                final Object b = after.data.get(o);
                final String cls = o.getClass().getSimpleName();
                final String pre = n < core ? "" : BLIND;
                if (b == null) {
                    final Object from = parent(o);
                    if (from == null || after.data.containsKey(from)) {
                        add(out, pre + "gone " + label(o) + "<" + cls + ">");
                    }
                    continue;
                }
                if (a instanceof ObjSnap) {
                    final ObjSnap x = (ObjSnap) a;
                    final ObjSnap y = (ObjSnap) b;
                    for (int i = 0; i < x.refs.length; i++) {
                        if (x.refs[i] != y.refs[i]) {
                            final boolean eq = x.refs[i] != null && isValue(x.refs[i]) && x.refs[i].equals(y.refs[i]);
                            add(out, pre + x.info.refNames[i] + (eq ? " (equal value)" : ""));
                        }
                    }
                    for (int i = 0; i < x.prims.length; i++) {
                        if (x.prims[i] != y.prims[i]) {
                            add(out, pre + x.info.primNames[i]);
                        }
                    }
                } else if (a instanceof Seq) {
                    final Object[] x = ((Seq) a).items;
                    final Object[] y = ((Seq) b).items;
                    if (!sameSeq(x, y)) {
                        if (supplierValueField(o.getClass()) != null && x[0] == null && emptyContainer(y[0])) {
                            lazy.put(y[0], Boolean.TRUE);
                            add(out, pre + "lazy " + label(o) + "<" + cls + ">");
                        } else {
                            add(out, pre + (sameBag(x, y) ? "order " : "content ") + label(o) + "<" + cls + ">");
                        }
                    }
                } else if (!primEquals(a, b)) {
                    add(out, pre + "content " + label(o) + "<" + cls + ">");
                }
                final Integer size = tableSizes.get(o);
                if (size != null && !size.equals(after.tableSizes.get(o))) {
                    add(out, pre + "table size " + label(o) + "<" + cls + ">");
                }
            }
            for (final Object o : after.order) {
                if (!data.containsKey(o) && !lazy.containsKey(o)) {
                    final Object from = after.parent(o);
                    if (from == null || data.containsKey(from)) {
                        add(out, (after.beyond(o) ? BLIND : "") + "new " + after.label(o) + "<"
                                + o.getClass().getSimpleName() + ">");
                    }
                }
            }
            for (final Map.Entry<Object, String[]> e : leaves.entrySet()) {
                final String[] b = after.leaves.get(e.getKey());
                if (b != null && !b[1].equals(e.getValue()[1])) {
                    add(out, BLIND + "value " + e.getValue()[0] + "<" + e.getKey().getClass().getSimpleName() + ">");
                }
            }
            if (unreadable != after.unreadable) {
                add(out, "unreadable containers");
            }
            return out;
        }
    }

    /** The contents of a container or an object array, in walking order. */
    private static final class Seq {
        final Object[] items;

        Seq(final Object[] items) {
            this.items = items;
        }
    }

    private static void add(final Map<String, Integer> out, final String name) {
        out.merge(name, 1, Integer::sum);
    }

    private static boolean sameSeq(final Object[] x, final Object[] y) {
        if (x.length != y.length) {
            return false;
        }
        for (int i = 0; i < x.length; i++) {
            if (x[i] != y[i]) {
                return false;
            }
        }
        return true;
    }

    private static boolean sameBag(final Object[] x, final Object[] y) {
        if (x.length != y.length) {
            return false;
        }
        final IdentityHashMap<Object, int[]> n = new IdentityHashMap<>();
        final Object nil = new Object();
        for (final Object o : x) {
            n.computeIfAbsent(o == null ? nil : o, k -> new int[1])[0]++;
        }
        for (final Object o : y) {
            final int[] c = n.get(o == null ? nil : o);
            if (c == null || --c[0] < 0) {
                return false;
            }
        }
        return true;
    }

    private static boolean primEquals(final Object a, final Object b) {
        if (a instanceof int[] && b instanceof int[]) {
            return Arrays.equals((int[]) a, (int[]) b);
        }
        if (a instanceof long[] && b instanceof long[]) {
            return Arrays.equals((long[]) a, (long[]) b);
        }
        if (a instanceof boolean[] && b instanceof boolean[]) {
            return Arrays.equals((boolean[]) a, (boolean[]) b);
        }
        if (a instanceof byte[] && b instanceof byte[]) {
            return Arrays.equals((byte[]) a, (byte[]) b);
        }
        if (a instanceof char[] && b instanceof char[]) {
            return Arrays.equals((char[]) a, (char[]) b);
        }
        if (a instanceof short[] && b instanceof short[]) {
            return Arrays.equals((short[]) a, (short[]) b);
        }
        if (a instanceof double[] && b instanceof double[]) {
            return Arrays.equals((double[]) a, (double[]) b);
        }
        if (a instanceof float[] && b instanceof float[]) {
            return Arrays.equals((float[]) a, (float[]) b);
        }
        return false;
    }

    // ------------------------------------------------------------------
    // Static counters of the walked classes, which no memento saves.
    // ------------------------------------------------------------------
    private static final List<Field> STATIC_FIELDS = new ArrayList<>();
    private static final Set<Class<?>> STATIC_DONE = new HashSet<>();

    private static long[] staticProbe() {
        for (final Class<?> c : new ArrayList<>(INFOS.keySet())) {
            for (Class<?> t = c; t != null && t.getName().startsWith("forge."); t = t.getSuperclass()) {
                if (!STATIC_DONE.add(t)) {
                    continue;
                }
                for (final Field f : t.getDeclaredFields()) {
                    final int mod = f.getModifiers();
                    if (!Modifier.isStatic(mod)) {
                        continue;
                    }
                    final Class<?> ft = f.getType();
                    final boolean counter = ft == AtomicInteger.class || ft == AtomicLong.class
                            || ft == AtomicBoolean.class;
                    if (counter || (ft.isPrimitive() && !Modifier.isFinal(mod))) {
                        try {
                            f.setAccessible(true);
                            STATIC_FIELDS.add(f);
                        } catch (final RuntimeException e) {
                            // not readable: left out
                        }
                    }
                }
            }
        }
        final long[] v = new long[STATIC_FIELDS.size()];
        for (int i = 0; i < v.length; i++) {
            final Field f = STATIC_FIELDS.get(i);
            try {
                if (f.getType().isPrimitive()) {
                    v[i] = readPrim(f, null);
                } else {
                    final Object o = f.get(null);
                    v[i] = o == null ? 0 : o.toString().hashCode();
                }
            } catch (final Exception e) {
                v[i] = 0;
            }
        }
        return v;
    }

    /** The static fields' values, to put back with {@link #staticRestore}. */
    private static Object[] staticSave() {
        staticProbe(); // brings the list of fields up to date
        final Object[] v = new Object[STATIC_FIELDS.size()];
        for (int i = 0; i < v.length; i++) {
            try {
                final Object o = STATIC_FIELDS.get(i).get(null);
                if (o instanceof AtomicInteger) {
                    v[i] = ((AtomicInteger) o).get();
                } else if (o instanceof AtomicLong) {
                    v[i] = ((AtomicLong) o).get();
                } else if (o instanceof AtomicBoolean) {
                    v[i] = ((AtomicBoolean) o).get();
                } else {
                    v[i] = o;
                }
            } catch (final Exception e) {
                v[i] = null;
            }
        }
        return v;
    }

    /** Puts back the static fields that were known at the save; one a class brought in since is left as it is. */
    private static void staticRestore(final Object[] v) {
        for (int i = 0; i < v.length; i++) {
            if (v[i] == null) {
                continue;
            }
            final Field f = STATIC_FIELDS.get(i);
            try {
                if (f.getType().isPrimitive()) {
                    f.set(null, v[i]);
                } else {
                    final Object o = f.get(null);
                    if (o instanceof AtomicInteger) {
                        ((AtomicInteger) o).set((Integer) v[i]);
                    } else if (o instanceof AtomicLong) {
                        ((AtomicLong) o).set((Long) v[i]);
                    } else if (o instanceof AtomicBoolean) {
                        ((AtomicBoolean) o).set((Boolean) v[i]);
                    }
                }
            } catch (final Exception e) {
                // not writable: left as it is
            }
        }
    }

    // ------------------------------------------------------------------
    // Per game
    // ------------------------------------------------------------------
    static List<String> text(final Game g) {
        final List<String> d = ForkFidelityCheck.digest(g, true);
        final String t = d.get(0);
        final int i = t.lastIndexOf(" rng=");
        if (i >= 0) {
            d.set(0, t.substring(0, i)); // the draw count is recorded on its own
        }
        return d;
    }

    /** The named differences outside the view layer, for a row of the moments file. */
    // ------------------------------------------------------------------
    // v2's writer audit (-Danvil.v2.audit=on, AnvilRun): what a part of v2's frame writer leaves in the game.
    // The instrument is the undo proof's own walk, so it sees what that proof sees and no more.
    // ------------------------------------------------------------------
    private static final Map<String, int[]> V2_PARTS = new TreeMap<>();
    private static final Map<String, Integer> V2_NAMES = new TreeMap<>();
    private static final int V2_PRINT = Integer.getInteger("anvil.v2.audit.print", 40);
    private static int v2Printed;

    /** Runs `body` between two walks of the game and its heuristics, and reports any difference by field. */
    public static synchronized <T> T v2Around(final Game game, final String part,
            final java.util.function.Supplier<T> body) {
        final Object[] root = AnvilUndo.roots(game);
        final Shadow before = Shadow.of(root, false);
        final String statics = AnvilUndo.staticsText();
        final long draws = MyRandom.callCount();
        final T out = body.get();
        final Map<String, Integer> diff = before.diff(Shadow.of(root, false));
        final List<String> moved = new ArrayList<>();
        final Set<String> have = new HashSet<>(Arrays.asList(AnvilUndo.staticsText().split(" ")));
        for (final String entry : statics.split(" ")) {
            if (!entry.isEmpty() && !have.contains(entry)) {
                moved.add(entry.substring(0, entry.indexOf('=')));
            }
        }
        final boolean rng = MyRandom.callCount() != draws;
        final int[] n = V2_PARTS.computeIfAbsent(part, x -> new int[4]);
        n[0]++;
        final String game0 = names(diff);
        if (!game0.isEmpty()) {
            n[1]++;
        }
        if (!moved.isEmpty()) {
            n[2]++;
        }
        if (rng) {
            n[3]++;
        }
        for (final String name : diff.keySet()) {
            if (!name.contains(VIEW)) {
                V2_NAMES.merge(part + " " + name, 1, Integer::sum);
            }
        }
        for (final String name : moved) {
            V2_NAMES.merge(part + " static " + name, 1, Integer::sum);
        }
        if ((!game0.isEmpty() || rng) && v2Printed++ < V2_PRINT) {
            final PhaseHandler ph = game.getPhaseHandler();
            System.err.println("[v2-audit] " + part + " turn " + ph.getTurn() + " " + ph.getPhase() + " rng " + rng
                    + " statics " + moved + " : " + game0);
        }
        return out;
    }

    /** The audit's totals: for each part, runs, runs with a difference in the game, in a static counter and in the
     *  random stream; then each field by part. */
    public static synchronized void v2Report() {
        for (final Map.Entry<String, int[]> e : V2_PARTS.entrySet()) {
            System.err.println("[v2-audit] total " + e.getKey() + " runs " + e.getValue()[0] + " game "
                    + e.getValue()[1] + " statics " + e.getValue()[2] + " rng " + e.getValue()[3]);
        }
        for (final Map.Entry<String, Integer> e : V2_NAMES.entrySet()) {
            System.err.println("[v2-audit] field " + e.getValue() + " " + e.getKey());
        }
    }

    // ------------------------------------------------------------------
    // The proof of v2's undo point (-Danvil.v2.proof=inject|oracle|digest, AnvilRun with -v2seat): a refused action
    // is undone in the callback that took the mark, and the engine's loop asks the seat again.
    //
    // Two readings. Direct: the whole state at the mark (the undo proof's walk, the same roots as the mark, the
    // heuristic's static cache beside them, the view layer with it) against the state right after the undo, and
    // against the state when the seat is next asked, which is after the tail and the head of the engine's
    // priority loop have run on the restored game (the views apart there, since the loop builds them again).
    // Indirect: two arms play the same games. Under `inject` every refusal the game brings is undone, a third
    // of the marked actions are refused at a callback inside them, by a throw or by the value the engine reads
    // as a cancel, in turn and at a depth that walks 1..`depth`, and another third are refused once they have
    // stood, with every cost paid and the action on the stack. A refused continuation is closed, so the play
    // after an undo is never the play that was undone. Under `oracle` the continuations the inject arm saw
    // refused are not played at all: each is closed as a refusal closes it, with no mark and no undo. A game's
    // digest is the fold of the hidden-state digest at each ask of the seat that follows no refused action, so
    // the two arms give one digest for a game exactly when no undone action left anything a later ask shows.
    // Each arm also prints the id counters and the statics as the game ends. `digest` plays with the game's own
    // refusals alone.
    // ------------------------------------------------------------------
    private static final String V2_PROOF = System.getProperty("anvil.v2.proof", "");
    private static final int V2_EVERY = Integer.getInteger("anvil.v2.proof.every", 3);
    private static final int V2_DEPTH = Integer.getInteger("anvil.v2.proof.depth", 12);
    /** The callbacks a throw or a cancel is planned at, whatever its depth: the first of them the action reaches,
     *  with a cancel where the plan is one and the callback reads one, and a throw otherwise. Empty: by depth.
     *  It aims the proof at the asks a random seat seldom reaches inside an action (a cost part's). The
     *  controller gives the proof a step of the seat's own by the name the step's asks are filed under
     *  (a cost part is `getCostDecisionMaker`), at the step's opening, where a cancel is read; where the refusal
     *  then lands is the controller's to say ({@code landed}; interface version 6, point 13). An aimed plan is
     *  not spent on a step that puts no ask. */
    private static final java.util.Set<String> V2_AT = new java.util.HashSet<>(java.util.Arrays.asList(
            System.getProperty("anvil.v2.proof.at", "").split(",")));
    static {
        V2_AT.remove("");
    }
    /** The whole state is walked at every Nth marked action. The walk is the slow part of the instrument, and a
     *  late game's state is ten times an early one's; the cheap readings are taken at every marked action. */
    private static final int V2_WALK = Math.max(1, Integer.getInteger("anvil.v2.proof.walk", 1));
    /** Prints each folded ask's digest hash, and the whole digest of the ask numbered `dump`, to find where two
     *  arms part. */
    private static final boolean V2_ASKS = Boolean.getBoolean("anvil.v2.proof.asks");
    /** In an oracle run: the first `upto` attempts the followed run saw refused, and the one numbered `only`, are
     *  played under a mark and undone instead of skipped, to find which undone attempt parts two arms. */
    private static final int V2_UPTO = Integer.getInteger("anvil.v2.proof.upto", 0);
    private static final int V2_ONLY = Integer.getInteger("anvil.v2.proof.only", 0);
    /** With them: the attempt is marked and undone with nothing played between. */
    private static final boolean V2_BARE = Boolean.getBoolean("anvil.v2.proof.markundo");
    private static boolean bisecting;
    private static final int V2_DUMP = Integer.getInteger("anvil.v2.proof.dump", -1);
    /** At every nth marked action: the roads by which the walk reaches the cards a mark holds. */
    private static final int V2_ROADS = Integer.getInteger("anvil.v2.proof.roads", 0);
    /** Where a run writes, for each game, the continuations it saw refused, and where an oracle run reads them. */
    private static final String V2_DIR = System.getProperty("anvil.v2.proof.dir", "");
    private static final Map<String, int[]> V2P_FIELDS = new TreeMap<>();
    private static final Map<String, Integer> V2P_WHY = new TreeMap<>();
    private static final Map<String, Integer> V2P_AT = new TreeMap<>();
    private static final long[] V2P_TOTAL = new long[12];

    private static final class V2Proof implements forge.ai.anvil.V2Controller.Proof {
        final int idx;
        final long seed;
        long digest = 1469598103934665603L;
        int asks;
        int marked;
        int committed;
        int natural;
        int throwsIn;
        int cancels;
        int unclean;
        int diffUndo;
        int diffAsk;
        int otherDiff;
        int fresh;
        int candidates;
        int walked;
        int skipped;
        int reaskDiff;
        int oracleMissing;
        int atFresh;
        /** The priority ask's ordinal among those that follow no undone action, to the attempts refused there in
         *  their order: the option, and the refusal as the controller gave it (interface version 6, point 1). An
         *  oracle run takes them off as it skips them. */
        final Map<Integer, List<String[]>> refused = new TreeMap<>();
        /** The refusal of the attempt an oracle run skips now. */
        String skipping;
        int planK;
        int planMode;
        String planAt;
        /** What the planned injection was when it was given: THROW or CANCEL. A cancel planned for a callback that
         *  reads none is a throw. */
        int planDid;
        /** Where the planned refusal landed (interface version 6, point 13): whether the controller said so, the
         *  callback of the ask whose answer it followed (null: the step put no ask), and the callback it landed
         *  at, the step's end or the action's end. */
        boolean landed;
        String landedAfter;
        String landedAt;
        int ends;
        /** The callbacks the open action has gone through, for the table of what an injection at the end undid. */
        final java.util.Set<String> through = new java.util.TreeSet<>();
        Shadow s0;
        Object[] roots0;
        List<String> text0;
        long draws0;
        byte[] rng0;
        String statics0;
        String ids0;
        String pins0;
        List<Map<String, Integer>> loops0;
        int log0;

        V2Proof(final int idx, final long seed) {
            this.idx = idx;
            this.seed = seed;
        }

        private int compare(final Game g, final String where) {
            int n = 0;
            if (s0 != null) {
                walked++;
                final Map<String, Integer> diff = s0.diff(Shadow.of(roots0, false));
                for (final String name : diff.keySet()) {
                    // The view layer is counted right after the undo, as any field is: the seat's observation
                    // reads views. At the next ask it is named apart and no part of the count, since the engine's
                    // loop builds views again between the two.
                    if (!name.contains(VIEW) || where.equals("after_undo")) {
                        n++;
                        synchronized (V2P_FIELDS) {
                            V2P_FIELDS.computeIfAbsent(where + " " + name, x -> new int[1])[0]++;
                        }
                    } else if (V2_ASKS) {
                        synchronized (V2P_FIELDS) {
                            V2P_FIELDS.computeIfAbsent(where + "_view " + name, x -> new int[1])[0]++;
                        }
                    }
                }
            }
            final List<String> other = new ArrayList<>();
            if (!text0.equals(text(g))) {
                other.add("text");
            }
            if (MyRandom.callCount() != draws0 || !Arrays.equals(rng0, ForkFidelityCheck.snapshotRng())) {
                other.add("rng");
            }
            if (!loops0.equals(RunawayLoop.snapshot(g))) {
                other.add("loops");
            }
            if (g.getGameLog().size() != log0) {
                other.add("log");
            }
            for (final String name : PerGame.staticsChanged(statics0, AnvilUndo.staticsText())) {
                other.add("static " + name);
            }
            for (final String name : PerGame.staticsChanged(ids0, PerGame.idCounters())) {
                other.add("id " + name);
            }
            if (!pins0.equals(String.valueOf(forge.game.card.token.TokenInfo.snapshotPins(g)))) {
                other.add("pins");
            }
            for (final String name : other) {
                synchronized (V2P_FIELDS) {
                    V2P_FIELDS.computeIfAbsent(where + " other:" + name, x -> new int[1])[0]++;
                }
            }
            otherDiff += other.isEmpty() ? 0 : 1;
            return n + other.size();
        }

        @Override
        public void asked(final Game g, final Player p, final boolean again) {
            if (again && text0 != null && s0 != null && compare(g, "at_ask") > 0) {
                diffAsk++;
            }
            s0 = null;
            text0 = null;
            asks++;
            final int now = ForkFidelityCheck.digest(g, true).hashCode();
            if (again) {
                // the ask that follows an undone action: a run that never attempted the action has no such ask,
                // so it is not folded, and the game it shows is the game the ask before it showed
                if (now != atFresh) {
                    reaskDiff++;
                }
                return;
            }
            fresh++;
            atFresh = now;
            if (V2_ASKS) {
                System.err.println("[v2-ask] " + idx + " " + fresh + " " + Integer.toHexString(now));
            }
            if (V2_DUMP >= 0) {
                // with -Dforge.undo.debug=true: who drew from the random stream since the ask before
                final String draws = MyRandom.drainTrace(40);
                if (V2_DUMP == fresh) {
                    System.err.println("[v2-draws] since the ask before:" + draws);
                }
            }
            if (V2_DUMP == fresh) {
                for (final String line : ForkFidelityCheck.digest(g, true)) {
                    System.err.println("[v2-dump] " + line);
                }
            }
            digest = (digest ^ now) * 1099511628211L;
        }

        @Override
        public int marking(final Game g, final Player p, final forge.game.spellability.SpellAbility sa,
                final String option) {
            if (V2_PROOF.equals("oracle")) {
                final List<String[]> seen = refused.get(fresh);
                String[] hit = null;
                if (seen != null) {
                    for (final String[] e : seen) {
                        if (e[0].equals(option)) {
                            hit = e;
                            break;
                        }
                    }
                }
                if (hit == null) {
                    marked++;
                    return BARE;
                }
                seen.remove(hit);
                if (++candidates > V2_UPTO && candidates != V2_ONLY) {
                    skipped++;
                    skipping = hit[1];
                    return SKIP;
                }
                // a bisection: this one attempt is played under a mark and undone, as the run it follows did.
                // Where the play stands here (the followed run refused it by an injection), it is refused at
                // its end
                bisecting = true;
                if (V2_ASKS) {
                    System.err.println("[v2-attempt] " + idx + " candidate " + candidates + " at ask " + fresh + " "
                            + option + " " + sa.getHostCard() + " | " + sa);
                }
            }
            marked++;
            planMode = bisecting ? END : NONE;
            bisecting = false;
            planAt = null;
            planDid = NONE;
            landed = false;
            landedAfter = null;
            landedAt = null;
            through.clear();
            if (V2_PROOF.equals("inject") && marked % V2_EVERY == 0) {
                // a throw and a cancel in turn, at a depth that walks
                final int n = marked / V2_EVERY;
                planMode = n % 2 == 0 ? THROW : CANCEL;
                planK = 1 + (n / 2) % V2_DEPTH;
            } else if (V2_PROOF.equals("inject") && marked % V2_EVERY == 1) {
                // a refusal once the action has stood: few actions stand, so as many again are planned for it
                planMode = END;
            }
            text0 = text(g);
            draws0 = MyRandom.callCount();
            rng0 = ForkFidelityCheck.snapshotRng();
            loops0 = RunawayLoop.snapshot(g);
            log0 = g.getGameLog().size();
            // one array for the walks that are compared: it is their root. The heuristic's cache is walked beside
            // the undo's own roots: it is static, so no root of the game reaches it
            final Object[] own = AnvilUndo.roots(g);
            roots0 = Arrays.copyOf(own, own.length + 1);
            roots0[own.length] = forge.ai.AiCache.contents();
            s0 = marked % V2_WALK == 0 ? Shadow.of(roots0, false) : null;
            if (V2_ROADS > 0 && marked % V2_ROADS == 0) {
                final Shadow sh = s0 != null ? s0 : Shadow.of(roots0, false);
                final List<Map.Entry<String, Integer>> roads = new ArrayList<>(sh.cardRoads(5).entrySet());
                roads.sort((a, b) -> b.getValue() - a.getValue());
                int cards = 0;
                for (final Map.Entry<String, Integer> e : roads) {
                    cards += e.getValue();
                }
                System.err.println("[v2-roads] game " + idx + " mark " + marked + " turn " + g.getPhaseHandler().getTurn()
                        + " objects " + sh.order.size() + " cards " + cards + " in game " + g.getCardsInGame().size());
                for (int i = 0; i < Math.min(25, roads.size()); i++) {
                    System.err.println("[v2-roads]   " + roads.get(i).getValue() + " " + roads.get(i).getKey());
                }
            }
            return V2_PROOF.equals("oracle") && V2_BARE ? MARK_UNDO : MARK;
        }

        @Override
        public void marked(final Game g) {
            // after the mark, which is what brings the list of counters up to date
            statics0 = AnvilUndo.staticsText();
            ids0 = PerGame.idCounters();
            pins0 = String.valueOf(forge.game.card.token.TokenInfo.snapshotPins(g));
        }

        @Override
        public int inject(final Game g, final int ordinal, final String callback, final boolean cancellable) {
            final String name = callback.substring(0, callback.indexOf('(') < 0 ? callback.length() : callback.indexOf('('));
            through.add(name);
            if (!V2_AT.isEmpty()) {
                if (planMode == NONE || planMode == END || !V2_AT.contains(name)) {
                    return NONE;
                }
                final int mode = planMode == CANCEL && cancellable ? CANCEL : THROW;
                planAt = (mode == THROW ? "throw " : "cancel ") + "depth " + ordinal + " " + callback;
                planDid = mode;
                // an aimed plan is for a step that asks: one that puts no ask is passed over and the plan is
                // given again at the next callback of the name (most cost parts are a tap, which asks nothing)
                return mode | ASKED;
            }
            if (planMode == NONE || planMode == END || ordinal < planK || (planMode == CANCEL && !cancellable)) {
                return NONE;
            }
            planAt = (planMode == THROW ? "throw " : "cancel ") + "depth " + ordinal + " " + callback;
            planDid = planMode;
            return planMode;
        }

        @Override
        public void passed(final Game g, final String callback) {
            // the aimed plan met a step that asked nothing: nothing was injected into this action yet
            planAt = null;
            planDid = NONE;
        }

        @Override
        public void landed(final Game g, final int mode, final String callback, final String answered,
                final String at) {
            landed = true;
            landedAfter = answered;
            landedAt = at;
        }

        @Override
        public boolean stood(final Game g, final Player p) {
            if (planMode != END) {
                if (planAt == null) {
                    return false;
                }
                // The injection landed and the action stood all the same: the engine took the cancel for an
                // answer (a charm with no mode chosen is cast with none) or caught the throw. The action stands
                // on an answer the seat did not give and the other arm cannot follow, so it is refused here.
                synchronized (V2P_FIELDS) {
                    V2P_AT.merge("stood after " + planAt.replaceAll("depth \\d+ ", ""), 1, Integer::sum);
                }
                return true;
            }
            planAt = "end";
            synchronized (V2P_FIELDS) {
                for (final String callback : through) {
                    V2P_AT.merge("end through " + callback, 1, Integer::sum);
                }
                V2P_AT.merge("end on a stack of " + g.getStack().size(), 1, Integer::sum);
            }
            return true;
        }

        @Override
        public void undone(final Game g, final Player p, final String option, final String why,
                final boolean injected, final boolean clean) {
            if (!clean) {
                unclean++;
            }
            if (compare(g, "after_undo") > 0) {
                diffUndo++;
            }
            synchronized (V2P_FIELDS) {
                V2P_WHY.merge(injected ? "injected" : String.valueOf(why), 1, Integer::sum);
                if (injected && planAt != null && planMode != END) {
                    V2P_AT.merge(planAt.replaceAll("depth \\d+ ", ""), 1, Integer::sum);
                    for (final String key : forge.ai.anvil.V2Controller.Proof.landing(planDid, planAt.replaceAll("^\\w+ depth \\d+ ", ""), landed,
                            landedAfter, landedAt)) {
                        V2P_AT.merge(key, 1, Integer::sum);
                    }
                    V2P_AT.merge("depth " + planAt.replaceAll(".*depth (\\d+) .*", "$1"), 1, Integer::sum);
                }
            }
            if (injected) {
                if (planMode == END) {
                    ends++;
                } else if (planDid == THROW) {
                    throwsIn++;         // by what was injected: a cancel planned where none is read is a throw
                } else {
                    cancels++;
                }
            } else {
                natural++;
            }
            refused.computeIfAbsent(fresh, x -> new ArrayList<>()).add(new String[] {option, null});
        }

        @Override
        public void refusal(final String option, final String refusal) {
            final List<String[]> at = refused.get(fresh);
            if (at != null && !at.isEmpty() && at.get(at.size() - 1)[0].equals(option)) {
                at.get(at.size() - 1)[1] = refusal;
            }
        }

        @Override
        public String skipped(final String option) {
            final String r = skipping;
            skipping = null;
            return r;
        }

        @Override
        public void committed(final Game g, final Player p) {
            committed++;
            s0 = null;
            text0 = null;
        }
    }

    private static V2Proof v2Proof;

    public static void v2ProofStart(final int idx, final long seed, final Game game) {
        if (V2_PROOF.isEmpty()) {
            return;
        }
        v2Proof = new V2Proof(idx, seed);
        if (V2_PROOF.equals("oracle")) {
            final java.io.File f = new java.io.File(V2_DIR, "g" + idx + ".txt");
            try {
                for (final String line : java.nio.file.Files.readAllLines(f.toPath())) {
                    // the ask's ordinal, the option and, from interface version 6, the refusal
                    final String[] cell = line.split("\t", 3);
                    v2Proof.refused.computeIfAbsent(Integer.parseInt(cell[0]), x -> new ArrayList<>())
                            .add(new String[] {cell[1], cell.length > 2 ? cell[2] : null});
                }
            } catch (final java.io.IOException | RuntimeException e) {
                v2Proof.oracleMissing = 1;
                System.err.println("[v2-proof] game " + idx + " has no list of refused continuations: " + e);
            }
        }
        forge.ai.anvil.V2Controller.proof = v2Proof;
    }

    public static void v2ProofEnd(final Game game, final String status) {
        final V2Proof v = v2Proof;
        if (v == null) {
            return;
        }
        v2Proof = null;
        forge.ai.anvil.V2Controller.proof = null;
        if (V2_ASKS) {
            System.err.println("[v2-ask] " + v.idx + " folded " + Long.toHexString(v.digest));
            for (final String line : ForkFidelityCheck.digest(game, true)) {
                System.err.println("[v2-end] " + line);
            }
        }
        final long end = (v.digest ^ ForkFidelityCheck.digest(game, true).hashCode()) * 1099511628211L;
        System.err.println("[v2-proof] game " + v.idx + " seed " + v.seed + " digest " + Long.toHexString(end)
                + " status " + status + " asks " + v.asks + " marked " + v.marked + " committed " + v.committed
                + " natural " + v.natural + " throws " + v.throwsIn + " cancels " + v.cancels + " unclean "
                + v.unclean + " diff_after_undo " + v.diffUndo + " diff_at_ask " + v.diffAsk + " fresh " + v.fresh
                + " reask_digest_diff " + v.reaskDiff + " turn " + game.getPhaseHandler().getTurn() + " walked "
                + v.walked + " skipped " + v.skipped + " ends " + v.ends
                // what an undo could leave that neither play nor the digest shows: the counters ids are drawn
                // from, as the game ends; two arms that played one game end on the same
                + " ids " + Integer.toHexString(PerGame.idCounters().hashCode()));
        if (!V2_DIR.isEmpty()) {
            // The static counters as the game ends, by name, for the report to compare between the arms. A mark
            // of the ended game is taken first, in both arms alike: the counters listed are those of the classes
            // a mark has seen, and an arm that never undoes has taken none.
            AnvilUndo.mark(game);
            try {
                final java.io.File dir = new java.io.File(V2_DIR, "statics-" + V2_PROOF);
                dir.mkdirs();
                java.nio.file.Files.write(new java.io.File(dir, "g" + v.idx + ".txt").toPath(),
                        (PerGame.idCounters() + " " + AnvilUndo.staticsText()).replace(' ', '\n')
                                .getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (final java.io.IOException e) {
                System.err.println("[v2-proof] game " + v.idx + ": the statics were not written: " + e);
            }
        }
        if (!V2_DIR.isEmpty() && !V2_PROOF.equals("oracle")) {
            final StringBuilder sb = new StringBuilder();
            for (final Map.Entry<Integer, List<String[]>> e : v.refused.entrySet()) {
                for (final String[] one : e.getValue()) {
                    sb.append(e.getKey()).append('\t').append(one[0]);
                    if (one[1] != null) {
                        sb.append('\t').append(one[1]);
                    }
                    sb.append('\n');
                }
            }
            try {
                new java.io.File(V2_DIR).mkdirs();
                java.nio.file.Files.write(new java.io.File(V2_DIR, "g" + v.idx + ".txt").toPath(),
                        sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
            } catch (final java.io.IOException e) {
                System.err.println("[v2-proof] game " + v.idx + ": the refused continuations were not written: " + e);
            }
        }
        synchronized (V2P_FIELDS) {
            final long[] t = {1, v.asks, v.marked, v.committed, v.natural, v.throwsIn, v.cancels, v.unclean,
                    v.diffUndo, v.diffAsk, v.otherDiff, v.reaskDiff};
            for (int i = 0; i < t.length; i++) {
                V2P_TOTAL[i] += t[i];
            }
        }
    }

    public static void v2ProofReport() {
        if (V2_PROOF.isEmpty()) {
            return;
        }
        synchronized (V2P_FIELDS) {
            System.err.println("[v2-proof] total games " + V2P_TOTAL[0] + " asks " + V2P_TOTAL[1] + " marked "
                    + V2P_TOTAL[2] + " committed " + V2P_TOTAL[3] + " natural " + V2P_TOTAL[4] + " throws "
                    + V2P_TOTAL[5] + " cancels " + V2P_TOTAL[6] + " unclean " + V2P_TOTAL[7] + " diff_after_undo "
                    + V2P_TOTAL[8] + " diff_at_ask " + V2P_TOTAL[9] + " other_diff " + V2P_TOTAL[10]
                    + " reask_digest_diff " + V2P_TOTAL[11]);
            for (final Map.Entry<String, Integer> e : V2P_WHY.entrySet()) {
                System.err.println("[v2-proof] why " + e.getValue() + " " + e.getKey());
            }
            for (final Map.Entry<String, Integer> e : V2P_AT.entrySet()) {
                System.err.println("[v2-proof] at " + e.getValue() + " " + e.getKey());
            }
            for (final Map.Entry<String, int[]> e : V2P_FIELDS.entrySet()) {
                System.err.println("[v2-proof] field " + e.getValue()[0] + " " + e.getKey());
            }
        }
    }

    private static String names(final Map<String, Integer> diff) {
        final List<String> game = new ArrayList<>();
        for (final String name : diff.keySet()) {
            if (!name.contains(VIEW)) {
                game.add(name);
            }
        }
        final String s = String.join("|", game).replace(',', ';');
        return s.length() > NAMES_CAP ? s.substring(0, NAMES_CAP) + "..." : s;
    }

    private static void merge(final Map<String, int[]> into, final Map<String, Integer> diff) {
        for (final Map.Entry<String, Integer> e : diff.entrySet()) {
            final int[] n = into.computeIfAbsent(e.getKey(), k -> new int[2]);
            n[0]++;
            n[1] += e.getValue();
        }
    }

    static final class PerGame {
        final long seed;
        int events;
        // the mark and rollback with nothing in between, in the mainline
        int nMoments;
        int nRefused;
        int nUnclean;
        int nProblems;
        int nDiffMoments;
        int nGameDiffMoments;
        int nBlindDiffMoments;
        int nRawDiffMoments;
        int nRawGameDiffMoments;
        int nRawProblems;
        int nTextDiffMoments;
        int nDrawMoments;
        long nDraws;
        int nInstrDrawMoments;
        int nErrors;
        final Map<String, int[]> nFields = new TreeMap<>();
        final Map<String, int[]> nRawFields = new TreeMap<>();
        // the rollback of a played step, in a copy
        int rAttempts;
        int rPlayedOnly;
        int rCopyCrash;
        int rRefused;
        int rMeasured;
        int rUnclean;
        int rDiffMoments;
        int rGameDiffMoments;
        int rBlindDiffMoments;
        int rTextDiffMoments;
        int rDrawSteps;
        long rDraws;
        long rRestoreDraws;
        int rReplayed;
        int rReplayMatch;
        int rErrors;
        String rFirstError = "";
        final Map<String, int[]> rFields = new TreeMap<>();
        /**
         * By kind of step: moments, with a difference in what the memento walks (views apart), replayed, replay
         * matched, with a difference beyond the memento's walk.
         */
        final Map<String, int[]> rKinds = new TreeMap<>();
        final Map<String, Integer> rStatics = new TreeMap<>();
        int rUnshared;
        int rMainChecked;
        int rMainDiffSteps;
        final Map<String, int[]> rMainFields = new TreeMap<>();
        // the copy against the mainline
        boolean cDone;
        int cPairs;
        int cMainObjects;
        int cCopyObjects;
        int cAiMemory;
        String cError = "";
        final Map<String, Integer> cFields = new TreeMap<>();
        final Map<String, Integer> cUnpaired = new TreeMap<>();

        PerGame(final long seed) {
            this.seed = seed;
        }

        /** Returns true when a step of the mainline was undone here, so that the event is of a moment no more. */
        boolean atPriority(final Game game, final ScheduledExecutorService watchdogs) {
            events++;
            if (NOOP) {
                try {
                    noop(game);
                } catch (final RuntimeException e) {
                    nErrors++;
                    System.err.println("[forkcheck] undo measurement failed at seed " + seed + ": " + e);
                }
            }
            if (REAL_EVERY > 0 && events % REAL_EVERY == REAL_EVERY / 2) {
                real(game, watchdogs);
            }
            if (MAIN_EVERY > 0 && mStage > 0) {
                try {
                    mStage++;
                    if (mStage == 1 + mSpan) {
                        mainUndo(game);
                        return true;
                    }
                    if (mStage == 1 + 2 * mSpan) {
                        mainReplayed(game, false);
                    }
                } catch (final Throwable t) {
                    mainError(t);
                }
            }
            return false;
        }

        /** After the forkcheck's own work at a priority ask: where a step of the mainline is marked. */
        void afterPriority(final Game game) {
            if (MAIN_EVERY <= 0 || mStage > 0 || game.isGameOver()) {
                return;
            }
            mIdle++;
            if (mIdle % MAIN_EVERY != (MAIN_EVERY / 2) % MAIN_EVERY) {
                return;
            }
            try {
                mainMark(game);
            } catch (final Throwable t) {
                mainError(t);
            }
        }

        /** A subscriber of the game's events that notes the kinds seen while a step of the mainline is in flight. */
        Object eventTap() {
            return new Object() {
                @com.google.common.eventbus.Subscribe
                public void onAnyEvent(final GameEvent ev) {
                    if (mStage > 0) {
                        mSeen.add(ev.getClass().getSimpleName());
                    }
                }
            };
        }

        // ------------------------------------------------------------------
        // The undo of a played step, in the mainline, by AnvilUndo
        // ------------------------------------------------------------------
        int mIdle;
        int mAttempts;
        int mMarkFailed;
        int mMeasured;
        int mUnclean;
        int mDiffSteps;
        int mGameDiffSteps;
        int mViewDiffSteps;
        int mTextDiffSteps;
        int mRngDiffSteps;
        int mStaticDiffSteps;
        int mLoopDiffSteps;
        int mLogDiffSteps;
        int mDrawSteps;
        long mDraws;
        int mReplayed;
        int mReplayMatch;
        int mEndedInStep;
        int mEndedInReplay;
        int mErrors;
        String mFirstError = "";
        long mMarkNs;
        long mUndoNs;
        final Map<String, int[]> mFields = new TreeMap<>();
        /** By kind of step: steps, with a difference outside the views, replayed, replay matched. */
        final Map<String, int[]> mKinds = new TreeMap<>();
        final Map<String, Integer> mStaticNames = new TreeMap<>();
        private int mStage;
        private int mSpan;
        private boolean mUndone;
        private AnvilUndo.Mark mMark;
        private Shadow mShadow1;
        private List<String> mText1;
        private long mDraws1;
        private byte[] mRng1;
        private String mStatics1;
        private String mIds1;
        private String mPins1;
        private Object mCache1;
        private List<Map<String, Integer>> mLoops1;
        private int mLog1;
        private List<String> mPlayed;
        private String mKind = "";
        private String mRowHead;
        private String mRowTail = "";
        private final Set<String> mSeen = new TreeSet<>();

        private void mainMark(final Game game) {
            final PhaseHandler ph = game.getPhaseHandler();
            mAttempts++;
            mSpan = 1 + (mAttempts - 1) % 3;
            mUndone = false;
            mRowHead = null;
            mRowTail = "";
            mText1 = text(game);
            mDraws1 = MyRandom.callCount();
            mRng1 = ForkFidelityCheck.snapshotRng();
            mLoops1 = RunawayLoop.snapshot(game);
            mLog1 = game.getGameLog().size();
            mShadow1 = Shadow.of(game, true);
            mCache1 = forge.ai.AiCache.snapshot(); // static, so the walk from the game does not reach it
            final long n0 = System.nanoTime();
            mMark = AnvilUndo.mark(game);
            final long markNs = System.nanoTime() - n0;
            if (mMark == null) {
                mMarkFailed++;
                mShadow1 = null;
                return;
            }
            mMarkNs += markNs;
            mStatics1 = AnvilUndo.staticsText(); // after the mark, which is what brings the list of counters up to date
            mIds1 = idCounters();
            mPins1 = String.valueOf(forge.game.card.token.TokenInfo.snapshotPins(game));
            if (MAIN_PERTURB) {
                MyRandom.setRandom(new java.util.Random(seed * 1000003L + events));
            }
            mRowHead = "main," + seed + "," + events + "," + ph.getTurn() + ","
                    + (ph.getPhase() == null ? "" : ph.getPhase().name()) + "," + game.getStack().size() + ","
                    + mMark.objectCount() + "," + markNs;
            mSeen.clear();
            mStage = 1;
        }

        private void mainUndo(final Game game) {
            mUndone = true;
            mKind = mSpan + ":" + RealProbe.classify(mSeen);
            final long stepDraws = MyRandom.callCount() - mDraws1;
            mPlayed = ForkFidelityCheck.digest(game, true);
            final long n0 = System.nanoTime();
            final boolean clean = AnvilUndo.undo(mMark);
            final long undoNs = System.nanoTime() - n0;
            mUndoNs += undoNs;
            if (!MAIN_DAMAGE.isEmpty()) {
                damage(game);
            }
            final Shadow after = Shadow.of(game, true);
            final Map<String, Integer> diff = mShadow1.diff(after);
            int game0 = 0;
            int view = 0;
            for (final String name : diff.keySet()) {
                if (name.contains(VIEW)) {
                    view++;
                } else {
                    game0++;
                }
            }
            final boolean textDiff = !mText1.equals(text(game));
            final boolean rngDiff = MyRandom.callCount() != mDraws1
                    || !Arrays.equals(mRng1, ForkFidelityCheck.snapshotRng());
            final boolean loopDiff = !mLoops1.equals(RunawayLoop.snapshot(game));
            final boolean logDiff = game.getGameLog().size() != mLog1;
            final List<String> staticDiff = staticsChanged(mStatics1, AnvilUndo.staticsText());
            for (final String name : staticsChanged(mIds1, idCounters())) {
                if (!staticDiff.contains(name)) {
                    staticDiff.add(name);
                }
            }
            if (!mCache1.equals(forge.ai.AiCache.snapshot())) {
                staticDiff.add("AiCache");
            }
            if (!mPins1.equals(String.valueOf(forge.game.card.token.TokenInfo.snapshotPins(game)))) {
                staticDiff.add("TokenInfo.pins");
            }
            mMeasured++;
            final int[] k = mKinds.computeIfAbsent(mKind, x -> new int[4]);
            k[0]++;
            if (!clean) {
                mUnclean++;
            }
            if (!diff.isEmpty()) {
                mDiffSteps++;
                merge(mFields, diff);
            }
            if (game0 > 0) {
                mGameDiffSteps++;
                k[1]++;
            }
            if (view > 0) {
                mViewDiffSteps++;
            }
            if (textDiff) {
                mTextDiffSteps++;
            }
            if (rngDiff) {
                mRngDiffSteps++;
            }
            if (loopDiff) {
                mLoopDiffSteps++;
            }
            if (logDiff) {
                mLogDiffSteps++;
            }
            if (!staticDiff.isEmpty()) {
                mStaticDiffSteps++;
                for (final String name : staticDiff) {
                    mStaticNames.merge(name, 1, Integer::sum);
                }
            }
            if (stepDraws != 0) {
                mDrawSteps++;
                mDraws += stepDraws;
            }
            // the columns of the moments file; nraw carries the differences in the view layer, and the names
            // column every named difference, with what was not put back beside the game: rng, loops, log, statics
            final List<String> extra = new ArrayList<>();
            if (rngDiff) {
                extra.add("side:rng");
            }
            if (loopDiff) {
                extra.add("side:loops");
            }
            if (logDiff) {
                extra.add("side:log");
            }
            for (final String name : staticDiff) {
                extra.add("side:static " + name);
            }
            final String names = names(diff);
            mRowHead += "," + undoNs + ",,," + stepDraws + "," + diff.size() + "," + game0 + "," + beyondWalk(diff)
                    + "," + view + "," + (textDiff ? 1 : 0) + "," + (clean ? 1 : 0) + "," + mKind;
            mRowTail = (names + (extra.isEmpty() ? "" : (names.isEmpty() ? "" : "|") + String.join("|", extra)))
                    .replace(',', ';');
            mShadow1 = null;
            mSeen.clear();
        }

        /**
         * The engine's id counters by name, read here and not through the undo: a counter the undo does not know
         * of is then still compared. A class that is renamed upstream reads as "missing", which is a difference
         * from nothing and so never a silent pass of a counter that moved.
         */
        private static final String[] ID_COUNTERS = { "forge.game.Game#maxId", "forge.game.spellability.SpellAbility#maxId",
                "forge.game.spellability.SpellAbilityStackInstance#maxId", "forge.game.trigger.Trigger#maxId",
                "forge.game.staticability.StaticAbility#maxId", "forge.game.replacement.ReplacementEffect#maxId",
                "forge.game.combat.CombatView#nextId" };

        private static String idCounters() {
            final StringBuilder sb = new StringBuilder();
            for (final String name : ID_COUNTERS) {
                final int at = name.indexOf('#');
                final String shortName = name.substring(name.lastIndexOf('.', at) + 1, at) + "." + name.substring(at + 1);
                String value;
                try {
                    final Field f = Class.forName(name.substring(0, at)).getDeclaredField(name.substring(at + 1));
                    f.setAccessible(true);
                    value = String.valueOf(f.get(null));
                } catch (final ReflectiveOperationException | RuntimeException e) {
                    value = "missing" + System.nanoTime();
                }
                sb.append(sb.length() == 0 ? "" : " ").append(shortName).append('=').append(value);
            }
            return sb.toString();
        }

        private static void damage(final Game game) {
            final List<String> kinds = Arrays.asList(MAIN_DAMAGE.split(","));
            if (kinds.contains("rng")) {
                MyRandom.getRandom().nextInt(7);
            }
            if (kinds.contains("log")) {
                game.getGameLog().add(forge.game.GameLogEntryType.INFORMATION, "forkcheck control");
            }
            for (final Player p : game.getPlayers()) {
                for (final Card c : p.getCardsIn(forge.game.zone.ZoneType.Library)) {
                    if (kinds.contains("static") && c.getFirstSpellAbility() != null) {
                        c.getFirstSpellAbility().copy(); // takes an ability id and is dropped
                    }
                    if (kinds.contains("memory") && p.getController() instanceof forge.ai.PlayerControllerAi) {
                        AiCardMemory.rememberCard(p, c, AiCardMemory.MemorySet.REVEALED_CARDS);
                    }
                    break;
                }
            }
        }

        /** The counters of the first text whose value differs in the second; one the second has gained is no difference. */
        private static List<String> staticsChanged(final String was, final String now) {
            final Set<String> have = new HashSet<>(Arrays.asList(now.split(" ")));
            final List<String> out = new ArrayList<>();
            for (final String entry : was.split(" ")) {
                if (!entry.isEmpty() && !have.contains(entry)) {
                    out.add(entry.substring(0, entry.indexOf('=')));
                }
            }
            return out;
        }

        private void mainReplayed(final Game game, final boolean ended) {
            final boolean same = !ended && (MAIN_PERTURB || mPlayed.equals(ForkFidelityCheck.digest(game, true)));
            mReplayed++;
            final int[] k = mKinds.computeIfAbsent(mKind, x -> new int[4]);
            k[2]++;
            if (same) {
                mReplayMatch++;
                k[3]++;
            }
            mainFinish(same ? "1" : "0");
        }

        private void mainFinish(final String replay) {
            if (mRowHead != null && moments != null) {
                moments.println(mRowHead + "," + replay + "," + mRowTail);
            }
            mRowHead = null;
            mMark = null;
            mShadow1 = null;
            mPlayed = null;
            mStage = 0;
        }

        private void mainError(final Throwable t) {
            mErrors++;
            if (mFirstError.isEmpty()) {
                final StackTraceElement[] st = t.getStackTrace();
                mFirstError = t + (st.length > 0 ? " at " + st[0] : "");
            }
            mRowHead = null;
            mainFinish("");
        }

        /** The mainline is over: a step it ended inside has no undo, and a replay it ended inside did not match. */
        void gameEnded(final Game game) {
            if (MAIN_EVERY <= 0 || mStage == 0) {
                return;
            }
            if (!mUndone) {
                mEndedInStep++;
                mRowHead = null;
                mainFinish("");
            } else if (MAIN_PERTURB) {
                mainReplayed(game, false); // the replay is the game's own play, and the game ended in it
            } else {
                mEndedInReplay++;
                mainReplayed(game, true);
            }
        }

        private void noop(final Game game) {
            final PhaseHandler ph = game.getPhaseHandler();
            final long c0 = MyRandom.callCount();
            final List<String> t0 = text(game);
            final Shadow s0 = Shadow.of(game, false);
            // the memento alone: captured and written back, with nothing of the undo manager around it
            final long r0 = System.nanoTime();
            final GameMemento raw = GameMemento.capture(game);
            final long r1 = System.nanoTime();
            raw.restore();
            final long r2 = System.nanoTime();
            final Shadow s1 = Shadow.of(game, false);
            final Map<String, Integer> rawDiff = s0.diff(s1);
            nRawProblems += raw.problems.size();
            if (!rawDiff.isEmpty()) {
                nRawDiffMoments++;
                merge(nRawFields, rawDiff);
                if (outsideViews(rawDiff) > 0) {
                    nRawGameDiffMoments++;
                }
            }
            // the undo manager's mark and rollback, which is the memento plus the log's cut, the views' refresh
            // and two events
            final UndoManager um = game.getUndoManager();
            final long c1 = MyRandom.callCount();
            final long n0 = System.nanoTime();
            final UndoManager.Mark mark = um.markForRollback(game);
            final long n1 = System.nanoTime();
            nMoments++;
            if (mark == null) {
                nRefused++;
                row("noop", events, ph, game, 0, n1 - n0, -1, r1 - r0, r2 - r1, 0, 0, 0, 0, rawDiff.size(), false,
                        false, "refused", "", "");
                return;
            }
            final boolean clean = um.rollbackTo(game, mark);
            final long n2 = System.nanoTime();
            final long draws = MyRandom.callCount() - c1;
            final Shadow s2 = Shadow.of(game, false);
            final List<String> t1 = text(game);
            final Map<String, Integer> diff = s1.diff(s2);
            final int outside = outsideViews(diff);
            final boolean textDiff = !t0.equals(t1);
            if (!clean) {
                nUnclean++;
            }
            nProblems += mark.memento().problems.size();
            if (!diff.isEmpty()) {
                nDiffMoments++;
                merge(nFields, diff);
            }
            if (outside > 0) {
                nGameDiffMoments++;
            }
            if (beyondWalk(diff) + beyondWalk(rawDiff) > 0) {
                nBlindDiffMoments++;
            }
            if (textDiff) {
                nTextDiffMoments++;
            }
            if (draws != 0) {
                nDrawMoments++;
                nDraws += draws;
            }
            if (MyRandom.callCount() - c0 != draws) {
                nInstrDrawMoments++;
            }
            final Map<String, Integer> both = new TreeMap<>(rawDiff);
            both.putAll(diff);
            row("noop", events, ph, game, mark.memento().objectCount(), n1 - n0, n2 - n1, r1 - r0, r2 - r1, draws,
                    diff.size(), outside, beyondWalk(both), rawDiff.size(), textDiff, clean, "", "", names(both));
        }

        private void row(final String mode, final int idx, final PhaseHandler ph, final Game g, final int objects,
                final long markNs, final long restoreNs, final long rawMarkNs, final long rawRestoreNs,
                final long draws, final int ndiff, final int ngame, final int nblind, final int nraw,
                final boolean textDiff,
                final boolean clean, final String kind, final String replay, final String names) {
            if (moments == null) {
                return;
            }
            moments.println(mode + "," + seed + "," + idx + "," + ph.getTurn() + ","
                    + (ph.getPhase() == null ? "" : ph.getPhase().name()) + ","
                    + g.getStack().size() + "," + objects + "," + markNs + "," + restoreNs + "," + rawMarkNs + ","
                    + rawRestoreNs + "," + draws + "," + ndiff + "," + ngame + "," + nblind + "," + nraw + ","
                    + (textDiff ? 1 : 0) + "," + (clean ? 1 : 0) + "," + kind + "," + replay + "," + names);
        }

        @SuppressWarnings("rawtypes")
        private void real(final Game game, final ScheduledExecutorService watchdogs) {
            if (!MAIN_DIFF) {
                realStep(game, watchdogs);
                return;
            }
            final Shadow before = Shadow.of(game, false);
            final Map<Player, Map<AiCardMemory.MemoryType, Set>> memory = new HashMap<>();
            for (final Player p : game.getPlayers()) {
                memory.put(p, AiCardMemory.snapshotAll(p));
            }
            realStep(game, watchdogs);
            final Map<String, Integer> diff = before.diff(Shadow.of(game, false));
            for (final Player p : game.getPlayers()) {
                final Map<AiCardMemory.MemoryType, Set> was = memory.get(p);
                final Map<AiCardMemory.MemoryType, Set> now = AiCardMemory.snapshotAll(p);
                if (was == null ? now != null : !was.equals(now)) {
                    diff.merge("ai:AiCardMemory", 1, Integer::sum);
                }
            }
            rMainChecked++;
            if (!diff.isEmpty()) {
                rMainDiffSteps++;
                merge(rMainFields, diff);
            }
        }

        private void realStep(final Game game, final ScheduledExecutorService watchdogs) {
            rAttempts++;
            final byte[] rng = ForkFidelityCheck.snapshotRng();
            final Object[] statics = RESTORE_STATICS ? staticSave() : null;
            final Game copy;
            try {
                copy = new GameCopier(game).withStack(COPY_STACK).makeCopy();
            } catch (final Throwable t) {
                rCopyCrash++;
                MyRandom.setRandom(ForkFidelityCheck.restoreRng(rng));
                if (statics != null) {
                    staticRestore(statics);
                }
                return;
            }
            if (UNSHARE) {
                try {
                    rUnshared += unshare(copy);
                } catch (final ReflectiveOperationException | RuntimeException e) {
                    error(e);
                }
            }
            if (!PLAY_COPY) {
                copy.setGameOver(GameEndReason.Draw); // the copy ends as a played one does
                MyRandom.setRandom(ForkFidelityCheck.restoreRng(rng));
                if (statics != null) {
                    staticRestore(statics);
                }
                return;
            }
            final RealProbe probe = new RealProbe(this, copy, events, 1 + (rAttempts - 1) % 3);
            ScheduledFuture<?> clock = null;
            try {
                copy.subscribeToEvents(probe);
                copy.getPhaseHandler().devResumeAtPriority();
                copy.copyLastState();
                MyRandom.setRandom(ForkFidelityCheck.restoreRng(rng));
                clock = watchdogs.schedule(() -> copy.setGameOver(GameEndReason.Draw), COPY_CLOCK_S,
                        TimeUnit.SECONDS);
                copy.getPhaseHandler().mainGameLoop();
                if (!probe.done) { // the game ended inside the step or inside its replay
                    if (probe.mark != null && !probe.undone) {
                        probe.undo(false, "+gameover");
                    } else if (probe.undone) {
                        probe.replayed();
                    }
                    probe.finish();
                }
            } catch (final Throwable t) {
                error(t);
            } finally {
                if (clock != null) {
                    clock.cancel(false);
                }
                probe.done = true;
                if (!copy.isGameOver()) {
                    copy.setGameOver(GameEndReason.Draw);
                }
                MyRandom.setRandom(ForkFidelityCheck.restoreRng(rng));
                if (statics != null) {
                    staticRestore(statics);
                }
            }
        }

        /** Gives every card of the copy its own hidden-keyword lists; returns how many lists were replaced. */
        @SuppressWarnings("unchecked")
        private int unshare(final Game copy) throws ReflectiveOperationException {
            final Field f = Card.class.getDeclaredField("hiddenExtrinsicKeywords");
            f.setAccessible(true);
            int n = 0;
            for (final Card c : copy.getCardsInGame()) {
                final Table<Long, Long, List<String>> t = (Table<Long, Long, List<String>>) f.get(c);
                if (t.isEmpty()) {
                    continue;
                }
                for (final Table.Cell<Long, Long, List<String>> cell : new ArrayList<>(t.cellSet())) {
                    t.put(cell.getRowKey(), cell.getColumnKey(), new ArrayList<>(cell.getValue()));
                    n++;
                }
            }
            return n;
        }

        void error(final Throwable t) {
            rErrors++;
            if (rFirstError.isEmpty()) {
                final StackTraceElement[] st = t.getStackTrace();
                rFirstError = t + (st.length > 0 ? " at " + st[0] : "");
            }
        }

        void copyDiff(final Game main, final Game copy, final GameCopier copier) {
            try {
                final PairWalk w = new PairWalk(copier, seed, cFields, cUnpaired);
                w.run(main, copy);
                cPairs = w.pairs;
                cMainObjects = Shadow.of(main, true).objects();
                cCopyObjects = Shadow.of(copy, true).objects();
                for (final Player p : main.getPlayers()) {
                    @SuppressWarnings("rawtypes")
                    final Map<AiCardMemory.MemoryType, Set> snap = AiCardMemory.snapshotAll(p);
                    if (snap != null) {
                        for (@SuppressWarnings("rawtypes") final Set s : snap.values()) {
                            cAiMemory += s.size();
                        }
                    }
                }
                cDone = true;
            } catch (final Throwable t) {
                cError = String.valueOf(t);
            }
        }

        /** The fields this game adds to its result row, starting with a comma; empty when nothing is on. */
        String json() {
            final StringBuilder sb = new StringBuilder();
            if (NOOP) {
                sb.append(",\"undo\":{\"events\":").append(events)
                        .append(",\"moments\":").append(nMoments)
                        .append(",\"refused\":").append(nRefused)
                        .append(",\"unclean\":").append(nUnclean)
                        .append(",\"problems\":").append(nProblems)
                        .append(",\"diffMoments\":").append(nDiffMoments)
                        .append(",\"gameDiffMoments\":").append(nGameDiffMoments)
                        .append(",\"blindDiffMoments\":").append(nBlindDiffMoments)
                        .append(",\"rawDiffMoments\":").append(nRawDiffMoments)
                        .append(",\"rawGameDiffMoments\":").append(nRawGameDiffMoments)
                        .append(",\"rawProblems\":").append(nRawProblems)
                        .append(",\"textDiffMoments\":").append(nTextDiffMoments)
                        .append(",\"drawMoments\":").append(nDrawMoments)
                        .append(",\"draws\":").append(nDraws)
                        .append(",\"instrDrawMoments\":").append(nInstrDrawMoments)
                        .append(",\"errors\":").append(nErrors)
                        .append(",\"rawFields\":").append(pairs(nRawFields))
                        .append(",\"fields\":").append(pairs(nFields)).append('}');
            }
            if (REAL_EVERY > 0) {
                sb.append(",\"real\":{\"restoreStatics\":").append(RESTORE_STATICS)
                        .append(",\"playCopy\":").append(PLAY_COPY)
                        .append(",\"rollBack\":").append(ROLL_BACK)
                        .append(",\"copyStack\":").append(COPY_STACK)
                        .append(",\"playedOnly\":").append(rPlayedOnly)
                        .append(",\"events\":").append(events)
                        .append(",\"attempts\":").append(rAttempts)
                        .append(",\"copyCrash\":").append(rCopyCrash)
                        .append(",\"refused\":").append(rRefused)
                        .append(",\"measured\":").append(rMeasured)
                        .append(",\"unclean\":").append(rUnclean)
                        .append(",\"diffMoments\":").append(rDiffMoments)
                        .append(",\"gameDiffMoments\":").append(rGameDiffMoments)
                        .append(",\"blindDiffMoments\":").append(rBlindDiffMoments)
                        .append(",\"textDiffMoments\":").append(rTextDiffMoments)
                        .append(",\"drawSteps\":").append(rDrawSteps)
                        .append(",\"draws\":").append(rDraws)
                        .append(",\"restoreDraws\":").append(rRestoreDraws)
                        .append(",\"replayed\":").append(rReplayed)
                        .append(",\"replayMatch\":").append(rReplayMatch)
                        .append(",\"errors\":").append(rErrors)
                        .append(",\"firstError\":\"").append(esc(rFirstError)).append('"')
                        .append(",\"kinds\":").append(pairs(rKinds))
                        .append(",\"statics\":").append(counts(rStatics))
                        .append(",\"unshare\":").append(UNSHARE)
                        .append(",\"unshared\":").append(rUnshared)
                        .append(",\"mainDiff\":").append(MAIN_DIFF)
                        .append(",\"mainChecked\":").append(rMainChecked)
                        .append(",\"mainDiffSteps\":").append(rMainDiffSteps)
                        .append(",\"mainFields\":").append(pairs(rMainFields))
                        .append(",\"fields\":").append(pairs(rFields)).append('}');
            }
            if (MAIN_EVERY > 0) {
                sb.append(",\"main\":{\"every\":").append(MAIN_EVERY)
                        .append(",\"perturbed\":").append(MAIN_PERTURB)
                        .append(",\"events\":").append(events)
                        .append(",\"attempts\":").append(mAttempts)
                        .append(",\"markFailed\":").append(mMarkFailed)
                        .append(",\"measured\":").append(mMeasured)
                        .append(",\"unclean\":").append(mUnclean)
                        .append(",\"diffSteps\":").append(mDiffSteps)
                        .append(",\"gameDiffSteps\":").append(mGameDiffSteps)
                        .append(",\"viewDiffSteps\":").append(mViewDiffSteps)
                        .append(",\"textDiffSteps\":").append(mTextDiffSteps)
                        .append(",\"rngDiffSteps\":").append(mRngDiffSteps)
                        .append(",\"staticDiffSteps\":").append(mStaticDiffSteps)
                        .append(",\"loopDiffSteps\":").append(mLoopDiffSteps)
                        .append(",\"logDiffSteps\":").append(mLogDiffSteps)
                        .append(",\"drawSteps\":").append(mDrawSteps)
                        .append(",\"draws\":").append(mDraws)
                        .append(",\"replayed\":").append(mReplayed)
                        .append(",\"replayMatch\":").append(mReplayMatch)
                        .append(",\"endedInStep\":").append(mEndedInStep)
                        .append(",\"endedInReplay\":").append(mEndedInReplay)
                        .append(",\"errors\":").append(mErrors)
                        .append(",\"firstError\":\"").append(esc(mFirstError)).append('"')
                        .append(",\"markNs\":").append(mMarkNs)
                        .append(",\"undoNs\":").append(mUndoNs)
                        .append(",\"kinds\":").append(pairs(mKinds))
                        .append(",\"statics\":").append(counts(mStaticNames))
                        .append(",\"fields\":").append(pairs(mFields)).append('}');
            }
            if (COPYDIFF) {
                sb.append(",\"copydiff\":{\"done\":").append(cDone)
                        .append(",\"pairs\":").append(cPairs)
                        .append(",\"mainObjects\":").append(cMainObjects)
                        .append(",\"copyObjects\":").append(cCopyObjects)
                        .append(",\"aiMemory\":").append(cAiMemory)
                        .append(",\"error\":\"").append(esc(cError)).append('"')
                        .append(",\"unpaired\":").append(counts(cUnpaired))
                        .append(",\"fields\":").append(counts(cFields)).append('}');
            }
            return sb.toString();
        }
    }

    private static String esc(final String s) {
        return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", "")
                .replace("\t", " ");
    }

    private static String pairs(final Map<String, int[]> m) {
        final StringBuilder sb = new StringBuilder("{");
        for (final Map.Entry<String, int[]> e : m.entrySet()) {
            if (sb.length() > 1) {
                sb.append(',');
            }
            sb.append('"').append(esc(e.getKey())).append("\":[");
            for (int i = 0; i < e.getValue().length; i++) {
                sb.append(i == 0 ? "" : ",").append(e.getValue()[i]);
            }
            sb.append(']');
        }
        return sb.append('}').toString();
    }

    private static String counts(final Map<String, Integer> m) {
        final StringBuilder sb = new StringBuilder("{");
        for (final Map.Entry<String, Integer> e : m.entrySet()) {
            if (sb.length() > 1) {
                sb.append(',');
            }
            sb.append('"').append(esc(e.getKey())).append("\":").append(e.getValue());
        }
        return sb.append('}').toString();
    }

    // ------------------------------------------------------------------
    // The rollback of a played step, in a copy: stage 1 marks, stage 2 rolls back and compares, stage 3 reads
    // the same step played again.
    // ------------------------------------------------------------------
    static final class RealProbe {
        private final PerGame owner;
        private final Game copy;
        private final int idx;
        /** How many priority asks the measured step spans: one, two or three, by turns. */
        private final int span;
        int stage;
        boolean done;
        boolean undone;
        UndoManager.Mark mark;
        private final Set<String> seen = new TreeSet<>();
        private byte[] rng1;
        @SuppressWarnings("rawtypes")
        private final Map<Player, Map<AiCardMemory.MemoryType, Set>> aiMemory = new HashMap<>();
        private long[] statics1;
        private Object[] staticsAtMark;
        private List<String> text1;
        private Shadow shadow1;
        private long draws1;
        private long markNs;
        private int turn1;
        private String phase1;
        private int stack1;
        private List<String> played;
        private String kind = "";
        private String rowHead;
        private String rowTail = "";
        private String replay = "";

        RealProbe(final PerGame owner, final Game copy, final int idx, final int span) {
            this.owner = owner;
            this.copy = copy;
            this.idx = idx;
            this.span = span;
        }

        @Subscribe
        public void onAny(final GameEvent ev) {
            if (!done) {
                seen.add(ev.getClass().getSimpleName());
            }
        }

        @Subscribe
        public void onPriority(final GameEventPlayerPriority ev) {
            if (done) {
                return;
            }
            try {
                stage++;
                if (stage == 1) {
                    mark();
                } else if (stage == 1 + span && !ROLL_BACK) {
                    owner.rPlayedOnly++;
                    finish();
                } else if (stage == 1 + span) {
                    undo(true, "");
                } else if (stage == 1 + 2 * span) {
                    replayed();
                    finish();
                }
            } catch (final Throwable t) {
                owner.error(t);
                finish();
            }
        }

        private void mark() {
            final PhaseHandler ph = copy.getPhaseHandler();
            rng1 = ForkFidelityCheck.snapshotRng();
            for (final Player p : copy.getPlayers()) {
                aiMemory.put(p, AiCardMemory.snapshotAll(p));
            }
            statics1 = staticProbe();
            staticsAtMark = RESTORE_STATICS ? staticSave() : null;
            text1 = text(copy);
            shadow1 = Shadow.of(copy, true);
            turn1 = ph.getTurn();
            phase1 = ph.getPhase() == null ? "" : ph.getPhase().name();
            stack1 = copy.getStack().size();
            draws1 = MyRandom.callCount();
            if (!ROLL_BACK) {
                return;
            }
            final long n0 = System.nanoTime();
            mark = copy.getUndoManager().markForRollback(copy);
            markNs = System.nanoTime() - n0;
            seen.clear();
            if (mark == null) {
                owner.rRefused++;
                finish();
            }
        }

        void undo(final boolean replay, final String suffix) {
            undone = true;
            kind = span + ":" + classify(seen) + suffix;
            final long stepDraws = MyRandom.callCount() - draws1;
            played = ForkFidelityCheck.digest(copy, true);
            final long[] statics2 = staticProbe();
            for (int i = 0; i < statics1.length; i++) {
                if (statics1[i] != statics2[i]) {
                    final Field f = STATIC_FIELDS.get(i);
                    owner.rStatics.merge(f.getDeclaringClass().getSimpleName() + "." + f.getName(), 1, Integer::sum);
                }
            }
            final long before = MyRandom.callCount();
            final long n0 = System.nanoTime();
            final boolean clean = copy.getUndoManager().rollbackTo(copy, mark);
            final long restoreNs = System.nanoTime() - n0;
            final long restoreDraws = MyRandom.callCount() - before;
            final Shadow after = Shadow.of(copy, true);
            final List<String> textAfter = text(copy);
            final Map<String, Integer> diff = shadow1.diff(after);
            final boolean textDiff = !text1.equals(textAfter);
            final int outside = outsideViews(diff);
            owner.rMeasured++;
            final int[] k = owner.rKinds.computeIfAbsent(kind, x -> new int[5]);
            k[0]++;
            if (!clean) {
                owner.rUnclean++;
            }
            if (!diff.isEmpty()) {
                owner.rDiffMoments++;
                merge(owner.rFields, diff);
            }
            final int blindDiffs = beyondWalk(diff);
            if (outside > 0) {
                owner.rGameDiffMoments++;
                k[1]++;
            }
            if (blindDiffs > 0) {
                owner.rBlindDiffMoments++;
                k[4]++;
            }
            if (textDiff) {
                owner.rTextDiffMoments++;
            }
            if (stepDraws != 0) {
                owner.rDrawSteps++;
                owner.rDraws += stepDraws;
            }
            owner.rRestoreDraws += restoreDraws;
            rowHead = "real," + owner.seed + "," + idx + "," + turn1 + "," + phase1 + "," + stack1 + ","
                    + mark.memento().objectCount() + "," + markNs + "," + restoreNs + ",,," + stepDraws + ","
                    + diff.size() + "," + outside + "," + blindDiffs + ",," + (textDiff ? 1 : 0) + ","
                    + (clean ? 1 : 0) + "," + kind;
            rowTail = names(diff);
            shadow1 = null;
            if (replay) {
                for (final Map.Entry<Player, Map<AiCardMemory.MemoryType, Set>> e : aiMemory.entrySet()) {
                    AiCardMemory.restoreAll(e.getKey(), e.getValue());
                }
                MyRandom.setRandom(ForkFidelityCheck.restoreRng(rng1));
                if (staticsAtMark != null) {
                    staticRestore(staticsAtMark);
                }
                seen.clear();
            }
        }

        void replayed() {
            final boolean same = played.equals(ForkFidelityCheck.digest(copy, true));
            owner.rReplayed++;
            final int[] k = owner.rKinds.computeIfAbsent(kind, x -> new int[5]);
            k[2]++;
            if (same) {
                owner.rReplayMatch++;
                k[3]++;
            }
            replay = same ? "1" : "0";
        }

        void finish() {
            if (done) {
                return;
            }
            done = true;
            if (rowHead != null && moments != null) {
                moments.println(rowHead + "," + replay + "," + rowTail);
            }
            copy.setGameOver(GameEndReason.Draw);
        }

        private static String classify(final Set<String> seen) {
            final List<String> k = new ArrayList<>();
            if (seen.contains("GameEventLandPlayed")) {
                k.add("land");
            }
            if (seen.contains("GameEventSpellAbilityCast")) {
                k.add("cast");
            }
            if (seen.contains("GameEventSpellResolved")) {
                k.add("resolve");
            }
            if (seen.contains("GameEventAttackersDeclared")) {
                k.add("attack");
            }
            if (seen.contains("GameEventBlockersDeclared")) {
                k.add("block");
            }
            if (seen.contains("GameEventTurnBegan")) {
                k.add("turn");
            } else if (seen.contains("GameEventTurnPhase")) {
                k.add("phase");
            }
            return k.isEmpty() ? "other" : String.join("+", k);
        }
    }

    // ------------------------------------------------------------------
    // The copy against the mainline, walked in parallel.
    // ------------------------------------------------------------------
    private static final class PairWalk {
        private final GameCopier copier;
        private final long seed;
        private final Map<String, Integer> out;
        private final Map<String, Integer> unpaired;
        private final IdentityHashMap<Object, Object> canon = new IdentityHashMap<>();
        private final IdentityHashMap<Object, Object> canonBack = new IdentityHashMap<>();
        /** Pairs of cards that are not the copier's own pair, compared after everything else. */
        private final ArrayDeque<Object[]> deferred = new ArrayDeque<>();
        /** Set while a deferred pair, and what only such a pair reaches, is compared. */
        private boolean detached;
        private final IdentityHashMap<Object, Object> paired = new IdentityHashMap<>();
        private final IdentityHashMap<Object, Object> pairedBack = new IdentityHashMap<>();
        private final ArrayDeque<Object[]> work = new ArrayDeque<>();
        int pairs;

        PairWalk(final GameCopier copier, final long seed, final Map<String, Integer> out,
                final Map<String, Integer> unpaired) {
            this.copier = copier;
            this.seed = seed;
            this.out = out;
            this.unpaired = unpaired;
        }

        void run(final Game main, final Game copy) {
            // what the copier's own maps pair: every card and player of the copy with the object it was made from
            final List<GameObject> theirs = new ArrayList<>();
            for (final Card c : copy.getCardsInGame()) {
                theirs.add(c);
            }
            for (final Card c : copy.getStackZone().getCards()) {
                theirs.add(c);
            }
            theirs.addAll(copy.getPlayers());
            for (final GameObject b : theirs) {
                final GameObject a = copier.reverseFind(b);
                if (a != null) {
                    canon.put(a, b);
                    canonBack.put(b, a);
                }
            }
            work.add(new Object[] { main, copy, "Game" });
            drain();
            // then the cards that are in no zone: last-known-information copies and earlier objects of a card
            detached = true;
            while (!deferred.isEmpty()) {
                final Object[] w = deferred.poll();
                try {
                    pair(w[0], w[1], (String) w[2]);
                } catch (final RuntimeException e) {
                    unpaired.merge(w[2] + " :unreadable " + e.getClass().getSimpleName(), 1, Integer::sum);
                }
                drain();
            }
        }

        private void drain() {
            while (!work.isEmpty()) {
                final Object[] w = work.poll();
                visit(w[0], w[1], (String) w[2]);
            }
        }

        private void diff(final String label, final String kind, final Object a, final Object b) {
            final String name = label + " :" + kind + (detached ? " [detached]" : "");
            out.merge(name, 1, Integer::sum);
            if (!SAMPLES.containsKey(name)) {
                SAMPLES.put(name, "seed=" + seed + " main=" + brief(a) + " copy=" + brief(b));
            }
        }

        private static String brief(final Object o) {
            if (o == null) {
                return "null";
            }
            String s;
            try {
                if (o instanceof Collection) {
                    s = o.getClass().getSimpleName() + "(n=" + ((Collection<?>) o).size() + ")";
                } else if (o instanceof Map) {
                    s = o.getClass().getSimpleName() + "(n=" + ((Map<?, ?>) o).size() + ")";
                } else if (isValue(o) || isMutableLeaf(o)) {
                    s = o.toString();
                } else {
                    final String k = keyOf(o);
                    s = o.getClass().getSimpleName() + (k == null ? "" : "[" + k + "]");
                }
            } catch (final RuntimeException e) {
                s = o.getClass().getSimpleName();
            }
            s = s.replace('\n', ' ').replace('\t', ' ');
            return s.length() > 90 ? s.substring(0, 90) + "..." : s;
        }

        private void visit(final Object a, final Object b, final String label) {
            if (a == null && b == null) {
                return;
            }
            if (a == null || b == null) {
                diff(label, a == null ? "null in main" : "null in copy", a, b);
                return;
            }
            final Class<?> ca = a.getClass();
            if (ca != b.getClass()) {
                diff(label, "class", a.getClass().getSimpleName(), b.getClass().getSimpleName());
                return;
            }
            if (a == b && kindOf(ca) != Kind.OBJECT) {
                if (kindOf(ca) != Kind.LEAF) {
                    diff(label + "<" + ca.getSimpleName() + ">", "alias", a, b); // one container in both games
                }
                return;
            }
            try {
                if (ca.isArray()) {
                    arrays(a, b, label);
                } else if (a instanceof Multiset) {
                    multisets((Multiset<?>) a, (Multiset<?>) b, label);
                } else if (a instanceof Map) {
                    maps((Map<?, ?>) a, (Map<?, ?>) b, label);
                } else if (a instanceof Multimap) {
                    maps(((Multimap<?, ?>) a).asMap(), ((Multimap<?, ?>) b).asMap(), label);
                } else if (a instanceof Table) {
                    maps(((Table<?, ?, ?>) a).rowMap(), ((Table<?, ?, ?>) b).rowMap(), label);
                } else if (a instanceof Collection) {
                    collections((Collection<?>) a, (Collection<?>) b, label);
                } else if (kindOf(ca) == Kind.OBJECT) {
                    objects(a, b, label);
                } else if (supplierValueField(ca) != null) {
                    work.add(new Object[] { supplied(a), supplied(b), label + "()" });
                } else {
                    leaves(a, b, label);
                }
            } catch (final RuntimeException e) {
                unpaired.merge(label + " :unreadable " + e.getClass().getSimpleName(), 1, Integer::sum);
            }
        }

        private void objects(final Object a, final Object b, final String label) {
            if (a == b) {
                // one object in both games; the stateless effect singletons are named once, not by class
                diff(label + "<" + (a instanceof SpellAbilityEffect ? "SpellAbilityEffect"
                        : a.getClass().getSimpleName()) + ">", "alias", a, b);
                return;
            }
            if ((a instanceof Card || a instanceof Player) && canon.get(a) != b) {
                // Not the pair the copier made of two objects that are in their games. An object in its game on one
                // side only is named where it is referred to; two objects in neither game (last-known-information
                // copies on both sides) are not a difference by themselves. Either way their fields are compared
                // after everything else, so that no such pair claims an object a pair in the games shares.
                final boolean inMain = canon.containsKey(a);
                final boolean inCopy = canonBack.containsKey(b);
                if (inMain || inCopy) {
                    diff(label, inMain && inCopy ? "another object" : inMain ? "detached in copy" : "detached in main",
                            a, b);
                }
                if (!detached) {
                    deferred.add(new Object[] { a, b, label });
                    return;
                }
            }
            pair(a, b, label);
        }

        private void pair(final Object a, final Object b, final String label) {
            final Object prev = paired.get(a);
            if (prev != null) {
                if (prev != b) {
                    diff(label, "identity", a, b);
                }
                return;
            }
            final Object back = pairedBack.get(b);
            if (back != null && back != a) {
                diff(label, "identity", a, b);
                return;
            }
            paired.put(a, b);
            pairedBack.put(b, a);
            pairs++;
            final Info info = infoOf(a.getClass());
            for (int i = 0; i < info.prims.length; i++) {
                final long x = readPrim(info.prims[i], a);
                final long y = readPrim(info.prims[i], b);
                if (x != y) {
                    diff(info.primNames[i], "value", x, y);
                }
            }
            for (int i = 0; i < info.refs.length; i++) {
                final Object x;
                final Object y;
                try {
                    x = info.refs[i].get(a);
                    y = info.refs[i].get(b);
                } catch (final IllegalAccessException e) {
                    continue;
                }
                if (x != null || y != null) {
                    if (x != null && y != null && x == y && kindOf(x.getClass()) == Kind.LEAF
                            && !isValue(x) && !(x instanceof Collection) && !(x instanceof Map)) {
                        tallyOpaque(info.refs[i], x); // the one object in both games, not looked into
                        continue;
                    }
                    work.add(new Object[] { x, y, info.refNames[i] });
                }
            }
        }

        private void leaves(final Object a, final Object b, final String label) {
            if (a == b) {
                return;
            }
            if (isValue(a)) {
                if (!a.equals(b)) {
                    diff(label, "value", a, b);
                }
                return;
            }
            if (isMutableLeaf(a)) {
                if (!a.toString().equals(b.toString())) {
                    diff(label, "value", a, b);
                }
                return;
            }
            boolean ownEquals = false;
            try {
                ownEquals = a.getClass().getMethod("equals", Object.class).getDeclaringClass() != Object.class;
            } catch (final NoSuchMethodException e) {
                // cannot happen
            }
            if (ownEquals) {
                if (!a.equals(b)) {
                    diff(label, "value", a, b);
                }
                return;
            }
            unpaired.merge(label + " :opaque " + a.getClass().getName(), 1, Integer::sum);
        }

        private void arrays(final Object a, final Object b, final String label) {
            if (a.getClass().getComponentType().isPrimitive()) {
                if (!primEquals(a, b)) {
                    diff(label, "value", "array", "array");
                }
                return;
            }
            final Object[] x = (Object[]) a;
            final Object[] y = (Object[]) b;
            if (x.length != y.length) {
                diff(label, "size", x.length, y.length);
                return;
            }
            for (int i = 0; i < x.length; i++) {
                work.add(new Object[] { x[i], y[i], label + "[]" });
            }
        }

        private void multisets(final Multiset<?> a, final Multiset<?> b, final String label) {
            final Map<String, Integer> x = new TreeMap<>();
            final Map<String, Integer> y = new TreeMap<>();
            for (final Multiset.Entry<?> e : a.entrySet()) {
                x.merge(String.valueOf(keyOf(e.getElement())), e.getCount(), Integer::sum);
            }
            for (final Multiset.Entry<?> e : b.entrySet()) {
                y.merge(String.valueOf(keyOf(e.getElement())), e.getCount(), Integer::sum);
            }
            if (!x.equals(y)) {
                diff(label, "keys", x, y);
            }
        }

        private static boolean ordered(final Object c) {
            return c instanceof List || c instanceof SortedSet || c instanceof LinkedHashSet || c instanceof Deque
                    || c instanceof SortedMap || c instanceof LinkedHashMap;
        }

        /** The stable keys of a list of objects, or null when one has no key or two share one. */
        private static String[] keys(final Object[] items) {
            final String[] k = new String[items.length];
            final Set<String> seen = new HashSet<>();
            for (int i = 0; i < items.length; i++) {
                k[i] = keyOf(items[i]);
                if (k[i] == null || !seen.add(k[i])) {
                    return null;
                }
            }
            return k;
        }

        private void collections(final Collection<?> a, final Collection<?> b, final String label) {
            final Object[] x = a.toArray();
            final Object[] y = b.toArray();
            final String[] kx = keys(x);
            final String[] ky = keys(y);
            if (kx != null && ky != null) {
                final Map<String, Object> byKey = new HashMap<>();
                for (int i = 0; i < y.length; i++) {
                    byKey.put(ky[i], y[i]);
                }
                if (!new HashSet<>(Arrays.asList(kx)).equals(byKey.keySet())) {
                    diff(label, "keys", onlyIn(kx, ky), onlyIn(ky, kx));
                } else if (!Arrays.equals(kx, ky)) {
                    diff(label, ordered(a) ? "order" : "iteration order", a, b);
                }
                for (int i = 0; i < x.length; i++) {
                    if (byKey.containsKey(kx[i])) {
                        work.add(new Object[] { x[i], byKey.get(kx[i]), label + "[]" });
                    }
                }
                return;
            }
            if (x.length != y.length) {
                diff(label, "size", x.length, y.length);
                return;
            }
            if (!ordered(a) && x.length > 1) {
                unpaired.merge(label + " :unordered without keys", 1, Integer::sum);
                return;
            }
            for (int i = 0; i < x.length; i++) {
                work.add(new Object[] { x[i], y[i], label + "[]" });
            }
        }

        private static String onlyIn(final String[] x, final String[] y) {
            final Set<String> s = new TreeSet<>(Arrays.asList(x));
            s.removeAll(Arrays.asList(y));
            final StringBuilder sb = new StringBuilder("n=" + x.length + " only here:");
            int n = 0;
            for (final String k : s) {
                if (n++ == 3) {
                    sb.append(" ...");
                    break;
                }
                sb.append(' ').append(k);
            }
            return sb.toString();
        }

        private void maps(final Map<?, ?> a, final Map<?, ?> b, final String label) {
            final Object[] x = a.keySet().toArray();
            final Object[] y = b.keySet().toArray();
            final String[] kx = keys(x);
            final String[] ky = keys(y);
            if (kx != null && ky != null) {
                final Map<String, Object> byKey = new HashMap<>();
                for (int i = 0; i < y.length; i++) {
                    byKey.put(ky[i], y[i]);
                }
                if (!new HashSet<>(Arrays.asList(kx)).equals(byKey.keySet())) {
                    diff(label, "keys", onlyIn(kx, ky), onlyIn(ky, kx));
                } else if (!Arrays.equals(kx, ky)) {
                    diff(label, ordered(a) ? "order" : "iteration order", a, b);
                }
                for (int i = 0; i < x.length; i++) {
                    if (byKey.containsKey(kx[i])) {
                        final Object other = byKey.get(kx[i]);
                        work.add(new Object[] { x[i], other, label + "{key}" });
                        work.add(new Object[] { a.get(x[i]), b.get(other), label + "{}" });
                    }
                }
                return;
            }
            if (x.length != y.length) {
                diff(label, "size", x.length, y.length);
                return;
            }
            if (!ordered(a) && x.length > 1) {
                unpaired.merge(label + " :unordered without keys", 1, Integer::sum);
                return;
            }
            for (int i = 0; i < x.length; i++) {
                work.add(new Object[] { x[i], y[i], label + "{key}" });
                work.add(new Object[] { a.get(x[i]), b.get(y[i]), label + "{}" });
            }
        }
    }

    /** A description of an object that is the same in the mainline and in a copy, or null when there is none. */
    private static String keyOf(final Object o) {
        if (o == null) {
            return "null";
        }
        if (o instanceof Enum) {
            return "E:" + ((Enum<?>) o).name();
        }
        if (isValue(o)) {
            return "V:" + o;
        }
        if (o instanceof Card) {
            return "C:" + ((Card) o).getId();
        }
        if (o instanceof GameEntity) {
            return o.getClass().getSimpleName() + ":" + ((GameEntity) o).getId();
        }
        if (o instanceof CardTraitBase) {
            final CardTraitBase t = (CardTraitBase) o;
            final Card host = t.getHostCard();
            final Map<String, String> params = t.getMapParams();
            return o.getClass().getSimpleName() + ":" + (host == null ? "-" : String.valueOf(host.getId())) + ":"
                    + (params == null ? 0 : params.hashCode());
        }
        if (o instanceof Zone) {
            final Zone z = (Zone) o;
            return "Z:" + z.getZoneType() + ":" + (z.getPlayer() == null ? "-" : String.valueOf(z.getPlayer().getId()));
        }
        if (o instanceof CounterType) {
            return "CT:" + ((CounterType) o).getName();
        }
        if (o instanceof TrackableObject) {
            return "T:" + o.getClass().getSimpleName() + ":" + ((TrackableObject) o).getId();
        }
        if (o instanceof Triple) {
            final Triple<?, ?, ?> t = (Triple<?, ?, ?>) o;
            final String l = keyOf(t.getLeft());
            final String m = keyOf(t.getMiddle());
            final String r = keyOf(t.getRight());
            return l == null || m == null || r == null ? null : "(" + l + "," + m + "," + r + ")";
        }
        if (o instanceof Pair) {
            final Pair<?, ?> t = (Pair<?, ?>) o;
            final String l = keyOf(t.getLeft());
            final String r = keyOf(t.getRight());
            return l == null || r == null ? null : "(" + l + "," + r + ")";
        }
        return null;
    }
}
