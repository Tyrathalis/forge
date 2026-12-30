package forge.game.undo;

import com.google.common.collect.Multimap;
import com.google.common.collect.Multiset;
import com.google.common.collect.Table;

import java.lang.reflect.Array;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * A saved state of the game for an undo that is taken at every action (Anvil, O-216). It saves what a full
 * {@link GameMemento} of the same roots saves, by the same rules, and restores it the same way: the rules for what is
 * walked, stored and put back are GameMemento's own. What differs is where it is kept.
 *
 * A late game is 240,000 reachable objects, and seven in ten of them are containers that are empty and stay so. A
 * capture and a restore look at every one, so their cost is the memory they touch. A memento keeps a snapshot, a node
 * and three arrays for each object. A mark is a few long arrays, filled and read from front to back, so that the
 * objects themselves are nearly all that is fetched. Each capture also follows the one before it: a value that
 * still stands where the last capture met it leads where it led then, with no look at its class and none in the table of
 * known objects.
 *
 * Game thread only. {@link Recorder} keeps the arrays of a released mark for a later one.
 */
public final class GameMark {
    /** How objects of one class are walked. */
    private static final class Spec {
        final GameMemento.Kind kind;
        final GameMemento.ClassInfo ci;     // of an object walked by its fields
        final boolean prims;                // an array of primitives
        final int table;                    // where the size of the hash table is, one of the constants below
        Spec(Class<?> c) {
            kind = GameMemento.kindOf(c);
            ci = kind == GameMemento.Kind.OBJECT ? GameMemento.infoOf(c) : null;
            prims = c.isArray() && c.getComponentType().isPrimitive();
            table = kind != GameMemento.Kind.MAP && kind != GameMemento.Kind.COLLECTION ? NO_TABLE
                    : c == HashMap.class ? MAP_TABLE : c == HashSet.class ? SET_TABLE
                    : GameMemento.mayHaveTable(c) ? ASK : NO_TABLE;
        }
    }

    private static final int NO_TABLE = 0, MAP_TABLE = 1, SET_TABLE = 2, ASK = 3;
    private static final Map<Class<?>, Spec> SPECS = new ConcurrentHashMap<>();

    private static Spec specOf(Class<?> c) {
        Spec s = SPECS.get(c);
        if (s == null) { s = new Spec(c); SPECS.put(c, s); }
        return s;
    }

    /** False where fields cannot be reached by offset: the caller then uses a {@link GameMemento}. */
    public static final boolean ON = FieldAccess.ON;

    // The objects in the order the walk met them. The values of object i are vals[from[i] .. from[i + 1]]: every
    // reference field that may hold more than a leaf and every one that is stored, or a container's items; its stored
    // primitives are prims[pfrom[i] .. pfrom[i + 1]].
    private int n;
    private Object[] objs = new Object[1024];
    private Spec[] specs = new Spec[1024];
    private int[] from = new int[1025], pfrom = new int[1025];
    private Object[] vals = new Object[4096];
    private int[] kids = new int[4096];     // the recorder's number of each value that is walked, or -1
    private long[] prims = new long[2048];
    private int filled;                     // the used part of vals
    private Recorder owner;                 // null once released

    public final List<String> problems = new ArrayList<>();
    /** As {@link GameMemento#inexact}. */
    public final List<String> inexact = new ArrayList<>();

    private GameMark() { }

    public int objectCount() { return n; }

    /** Room for an object more, its index `i`. */
    private void more(int i) {
        objs = Arrays.copyOf(objs, i * 2);
        specs = Arrays.copyOf(specs, i * 2);
        from = Arrays.copyOf(from, i * 2 + 1);
        pfrom = Arrays.copyOf(pfrom, i * 2 + 1);
    }

    private void grow(int need) {
        final int to = Math.max(need, vals.length * 2);
        vals = Arrays.copyOf(vals, to);
        kids = Arrays.copyOf(kids, to);
    }

    /** Gives the arrays back for a later mark. A released mark restores nothing. */
    public void release() {
        final Recorder r = owner;
        owner = null;
        if (r != null && r.last != this) { r.spare = this; }    // the last one is still what the next capture follows
    }

    /** As {@link GameMemento#restore}: false, having touched nothing, when the mark was released. */
    public boolean restore() {
        if (owner == null) {
            problems.add("the mark was released");
            return false;
        }
        // Fields first (so hash codes are right again), then container contents.
        for (int i = 0; i < n; i++) {
            final GameMemento.ClassInfo ci = specs[i].ci;
            if (ci != null) { restoreFields(objs[i], ci, from[i], pfrom[i]); }
        }
        GameMemento putter = null;
        for (int i = 0; i < n; i++) {
            final Spec s = specs[i];
            if (s.ci != null || isAsSaved(objs[i], s, from[i], from[i + 1])) { continue; }
            if (putter == null) { putter = GameMemento.empty(); }
            putter.restoreContainer(objs[i], snap(i));
        }
        if (putter != null) {
            problems.addAll(putter.problems);
            inexact.addAll(putter.inexact);
        }
        return true;
    }

