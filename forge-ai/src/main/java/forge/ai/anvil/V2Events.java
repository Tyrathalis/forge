package forge.ai.anvil;

import java.lang.reflect.RecordComponent;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import com.google.common.collect.Multimap;
import com.google.common.eventbus.Subscribe;

import forge.game.Game;
import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.trackable.TrackableObject;

/**
 * Prototype for the second draft of the v2 interface freeze (Anvil's
 * docs/design/v2-interface.md, "What the review found", points 5 and 7): one
 * subscriber that writes every record the engine's event bus posts into the
 * game's frame, with each field as a reference, so the event list can be
 * checked against real games before it is frozen. It only reads. Off unless
 * -Danvil.v2.ev=1. The bus dispatches on the posting thread, so a record's
 * place in the frame is exact against the asks around it.
 */
final class V2Events {
    static final boolean ENABLED = "1".equals(System.getProperty("anvil.v2.ev"));

    private final Game g;
    private long count;

    V2Events(Game g) {
        this.g = g;
    }

    @Subscribe
    public void on(GameEvent ev) {
        StringBuilder f = new StringBuilder(128);
        f.append('{');
        try {
            RecordComponent[] parts = ev.getClass().getRecordComponents();
            if (parts != null) {
                boolean first = true;
                for (RecordComponent part : parts) {
                    if (!first) {
                        f.append(',');
                    }
                    first = false;
                    f.append('"').append(part.getName()).append("\":");
                    ref(f, part.getAccessor().invoke(ev), 0);
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            f.setLength(0);
            f.append("{\"err\":").append(Obs.q(e.getClass().getSimpleName()));
        }
        f.append('}');
        String kind = ev.getClass().getSimpleName();
        Obs.ev(g, kind.startsWith("GameEvent") ? kind.substring(9) : kind, count++, f);
    }

    private void ref(StringBuilder f, Object v, int depth) {
        if (v == null) {
            f.append("null");
        } else if (v instanceof CardView) {
            f.append("{\"e\":").append(((CardView) v).getId()).append('}');
        } else if (v instanceof PlayerView) {
            int seat = -1;
            List<Player> ps = g.getRegisteredPlayers();
            for (int i = 0; i < ps.size(); i++) {
                if (ps.get(i).getView() == v) {
                    seat = i;
                    break;
                }
            }
            f.append("{\"pi\":").append(seat).append('}');
        } else if (v instanceof TrackableObject) {
            f.append("{\"v\":\"").append(v.getClass().getSimpleName()).append("\",\"id\":")
                    .append(((TrackableObject) v).getId()).append('}');
        } else if (v instanceof Number || v instanceof Boolean) {
            f.append(v);
        } else if (v instanceof Enum || v instanceof CharSequence) {
            String s = String.valueOf(v);
            f.append(Obs.q(s.length() > 120 ? s.substring(0, 120) : s));
        } else if (v instanceof Multimap && depth < 2) {
            ref(f, ((Multimap<?, ?>) v).asMap(), depth);
        } else if (v instanceof Map && depth < 2) {
            f.append('[');
            boolean first = true;
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                if (!first) {
                    f.append(',');
                }
                first = false;
                f.append('[');
                ref(f, e.getKey(), depth + 1);
                f.append(',');
                ref(f, e.getValue(), depth + 1);
                f.append(']');
            }
            f.append(']');
        } else if (v instanceof Collection && depth < 3) {
            f.append('[');
            boolean first = true;
            for (Object o : (Collection<?>) v) {
                if (!first) {
                    f.append(',');
                }
                first = false;
                ref(f, o, depth + 1);
            }
            f.append(']');
        } else {
            String s = String.valueOf(v);
            f.append("{\"o\":\"").append(v.getClass().getSimpleName()).append("\",\"s\":")
                    .append(Obs.q(s.length() > 80 ? s.substring(0, 80) : s)).append('}');
        }
    }
}
