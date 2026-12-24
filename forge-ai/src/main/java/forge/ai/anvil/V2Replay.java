package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import com.google.common.collect.Table;

import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.combat.Combat;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.MagicStack;
import forge.game.zone.ZoneType;

/**
 * A play of the recorded heuristic seat, asked as the served seat is asked (interface version 7, points 5 to 7;
 * Anvil's docs/design/v2-interface.md, "How the recorded seat's asks are made").
 *
 * The heuristic's play is run three times. First on its own road, under a mark of the game, silent, with what it
 * decides noted ({@link V2Tape}); it is undone. Then on the model's road, by a {@link V2Controller} that is given the
 * noted decisions as its answers; its asks and events are held apart, and it is undone to the same mark. Last on
 * the heuristic's own road again, for the game. Where the first two end alike, the held records are the frame's and
 * the last play is silent, so its asks, menus and events are the served seat's. Where they do not, the held records
 * are dropped, the last play is recorded as it goes, and its asks are marked `replay_failed` and are no labels.
 *
 * The game is moved by the last play alone. An undo that is not clean voids the game, as the model seat's does.
 */
final class V2Replay {
    private V2Replay() {
    }

    /** -Danvil.v2.replay=0 records without a replay, as interface version 6 did (a diagnostic: which part moves a
     *  game, and what a replay costs). */
    static final boolean ON = !"0".equals(System.getProperty("anvil.v2.replay", "1"));

    /** One play: what of it is run. */
    static final class Play {
        /** What it is counted under: action, attack, block, triggers. */
        String kind;
        /** The place of its priority ask; -1 where its first ask is the first the replay writes. */
        long from = -1;
        /** Objects beside the game that the play changes. */
        Object[] also = {};
        /** The heuristic's road. True where the play stood. */
        BooleanSupplier stock;
        /** The play is a callback of a resolution, whose no is an answer: the two roads' answers are compared. */
        boolean answers;
        /** The play effect the seat has just agreed to, and the place of that yes (V2Controller.confirmed). */
        SpellAbility agreed;
        long agreedAt = -1;
        /** The play made for the game where the replay did not stand, recorded as it goes; null: `stock`. */
        BooleanSupplier written;
        /** What the ended heuristic's play decided and only the game says. */
        Consumer<V2Tape> note = t -> { };
        /** The option it plays, or null and `model` the model's road. */
        V2Opt.Built opt;
        Predicate<V2Controller> model;
        /** The X the option's ability held before the heuristic weighed it. */
        Integer x;
        /** For a play of combat, the declaration the two roads are compared by beside the rest. */
        Combat combat;
        /** Null, or why the play cannot be replayed at all. */
        String why;
    }

    /** A play is being made for the game and recorded as it goes. */
    private static boolean recording;

    /** Time spent on the plays beside the game's own, in nanoseconds, for the box's log. */
    private static long spent;

    /** Runs a play for the game, with its replay before it. What the heuristic's road returns. */
    static boolean run(V2Recorder seat, Play play) {
        final Game g = seat.getGame();
        final Player p = seat.getPlayer();
        if (V2Frame.isShut(g) || recording) {
            // the frame takes nothing more of this game; or this is part of a play that is recorded as it goes,
            // whose mark names every ask of it
            return (play.written == null ? play.stock : play.written).getAsBoolean();
        }
        AnvilUndo.enter();
        try {
            return roads(seat, g, p, play);
        } finally {
            AnvilUndo.leave();
        }
    }