    private void restoreFields(Object o, GameMemento.ClassInfo ci, int v, int p) {
        for (final GameMemento.Slot f : ci.slots) {
            if (f.width == 0) {
                if (f.stored) {
                    final Object was = vals[v];
                    if (FieldAccess.get(o, f.at) != was) { FieldAccess.put(o, f.at, was); }
                }
                v++;
            } else {
                final long was = prims[p++];
                if (FieldAccess.getBits(o, f.at, f.width) != was) { FieldAccess.putBits(o, f.at, f.width, was); }
            }
        }
    }

    /** Whether a container is empty now and was so when it was saved, with a table of the same size. It is all that
     *  most need; another is left to the memento, which looks for itself whether it changed. */
    private boolean isAsSaved(Object o, Spec s, int a, int b) {
        if (b - a > 1 || s.kind == GameMemento.Kind.ARRAY) { return false; }
        final Object size = a == b ? null : vals[a];
        if (a != b && !GameMemento.isTableSize(size)) { return false; }     // it held one thing
        if (!isEmpty(o, s.kind) || tableSize(o, s.table) != size) { return false; }
        // As the memento does: a clear also takes the multimap's key table out of the mode that many keys of like
        // hash put it in, which an emptied one keeps.
        if (s.kind == GameMemento.Kind.MULTIMAP) { ((Multimap<?, ?>) o).clear(); }
        return true;
    }

    private GameMemento.Snap snap(int i) {
        return specs[i].prims ? new GameMemento.PrimArrSnap(vals[from[i]])
                : new GameMemento.SeqSnap(Arrays.copyOfRange(vals, from[i], from[i + 1]));
    }

    private static boolean isEmpty(Object o, GameMemento.Kind k) {
        switch (k) {
            case MAP: return ((Map<?, ?>) o).isEmpty();
            case MULTIMAP: return ((Multimap<?, ?>) o).isEmpty();
            case TABLE: return ((Table<?, ?, ?>) o).isEmpty();
            case COLLECTION: case MULTISET: return ((Collection<?>) o).isEmpty();
            default: return false;
        }
    }

    /** GameMemento.tableSize, with a short way to the two classes nearly all of them are. */
    private static Object tableSize(Object o, int table) {
        switch (table) {
            case NO_TABLE: return null;
            case MAP_TABLE: return GameMemento.tableSizeOfMap(o);
            case SET_TABLE: return GameMemento.tableSizeOfSet(o);
            default: return GameMemento.tableSize(o);
        }
    }

    /**
     * What a memento of the same moment says otherwise, for a test and for a check in play (registry O-216): the
     * objects in their order, and what is stored of each.
     */
    public List<String> unlike(GameMemento m) {
        final List<String> out = new ArrayList<>();
        if (m.targets.length != n) { out.add("holds " + n + " objects and the memento " + m.targets.length); }
        for (int i = 0; i < Math.min(n, m.targets.length) && out.size() < 20; i++) {
            if (objs[i] != m.targets[i]) {
                out.add("object " + i + " is a " + objs[i].getClass() + " and the memento's a " + m.targets[i].getClass());
                return out;
            }
            final GameMemento.Snap s = m.snaps[i];
            boolean same;
            if (s instanceof GameMemento.ObjSnap w) {
                same = true;
                int v = from[i], p = pfrom[i], r = 0, q = 0;
                for (final GameMemento.Slot f : specs[i].ci.slots) {
                    if (f.width == 0) {
                        same &= !f.stored || vals[v] == w.refs[r++];
                        v++;
                    } else {
                        same &= prims[p++] == GameMemento.sameBits(f, w.prims[q++]);
                    }
                }
                same &= r == w.refs.length && q == w.prims.length && v == from[i + 1] && p == pfrom[i + 1];
            } else if (s instanceof GameMemento.SeqSnap w) {
                same = !specs[i].prims && w.items.length == from[i + 1] - from[i];
                for (int k = 0; same && k < w.items.length; k++) { same = w.items[k] == vals[from[i] + k]; }
            } else {
                same = specs[i].prims && GameMemento.samePrimArray(((GameMemento.PrimArrSnap) s).copy, vals[from[i]]);
            }
            if (!same) { out.add("a " + objs[i].getClass().getName() + " is saved otherwise"); }
        }
        return out;
    }

