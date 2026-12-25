package forge.ai.anvil;

import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import forge.game.CardTraitBase;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.cost.CostPart;
import forge.game.cost.CostTap;
import forge.game.player.Player;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;

/**
 * Options of the v2 frame (Anvil's docs/design/v2-interface.md, identity): an
 * option is its identity and its occurrence, and options alike in both are
 * one option. Also the v2 priority listing, which lists each combination of
 * optional costs and each alternative cost as its own option, from the engine's
 * own enumeration, and never asks the controller which to keep.
 */
final class V2Opt {
    private static final Pattern ENGINE_ID = Pattern.compile("\\s*\\(\\d+\\)|(?<=Static Effect) #\\d+");
    private static final Pattern REF = Pattern.compile("^\\{\"e\":(-?\\d+)(.*)\\}$");
    static final int MAX_OPTIONAL = 4;

    private V2Opt() {
    }

    // ------------------------------------------------------------------
    // identities that are not abilities

    static String lit(String s) {
        return "{\"id\":{\"lit\":\"" + s + "\"}}";
    }

    static String player(int seat) {
        return "{\"id\":{\"pi\":" + seat + "}}";
    }

    static String num(int n) {
        return "{\"id\":{\"num\":" + n + "}}";
    }

    static String sym(String sp, String sy) {
        return "{\"id\":{\"sy\":" + Obs.q(sy) + ",\"sp\":" + Obs.q(sp) + "}}";
    }

    static String card(Card c) {
        return "{\"id\":{\"e\":" + c.getId() + "},\"lbl\":" + Obs.q(V2Know.nameOf(c)) + "}";
    }

    // ------------------------------------------------------------------
    // the ability key with no engine id in it

    static SpellAbility unwrap(SpellAbility sa) {
        return sa != null && sa.isWrapper() ? ((WrappedAbility) sa).getWrappedAbility() : sa;
    }

