package forge.ai.anvil;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.SortedMap;
import java.util.SortedSet;

import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableMap;

import com.google.common.collect.Multimap;
import com.google.common.eventbus.Subscribe;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventGameStarted;
import forge.game.event.GameEventShuffle;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.event.GameEventSpellResolved;
import forge.game.event.GameEventZone;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.StackItemView;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.game.zone.ZoneView;

/**
 * The event subscriber of the v2 frame writer (Anvil's
 * anvil/v2/contract/events.yaml): every record the engine's bus posts, but
 * the short list another record holds whole, written with its fields as the
 * engine declares them. A card is a reference the hidden-card tracker
 * completes when the event is written ({e, n, see, sg}); a player is {pi}; an
 * ability is its host's reference with the ability key; a zone is its type
 * and its seat. The bus dispatches on the posting thread, so an event's place
 * among the asks is exact.
 *
 * <p>A collection the game gives no order is written in the order of the
 * frame's own ids (interface version 5, point 9; Anvil's registry O-173): a
 * seat before a card, seats by their number and cards by their id. The engine
 * holds such a collection in a hash table, whose order follows ids that count
 * up over a worker's life, so that written as it stood one game was two
 * frames. A list the game orders is written as it stands ({@link #ordered}).
 */
final class V2Bus {
    /** events.yaml, store: false. */
    private static final Set<String> NOT_STORED = Set.of(
            "CombatChanged", "CombatUpdate", "GameFinished", "GameOutcome", "PlayerPriority", "SnapshotRestored");

    /**
     * The fields the engine declares as a list and fills from a set, each as "Kind.field":
     * CardStatsChanged.cards is copied from a hash set of the cards whose characteristics a pass of the static
     * abilities or of the state-based actions changed (GameAction.checkStaticAbilities, checkStateEffects;
     * PhaseHandler's check before priority); CombatEnded.attackers is the combat's attackers read defender by
     * defender, the defenders in a hash table's order, and CombatEnded.blockers its blockers read band by band,
     * the bands in the order of their identity hashes (Combat.getAttackers, getAllBlockers).
     */
    static final Set<String> SET_FIELDS = Set.of(
            "CardStatsChanged.cards", "CombatEnded.attackers", "CombatEnded.blockers");

    private final Game g;

    V2Bus(Game g) {
        this.g = g;
    }