    /** Takes marks of one game, each following the one before it. */
    public static final class Recorder {
        // Every object met, under a number of its own, in an open table. An object no longer in the game stays until
        // the table is swept.
        private Object[] known = new Object[1 << 12];
        private int[] hash = new int[1 << 12];
        private int[] slots = new int[1 << 13];         // number + 1 by hash; 0 is free
        private int[] seen = new int[1 << 12];          // the capture that last met the object
        private int[] place = new int[1 << 12];         // and where in it
        private int count;
        int sweepOver = 4096;                           // the dead objects a sweep waits for; a test sets it low
        private int gen;
        private GameMark last, spare;
        private GameMark prior;         // the capture before the one in progress

        /** Marks the graph below `root`. The mark is whole in itself, and stands until it is released. */
        public GameMark capture(Object root) {
            GameMark m = spare;
            spare = null;
            if (m == null) { m = new GameMark(); }
            final GameMark before = last;
            last = null;                // a capture that throws is followed by one that starts anew
            try {
                walk(m, before, root);
                if (count > 2 * m.n + sweepOver) { sweep(m); }
            } catch (final RuntimeException | Error e) {
                known = new Object[1 << 12];
                hash = new int[1 << 12];
                slots = new int[1 << 13];
                seen = new int[1 << 12];
                place = new int[1 << 12];
                count = 0;
                throw e;
            }
            m.owner = this;
            m.problems.clear();
            m.inexact.clear();
            last = m;
            if (before != null && before.owner == null) { spare = before; }
            return m;
        }

        private void walk(GameMark m, GameMark before, Object root) {
            final int had = m.n;
            m.n = 0;
            gen++;
            prior = before;
            int vn = 0, pn = 0;
            final Spec first = specOf(root.getClass());
            if (first.kind != GameMemento.Kind.LEAF) { visit(m, numberOf(root), root, first); }
            for (int i = 0; i < m.n; i++) {
                final Object o = m.objs[i];
                final Spec s = m.specs[i];
                // the same object in the last capture: `from` holds its place there until its own is known
                final int was = m.from[i];
                int at = was < 0 ? 0 : before.from[was];
                final int end = was < 0 ? 0 : before.from[was + 1];
                m.from[i] = vn;
                m.pfrom[i] = pn;
                if (s.ci != null) {
                    if (vn + s.ci.slots.length > m.vals.length) { m.grow(vn + s.ci.slots.length); }
                    if (pn + s.ci.slots.length > m.prims.length) {
                        m.prims = Arrays.copyOf(m.prims, Math.max(pn + s.ci.slots.length, pn * 2));
                    }
                    for (final GameMemento.Slot f : s.ci.slots) {
                        if (f.width != 0) {
                            m.prims[pn++] = FieldAccess.getBits(o, f.at, f.width);
                            continue;
                        }
                        final Object v = FieldAccess.get(o, f.at);
                        m.vals[vn] = v;
                        m.kids[vn++] = f.leaf ? -1 : at < end && before.vals[at] == v ? again(m, before.kids[at], v) : meet(m, v);
                        at++;
                    }
                } else if (s.prims) {
                    if (vn == m.vals.length) { m.grow(vn + 1); }
                    // the copy is never written to, so an array that did not change shares the last one's
                    final Object old = at < end ? before.vals[at] : null;
                    m.vals[vn] = old != null && GameMemento.samePrimArray(o, old) ? old : copyOf(o);
                    m.kids[vn++] = -1;
                } else {
                    final Object[] table = s.table == ASK ? GameMemento.identityTable(o) : null;
                    if (table != null) {
                        for (final Object v : table) { vn = item(m, before, vn, at++, end, v); }
                        vn = mark(m, vn, GameMemento.LAYOUT);
                        continue;
                    }
                    if (s.kind == GameMemento.Kind.ARRAY) {
                        for (final Object v : (Object[]) o) { vn = item(m, before, vn, at++, end, v); }
                    } else if (!isEmpty(o, s.kind)) {
                        switch (s.kind) {
                            case MAP:
                                for (Map.Entry<?, ?> e : ((Map<?, ?>) o).entrySet()) {
                                    vn = item(m, before, vn, at++, end, e.getKey());
                                    vn = item(m, before, vn, at++, end, e.getValue());
                                }
                                break;
                            case MULTIMAP:
                                for (Map.Entry<?, ?> e : ((Multimap<?, ?>) o).entries()) {
                                    vn = item(m, before, vn, at++, end, e.getKey());
                                    vn = item(m, before, vn, at++, end, e.getValue());
                                }
                                break;
                            case MULTISET:
                                for (Multiset.Entry<?> e : ((Multiset<?>) o).entrySet()) {
                                    vn = item(m, before, vn, at++, end, e.getElement());
                                    vn = item(m, before, vn, at++, end, GameMemento.countOf(e));
                                }
                                break;
                            case TABLE:
                                for (Table.Cell<?, ?, ?> c : ((Table<?, ?, ?>) o).cellSet()) {
                                    vn = item(m, before, vn, at++, end, c.getRowKey());
                                    vn = item(m, before, vn, at++, end, c.getColumnKey());
                                    vn = item(m, before, vn, at++, end, c.getValue());
                                }
                                break;
                            default:
                                for (Object v : (Collection<?>) o) { vn = item(m, before, vn, at++, end, v); }
                                break;
                        }
                    }
                    final Object size = tableSize(o, s.table);
                    if (size != null) { vn = mark(m, vn, size); }
                }
            }
            m.from[m.n] = vn;
            m.pfrom[m.n] = pn;
            if (had > m.n) {            // what an earlier use of the arrays left is not kept alive
                Arrays.fill(m.objs, m.n, had, null);
            }
            Arrays.fill(m.vals, vn, Math.max(vn, m.filled), null);
            m.filled = vn;
            prior = null;
        }