    private static boolean roads(V2Recorder seat, Game g, Player p, Play play) {
        final long t0 = System.nanoTime();
        String why = play.why;
        V2Frame.Held held = null;
        String[] noted = null;
        String[] settled = null;        // the first road's end as the second is compared with it
        long first = play.from;
        boolean said = false;
        V2Tape tape = null;
        if (why == null) {
            tape = new V2Tape(g, p);
            final AnvilUndo.Mark mark = AnvilUndo.mark(g, play.also);
            if (mark == null) {
                why = "mark_failed";
            } else {
                Object loop = Census.saveLoop(g);
                V2Frame.beforeUndo(g);       // the events so far are written while the game stands as they left it
                V2Frame.mute(g, true);
                tape.capture();
                try {
                    said = play.stock.getAsBoolean();
                    if (!said && !play.answers) {
                        why = "not_played";
                    } else {
                        play.note.accept(tape);
                        why = tape.broken();
                    }
                    noted = digest(g, play);
                } catch (RuntimeException e) {
                    why = said(e);
                } finally {
                    V2Tape.off();
                    V2Frame.mute(g, false);
                    if (p.getController() != seat) {
                        p.dangerouslySetController(seat);
                    }
                }
                final boolean over = g.isGameOver();
                if (why == null && !over) {
                    settled = play.opt != null ? noted : settled(g, play);
                }
                final boolean clean = AnvilUndo.undo(mark);
                Census.restoreLoop(g, loop);
                if (!clean) {
                    return voided(g);
                }
                if (why == null && over) {
                    why = "game_over";
                }
            }
            if (why == null) {
                // the same mark serves the second undo: it holds copies, and nothing has been played since the first
                final Object loop = Census.saveLoop(g);
                final V2Frame.State before = V2Frame.begin(g);
                if (before == null) {
                    why = "tracker";
                } else {
                    if (first < 0) {
                        first = V2Frame.lastAsk(g) + 1;
                    }
                    String[] ended = null;
                    boolean came = false;
                    try {
                        final V2Controller c = new V2Controller(g, p, p.getLobbyPlayer(), ANSWERS);
                        p.dangerouslySetController(c);
                        tape.replay();
                        c.agreed(play.agreed, play.agreedAt);
                        came = c.replay(tape, play.opt, play.x, play.model);
                        if (tape.broken() != null) {
                            why = tape.broken();
                        } else if (came != said) {
                            why = play.answers ? "unlike:answer" : "illegal";
                        } else if (play.opt != null) {
                            ended = digest(g, play);
                        }
                    } catch (RuntimeException e) {
                        why = said(e);
                    } finally {
                        V2Tape.off();
                        p.dangerouslySetController(seat);
                    }
                    held = V2Frame.take(g, before);
                    if (held == null && why == null) {
                        why = "tracker";
                    }
                    if (why == null && play.opt == null) {
                        ended = settled(g, play);
                    }
                    if (!AnvilUndo.undo(mark)) {
                        return voided(g);
                    }
                    Census.restoreLoop(g, loop);
                    if (why == null) {
                        why = unlike(settled, ended);
                    }
                }
            }
        }
        spent += System.nanoTime() - t0;
        final boolean stood = why == null;
        if (stood) {
            V2Frame.mute(g, true);
        } else {
            first = play.from >= 0 ? play.from : V2Frame.lastAsk(g) + 1;
        }
        final boolean ok;
        recording = !stood;
        try {
            ok = (stood || play.written == null ? play.stock : play.written).getAsBoolean();
        } finally {
            recording = false;
            V2Frame.mute(g, false);
        }
        play.why = why;
        if (noted != null) {
            // whether the replay stood or failed, the last road is the first one played again
            final String because = detail;
            final String apart = ok != said ? "unlike:answer" : unlike(noted, digest(g, play));
            if (apart != null) {
                // the heuristic's road went another way than it did when it was noted: an undo left something behind
                V2Frame.count(g, "replay_diverged");
                System.err.println("[v2-replay] DIVERGED " + play.kind + " " + (stood ? "" : "after " + why + " ")
                        + apart + detail);
                detail = "";
                return voided(g);
            }
            detail = because;
        }
        if (stood) {
            V2Frame.commit(g, held);
            V2Frame.count(g, "replay:" + play.kind);
        } else {
            V2Frame.count(g, "replay_failed:" + play.kind);
            V2Frame.count(g, "replay_failed:" + why);
            if (TRACE) {
                System.err.println("[v2-replay] FAILED " + play.kind + " " + why + " | "
                        + (play.opt == null ? play.also.length == 0 ? "" : V2Opt.trunc(String.valueOf(play.also[0])) : play.opt.sa.getHostCard() + " | "
                                + V2Opt.trunc(String.valueOf(play.opt.sa)).replace('\n', ' ')) + detail
                        + (tape == null ? "" : tape.trace()));
            }
        }
        detail = "";
        if (V2Frame.lastAsk(g) >= first) {
            V2Frame.replayed(g, p, first, why);
        }
        return ok;
    }

