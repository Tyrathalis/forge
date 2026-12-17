package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import forge.ai.AiCardMemory;
import forge.ai.ComputerUtilAbility;
import forge.ai.ComputerUtilCard;
import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.game.CardTraitBase;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.cost.CostPart;
import forge.game.player.Player;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.WrappedAbility;

/**
 * Options of the v2 frame (Anvil's docs/design/v2-interface.md, identity): an
 * option is its identity and its occurrence, and options alike in both are
 * one option. Also the v2 priority listing, which lists each combination of
 * optional costs and each alternative cost as its own option and never asks
 * the controller which to keep.
 */
final class V2Opt {
    private static final Pattern ENGINE_ID = Pattern.compile("\\s*\\(\\d+\\)");
    private static final Pattern REF = Pattern.compile("^\\{\"e\":(-?\\d+)(.*)\\}$");
    private static final int MAX_OPTIONAL = 4;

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
            String canon = ENGINE_ID.matcher(AbilityKey.canon(sa)).replaceAll("");
            String k = AbilityKey.key(canon);
            V2Frame.noteAbility(g, k, V2Know.nameOf(host), AbilityKey.kind(sa), canon);
            return k;
        } catch (RuntimeException e) {
            return null;
        }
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

    /** A static ability or a replacement effect as an option. */
    static String trait(Game g, CardTraitBase t, String tag) {
        String k = traitKey(g, t, tag);
        Card host = t.getHostCard();
        StringBuilder sb = new StringBuilder(96);
        sb.append("{\"id\":{\"ak\":\"").append(k == null ? "0000000000000000" : k).append('"');
        if (host != null) {
            sb.append(",\"e\":").append(host.getId());
        }
        int eng = t instanceof StaticAbility ? ((StaticAbility) t).getId()
                : t instanceof forge.game.replacement.ReplacementEffect ? ((forge.game.replacement.ReplacementEffect) t).getId() : -1;
        sb.append("},\"eng\":").append(eng).append(",\"lbl\":").append(Obs.q(trunc(String.valueOf(t)))).append('}');
        return sb.toString();
    }

    // ------------------------------------------------------------------
    // an ability as an option

    static final class Built {
        SpellAbility sa;
        String id;          // {"ak":..,"e":..}
        String occ;         // the inside of occ's braces, without cost; may be empty
        String cost;        // the whole cost, every part named
        String f;           // the inside of f's braces; may be empty
        boolean needsCost;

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
            sb.append(",\"eng\":").append(sa.getId()).append(",\"lbl\":").append(Obs.q(trunc(String.valueOf(sa))));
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
        b.id = "{\"ak\":\"" + (k == null ? "0000000000000000" : k) + "\""
                + (host != null && V2Frame.pointable(g, p, host.getId()) ? ",\"e\":" + host.getId() : "") + "}";
        StringBuilder occ = new StringBuilder();
        try {
            StaticAbility mp = sa.getMayPlay();
            if (mp != null && mp.getHostCard() != null) {
                occ.append(",\"perm\":{\"e\":").append(mp.getHostCard().getId()).append('}');
            }
            if (sa.getAlternativeCost() != null) {
                occ.append(",\"alt\":\"").append(sa.getAlternativeCost()).append('"');
            }
            List<String> oc = new ArrayList<>();
            for (OptionalCost c : sa.getOptionalCosts()) {
                oc.add(String.valueOf(c));
            }
            if (!oc.isEmpty()) {
                Collections.sort(oc);
                occ.append(",\"opt\":[");
                for (int i = 0; i < oc.size(); i++) {
                    occ.append(i > 0 ? "," : "").append(Obs.q(oc.get(i)));
                }
                occ.append(']');
            }
            if (sa.getCardStateName() != null && !"Original".equals(String.valueOf(sa.getCardStateName()))) {
                occ.append(",\"face\":\"").append(sa.getCardStateName()).append('"');
            }
            cause(g, occ, sa0);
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

    /** A trigger's cause: what the engine holds as its triggering objects, by role. */
    private static void cause(Game g, StringBuilder occ, SpellAbility sa) {
        Map<forge.game.ability.AbilityKey, Object> objs = sa.getTriggeringObjects();
        if (objs == null || objs.isEmpty()) {
            return;
        }
        List<String> parts = new ArrayList<>();
        for (Map.Entry<forge.game.ability.AbilityKey, Object> e : objs.entrySet()) {
            causeRefs(g, parts, String.valueOf(e.getKey()), e.getValue(), 0);
        }
        if (parts.isEmpty()) {
            return;
        }
        Collections.sort(parts);
        occ.append(",\"cause\":[");
        for (int i = 0; i < parts.size(); i++) {
            occ.append(i > 0 ? "," : "").append(parts.get(i));
        }
        occ.append(']');
    }

    private static void causeRefs(Game g, List<String> parts, String role, Object v, int depth) {
        StringBuilder sb = new StringBuilder(48);
        sb.append("{\"k\":").append(Obs.q(role)).append(",\"r\":");
        if (v instanceof Card) {
            V2Frame.ref(g, sb, ((Card) v).getId(), null);
        } else if (v instanceof Player) {
            sb.append("{\"pi\":").append(g.getRegisteredPlayers().indexOf(v)).append('}');
        } else if (v instanceof Integer) {
            sb.append("{\"num\":").append(v).append('}');
        } else if (v instanceof SpellAbilityStackInstance || v instanceof SpellAbility) {
            SpellAbility sa = v instanceof SpellAbility ? (SpellAbility) v : ((SpellAbilityStackInstance) v).getSpellAbility();
            String k = key(g, sa);
            if (k == null) {
                return;
            }
            sb.append("{\"ak\":\"").append(k).append('"');
            if (unwrap(sa).getHostCard() != null) {
                sb.append(",\"e\":").append(unwrap(sa).getHostCard().getId());
            }
            sb.append('}');
        } else if (v instanceof Iterable && depth == 0) {
            for (Object o : (Iterable<?>) v) {
                causeRefs(g, parts, role, o, 1);
            }
            return;
        } else {
            return;
        }
        parts.add(sb.append('}').toString());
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

    // ------------------------------------------------------------------
    // the priority listing

    /** Runs a listing or a test so that it leaves no mark on the game: the
     *  scratch random stream, the seat's AI memory put back, and the probe
     *  mark up, so a callback reached inside is never an ask. */
    private static boolean off(String part) {
        return V2Frame.SKIP.contains(part);
    }

    /** The mana test marks a mana ability not undoable (GameActionUtil.generatedMana), and the mark is
     *  part of the score that orders the heuristic's mana sources
     *  (SpellAbility.calculateScoreForManaAbility). A listing puts every mark back as it found it:
     *  without that, 10 of 240 heuristic games play differently under the writer, and with it 1
     *  (-Danvil.v2.skip=l-undoable switches it off). */
    private static final boolean KEEP_UNDOABLE = !V2Frame.SKIP.contains("l-undoable");
    private static final java.lang.reflect.Field UNDOABLE = undoableField();

    private static java.lang.reflect.Field undoableField() {
        try {
            java.lang.reflect.Field f = SpellAbility.class.getDeclaredField("undoable");
            f.setAccessible(true);
            return f;
        } catch (ReflectiveOperationException | RuntimeException e) {
            return null;
        }
    }

    /** Diagnostic (-Danvil.v2.keep=ids): a listing makes abilities, and each takes the next number of a
     *  static counter, so every ability made after it has another id than in a game with no listing. */
    private static final boolean KEEP_IDS = System.getProperty("anvil.v2.keep", "").contains("ids");
    private static final java.lang.reflect.Field[] ID_COUNTERS = idCounters();

    private static java.lang.reflect.Field[] idCounters() {
        List<java.lang.reflect.Field> out = new ArrayList<>();
        for (Class<?> c : new Class<?>[] {SpellAbility.class, forge.game.replacement.ReplacementEffect.class,
                forge.game.staticability.StaticAbility.class, forge.game.trigger.Trigger.class,
                forge.game.spellability.SpellAbilityStackInstance.class}) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField("maxId");
                f.setAccessible(true);
                out.add(f);
            } catch (ReflectiveOperationException | RuntimeException e) {
                // left out
            }
        }
        return out.toArray(new java.lang.reflect.Field[0]);
    }

    private static java.util.IdentityHashMap<SpellAbility, Boolean> undoables(Game g) {
        java.util.IdentityHashMap<SpellAbility, Boolean> out = new java.util.IdentityHashMap<>();
        try {
            for (Card c : g.getCardsInGame()) {
                for (SpellAbility sa : c.getAllSpellAbilities()) {
                    for (SpellAbility t = sa; t != null; t = t.getSubAbility()) {
                        out.put(t, UNDOABLE.getBoolean(t));
                    }
                }
                for (SpellAbility sa : c.getManaAbilities()) {
                    for (SpellAbility t = sa; t != null; t = t.getSubAbility()) {
                        out.put(t, UNDOABLE.getBoolean(t));
                    }
                }
            }
        } catch (ReflectiveOperationException | RuntimeException e) {
            V2Frame.count(g, "keep_undoable_error");
        }
        return out;
    }

    static <T> T quiet(Player p, Supplier<T> body) {
        Map<AiCardMemory.MemoryType, Set> saved = null;
        try {
            saved = off("l-mem") ? null : AiCardMemory.snapshotAll(p);
        } catch (RuntimeException ignored) {
        }
        final java.util.IdentityHashMap<SpellAbility, Boolean> undo =
                KEEP_UNDOABLE && UNDOABLE != null ? undoables(p.getGame()) : null;
        int[] ids = null;
        if (KEEP_IDS) {
            ids = new int[ID_COUNTERS.length];
            for (int i = 0; i < ids.length; i++) {
                try {
                    ids[i] = ID_COUNTERS[i].getInt(null);
                } catch (ReflectiveOperationException e) {
                    ids[i] = -1;
                }
            }
        }
        V2Probe.enter();
        try {
            return AnvilOptions.withScratchRng(body);
        } finally {
            V2Probe.exit();
            if (ids != null) {
                for (int i = 0; i < ids.length; i++) {
                    try {
                        if (ids[i] >= 0 && ID_COUNTERS[i].getInt(null) != ids[i]) {
                            ID_COUNTERS[i].setInt(null, ids[i]);
                            V2Frame.count(p.getGame(), "kept_ids");
                        }
                    } catch (ReflectiveOperationException e) {
                        V2Frame.count(p.getGame(), "keep_ids_error");
                    }
                }
            }
            if (undo != null) {
                try {
                    for (Map.Entry<SpellAbility, Boolean> e : undo.entrySet()) {
                        if (UNDOABLE.getBoolean(e.getKey()) != e.getValue()) {
                            UNDOABLE.setBoolean(e.getKey(), e.getValue());
                            V2Frame.count(p.getGame(), "kept_undoable");
                        }
                    }
                } catch (ReflectiveOperationException | RuntimeException e) {
                    V2Frame.count(p.getGame(), "keep_undoable_error");
                }
            }
            try {
                if (!off("l-mem")) {
                    AiCardMemory.restoreAll(p, saved);
                }
            } catch (RuntimeException ignored) {
            }
        }
    }

    /** What the seat may play now: every base ability, each alternative cost
     *  and each combination of optional costs as its own option, kept when it
     *  can be played and paid; then the land plays. */
    static List<Built> listing(Game g, Player p) {
        if (V2Frame.SKIP.contains("listing")) {
            return new ArrayList<>();
        }
        if (V2Audit.on() && V2Audit.MODE.contains("listing")) {
            return V2Audit.around(g, "listing", "seat " + g.getRegisteredPlayers().indexOf(p), () -> listing0(g, p));
        }
        return listing0(g, p);
    }

    private static List<Built> listing0(Game g, Player p) {
        return quiet(p, () -> {
            List<SpellAbility> found = new ArrayList<>();
            CardCollection cards = ComputerUtilCard.dedupeCards(ComputerUtilAbility.getAvailableCards(g, p));
            if (!off("l-memo")) {
                ComputerUtilMana.armSourceMemo(p);
            }
            try {
                for (SpellAbility base : off("l-all") ? new ArrayList<SpellAbility>()
                        : ComputerUtilAbility.getSpellAbilities(cards, p)) {
                    if (!off("l-setap")) {
                        base.setActivatingPlayer(p);
                    }
                    for (SpellAbility withAdd : off("l-add") ? List.of(base) : GameActionUtil.getAdditionalCostSpell(base)) {
                        List<SpellAbility> variants = new ArrayList<>();
                        variants.add(withAdd);
                        if (!off("l-alt")) {
                            variants.addAll(GameActionUtil.getAlternativeCosts(withAdd, p, false));
                        }
                        for (SpellAbility v : variants) {
                            v.setActivatingPlayer(p);
                            List<OptionalCostValue> costs = off("l-opt") ? new ArrayList<OptionalCostValue>()
                                    : GameActionUtil.getOptionalCostValues(v);
                            keep(g, p, found, v);
                            int n = costs.size();
                            if (n == 0) {
                                continue;
                            }
                            if (n > MAX_OPTIONAL) {
                                V2Frame.count(g, "optional_costs_capped");
                                keep(g, p, found, GameActionUtil.addOptionalCosts(v, costs));
                                continue;
                            }
                            for (int mask = 1; mask < (1 << n); mask++) {
                                List<OptionalCostValue> pick = new ArrayList<>();
                                for (int i = 0; i < n; i++) {
                                    if ((mask & (1 << i)) != 0) {
                                        pick.add(costs.get(i));
                                    }
                                }
                                keep(g, p, found, GameActionUtil.addOptionalCosts(v, pick));
                            }
                        }
                    }
                }
            } finally {
                ComputerUtilMana.disarmSourceMemo();
            }
            CardCollectionView lands = off("l-lands") ? null : ComputerUtilAbility.getAvailableLandsToPlay(g, p);
            if (lands != null) {
                for (Card land : lands) {
                    for (SpellAbility sa : land.getAllPossibleAbilities(p, true)) {
                        if (sa.isLandAbility()) {
                            sa.setActivatingPlayer(p);
                            if (sa.canPlay()) {
                                found.add(sa);
                            }
                        }
                    }
                }
            }
            List<Built> built = new ArrayList<>();
            if (off("l-build")) {
                return built;
            }
            for (SpellAbility sa : found) {
                built.add(build(g, p, sa, true));
            }
            return merge(g, built, false);
        });
    }

    private static void keep(Game g, Player p, List<SpellAbility> found, SpellAbility sa) {
        try {
            sa.setActivatingPlayer(p);
            if (sa.isLandAbility() || (!off("l-canplay") && !sa.canPlay())
                    || (!off("l-restr") && !CastPlanRealizer.passesRestrictions(g, p, sa))) {
                return;
            }
            if (p.getController() instanceof PlayerControllerAi
                    && ((PlayerControllerAi) p.getController()).getAi().hasFailedToCast(sa)) {
                return;
            }
            boolean pays;
            if (off("l-pay")) {
                pays = true;
            } else if (off("l-pay-mana")) {
                pays = sa.getPayCosts() == null || AnvilOptions.withScratchRng(
                        () -> forge.game.cost.CostPayment.canPayAdditionalCosts(sa.getPayCosts(), sa, false, p));
            } else if (off("l-pay-add")) {
                pays = sa.getPayCosts() == null || AnvilOptions.withScratchRng(
                        () -> ComputerUtilMana.canPayManaCost(sa.getPayCosts(), sa, p, 0, false));
            } else if (V2Audit.on() && !V2Audit.MODE.contains("listing")) {
                pays = V2Audit.around(g, "payable", sa.getHostCard() + " / " + sa,
                        () -> AnvilOptions.payable(g, p, sa));
            } else {
                pays = AnvilOptions.payable(g, p, sa);
            }
            if (pays) {
                found.add(sa);
            }
        } catch (RuntimeException e) {
            V2Frame.count(g, "listing_error:" + e.getClass().getSimpleName());
        }
    }

    static String trunc(String s) {
        return s.length() > 120 ? s.substring(0, 120) : s;
    }
}
