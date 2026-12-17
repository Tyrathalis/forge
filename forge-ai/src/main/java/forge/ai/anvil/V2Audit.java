package forge.ai.anvil;

import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;


import com.google.common.collect.Multimap;
import com.google.common.collect.Table;

import forge.game.Game;
import forge.trackable.TrackableObject;
import forge.util.MyRandom;

/**
 * A diagnostic, off unless -Danvil.v2.audit is set: what a piece of code that is meant to leave a game as it
 * found it (the option listing's payability test) leaves behind. The reflective snapshot is the undo
 * measurement's (ForkUndoMeasure on the branch undo-measure), widened to the AI's own objects: it walks from the
 * Game through every object of forge.game, forge.trackable and forge.ai, the players' controllers included.
 */
final class V2Audit {
    static final String MODE = System.getProperty("anvil.v2.audit", "");
    static final boolean ON = !MODE.isEmpty();
    /** The one game audited, by its index in the run; every game when it is not given. */
    private static final int GAME = Integer.getInteger("anvil.v2.audit.game", -1);

    static boolean on() {
        return ON && (GAME < 0 || GAME == V2Frame.gameIndex());
    }
    private static final Map<Field, Map<Class<?>, int[]>> OPAQUE = new IdentityHashMap<>();
    private static final Map<Field, Map<Class<?>, int[]>> BEYOND = new IdentityHashMap<>();
    private static final Map<String, String> SAMPLES = new TreeMap<>();

    private V2Audit() {
    }

    /** Runs the body and counts, by name, what differs in the game after it; the body's value is returned. */
    static synchronized <T> T around(final Game g, final String what, final String sample,
            final java.util.function.Supplier<T> body) {
        final Shadow before = Shadow.of(g, false);
        final long[] s0 = staticProbe();
        final long calls = MyRandom.callCount();
        final T out = body.get();
        final Shadow after = Shadow.of(g, false);
        final long[] s1 = staticProbe();
        final Map<String, Integer> diff = before.diff(after);
        for (int i = 0; i < Math.min(s0.length, s1.length); i++) {
            if (s0[i] != s1[i]) {
                add(diff, "static " + fieldName(STATIC_FIELDS.get(i)));
            }
        }
        if (MyRandom.callCount() != calls) {
            add(diff, "random draws");
        }
        V2Frame.count(g, "audit:" + what + ":calls");
        if (!diff.isEmpty()) {
            V2Frame.count(g, "audit:" + what + ":changed");
        }
        for (final Map.Entry<String, Integer> e : diff.entrySet()) {
            final String name = "audit:" + what + ":" + e.getKey();
            V2Frame.count(g, name);
            final String seen = SAMPLES.merge(name, "x", (x, y) -> x + y);
            if (seen.length() <= 4 && !name.contains("replacementCacheRules")) {
                System.err.println("V2Audit " + V2Frame.gameIndex() + " t" + g.getPhaseHandler().getTurn() + " "
                        + g.getPhaseHandler().getPhase() + " | " + name + " x" + e.getValue() + " | " + sample);
            }
        }
        return out;
    }

    private enum Kind { LEAF, OBJECT, ARRAY, COLLECTION, MAP, MULTIMAP, TABLE }

    private static final String[] WALK = { "forge.game.", "forge.trackable.", "forge.card.CardType", "forge.ai." };
    private static final String[] SKIP = { "forge.game.undo.", "forge.game.event.", "forge.game.Match",
            "forge.game.GameRules", "forge.game.GameLog", "forge.ai.anvil.", "forge.ai.simulation.",
            "forge.game.player.RegisteredPlayer" };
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
}
