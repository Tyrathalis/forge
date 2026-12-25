package forge.ai.anvil;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.keyword.Keyword;
import forge.game.player.Player;

/**
 * The model's seat divides combat damage as a person does (Anvil's docs/design/v2-interface.md): one number ask for
 * each recipient but the last, whose ranges are the rules a person's dialog enforces (forge-gui's
 * {@code VAssignCombatDamage}). The last recipient takes what is left, so every answer is a legal division.
 *
 * Without an order of blockers (the engine's default) the damage is divided freely among the blockers, and a
 * trampler's defender takes damage only when every blocker is assigned lethal damage: the defender is asked
 * first, and a number above none then raises each blocker's least to its lethal damage. With the engine's legacy
 * order a blocker takes its lethal damage, or all that is left, before the next takes any. A creature that
 * divides its damage as its controller chooses divides it among all of them freely.
 */
final class V2Damage {
    static final String CB = "assignCombatDamage(Card,CardCollectionView,CardCollectionView,int,GameEntity,boolean)";
    private static final String DIVIDE = "You may assign CARDNAME's combat damage divided as you choose among "
            + "defending player and/or any number of creatures they control.";

    private V2Damage() {
    }

    /** The damage that kills a recipient, as the person's dialog counts it. */
    private static int lethal(Card attacker, Card c) {
        int n = Math.max(0, c.getLethalDamage());
        if (c.isPlaneswalker()) {
            n = c.getCurrentLoyalty();
        } else if (c.isBattle()) {
            n = c.getCurrentDefense();
        } else if (attacker.hasKeyword(Keyword.DEATHTOUCH)) {
            n = Math.min(n, 1);
        }
        return Math.max(0, n);
    }

    /** Where a number of the walk comes from: the seat's answer, or the heuristic's division read back. */
    private interface Numbers {
        /** The damage for `to` (null: the defender), which the rule holds between `lo` and `hi`. */
        int get(Card to, int lo, int hi);
    }

    /** The heuristic's division breaks the rule the asks state: it is no answer of theirs. */
    private static final class Outside extends RuntimeException {
        private static final long serialVersionUID = 1L;

        Outside() {
            super(null, null, false, false);
        }
    }

    /** Whether the division is a choice at all, by a person's controller's test. */
    private static boolean chosen(Card attacker, CardCollectionView blockers, GameEntity defender,
            boolean overrideOrder) {
        final boolean trample = defender != null && attacker.hasKeyword(Keyword.TRAMPLE);
        final boolean divide = attacker.hasKeyword(DIVIDE) && overrideOrder && !blockers.isEmpty();
        return trample || blockers.size() > 1 || divide
                || (attacker.hasKeyword("Trample:Planeswalker") && defender instanceof Card);
    }

    /** The walk: each recipient's range by the rule, in the order the asks are put. */
    private static Map<Card, Integer> walk(Card attacker, CardCollectionView blockers, int damage,
            GameEntity defender, boolean overrideOrder, Numbers numbers) {
        final Map<Card, Integer> map = new LinkedHashMap<>();
        final boolean trample = defender != null && attacker.hasKeyword(Keyword.TRAMPLE);
        final boolean divide = attacker.hasKeyword(DIVIDE) && overrideOrder && !blockers.isEmpty();
        final List<Card> to = new ArrayList<>();
        for (Card b : blockers) {
            to.add(b);
        }
        final boolean toDefender = defender != null && (trample || divide);
        final int[] lethal = new int[to.size()];
        int all = 0;
        for (int i = 0; i < lethal.length; i++) {
            lethal[i] = lethal(attacker, to.get(i));
            all += lethal[i];
        }
        int left = damage;
        boolean each = false;       // every blocker takes its lethal damage at the least
        if (toDefender && !divide && overrideOrder) {
            // free among the blockers: the defender takes none unless all of them are assigned lethal
            final int d = numbers.get(null, 0, Math.max(0, damage - all));
            map.put(null, d);
            left -= d;
            each = d > 0;
        }
        final boolean ordered = !overrideOrder;
        final boolean defenderLast = toDefender && (divide || ordered);
        final int n = to.size();
        for (int i = 0; i < n; i++) {
            final boolean last = i == n - 1 && !defenderLast;
            int after = 0;
            for (int j = i + 1; each && j < n; j++) {
                after += lethal[j];
            }
            final int lo = each ? lethal[i] : ordered ? Math.min(lethal[i], left) : 0;
            final int hi = left - after;
            final int x = last ? left : numbers.get(to.get(i), Math.min(lo, hi), hi);
            map.put(to.get(i), x);
            left -= x;
        }
        if (defenderLast) {
            map.put(null, left);
        }
        return map;
    }