    private static final boolean TRACE = Boolean.getBoolean("anvil.v2.replay.trace");
    private static String detail = "";

    static long spentMs() {
        return spent / 1000000;
    }

    private static boolean voided(Game g) {
        V2Frame.count(g, "undo_void");
        g.setAnvilCapReason("undo_void");
        g.setGameOver(GameEndReason.Draw);
        return false;
    }

    private static String said(RuntimeException e) {
        final V2Tape.Failed f = V2Tape.Failed.beneath(e);
        if (f != null) {
            return f.why;
        }
        if (TRACE) {
            e.printStackTrace();
        }
        return "threw:" + e.getClass().getSimpleName();
    }

    /** What answers the controller of a replay: the tape does, before it is asked (V2Asks.put). */
    private static final V2Answerer ANSWERS = new V2Answerer() {
        @Override
        public List<Integer> answer(Game g, Player p, V2Ask a, long s) {
            throw V2Tape.failed("unanswered", a.cb);
        }

        @Override
        public double[] logp() {
            return null;
        }

        @Override
        public String by() {
            return "stock";
        }

        @Override
        public String name() {
            return "stock";
        }

        @Override
        public Object save() {
            return null;
        }

        @Override
        public void restore(Object saved) {
        }
    };

    // ------------------------------------------------------------------
    // whether two roads ended alike

    private static final String[] PARTS = {"stack", "mana", "cards", "players", "combat"};

    /** Null where the two ends are alike; else what differs, as the mark's reason. */
    private static String unlike(String[] a, String[] b) {
        if (a == null || b == null || a[0].startsWith("threw ") || b[0].startsWith("threw ")) {
            return "unlike:stack";
        }
        for (int i = 0; i < PARTS.length; i++) {
            if (!a[i].equals(b[i])) {
                if (TRACE) {
                    detail = " | " + differs(a[i], b[i]);
                }
                return "unlike:" + PARTS[i];
            }
        }
        return null;
    }

    private static String differs(String a, String b) {
        final List<String> x = new ArrayList<>(List.of(a.split("\n")));
        final List<String> y = new ArrayList<>(List.of(b.split("\n")));
        final List<String> both = new ArrayList<>(x);
        both.retainAll(y);
        x.removeAll(both);
        y.removeAll(both);
        return "stock " + x + " model " + y;
    }

    /** The game as a play the engine makes in the middle of its own work left it, with the triggers that wait gathered:
     *  the model's road gathers them as it puts an ability on the stack, and the heuristic's leaves them to the
     *  engine. Gathered here on both, under the recorded seat's own controller with nothing written, they are
     *  compared as what they put on the stack. It moves the game, which the caller undoes. */
    private static String[] settled(Game g, Play play) {
        V2Frame.mute(g, true);
        try {
            // a trigger gathered can start others waiting (a static one that acts as it is gathered), which the
            // model's road has gathered with it
            for (int i = 0; i == 0 || i < 10 && g.getTriggerHandler().getWaitingTriggerCount() > 0; i++) {
                g.getTriggerHandler().resetActiveTriggers();
                g.getTriggerHandler().runWaitingTriggers();
            }
            final String[] parts = digest(g, play);
            parts[0] = g.getStack() + "\n" + parts[0];
            return parts;
        } catch (RuntimeException e) {
            return new String[] {"threw " + e, "", "", "", ""};
        } finally {
            V2Frame.mute(g, false);
        }
    }

