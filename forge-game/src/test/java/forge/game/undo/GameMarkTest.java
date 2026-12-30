package forge.game.undo;

import com.google.common.collect.HashMultiset;
import com.google.common.collect.LinkedHashMultiset;
import com.google.common.collect.Multiset;

import forge.game.mementotest.Model;
import forge.game.mementotest.Model.Item;
import forge.game.mementotest.Model.Root;
import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;

/** A mark saves what a memento of the same moment saves, and puts back the same (Anvil, O-216). */
public class GameMarkTest {
    private static void same(String at, GameMark m, Object root) {
        AssertJUnit.assertEquals(at, Collections.emptyList(), m.unlike(GameMemento.capture(root)));
    }

    @Test
    public void fieldsAreReachedByOffsetHere() {
        AssertJUnit.assertTrue("the tests open java.base/jdk.internal.misc", GameMark.ON);
    }

    @Test
    public void randomGraphsAreMarkedAndRestoredAsAMementoDoes() {
        for (int seed = 0; seed < 300; seed++) {
            final Random rnd = new Random(seed);
            final Root r = GameMementoTest.sampleRoot();
            final int[] nextId = { 1000 };
            final List<Item> pool = new ArrayList<>(r.items);
            final GameMark.Recorder rec = new GameMark.Recorder();
            if (seed % 2 == 0) { rec.sweepOver = -1 << 20; }       // a sweep at every capture
            final List<GameMark> live = new ArrayList<>();
            final List<GameMemento> wants = new ArrayList<>();
            final List<String> prints = new ArrayList<>();
            for (int step = 0; step < 200; step++) {
                final String at = "seed " + seed + " step " + step;
                final int what = rnd.nextInt(10);
                if (what < 5) {
                    for (int i = rnd.nextInt(12); i >= 0; i--) { GameMementoTest.mutate(r, rnd, pool, nextId); }
                } else if (what < 8) {
                    final GameMark m = rec.capture(r);
                    final GameMemento want = GameMemento.capture(r);
                    AssertJUnit.assertEquals(at, Collections.emptyList(), m.unlike(want));
                    live.add(m);
                    wants.add(want);
                    prints.add(GameMementoTest.fp(r));
                } else if (!live.isEmpty()) {
                    final int last = live.size() - 1;
                    // the marks behind this one are as they were taken, whatever later ones were made of
                    AssertJUnit.assertEquals(at, Collections.emptyList(), live.get(0).unlike(wants.get(0)));
                    AssertJUnit.assertTrue(at, live.get(last).restore());
                    AssertJUnit.assertEquals(at, Collections.emptyList(), live.get(last).problems);
                    AssertJUnit.assertEquals(at, prints.get(last), GameMementoTest.fp(r));
                    AssertJUnit.assertEquals(at, Collections.emptyList(), GameMemento.capture(r).diff(wants.get(last)));
                    if (what == 9) {
                        live.remove(last).release();
                        wants.remove(last);
                        prints.remove(last);
                    }
                }
            }
        }
    }

    @Test
    public void objectsThatComeAndGoAreForgottenAndMarksStayRight() {
        final Root r = new Root();
        final GameMark.Recorder rec = new GameMark.Recorder();
        for (int round = 0; round < 40; round++) {
            r.items.clear();
            for (int i = 0; i < 1500; i++) {
                final Item x = new Item(i);
                x.value = round;
                x.partner = i == 0 ? null : r.items.get(i / 2);
                r.items.add(x);
            }
            final GameMark m = rec.capture(r);
            same("round " + round, m, r);
            final String was = Model.fingerprint(r);
            r.items.subList(3, 900).clear();
            r.items.get(1).partner = null;
            AssertJUnit.assertTrue(m.restore());
            AssertJUnit.assertEquals(was, Model.fingerprint(r));
            m.release();
        }
    }