    private static V2Ask ask(V2Asks asks, Card attacker, Card to, GameEntity defender, int lo, int hi) {
        final V2Ask a = V2Ask.number(CB, lo, hi);
        a.step = "amount";
        a.host = attacker;
        a.subj = to != null ? "{\"e\":" + to.getId() + "}"
                : defender instanceof Player ? "{\"pi\":" + asks.seat((Player) defender) + "}"
                : defender instanceof Card ? "{\"e\":" + ((Card) defender).getId() + "}" : null;
        return a;
    }

    /** The model's seat: each number is its answer. */
    static Map<Card, Integer> assign(V2Asks asks, Card attacker, CardCollectionView blockers, int damage,
            GameEntity defender, boolean overrideOrder, Supplier<Map<Card, Integer>> stock) {
        if (!chosen(attacker, blockers, defender, overrideOrder)) {
            final Map<Card, Integer> map = new LinkedHashMap<>();
            map.put(blockers.isEmpty() ? null : blockers.get(0), damage);
            return map;
        }
        try (V2Asks.Call call = asks.call(CB)) {
            try {
                return walk(attacker, blockers, damage, defender, overrideOrder,
                        (to, lo, hi) -> hi <= lo ? lo : asks.stepNumber(ask(asks, attacker, to, defender, lo, hi)));
            } catch (V2Asks.StepFault e) {
                asks.redo(call, "fault:" + (e.why == null ? "record" : e.why));
                return V2Pay.fault(asks, CB, e, stock);
            }
        }
    }

    /** A recorded seat: the heuristic divides, and its division is written as the answers the model's seat
     *  would have given, where it keeps the rule the asks state. Where it does not, nothing is written and the
     *  division is counted unrepresented. */
    static Map<Card, Integer> record(V2Asks asks, Card attacker, CardCollectionView blockers, int damage,
            GameEntity defender, boolean overrideOrder, Supplier<Map<Card, Integer>> stock) {
        final String obs = asks.obs();
        final Map<Card, Integer> r = stock.get();
        if (r == null || !chosen(attacker, blockers, defender, overrideOrder)) {
            return r;
        }
        final List<V2Ask> rows = new ArrayList<>();
        final List<Integer> answers = new ArrayList<>();
        try {
            final Map<Card, Integer> same = walk(attacker, blockers, damage, defender, overrideOrder, (to, lo, hi) -> {
                final int x = r.getOrDefault(to, 0);
                if (x < lo || x > hi) {
                    throw new Outside();
                }
                if (hi > lo) {
                    rows.add(ask(asks, attacker, to, defender, lo, hi));
                    answers.add(x);
                }
                return x;
            });
            for (Map.Entry<Card, Integer> e : same.entrySet()) {
                if (r.getOrDefault(e.getKey(), 0) != e.getValue().intValue()) {
                    throw new Outside();
                }
            }
        } catch (Outside e) {
            asks.count("unrepresented:" + CB);
            return r;
        }
        try (V2Asks.Call call = asks.call(CB)) {
            for (int i = 0; i < rows.size(); i++) {
                rows.get(i).obs = i == 0 ? obs : null;
                asks.recorded(rows.get(i), answers.get(i));
            }
        }
        return r;
    }
}
