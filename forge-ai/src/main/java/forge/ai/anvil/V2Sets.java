package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.keyword.Keyword;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/**
 * What lowers a cost of the model's seat before its mana is paid, each a set of cards the seat chooses (Anvil's
 * docs/design/v2-interface.md): convoke, improvise and waterbend, which tap them, and delve, which exiles them.
 */
final class V2Sets {
    static final String CONVOKE =
            "chooseCardsForConvokeOrImprovise(SpellAbility,ManaCost,CardCollectionView,boolean,boolean,Integer)";
    static final String DELVE = "chooseCardsToDelve(int,CardCollection)";

    private V2Sets() {
    }

    /**
     * Convoke, improvise and waterbend: a set of the cards that may be tapped, each then paying the part its colour
     * pays (a card of several colours the cost still takes is asked which, as a person is). A card whose colour pays
     * nothing that is left is not tapped.
     *
     * <p>A card is offered only while some completion of the payment holds it: some set that holds it leaves the rest
     * of the cost payable by the bound, the keywords asked after it counted. The least and the most the set may hold
     * are those of such sets, and the ask carries what the cost needs before the set ({@code need}). A set answered
     * that strands the cost (Whir of Invention with both Sky Diamonds tapped for improvise, so that {U}{U}{U} is left
     * to two Islands) is refused at the ask ({@link #strands}): the set is excluded and the ask is put again, and where
     * no set is left the action it is part of is undone. Where the bound cannot read the board every card is offered.
     */
    static Map<Card, ManaCostShard> convoke(V2Controller seat, V2Asks asks, SpellAbility sa, ManaCost manaCost,
            CardCollectionView untapped, boolean artifacts, boolean creatures, Integer maxReduction,
            Supplier<Map<Card, ManaCostShard>> stock) {
        final List<Card> can = new ArrayList<>();
        for (Card c : untapped) {
            can.add(c);
        }
        can.sort((x, y) -> Integer.compare(x.getId(), y.getId()));
        int max = Math.min(manaCost.getCMC(), can.size());
        if (maxReduction != null) {
            max = Math.min(max, maxReduction);
        }
        final Game g = seat.getGame();
        final Player p = seat.getPlayer();
        final Card host = sa.getHostCard();
        final int stage = artifacts && creatures ? V2Check.WATERBENT : artifacts ? V2Check.IMPROVISED
                : sa.isSpell() && host != null && host.hasKeyword(Keyword.CONVOKE)
                        ? V2Check.CONVOKED : V2Check.TAPPED_FOR_MANA;
        final int most = max;
        final boolean collect = V2Judge.collecting();
        final Sets read = V2Judge.free() && !collect ? null : V2Opt.quiet(g, "set_bound",
                () -> sets(g, p, sa, manaCost, can, artifacts, most, stage));
        if (V2Judge.plant("set") && read != null && !read.none() && read.hi > read.lo) {
            read.hi--;          // a planted unsound bound: one card fewer
        }
        if (V2Judge.plant("member") && read != null && read.members.size() > 1) {
            read.members.remove(0);     // planted: a card some completion holds is not offered
        }
        if (V2Judge.plant("none") && read != null) {
            read.members.clear();       // planted: no set leaves the cost payable
            read.lo = Integer.MAX_VALUE;
            read.hi = -1;
        }
        final Sets sets = V2Judge.free() ? null : read;     // the audit of the cuts reads it and does not apply it
        List<Card> offered = can;
        int lo = 0;
        int hi = max;
        if (sets != null) {
            if (sets.none()) {
                // no set leaves the cost payable: the payment cannot be completed from here
                asks.count("set_none:" + (artifacts && creatures ? "waterbend" : artifacts ? "improvise" : "convoke"));
                if (seat.marked()) {
                    seat.refuse("set_none");
                }
            } else {
                offered = sets.members;
                lo = sets.lo;
                hi = sets.hi;
                asks.count("set_bound");
            }
        } else if (!V2Judge.free()) {
            asks.count("set_unbound");
        }
        final Map<Card, ManaCostShard> out = new LinkedHashMap<>();
        List<Card> chosen = null;
        // A set that strands the cost is refused at the ask: it is excluded and the ask is put again, without an undo.
        // Where no set is left, or the re-asks run out, the action is refused.
        try (V2Asks.Scope sc = asks.excl()) {
            for (int tries = 0; ; tries++) {
                sc.ex.begin();
                try (V2Asks.Call call = asks.call(CONVOKE, tries)) {
                    try {
                        chosen = asks.set(CONVOKE, null, tries == 0 ? asks.obs() : null, offered, lo, hi, sa, null,
                                false, V2Pay.need(new ManaCostBeingPaid(manaCost)), V2Asks.<List<Card>>noStock());
                    } catch (V2Asks.StepFault e) {
                        return V2Pay.fault(asks, CONVOKE, e, stock);
                    }
                    // A set is applied, and its members' colours asked, in the order the set was offered, which is the
                    // order its exclusion records
                    final List<Card> order = offered;
                    chosen = new ArrayList<>(chosen);
                    chosen.sort(Comparator.comparingInt(order::indexOf));
                    // A member that would pay nothing is not tapped, so such a set is not the set applied: it is
                    // refused at the ask as a stranding set is (O-195). The order it is applied in is the offer's where
                    // every card pays in that order and the rest can be paid, else one in which they do (O-201:
                    // {R/G}{G}{G/W} by two Bears and then a Goblin).
                    final List<Card> applied = applied(g, p, sa, manaCost, chosen, artifacts, stage);
                    final boolean idle = applied == null || V2Judge.plant("idle") && chosen.size() > 1;
                    if (!idle) {
                        chosen = applied;
                    }
                    if (!idle && (sets == null || sets.none()
                            || !strands(g, p, sa, manaCost, chosen, artifacts, stage))) {
                        if (collect && read != null && !idle) {
                            final String kind = read.none() ? "set_none"
                                    : !read.members.containsAll(chosen) ? "set_member"
                                    : chosen.size() < read.lo || chosen.size() > read.hi ? "set_size"
                                    : strands(g, p, sa, manaCost, chosen, artifacts, stage) ? "set_strands" : null;
                            if (kind != null) {
                                V2Judge.cut(kind + ":" + chosen + " of " + read.members + " " + read.lo + ".." + read.hi
                                        + " for " + host);
                            }
                        }
                        break;
                    }
                    asks.count(idle ? "set_idle" : "set_strands");
                    if (!seat.marked()) {
                        break;      // no action to undo: the set stands as chosen
                    }
                    if (asks.refusedIn(sc, CONVOKE, tries >= V2Asks.REASKS) || tries >= V2Asks.REASKS) {
                        seat.refuse("set_strands");     // the action's undo closes the call
                    }
                    asks.redo(call, "refused");
                }
            }
        }
        final ManaCostBeingPaid left = new ManaCostBeingPaid(manaCost);
        for (int i = 0; i < chosen.size(); i++) {
            final Card c = chosen.get(i);
            byte color;
            if (artifacts) {
                color = ManaCostShard.COLORLESS.getColorMask();
            } else {
                ColorSet colors = c.getColor();
                if (colors.isMulticolor()) {
                    // the colours that leave every later member something to pay (O-195)
                    byte keep = 0;
                    for (MagicColor.Color col : ColorSet.fromMask(colors.getColor() & left.getUnpaidColors())) {
                        final byte one = col.getColorMask();
                        final ManaCostBeingPaid after = new ManaCostBeingPaid(left);
                        if (after.payManaViaConvoke(one) != null
                                && everyMemberPays(chosen, i + 1, after, false)) {
                            keep |= one;
                        }
                    }
                    // as colourless it pays a generic part alone, so where none is left, or a later member needs it,
                    // that is no option
                    final ManaCostBeingPaid after = new ManaCostBeingPaid(left);
                    final boolean plain = after.payManaViaConvoke((byte) 0) != null
                            && everyMemberPays(chosen, i + 1, after, false);
                    final byte unpaid = (byte) (colors.getColor() & left.getUnpaidColors());
                    if (keep == 0 && !plain) {
                        keep = unpaid;          // no colour leaves the later members a part: the order's own refusal
                    }
                    final boolean asked = Integer.bitCount(unpaid & 0xff) > 1
                            && Integer.bitCount(keep & 0xff) + (plain ? 1 : 0) > 1;
                    colors = ColorSet.fromMask(keep);
                    color = asked ? seat.convokeColor(c, colors, plain) : keep;
                } else {
                    color = colors.getColor();
                }
            }
            final ManaCostShard shard = left.payManaViaConvoke(color);
            if (shard == null) {
                asks.count("convoke_pays_nothing");
                continue;
            }
            out.put(c, shard);
        }
        return out;
    }

