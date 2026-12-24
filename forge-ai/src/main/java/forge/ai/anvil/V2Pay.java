package forge.ai.anvil;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;

import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.card.Card;
import forge.game.zone.ZoneType;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.mana.Mana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.player.PlaySpellAbility;
import forge.game.player.Player;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;

/**
 * The model's seat pays mana as a person does (v2 interface, version 5, points 13 to 16): one ask for each source,
 * on the engine's own road for a person's payment ({@code applyManaToCost}). A source is a mana ability the seat
 * may activate that makes mana some unpaid part of the cost takes, floating mana of one colour, or life for a
 * part that life may pay. The engine puts the mana on the cost's parts, as it does for a person. There is no
 * cancel: a payment with no source left fails, and where it is the payment of an action the seat chose, the
 * action is undone and the option closed, as after any refusal.
 *
 * This is the screenless twin of forge-gui's {@code InputPayMana} and {@code InputPayManaOfCostPayment}; where it
 * differs from them it says so.
 */
final class V2Pay {
    /** The asks are filed under the callback the engine asks for a payment by; its one caller of
     *  {@code applyManaToCost} makes one invocation of either one invocation of the other. */
    static final String CB = "payManaCost(ManaCost,CostPartMana,SpellAbility,String,ManaConversionMatrix,boolean)";
    static final String CONVOKE =
            "chooseCardsForConvokeOrImprovise(SpellAbility,ManaCost,CardCollectionView,boolean,boolean,Integer)";
    static final String DELVE = "chooseCardsToDelve(int,CardCollection)";

    /** Sources alike in everything the seat is shown are one option (point 14); off: one option a source. */
    private static final boolean MERGE = !Boolean.getBoolean("anvil.v2.pay.nomerge");
    /** A source is offered only while the bound of the listing's mana test says the rest can be covered (15). */
    private static final boolean BOUND = !Boolean.getBoolean("anvil.v2.pay.nobound");

    private V2Pay() {
    }

    static final class Opt {
        /** 'a': a mana ability; 'f': floating mana of a colour; 'l': life for a Phyrexian part; 'b': life for a
         *  black part (a static that lets its player pay life for black mana). */
        char kind;
        SpellAbility ma;
        byte color;
        V2Opt.Built built;
        String same;
        int n = 1;
        String json;
        /** For a source read ahead: the colours it may make that leave the rest of the cost coverable; 0, any. */
        byte viable;
        /** The audit of the cuts (V2Judge.collecting): the bound would not offer it, and the colours it would let
         *  it make (0, any). */
        boolean cut;
        byte viableCut;
        /** The kind of the cut: "pay_source" by the bound, "pay_elig" by the engine's eligibility test (a wide
         *  judged play alone offers such a source). */
        String cutKind = "pay_source";
        boolean inelig;
        /** In a wide judged play: a source the live seat would have merged into the first alike. */
        boolean twin;
        /** The abilities of the sources merged into this one beside its own; null: none. */
        List<SpellAbility> alike;

        /** A replay of the heuristic's payment (interface version 7) taps the source the heuristic tapped, which may
         *  be another than the first of those the option stands for. False: it stands for no such source. */
        boolean take(java.util.function.Predicate<SpellAbility> which) {
            if (which.test(ma)) {
                return true;
            }
            for (SpellAbility m : alike == null ? List.<SpellAbility>of() : alike) {
                if (which.test(m)) {
                    ma = m;
                    return true;
                }
            }
            return false;
        }
    }

    /** The mana a payment can see: what floats and what is on the cost, by identity. */
    private static java.util.Set<Mana> manaNow(ManaPool pool, SpellAbility sa) {
        final java.util.Set<Mana> out = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        for (Mana m : pool) {
            out.add(m);
        }
        out.addAll(sa.getPayingMana());
        return out;
    }

    /**
     * What is left of a cost once one unit of `color` from a card is put on it, by the engine's own choice of the
     * part a colour pays ({@code ManaCostBeingPaid.getShardToPayByPriority}); null where the colour pays nothing.
     * Mana of a card that is not snow pays no snow part.
     */
    private static List<ManaCostShard> after(ManaCostBeingPaid cost, byte color, ManaPool pool, boolean snow) {
        final ManaCostBeingPaid sim = new ManaCostBeingPaid(cost);
        final int kept = snow ? 0 : sim.getUnpaidShards(ManaCostShard.S);
        if (kept > 0) {
            sim.decreaseShard(ManaCostShard.S, kept);
        }
        if (sim.isPaid() || !sim.ai_payMana(MagicColor.toShortString(color), pool)) {
            return null;
        }
        final List<ManaCostShard> left = new ArrayList<>(sim.getUnpaidShards());
        for (int i = 0; i < kept; i++) {
            left.add(ManaCostShard.S);
        }
        return left;
    }

    /** What is left of a cost, as identities: each part that is not generic as a symbol, then the generic count. */
    static String need(ManaCostBeingPaid cost) {
        StringBuilder sb = new StringBuilder("[");
        int generic = 0;
        for (ManaCostShard sh : cost.getUnpaidShards()) {
            if (sh == ManaCostShard.GENERIC) {
                generic++;
                continue;
            }
            String name = sh.toString().replace("{", "").replace("}", "");
            sb.append(sb.length() > 1 ? "," : "").append("{\"sy\":").append(Obs.q(name)).append(",\"sp\":\"mana\"}");
        }
        if (generic > 0) {
            sb.append(sb.length() > 1 ? "," : "").append("{\"num\":").append(generic).append('}');
        }
        return sb.append(']').toString();
    }

    /** -Danvil.v2.pay.noahead: a simple source's unit is not read ahead (a diagnostic). */
    static boolean ahead = !Boolean.getBoolean("anvil.v2.pay.noahead");

    private static final String[] MANA_NAMES = {"W", "U", "B", "R", "G", "C"};

    /** The mana abilities of a card that its player may activate now, with their alternative costs: forge-gui's
     *  {@code InputPayMana.getAllManaAbilities}. */
    private static List<SpellAbility> abilities(Card card, Player p) {
        List<SpellAbility> out = new ArrayList<>();
        for (SpellAbility ma : card.getManaAbilities()) {
            out.add(ma);
            out.addAll(GameActionUtil.getAlternativeCosts(ma, p, false));
        }
        out.removeIf(ma -> {
            ma.setActivatingPlayer(p);
            return !ma.canPlay(true);
        });
        return out;
    }