    @Subscribe
    public void on(GameEvent ev) {
        String kind = ev.getClass().getSimpleName();
        kind = kind.startsWith("GameEvent") ? kind.substring(9) : kind;
        if (NOT_STORED.contains(kind)) {
            return;
        }
        if (V2Judge.on()) {
            return;         // a judged play is put back after it, and nothing of it is written or counted
        }
        if (V2Probe.on()) {
            // posted while options are listed, a cost is tested or the heuristic deliberates: no part of the game
            V2Frame.count(g, "probe_events");
            return;
        }
        int shuffled = -1;
        if (ev instanceof GameEventShuffle) {
            shuffled = seat(((GameEventShuffle) ev).player());
        }
        if (ev instanceof GameEventSpellAbilityCast) {
            shownOnStack((GameEventSpellAbilityCast) ev);
        }
        if (ev instanceof GameEventSpellResolved) {
            V2Stack.resolved(g, find(((GameEventSpellResolved) ev).spell()));
        }
        if (ev instanceof GameEventCardChangeZone) {
            GameEventCardChangeZone cz = (GameEventCardChangeZone) ev;
            if (cz.card() != null && cz.from() != null && cz.to() != null && cz.from().zoneType() == ZoneType.Library
                    && cz.to().zoneType() == ZoneType.Library) {
                V2Frame.placed(g, cz.card().getId());
            }
        }
        if (ev instanceof GameEventGameStarted) {
            V2Frame.first(g, seat(((GameEventGameStarted) ev).firstTurn()));
        }
        // the engine posts a zone's own event with the card in no zone or in two
        V2Frame.PendingEvent pe = V2Frame.event(g, kind, !(ev instanceof GameEventZone), shuffled);
        if (pe == null) {
            return;
        }
        pe.f.add("{");
        try {
            RecordComponent[] parts = ev.getClass().getRecordComponents();
            if (parts != null) {
                boolean first = true;
                for (RecordComponent part : parts) {
                    Object v = part.getAccessor().invoke(ev);
                    if (v == null) {
                        continue;
                    }
                    pe.f.add((first ? "\"" : ",\"") + part.getName() + "\":");
                    first = false;
                    value(pe.f, v, 0, SET_FIELDS.contains(kind + "." + part.getName()));
                }
            }
            if (ev instanceof GameEventSpellAbilityCast) {
                // what was cast, by the stack entry's own writer (interface version 7, point 2)
                SpellAbility sa = find(((GameEventSpellAbilityCast) ev).sa());
                if (sa != null) {
                    V2Stack.parts(g, pe.f, sa, true);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            pe.f.clear();
            pe.f.add("{");
            V2Frame.count(g, "event_error:" + kind);
        }
        pe.f.add("}");
    }

    /**
     * An ability on the stack names its card to every seat, and the engine posts no reveal for a card that is
     * still in a hand or a library when its ability goes there (rule 602.2a; an ability that puts its card onto
     * the battlefield from the hand). The card is shown to each seat that does not hold it, before the event
     * that names it is written. A spell's card has moved to the stack by now and needs none.
     */
    private void shownOnStack(GameEventSpellAbilityCast ev) {
        SpellAbility sa = find(ev.sa());
        Card host = sa == null || sa.isSpell() ? null : sa.getHostCard();
        Zone z = host == null ? null : g.getZoneOf(host);
        if (z == null || !(z.is(ZoneType.Hand) || z.is(ZoneType.Library))) {
            return;
        }
        List<Player> ps = g.getRegisteredPlayers();
        int owner = ps.indexOf(z.getPlayer());
        for (int s = 0; s < ps.size(); s++) {
            if (s != owner || !z.is(ZoneType.Hand)) {
                V2Frame.show(g, s, List.of(host), false, z.getZoneType().toString().toLowerCase(), owner, "reveal");
            }
        }
        V2Frame.count(g, "shown_on_stack");
    }

    private int seat(PlayerView pv) {
        List<Player> ps = g.getRegisteredPlayers();
        for (int i = 0; i < ps.size(); i++) {
            if (ps.get(i).getView() == pv) {
                return i;
            }
        }
        return -1;
    }

    /** The ability on the stack that this view is of, if it is still there. */
    private SpellAbility find(SpellAbilityView view) {
        try {
            for (SpellAbilityStackInstance si : g.getStack()) {
                SpellAbility sa = si.getSpellAbility();
                if (sa != null && sa.getView() == view) {
                    return sa;
                }
            }
        } catch (RuntimeException ignored) {
        }
        return null;
    }

    /** Whether the game gives a collection's members an order: a list, and a set or a map of a class that keeps
     *  one. Any other is a hash table's, and is written in the order of the frame's own ids. */
    private static boolean ordered(Object v) {
        if (v instanceof Map) {
            return v instanceof SortedMap || v instanceof LinkedHashMap || v instanceof ImmutableMap
                    || v instanceof EnumMap;
        }
        return v instanceof List || v instanceof SortedSet || v instanceof LinkedHashSet
                || v instanceof ImmutableCollection || !(v instanceof Collection);
    }

    /** One member of a collection as it will be written, with what it is ordered by where the game gives no
     *  order: a seat (0) before a card (1) before anything else (2), then the seat's number or the card's id,
     *  then its written text. */
    private static final class Member implements Comparable<Member> {
        final List<Object> f = new ArrayList<>();
        int rank = 2;
        long id;
        private String text;

        String text() {
            if (text == null) {
                StringBuilder sb = new StringBuilder();
                for (Object o : f) {
                    sb.append(o);
                }
                text = sb.toString();
            }
            return text;
        }

        @Override
        public int compareTo(Member o) {
            if (rank != o.rank) {
                return Integer.compare(rank, o.rank);
            }
            if (id != o.id) {
                return Long.compare(id, o.id);
            }
            return text().compareTo(o.text());
        }
    }

    /** What a member is ordered by: the member itself, or a map entry's key. */
    private void orderBy(Member m, Object v) {
        if (v instanceof PlayerView) {
            m.rank = 0;
            m.id = seat((PlayerView) v);
        } else if (v instanceof CardView) {
            m.rank = 1;
            m.id = ((CardView) v).getId();
        } else if (v instanceof Enum) {
            m.id = ((Enum<?>) v).ordinal();
        } else if (v instanceof Number) {
            m.id = ((Number) v).longValue();
        }
    }

    private void members(List<Object> f, List<Member> members, boolean sort) {
        if (sort) {
            members.sort(null);
        }
        f.add("[");
        boolean first = true;
        for (Member m : members) {
            if (!first) {
                f.add(",");
            }
            first = false;
            f.addAll(m.f);
        }
        f.add("]");
    }

    /** `set`: the field is one the engine fills from a set, whatever its class ({@link #SET_FIELDS}). */
    private void value(List<Object> f, Object v, int depth, boolean set) {
        if (v == null) {
            f.add("null");
        } else if (v instanceof CardView) {
            f.add(V2Frame.late(g, ((CardView) v).getId(), null));
        } else if (v instanceof PlayerView) {
            f.add("{\"pi\":" + seat((PlayerView) v) + "}");
        } else if (v instanceof SpellAbilityView) {
            SpellAbilityView sv = (SpellAbilityView) v;
            SpellAbility sa = find(sv);
            String k = sa == null ? null : V2Opt.key(g, sa);
            Object more = k == null ? null : V2Frame.lateKey(g, V2Opt.hostOf(sa), k);
            if (sv.getHostCard() != null) {
                f.add(V2Frame.late(g, sv.getHostCard().getId(), more));
            } else {
                f.add(k == null ? "{}" : "{\"ak\":\"" + k + "\"}");
            }
        } else if (v instanceof StackItemView) {
            StackItemView iv = (StackItemView) v;
            if (iv.getSourceCard() != null) {
                f.add(V2Frame.late(g, iv.getSourceCard().getId(), null));
            } else {
                f.add("{}");
            }
        } else if (v instanceof ZoneView) {
            ZoneView z = (ZoneView) v;
            f.add("{\"z\":" + Obs.q(String.valueOf(z.zoneType()).toLowerCase())
                    + (z.player() != null ? ",\"pi\":" + seat(z.player()) : "") + "}");
        } else if (v instanceof Number || v instanceof Boolean) {
            f.add(String.valueOf(v));
        } else if (v instanceof Enum || v instanceof CharSequence) {
            f.add(Obs.q(V2Opt.trunc(String.valueOf(v))));
        } else if (v instanceof Multimap && depth < 2) {
            // a multimap's keys are a hash table's in every one the engine posts (HashMultimap; ArrayListMultimap
            // too), so they are always put in order; a key's values are a set or a list, and are taken as such
            value(f, ((Multimap<?, ?>) v).asMap(), depth, true);
        } else if (v instanceof Map && depth < 2) {
            List<Member> members = new ArrayList<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                Member m = new Member();
                orderBy(m, e.getKey());
                m.f.add("[");
                value(m.f, e.getKey(), depth + 1, false);
                m.f.add(",");
                value(m.f, e.getValue(), depth + 1, false);
                m.f.add("]");
                members.add(m);
            }
            members(f, members, set || !ordered(v));
        } else if (v instanceof Iterable && depth < 3) {
            List<Member> members = new ArrayList<>();
            for (Object o : (Iterable<?>) v) {
                Member m = new Member();
                orderBy(m, o);
                value(m.f, o, depth + 1, false);
                members.add(m);
            }
            members(f, members, set || !ordered(v));
        } else if (v instanceof Collection) {
            f.add("[]");
        } else if (v instanceof forge.game.card.CounterType) {
            f.add(Obs.q(((forge.game.card.CounterType) v).getName()));
        } else {
            // an engine object with no rule: its class only, never its text
            f.add("{\"o\":" + Obs.q(v.getClass().getSimpleName()) + "}");
            V2Frame.count(g, "event_object:" + v.getClass().getSimpleName());
        }
    }
}