    /** The colours a card tapped for convoke or improvise may pay as, by what is left of the cost: a card of one
     *  colour pays that colour or a generic part, a card of several is asked which of those still unpaid, or none
     *  (a generic part), and where none or one of its colours is left it is not asked. */
    private static List<Byte> colours(Card c, ManaCostBeingPaid left, boolean artifacts) {
        final List<Byte> colours = new ArrayList<>();
        if (artifacts) {
            colours.add(ManaCostShard.COLORLESS.getColorMask());
        } else {
            ColorSet colors = c.getColor();
            if (colors.isMulticolor()) {
                colors = ColorSet.fromMask(colors.getColor() & left.getUnpaidColors());
            }
            if (colors.isMulticolor()) {
                for (final byte one : MagicColor.WUBRG) {
                    if (colors.hasAnyColor(one)) {
                        colours.add(one);
                    }
                }
                colours.add((byte) 0);
            } else {
                colours.add(colors.getColor());
            }
        }
        return colours;
    }

    /** Whether the members of `set` from `from` on can each pay a part of `left`, applied in the set's order as the
     *  engine applies a convoke or an improvise. */
    static boolean everyMemberPays(List<Card> set, int from, ManaCostBeingPaid left, boolean artifacts) {
        if (from >= set.size()) {
            return true;
        }
        for (final byte one : colours(set.get(from), left, artifacts)) {
            final ManaCostBeingPaid after = new ManaCostBeingPaid(left);
            if (after.payManaViaConvoke(one) != null && everyMemberPays(set, from + 1, after, artifacts)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the order a set's cards are applied in can change what they pay. The engine gives a card the first of
     *  the parts it can pay, so with two different hybrids ({R/G} and {G/W}) a card may take the one another needs,
     *  and a part of two generic or one colour is left half paid by a card of another colour. A card of several
     *  colours is asked for those unpaid at its turn. With none of these the same parts are left whatever the
     *  order. */
    static boolean orderMatters(List<Card> set, ManaCostBeingPaid cost) {
        if (set.size() < 2) {
            return false;
        }
        for (Card c : set) {
            if (c.getColor().isMulticolor()) {
                return true;
            }
        }
        int hybrids = 0;
        for (ManaCostShard s : cost.getDistinctShards()) {
            if (s.isOr2Generic()) {
                return true;
            }
            hybrids += Integer.bitCount(s.getColorMask() & 0xff) > 1 ? 1 : 0;
        }
        return hybrids > 1;
    }

    /**
     * An order of `set` in which each card pays a part of `cost` and what is left passes `rest`, or null where there
     * is none: the set's own order where that one does, else the first the search meets (a board of hybrid
     * parts, O-201). A person who taps the cards one by one chooses the order as well.
     */
    static List<Card> payingOrder(List<Card> set, ManaCostBeingPaid cost, boolean artifacts,
            Predicate<ManaCostBeingPaid> rest) {
        return payingOrder(set, cost, artifacts, rest, !artifacts && orderMatters(set, cost));
    }

    /** The search itself; `any`: whether another order than the set's own is tried. */
    static List<Card> payingOrder(List<Card> set, ManaCostBeingPaid cost, boolean artifacts,
            Predicate<ManaCostBeingPaid> rest, boolean any) {
        final List<Card> out = new ArrayList<>();
        return order(new ArrayList<>(set), cost, artifacts, rest, any, out, new HashSet<>()) ? out : null;
    }

    private static boolean order(List<Card> to, ManaCostBeingPaid left, boolean artifacts,
            Predicate<ManaCostBeingPaid> rest, boolean any, List<Card> out,
            Set<String> dead) {
        if (to.isEmpty()) {
            return rest == null || rest.test(left);
        }
        // what follows depends on the colours still to come and on the cost left, so a state that failed fails again
        final StringBuilder state = new StringBuilder();
        if (any) {
            final int[] many = new int[64];
            for (Card c : to) {
                many[c.getColor().getColor() & 63]++;
            }
            state.append(Arrays.toString(many)).append(left.toString(false, null));
            if (dead.contains(state.toString())) {
                return false;
            }
        }
        final Set<Byte> seen = new HashSet<>();
        for (int i = 0; i < (any ? to.size() : 1); i++) {
            final Card c = to.get(i);
            if (any && !seen.add(c.getColor().getColor())) {
                continue;       // a card of the same colours was tried in this place
            }
            to.remove(i);
            out.add(c);
            for (final byte one : colours(c, left, artifacts)) {
                final ManaCostBeingPaid next = new ManaCostBeingPaid(left);
                if (next.payManaViaConvoke(one) != null && order(to, next, artifacts, rest, any, out, dead)) {
                    return true;
                }
            }
            out.remove(out.size() - 1);
            to.add(i, c);
        }
        if (any) {
            dead.add(state.toString());
        }
        return false;
    }

    /** What a keyword's set may hold: the cards some completion holds, and the least and the most of the sets that
     *  leave the rest payable. */
    static final class Sets {
        final List<Card> members = new ArrayList<>();
        int lo = Integer.MAX_VALUE;
        int hi = -1;

        boolean none() {
            return hi < 0;
        }
    }

    /** The most sets a set's bound weighs, by count of each kind of card; past it every card is offered. */
    private static final int SETS_MOST = 20000;

    /**
     * The sets of convoke, improvise or waterbend that leave the rest of `cost` payable, read by kinds of card: two
     * cards alike in what they pay now and later, and that make no mana by a tap, are one kind, and a set is a
     * count of each kind. Null where the bound does not read the board or there are too many sets to weigh.
     */
    static Sets sets(Game g, Player p, SpellAbility sa, ManaCost cost, List<Card> can,
            boolean artifacts, int max, int stage) {
        final V2Check.Board b = V2Check.board(g, p);
        if (b.unread(sa)) {
            return null;
        }
        final Card host = sa.getHostCard();
        final boolean tapsHost = sa.getPayCosts() != null && sa.getPayCosts().hasTapCost();
        final V2Check.Keys later = V2Check.keys(b, sa, host, tapsHost, stage + 1);
        // the kinds
        final Map<String, List<Card>> kinds = new LinkedHashMap<>();
        for (Card c : can) {
            boolean source = false;
            for (V2Check.Source s : b.sources) {
                source |= s.taps && s.host == c;
            }
            for (V2Check.Source s : b.filters) {
                source |= s.host == c;
            }
            final String kind = source ? "#" + c.getId()
                    : (artifacts ? "" : String.valueOf(c.getColor().getColor())) + "|"
                            + (later == null ? "" : later.tap.get(c) + "|" + later.bend.contains(c));
            kinds.computeIfAbsent(kind, k -> new ArrayList<>()).add(c);
        }
        final List<List<Card>> list = new ArrayList<>(kinds.values());
        final Sets out = new Sets();
        final boolean[] held = new boolean[list.size()];
        final int[] n = new int[list.size()];
        final int[] weighed = {0};
        if (!walk(b, sa, cost, list, artifacts, max, later, 0, n, 0, held, out, weighed)) {
            return null;
        }
        for (int i = 0; i < list.size(); i++) {
            if (held[i]) {
                out.members.addAll(list.get(i));
            }
        }
        out.members.sort((x, y) -> Integer.compare(x.getId(), y.getId()));
        return out;
    }

    private static boolean walk(V2Check.Board b, SpellAbility sa, ManaCost cost, List<List<Card>> kinds,
            boolean artifacts, int max, V2Check.Keys later, int k, int[] n, int total, boolean[] held, Sets out,
            int[] weighed) {
        if (k == kinds.size()) {
            if (++weighed[0] > SETS_MOST) {
                return false;
            }
            final List<Card> set = new ArrayList<>();
            for (int i = 0; i < kinds.size(); i++) {
                set.addAll(kinds.get(i).subList(0, n[i]));
            }
            if (completing(b, sa, cost, set, artifacts, later) != null) {
                out.lo = Math.min(out.lo, total);
                out.hi = Math.max(out.hi, total);
                for (int i = 0; i < kinds.size(); i++) {
                    held[i] |= n[i] > 0;
                }
            }
            return true;
        }
        for (int c = 0; c <= kinds.get(k).size() && total + c <= max; c++) {
            n[k] = c;
            if (!walk(b, sa, cost, kinds, artifacts, max, later, k + 1, n, total + c, held, out, weighed)) {
                return false;
            }
        }
        n[k] = 0;
        return true;
    }

    /** An order of `set` in which each of its cards pays a part and the bound reads the rest as payable, or null: a
     *  card that pays nothing is not tapped, so the bounds of the ask count only sets whose every card pays. */
    private static List<Card> completing(V2Check.Board b, SpellAbility sa, ManaCost cost, List<Card> set,
            boolean artifacts, V2Check.Keys later) {
        final Set<Card> gone = Collections.newSetFromMap(new IdentityHashMap<>());
        gone.addAll(set);
        return payingOrder(set, new ManaCostBeingPaid(cost), artifacts,
                left -> V2Check.rest(b, sa, left.getUnpaidShards(), null, false, later, gone));
    }

    /** The order a set answered is applied in: one that leaves the rest payable where the bound reads the board and
     *  there is one, else one in which every card pays, else null. */
    private static List<Card> applied(Game g, Player p, SpellAbility sa, ManaCost cost,
            List<Card> set, boolean artifacts, int stage) {
        if (!artifacts && orderMatters(set, new ManaCostBeingPaid(cost))) {
            final List<Card> best = V2Opt.quiet(g, "set_order", () -> {
                final V2Check.Board b = V2Check.board(g, p);
                final boolean tapsHost = sa.getPayCosts() != null && sa.getPayCosts().hasTapCost();
                return completing(b, sa, cost, set, artifacts,
                        V2Check.keys(b, sa, sa.getHostCard(), tapsHost, stage + 1));
            });
            if (best != null) {
                return best;
            }
        }
        return payingOrder(set, new ManaCostBeingPaid(cost), artifacts, null);
    }

    /** Whether some completion of a payment holds `set`, tapped in its order: the colours the seat may still
     *  choose for a card of several are each tried, and the rest is read by the bound. A card that pays nothing is
     *  not tapped, and a set answered is refused only where no completion holds it with such a card or without. */
    private static boolean completes(V2Check.Board b, SpellAbility sa, ManaCost cost, List<Card> set,
            boolean artifacts, V2Check.Keys later) {
        return completes(b, sa, new ManaCostBeingPaid(cost), set, 0, artifacts, later,
                Collections.newSetFromMap(new IdentityHashMap<>()));
    }

    private static boolean completes(V2Check.Board b, SpellAbility sa, ManaCostBeingPaid left, List<Card> set, int at,
            boolean artifacts, V2Check.Keys later, Set<Card> gone) {
        if (at == set.size()) {
            return V2Check.rest(b, sa, left.getUnpaidShards(), null, false, later, gone);
        }
        final Card c = set.get(at);
        final List<Byte> colours = colours(c, left, artifacts);
        for (final byte colour : colours) {
            final ManaCostBeingPaid next = new ManaCostBeingPaid(left);
            final boolean paid = next.payManaViaConvoke(colour) != null;
            if (paid) {
                gone.add(c);
            }
            final boolean ok = completes(b, sa, next, set, at + 1, artifacts, later, gone);
            if (paid) {
                gone.remove(c);
            }
            if (ok) {
                return true;
            }
        }
        return false;
    }

    /** Whether a set answered leaves no completion of the payment, so that it is excluded and asked again. False where
     *  the bound does not read the board. */
    static boolean strands(Game g, Player p, SpellAbility sa, ManaCost cost, List<Card> set,
            boolean artifacts, int stage) {
        if (V2Judge.plant("strands") && !set.isEmpty()) {
            return true;        // planted: every set that taps a card is read as stranding the cost
        }
        final Boolean s = V2Opt.quiet(g, "set_strands", () -> {
            final V2Check.Board b = V2Check.board(g, p);
            if (b.unread(sa)) {
                return false;
            }
            final boolean tapsHost = sa.getPayCosts() != null && sa.getPayCosts().hasTapCost();
            final V2Check.Keys later = V2Check.keys(b, sa, sa.getHostCard(), tapsHost, stage + 1);
            return !completes(b, sa, cost, set, artifacts, later) && completing(b, sa, cost, set, artifacts, later) == null;
        });
        return s != null && s;
    }

    /**
     * Delve: a set of the cards of the graveyard, as many as the generic part takes at the most. With the spell and its
     * cost as the engine has adjusted it before delve (`atDelve`; null where it is not known), a card is offered only
     * while some number of cards delved leaves the rest payable by the bound, the keywords asked after delve counted,
     * and the least and the most are those numbers. Every card of a graveyard pays alike, so the numbers that leave the
     * rest payable run from the least to the most.
     */
    static CardCollectionView delve(V2Controller seat, V2Asks asks, SpellAbility sa, ManaCostBeingPaid atDelve,
            int generic, CardCollection grave, Supplier<CardCollectionView> stock) {
        final List<Card> can = new ArrayList<>(grave);
        can.sort((x, y) -> Integer.compare(x.getId(), y.getId()));
        final int max = Math.min(generic, can.size());
        if (max <= 0) {
            return CardCollection.EMPTY;
        }
        int lo = 0;
        int hi = max;
        List<Card> offered = can;
        String need = null;
        final boolean collect = V2Judge.collecting();
        int[] cutRange = null;      // the audit of the cuts: the range the bound would give, not applied
        if (sa != null && atDelve != null && (!V2Judge.free() || collect)) {
            final Game g = seat.getGame();
            final Player p = seat.getPlayer();
            need = V2Pay.need(atDelve);
            final int[] range = V2Opt.quiet(g, "delve_bound", () -> {
                final V2Check.Board b = V2Check.board(g, p);
                if (b.unread(sa)) {
                    return null;
                }
                final boolean tapsHost = sa.getPayCosts() != null && sa.getPayCosts().hasTapCost();
                final V2Check.Keys later = V2Check.keys(b, sa, sa.getHostCard(), tapsHost, V2Check.CONVOKED);
                int least = -1;
                int most = -1;
                for (int k = 0; k <= max; k++) {
                    final ManaCostBeingPaid left = new ManaCostBeingPaid(atDelve);
                    left.decreaseGenericMana(k);
                    if (V2Check.rest(b, sa, left.getUnpaidShards(), null, false, later, null)) {
                        least = least < 0 ? k : least;
                        most = k;
                    }
                }
                // planted: one card fewer
                return new int[] {least, V2Judge.plant("delve") && most > least ? most - 1 : most};
            });
            if (collect) {
                cutRange = range;
            } else if (range == null) {
                asks.count("set_unbound");
            } else if (range[0] < 0) {
                asks.count("set_none:delve");
                if (seat.marked()) {
                    seat.refuse("set_none");
                }
            } else {
                asks.count("set_bound");
                lo = range[0];
                hi = range[1];
                if (hi == 0) {
                    offered = new ArrayList<>();
                }
            }
        } else if (!V2Judge.free()) {
            asks.count("set_unbound");
        }
        try {
            final List<Card> delved = asks.set(DELVE, null, asks.obs(), offered, lo, hi, null, null, false, need,
                    V2Asks.<List<Card>>noStock());
            if (cutRange != null && (cutRange[0] < 0 || delved.size() < cutRange[0] || delved.size() > cutRange[1])) {
                V2Judge.cut("delve:" + delved.size() + " of " + cutRange[0] + ".." + cutRange[1] + " for "
                        + (sa == null ? null : sa.getHostCard()));
            }
            return new CardCollection(delved);
        } catch (V2Asks.StepFault e) {
            return V2Pay.fault(asks, DELVE, e, stock);
        }
    }
}