    /** What the seat is shown of a permanent beside which permanent it is; null where it is like no other: it is
     *  not in play, something is attached to it or it to something, it is in combat, or the stack names it. */
    private static String shown(Game g, Card c) {
        if (!c.isInPlay() || c.hasCardAttachments() || c.getAttachedTo() != null || c.isFaceDown()) {
            return null;
        }
        if (g.getCombat() != null && (g.getCombat().isAttacking(c) || g.getCombat().isBlocking(c))) {
            return null;
        }
        for (SpellAbilityStackInstance si : g.getStack()) {
            SpellAbility on = si.getSpellAbility();
            if (on != null && on.getHostCard() == c) {
                return null;
            }
            if (si.getTargetChoices() != null) {
                for (Object t : si.getTargetChoices()) {
                    if (t == c) {
                        return null;
                    }
                }
            }
        }
        forge.game.card.CardView v = c.getView();
        if (v != null && ((v.getChosenColors() != null && !v.getChosenColors().isEmpty())
                || (v.getChosenType() != null && !v.getChosenType().isEmpty())
                || (v.getChosenType2() != null && !v.getChosenType2().isEmpty())
                || (v.getChosenNumber() != null && !v.getChosenNumber().isEmpty()) || v.getChosenPlayer() != null
                || (v.getChosenCards() != null && !v.getChosenCards().isEmpty())
                || (v.getNamedCard() != null && !v.getNamedCard().isEmpty()))) {
            return null;
        }
        StringBuilder sb = new StringBuilder(64);
        sb.append(V2Know.nameOf(c)).append('|').append(c.getController().getId()).append('|')
                .append(c.getOwner().getId()).append('|').append(c.isToken() || c.isTokenCard() ? 't' : '-')
                .append(c.isTapped() ? 'T' : '-').append(c.isSick() ? 's' : '-').append('|').append(c.getDamage());
        if (c.isCreature()) {
            sb.append('|').append(c.getNetPower()).append('/').append(c.getNetToughness());
        }
        sb.append('|').append(c.getCounters()).append('|').append(c.getType()).append('|')
                .append(c.getKeywords()).append('|').append(c.getHiddenExtrinsicKeywords());
        for (SpellAbility ab : c.getAllSpellAbilities()) {
            sb.append('|').append(V2Opt.key(g, ab));
        }
        sb.append('|').append(c.getStaticAbilities().size()).append('|').append(c.getTriggers().size()).append('|')
                .append(c.getReplacementEffects().size());
        return sb.toString();
    }