    @Test
    public void whatStandsWhereItStoodIsFollowedRightAfterASweep() {
        final Root r = GameMementoTest.sampleRoot();
        for (int i = 0; i < 50; i++) { r.items.add(new Item(5000 + i)); }
        final GameMark.Recorder rec = new GameMark.Recorder();
        rec.sweepOver = -1 << 20;
        for (int round = 0; round < 6; round++) {
            r.items.remove(3 + round);      // the numbers after it are no longer the places
            same("round " + round, rec.capture(r), r);
            same("again " + round, rec.capture(r), r);
        }
    }

    @Test
    public void anEmptyContainerGetsItsTableBack() {
        for (final Object c : new Object[] { new HashMap<Object, Object>(), new HashSet<Object>(),
                new IdentityHashMap<Object, Object>(), new ConcurrentHashMap<Object, Object>() }) {
            add(c, 1, 0);
            clear(c);
            final int size = GameMemento.hashTableSize(c);
            final Object[] root = { c };
            final GameMark m = new GameMark.Recorder().capture(root);
            add(c, 200, 0);
            clear(c);
            AssertJUnit.assertTrue(GameMemento.hashTableSize(c) > size);
            AssertJUnit.assertTrue(m.restore());
            AssertJUnit.assertEquals(c.getClass().getName(), size, GameMemento.hashTableSize(c));
        }
    }

    @Test
    public void aRestoreThatIsNotExactSaysSo() {
        final HashMap<Object, Object> c = new HashMap<>(1);
        c.merge("a", 1, (x, y) -> x);
        AssertJUnit.assertEquals("a table of one, which no refill by put makes", 1, GameMemento.hashTableSize(c));
        final Object[] root = { c };
        final GameMark m = new GameMark.Recorder().capture(root);
        c.clear();
        AssertJUnit.assertTrue(m.restore());
        AssertJUnit.assertEquals(Collections.singletonMap("a", 1), c);
        AssertJUnit.assertFalse(m.inexact.isEmpty());
    }

    /** Thirty-two keys of one hash. */
    private static final class Alike {
        @Override public int hashCode() { return 1; }
    }

    @Test
    public void anEmptiedMultimapIsClearedAsAMementoClearsIt() {
        final List<List<Object>> orders = new ArrayList<>();
        for (final boolean mark : new boolean[] { true, false }) {
            final com.google.common.collect.Multimap<Object, Object> c = com.google.common.collect.ArrayListMultimap.create();
            final Object[] root = { c };
            final GameMark m = new GameMark.Recorder().capture(root);
            final GameMemento want = GameMemento.capture(root);
            final List<Object> keys = new ArrayList<>();
            for (int i = 0; i < 32; i++) { keys.add(new Alike()); c.put(keys.get(i), i); }
            for (final Object k : keys) { c.removeAll(k); }
            if (mark) { AssertJUnit.assertTrue(m.restore()); } else { want.restore(); }
            for (final String k : new String[] { "a", "b", "c", "d", "e", "f" }) { c.put(k, k); }
            c.removeAll("a");
            orders.add(new ArrayList<>(c.keySet()));
        }
        AssertJUnit.assertEquals(orders.get(1), orders.get(0));
    }

    private enum E { A, B }

    @Test
    public void everyKindOfContainerIsPutBackEmptyFullAndInItsTableSize() {
        final Object[] kinds = { new HashMap<Object, Object>(), new HashMap<Object, Object>(256), new TreeMap<Object, Object>(),
                new IdentityHashMap<Object, Object>(), new ConcurrentHashMap<Object, Object>(), new HashSet<Object>(),
                new LinkedHashSet<Object>(), new ArrayList<Object>(), ConcurrentHashMap.newKeySet(),
                Collections.newSetFromMap(new ConcurrentHashMap<>()), Collections.newSetFromMap(new IdentityHashMap<>()),
                new EnumMap<E, Object>(E.class), HashMultiset.create(), LinkedHashMultiset.create() };
        for (final Object kind : kinds) {
            for (int had = 0; had < 3; had++) {
                final Object[] root = { kind, had };
                add(kind, had, 0);
                final GameMark.Recorder rec = new GameMark.Recorder();
                rec.capture(root).release();
                final GameMark m = rec.capture(root);
                final GameMemento want = GameMemento.capture(root);
                AssertJUnit.assertEquals(kind.getClass() + " " + had, Collections.emptyList(), m.unlike(want));
                add(kind, 100, 7);          // its table grows
                if (had == 1) { clear(kind); }
                AssertJUnit.assertTrue(m.restore());
                AssertJUnit.assertEquals(Collections.emptyList(), m.problems);
                AssertJUnit.assertEquals(kind.getClass() + " " + had, Collections.emptyList(),
                        GameMemento.capture(root).diff(want));
                clear(kind);
            }
        }
    }

