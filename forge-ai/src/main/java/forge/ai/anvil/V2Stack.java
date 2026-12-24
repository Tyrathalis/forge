package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.keyword.Keyword;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;

/**
 * What stands on the stack, as the table saw it announced (Anvil's docs/design/v2-interface.md, interface version 7,
 * point 2): the instantiated ability's nodes with their targets, the X, the mana spent and the occurrence. One writer
 * serves the observation's stack entry and the cast's event, so the two cannot differ.
 *
 * <p>All of it is public but for a face-down spell's, whose modes, targets, X, payment and way of casting would each
 * say something of the face: such a spell has its root alone, under the key every face-down card's abilities share
 * (V2Frame.FACE_DOWN_CANON). An ability of a face-down permanent keeps its targets, which are announced to the
 * table, under that same key.
 */
final class V2Stack {
    private V2Stack() {
    }

    /** Adds the fields to `out`, each after a comma. It only reads. */
    static void parts(Game g, List<Object> out, SpellAbility sa0) {
        final SpellAbility sa = V2Opt.unwrap(sa0);
        final boolean hidden = V2Frame.hidden(g, sa.getHostCard());
        final String faceDown = hidden ? V2Frame.faceDownKey(g) : null;
        final boolean rootAlone = hidden && sa.isSpell();
        final List<SpellAbilityStackInstance> stack = new ArrayList<>();
        for (SpellAbilityStackInstance si : g.getStack()) {
            stack.add(si);
        }
        out.add(",\"nodes\":[");
        int links = 0;
        for (SpellAbility s = sa; s != null && links < 64; s = rootAlone ? null : s.getSubAbility(), links++) {
            final List<Object> targets = rootAlone ? List.of() : targets(g, stack, s);
            final boolean mode = !hidden && s.hasSVar("CharmOrder");
            if (s != sa && targets.isEmpty() && !mode) {
                continue;       // a part with nothing chosen for it: its text is the root's or its mode's
            }
            final String key = hidden ? faceDown : V2Opt.key(g, s);
            out.add((s == sa ? "" : ",") + "{\"ak\":\"" + (key == null ? "0000000000000000" : key) + '"');
            out.addAll(targets);
            out.add("}");
        }
        out.add("]");
        if (hidden) {
            return;
        }
        if (sa.getXManaCostPaid() != null) {
            out.add(",\"x\":" + sa.getXManaCostPaid());
        }
        paid(out, sa);
        final List<Object> occ = new ArrayList<>();
        V2Opt.occurrence(g, occ, sa0, times(sa));
        if (!occ.isEmpty()) {
            occ.set(0, ((String) occ.get(0)).substring(1));
            out.add(",\"occ\":{");
            out.addAll(occ);
            out.add("}");
        }
    }

    /** A node's targets in the order chosen, and beside them each one's share of a divided amount. */
    private static List<Object> targets(Game g, List<SpellAbilityStackInstance> stack, SpellAbility s) {
        final List<Object> tgt = new ArrayList<>();
        final StringBuilder div = new StringBuilder();
        if (s.getTargets() == null || s.getTargets().isEmpty()) {
            return tgt;
        }
        final boolean divided = s.isDividedAsYouChoose();
        for (forge.game.GameObject t : s.getTargets()) {
            final Object ref;
            if (t instanceof Card) {
                ref = V2Frame.late(g, ((Card) t).getId(), null);
            } else if (t instanceof Player) {
                ref = "{\"pi\":" + g.getRegisteredPlayers().indexOf(t) + "}";
            } else if (t instanceof SpellAbility) {
                // a spell or an ability on the stack: its host and its place from the bottom
                final int at = V2Snap.stackPlace(stack, (SpellAbility) t);
                if (at < 0) {
                    V2Frame.count(g, "stack_target_gone");      // it has left the stack: nothing to name
                    continue;
                }
                ref = "{\"e\":" + V2Snap.stackHost(stack.get(stack.size() - 1 - at)) + ",\"ns\":\"stack\",\"at\":" + at
                        + "}";
            } else {
                continue;
            }
            tgt.add(tgt.isEmpty() ? ",\"tgt\":[" : ",");
            tgt.add(ref);
            if (divided) {
                final Integer share = s.getTargets().getDividedValue(t);
                div.append(div.length() == 0 ? ",\"div\":[" : ",").append(share == null ? 0 : share);
            }
        }
        if (!tgt.isEmpty()) {
            tgt.add("]" + (div.length() == 0 ? "" : div + "]"));
        }
        return tgt;
    }

    /** The mana spent on it, by the keys of a player's pool. */
    private static void paid(List<Object> out, SpellAbility sa) {
        final int[] n = new int[V2Snap.MANA_KEYS.length];
        for (Mana m : sa.getPayingMana()) {
            n[V2Snap.manaKey(m.getColor())]++;
        }
        final StringBuilder sb = new StringBuilder();
        for (int i = 0; i < n.length; i++) {
            if (n[i] > 0) {
                sb.append(sb.length() == 0 ? "" : ",").append('"').append(V2Snap.MANA_KEYS[i]).append("\":").append(n[i]);
            }
        }
        if (sb.length() > 0) {
            out.add(",\"paid\":{" + sb + "}");
        }
    }

    /** The optional costs the engine holds as a keyword's amount, each by its name once for each time it was paid
     *  (Multikicker, Replicate, Squad). The amount of Casualty and of Harmonize is a creature's power, and such a
     *  cost was paid once. */
    private static List<String> times(SpellAbility sa) {
        final List<String> out = new ArrayList<>();
        for (Keyword k : sa.getOptionalKeywords()) {
            final int amount = sa.getOptionalKeywordAmount(k);
            final int times = k == Keyword.CASUALTY || k == Keyword.HARMONIZE ? Math.min(1, amount) : amount;
            for (int i = 0; i < times; i++) {
                out.add(k.toString());
            }
        }
        return out;
    }
}