    /** The game as a play left it, by what a play moves: the stack, what paid for it, the cards, the players and
     *  the combat. The order of a hidden library is in it; that of a graveyard is not, as the parts of a cost are
     *  paid in another order on each road. */
    private static String[] digest(Game g, Play play) {
        final StringBuilder stack = new StringBuilder();
        final StringBuilder mana = new StringBuilder();
        for (SpellAbilityStackInstance si : g.getStack()) {
            entry(stack, mana, si.getSpellAbility());
        }
        stack.append("waiting ").append(g.getTriggerHandler().getWaitingTriggerCount()).append(' ')
                .append(g.getStack().hasSimultaneousStackEntries());
        final StringBuilder cards = new StringBuilder();
        final StringBuilder players = new StringBuilder();
        for (Player p : g.getRegisteredPlayers()) {
            players.append(p.getId()).append(" life ").append(p.getLife()).append(" counters ").append(p.getCounters())
                    .append(" pool");
            final List<String> pool = new ArrayList<>();
            for (Mana m : p.getManaPool()) {
                pool.add(m.getColor() + "@" + (m.getSourceCard() == null ? -1 : m.getSourceCard().getId()));
            }
            Collections.sort(pool);
            players.append(pool).append(" lands ").append(p.getLandsPlayedThisTurn()).append('\n');
            for (ZoneType z : ZONES) {
                final List<Card> in = new ArrayList<>();
                for (Card c : p.getCardsIn(z)) {
                    in.add(c);
                }
                if (z != ZoneType.Library) {
                    in.sort((x, y) -> Integer.compare(x.getId(), y.getId()));
                }
                int i = 0;
                for (Card c : in) {
                    cards.append(p.getId()).append(' ').append(z).append(z == ZoneType.Library ? i++ : 0).append(' ');
                    card(cards, c);
                }
            }
        }
        final StringBuilder fight = new StringBuilder();
        final Combat cb = play.combat != null ? play.combat : g.getCombat();
        if (cb != null) {
            final List<String> lines = new ArrayList<>();
            for (Card a : cb.getAttackers()) {
                final GameEntity d = cb.getDefenderByAttacker(a);
                final List<Integer> by = new ArrayList<>();
                for (Card b : cb.getBlockers(a)) {
                    by.add(b.getId());
                }
                Collections.sort(by);
                lines.add(a.getId() + ">" + named(d) + "<" + by);
            }
            Collections.sort(lines);
            fight.append(lines);
        }
        return new String[] {stack.toString(), mana.toString(), cards.toString(), players.toString(), fight.toString()};
    }

    private static final ZoneType[] ZONES = {ZoneType.Hand, ZoneType.Library, ZoneType.Battlefield, ZoneType.Graveyard,
            ZoneType.Exile, ZoneType.Command, ZoneType.Stack, ZoneType.Merged};

    private static void card(StringBuilder sb, Card c) {
        sb.append(c.getId()).append(' ').append(c.getName()).append(' ').append(c.getCurrentStateName())
                .append(c.isTapped() ? " T" : "").append(c.isFaceDown() ? " F" : "").append(c.isSick() ? " S" : "")
                .append(" by ").append(c.getController() == null ? -1 : c.getController().getId()).append(" d")
                .append(c.getDamage()).append(' ').append(c.getCounters());
        if (c.getAttachedTo() != null) {
            sb.append(" on ").append(c.getAttachedTo().getId());
        }
        if (c.isCreature()) {
            sb.append(' ').append(c.getNetPower()).append('/').append(c.getNetToughness());
        }
        chosen(sb, c);
        sb.append('\n');
    }

    /** What a card has chosen or been given a choice of. */
    private static void chosen(StringBuilder sb, Card c) {
        if (c.hasChosenType()) {
            sb.append(" type ").append(c.getChosenType());
        }
        if (c.hasChosenType2()) {
            sb.append(" type2 ").append(c.getChosenType2());
        }
        if (c.hasChosenColor()) {
            sb.append(" color ").append(sorted(c.getChosenColors()));
        }
        if (c.hasNamedCard()) {
            sb.append(" name ").append(c.getNamedCards());
        }
        if (c.hasChosenNumber()) {
            sb.append(" number ").append(c.getChosenNumber());
        }
        if (c.hasChosenPlayer()) {
            sb.append(" player ").append(c.getChosenPlayer().getId());
        }
        if (c.hasChosenCard()) {
            sb.append(" card");
            for (Card k : c.getChosenCards()) {
                sb.append(' ').append(k.getId());
            }
        }
        if (c.getChosenDirection() != null) {
            sb.append(" direction ").append(c.getChosenDirection());
        }
        if (c.getChosenEvenOdd() != null) {
            sb.append(" parity ").append(c.getChosenEvenOdd());
        }
        if (c.getChosenMode() != null && !c.getChosenMode().isEmpty()) {
            sb.append(" mode ").append(c.getChosenMode());
        }
    }

