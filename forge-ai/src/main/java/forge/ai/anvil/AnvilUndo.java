package forge.ai.anvil;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import forge.ai.PlayerControllerAi;
import forge.ai.AiCache;
import forge.ai.RunawayLoop;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.card.Card;
import forge.game.card.token.TokenInfo;
import forge.game.combat.CombatView;
import forge.game.player.Player;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.Trigger;
import forge.game.undo.GameMark;
import forge.game.undo.GameMemento;
import forge.util.MyRandom;

/**
 * The undo of an action (Anvil contracts 2.2.10, registry O-095): a mark taken before an action's first ask, and an
 * undo that puts the game back as it was at the mark. Game thread only, one game at a time in the JVM.
 *
 * A mark is upstream's {@link GameMemento} of the game, taken bare, with what the memento leaves out saved beside
 * it: the random stream, the static counters of the walked classes (the ids that abilities, triggers and stack
 * entries are given), the length of the game log, the heuristic's loop counts ({@link RunawayLoop}), its
 * cache of what it worked out since it last took priority ({@link AiCache}, one for the process),
 * the token art pins of the game ({@code TokenInfo}), which display cards are built ({@code Card.getCardForUi},
 * a static map whose cards drew ability ids when they were built), and, through
 * the memento's walk of forge.ai, each heuristic controller with its AiController and card memory. The memento
 * puts a hash container's table size back with its contents, so that a set or map iterates after the undo as it
 * did at the mark; an undo is not clean where it could not. The human
 * Undo button's entry, {@code UndoManager.markForRollback}, is not used: it can refuse a mark on a heap estimate,
 * rebuilds every view and drops the human history.
 *
 * Not saved: the event bus's subscribers and whatever they have recorded, the match, the bridge's classes
 * (forge.ai.anvil, a bridge controller's own fields among them) and the simulation's (forge.ai.simulation, with
 * the flat Monte Carlo opponent's static plans), which the memento keeps by reference, and what a seat has been
 * shown. A caller that records a game says so itself when an action is undone.
 *
 * The id counters are the JVM's, so an undo takes back ids that anything made during the undone stretch still
 * holds: a copy of the game that outlives the undo, or a second game in the JVM, would see them given out again.
 *
 * Where the caller stands when it undoes is the caller's matter. The undo restores state and unwinds nothing: the
 * engine code that runs next sees the marked game.
 *
 * An undo that reports false left the game in a state that is not proved to be the marked one, and the caller
 * voids the game.
 */
public final class AnvilUndo {
    private static final AtomicInteger MARKS = new AtomicInteger();
    private static final AtomicInteger MARK_FAILURES = new AtomicInteger();
    private static final AtomicInteger UNDOS = new AtomicInteger();
    private static final AtomicInteger UNDO_FAILURES = new AtomicInteger();

    private AnvilUndo() {
    }

    /** The marks of the game being played, each of which follows the one before it (GameMark). */
    private static GameMark.Recorder recorder;
    private static Game recorded;

    /** Each game has a recorder of its own, so that a game whose thread outlives it never meets the next one's. */
    private static synchronized GameMark.Recorder recorderOf(final Game game) {
        if (recorder == null || recorded != game) {
            recorder = new GameMark.Recorder();
            recorded = game;
        }
        return recorder;
    }

    private static synchronized void forgetRecorder() {
        recorder = null;
        recorded = null;
    }

    /** -Danvil.undo.check=1 holds every mark, and the game after every undo, to a memento of the same moment, which
     *  finds its own way to every object. It is slow. A difference fails the mark or the undo. */
    private static final boolean CHECK = "1".equals(System.getProperty("anvil.undo.check"));

    /** What {@link #mark} saved. It holds copies and an undo writes all of them back, so a game that goes on from an
     *  {@link #undo} can be undone to it once more (V2Replay does), until the game is played on for good. */
    public static final class Mark {
        private final Game game;
        private GameMark state;                 // null where GameMark is off, and once released
        private boolean released;
        private final GameMemento memento;      // the state where GameMark is off, and what it is held to in a check
        private final byte[] rng;
        private final Field[] staticFields;
        private final Object[] staticValues;
        private final int logSize;
        private final List<Map<String, Integer>> loops;
        private final Map<String, String> tokenPins;
        private final Object aiCache;
        private final Object uiCards;
        /** Why the last {@link AnvilUndo#undo} to this mark was not clean; empty when it was. */
        public final List<String> problems = new ArrayList<>();