    /** Counters by the million on one card are saved as their number, and a restore puts back count and order. */
    @Test
    public void aMultisetIsSavedByItsCounts() {
        final Multiset<Object> counters = HashMultiset.create();
        counters.add("P1P1", 50_000_000);
        counters.add("CHARGE", 3);
        final Object[] root = { counters };
        final GameMark.Recorder rec = new GameMark.Recorder();
        final GameMark m = rec.capture(root);
        final GameMemento want = GameMemento.capture(root);
        AssertJUnit.assertEquals(Collections.emptyList(), m.unlike(want));
        counters.add("P1P1", 7);
        AssertJUnit.assertFalse("a count that moved is a change", m.unlike(GameMemento.capture(root)).isEmpty());
        counters.setCount("CHARGE", 0);
        counters.add("LOYALTY", 5);
        AssertJUnit.assertTrue(m.restore());
        AssertJUnit.assertEquals(Collections.emptyList(), m.problems);
        AssertJUnit.assertEquals(50_000_000, counters.count("P1P1"));
        AssertJUnit.assertEquals(3, counters.count("CHARGE"));
        AssertJUnit.assertEquals(2, counters.elementSet().size());
        AssertJUnit.assertEquals(Collections.emptyList(), GameMemento.capture(root).diff(want));
        counters.setCount("P1P1", 1);
        AssertJUnit.assertTrue(want.restore());
        AssertJUnit.assertEquals(50_000_000, counters.count("P1P1"));
    }

    @SuppressWarnings("unchecked")
    private static void add(Object c, int n, int from) {
        for (int i = from; i < from + n; i++) {
            if (c instanceof EnumMap) { ((Map<Object, Object>) c).put(E.values()[i % 2], i); }
            else if (c instanceof Map) { ((Map<Object, Object>) c).put("k" + i, i); }
            else { ((Collection<Object>) c).add("k" + i); }
        }
    }

    private static void clear(Object c) {
        if (c instanceof Map) { ((Map<?, ?>) c).clear(); } else { ((Collection<?>) c).clear(); }
    }

    @Test
    public void aReleasedMarkRestoresNothing() {
        final Root r = GameMementoTest.sampleRoot();
        final GameMark m = new GameMark.Recorder().capture(r);
        r.counter = 5;
        m.release();
        AssertJUnit.assertFalse(m.restore());
        AssertJUnit.assertEquals(5, r.counter);
    }

    @Test
    public void aCaptureThatThrowsLeavesARecorderThatWorks() {
        final Root r = GameMementoTest.sampleRoot();
        final GameMark.Recorder rec = new GameMark.Recorder();
        for (int i = 0; i < 40; i++) { r.items.add(new Item(7000 + i)); }
        rec.capture(r);
        r.items.subList(5, 20).clear();
        r.fragile.armed = true;
        try {
            rec.capture(r);
            AssertJUnit.fail("it should have thrown");
        } catch (final IllegalStateException e) {
            r.fragile.armed = false;
        }
        // what stands where it stood must not be followed to the numbers of before the throw, which new objects now get
        for (int i = 0; i < 40; i++) { r.items.add(new Item(8000 + i)); }
        same("after the throw", rec.capture(r), r);
        same("and again", rec.capture(r), r);
    }
}