        private int item(GameMark m, GameMark before, int vn, int at, int end, Object v) {
            if (vn == m.vals.length) { m.grow(vn + 1); }
            m.vals[vn] = v;
            m.kids[vn] = at < end && before.vals[at] == v ? again(m, before.kids[at], v) : meet(m, v);
            return vn + 1;
        }

        private static int mark(GameMark m, int vn, Object what) {
            if (vn == m.vals.length) { m.grow(vn + 1); }
            m.vals[vn] = what;
            m.kids[vn] = -1;
            return vn + 1;
        }

        /** A value that stands where the last capture met it. */
        private int again(GameMark m, int id, Object v) {
            if (id >= 0 && seen[id] != gen) { visit(m, id, v, null); }
            return id;
        }

        private int meet(GameMark m, Object v) {
            if (v == null) { return -1; }
            final Spec s = specOf(v.getClass());
            if (s.kind == GameMemento.Kind.LEAF) { return -1; }
            final int id = numberOf(v);
            if (seen[id] != gen) { visit(m, id, v, s); }
            return id;
        }

        /** Puts an object at the end of the walk. `s` may be null for one the last capture held. */
        private void visit(GameMark m, int id, Object v, Spec s) {
            final int i = m.n++;
            if (i == m.objs.length) { m.more(i); }
            final int was = seen[id] == gen - 1 ? place[id] : -1;
            m.objs[i] = v;
            m.specs[i] = s != null ? s : was >= 0 ? prior.specs[was] : specOf(v.getClass());
            m.from[i] = was;
            seen[id] = gen;
            place[id] = i;
        }

        private int numberOf(Object v) {
            final int h = System.identityHashCode(v);
            int at = spread(h) & (slots.length - 1);
            for (int e; (e = slots[at]) != 0; at = (at + 1) & (slots.length - 1)) {
                if (known[e - 1] == v) { return e - 1; }
            }
            if (count == known.length) {
                final int to = count * 2;
                known = Arrays.copyOf(known, to);
                hash = Arrays.copyOf(hash, to);
                seen = Arrays.copyOf(seen, to);
                place = Arrays.copyOf(place, to);
                rehash(to * 2);
                at = spread(h) & (slots.length - 1);
                while (slots[at] != 0) { at = (at + 1) & (slots.length - 1); }
            }
            known[count] = v;
            hash[count] = h;
            seen[count] = -1;
            slots[at] = ++count;
            return count - 1;
        }

        private static int spread(int h) { return h * 0x9E3779B9 >>> 7; }

        private void rehash(int size) {
            slots = new int[size];
            for (int e = 0; e < count; e++) {
                int at = spread(hash[e]) & (size - 1);
                while (slots[at] != 0) { at = (at + 1) & (size - 1); }
                slots[at] = e + 1;
            }
        }

        /** Forgets the objects that are in no game any more: those of the last mark are numbered anew, by their place. */
        private void sweep(GameMark m) {
            for (int k = 0; k < m.filled; k++) {
                if (m.kids[k] >= 0) { m.kids[k] = place[m.kids[k]]; }
            }
            int size = 1 << 12;
            while (size < m.n + m.n / 2) { size *= 2; }
            known = Arrays.copyOf(m.objs, size);
            Arrays.fill(known, m.n, Math.max(m.n, Math.min(size, m.objs.length)), null);
            final int[] h = new int[size];
            for (int i = 0; i < m.n; i++) { h[i] = System.identityHashCode(known[i]); }
            hash = h;
            seen = new int[size];
            place = new int[size];
            for (int i = 0; i < m.n; i++) { seen[i] = gen; place[i] = i; }
            count = m.n;
            rehash(size * 2);
        }

        private static Object copyOf(Object array) {
            final int len = Array.getLength(array);
            final Object copy = Array.newInstance(array.getClass().getComponentType(), len);
            System.arraycopy(array, 0, copy, 0, len);
            return copy;
        }
    }
}