        private Mark(final Game game, final GameMark state, final GameMemento memento, final byte[] rng, final Field[] staticFields,
                final Object[] staticValues, final int logSize, final List<Map<String, Integer>> loops,
                final Map<String, String> tokenPins, final Object aiCache, final Object uiCards) {
            this.game = game;
            this.state = state;
            this.memento = memento;
            this.rng = rng;
            this.staticFields = staticFields;
            this.staticValues = staticValues;
            this.logSize = logSize;
            this.loops = loops;
            this.tokenPins = tokenPins;
            this.aiCache = aiCache;
            this.uiCards = uiCards;
        }

        /** The objects the memento holds, for a report of the mark's size. */
        public int objectCount() {
            return state != null ? state.objectCount() : memento != null ? memento.objectCount() : 0;
        }

        /** The game will not be undone to this mark again: what it holds serves the next one. */
        public void release() {
            if (state != null) {
                state.release();
            }
            state = null;       // the arrays may be a later mark's from here on
            released = true;
        }
    }

    /**
     * Saves the game for one {@link #undo}. Returns null when the save failed (out of memory, or a field that
     * could not be read): the caller then has no undo for this action and counts it.
     */
    public static Mark mark(final Game game) {
        return mark(game, new Object[0]);
    }

    /**
     * A mark that also holds `also`, objects outside the game that an action changes and that are used again after
     * the undo: a spell ability the seat's listing built for a card it may play from elsewhere than the hand (a
     * commander), whose host the cast moves to the stack's copy of the card, and which a judge plays again
     * (interface version 6, point 14).
     */
    public static Mark mark(final Game game, final Object... also) {
        MARKS.incrementAndGet();
        try {
            Object[] roots = roots(game);
            if (also.length > 0) {
                roots = Arrays.copyOf(roots, roots.length + also.length);
                System.arraycopy(also, 0, roots, roots.length - also.length, also.length);
            }
            final GameMark state = GameMark.ON ? recorderOf(game).capture(roots) : null;
            final GameMemento m = state == null || CHECK ? GameMemento.capture(roots) : null;
            final List<String> bad = m == null ? Collections.emptyList()
                    : state == null || !m.problems.isEmpty() ? m.problems : state.unlike(m);
            if (!bad.isEmpty()) {
                MARK_FAILURES.incrementAndGet();
                System.err.println("[anvil-undo] mark problems: " + bad);
                return null;
            }
            // after the capture, so that the classes of this game's objects are known
            final Field[] fields = staticFields();
            return new Mark(game, state, m, saveRandom(), fields, readStatics(fields), game.getGameLog().size(),
                    RunawayLoop.snapshot(game), TokenInfo.snapshotPins(game), AiCache.snapshot(),
                    Card.uiCardsSnapshot());
        } catch (final Throwable e) {
            MARK_FAILURES.incrementAndGet();
            System.err.println("[anvil-undo] mark failed: " + e);
            return null;
        }
    }

    /**
     * Puts the game back as it was at the mark. Returns false when anything could not be written back; the
     * reasons are in {@link Mark#problems}, and the game is then to be voided.
     */
    public static boolean undo(final Mark mark) {
        UNDOS.incrementAndGet();
        mark.problems.clear();
        try {
            if (mark.released) {
                throw new IllegalStateException("the mark was released");
            }
            restore(mark);
            mark.game.getGameLog().truncateTo(mark.logSize);
            if (mark.game.getGameLog().size() != mark.logSize) {
                mark.problems.add("game log has " + mark.game.getGameLog().size() + " entries, not " + mark.logSize);
            }
            writeStatics(mark.staticFields, mark.staticValues, mark.problems);
            // a counter of a class no capture had seen at the mark was not saved, and is not known to be unmoved
            final Field[] now = staticFields();
            for (int i = mark.staticFields.length; i < now.length; i++) {
                mark.problems.add("a counter found after the mark: " + now[i]);
            }
            RunawayLoop.restore(mark.game, mark.loops);
            TokenInfo.restorePins(mark.game, mark.tokenPins);
            // the heuristic's cache of what it worked out since it last took priority: an entry made inside the
            // undone action answers a later question about another board, and skips the random draws of the
            // work it stands for
            AiCache.restore(mark.aiCache);
            // a display card built inside the undone action drew ability ids that the counters, written back
            // above, will hand out again; without it the game builds the card when it next needs it, as the game
            // that never played the action does
            Card.uiCardsRestore(mark.uiCards);
            // into the stream object, not in its place: the thread that started the game's thread holds the same
            // object, and so does any thread the game started before the mark
            MyRandom.restoreInPlace(loadRandom(mark.rng));
        } catch (final Throwable e) {   // whatever it is, the game is not known to be the marked one
            mark.problems.add("undo failed: " + e);
        }
        if (!mark.problems.isEmpty()) {
            UNDO_FAILURES.incrementAndGet();
            System.err.println("[anvil-undo] undo problems: " + mark.problems);
            return false;
        }
        return true;
    }

