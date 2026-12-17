package forge.ai.anvil;

import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.SortedMap;
import java.util.SortedSet;

import com.google.common.collect.ImmutableCollection;
import com.google.common.collect.ImmutableMap;

import com.google.common.collect.Multimap;
import com.google.common.eventbus.Subscribe;

import forge.game.Game;
import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.trackable.TrackableObject;

/**
 * The event subscriber of v2's store (Anvil's docs/design/v2-contracts.md, 3.2): it writes every record
 * the game's event bus posts into the game's frame as an "ev" record, each field as a reference. It only
 * reads. Off unless -Danvil.v2.ev=1. The bus dispatches on the posting thread, so a record's place in the
 * frame is exact against the asks around it.
 *
 * A record names engine ids and is not yet what a seat may read: which seats see each identity is the
 * hidden-card tracker's to add (v2-interface.md). A collection with no order of its own is written in the
 * order of its written members, so that one game is one frame.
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
            List<String> parts = new ArrayList<>();
            for (Map.Entry<?, ?> e : ((Map<?, ?>) v).entrySet()) {
                StringBuilder one = new StringBuilder("[");
                ref(one, e.getKey(), depth + 1);
                one.append(',');
                ref(one, e.getValue(), depth + 1);
                parts.add(one.append(']').toString());
            }
            if (!(v instanceof SortedMap || v instanceof LinkedHashMap || v instanceof ImmutableMap)) {
                Collections.sort(parts);
            }
            f.append('[').append(String.join(",", parts)).append(']');
        } else if (v instanceof Collection && depth < 3) {
            List<String> parts = new ArrayList<>();
            for (Object o : (Collection<?>) v) {
                StringBuilder one = new StringBuilder();
                ref(one, o, depth + 1);
                parts.add(one.toString());
            }
            if (!(v instanceof List || v instanceof SortedSet || v instanceof LinkedHashSet
                    || v instanceof ImmutableCollection)) {
                Collections.sort(parts);
            }
            f.append('[').append(String.join(",", parts)).append(']');
        } else {
            // an object that prints its identity hash would make one game two frames
            String s = String.valueOf(v).replaceAll("@[0-9a-f]{1,8}\\b", "@");
            f.append("{\"o\":\"").append(v.getClass().getSimpleName()).append("\",\"s\":")
                    .append(Obs.q(s.length() > 80 ? s.substring(0, 80) : s)).append('}');
        }
    }
}