    private static List<String> sorted(Iterable<String> of) {
        final List<String> out = new ArrayList<>();
        of.forEach(out::add);
        Collections.sort(out);
        return out;
    }

    /** What a node of an ability says, without the engine's ids, which each road hands out in its own order. */
    private static String says(SpellAbility n) {
        final String d = n.getDescription();
        return d == null ? "" : ID.matcher(d).replaceAll("").replace('\n', ' ');
    }

    private static final java.util.regex.Pattern ID = java.util.regex.Pattern.compile(" ?\\(\\d+\\)");

    private static String named(Object o) {
        if (o instanceof Card c) {
            // a spell is one target whether the engine holds it as its ability or, as the heuristic aims a few, its card
            return (c.isInZone(ZoneType.Stack) ? "s" : "c") + c.getId();
        }
        if (o instanceof Player p) {
            return "p" + p.getId();
        }
        if (o instanceof SpellAbility sa) {
            // an ability is told from another of its card by its place on the stack, counted from the bottom
            return sa.isSpell() ? "s" + sa.getHostCard().getId() : "a" + sa.getHostCard().getId() + " " + place(sa);
        }
        return String.valueOf(o);
    }

    private static int place(SpellAbility sa) {
        final MagicStack stack = sa.getHostCard().getGame().getStack();
        int i = stack.size();
        for (SpellAbilityStackInstance si : stack) {
            i--;
            if (V2Opt.unwrap(si.getSpellAbility()) == V2Opt.unwrap(sa)) {
                return i;
            }
        }
        return -1;
    }

    /** The cards and players a trigger is about, which tell two occurrences of it apart. */
    private static String about(SpellAbility root) {
        final List<String> out = new ArrayList<>();
        for (Map.Entry<AbilityKey, Object> e : root.getTriggeringObjects().entrySet()) {
            final Object v = e.getValue();
            if (v instanceof Card || v instanceof Player) {
                out.add(e.getKey() + "=" + ((GameEntity) v).getId());
            } else if (v instanceof Iterable<?> many) {
                final List<String> ids = new ArrayList<>();
                for (Object o : many) {
                    if (o instanceof Card || o instanceof Player) {
                        ids.add(String.valueOf(((GameEntity) o).getId()));
                    }
                }
                Collections.sort(ids);
                out.add(e.getKey() + "=" + ids);
            }
        }
        Collections.sort(out);
        return out.isEmpty() ? "" : " about " + out;
    }

    private static void entry(StringBuilder stack, StringBuilder mana, SpellAbility top) {
        final SpellAbility root = V2Opt.unwrap(top);
        stack.append("entry ").append(root.getHostCard().getId()).append(' ').append(root.getOptionalCosts())
                .append(' ').append(root.getAlternativeCost()).append(' ').append(root.getActivatingPlayer().getId())
                .append(about(root));
        for (SpellAbility n = root; n != null; n = n.getSubAbility()) {
            stack.append(" [").append(n.getApi()).append(" x").append(n.getXManaCostPaid());
            if (n.getApi() == null) {
                stack.append(V2Opt.trunc(String.valueOf(n)));
            }
            stack.append(' ').append(says(n));
            if (n.usesTargeting()) {
                final List<String> at = new ArrayList<>();
                for (GameObject o : n.getTargets()) {
                    at.add(named(o) + "=" + n.getTargets().getDividedValue(o));
                }
                Collections.sort(at);
                stack.append(" at ").append(at);
            }
            stack.append(']');
        }
        stack.append('\n');
        final List<String> paid = new ArrayList<>();
        for (Mana m : root.getPayingMana()) {
            paid.add(m.getColor() + "@" + (m.getSourceCard() == null ? -1 : m.getSourceCard().getId()));
        }
        Collections.sort(paid);
        mana.append(root.getHostCard().getId()).append(paid);
        final List<String> cost = new ArrayList<>();
        for (Table.Cell<String, Boolean, CardCollection> c : root.getPaidHash().cellSet()) {
            for (Card k : c.getValue()) {
                cost.add(c.getRowKey() + k.getId());
            }
        }
        Collections.sort(cost);
        mana.append(cost).append('\n');
    }
}