    private static void restore(final Mark mark) {
        final GameMark s = mark.state;
        final GameMemento m = mark.memento;
        final List<String> problems = s != null ? s.problems : m.problems;
        final List<String> inexact = s != null ? s.inexact : m.inexact;
        problems.clear();
        inexact.clear();
        if (!(s != null ? s.restore() : m.restore())) {
            mark.problems.add("the mark did not restore");
        }
        mark.problems.addAll(problems);
        mark.problems.addAll(inexact);
        if (s != null && m != null) {   // the check: the marked objects as a memento of now finds them
            mark.problems.addAll(GameMemento.capture(m.root()).diff(m));
        }
    }

    private static final Object ROADS = new Object();
    private static int roads;
    private static Runnable due;

    /** The game thread is about to play what it may undo; {@link #leave} ends it. They nest. */
    static void enter() {
        synchronized (ROADS) {
            roads++;
        }
    }

    /** The outermost one gives way to an end that waited for it. */
    static void leave() {
        synchronized (ROADS) {
            if (--roads == 0 && due != null) {
                final Runnable end = due;
                due = null;
                end.run();
            }
        }
    }

    /**
     * Ends the game from another thread than its own (the box's draw clock). An end that landed inside a play that
     * is undone would be undone with it, so it waits until none is under way; the game thread then ends the game
     * itself. A play that never ends is the hard cap's to stop.
     */
    public static void endGame(final Game game, final GameEndReason reason) {
        synchronized (ROADS) {
            if (roads == 0) {
                game.setGameOver(reason);
            } else {
                due = () -> game.setGameOver(reason);
            }
        }
    }

    /** A new game: nothing of the one before it, which may have ended by a throw, is under way or due. */
    public static void newGame() {
        synchronized (ROADS) {
            roads = 0;
            due = null;
        }
        forgetRecorder();
    }

    /** Marks taken, marks that failed, undos made and undos that were not clean, in this JVM. */
    public static int[] counts() {
        return new int[] { MARKS.get(), MARK_FAILURES.get(), UNDOS.get(), UNDO_FAILURES.get() };
    }

    /**
     * The game, and the AiController of every heuristic controller. A plain PlayerControllerAi is walked from its
     * player; a controller of the bridge's classes is kept by reference, and its AiController is reached from here.
     */
    public static Object[] roots(final Game game) {
        final List<Object> roots = new ArrayList<>();
        roots.add(game);
        for (final Player p : game.getRegisteredPlayers()) {
            if (p.getController() instanceof PlayerControllerAi) {
                roots.add(((PlayerControllerAi) p.getController()).getAi());
            } else if (p.getController() instanceof V2Controller) {
                // the heuristic that answers what v2's controller does not answer yet
                roots.add(((V2Controller) p.getController()).heuristic());
            }
        }
        return roots.toArray();
    }

    // ------------------------------------------------------------------
    // The random stream (java.util.Random is Serializable, and MyRandom's counting wrapper with it)
    // ------------------------------------------------------------------
    static byte[] saveRandom() {
        try {
            final ByteArrayOutputStream bos = new ByteArrayOutputStream(256);
            try (ObjectOutputStream oos = new ObjectOutputStream(bos)) {
                oos.writeObject(MyRandom.getRandom());
            }
            return bos.toByteArray();
        } catch (final Exception e) {
            throw new IllegalStateException("the random stream cannot be saved", e);
        }
    }