    /** The key of an ability: AbilityKey's canonical text with every engine
     *  id "(123)" taken out, hashed. The text is noted in the frame. */
    static String key(Game g, SpellAbility sa0) {
        if (V2Frame.SKIP.contains("key")) {
            return "0000000000000000";
        }
        try {
            SpellAbility sa = unwrap(sa0);
            Card host = sa == null ? null : sa.getHostCard();
            if (host == null) {
                return null;
            }
            String canon = ENGINE_ID.matcher(AbilityKey.canon(sa, sa.getTrigger(), true)).replaceAll("");
            String k = AbilityKey.key(canon);
            V2Frame.noteAbility(g, k, V2Know.nameOf(host), AbilityKey.kind(sa), canon);
            return k;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** The card of an ability, through its wrapper; null where it has none. */
    static Card hostOf(SpellAbility sa) {
        SpellAbility u = sa == null ? null : unwrap(sa);
        return u == null ? null : u.getHostCard();
    }

    static String traitKey(Game g, CardTraitBase t, String tag) {
        try {
            Card host = t.getHostCard();
            String canon = ENGINE_ID.matcher(AbilityKey.canonTrait(t, tag)).replaceAll("");
            String k = AbilityKey.key(canon);
            V2Frame.noteAbility(g, k, host == null ? "?" : V2Know.nameOf(host), tag, canon);
            return k;
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** A static ability or a replacement effect as an option: its identity and its label. It holds no engine object id,
     *  so two of them alike in identity are alike in everything the frame holds but the label, which is for people
     *  ({@link #same}). */
    static String trait(Game g, CardTraitBase t, String tag) {
        String k = traitKey(g, t, tag);
        Card host = t.getHostCard();
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"id\":{").append(V2Frame.akField(g, host, k == null ? "0000000000000000" : k));
        if (host != null) {
            sb.append(",\"e\":").append(host.getId());
        }
        sb.append('}').append(LBL).append(Obs.q(trunc(String.valueOf(t)))).append('}');
        return sb.toString();
    }

    /** What begins an option's label, the last thing {@link #trait} writes before it. */
    private static final String LBL = ",\"lbl\":";

    /** What a seat is given of an option {@link #trait} wrote: everything before its label. Two options with one
     *  such text are one option. */
    static String same(String option) {
        int at = option.indexOf(LBL);
        return at < 0 ? option : option.substring(0, at);
    }

    // ------------------------------------------------------------------
    // an ability as an option

    /** How an option of a priority listing is played through the engine's cast procedure, which asks for the
     *  choice of an alternative additional cost and for the optional costs itself: the ability the procedure is
     *  given, the place of the chosen ability in the list it will offer, and the optional costs to answer with. */
    static final class Way {
        SpellAbility base;
        int add = -1;
        int adds;
        List<OptionalCost> optional = new ArrayList<>();
        /** Its optional costs were more than the listing builds, so only none and all are offered (O-168). */
        boolean costsCut;
    }

    static final class Built {
        SpellAbility sa;
        Way way;
        String id;          // {"ak":..,"e":..}
        String occ;         // the inside of occ's braces, without cost; may be empty
        String cost;        // the whole cost, every part named
        String f;           // the inside of f's braces; may be empty
        boolean needsCost;
        /** Why the listing's own tests close the option (V2Check): "pay:<why>" or "tgt:<why>"; null when open. */
        String shut;
        /** The two verdicts apart, for the audit: the target test's, and the mana test's with why it was not
         *  applied where it was not. */
        String tgt;
        V2Check.Pay pay;

        String json() {
            StringBuilder sb = new StringBuilder(160);
            sb.append("{\"id\":").append(id);
            String o = occ;
            if (needsCost) {
                o = o.isEmpty() ? "\"cost\":" + Obs.q(cost) : o + ",\"cost\":" + Obs.q(cost);
            }
            if (!o.isEmpty()) {
                sb.append(",\"occ\":{").append(o).append('}');
            }
            // no engine object id: the ability's id counts up over a worker's life
            sb.append(",\"lbl\":").append(Obs.q(trunc(String.valueOf(sa))));
            if (!f.isEmpty()) {
                sb.append(",\"f\":{").append(f).append('}');
            }
            sb.append('}');
            return sb.toString();
        }

        String sameAs() {
            return id + "|" + occ + (needsCost ? "|" + cost : "");
        }
    }

    static Built build(Game g, Player p, SpellAbility sa0, boolean priority) {
        SpellAbility sa = unwrap(sa0);
        Built b = new Built();
        b.sa = sa0;
        String k = key(g, sa);
        Card host = sa.getHostCard();
        b.id = "{" + V2Frame.akField(g, host, k == null ? "0000000000000000" : k)
                + (host != null && V2Frame.pointable(g, p, host.getId()) ? ",\"e\":" + host.getId() : "") + "}";
        StringBuilder occ = new StringBuilder();
        try {
            StaticAbility mp = sa.getMayPlay();
            // not where the seat cannot point at it: it has gone into a library since it gave the permission
            if (mp != null && mp.getHostCard() != null && V2Frame.pointable(g, p, mp.getHostCard().getId())) {
                occ.append(",\"perm\":{\"e\":").append(mp.getHostCard().getId()).append('}');
            }
            List<Object> how = new ArrayList<>();
            occurrence(g, how, sa0, List.of());
            V2Frame.write(g, occ, how);
        } catch (RuntimeException e) {
            V2Frame.count(g, "occ_error");
        }
        b.occ = occ.length() > 0 ? occ.substring(1) : "";
        StringBuilder cs = new StringBuilder();
        try {
            if (sa.getPayCosts() != null) {
                cs.append(sa.getPayCosts().getTotalMana());
                for (CostPart part : sa.getPayCosts().getCostParts()) {
                    cs.append('|').append(part.getClass().getSimpleName()).append(':')
                            .append(ENGINE_ID.matcher(String.valueOf(part)).replaceAll(""));
                }
            }
        } catch (RuntimeException e) {
            cs.append('?');
        }
        b.cost = cs.toString();
        StringBuilder f = new StringBuilder();
        if (priority) {
            f.append("\"kind\":\"").append(sa.isLandAbility() ? "land" : sa.isSpell() ? "spell" : "ability").append('"');
            try {
                TargetUnion.Union u = V2Frame.SKIP.contains("tg") ? new TargetUnion.Union(null, 0, false, null) : TargetUnion.of(g, p, sa);
                if (u.refs != null) {
                    f.append(",\"tg\":[");
                    for (int i = 0; i < u.refs.size(); i++) {
                        f.append(i > 0 ? "," : "");
                        ref(g, f, u.refs.get(i));
                    }
                    f.append("],\"tn\":").append(u.min);
                    if (u.unfit) {
                        f.append(",\"tz\":1");
                    }
                }
            } catch (RuntimeException e) {
                V2Frame.count(g, "target_union_error");
            }
        }
        b.f = f.toString();
        return b;
    }

    /** A reference the target union wrote as {"e":id[,"stk":1]} or {"pi":seat},
     *  rewritten with what the seats may see of the card. */
    private static void ref(Game g, StringBuilder sb, String r) {
        Matcher m = REF.matcher(r);
        if (m.matches()) {
            V2Frame.ref(g, sb, Integer.parseInt(m.group(1)), m.group(2).isEmpty() ? null : m.group(2));
        } else {
            sb.append(r);
        }
    }

    /**
     * How an ability came about, as fields each after a comma: its alternative cost, its optional costs in name
     * order, the face it is cast as and a trigger's cause. The one writer of them for an option, a stack entry and a
     * cast. `times`: what was paid any number of times, a name once for each time.
     */
    static void occurrence(Game g, List<Object> occ, SpellAbility sa0, List<String> times) {
        SpellAbility sa = unwrap(sa0);
        if (sa.getAlternativeCost() != null) {
            occ.add(",\"alt\":\"" + sa.getAlternativeCost() + '"');
        }
        List<String> oc = new ArrayList<>(times);
        for (OptionalCost c : sa.getOptionalCosts()) {
            oc.add(String.valueOf(c));
        }
        if (!oc.isEmpty()) {
            Collections.sort(oc);
            StringBuilder sb = new StringBuilder(",\"opt\":[");
            for (int i = 0; i < oc.size(); i++) {
                sb.append(i > 0 ? "," : "").append(Obs.q(oc.get(i)));
            }
            occ.add(sb.append(']').toString());
        }
        if (sa.getCardStateName() != null && !"Original".equals(String.valueOf(sa.getCardStateName()))) {
            occ.add(",\"face\":\"" + sa.getCardStateName() + '"');
        }
        cause(g, occ, sa0);
    }

    /** One part of a cause, with what it is put in order by: the text of it that no seat's knowledge changes. */
    private static final class Cause {
        final List<Object> f = new ArrayList<>();
        String by;
    }

    /** A trigger's cause: what the engine holds as its triggering objects, by role. */
    private static void cause(Game g, List<Object> occ, SpellAbility sa) {
        Map<forge.game.ability.AbilityKey, Object> objs = sa.getTriggeringObjects();
        if (objs == null || objs.isEmpty()) {
            return;
        }
        List<Cause> parts = new ArrayList<>();
        for (Map.Entry<forge.game.ability.AbilityKey, Object> e : objs.entrySet()) {
            causeRefs(g, parts, String.valueOf(e.getKey()), e.getValue(), 0);
        }
        if (parts.isEmpty()) {
            return;
        }
        parts.sort((a, b) -> a.by.compareTo(b.by));
        occ.add(",\"cause\":[");
        for (int i = 0; i < parts.size(); i++) {
            if (i > 0) {
                occ.add(",");
            }
            occ.addAll(parts.get(i).f);
        }
        occ.add("]");
    }

    private static void causeRefs(Game g, List<Cause> parts, String role, Object v, int depth) {
        Cause c = new Cause();
        c.f.add("{\"k\":" + Obs.q(role) + ",\"r\":");
        if (v instanceof Card) {
            c.f.add(V2Frame.lateObject(g, (Card) v));
            c.by = "{\"e\":" + ((Card) v).getId();
        } else if (v instanceof Player) {
            c.by = "{\"pi\":" + g.getRegisteredPlayers().indexOf(v) + '}';
            c.f.add(c.by);
        } else if (v instanceof Integer) {
            c.by = "{\"num\":" + v + '}';
            c.f.add(c.by);
        } else if (v instanceof SpellAbilityStackInstance || v instanceof SpellAbility) {
            SpellAbility sa = v instanceof SpellAbility ? (SpellAbility) v : ((SpellAbilityStackInstance) v).getSpellAbility();
            String k = key(g, sa);
            if (k == null) {
                return;
            }
            c.f.add("{\"e\":" + hostOf(sa).getId());
            c.f.add(V2Frame.lateKey(g, hostOf(sa), k));
            c.f.add("}");
            c.by = "{\"ak\":\"" + k + "\",\"e\":" + hostOf(sa).getId();
        } else if (v instanceof Iterable && depth == 0) {
            for (Object o : (Iterable<?>) v) {
                causeRefs(g, parts, role, o, 1);
            }
            return;
        } else {
            return;
        }
        c.f.add("}");
        c.by = role + ' ' + c.by;
        parts.add(c);
    }

    /** Options alike in identity and occurrence: told apart by the whole
     *  cost where that differs, and one option where nothing does. In an
     *  order the engine's place tells them apart instead (occ.n). */
    static List<Built> merge(Game g, List<Built> in, boolean order) {
        Map<String, List<Built>> by = new HashMap<>();
        for (Built b : in) {
            by.computeIfAbsent(b.sameAs(), x -> new ArrayList<>()).add(b);
        }
        for (List<Built> same : by.values()) {
            if (same.size() > 1 && !order) {
                boolean differ = false;
                for (Built b : same) {
                    differ |= !b.cost.equals(same.get(0).cost);
                }
                if (differ) {
                    for (Built b : same) {
                        b.needsCost = true;
                    }
                }
            }
        }
        List<Built> out = new ArrayList<>();
        Map<String, Integer> seen = new HashMap<>();
        for (Built b : in) {
            int n = seen.merge(b.sameAs(), 1, Integer::sum);
            if (n > 1 && !order) {
                V2Frame.count(g, "options_merged");
                continue;
            }
            if (order && by.get(b.sameAs()).size() > 1) {
                b.occ = b.occ.isEmpty() ? "\"n\":" + (n - 1) : b.occ + ",\"n\":" + (n - 1);
            }
            out.add(b);
        }
        return out;
    }

    /** The place in `opts` of the option that is `sa`: by object, then by
     *  identity, occurrence and cost. -1 when it is not listed. */
    static int indexOf(Game g, Player p, List<Built> opts, SpellAbility sa) {
        for (int i = 0; i < opts.size(); i++) {
            if (opts.get(i).sa == sa) {
                return i;
            }
        }
        Built b = build(g, p, sa, false);
        for (int i = 0; i < opts.size(); i++) {
            Built o = opts.get(i);
            if (o.id.equals(b.id) && o.occ.equals(b.occ) && (!o.needsCost || o.cost.equals(b.cost))) {
                return i;
            }
        }
        return -1;
    }

    /** For the trace of a pick the listing does not hold: the pick's key, what the listing holds of its card, and
     *  the engine's tests on the pick as it stands now. */
    static String why(Game g, Player p, List<Built> opts, SpellAbility sa) {
        StringBuilder out = new StringBuilder();
        try {
            Built b = build(g, p, sa, false);
            out.append("pick ").append(b.id).append(" occ[").append(b.occ).append("] cost[").append(b.cost)
                    .append("] canPlay ").append(sa.canPlay());
            if (!sa.isLandAbility()) {
                out.append(" restr ").append(CastPlanRealizer.passesRestrictions(g, p, sa));
            }
            out.append(" mana ").append(sa.isManaAbility()).append(" ; listed of its card:");
            for (Built o : opts) {
                if (o.sa != null && o.sa.getHostCard() == sa.getHostCard()) {
                    out.append(' ').append(o.id).append(" occ[").append(o.occ).append("] cost[").append(o.cost)
                            .append(']');
                }
            }
        } catch (RuntimeException e) {
            out.append(" why failed: ").append(e);
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // the priority listing

    private static boolean off(String part) {
        return V2Frame.SKIP.contains(part);
    }

    /**
     * What the seat may play now, by the engine's own enumeration (contracts 2.4.1 and 2.4.2): for each card whose
     * abilities it may reach, {@code Card.getAllPossibleAbilities}, which holds each alternative cost beside the
     * base; then each choice of an alternative additional cost, and each combination of optional costs, as an
     * option of its own. An option is kept when the engine's play test and its restrictions pass, and when the
     * listing's two tests do not close it: its required targets can be chosen, and its mana is not shown to be
     * out of the seat's reach ({@link V2Check}, contracts 2.4.3 and 2.4.4). Each test closes only what it can show
     * and leaves open what it cannot tell, and an open option the engine then refuses is undone. No heuristic
     * code runs: not its listing, not its payer and not its memory of failed casts.
     *
     * A mana ability that is a plain tap for mana is not an option at priority: its mana is made inside a
     * payment ({@link #plainTap}).
     *
     * A callback the engine reaches inside is a probe (the mark is up), and nothing inside may draw from the
     * game's random stream (the scratch stream is in place).
     */
    static List<Built> listing(Game g, Player p) {
        List<Built> out = new ArrayList<>();
        for (Built b : listingAll(g, p)) {
            if (b.shut == null) {
                out.add(b);
            }
        }
        return out;
    }

    /** The listing with what its two tests closed left in, each marked ({@link Built#shut}). */
    static List<Built> listingAll(Game g, Player p) {
        if (off("listing")) {
            return new ArrayList<>();
        }
        return quiet(g, "listing", () -> listing0(g, p));
    }

    /** Runs a reading of what the seat may play as the listing runs: a callback the engine reaches is a probe,
     *  nothing is drawn from the game's random stream, and every ability's activating player is put back. */
    static <T> T quiet(Game g, String part, java.util.function.Supplier<T> body) {
        return V2Frame.audited(g, part, () -> {
            final java.util.IdentityHashMap<SpellAbility, Player> was = off("l-ap") ? null : activating(g);
            V2Probe.enter();
            try {
                return AnvilOptions.withScratchRng(body);
            } finally {
                V2Probe.exit();
                if (was != null) {
                    try {
                        for (Map.Entry<SpellAbility, Player> e : was.entrySet()) {
                            if (AP.get(e.getKey()) != e.getValue()) {
                                AP.set(e.getKey(), e.getValue());
                            }
                        }
                    } catch (ReflectiveOperationException | RuntimeException e) {
                        V2Frame.count(g, "listing_restore_error");
                    }
                }
            }
        });
    }

    /** The most times the seat can pay `each`, a keyword's cost, beside the cost of `sa` (a number ask's
     *  maximum, contracts 2.1.3); -1 where the bound does not say. */
    static int most(Game g, Player p, SpellAbility sa, Cost each) {
        if (off("pay")) {
            return -1;
        }
        try {
            return quiet(g, "most", () -> V2Check.most(V2Check.board(g, p, sources(g, p)), sa, each));
        } catch (RuntimeException e) {
            V2Frame.count(g, "check_error:" + e.getClass().getSimpleName());
            return -1;
        }
    }

    /** The engine's enumeration names the asking seat as the activating player of every ability it reads
     *  (Card.getAllPossibleAbilities), an opponent's among them, and the heuristic reads that field: left as the
     *  listing wrote it, 1 game of 240 of heuristic play went another way. A listing puts every one back as it
     *  found it, so whoever plays an option names its activating player first, as the engine's own play does. */
    private static final java.lang.reflect.Field AP = field("activatingPlayer");

    private static java.lang.reflect.Field field(String name) {
        try {
            java.lang.reflect.Field f = SpellAbility.class.getDeclaredField(name);
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    private static java.util.IdentityHashMap<SpellAbility, Player> activating(Game g) {
        java.util.IdentityHashMap<SpellAbility, Player> out = new java.util.IdentityHashMap<>();
        java.util.LinkedList<SpellAbility> todo = new java.util.LinkedList<>();
        for (Card c : g.getCardsInGame()) {
            for (SpellAbility sa : c.getAllSpellAbilities()) {
                todo.add(sa);
            }
        }
        while (!todo.isEmpty()) {
            SpellAbility sa = todo.poll();
            if (sa == null || out.containsKey(sa)) {
                continue;
            }
            try {
                out.put(sa, (Player) AP.get(sa));    // the field itself: a getter may answer for another ability
            } catch (ReflectiveOperationException e) {
                continue;
            }
            if (sa.getSubAbility() != null) {
                todo.add(sa.getSubAbility());
            }
            todo.addAll(sa.getAdditionalAbilities().values());
            for (List<forge.game.spellability.AbilitySub> l : sa.getAdditionalAbilityLists().values()) {
                todo.addAll(l);
            }
        }
        return out;
    }

    /** The cards whose abilities a seat may be able to play: every card in a zone all seats see, its own hand, the
     *  top card of each library, and a card in another hidden place that a permission lets it play. */
    static List<Card> sources(Game g, Player p) {
        List<Card> out = new ArrayList<>();
        for (Player o : g.getPlayers()) {
            for (ZoneType z : OPEN_ZONES) {
                for (Card c : o.getCardsIn(z)) {
                    out.add(c);
                }
            }
            for (Card c : o.getCardsIn(ZoneType.Hand)) {
                if (o == p || !c.mayPlay(p).isEmpty()) {
                    out.add(c);
                }
            }
            boolean top = true;
            for (Card c : o.getCardsIn(ZoneType.Library)) {
                if (top || !c.mayPlay(p).isEmpty()) {
                    out.add(c);
                }
                top = false;
            }
        }
        return out;
    }

    private static final ZoneType[] OPEN_ZONES = {ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Exile,
            ZoneType.Command};

    /** Every way the seat may play `base`, an ability of {@code getAllPossibleAbilities}: itself, or with a choice
     *  of an alternative additional cost, each with every combination of its optional costs. */
    static List<Map.Entry<SpellAbility, Way>> variants(Game g, Player p, SpellAbility base) {
        List<Map.Entry<SpellAbility, Way>> out = new ArrayList<>();
        base.setActivatingPlayer(p);
        if (base.isLandAbility()) {
            Way w = new Way();
            w.base = base;
            out.add(new AbstractMap.SimpleEntry<>(base, w));
            return out;
        }
        List<SpellAbility> adds = GameActionUtil.getAdditionalCostSpell(base);
        for (int at = 0; at < adds.size(); at++) {
            SpellAbility withAdd = adds.get(at);
            withAdd.setActivatingPlayer(p);
            List<OptionalCostValue> costs = GameActionUtil.getOptionalCostValues(withAdd);
            final boolean cut = costs.size() > MAX_OPTIONAL;
            if (cut) {
                V2Frame.count(g, "optional_costs_capped");
            }
            for (int mask : optionalMasks(costs.size())) {
                Way w = new Way();
                w.costsCut = cut;
                w.base = base;
                w.add = at;
                w.adds = adds.size();
                List<OptionalCostValue> pick = optionalPick(costs, mask);
                for (OptionalCostValue v : pick) {
                    w.optional.add(v.getType());
                }
                SpellAbility v = GameActionUtil.addOptionalCosts(withAdd, pick);
                v.setActivatingPlayer(p);
                out.add(new AbstractMap.SimpleEntry<>(v, w));
            }
        }
        return out;
    }

    /** The combinations of `n` optional costs that are offered, each a mask of their places: every one, or none and
     *  all alone where there are more than {@link #MAX_OPTIONAL}. */
    static List<Integer> optionalMasks(int n) {
        final List<Integer> out = new ArrayList<>();
        for (int mask = 0; mask < 1 << n; mask = n > MAX_OPTIONAL && mask == 0 ? (1 << n) - 1 : mask + 1) {
            out.add(mask);
        }
        return out;
    }

    /** The optional costs a mask of {@link #optionalMasks} holds. */
    static List<OptionalCostValue> optionalPick(List<OptionalCostValue> costs, int mask) {
        final List<OptionalCostValue> out = new ArrayList<>();
        for (int i = 0; i < costs.size(); i++) {
            if ((mask & (1 << i)) != 0) {
                out.add(costs.get(i));
            }
        }
        return out;
    }

    /** The engine's play test of an option, as the cast procedure makes it before any cost is paid. */
    static boolean playable(Game g, Player p, SpellAbility sa) {
        sa.setActivatingPlayer(p);
        if (!sa.canPlay()) {
            return false;
        }
        return sa.isLandAbility() || CastPlanRealizer.passesRestrictions(g, p, sa);
    }

    /** A mana ability whose whole cost is tapping its card and whose whole effect is mana: it is made inside a payment
     *  and is no option at priority, unless the game's `plain_taps` is on. Every other mana ability is an option at
     *  priority as well: one with a cost beside the tap or an effect beside the mana (a sacrifice, a payment, damage, a
     *  card drawn). */
    static boolean plainTap(SpellAbility sa) {
        final Cost cost = sa.getPayCosts();
        if (cost == null || cost.getCostParts().size() != 1 || !(cost.getCostParts().get(0) instanceof CostTap)) {
            return false;
        }
        return (sa.getApi() == ApiType.Mana || sa.getApi() == ApiType.ManaReflected) && sa.getSubAbility() == null;
    }

    /** A diagnostic: no mana ability is listed at priority (-Danvil.v2.skip=mana). */
    private static final boolean NO_MANA = off("mana");

    /** The abilities with those that a permission to play the card gives in the order the permissions were made.
     *  The engine keeps a card's permissions by the hash of an ability's id. Ids count on from game to game in a
     *  process, so its order of two permissions differs with what the process played before. */
    static List<SpellAbility> inOrderGranted(List<SpellAbility> all) {
        List<SpellAbility> given = new ArrayList<>();
        for (SpellAbility sa : all) {
            if (sa != null && sa.getMayPlay() != null) {
                given.add(sa);
            }
        }
        if (given.size() < 2) {
            return all;
        }
        given.sort(Comparator.comparingInt(sa -> sa.getMayPlay().getId()));
        List<SpellAbility> out = new ArrayList<>(all.size());
        Iterator<SpellAbility> next = given.iterator();
        for (SpellAbility sa : all) {
            out.add(sa != null && sa.getMayPlay() != null ? next.next() : sa);
        }
        return out;
    }

    private static List<Built> listing0(Game g, Player p) {
        List<Map.Entry<SpellAbility, Way>> found = new ArrayList<>();
        final List<Card> cards = sources(g, p);
        for (Card c : cards) {
            List<SpellAbility> bases;
            try {
                bases = inOrderGranted(c.getAllPossibleAbilities(p, true));
            } catch (RuntimeException e) {
                V2Frame.count(g, "listing_error:" + e.getClass().getSimpleName());
                continue;
            }
            for (SpellAbility base : bases) {
                if (base == null || (base.isManaAbility() && (plainTap(base) ? !V2Frame.plainTaps() : NO_MANA))) {
                    continue;
                }
                try {
                    for (Map.Entry<SpellAbility, Way> v : variants(g, p, base)) {
                        if (playable(g, p, v.getKey())) {
                            found.add(v);
                        }
                    }
                } catch (RuntimeException e) {
                    V2Frame.count(g, "listing_error:" + e.getClass().getSimpleName());
                }
            }
        }
        List<Built> built = new ArrayList<>();
        V2Check.Board board = null;
        if (!off("pay") && !found.isEmpty()) {
            try {
                board = V2Check.board(g, p, cards);
            } catch (RuntimeException e) {
                V2Frame.count(g, "check_error:" + e.getClass().getSimpleName());
            }
        }
        Map<String, Boolean> open = new HashMap<>();
        for (Map.Entry<SpellAbility, Way> v : found) {
            final SpellAbility sa = v.getKey();
            Built b = build(g, p, sa, true);
            b.way = v.getValue();
            if (!sa.isLandAbility()) {
                sa.setActivatingPlayer(p);
                if (!off("tgt")) {
                    b.tgt = V2Check.targets(g, p, sa);
                }
                if (board != null) {
                    b.pay = V2Check.pay(board, sa);
                }
                if (b.tgt != null) {
                    b.shut = "tgt:" + b.tgt;
                } else if (b.pay != null && b.pay.shut != null) {
                    b.shut = "pay:" + b.pay.shut;
                }
                if (b.pay != null && b.pay.open != null) {
                    V2Frame.count(g, "check_unread:" + b.pay.open);
                }
            }
            open.merge(b.id + "|" + b.occ + "|" + b.cost, b.shut == null, Boolean::logicalOr);
            built.add(b);
        }
        // options the seat cannot tell apart are one option, which is open when any of them is
        for (Built b : built) {
            if (b.shut != null && open.get(b.id + "|" + b.occ + "|" + b.cost)) {
                V2Frame.count(g, "check_twin_open");
                b.shut = null;
            }
            V2Frame.count(g, b.shut == null ? "check_open" : "check_shut:" + b.shut);
        }
        return merge(g, built, false);
    }

    static String trunc(String s) {
        return s.length() > 120 ? s.substring(0, 120) : s;
    }
}
