package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbility;

/**
 * Prototype for the second draft of the v2 interface freeze (Anvil's
 * docs/design/v2-interface.md, "What the review found", point 1): beside an
 * option's entity and ability key, the engine's own data on the occurrence, so
 * a rule for telling two options apart can be counted on real frames before it
 * is frozen. It only reads. Off unless -Danvil.v2.occ=1, and then it adds
 * fields to an option's entry and changes nothing else.
 */
final class V2Occ {
    static final boolean ENABLED = "1".equals(System.getProperty("anvil.v2.occ"));

    private V2Occ() {
    }

    /** Appends the occurrence fields to an opts entry that is still open. */
    static void append(StringBuilder ob, SpellAbility sa) {
        if (!ENABLED || sa == null) {
            return;
        }
        int mark = ob.length();
        try {
            Card h = sa.getHostCard();
            ob.append(",\"oid\":").append(sa.getId());
            if (h != null && h.getZone() != null) {
                ob.append(",\"oz\":\"").append(h.getZone().getZoneType()).append('"');
            }
            if (sa.getCardStateName() != null) {
                ob.append(",\"st\":\"").append(sa.getCardStateName()).append('"');
            }
            StaticAbility mp = sa.getMayPlay();
            if (mp != null) {
                Card mh = mp.getHostCard();
                ob.append(",\"mp\":[").append(mh == null ? -1 : mh.getId()).append(',').append(mp.getId()).append(']');
            }
            if (sa.getAlternativeCost() != null) {
                ob.append(",\"alt\":\"").append(sa.getAlternativeCost()).append('"');
            }
            List<String> oc = new ArrayList<>();
            for (OptionalCost c : sa.getOptionalCosts()) {
                oc.add(String.valueOf(c));
            }
            if (!oc.isEmpty()) {
                Collections.sort(oc);
                ob.append(",\"oc\":").append(Obs.q(String.join("+", oc)));
            }
            if (sa.getPayCosts() != null) {
                // Cost.toString leaves the mana out of a spell's cost; every part is named here.
                StringBuilder cs = new StringBuilder(String.valueOf(sa.getPayCosts().getTotalMana()));
                for (forge.game.cost.CostPart part : sa.getPayCosts().getCostParts()) {
                    cs.append('|').append(part.getClass().getSimpleName()).append(':').append(part);
                }
                ob.append(",\"cost\":").append(Obs.q(cs.toString()));
            }
            StaticAbility gr = sa.getGrantorStatic();
            if (gr != null) {
                ob.append(",\"gr\":").append(gr.getId());
            }
            if (sa.getTrigger() != null) {
                ob.append(",\"tr\":").append(sa.getTrigger().getId());
            }
            Map<AbilityKey, Object> objs = sa.getTriggeringObjects();
            if (objs != null && !objs.isEmpty()) {
                List<String> parts = new ArrayList<>();
                for (Map.Entry<AbilityKey, Object> e : objs.entrySet()) {
                    parts.add(e.getKey() + "=" + ref(e.getValue()));
                }
                Collections.sort(parts);
                ob.append(",\"cz\":").append(Obs.q(String.join(";", parts)));
            }
        } catch (RuntimeException e) {
            ob.setLength(mark);
            ob.append(",\"oce\":").append(Obs.q(e.getClass().getSimpleName()));
        }
    }

    private static String ref(Object v) {
        if (v instanceof Card) {
            return "c" + ((Card) v).getId();
        }
        if (v instanceof Player) {
            Player p = (Player) v;
            return "p" + p.getGame().getRegisteredPlayers().indexOf(p);
        }
        if (v instanceof SpellAbilityStackInstance) {
            return "i" + ((SpellAbilityStackInstance) v).getId();
        }
        if (v instanceof SpellAbility) {
            return "s" + ((SpellAbility) v).getId();
        }
        if (v instanceof Iterable) {
            List<String> parts = new ArrayList<>();
            for (Object o : (Iterable<?>) v) {
                parts.add(ref(o));
            }
            return parts.toString();
        }
        String s = String.valueOf(v);
        return "=" + (s.length() > 40 ? s.substring(0, 40) : s);
    }
}
