package forge.ai.anvil;

import java.lang.reflect.RecordComponent;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.google.common.collect.Multimap;
import com.google.common.eventbus.Subscribe;

import forge.game.Game;
import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.event.GameEventShuffle;
import forge.game.event.GameEventZone;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.StackItemView;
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
 */
final class V2Bus {
    /** events.yaml, store: false. */
    private static final Set<String> NOT_STORED = Set.of(
            "CombatChanged", "CombatUpdate", "GameFinished", "GameOutcome", "PlayerPriority", "SnapshotRestored");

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
        if (V2Probe.on()) {
            // posted while options are listed, a cost is tested or the heuristic deliberates: no part of the game
            V2Frame.count(g, "probe_events");
            return;
        }
        int shuffled = -1;
        if (ev instanceof GameEventShuffle) {
            shuffled = seat(((GameEventShuffle) ev).player());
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
                    value(pe.f, v, 0);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            pe.f.clear();
            pe.f.add("{");
            V2Frame.count(g, "event_error:" + kind);
        }
        pe.f.add("}");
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

    private void value(List<Object> f, Object v, int depth) {
        if (v == null) {
            f.add("null");
        } else if (v instanceof CardView) {
            f.add(((CardView) v).getId());
        } else if (v instanceof PlayerView) {
            f.add("{\"pi\":" + seat((PlayerView) v) + "}");
        } else if (v instanceof SpellAbilityView) {
            SpellAbilityView sv = (SpellAbilityView) v;
            SpellAbility sa = find(sv);
            String k = sa == null ? null : V2Opt.key(g, sa);
            String more = k == null ? null : ",\"ak\":\"" + k + "\"";
            if (sv.getHostCard() != null) {
                f.add(new Object[] {sv.getHostCard().getId(), more});
            } else {
                f.add(k == null ? "{}" : "{\"ak\":\"" + k + "\"}");
            }
        } else if (v instanceof StackItemView) {
            StackItemView iv = (StackItemView) v;
            if (iv.getSourceCard() != null) {
                f.add(new Object[] {iv.getSourceCard().getId(), null});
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
            value(f, ((Multimap<?, ?>) v).asMap(), depth);
        } else if (v instanceof Map && depth < 2) {
            f.add("[");
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                f.add(first ? "[" : ",[");
                first = false;
                value(f, e.getKey(), depth + 1);
                f.add(",");
                value(f, e.getValue(), depth + 1);
                f.add("]");
            }
            f.add("]");
        } else if (v instanceof Iterable && depth < 3) {
            f.add("[");
            boolean first = true;
            for (Object o : (Iterable<?>) v) {
                if (!first) {
                    f.add(",");
                }
                first = false;
                value(f, o, depth + 1);
            }
            f.add("]");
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