    static Random loadRandom(final byte[] state) {
        try (ObjectInputStream ois = new ObjectInputStream(new ByteArrayInputStream(state))) {
            return (Random) ois.readObject();
        } catch (final Exception e) {
            throw new IllegalStateException("the random stream cannot be put back", e);
        }
    }

    // ------------------------------------------------------------------
    // Static counters of the walked classes: a primitive that is not final, or an atomic number or flag
    // ------------------------------------------------------------------
    private static final Set<Class<?>> STATIC_DONE = Collections.newSetFromMap(new IdentityHashMap<>());
    private static final List<Field> STATIC_FIELDS = new ArrayList<>();

    /**
     * The classes that hand out ids from a static counter. They are named, and not only found among the classes a
     * capture has seen, because the first object of one may be made after a mark: a counter found only then is
     * not in the mark, and {@link #undo} reports it.
     */
    private static final Class<?>[] COUNTERS = { Game.class, SpellAbility.class, SpellAbilityStackInstance.class,
            Trigger.class, StaticAbility.class, ReplacementEffect.class, CombatView.class };

    private static Field[] staticFields() {
        final List<Class<?>> classes = new ArrayList<>(Arrays.asList(COUNTERS));
        classes.addAll(GameMemento.classesSeen());
        for (final Class<?> c : classes) {
            if (!STATIC_DONE.add(c)) {
                continue;
            }
            for (final Field f : c.getDeclaredFields()) {
                final int mod = f.getModifiers();
                if (!Modifier.isStatic(mod)) {
                    continue;
                }
                final Class<?> t = f.getType();
                final boolean atomic = t == AtomicInteger.class || t == AtomicLong.class || t == AtomicBoolean.class;
                if (atomic || (t.isPrimitive() && !Modifier.isFinal(mod))) {
                    f.setAccessible(true);
                    STATIC_FIELDS.add(f);
                }
            }
        }
        return STATIC_FIELDS.toArray(new Field[0]);
    }

    private static Object[] readStatics(final Field[] fields) {
        final Object[] v = new Object[fields.length];
        for (int i = 0; i < fields.length; i++) {
            try {
                final Object o = fields[i].get(null);
                if (o instanceof AtomicInteger) {
                    v[i] = ((AtomicInteger) o).get();
                } else if (o instanceof AtomicLong) {
                    v[i] = ((AtomicLong) o).get();
                } else if (o instanceof AtomicBoolean) {
                    v[i] = ((AtomicBoolean) o).get();
                } else {
                    v[i] = o;
                }
            } catch (final IllegalAccessException e) {
                throw new IllegalStateException("cannot read " + fields[i], e);
            }
        }
        return v;
    }

    private static void writeStatics(final Field[] fields, final Object[] values, final List<String> problems) {
        for (int i = 0; i < fields.length; i++) {
            final Field f = fields[i];
            try {
                if (f.getType().isPrimitive()) {
                    f.set(null, values[i]);
                    continue;
                }
                final Object o = f.get(null);
                if (o instanceof AtomicInteger && values[i] != null) {
                    ((AtomicInteger) o).set((Integer) values[i]);
                } else if (o instanceof AtomicLong && values[i] != null) {
                    ((AtomicLong) o).set((Long) values[i]);
                } else if (o instanceof AtomicBoolean && values[i] != null) {
                    ((AtomicBoolean) o).set((Boolean) values[i]);
                }
            } catch (final IllegalAccessException | RuntimeException e) {
                problems.add("write " + f);
            }
        }
    }

    /** The static counters as text, name and value, for a comparison across an undo. */
    public static String staticsText() {
        final Field[] fields = staticFields();
        final Object[] v = readStatics(fields);
        final String[] out = new String[fields.length];
        for (int i = 0; i < fields.length; i++) {
            out[i] = fields[i].getDeclaringClass().getSimpleName() + "." + fields[i].getName() + "=" + v[i];
        }
        Arrays.sort(out);
        return String.join(" ", out) + " Card.uiCards=" + Card.uiCardCount();
    }
}