    /** The options of a payment's next step, for a test. */
    static List<String> optionsFor(Game g, Player p, ManaCostBeingPaid cost, SpellAbility sa) {
        final List<String> out = new ArrayList<>();
        for (Opt o : options(null, g, p, cost, sa, 0, false,
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()))) {
            out.add(o.json);
        }
        return out;
    }

    /** Whether mana is spent as though it were of another colour or type, or snow mana as any colour. */
    private static boolean converted(ManaPool pool) {
        boolean converted = pool.isSnowForColor();
        for (final byte color : ManaAtom.MANATYPES) {
            converted |= pool.getPossibleColorUses(color) != color;
        }
        return converted;
    }

    private static List<Opt> options(V2Controller seat, Game g, Player p, ManaCostBeingPaid cost, SpellAbility sa,
            int life, boolean effect, java.util.Set<SpellAbility> shut) {
        final ManaPool pool = p.getManaPool();
        final List<Opt> out = new ArrayList<>();
        byte canUse = 0;
        for (final byte color : ManaAtom.MANATYPES) {
            if (cost.isAnyPartPayableWith(color, pool)) {
                canUse |= color;
            }
        }
        if (cost.isAnyPartPayableWith((byte) ManaAtom.GENERIC, pool)) {
            canUse |= ManaAtom.GENERIC;
        }
        // floating mana, by colour: the pool spends the first of the colour that may be spent on this
        for (int i = 0; i < ManaAtom.MANATYPES.length; i++) {
            final byte color = ManaAtom.MANATYPES[i];
            for (Mana m : pool) {
                if (m.getColor() != color || !m.meetsManaRestrictions(sa)
                        || !sa.allowsPayingWithShard(m.getSourceCard(), color)) {
                    continue;
                }
                if (cost.isNeeded(m, pool)) {
                    Opt o = new Opt();
                    o.kind = 'f';
                    o.color = color;
                    o.json = V2Opt.sym("mana", MANA_NAMES[i]);
                    out.add(o);
                }
                break;
            }
        }
        // life, as a person pays it by choosing their own life total
        if (p.canPayLife(life + 2, effect, sa)) {
            if (cost.containsPhyrexianMana()) {
                Opt o = new Opt();
                o.kind = 'l';
                o.json = V2Opt.lit("life");
                out.add(o);
            } else if (p.hasKeyword("PayLifeInsteadOf:B") && cost.hasAnyKind(ManaAtom.BLACK)) {
                Opt o = new Opt();
                o.kind = 'b';
                o.json = V2Opt.lit("life");
                out.add(o);
            }
        }
        if (canUse == 0) {
            return out;
        }
        final Card host = sa.getHostCard();
        final boolean tapsHost = sa.getPayCosts() != null && sa.getPayCosts().hasTapCost();
        final List<Card> cards = V2Opt.sources(g, p);
        final List<Opt> sources = new ArrayList<>();
        // a wide judged play offers what the seat's own payment narrows away before any bound, each as a cut of
        // its own kind (registry O-201)
        final boolean wide = V2Judge.wide();
        final Map<Card, Boolean> added = new java.util.IdentityHashMap<>();
        for (Card c : cards) {
            if (c.getManaAbilities().isEmpty()) {
                continue;
            }
            for (SpellAbility ma : abilities(c, p)) {
                ma.setActivatingPlayer(p);
                if (shut.contains(ma)) {
                    continue;
                }
                // not a source for this payment by the engine's test; or the ability paid for taps its own card as
                // a cost, so that tapping it for mana leaves that cost unpaid
                final boolean tapsIt = ma.getPayCosts() != null && ma.getPayCosts().hasTapCost();
                final boolean own = tapsHost && c == host && tapsIt;
                // a source whose own mana cannot pay is still one where a trigger adds mana at its tap, which
                // carries none of the ability's restrictions (Untaidake under Wild Growth; checker B's N7, 12-21)
                final boolean inelig = own || !ma.isManaAbilityFor(sa, canUse)
                        && !(tapsIt && added.computeIfAbsent(c, k -> V2Check.tapAdds(g, p, k)));
                if (inelig && !wide) {
                    continue;
                }
                Opt o = new Opt();
                o.kind = 'a';
                o.ma = ma;
                o.inelig = inelig;
                o.built = V2Opt.build(g, p, ma, false);
                String shown = MERGE ? shown(g, c) : null;
                String id = o.built.id;
                int e = id.indexOf(",\"e\":");
                o.same = shown == null ? null
                        : (e < 0 ? id : id.substring(0, e)) + "|" + o.built.occ + "|" + o.built.cost + "|" + shown;
                sources.add(o);
            }
        }
        // the bound: a source after whose use the rest cannot be covered is not offered. Where it would close
        // every source it is not believed, and all are offered.
        // The bound reads a part's payers by colour. Mana spent as though it were another colour or type (a card
        // played by an effect that says so, a granted conversion, snow for a colour) is not read by it, so there
        // every source is offered.
        final boolean converted = converted(pool);
        if (converted && !sources.isEmpty()) {
            V2Frame.count(g, "pay_unbound:convert");
        }
        // the audit of the cuts reads the bound in a judged play without applying it (V2Judge.collecting)
        final boolean collect = V2Judge.collecting();
        if (BOUND && !converted && (!V2Judge.free() || collect)) {
            final V2Check.Board b = V2Check.board(g, p, cards);
            final List<ManaCostShard> left = cost.getUnpaidShards();
            final List<Opt> open = new ArrayList<>();
            for (Opt o : sources) {
                if (o.inelig) {
                    continue;       // the bound reads the sources the live seat is offered
                }
                V2Check.Source used = null;
                for (V2Check.Source s : b.sources) {
                    if (s.ma == o.ma) {
                        used = s;
                        break;
                    }
                }
                boolean ok;
                if (used != null && ahead && V2Check.simple(used)) {
                    // its one unit goes on the part the engine picks for its colour: the rest is read after that,
                    // colour by colour, and the colours that strand the rest are not made
                    final int mask = used.masks.get(0)[0];
                    byte viable = 0;
                    try {
                        for (final byte color : ManaAtom.MANATYPES) {
                            if ((mask & color) == 0 || !cost.isAnyPartPayableWith(color, pool)) {
                                continue;
                            }
                            final List<ManaCostShard> then = after(cost, color, pool, used.host.isSnow());
                            if (then != null && V2Check.rest(b, sa, then, used, true)) {
                                viable |= color;
                            }
                        }
                        ok = viable != 0;
                        o.viable = viable;
                    } catch (RuntimeException e) {
                        ok = V2Check.rest(b, sa, left, used);
                    }
                } else {
                    ok = V2Check.rest(b, sa, left, used);
                }
                if (V2Judge.plant("source")) {
                    // a planted unsound bound (Opus's of 12-21): a source that costs more than its tap is never
                    // offered, and one that costs its tap alone always is
                    ok = !(o.ma.getPayCosts() != null && o.ma.getPayCosts().getCostParts().size() > 1);
                }
                if (V2Judge.plant("early") && sa.getPayingMana().isEmpty() && o.ma.getPayCosts() != null
                        && o.ma.getPayCosts().getCostParts().size() > 1) {
                    // planted (the breaker review of 12-21): a source that costs more than its tap is not offered
                    // while nothing has been paid, a cut that is wrong only as a first pick
                    ok = false;
                }
                if (V2Judge.plant("outer") && sa.isSpell() && "Mountain".equals(o.ma.getHostCard().getName())) {
                    // planted (the attribution review of 12-21): a Mountain is not offered toward a spell's cost,
                    // and is offered toward a mana ability's
                    ok = false;
                }
                if (V2Judge.plant("colour") && Integer.bitCount(o.viable & 0xff) > 1) {
                    o.viable = (byte) Integer.lowestOneBit(o.viable & 0xff);     // planted: one colour alone
                }
                if (ok) {
                    open.add(o);
                } else {
                    V2Frame.count(g, "pay_source_closed");
                }
            }
            if (collect) {
                final boolean dead = open.isEmpty() && !V2Check.rest(b, sa, left, null);
                for (Opt o : sources) {
                    if (o.inelig) {
                        continue;
                    }
                    o.cut = dead || (!open.isEmpty() && !open.contains(o));
                    o.viableCut = o.viable;
                    o.viable = 0;
                }
                for (Opt o : out) {
                    o.cut = dead;
                }
            } else if (open.isEmpty() && !V2Check.rest(b, sa, left, null)) {
                // no source, and the whole of what is left cannot be covered by everything the seat can make, its
                // floating mana counted and a Phyrexian part taken as paid with life: the payment ends here, before
                // anything more is tapped or spent for it (interface version 6, point 6). Floating mana or life
                // offered beside no source would only put the dead end off.
                V2Frame.count(g, "pay_unpayable");
                return new ArrayList<>();
            }
            if (collect || sources.isEmpty()) {
                // nothing to close: the floating mana and the life stand as they are (or the cuts are only read)
            } else if (open.isEmpty()) {
                V2Frame.count(g, "pay_bound_closed_all");
                for (Opt o : sources) {
                    o.viable = 0;
                }
            } else {
                sources.retainAll(open);
            }
        }
        for (Opt o : sources) {
            if (o.inelig) {
                o.cut = true;
                o.cutKind = "pay_elig";
            }
        }
        // sources alike in everything the seat is shown are one option, which is the first of them
        final Map<String, Opt> firsts = new LinkedHashMap<>();
        for (Opt o : sources) {
            Opt first = o.same == null ? null : firsts.get(o.same);
            if (first != null && wide) {
                o.twin = true;      // a wide judged play picks each of them apart
                out.add(o);
                continue;
            }
            if (first != null) {
                first.n++;
                if (first.alike == null) {
                    first.alike = new ArrayList<>();
                }
                first.alike.add(o.ma);
                continue;
            }
            if (o.same != null) {
                firsts.put(o.same, o);
            }
            out.add(o);
        }
        for (Opt o : out) {
            if (o.kind == 'a') {
                if (o.n > 1) {
                    o.built.f = (o.built.f.isEmpty() ? "" : o.built.f + ",") + "\"n\":" + o.n;
                    V2Frame.count(g, "pay_sources_merged");
                }
                o.json = o.built.json();
            }
        }
        return out;
    }

    /**
     * Pays `cost` for `sa` from the seat's answers. `rest`: the heuristic pays what is left, which is what
     * happens at a fault of a step (a step has no stock answer of its own) and in a game that is void.
     */
    /** Whether a payment that reached no source was short whatever the order of its picks: every part left is
     *  generic, so any mana pays it; no untapped card of the seat's with a mana ability is left to make more; and
     *  every mana ability of the seat's cards costs a tap alone, so that what its sources made together did not
     *  depend on the order or the ability picked (a filter land, an altar, a source paid with another's mana).
     *  Where that is not known the failure is the last pick's, as before. */
    private static boolean short_(Game g, Player p, ManaCostBeingPaid cost) {
        for (ManaCostShard sh : cost.getUnpaidShards()) {
            if (sh != ManaCostShard.GENERIC && sh != ManaCostShard.X) {
                return false;
            }
        }
        // what a tap made must not have depended on the ability picked: no trigger or replacement that reads the
        // mana made (Forsaken Monument adds {C} to a tap for {C} and nothing to Wastes' {B} under Urborg), and
        // below, one amount for every ability of a card, none of it restricted (Eldrazi Temple's {C} and its
        // {C}{C} for Eldrazi; checker A's A1 and the Opus review's N8, 12-21)
        if (V2Check.manaWatched(g)) {
            return false;
        }
        for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
            if (c.getManaAbilities().isEmpty()) {
                continue;
            }
            if (!c.isTapped()) {
                return false;
            }
            String amount = null;
            for (SpellAbility ma : c.getManaAbilities()) {
                final forge.game.cost.Cost mc = ma.getPayCosts();
                if (mc == null || !mc.hasTapCost() || mc.getCostParts().size() != 1) {
                    return false;
                }
                final forge.game.spellability.AbilityManaPart mp = ma.getManaPart();
                final String n = ma.getParamOrDefault("Amount", "1");
                final String made = mp == null ? null : mp.getOrigProduced();
                if (mp == null || ma.getSubAbility() != null || !org.apache.commons.lang3.StringUtils.isNumeric(n)
                        || (amount != null && !amount.equals(n)) || made == null || made.contains("Special")
                        || (made.trim().contains(" ") && !made.startsWith("Combo"))
                        || !isEmpty(mp.getManaRestrictions()) || !isEmpty(mp.getExtraManaRestriction())) {
                    return false;
                }
                amount = n;
            }
        }
        return true;
    }

    private static boolean isEmpty(String s) {
        return s == null || s.isEmpty();
    }

    static boolean pay(V2Controller seat, V2Asks asks, ManaCostBeingPaid cost, SpellAbility sa,
            ManaConversionMatrix matrix, boolean effect, boolean marked, BooleanSupplier rest) {
        final Player p = seat.getPlayer();
        final Game g = seat.getGame();
        final ManaPool pool = p.getManaPool();
        if (matrix != null) {
            pool.applyCardMatrix(matrix);
        }
        p.pushPaidForSA(sa);
        sa.setManaCostBeingPaid(cost);
        int life = 0;
        int stalls = 0;
        // a source whose activation the engine refused, or that put nothing toward the cost, is closed for the
        // rest of this payment, as a refused action is closed for the rest of its priority
        final java.util.Set<SpellAbility> shut = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        final java.util.Map<V2Excl, Integer> began = asks.stepsNow();
        // the audit of the cuts: each cut pick of this payment with the mana that came of it, to be read when the
        // payment has stood
        final List<Object[]> pending = new ArrayList<>();
        try (V2Asks.Call call = asks.call(CB)) {
            while (!cost.isPaid()) {
                if (matrix != null) {
                    pool.applyCardMatrix(matrix);
                }
                final List<Opt> opts = options(seat, g, p, cost, sa, life, effect, shut);
                if (opts.isEmpty() || stalls > 2) {
                    V2Frame.count(g, opts.isEmpty() ? "pay_dead_end" : "pay_stalled");
                    if (AUDIT) {
                        audit(g, p, cost, sa, effect, opts.isEmpty() ? "dead_end" : "stalled");
                    }
                    if (marked) {
                        if (opts.isEmpty() && short_(g, p, cost)) {
                            // no order of sources could have paid: the failure is the cost's, set before the
                            // payment (an X too large), and not its last pick (Neon's review of the build, N8)
                            V2Frame.count(g, "pay_short");
                            asks.blameBefore(began);
                        }
                        return false;       // the action is undone and its option closed
                    }
                    // no mark stands (a payment at resolution): what was paid stays paid, so the heuristic pays
                    // what is left where it can, and the seat's asks so far stand as a refused invocation
                    asks.redo(call, "dead_end");
                    V2Frame.count(g, "pay_rest_stock");
                    final boolean ok = asks.asFault(() -> rest.getAsBoolean());
                    if (!ok) {
                        V2Frame.count(g, "pay_failed_unmarked");
                    }
                    return settle(p, sa, life, effect, ok);
                }
                V2Ask a = asks.about(new V2Ask(CB, "one"), sa);
                a.step = "source";
                a.need = need(cost);
                a.objs = opts;
                for (Opt o : opts) {
                    a.opts.add(o.json);
                }
                final Opt o;
                final long picked;
                try {
                    o = opts.get(asks.step(a).get(0));
                    picked = V2Frame.lastAsk(g);
                } catch (V2Asks.StepFault e) {
                    if (asks.lost()) {
                        return settle(p, sa, life, effect, asks.voided(() -> rest.getAsBoolean()));
                    }
                    // What the seat paid before the fault stays paid, so its answers stand and no mark takes
                    // them back: the fault's own row says where the seat's part of the payment ended.
                    final String why = e.why == null ? "record" : e.why;
                    asks.count("fault:" + CB + ":" + why);
                    return settle(p, sa, life, effect, asks.asFault(() -> rest.getAsBoolean()));
                }
                final int before = cost.getUnpaidShards().size();
                final int floating = pool.totalMana();
                final boolean reads = V2Judge.collecting() || V2Judge.wide();
                final java.util.Set<Mana> had = reads && o.kind == 'a' ? manaNow(pool, sa) : null;
                final int cutsAt = V2Judge.cutsAt();
                String cutWhat = !o.cut ? null : o.cutKind + ":" + a.opts.get(opts.indexOf(o)) + " need " + a.need;
                if (o.cut) {
                    V2Judge.tried(o.cutKind);
                }
                if (o.twin) {
                    V2Judge.tried("pay_twin");
                }
                if (o.kind == 'f') {
                    pool.tryPayCostWithColor(o.color, sa, cost, sa.getPayingMana());
                } else if (o.kind == 'l') {
                    if (cost.payPhyrexian()) {
                        sa.setSpendPhyrexianMana(true);
                        life += 2;
                    }
                } else if (o.kind == 'b') {
                    cost.decreaseShard(ManaCostShard.BLACK, 1);
                    life += 2;
                } else {
                    final String[] note = new String[1];
                    final List<Mana> cutColours = new ArrayList<>();
                    final String failed = activate(seat, p, pool, cost, sa, o.ma, o.viable, o.viableCut, a.need,
                            note, cutColours);
                    if (failed != null) {
                        // the pick and what the activation asked did not stand, and the payment goes on
                        // (interface version 6, point 10)
                        asks.replayRefused(CB);
                        V2Frame.drop(g, p, call.id, picked, failed);
                        // nor does a cut answer taken inside it, in its own payment: the engine took it back
                        V2Judge.cutsBack(cutsAt);
                    } else if (had != null) {
                        if (note[0] != null) {
                            cutWhat = note[0] + " need " + a.need;
                        }
                        if (note[0] != null && note[0].startsWith("pay_combo")) {
                            pending.add(new Object[] {cutWhat, null});  // read dead whatever is spent after it
                        } else if (cutWhat != null) {
                            // the mana that came of the pick, its triggers' among it (Wild Growth on a land)
                            final java.util.Set<Mana> came = manaNow(pool, sa);
                            came.removeAll(had);
                            // not the mana another card's ability made as the seat paid this pick's own cost: what
                            // is left of it came of that source, which the seat is offered (Rakdos Carnarium's {B}
                            // beside Arena of Glory)
                            final Card picked0 = o.ma.getHostCard();
                            came.removeIf(m -> {
                                final forge.game.spellability.AbilityManaPart part = m.getManaAbility();
                                final SpellAbility from = part == null ? null : part.getSourceSA();
                                return from != null && from.getRootAbility().isActivatedAbility()
                                        && from.getHostCard() != picked0;
                            });
                            pending.add(new Object[] {cutWhat, came});
                        }
                        for (Mana m : cutColours) {
                            final java.util.Set<Mana> one =
                                    java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                            one.add(m);
                            pending.add(new Object[] {"pay_colour:" + m + " of " + o.ma.getHostCard() + " need "
                                    + a.need, one});
                        }
                    }
                }
                final boolean moved = cost.getUnpaidShards().size() < before || pool.totalMana() != floating;
                if (o.cut && o.kind != 'a' && cost.getUnpaidShards().size() < before) {
                    // floating mana or life taken where the bound read the payment dead
                    V2Judge.stand("pay_source:" + a.opts.get(opts.indexOf(o)) + " need " + a.need);
                }
                if (!moved && o.kind == 'a') {
                    shut.add(o.ma);
                    V2Frame.count(g, "pay_source_refused");
                }
                stalls = moved || o.kind == 'a' ? 0 : stalls + 1;
            }
            if (life > 0) {
                p.payLife(life, sa, effect);
            }
            // the audit of the cuts: a cut pick stands where mana that came of it is on the cost now that the cost
            // is paid. Mana that only floated (a land that is not snow tapped for {S}) took nothing the bound kept
            // from the seat, and what a refused activation took was taken back (registry O-201).
            for (Object[] cutPick : pending) {
                if (cutPick[1] == null) {
                    V2Judge.stand((String) cutPick[0]);
                    continue;
                }
                for (Mana m : sa.getPayingMana()) {
                    if (((java.util.Set<?>) cutPick[1]).contains(m)) {
                        V2Judge.stand((String) cutPick[0]);
                        break;
                    }
                }
            }
            return true;
        } finally {
            sa.setManaCostBeingPaid(null);
            p.popPaidForSA();
        }
    }

    /** The end of a payment the heuristic finished: the life the seat chose for parts of it is paid where the
     *  payment stands, as it is at the end of a payment the seat finished itself. */
    private static boolean settle(Player p, SpellAbility sa, int life, boolean effect, boolean ok) {
        if (ok && life > 0) {
            p.payLife(life, sa, effect);
        }
        return ok;
    }

    /** A person's click on a source: the colours it may make are those the cost needs, its ability is played on
     *  the engine's road, and its mana is put on the cost where the mana may be spent on it. */
    /** A diagnostic (-Danvil.v2.pay.audit): whether the heuristic could pay what the seat's payment could not
     *  go on with. It runs the heuristic's payment test, which may write the heuristic's memory, so a game
     *  played with it on is no proof's game. */
    private static final boolean AUDIT = Boolean.getBoolean("anvil.v2.pay.audit");
    private static int printed;

    private static void audit(Game g, Player p, ManaCostBeingPaid cost, SpellAbility sa, boolean effect,
            String what) {
        boolean can;
        try {
            can = V2Opt.quiet(g, "pay_audit", () -> forge.ai.ComputerUtilMana.canPayManaCost(
                    new ManaCostBeingPaid(cost), sa, p, effect));
        } catch (RuntimeException e) {
            V2Frame.count(g, "pay_audit:" + what + ":error");
            return;
        }
        V2Frame.count(g, "pay_audit:" + what + (can ? ":heuristic_can" : ":heuristic_cannot"));
        if (can && printed++ < 60) {
            int untapped = 0;
            final StringBuilder lands = new StringBuilder();
            for (Card c : V2Opt.sources(g, p)) {
                if (!c.getManaAbilities().isEmpty() && !c.isTapped()) {
                    untapped++;
                    lands.append(c.getName()).append("; ");
                }
            }
            System.err.println("[v2 pay audit] " + what + " left=" + cost + " for " + sa.getHostCard() + " :: " + sa
                    + " pool=" + p.getManaPool() + " untapped=" + untapped + " [" + lands + "]");
        }
    }

    /** Returns why the activation did not stand (the engine refused it, or the land reflects nothing the payment
     *  can use); null where it stood, its mana on the cost or floating. */
    private static String activate(V2Controller seat, Player p, ManaPool pool, ManaCostBeingPaid cost,
            SpellAbility sa, SpellAbility chosen, byte viable, byte viableCut, String need, String[] note,
            List<Mana> cutColours) {
        byte canUse = 0;
        byte needed = 0;
        for (final byte color : ManaAtom.MANATYPES) {
            if (cost.isAnyPartPayableWith(color, pool)) {
                canUse |= color;
            }
            if (cost.needsColor(color, pool)) {
                needed |= color;
            }
        }
        if (cost.isAnyPartPayableWith((byte) ManaAtom.GENERIC, pool)) {
            canUse |= ManaAtom.GENERIC;
        }
        // where the spell counts the colours spent on it, a colour that pays a generic part is a choice beside one
        // the cost asks for (interface version 7, point 13)
        final boolean counted = countsColours(sa);
        final ColorSet colors = ColorSet.fromMask(0 == needed || counted ? canUse : needed);
        int produced = 0;
        for (final byte color : ManaAtom.MANATYPES) {
            if (chosen.canProduce(MagicColor.toShortString(color)) && colors.hasAnyColor(color)) {
                produced |= color;
            }
        }
        if (viable != 0 && (produced & viable) != 0) {
            produced &= viable;         // of the colours the cost takes, those that leave the rest coverable
        }
        // the audit of the cuts (V2Judge.collecting): the colours the live seat would not have let it make
        final int colourCut = viableCut != 0 && (produced & viableCut) != 0 ? produced & ~viableCut : 0;
        if (chosen.getApi() == forge.game.ability.ApiType.ManaReflected) {
            // A reflected land (Reflecting Pool, Cactus Preserve) makes no colour by its own script, so the engine's
            // menu was every type it can reflect, those the payment cannot use among them, and a colour so picked
            // was wasted (O-189). The menu is cut to the reflected types the payment can use (interface version 6,
            // point 6), and never below them: any type pays a generic part, and colourless is a type of its own
            // (ManaAtom.COLORLESS; MagicColor.COLORLESS is 0, which no test can find, O-197). Where colourless is
            // among the usable types the engine's own menu stands, since a colour set cannot name it; where the
            // payment can use nothing the land reflects, the land is closed for this payment.
            int reflect = 0;
            for (String name : forge.game.card.CardUtil.getReflectableManaColors(chosen)) {
                reflect |= MagicColor.Constant.COLORLESS.equals(name) ? ManaAtom.COLORLESS : MagicColor.fromName(name);
            }
            final int usable = (canUse & ManaAtom.GENERIC) != 0 ? reflect
                    : reflect & (needed | canUse) & (MagicColor.ALL_COLORS | ManaAtom.COLORLESS);
            if (usable == 0 && !V2Judge.wide()) {
                V2Frame.count(seat.getGame(), "pay_reflect_none");
                return "reflect_none";
            }
            if (usable == 0) {
                // a wide judged play taps it all the same, with the engine's own menu of what it reflects
                V2Judge.tried("pay_reflect");
                note[0] = "pay_reflect:" + chosen.getHostCard();
                produced = 0;
            } else {
                produced = (usable & ManaAtom.COLORLESS) != 0 ? 0 : usable;
            }
        }
        final V2Tape tape = V2Tape.on(seat.getGame());
        if (tape != null) {
            produced = tape.makes(chosen, produced);    // of colours the seat is not asked between, the heuristic's
        }
        chosen.setManaExpressChoice(ColorSet.fromMask(produced));
        final Making before = seat.making;
        final Making making = new Making(chosen, cost, sa);
        if (picksColours(chosen, counted)) {
            // the engine then asks the seat for the colours in place of taking the needed ones in a fixed order
            chosen.getManaPart().clearExpressChoice();
            seat.making = making;
        }
        try {
            if (!PlaySpellAbility.playSpellAbility(seat, chosen.getActivatingPlayer(), chosen)) {
                return "activation_refused";
            }
        } finally {
            seat.making = before;
        }
        if (making.cut != null) {
            note[0] = making.cut;
        }
        if (colourCut != 0 && chosen.getManaPart() != null && chosen.getManaPart().getLastManaProduced() != null) {
            for (Mana m : chosen.getManaPart().getLastManaProduced()) {
                if ((m.getColor() & colourCut) != 0) {
                    V2Judge.tried("pay_colour");
                    cutColours.add(m);      // it stands where it is on the cost when the cost is paid
                }
            }
        }
        for (AbilityManaPart part : chosen.getAllManaParts()) {
            if (!part.meetsManaRestrictions(sa)) {
                return null;            // the mana stands in the pool
            }
        }
        pool.payManaFromAbility(sa, cost, chosen);
        return null;
    }

    // ------------------------------------------------------------------
    // the colours a source makes toward a payment (interface version 7, point 13)

    /** A source whose colours the seat picks as it makes them: what it is and the payment it is activated for. The
     *  seat holds it while the ability is played (`V2Controller.making`). */
    static final class Making {
        final SpellAbility ma;
        final ManaCostBeingPaid cost;
        final SpellAbility sa;
        /** The audit of the cuts: the colours taken were none the live seat would have been offered. */
        String cut;

        Making(SpellAbility ma, ManaCostBeingPaid cost, SpellAbility sa) {
            this.ma = ma;
            this.cost = cost;
            this.sa = sa;
        }

        void cut(String what) {
            V2Judge.tried("pay_combo");
            cut = "pay_combo:" + what + " of " + ma.getHostCard();
        }
    }

    /** What a script says where it reads the colours or kinds of mana spent on its own spell or ability. */
    private static final java.util.regex.Pattern COUNTS = java.util.regex.Pattern.compile(
            "\\bConverge\\b|\\bSunburst\\b|\\bAdamant\\b|EachSpentToCast|NoDifferentColors|Mana(Not)?Spent\\$");
    private static final java.util.regex.Pattern ABILITY_COUNTS = java.util.regex.Pattern.compile(
            "ManaColorsPaid|ActivationColor|RememberCostMana");

    /** Whether the spell or ability being paid for reads the colours or kinds of the mana spent on it (sunburst,
     *  converge, adamant, a colour that "was spent to cast this spell"). */
    static boolean countsColours(SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (host == null) {
            return false;
        }
        final java.util.regex.Pattern p = sa.isSpell() ? COUNTS : ABILITY_COUNTS;
        for (String text : host.getSVars().values()) {
            if (text != null && p.matcher(text).find()) {
                return true;
            }
        }
        if (sa.isSpell()) {
            for (forge.game.keyword.KeywordInterface k : host.getKeywords()) {
                if (p.matcher(k.getOriginal()).find()) {
                    return true;
                }
            }
        }
        final List<forge.game.CardTraitBase> traits = new ArrayList<>();
        for (SpellAbility a : host.getAllSpellAbilities()) {
            for (SpellAbility s = a; s != null; s = s.getSubAbility()) {
                traits.add(s);
            }
        }
        host.getTriggers().forEach(traits::add);
        host.getReplacementEffects().forEach(traits::add);
        host.getStaticAbilities().forEach(traits::add);
        for (forge.game.CardTraitBase t : traits) {
            for (Map.Entry<String, String> e : t.getMapParams().entrySet()) {
                if (p.matcher(e.getKey() + "$ " + e.getValue()).find()) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether the seat is asked for the colours a source makes: it makes a combination of two colours or more, and
     *  more than one mana, or its one mana goes on a spell that counts colours. */
    private static boolean picksColours(SpellAbility ma, boolean counted) {
        final AbilityManaPart part = ma.getManaPart();
        if (part == null || !part.isComboMana()) {
            return false;
        }
        final String made = part.getComboColors(ma);
        return !made.isBlank() && ColorSet.fromNames(made.trim().split(" ")).countColors() > 1
                && (counted || ma.hasParam("Each") || !"1".equals(ma.getParamOrDefault("Amount", "1")));
    }

    /** At most this many divisions of a source's mana among its colours are read; past it every one is offered. */
    private static final int WAYS = 5000;

    /**
     * The divisions of `amount` mana among `colors` (the count of each, in that order) that leave the rest of the
     * payment coverable: each is put on the cost as the engine puts it, mana by mana in the colours' order, and what
     * pays nothing floats and may still pay a source's own cost. The board is read as it stands, the source's own
     * cost paid. Null where the bound does not say, or finds none: every division is then offered.
     */
    static List<int[]> ways(V2Controller seat, Making m, List<Byte> colors, int amount, int each) {
        final Player p = seat.getPlayer();
        final Game g = seat.getGame();
        final ManaPool pool = p.getManaPool();
        final AbilityManaPart part = m.ma.getManaPart();
        if (!BOUND || colors.isEmpty() || m.ma.getAllManaParts().size() != 1 || converted(pool)
                || !part.meetsManaRestrictions(m.sa) || V2Check.manaChanged(g)) {
            return null;
        }
        try {
            final V2Check.Board b = V2Check.board(g, p, V2Opt.sources(g, p));
            final List<Mana> made = new ArrayList<>();
            for (byte color : colors) {
                made.add(new Mana(color, m.ma.getHostCard(), part, p));
            }
            final List<int[]> all = new ArrayList<>();
            divide(new int[colors.size()], 0, amount, each, all);
            if (all.size() > WAYS) {
                V2Frame.count(g, "pay_combo_unread");
                return null;
            }
            final List<int[]> out = new ArrayList<>();
            final Map<String, Boolean> known = new java.util.HashMap<>();
            for (int[] way : all) {
                final ManaCostBeingPaid sim = new ManaCostBeingPaid(m.cost);
                final List<Mana> floats = new ArrayList<>();
                for (int i = 0; i < way.length; i++) {
                    final Mana one = made.get(i);
                    for (int k = 0; k < way[i]; k++) {
                        if (m.sa.allowsPayingWithShard(part.getSourceCard(), one.getColor())
                                && sim.isNeeded(one, pool)) {
                            sim.payMana(one, pool);
                        } else {
                            floats.add(one);
                        }
                    }
                }
                final List<ManaCostShard> left = sim.getUnpaidShards();
                final boolean ok = known.computeIfAbsent(left + "|" + floats, k -> {
                    b.made = floats;
                    return V2Check.rest(b, m.sa, left, null);
                });
                if (ok) {
                    out.add(way);
                }
            }
            if (V2Judge.plant("combo") && out.size() > 1) {
                out.remove(out.size() - 1);     // planted: a division that pays is not offered
            }
            if (out.isEmpty()) {
                V2Frame.count(g, "pay_combo_none");
                return null;
            }
            return out;
        } catch (RuntimeException e) {
            V2Frame.count(g, "pay_combo_error");
            return null;
        }
    }

    private static void divide(int[] way, int at, int left, int each, List<int[]> out) {
        if (out.size() > WAYS) {
            return;
        }
        if (at == way.length - 1) {
            if (left <= each) {
                way[at] = left;
                out.add(way.clone());
            }
            return;
        }
        for (int n = Math.min(each, left); n >= 0; n--) {
            way[at] = n;
            divide(way, at + 1, left - n, each, out);
        }
    }

    /**
     * The colours offered to a source that makes one mana, or several of one colour, of `colors`: those that pay a
     * part of the cost, and of them, `read`, those that leave the rest coverable. The colours themselves where that
     * leaves none.
     */
    static ColorSet menu(V2Controller seat, Making m, ColorSet colors, boolean read) {
        final ManaPool pool = seat.getPlayer().getManaPool();
        final List<Byte> pays = new ArrayList<>();
        byte mask = 0;
        for (final byte color : MagicColor.WUBRG) {
            if (colors.hasAnyColor(color) && m.cost.isAnyPartPayableWith(color, pool)) {
                pays.add(color);
                mask |= color;
            }
        }
        if (pays.isEmpty()) {
            return colors;
        }
        if (!read) {
            return ColorSet.fromMask(mask);
        }
        final Card host = m.ma.getHostCard();
        final int each = !m.ma.hasParam("Each") ? 1
                : forge.game.ability.AbilityUtils.calculateAmount(host, m.ma.getParam("Each"), m.ma);
        final int amount = !m.ma.hasParam("Amount") ? 1
                : forge.game.ability.AbilityUtils.calculateAmount(host, m.ma.getParam("Amount"), m.ma);
        if (amount != 1 || each < 1) {
            return ColorSet.fromMask(mask);
        }
        final List<int[]> ways = ways(seat, m, pays, each, each);
        if (ways == null) {
            return ColorSet.fromMask(mask);
        }
        byte open = 0;
        for (int[] way : ways) {
            for (int i = 0; i < way.length; i++) {
                if (way[i] == each) {
                    open |= pays.get(i);
                }
            }
        }
        return ColorSet.fromMask(open == 0 ? mask : open);
    }

    // ------------------------------------------------------------------
    // what lowers a cost before it is paid

    /**
     * Convoke, improvise and waterbend: a set of the cards that may be tapped, each then paying the part its colour
     * pays (a card of several colours the cost still takes is asked which, as a person is). A card whose colour pays
     * nothing that is left is not tapped.
     *
     * <p>A card is offered only while some completion of the payment holds it (interface version 6, point 3): some
     * set that holds it leaves the rest of the cost payable by the bound, the keywords asked after it counted. The
     * least and the most the set may hold are those of such sets, and the ask carries what the cost needs before
     * the set ({@code need}). A set answered that strands the cost (Whir of Invention with both Sky Diamonds
     * tapped for improvise, so that {U}{U}{U} is left to two Islands) is refused at the ask: the action it is part
     * of is undone. Point 1 will exclude such a set and ask again in place of the undo ({@link #strands}). Where
     * the bound cannot read the board every card is offered, as at version 5.
     */
    static Map<Card, ManaCostShard> convoke(V2Controller seat, V2Asks asks, SpellAbility sa, ManaCost manaCost,
            CardCollectionView untapped, boolean artifacts, boolean creatures, Integer maxReduction,
            java.util.function.Supplier<Map<Card, ManaCostShard>> stock) {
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
                : sa.isSpell() && host != null && host.hasKeyword(forge.game.keyword.Keyword.CONVOKE)
                        ? V2Check.CONVOKED : V2Check.TAPPED_FOR_MANA;
        final int most = max;
        final boolean collect = V2Judge.collecting();
        final Sets read = V2Judge.free() && !collect ? null : V2Opt.quiet(g, "set_bound",
                () -> sets(seat, g, p, sa, manaCost, can, artifacts, most, stage));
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
        // A set that strands the cost is refused at the ask: it is excluded and the ask is put again, without an
        // undo (interface version 6, points 1 and 3). Where no set is left, or the re-asks run out, the action is
        // refused.
        try (V2Asks.Scope sc = asks.excl()) {
            for (int tries = 0; ; tries++) {
                sc.ex.begin();
                try (V2Asks.Call call = asks.call(CONVOKE, tries)) {
                    try {
                        chosen = asks.set(CONVOKE, null, tries == 0 ? asks.obs() : null, offered, lo, hi, sa, null,
                                false, need(new ManaCostBeingPaid(manaCost)), V2Asks.<List<Card>>noStock());
                    } catch (V2Asks.StepFault e) {
                        return fault(asks, CONVOKE, e, stock);
                    }
                    // A set is applied, and its members' colours asked, in the order the set was offered, which is the
                    // order its exclusion records (Neon's review of the build, N10)
                    final List<Card> order = offered;
                    chosen = new ArrayList<>(chosen);
                    chosen.sort(java.util.Comparator.comparingInt(order::indexOf));
                    // A member that would pay nothing is not tapped, so such a set is not the set applied: it is
                    // refused at the ask as a stranding set is (O-195; Astra's review of the build, 5a).
                    // The order it is applied in is the offer's where every card pays in that order and the rest can
                    // be paid, else one in which they do (O-201: {R/G}{G}{G/W} by two Bears and then a Goblin).
                    final List<Card> applied = applied(seat, g, p, sa, manaCost, chosen, artifacts, stage);
                    final boolean idle = applied == null || V2Judge.plant("idle") && chosen.size() > 1;
                    if (!idle) {
                        chosen = applied;
                    }
                    if (!idle && (sets == null || sets.none()
                            || !strands(seat, g, p, sa, manaCost, chosen, artifacts, stage))) {
                        if (collect && read != null && !idle) {
                            final String kind = read.none() ? "set_none"
                                    : !read.members.containsAll(chosen) ? "set_member"
                                    : chosen.size() < read.lo || chosen.size() > read.hi ? "set_size"
                                    : strands(seat, g, p, sa, manaCost, chosen, artifacts, stage) ? "set_strands" : null;
                            if (kind != null) {
                                V2Judge.cut(kind + ":" + chosen + " of " + read.members + " " + read.lo + ".." + read.hi
                                        + " for " + host);
                            }
                        }
                        break;
                    }
                    asks.count(idle ? "set_idle" : "set_strands");
                    if (!seat.marked()) {
                        break;      // no action to undo: the set stands as chosen, as version 5 had it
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
                    // as colourless it pays a generic part alone, so where none is left, or a later member needs
                    // it, that is no option (interface version 7, point 15)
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
     * is none: the set's own order where that one does, else the first the search meets (the breaker's hybrid board
     * of 12-22, registry O-201). A person who taps the cards one by one chooses the order as well.
     */
    static List<Card> payingOrder(List<Card> set, ManaCostBeingPaid cost, boolean artifacts,
            java.util.function.Predicate<ManaCostBeingPaid> rest) {
        return payingOrder(set, cost, artifacts, rest, !artifacts && orderMatters(set, cost));
    }

    /** The search itself; `any`: whether another order than the set's own is tried. */
    static List<Card> payingOrder(List<Card> set, ManaCostBeingPaid cost, boolean artifacts,
            java.util.function.Predicate<ManaCostBeingPaid> rest, boolean any) {
        final List<Card> out = new ArrayList<>();
        return order(new ArrayList<>(set), cost, artifacts, rest, any, out, new java.util.HashSet<>()) ? out : null;
    }

    private static boolean order(List<Card> to, ManaCostBeingPaid left, boolean artifacts,
            java.util.function.Predicate<ManaCostBeingPaid> rest, boolean any, List<Card> out,
            java.util.Set<String> dead) {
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
            state.append(java.util.Arrays.toString(many)).append(left.toString(false, null));
            if (dead.contains(state.toString())) {
                return false;
            }
        }
        final java.util.Set<Byte> seen = new java.util.HashSet<>();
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

    /** What a keyword's set may hold (interface version 6, point 3): the cards some completion holds, and the
     *  least and the most of the sets that leave the rest payable. */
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
    static Sets sets(V2Controller seat, Game g, Player p, SpellAbility sa, ManaCost cost, List<Card> can,
            boolean artifacts, int max, int stage) {
        final V2Check.Board b = V2Check.board(g, p, V2Opt.sources(g, p));
        if (b.wild != null || b.computed || b.power || V2Check.stirs(b, sa)) {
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
        final java.util.Set<Card> gone = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        gone.addAll(set);
        return payingOrder(set, new ManaCostBeingPaid(cost), artifacts,
                left -> V2Check.rest(b, sa, left.getUnpaidShards(), null, false, later, gone));
    }

    /** The order a set answered is applied in: one that leaves the rest payable where the bound reads the board and
     *  there is one, else one in which every card pays, else null. */
    private static List<Card> applied(V2Controller seat, Game g, Player p, SpellAbility sa, ManaCost cost,
            List<Card> set, boolean artifacts, int stage) {
        if (!artifacts && orderMatters(set, new ManaCostBeingPaid(cost))) {
            final List<Card> best = V2Opt.quiet(g, "set_order", () -> {
                final V2Check.Board b = V2Check.board(g, p, V2Opt.sources(g, p));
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
                java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>()));
    }

    private static boolean completes(V2Check.Board b, SpellAbility sa, ManaCostBeingPaid left, List<Card> set, int at,
            boolean artifacts, V2Check.Keys later, java.util.Set<Card> gone) {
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

    /** Whether a set answered leaves no completion of the payment (interface version 6, point 3): the place where
     *  point 1 will exclude it. False where the bound does not read the board. */
    static boolean strands(V2Controller seat, Game g, Player p, SpellAbility sa, ManaCost cost, List<Card> set,
            boolean artifacts, int stage) {
        if (V2Judge.plant("strands") && !set.isEmpty()) {
            return true;        // planted: every set that taps a card is read as stranding the cost
        }
        final Boolean s = V2Opt.quiet(g, "set_strands", () -> {
            final V2Check.Board b = V2Check.board(g, p, V2Opt.sources(g, p));
            if (b.wild != null || b.computed || b.power || V2Check.stirs(b, sa)) {
                return false;
            }
            final boolean tapsHost = sa.getPayCosts() != null && sa.getPayCosts().hasTapCost();
            final V2Check.Keys later = V2Check.keys(b, sa, sa.getHostCard(), tapsHost, stage + 1);
            return !completes(b, sa, cost, set, artifacts, later) && completing(b, sa, cost, set, artifacts, later) == null;
        });
        return s != null && s;
    }

    /**
     * Delve: a set of the cards of the graveyard, as many as the generic part takes at the most. With the spell and
     * its cost as the engine has adjusted it before delve (`atDelve`; null where it is not known), a card is
     * offered only while some number of cards delved leaves the rest payable by the bound, the keywords asked after
     * delve counted, and the least and the most are those numbers (interface version 6, point 3). Every card of a
     * graveyard pays alike, so the numbers that leave the rest payable run from the least to the most.
     */
    static CardCollectionView delve(V2Controller seat, V2Asks asks, SpellAbility sa, ManaCostBeingPaid atDelve,
            int generic, CardCollection grave, java.util.function.Supplier<CardCollectionView> stock) {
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
            need = need(atDelve);
            final int[] range = V2Opt.quiet(g, "delve_bound", () -> {
                final V2Check.Board b = V2Check.board(g, p, V2Opt.sources(g, p));
                if (b.wild != null || b.computed || b.power || V2Check.stirs(b, sa)) {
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
            return fault(asks, DELVE, e, stock);
        }
    }

    /** A callback that is one ask and has a stock answer: at a fault the stock answer is applied once. */
    static <T> T fault(V2Asks asks, String cb, V2Asks.StepFault e, java.util.function.Supplier<T> stock) {
        if (asks.lost()) {
            return asks.voided(stock);
        }
        asks.count("fault:" + cb + ":" + (e.why == null ? "record" : e.why));
        return asks.asFault(stock);
    }
}
