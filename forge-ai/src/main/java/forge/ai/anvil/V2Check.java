package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;

import org.apache.commons.lang3.StringUtils;

import forge.card.CardStateName;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardLists;
import forge.game.card.CardPlayOption;
import forge.game.card.CardState;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.game.cost.Cost;
import forge.game.cost.CostAddMana;
import forge.game.cost.CostAdjustment;
import forge.game.cost.CostDiscard;
import forge.game.cost.CostExert;
import forge.game.cost.CostExile;
import forge.game.cost.CostPart;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPartWithList;
import forge.game.cost.CostPayEnergy;
import forge.game.cost.CostPayLife;
import forge.game.cost.CostRemoveCounter;
import forge.game.cost.CostReturn;
import forge.game.cost.CostSacrifice;
import forge.game.cost.CostTap;
import forge.game.cost.CostTapType;
import forge.game.cost.CostUntap;
import forge.game.cost.CostUntapType;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.replacement.ReplacementEffect;
import forge.game.replacement.ReplacementType;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityMode;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerType;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;

/**
 * The two tests of the option listing that are not the engine's play test (Anvil docs/design/v2-contracts.md, 2.4.3 and
 * 2.4.4; O-072): whether an option's mana can be paid, and whether its required targets can be chosen. Each closes an
 * option only when it can show the answer is no, and leaves it open when it cannot tell. An open option that cannot be
 * paid is refused by the engine and undone (2.2.10), so a wrong "open" costs time and a wrong "closed" hides a legal
 * play: the first is counted and the second is a fault.
 *
 * <b>The mana test is a bound and not a search.</b> One side is the least the cost can be: the engine's own
 * adjustment of the cost (CostAdjustment, as the cast procedure calls it), with an announced X at its least and
 * a Phyrexian part taken as paid with life. The other is the most the seat's sources can make: the floating mana
 * and every mana ability the engine's play test passes, each counted for as many activations as its cost allows
 * and each unit given every type it could be. A card's abilities that tap it are alternatives and count once. A
 * source that costs mana is dropped when every other card together cannot make that mana. An option is closed
 * when the units are too few once the mana a source costs to activate is taken off, or when no assignment of the
 * units covers the cost's parts.
 *
 * <b>What the bound does not model is named, and it opens the option.</b> A board holds a `wild` reason when
 * something on it can change what mana is made or how it may be spent (a replacement of produced mana, a
 * trigger that adds mana in a way not read here, a conversion of colours, a keyword that pays mana with life, a
 * mana ability whose cost, effect or amount is not read here). An option holds one when its own cost is not
 * read here: assist, offering, emerge, a face-down cast, a cost that depends on a target or on a number its
 * payer chooses, a part that is not mana and whose amount the cast sets, and a reduction counted from the game
 * where the option pays with more than mana and a tap. Every reason is counted, which sizes what an exact search
 * would add (2.4.4).
 *
 * <b>A spell is read before it moves, and the engine reads it on the stack.</b> Its card is given the zone it is
 * cast from and the ability that casts it for the length of the read, which is what a reduction for spells cast
 * from a graveyard and mana only such a spell may spend both test. What a static gives a spell only on the stack
 * cannot be read from where the card is, so every spell is left open ("stack:grant") while a static in play gives
 * spells on the stack anything but a keyword known to leave the cost alone, and a spell whose own cost static
 * works only on the stack is left open too ("stack:coststatic"). And a spell whose cast puts the card in another
 * face (a half of a split card, an adventure, a back face, a bestowed Aura, a prototype) is read by neither test
 * ("face"): the listing sees the whole card's types and colours, and the engine reads the face alone. The target
 * test holds the same two things on the card for its count. A target that only becomes legal once the spell is
 * on the stack would still be missed; no card is known.
 * <p>
 * <b>The engine chooses targets before it reads the cost</b> (rule 601.2c before 601.2f), and a listing holds
 * none. A cost static whose amount is not a number is read only where it counts the battlefield or a card there
 * (and, for a reduction, a graveyard); one that counts the spell's targets, or anything else the cast sets, is
 * not read, and the option stays open ("coststatic").
 * <p>
 * <b>A cost static is read only when it is plain.</b> The cast also leaves a zone, chooses modes and values, and
 * may pay the parts that are not mana before the engine reads the mana. So a static with a condition, a presence
 * test or any parameter not known to be fixed, and one whose filter holds a word that is not a type, a colour, an
 * owner or a controller, is unread whatever it would do. The same holds for a restriction on what mana may be
 * spent on: one that fails in the listing is believed only when it is plain, and the mana is counted otherwise.
 * A reduction an ability carries itself (ReduceCost on the ability) is read only when its amount is a number.
 * A spell the seat does not own, and a card whose text an effect has changed, are read by neither test
 * ("controller", "text"). Two things of the cast are not guarded and no card is known for either: the order in
 * which the seat applies two reductions that touch each other, and a combination of more than four optional
 * costs that the listing does not build. A reduction that may not take the cost below a floor (MinMana) is the
 * one kind whose result is known to turn on the order, and it is unread.
 * <p>
 * <b>Two things are taken as they stand when the listing runs.</b> A mana ability the play test refuses by its own
 * condition is no source, and the option is open where another source or the option's own cost could meet it. And an
 * amount counted from the board (a count of permanents, a devotion, the source's own power or counters) is read
 * now, and only on a board where no source's cost or effect, and no cost of the option, could raise it.
 *
 * <b>The target test</b> closes an option that needs more targets than it has candidates, by the engine's count,
 * and a modal one with fewer modes that can be chosen than it must choose. It takes no count for an ability
 * whose targets depend on what the cast has yet to set: an announced value, another node's target, a number of
 * targets that is not in the script, and targets an earlier cast left on the ability.
 *
 * The source list is the one a payment ask lists from: {@link Board#sources}.
 *
 * Nothing here runs the heuristic's payer or reads its memory (2.4.5). The tests run inside the listing, so a
 * controller callback the engine reaches is a probe and the game's random stream is not drawn from.
 */
final class V2Check {
    private V2Check() { }

    /** The six types of mana, as bits (ManaAtom). */
    private static final int ALL = ManaAtom.ALL_MANA_TYPES & 0xFF;
    private static final int COLOURS = ManaAtom.ALL_MANA_COLORS & 0xFF;
    /** A unit's mark that it is snow mana: made by a snow source, or floating and snow. Only it pays {S}. */
    private static final int SNOW = 0x100;
    /** A unit's mark that it pays a generic part: what a card delved, convoked, improvised or waterbent pays
     *  beside its colour. A unit that is only this pays nothing else. */
    static final int GEN = 0x200;

    /** The effects a mana ability may carry beside its mana that neither add mana nor ready a source within
     *  the payment. A delayed or immediate trigger and an effect card run after the payment, whatever they hold. */
    private static final Set<ApiType> QUIET = Set.of(ApiType.DealDamage, ApiType.LoseLife, ApiType.GainLife,
            ApiType.PutCounter, ApiType.RemoveCounter, ApiType.Sacrifice, ApiType.Pump, ApiType.Animate,
            ApiType.Poison, ApiType.Cleanup, ApiType.ChooseColor, ApiType.Effect, ApiType.DelayedTrigger,
            ApiType.ImmediateTrigger);
    private static final Set<ApiType> LATER = Set.of(ApiType.Effect, ApiType.DelayedTrigger,
            ApiType.ImmediateTrigger);

    /** One mana ability the seat may activate now. */
    static final class Source {
        final Card host;
        final SpellAbility ma;
        /** Each part of the ability that makes mana: its restriction test, its units an activation, their colours. */
        final List<AbilityManaPart> parts = new ArrayList<>();
        final List<Integer> units = new ArrayList<>();
        final List<int[]> masks = new ArrayList<>();
        /** How often it may be activated in one payment, at the most. */
        int times = Integer.MAX_VALUE;
        /** The mana one activation costs. */
        int costs;
        boolean taps;
        /** The units, of any type, that triggers add when its card is tapped for mana (a land's aura, a doubler), and
         *  how many of them are snow: a trigger's mana is made by the trigger's card (Glittering Frost, a snow Aura,
         *  makes snow mana; O-197). */
        int extra;
        int extraSnow;
        /** An amount of its mana is counted from the board as it stands, and one is its card's power. */
        boolean computed;
        boolean power;
        /** Its one unit is one of two kinds by a condition (River of Tears), and the listing does not say which. */
        boolean either;
        /** What it makes is the counters its own card holds (a storage land). */
        boolean held;
        /** Activating it does something beside tapping and mana (a cost or an effect), and something that can
         *  raise a count: counters, a pump, a change of type. */
        boolean shifts;
        boolean moves;
        /** A source whose own cost holds X and that makes X mana (Wizard's Rockets): it makes no mana of its own
         *  and turns what other sources make into the types it makes, here as bits; 0 for any other source. */
        int filter;

        Source(Card host, SpellAbility ma) {
            this.host = host;
            this.ma = ma;
        }
    }

    /** What a seat can pay with at one priority ask: read once, and tested against each option. */
    static final class Board {
        final Game g;
        final Player p;
        /** Why no bound holds on this board; null when it does. */
        String wild;
        final List<Source> sources = new ArrayList<>();
        /** A cost static in play that asks its payer for a number or reads a target: no option's cost is read. */
        boolean costWild;
        /** The cost statics in play that are not read but whose most is known: each may add or take off up to so much
         *  generic mana, so an option it may apply to is read with that much generic mana less. */
        final List<StaticAbility> loose = new ArrayList<>();
        /** A static that changes what the seat pays is in play. */
        boolean priced;
        /** A cost reduction is in play: what a source costs to activate is then taken as nothing. */
        boolean reducers;
        /** One of them counts its amount from the game, so a cost that changes the game may change it. */
        boolean reducerCounts;
        /** The triggers that add mana when a permanent is tapped for mana, each with the units it adds. */
        final List<Trigger> tapTriggers = new ArrayList<>();
        final List<Integer> tapUnits = new ArrayList<>();
        /** A source's amount is counted from the board as it stands, or is its card's power, so an option
         *  whose own costs could raise it is not read. */
        boolean computed;
        boolean power;
        /** A static in play changes a spell once it is on the stack (convoke for artifact spells): no spell's
         *  cost is read from where its card is. */
        boolean stackGrant;
        /** The sources whose cost holds X and that make that X in other types. */
        final List<Source> filters = new ArrayList<>();
        /** A mana ability the engine's play test refuses now by a condition of its own (Lys Alana Dignitary with no Elf
         *  in the graveyard, Temple of the False God at four lands): bit 1 where anything a payment does may meet the
         *  condition, bit 2 where only what raises a count on the battlefield may (O-168). */
        int dormant;
        /** Mana a source is making toward the payment that pays no part of it: it will float beside the pool's. */
        List<Mana> made = Collections.emptyList();

        Board(Game g, Player p) {
            this.g = g;
            this.p = p;
        }

        /** Whether what the seat can still pay for `sa` is not read on this board as the payment goes on. */
        boolean unread(SpellAbility sa) {
            return wild != null || computed || power || stirs(this, sa);
        }
    }

    // ------------------------------------------------------------------
    // the board

    private static final ZoneType[] ACTIVE = {ZoneType.Battlefield, ZoneType.Command, ZoneType.Stack,
            ZoneType.Graveyard, ZoneType.Exile, ZoneType.Hand};

    /** The board of every card the seat may have a source on. */
    static Board board(Game g, Player p) {
        return board(g, p, V2Opt.sources(g, p));
    }

    /** The seat's sources among `cards` (the listing's own cards), and what on the board the bound cannot read. */
    static Board board(Game g, Player p, List<Card> cards) {
        Board b = new Board(g, p);
        for (Card c : g.getCardsIn(Arrays.asList(ACTIVE))) {
            // what works from where its card is: a card moved by the cast itself (hand to stack) holds none of these
            final Zone at = g.getZoneOf(c);
            for (ReplacementEffect re : c.getReplacementEffects()) {
                if (re.getMode() == ReplacementType.ProduceMana && re.zonesCheck(at)) {
                    wild(b, "replace");
                }
            }
            for (Trigger t : c.getTriggers()) {
                TriggerType m = t.getMode();
                if ((m == TriggerType.TapsForMana || m == TriggerType.ManaAdded || m == TriggerType.ManaExpend)
                        && t.zonesCheck(at)) {
                    // the trigger's effect, by its script: one that names no mana adds none
                    String exec = t.getParam("Execute");
                    String script = exec == null ? null : c.getSVar(exec);
                    if (mayAddMana(script)) {
                        int extra = m == TriggerType.TapsForMana ? tapExtra(script) : -1;
                        if (extra < 0) {
                            wild(b, "trigger");
                        } else {
                            b.tapTriggers.add(t);
                            b.tapUnits.add(extra);
                        }
                    }
                }
            }
            for (StaticAbility st : c.getStaticAbilities()) {
                if (!st.zonesCheck()) {
                    continue;
                }
                if (stackOnly(st) && !V2CostStatics.onlyOthersSpells(st, p)) {
                    b.stackGrant = true;
                }
                final boolean prices = st.checkMode(StaticAbilityMode.ReduceCost)
                        || st.checkMode(StaticAbilityMode.RaiseCost) || st.checkMode(StaticAbilityMode.SetCost);
                if (prices && V2CostStatics.neverFor(st, p)) {
                    continue;       // it changes only what another player pays (an opponent's Helitrooper)
                }
                b.priced |= prices;
                // a static that reads its own card alone is read with that card's options (unread, below); it
                // counts here only where the card is itself a source, whose cost to activate it may lower
                final String valid = st.getParam("ValidCard");
                if (valid != null && valid.startsWith("Card.Self") && !valid.contains(",")
                        && c.getManaAbilities().isEmpty()) {
                    continue;
                }
                if (st.checkMode(StaticAbilityMode.ReduceCost) || st.checkMode(StaticAbilityMode.SetCost)) {
                    b.reducers = true;
                    b.reducerCounts |= V2CostStatics.counts(st);
                }
                if (st.checkMode(StaticAbilityMode.ManaConvert)) {
                    // a conversion is read by whether it can apply to the seat's payments, whoever controls it (an
                    // opponent's Agatha's Soul Cauldron converts its controller's mana and not the seat's)
                    if (st.matchesValidParam("ValidPlayer", p)) {
                        wild(b, "convert");
                    }
                } else if ((st.checkMode(StaticAbilityMode.ReduceCost) || st.checkMode(StaticAbilityMode.RaiseCost)
                        || st.checkMode(StaticAbilityMode.SetCost)) && V2CostStatics.costStaticUnread(st)) {
                    if (V2CostStatics.most(st) > 0) {
                        b.loose.add(st);
                    } else {
                        b.costWild = true;
                    }
                }
            }
        }
        for (KeywordInterface k : p.getKeywords()) {
            if (k.getOriginal() != null && k.getOriginal().startsWith("PayLifeInsteadOf")) {
                wild(b, "lifeformana");     // a part of a cost can be paid with life (the payers read it, not the engine)
            }
        }
        boolean paysLife = false;
        boolean gainsLife = false;
        for (Card c : cards) {
            for (SpellAbility ma : abilities(c, p, b)) {
                try {
                    ma.setActivatingPlayer(p);
                    paysLife |= ma.getPayCosts() != null && ma.getPayCosts().hasSpecificCostType(CostPayLife.class);
                    gainsLife |= gainsLife(ma);
                    if (ma.getPayCosts() != null && ma.getPayCosts().hasSpecificCostType(CostUntap.class)) {
                        // its card may be tapped by the payment itself, for a keyword or another cost, and then be
                        // untapped for this mana (Pili-Pala under improvise; O-201)
                        wild(b, "source:untap");
                    }
                    if (!ma.canPlay()) {
                        b.dormant |= dormant(ma);
                        continue;
                    }
                    Source s = source(b, c, ma);
                    if (s != null) {
                        (s.filter != 0 ? b.filters : b.sources).add(s);
                    }
                } catch (RuntimeException e) {
                    wild(b, "error:" + e.getClass().getSimpleName());
                }
            }
        }
        boolean moves = false;
        boolean shifts = false;
        for (Source s : b.sources) {
            b.computed |= s.computed;
            b.power |= s.power;
            moves |= s.moves;
            shifts |= s.shifts;
        }
        for (Source s : b.filters) {
            moves |= s.moves;
            shifts |= s.shifts;
        }
        if (((b.dormant & 1) != 0 && shifts) || ((b.dormant & 2) != 0 && moves)) {
            // a source's cost or effect may meet the condition of a mana ability that is refused now, inside one
            // payment (Phyrexian Tower's sacrifice of an Elf beside Lys Alana Dignitary)
            wild(b, "source:dormant");
        }
        if (paysLife && gainsLife) {
            // a source that costs life is bounded, or refused, by the life held now, and another raises it inside the
            // payment (Pristine Talisman beside Myr Convert at 1 life; O-201)
            wild(b, "life:gained");
        }
        for (Source s : b.sources) {
            for (Source o : s.held ? b.sources : List.<Source>of()) {
                if (o.moves && !o.held) {
                    wild(b, "amount:moved");    // it may add to the counters another source is computed from
                }
            }
        }
        if ((b.computed && moves) || (b.power && shifts)) {
            wild(b, "amount:moved");        // one source's cost or effect can raise what another is computed from
        }
        // a trigger on a tap for mana adds its units to each source it reads (the engine's own test of the card and
        // the activator, TriggerTapsForMana; what it asks of the mana made is not tested, so it may count too much).
        // Where a source's effect can change what a card is, every trigger is counted on every source that taps.
        for (Source s : b.filters) {
            for (int i = 0; s.taps && i < b.tapTriggers.size(); i++) {
                final Trigger t = b.tapTriggers.get(i);
                if (b.tapUnits.get(i) > 0
                        && (moves || (t.matchesValidParam("ValidCard", s.host) && t.matchesValidParam("Activator", p)))) {
                    // a filter nets no mana by the bound's reading, and a trigger on its tap adds some (Kinnan on
                    // Wizard's Rockets)
                    wild(b, "trigger:filter");
                }
            }
        }
        for (Source s : b.sources) {
            for (int i = 0; s.taps && i < b.tapTriggers.size(); i++) {
                final Trigger t = b.tapTriggers.get(i);
                if (moves || (t.matchesValidParam("ValidCard", s.host) && t.matchesValidParam("Activator", p))) {
                    s.extra += b.tapUnits.get(i);
                    if (t.getHostCard() != null && t.getHostCard().isSnow()) {
                        s.extraSnow += b.tapUnits.get(i);
                    }
                }
            }
        }
        return b;
    }

    /** A card's mana abilities with the alternative activations the engine offers its player (a land another player
     *  controls under Piracy, a static's alternative cost): forge-gui's {@code InputPayMana}, as the payment lists
     *  them. */
    private static List<SpellAbility> abilities(Card c, Player p, Board b) {
        final List<SpellAbility> out = new ArrayList<>();
        for (SpellAbility ma : c.getManaAbilities()) {
            out.add(ma);
            try {
                ma.setActivatingPlayer(p);
                out.addAll(GameActionUtil.getAlternativeCosts(ma, p, false));
            } catch (RuntimeException e) {
                wild(b, "error:" + e.getClass().getSimpleName());
            }
        }
        return out;
    }

    /** Whether a mana ability gains life as it makes its mana. */
    private static boolean gainsLife(SpellAbility ma) {
        for (SpellAbility node = ma; node != null; node = node.getSubAbility()) {
            if (node.getApi() == ApiType.GainLife) {
                return true;
            }
        }
        return false;
    }

    /** Whether a mana ability the play test refuses carries a condition of its own that a payment could meet: 0
     *  for none (a tapped or summoning-sick card, a limit, a turn or a phase stay as they are within a payment), 2
     *  for a presence on the battlefield of at least some number, which only a raised count meets, and 1 for any
     *  other (a count of a graveyard, a computed value, metalcraft). */
    private static int dormant(SpellAbility ma) {
        if (ma.hasParam("CheckSVar") || ma.hasParam("Activation")) {
            return 1;
        }
        if (!ma.hasParam("IsPresent")) {
            return 0;
        }
        final String compare = ma.getParamOrDefault("PresentCompare", "GE1");
        return !ma.hasParam("PresentZone") && (compare.startsWith("GE") || compare.startsWith("GT")) ? 2 : 1;
    }

    /** Whether an option's own cost may meet the condition of a dormant mana ability, as a source's may. */
    static boolean stirs(Board b, SpellAbility sa) {
        if (b.dormant == 0 || sa.getPayCosts() == null) {
            return false;
        }
        for (CostPart part : sa.getPayCosts().getCostParts()) {
            if ((b.dormant & 1) != 0 ? !(part instanceof CostPartMana) : !lowers(part)) {
                return true;
            }
        }
        return false;
    }

    /** Whether the ability or its own card lowers or sets what it costs: the board's scan leaves a card's own
     *  cost static to the listing's read of that card's options, which a test off priority does not make
     *  (Johann's Stopgap bargained at an effect's cast). */
    static boolean lowersItself(SpellAbility sa) {
        if (sa.hasParam("ReduceCost")) {
            return true;
        }
        final Card host = sa.getHostCard();
        if (host != null) {
            for (StaticAbility st : host.getStaticAbilities()) {
                if (st.checkMode(StaticAbilityMode.ReduceCost) || st.checkMode(StaticAbilityMode.SetCost)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether anything in play reads the mana a tap makes: a trigger on a tap for mana or on mana added, or a
     *  replacement of mana made that sets an amount or reads the ability, whoever it is for. A replacement of
     *  the type alone is by the card, and leaves two abilities of one card the amounts they had. */
    static boolean manaWatched(Game g) {
        for (Card c : g.getCardsIn(Arrays.asList(ACTIVE))) {
            final Zone at = g.getZoneOf(c);
            for (ReplacementEffect re : c.getReplacementEffects()) {
                if (re.getMode() == ReplacementType.ProduceMana && re.zonesCheck(at)) {
                    final String with = re.hasParam("ReplaceWith") ? c.getSVar(re.getParam("ReplaceWith")) : null;
                    if (with == null || with.isEmpty() || with.contains("ReplaceAmount")
                            || with.contains("ReplaceOnly") || re.hasParam("ManaAmount") || re.hasParam("ValidSA")) {
                        return true;
                    }
                }
            }
            for (Trigger t : c.getTriggers()) {
                final TriggerType m = t.getMode();
                if ((m == TriggerType.TapsForMana || m == TriggerType.ManaAdded) && t.zonesCheck(at)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether anything in play changes the mana a source makes or adds to it: a replacement of mana made, of its
     *  type alone among them, or a trigger on a tap for mana or on mana added. */
    static boolean manaChanged(Game g) {
        for (Card c : g.getCardsIn(Arrays.asList(ACTIVE))) {
            for (ReplacementEffect re : c.getReplacementEffects()) {
                if (re.getMode() == ReplacementType.ProduceMana && re.zonesCheck(g.getZoneOf(c))) {
                    return true;
                }
            }
        }
        return manaWatched(g);
    }

    /** Whether a trigger adds mana when `c` is tapped for mana by `p`, by the board's own reading of such
     *  triggers. A source whose own mana may not be spent on a payment is still a source for it then. */
    static boolean tapAdds(Game g, Player p, Card c) {
        for (Card other : g.getCardsIn(Arrays.asList(ACTIVE))) {
            final Zone at = g.getZoneOf(other);
            for (Trigger t : other.getTriggers()) {
                if (t.getMode() != TriggerType.TapsForMana || !t.zonesCheck(at)) {
                    continue;
                }
                final String exec = t.getParam("Execute");
                final String script = exec == null ? null : other.getSVar(exec);
                if (mayAddMana(script) && t.matchesValidParam("ValidCard", c) && t.matchesValidParam("Activator", p)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** Whether a trigger's effect may add mana: its script names mana, or is not there to read. */
    private static boolean mayAddMana(String script) {
        return script == null || script.isEmpty() || script.contains("Mana");
    }

    /** Keywords a spell may be given on the stack that change nothing of what it costs or how it is paid. */
    private static final String[] STACK_QUIET = {"Cascade", "Demonstrate", "Storm", "Lifelink", "Deathtouch",
        "Split second", "Rebound", "Ripple"};

    /** A continuous static that changes a spell on the stack and not the card where it is cast from: the listing reads
     *  the card before it moves, so what such a static gives it (convoke, improvise, affinity, a type a reduction
     *  reads) is not there to read. One that gives only keywords known to leave the cost alone is not counted (Chief
     *  Engineer). */
    private static boolean stackOnly(StaticAbility st) {
        if (!st.checkMode(StaticAbilityMode.Continuous)) {
            return false;
        }
        final String zone = st.getParam("AffectedZone");
        if (zone == null || !zone.contains("Stack")) {
            return false;
        }
        for (String key : st.getMapParams().keySet()) {
            if (!key.equals("AddKeyword") && (key.startsWith("Add") || key.startsWith("Set")
                    || key.startsWith("Remove") || key.startsWith("MayPlay") || key.startsWith("Characteristic"))) {
                return true;
            }
        }
        final String added = st.getParam("AddKeyword");
        if (added == null) {
            return true;
        }
        for (String k : added.split(" & ")) {
            boolean quiet = k.trim().equals("Flash");
            for (String q : STACK_QUIET) {
                quiet |= k.trim().startsWith(q);
            }
            if (!quiet) {
                return true;
            }
        }
        return false;
    }

    /** The units a "tapped for mana" trigger adds, by its script: a plain mana effect with a number for its
     *  amount, and nothing after it. -1 for any other, which the bound does not read. */
    private static int tapExtra(String script) {
        if (script == null || script.contains("SubAbility$") || script.contains("Special")) {
            return -1;
        }
        final boolean reflected = script.startsWith("DB$ ManaReflected");
        if (!reflected && !script.startsWith("DB$ Mana ")) {
            return -1;
        }
        int amount = 1;
        int produced = 1;
        for (String param : script.split("\\|")) {
            String[] kv = param.trim().split("\\$ ", 2);
            if (kv.length != 2) {
                continue;
            }
            if (kv[0].equals("Amount")) {
                if (!StringUtils.isNumeric(kv[1].trim())) {
                    return -1;
                }
                amount = Integer.parseInt(kv[1].trim());
            } else if (kv[0].equals("Produced") && !reflected) {
                produced = kv[1].trim().startsWith("Combo") ? 1 : kv[1].trim().split(" ").length;
            }
        }
        return amount * produced;
    }

    private static void wild(Board b, String why) {
        if (b.wild == null) {
            b.wild = why;
        }
    }

    private static Source source(Board b, Card host, SpellAbility ma) {
        Source s = new Source(host, ma);
        final Cost cost = ma.getPayCosts();
        if (cost == null) {
            wild(b, "cost:none");
            return null;
        }
        boolean once = false;
        boolean xcost = false;      // its mana cost holds X: it is read as a filter, or not at all
        boolean plain = true;       // the cost is a tap and fixed mana, so nothing paid can set an amount
        int bound = Integer.MAX_VALUE;
        String unread = null;       // a part that does not limit the activations by anything read here
        for (CostPart part : cost.getCostParts()) {
            if (part instanceof CostTap) {
                once = true;
                s.taps = true;
            } else if (part instanceof CostUntap) {
                once = true;
            } else if (part instanceof CostPartMana) {
                ManaCost m = ((CostPartMana) part).getMana();
                if (m.countX() > 0) {
                    // the amount it makes is set by what is paid: read below as a filter where it makes that X
                    xcost = true;
                    int other = 0;
                    for (ManaCostShard sh : m) {
                        other += sh == ManaCostShard.X ? 0 : 1;
                    }
                    if (m.getGenericCost() > 0 || other > 0) {
                        wild(b, "cost:x");
                        return null;
                    }
                    continue;
                }
                for (ManaCostShard sh : m) {
                    if (sh.isPhyrexian()) {
                        wild(b, "cost:phyrexian");      // it can be activated with no mana
                        return null;
                    }
                }
                // the units it takes to pay: a generic part by its number, any other part as one (a part that is
                // two generic or one coloured is paid with one unit)
                s.costs += m.getGenericCost();
                for (ManaCostShard sh : m) {
                    s.costs++;
                }
            } else if (part instanceof CostExert && part.payCostFromSource()) {
                continue;       // it changes no count and no condition within a payment (Arena of Glory)
            } else if (part instanceof CostAddMana || part instanceof CostUntapType) {
                wild(b, "cost:" + part.getClass().getSimpleName());     // it makes mana, or readies a source
                return null;
            } else {
                plain = false;
                s.moves |= !lowers(part);
                Integer n = part.convertAmount();
                int each = n == null || n < 1 ? 1 : n;      // an amount not yet set is taken at its least
                if (part instanceof CostPartWithList && part.payCostFromSource()) {
                    once = true;                            // the source itself is sacrificed, exiled or discarded
                } else if (part instanceof CostSacrifice) {
                    bound = Math.min(bound, CardLists.getValidCards(b.p.getCardsIn(ZoneType.Battlefield),
                            part.getType().split(";"), b.p, host, ma).size() / each);
                } else if (part instanceof CostTapType && plainType(part.getType())) {
                    // no source readies a permanent within a payment (cost:CostUntapType, sub), so each is tapped once
                    int ready = 0;
                    for (Card c : CardLists.getValidCards(b.p.getCardsIn(ZoneType.Battlefield),
                            part.getType().split(";"), b.p, host, ma)) {
                        ready += c.isUntapped() ? 1 : 0;
                    }
                    bound = Math.min(bound, ready / each);
                } else if (part instanceof CostPayLife) {
                    bound = Math.min(bound, Math.max(0, b.p.getLife()) / each);
                } else if (part instanceof CostPayEnergy) {
                    bound = Math.min(bound, b.p.getCounters(CounterEnumType.ENERGY) / each);
                } else if (part instanceof CostRemoveCounter && part.payCostFromSource()
                        && ((CostRemoveCounter) part).counter != null) {
                    bound = Math.min(bound, host.getCounters(((CostRemoveCounter) part).counter) / each);
                } else if (unread == null) {
                    unread = "cost:" + part.getClass().getSimpleName();
                }
            }
        }
        if (once) {
            s.times = 1;
        } else if (unread != null || bound == Integer.MAX_VALUE) {
            // nothing read here limits how often it is activated
            wild(b, unread != null ? unread : "cost:free");
            return null;
        } else {
            s.times = bound;
        }
        for (SpellAbility node = ma; node != null; node = node.getSubAbility()) {
            final ApiType api = node.getApi();
            final AbilityManaPart mp = node.getManaPart();
            if (mp == null) {
                if (api == null || !QUIET.contains(api)) {
                    wild(b, "sub:" + api);
                    return null;
                }
                s.shifts = true;
                s.moves |= RAISES.contains(api);
            }
            if ((api == null || !LATER.contains(api)) && (!node.getAdditionalAbilities().isEmpty()
                    || !node.getAdditionalAbilityLists().isEmpty())) {
                wild(b, "branch:" + api);
                return null;
            }
            if (mp == null) {
                continue;
            }
            // the amount: a number, or what the engine computes now when nothing paid can still set it
            final String amount = node.getParamOrDefault("Amount", "1");
            int n;
            if (xcost) {
                // a source with X in its own cost that makes that X (Wizard's Rockets) nets no mana: each unit paid
                // into it comes out as a type it makes. It is read as a filter, once, from a tap; any other is not read
                // (O-186)
                if (!once || node != ma || !"X".equals(amount) || !"Count$xPaid".equals(node.getSVar("X"))) {
                    wild(b, "cost:x");
                    return null;
                }
                n = 1;
            } else if (StringUtils.isNumeric(amount)) {
                n = Integer.parseInt(amount);
            } else if (plain && node == ma && countedNow(node.getSVar(amount))) {
                n = AbilityUtils.calculateAmount(host, amount, node);
                if (node.getSVar(amount).startsWith("Count$CardPower")) {
                    s.power = true;
                } else {
                    s.computed = true;
                }
            } else if (node == ma && "X".equals(amount) && "Count$xPaid".equals(node.getSVar("X")) && stored(cost) != null) {
                // it makes a mana for each counter it takes off its own card (the storage lands): all its activations
                // together make no more than the counters it holds
                n = host.getCounters(stored(cost));
                s.times = 1;
                s.held = true;
            } else {
                wild(b, "amount");
                return null;
            }
            if (n <= 0) {
                continue;
            }
            // the colours of each unit, by the script: what is not a plain list of types may be any type
            final String produced = mp.getOrigProduced();
            if (node.hasParam("Each") || (produced != null && produced.contains("Special"))) {
                wild(b, "amount");      // the amount is not the script's `Amount` (ManaEffect)
                return null;
            }
            int[] masks;
            if (api == ApiType.ManaReflected || produced == null
                    || produced.contains("Chosen") || produced.contains("ColorID")
                    || produced.contains("NotedColors") || produced.contains("ColorIdentity")) {
                masks = new int[] {ALL};
            } else if (produced.contains("Any")) {
                masks = new int[] {COLOURS};
            } else if (produced.startsWith("Combo")) {
                int m = types(produced.substring("Combo".length()));
                masks = new int[] {m < 0 ? ALL : m};
            } else {
                // a fixed list makes each of its types, the amount times over
                String[] each = produced.trim().split(" ");
                masks = new int[each.length];
                for (int i = 0; i < each.length; i++) {
                    int m = types(each[i]);
                    masks[i] = m < 0 ? ALL : m;
                }
            }
            final int other = insteadOf(ma, node, s, mp, n, masks);
            if (other >= 0) {
                s.masks.get(other)[0] |= masks[0];
                s.either = true;
                continue;
            }
            s.parts.add(mp);
            s.units.add(n);
            s.masks.add(masks);
        }
        s.shifts |= !plain;
        if (xcost) {
            if (s.parts.size() != 1) {
                wild(b, "cost:x");
                return null;
            }
            for (int m : s.masks.get(0)) {
                s.filter |= m;
            }
            s.filter &= ALL;
            return s.filter == 0 ? null : s;
        }
        return s.parts.isEmpty() ? null : s;
    }

    /** The counter a cost takes X of from its own card; null where it takes none or more parts read X. */
    private static CounterType stored(Cost cost) {
        CounterType out = null;
        for (CostPart part : cost.getCostParts()) {
            if (part instanceof CostRemoveCounter && "X".equals(part.getAmount())) {
                if (out != null || !part.payCostFromSource()) {
                    return null;
                }
                out = ((CostRemoveCounter) part).counter;
            }
        }
        return out;
    }

    /** A type that names the permanents to tap one by one, and not by what they are together. */
    private static boolean plainType(String type) {
        return !type.contains("sharesCreatureTypeWith") && !type.contains("withTotalPower") && !type.equals("OriginalHost");
    }

    /** The part of `s` that `node`'s mana is made instead of, as an index: the ability's first part, where the two hold
     *  opposite conditions on one amount (Gemstone Caverns with and without its counter, River of Tears before and
     *  after a land) and each makes as many units of one type with no restriction. -1 where the two may both be made. */
    private static int insteadOf(SpellAbility ma, SpellAbility node, Source s, AbilityManaPart mp, int n, int[] masks) {
        if (node == ma || s.parts.size() != 1 || s.parts.get(0) != ma.getManaPart() || s.units.get(0) != n
                || masks.length != 1 || s.masks.get(0).length != 1 || !unrestricted(mp) || !unrestricted(s.parts.get(0))) {
            return -1;
        }
        final String on = node.getParam("ConditionCheckSVar");
        if (on == null || !on.equals(ma.getParam("ConditionCheckSVar")) || !ma.getSVar(on).equals(node.getSVar(on))) {
            return -1;
        }
        final String a = ma.getParamOrDefault("ConditionSVarCompare", "GE1");
        final String b = node.getParamOrDefault("ConditionSVarCompare", "GE1");
        return ("EQ0".equals(a) && "GE1".equals(b)) || ("GE1".equals(a) && "EQ0".equals(b)) ? 0 : -1;
    }

    private static boolean unrestricted(AbilityManaPart mp) {
        return (mp.getManaRestrictions() == null || mp.getManaRestrictions().isEmpty())
                && (mp.getExtraManaRestriction() == null || mp.getExtraManaRestriction().isEmpty());
    }

    /** The effects of a mana ability that can raise a count of permanents, counters or a devotion. */
    private static final Set<ApiType> RAISES = Set.of(ApiType.PutCounter, ApiType.RemoveCounter, ApiType.Pump,
            ApiType.Animate, ApiType.Effect);

    /** A cost part that takes a permanent, a card, life or energy away, or taps: it raises no count of
     *  permanents, of a card's own counters or of a devotion. */
    private static boolean lowers(CostPart part) {
        return part instanceof CostPartMana || part instanceof CostTap || part instanceof CostUntap
                || part instanceof CostSacrifice || part instanceof CostPayLife || part instanceof CostPayEnergy
                || part instanceof CostDiscard || part instanceof CostExile
                || part instanceof CostTapType || part instanceof CostReturn
                || part instanceof CostExert;
    }

    /** An amount the board sets and a payment made of taps and mana cannot raise: a count of permanents, the
     *  source's own power or counters, a devotion. Any other expression is not read. */
    private static boolean countedNow(String expr) {
        if (expr == null || expr.contains("Chosen") || expr.contains("apped") || expr.contains("Mana")) {
            return false;
        }
        return expr.startsWith("Count$Valid ") || expr.startsWith("Count$CardPower")
                || expr.startsWith("Count$CardCounters.") || expr.startsWith("Count$Devotion.")
                || expr.startsWith("Count$Domain") || expr.startsWith("Count$UrzaLands");
    }

    /** The types a list of colour letters names, as bits; -1 when a word is none of them. */
    private static int types(String list) {
        int out = 0;
        for (String w : list.trim().split(" ")) {
            if (w.isEmpty()) {
                continue;
            }
            int m = "C".equals(w) ? ManaAtom.COLORLESS : MagicColor.fromName(w);
            if (m == 0) {
                return -1;
            }
            out |= m & 0xFF;
        }
        return out == 0 ? -1 : out;
    }

    // ------------------------------------------------------------------
    // the mana test

    /** The verdict on an option's mana. */
    static final class Pay {
        /** Why the option is closed; null when it is not. */
        String shut;
        /** Why the bound could not be applied; null when it was, and the option is open on its merits. */
        String open;
        /** The cost's parts that need mana, and the units the seat can make for this option. */
        int need;
        int have;
        /** The units it can have at once, with what each source costs to activate taken off. */
        int reach;
        /** The units a caller wants counted beyond the cost's own (a number ask's maximum): a source is counted
         *  for as many activations as could matter. */
        int room;
        /** With `room`, for a cost with X: the parts that need mana at the least X plus `room`; -1 where not read. */
        int needFar = -1;
        /** Set by the caller: the cast has announced its values, so that an amount read from them is read. */
        boolean announced;
    }

    /** Whether `sa`, an option of the listing with its additional and optional costs chosen, can be paid. */
    static Pay pay(Board b, SpellAbility sa) {
        return pay(b, sa, 0, false);
    }

    static Pay pay(Board b, SpellAbility sa, int room, boolean announced) {
        Pay out = new Pay();
        out.room = room;
        out.announced = announced;
        try {
            pay0(b, sa, out);
        } catch (RuntimeException e) {
            out.shut = null;
            out.open = "error:" + e.getClass().getSimpleName();
        }
        return out;
    }

    /** A spell not yet cast is read as the engine reads it once it is on the stack: with the zone it is cast from and
     *  the ability that casts it both set on its card, and held through the cost's adjustment and the tests of what
     *  each unit of mana may be spent on. A reduction for spells cast from a graveyard and mana that only such a spell
     *  may spend both read the two (Gravebreaker Lamia, Altar of the Lost). Both are put back as they were. */
    private static void pay0(Board b, SpellAbility sa, Pay out) {
        asCast(sa, () -> {
            pay1(b, sa, out);
            return null;
        });
    }

    /** Runs a read with a spell's card holding the zone it is cast from and the ability that casts it. */
    static <T> T asCast(SpellAbility sa, Supplier<T> read) {
        final Card host = sa.getHostCard();
        if (host == null || !sa.isSpell() || host.isInZone(ZoneType.Stack)) {
            return read.get();
        }
        final Zone from = host.getCastFrom();
        final SpellAbility cast = host.getCastSA();
        host.setCastFrom(host.getLastKnownZone());
        host.setCastSA(sa);
        try {
            return read.get();
        } finally {
            host.setCastFrom(from);
            host.setCastSA(cast);
        }
    }

    private static void pay1(Board b, SpellAbility sa, Pay out) {
        final Card host = sa.getHostCard();
        final Player p = b.p;
        if (b.wild != null) {
            out.open = "board:" + b.wild;
            return;
        }
        final Cost base = sa.getPayCosts();
        if (base == null || sa.isLandAbility()) {
            return;
        }
        String unread = unread(b, sa, host, base, out.announced);
        if (unread != null) {
            out.open = unread;
            return;
        }
        // what the cost's keywords may pay (delve, convoke, improvise, tapping creatures for mana, waterbend), read
        // once the cost as the cast makes it has set the most waterbend may pay
        Keys keys = null;
        // the cost as the cast procedure will make it: raised, then its mana reduced (CostPayment, PlaySpellAbility)
        // what needs mana: each part of the cost that is left, with the types that pay it
        final List<ManaCostShard> shards = new ArrayList<>();
        final Cost cost = CostAdjustment.adjust(base, sa, false);
        keys = keys(b, sa, host, base.hasTapCost(), DELVED);
        final CostPartMana mc = cost == null ? null : cost.getCostMana();
        if (mc != null) {
            final ManaCost mana = mc.getManaCostFor(sa);
            if (mana == null || mana.isNoCost()) {
                out.open = "nocost";
                return;
            }
            final ManaCostBeingPaid toPay = new ManaCostBeingPaid(mana);
            if (mc.getAmountOfX() > 0) {
                final String xInCard = sa.getParamOrDefault("XAlternative", sa.getSVar("X"));
                if (!"Count$xPaid".equals(xInCard) && !xInCard.isEmpty()) {
                    out.open = "x:card";        // the card sets X from something the cast may change
                    return;
                }
                final int x = Math.max(0, AbilityUtils.getAnnouncementBounds(sa, "X").getMinimum());
                toPay.setXManaCostPaid(x, sa.getXColor());
                if (out.room > 0) {
                    // the same cost at an X far out, where every reduction has something to come off: what the
                    // least X needs can understate what a greater X needs by less than the X (a reduction of
                    // generic mana with no generic mana to reduce)
                    try {
                        final ManaCostBeingPaid far = new ManaCostBeingPaid(mana);
                        far.setXManaCostPaid(x + out.room, sa.getXColor());
                        if (bare(far, sa, p)) {
                            int n = 0;
                            for (ManaCostShard sh : far.getUnpaidShards()) {
                                n += sh.isPhyrexian() ? 0 : 1;
                            }
                            out.needFar = n;
                        }
                    } catch (RuntimeException e) {
                        out.needFar = -1;
                    }
                }
            }
            if (!bare(toPay, sa, p)) {
                out.open = "adjust";
                return;
            }
            for (ManaCostShard sh : toPay.getUnpaidShards()) {
                if (sh == ManaCostShard.X) {
                    out.open = "x:left";
                    return;
                }
                if (!sh.isPhyrexian()) {
                    shards.add(sh);
                }
            }
            final List<StaticAbility> loose = new ArrayList<>(b.loose);
            for (StaticAbility st : host.getStaticAbilities()) {
                if ((st.checkMode(StaticAbilityMode.ReduceCost) || st.checkMode(StaticAbilityMode.RaiseCost))
                        && st.zonesCheck() && V2CostStatics.costStaticUnread(st, sa, out.announced)) {
                    loose.add(st);
                }
            }
            for (StaticAbility st : loose) {
                int less = V2CostStatics.mayApply(st, sa) ? V2CostStatics.most(st) : 0;
                if (out.needFar > 0) {
                    out.needFar = Math.max(0, out.needFar - less);
                }
                for (int i = shards.size() - 1; i >= 0 && less > 0; i--) {
                    if (shards.get(i) == ManaCostShard.GENERIC) {
                        shards.remove(i);
                        less--;
                    }
                }
            }
        }
        out.need = shards.size();
        if (shards.isEmpty() && out.room == 0) {
            return;
        }
        if (stirs(b, sa)) {
            out.open = "source:dormant";        // the option's own cost may turn a refused source on
            return;
        }
        if (b.computed || b.power) {
            for (CostPart part : base.getCostParts()) {
                if (b.power ? !(part instanceof CostPartMana) && !(part instanceof CostTap) : !lowers(part)) {
                    out.open = "amount:cost";       // the option's own cost may raise what a source is computed from
                    return;
                }
            }
        }
        final List<Integer> units = new ArrayList<>();
        final int reach = units(b, sa, host, base.hasTapCost(), Math.max(shards.size(), out.room), null, false,
                units, keys, null);
        out.have = units.size();
        out.reach = reach;
        if (shards.isEmpty()) {
            return;
        }
        // too few once each source's own mana cost is taken off
        if (reach < shards.size() || V2Judge.plant("count") && reach == shards.size()) {
            out.shut = "count";     // or a planted unsound bound: its sources just cover it
            return;
        }
        if (!covers(shards, units)) {
            out.shut = "colour";
        }
    }

    /** The engine's adjustment of a cost in test mode with the keywords' choices left to the bound: delve,
     *  convoke, improvise and waterbend ask no controller and take nothing off ({@link Keys} counts them). */
    static boolean bare(ManaCostBeingPaid cost, SpellAbility sa, Player p) {
        final Boolean was = CostAdjustment.ANVIL_NO_KEYWORD_CHOICES.get();
        CostAdjustment.ANVIL_NO_KEYWORD_CHOICES.set(Boolean.TRUE);
        try {
            return CostAdjustment.adjust(cost, sa, p, new CardCollection(), true, false);
        } finally {
            CostAdjustment.ANVIL_NO_KEYWORD_CHOICES.set(was);
        }
    }

    /** The keywords that pay a cost by what the payer gives up, in the order the engine asks them
     *  (CostAdjustment.adjust): a stage counts itself and every keyword after it. */
    static final int DELVED = 0;
    static final int CONVOKED = 1;
    static final int IMPROVISED = 2;
    static final int TAPPED_FOR_MANA = 3;
    static final int WATERBENT = 4;

    /**
     * What a cost's keywords may pay: a card delved pays one generic part, a creature convoked pays one generic part or
     * one part of its colour, an artifact improvised one generic part, and a creature or artifact waterbent one generic
     * part, waterbend no more parts than its most. Summoning sickness does not stop a card being tapped for these.
     */
    static final class Keys {
        /** The graveyard's cards that may be delved. */
        int delve;
        /** A card that may be tapped for a keyword, with the unit it pays. */
        final Map<Card, Integer> tap = new IdentityHashMap<>();
        /** The cards only waterbend may tap, and how many of them may pay. */
        final List<Card> bend = new ArrayList<>();
        int bendMost;

        boolean none() {
            return delve == 0 && tap.isEmpty() && bend.isEmpty();
        }
    }

    /** What `sa`'s keywords from `stage` on may pay; null where it has none. */
    static Keys keys(Board b, SpellAbility sa, Card host, boolean tapsHost, int stage) {
        final Player p = b.p;
        final Keys k = new Keys();
        final boolean spell = sa.isSpell() && host != null;
        final boolean delve = spell && stage <= DELVED && host.hasKeyword(Keyword.DELVE);
        final boolean convoke = (spell && stage <= CONVOKED && host.hasKeyword(Keyword.CONVOKE))
                || (stage <= TAPPED_FOR_MANA && sa.hasParam("TapCreaturesForMana"));
        final boolean improvise = spell && stage <= IMPROVISED && host.hasKeyword(Keyword.IMPROVISE);
        Integer bend = sa.getMaxWaterbend();
        final Cost own = sa.getPayCosts();
        if (own != null && own.getMaxWaterbend() != null && !StringUtils.isNumeric(own.getMaxWaterbend())) {
            // a waterbend of X before X is announced reads 0: it may tap every artifact and creature (Katara)
            bend = Integer.MAX_VALUE;
        }
        if (!delve && !convoke && !improvise && !(stage <= WATERBENT && bend != null && bend > 0)) {
            return null;
        }
        final List<Card> ready = new ArrayList<>();
        for (Card c : p.getCardsIn(ZoneType.Battlefield)) {
            if (!c.isTapped() && c.canTap() && !(tapsHost && c == host)) {
                ready.add(c);
            }
        }
        if (delve) {
            for (Card c : p.getCardsIn(ZoneType.Graveyard)) {
                k.delve += c == host ? 0 : 1;
            }
        }
        for (Card c : ready) {
            int unit = 0;
            if (convoke && c.isCreature()) {
                unit |= GEN | (c.getColor().getColor() & COLOURS);
            }
            if (improvise && c.isArtifact()) {
                unit |= GEN;
            }
            if (unit != 0) {
                k.tap.put(c, unit);
            }
        }
        if (stage <= WATERBENT && bend != null && bend > 0) {
            k.bendMost = bend;
            for (Card c : ready) {
                if (c.isArtifact() || c.isCreature()) {
                    if (k.tap.containsKey(c)) {
                        k.tap.put(c, k.tap.get(c) | GEN);
                    } else {
                        k.bend.add(c);
                    }
                }
            }
        }
        return k.none() ? null : k;
    }

    /**
     * The units the seat can make for `sa`, added to `units`, each the set of types it could be: its floating
     * mana, then each source's. Returns how many it can have at once, with what each source costs to activate
     * taken off. `only`: a source that is to be used, so that no other way of tapping its card is counted.
     * `spent`: the source `only` has been used already, so no way of tapping its card is counted at all. `keys`:
     * what the cost's keywords may still pay, counted beside the sources (null: nothing). `gone`: cards a keyword
     * of this payment has tapped already, which make nothing by a tap (null: none).
     */
    private static int units(Board b, SpellAbility sa, Card host, boolean tapsHost, int most, Source only,
            boolean spent, List<Integer> units, Keys keys, Set<Card> gone) {
        final Player p = b.p;
        // what the seat can make: a unit is the set of types it could be
        int reach = 0;
        // Mana that may not be spent on the option can still pay what a source costs to activate (a filter land
        // paid with mana that casts no spell, O-182): each such unit, floating or to be made, is taken
        // off every source's cost. That counts it once for each source, which can only leave more open.
        int away = 0;
        // A source's mana may pay another source's cost (Ashnod's Altar three times into Crystal Quarry's {5}): a
        // source is counted as often as the option and every other source's cost could use it
        int fed = most;
        for (Source s : b.sources) {
            fed = (int) Math.min(4096L, (long) fed + s.costs);
        }
        for (Mana m : p.getManaPool()) {
            if (m.meetsManaRestrictions(sa) || !V2CostStatics.believed(m.getManaAbility())) {
                units.add((m.getColor() & ALL) | (m.isSnow() ? SNOW : 0));
                reach++;
            } else {
                away++;
            }
        }
        for (Mana m : b.made) {
            units.add((m.getColor() & ALL) | (m.isSnow() ? SNOW : 0));
            reach++;
        }
        for (Source s : b.sources) {
            for (int k = 0; k < s.parts.size() && away < 4096; k++) {
                if (!s.parts.get(k).meetsManaRestrictions(sa) && V2CostStatics.believed(s.parts.get(k))) {
                    away += s.units.get(k) * Math.max(1, Math.min(s.times, fed));
                }
            }
        }
        // each source's units for this option: its parts whose mana may be spent on it, as often as its cost allows
        final int n = b.sources.size();
        final List<List<Integer>> mine = new ArrayList<>();
        final int[] made = new int[n];
        final int[] costs = new int[n];
        final boolean[] use = new boolean[n];
        // A card's abilities that tap it are alternatives: one of them is used, so the card counts for the most
        // units any of them makes, each unit of any type any of them gives it. Other sources count one by one.
        final Map<Card, List<Integer>> tapped = new IdentityHashMap<>();
        final List<List<Integer>> groups = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            final Source s = b.sources.get(i);
            final List<Integer> u = new ArrayList<>();
            final int times = Math.min(s.times, fed);
            final int snow = s.host.isSnow() ? SNOW : 0;
            int once = 0;
            for (int k = 0; k < s.parts.size(); k++) {
                if (!s.parts.get(k).meetsManaRestrictions(sa) && V2CostStatics.believed(s.parts.get(k))) {
                    continue;
                }
                final int[] masks = s.masks.get(k);
                for (int t = 0; t < times; t++) {
                    for (int c = 0; c < s.units.get(k) && u.size() < 4096; c++) {
                        for (int m : masks) {
                            u.add(m | snow);
                        }
                    }
                }
                once += s.units.get(k) * masks.length;
            }
            // what a trigger adds when the card is tapped for mana is not the ability's mana and carries none of
            // its restrictions: it counts where the ability's own mana may not be spent on the option (Untaidake
            // under Wild Growth)
            if (s.taps) {
                for (int c = 0; c < s.extra && u.size() < 4096; c++) {
                    u.add(ALL | (c < s.extraSnow ? SNOW : 0));
                }
                once += s.extra;
            }
            mine.add(u);
            costs[i] = b.reducers || s.ma.hasParam("ReduceCost") ? 0 : Math.max(0, s.costs - away);
            made[i] = Math.max(0, (once - costs[i]) * times);       // what it leaves once its own mana cost is paid
            use[i] = once > 0 && !(s.taps && tapsHost && s.host == host);   // the option taps its own card as a cost
            if (only != null && (spent || only != s) && only.taps && s.taps && s.host == only.host) {
                use[i] = false;         // its card is tapped another way, or is tapped already
            }
            if (gone != null && s.taps && gone.contains(s.host)) {
                use[i] = false;         // a keyword of this payment tapped its card
            }
            if (!use[i]) {
                continue;
            }
            if (!s.taps) {
                groups.add(Collections.singletonList(i));
            } else {
                List<Integer> g = tapped.get(s.host);
                if (g == null) {
                    g = new ArrayList<>();
                    tapped.put(s.host, g);
                    groups.add(g);
                }
                g.add(i);
            }
        }
        // A way that costs mana needs that mana from another card: it is dropped when everything else together
        // cannot make it, and the rest is counted again until nothing more is dropped. What is left holds every
        // set of sources that a payment could use.
        final int[] gives = new int[groups.size()];
        final int floating = reach;
        while (true) {
            reach = floating;
            for (int g = 0; g < gives.length; g++) {
                gives[g] = 0;
                for (int i : groups.get(g)) {
                    if (use[i]) {
                        gives[g] = Math.max(gives[g], made[i]);
                    }
                }
                reach += gives[g];
            }
            boolean dropped = false;
            for (int g = 0; g < gives.length; g++) {
                for (int i : groups.get(g)) {
                    if (use[i] && costs[i] > 0 && reach - gives[g] < costs[i]) {
                        use[i] = false;
                        dropped = true;
                    }
                }
            }
            if (!dropped) {
                break;
            }
        }
        // a card a keyword may tap is the alternative to the ways it taps for mana: one unit, of its own kind
        final Map<Card, Integer> keyed = keys == null ? new IdentityHashMap<>() : new IdentityHashMap<>(keys.tap);
        final List<Card> bend = keys == null ? new ArrayList<>() : new ArrayList<>(keys.bend);
        if (gone != null) {
            keyed.keySet().removeAll(gone);
            bend.removeAll(gone);
        }
        for (int gi = 0; gi < groups.size(); gi++) {
            final List<Integer> group = groups.get(gi);
            final List<Integer> merged = new ArrayList<>();
            Card card = null;
            for (int i : group) {
                if (b.sources.get(i).taps) {
                    card = b.sources.get(i).host;
                }
                if (!use[i]) {
                    continue;
                }
                final List<Integer> u = mine.get(i);
                for (int j = 0; j < u.size(); j++) {
                    if (j < merged.size()) {
                        merged.set(j, merged.get(j) | u.get(j));
                    } else {
                        merged.add(u.get(j));
                    }
                }
            }
            Integer key = card == null ? null : keyed.remove(card);
            if (key == null && card != null && bend.remove(card)) {
                key = GEN;
            }
            if (key != null) {
                if (merged.isEmpty()) {
                    merged.add(key);
                    reach++;
                } else {
                    merged.set(0, merged.get(0) | key);
                    if (gives[gi] == 0) {
                        // its mana costs what it makes (Prophetic Prism), and the keyword's tap costs nothing (O-197)
                        reach++;
                    }
                }
            }
            units.addAll(merged);
        }
        for (int key : keyed.values()) {
            units.add(key);
            reach++;
        }
        for (int i = 0; keys != null && i < Math.min(bend.size(), keys.bendMost); i++) {
            units.add(GEN);
            reach++;
        }
        for (int i = 0; keys != null && i < keys.delve && units.size() < 8192; i++) {
            units.add(GEN);
            reach++;
        }
        // a filter (Wizard's Rockets) turns any unit paid into it into a type it makes, once: every unit may then
        // be one of those types as well, unless the filter's card is tapped or taps for the option itself
        int filter = 0;
        for (Source f : b.filters) {
            if ((gone == null || !gone.contains(f.host)) && !(tapsHost && f.host == host)
                    && !(only != null && only.taps && f.host == only.host)) {
                filter |= f.filter;
            }
        }
        if (filter != 0) {
            for (int i = 0; i < units.size(); i++) {
                units.set(i, units.get(i) | filter);
            }
            // Mana that may not be spent on the option may be paid into the filter's X (Pit Automaton's for abilities,
            // Rosheen Meanderer's for costs with X), and comes out as mana that may (O-197). It was counted against
            // sources' costs above too, which can only leave more open.
            for (int i = 0; i < away && units.size() < 8192; i++) {
                units.add(filter);
                reach++;
            }
        }
        // a permission to cast it with mana of any type, or of any colour (Tinybones' stash, Gonti): every unit may
        // then pay any part (O-197)
        final CardPlayOption play = sa.getMayPlayOption();
        if (play != null && (play.isIgnoreManaCostType() || play.isIgnoreManaCostColor()
                || play.isIgnoreSnowSourceManaCostColor())) {
            for (int i = 0; i < units.size(); i++) {
                units.set(i, units.get(i) | ALL);
            }
        }
        return reach;
    }

    /**
     * Whether what is left of a cost in payment can still be covered once `used` is the way its card is tapped
     * (null: any way): the listing's bound, on the cost as it stands. True wherever the bound does not hold on
     * this board, and true where nothing but mana is left to read.
     */
    static boolean rest(Board b, SpellAbility sa, List<ManaCostShard> left, Source used) {
        return rest(b, sa, left, used, false, null, null);
    }

    /** A source that taps its card for one unit of mana and nothing else, at no cost in mana: what it does to a
     *  cost can be read ahead, since the engine puts its one unit on one part. */
    static boolean simple(Source s) {
        if (!(s.taps && !s.either && s.costs == 0 && s.extra == 0 && !s.computed && !s.power && s.parts.size() == 1
                && s.units.get(0) == 1 && s.masks.get(0).length == 1)) {
            return false;
        }
        // mana with a restriction goes on a part by more than its colour
        final String restricted = s.parts.get(0).getManaRestrictions();
        return restricted == null || restricted.isEmpty();
    }

    /** `spent`: `used` has paid its unit, `left` is the cost after it, and its card makes nothing more. */
    static boolean rest(Board b, SpellAbility sa, List<ManaCostShard> left, Source used, boolean spent) {
        return rest(b, sa, left, used, spent, null, null);
    }

    /** The same with what a keyword of the payment has tapped (`gone`) and what the keywords asked after it may
     *  still pay (`later`), for a set of the cards a keyword taps. */
    static boolean rest(Board b, SpellAbility sa, List<ManaCostShard> left, Source used, boolean spent,
            Keys later, Set<Card> gone) {
        if (b.unread(sa)) {
            return true;
        }
        final List<ManaCostShard> shards = new ArrayList<>();
        for (ManaCostShard sh : left) {
            if (sh == ManaCostShard.X) {
                return true;
            }
            if (!sh.isPhyrexian()) {
                shards.add(sh);
            }
        }
        if (shards.isEmpty()) {
            return true;
        }
        try {
            final Cost base = sa.getPayCosts();
            final List<Integer> units = new ArrayList<>();
            final int reach = units(b, sa, sa.getHostCard(), base != null && base.hasTapCost(), shards.size(), used,
                    spent, units, later, gone);
            return reach >= shards.size() && covers(shards, units);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * The most times `each` can be paid beside the cost of `sa`: what the seat's units leave once the cost's own
     * parts are covered, over the parts of `each` that need mana. -1 where the bound does not say: the board or
     * the cost is not read, a cost reduction is in play, or `each` needs no mana.
     */
    static int most(Board b, SpellAbility sa, Cost each) {
        if (b.wild != null || b.reducers || each == null || each.getTotalMana() == null) {
            return -1;
        }
        final ManaCost mana = each.getTotalMana();
        if (mana.countX() > 0) {
            return -1;
        }
        int k = 0;
        for (ManaCostShard sh : new ManaCostBeingPaid(mana).getUnpaidShards()) {
            if (!sh.isPhyrexian()) {
                k++;
            }
        }
        if (k == 0) {
            return -1;
        }
        final Pay pay = pay(b, sa, 4096, false);
        if (pay.open != null) {
            return -1;
        }
        return Math.max(0, (pay.reach - pay.need) / k);
    }

    /** Whether the cast puts the card in a face it is not in now: a half of a split card, an adventure, the back of a
     *  double-faced card, a bestowed Aura, a prototype, a face-down spell (Card.setSplitStateToPlayAbility, which the
     *  cast procedure calls before it reads a cost or asks a target). The listing reads the card as it is, with the
     *  whole card's types and colours, so such a spell's cost and targets are not read (Stomp beside Goblin
     *  Electromancer, Wear beside Gloom, Ice at a creature with protection from red). */
    static boolean otherFace(SpellAbility sa, Card host) {
        if (host == null || host.isInPlay()) {
            return false;
        }
        if (sa.isBestow() || sa.hasParam("Prototype") || sa.isCastFaceDown()) {
            return true;
        }
        final CardStateName face = sa.getCardStateName();
        return face != null && host.hasState(face) && host.getCurrentStateName() != face;
    }

    /** Why neither test reads an option, for what the cast makes of its card before the engine reads a cost or
     *  asks a target: another face; another controller, where the seat casts a card that is not its own; and
     *  words of its text that an effect has changed, which the cast writes into the ability. Null when none. */
    static String recast(SpellAbility sa, Card host, Player p) {
        if (host == null) {
            return null;
        }
        if (!host.getChangedTextColorWords().isEmpty() || !host.getChangedTextTypeWords().isEmpty()) {
            return "text";
        }
        if (otherFace(sa, host)) {
            return "face";
        }
        if (sa.isSpell() && p != null && (host.getOwner() != p || host.getController() != p)) {
            return "controller";
        }
        return null;
    }

    /** Whether a spell cast as another face costs what the ability says, whatever the face is: nothing in play changes a
     *  cost the seat pays, no mana it has or can make asks what it is spent on, and the face holds no static and no
     *  keyword of its own. The whole card's types and colours are then read by nothing. */
    private static boolean faceAlone(Board b, SpellAbility sa, Card host) {
        final CardStateName face = sa.getCardStateName();
        if (sa.isBestow() || sa.hasParam("Prototype") || b.priced || b.stackGrant || face == null || !host.hasState(face)) {
            return false;
        }
        final CardState state = host.getState(face);
        if (!state.getStaticAbilities().isEmpty() || !state.getIntrinsicKeywords().isEmpty()) {
            return false;
        }
        for (Mana m : b.p.getManaPool()) {
            if (m.getManaAbility() != null && !unrestricted(m.getManaAbility())) {
                return false;
            }
        }
        for (List<Source> some : Arrays.asList(b.sources, b.filters)) {
            for (Source s : some) {
                for (AbilityManaPart mp : s.parts) {
                    if (!unrestricted(mp)) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** Why an option's own cost is not read here; null when it is. */
    private static String unread(Board b, SpellAbility sa, Card host, Cost base, boolean announced) {
        // a reduction the ability carries itself, by an amount that is not a number: it may count the ability's
        // targets, which the listing does not hold (Raft Security Officer)
        if (sa.hasParam("ReduceCost")
                && !StringUtils.isNumeric(sa.getParamOrDefault("ReduceAmount", sa.getParam("ReduceCost")))) {
            return "coststatic:param";
        }
        final String recast = sa.isCastFaceDown() ? null : recast(sa, host, b.p);
        if (recast != null && !("face".equals(recast) && faceAlone(b, sa, host))) {
            return recast;
        }
        if (sa.isSpell()) {
            // delve, convoke and improvise are read ({@link Keys}); assist asks another player
            if (host.hasKeyword(Keyword.ASSIST)) {
                return "keyword";
            }
            if (sa.isOffering() || sa.isEmerge()) {
                return "keyword";
            }
            if (sa.isCastFaceDown()) {
                return "facedown";
            }
            // what the spell is given, or what its own cost static does, only once it is on the stack
            if (b.stackGrant) {
                return "stack:grant";
            }
            for (StaticAbility st : host.getStaticAbilities()) {
                if (stackOnly(st) && st.zonesCheck()) {
                    return "stack:grant";
                }
                final String zone = st.getParam("EffectZone");
                if ((st.checkMode(StaticAbilityMode.ReduceCost) || st.checkMode(StaticAbilityMode.SetCost))
                        && zone != null && zone.contains("Stack") && !st.zonesCheck()) {
                    return "stack:coststatic";  // Liesa, Shroud of Dusk pays her commander tax with life
                }
            }
            // a conversion the card makes for itself, which works only once it is cast (prismatic's AnyType to
            // AnyColor on the stack, O-197): the engine applies it at the payment, and the board's scan
            // reads only what works from where the card is now
            for (StaticAbility st : host.getStaticAbilities()) {
                if (st.checkMode(StaticAbilityMode.ManaConvert)) {
                    return "convert";
                }
            }
            final CardPlayOption option = host.mayPlay(sa.getMayPlay());
            if (option != null && (option.isIgnoreManaCostColor() || option.isIgnoreManaCostType()
                    || option.isIgnoreSnowSourceManaCostColor())) {
                return "convert";
            }
        }
        // a value announced at an earlier cast stays on the card, and a cost that reads one is not the least cost;
        // once this cast has announced, the values are its own
        final String announce = sa.getParam("Announce");
        if (announce != null && !announced) {
            for (String v : announce.split(",")) {
                if (!"X".equalsIgnoreCase(v.trim())) {
                    return "announce";
                }
            }
        }
        for (CostPart part : base.getCostParts()) {
            if (part instanceof CostAddMana || part instanceof CostUntapType) {
                return "cost:mana";     // the option's own cost makes mana, or readies a source
            }
        }
        if (sa.hasParam("ManaConversion")
                || (sa.getGrantorStatic() != null && sa.getGrantorStatic().hasParam("ManaConversion"))) {
            return "convert";
        }
        if (b.costWild) {
            return "coststatic";
        }
        // the card's own cost statics apply from where it is, and the board's scan may not hold it. One that does not
        // work from there is not read (Cemetery Prowler's reduction works on the battlefield and not in a hand); one
        // that works only on the stack is read above.
        boolean counted = b.reducerCounts;
        for (StaticAbility st : host.getStaticAbilities()) {
            if (!st.zonesCheck()) {
                continue;
            }
            if (st.checkMode(StaticAbilityMode.ReduceCost) || st.checkMode(StaticAbilityMode.RaiseCost)
                    || st.checkMode(StaticAbilityMode.SetCost)) {
                if (V2CostStatics.costStaticUnread(st, sa, announced) && V2CostStatics.most(st) == 0) {
                    return "coststatic";
                }
                counted |= !st.checkMode(StaticAbilityMode.RaiseCost) && V2CostStatics.counts(st)
                        && !V2CostStatics.relativeRead(st, sa, announced);
            }
        }
        // A part that is not mana and whose amount the cast sets (sacrifice X permanents, pay X life): a
        // reduction may be counted from that X. And a reduction counted from the game, where the option pays
        // with something beside mana and a tap: the payment may raise the count (a sacrifice, a discard).
        for (CostPart part : base.getCostParts()) {
            if (part instanceof CostPartMana || part instanceof CostTap) {
                continue;
            }
            if (part.convertAmount() == null) {
                return "x:cost";
            }
            if (counted) {
                return "coststatic:counted";
            }
        }
        return null;
    }

    /**
     * Whether each part can be given units that pay it (a matching by augmenting paths). A snow part takes a unit
     * of snow mana. A part of two generic or one colour ({2/W}) takes one unit of its colour or two units of any
     * type (rule 107.4e), so each choice among such parts is tried; past six of them the cost is left open.
     */
    private static boolean covers(List<ManaCostShard> shards, List<Integer> units) {
        final List<ManaCostShard> plain = new ArrayList<>();
        final List<ManaCostShard> two = new ArrayList<>();
        for (ManaCostShard sh : shards) {
            (sh.isOr2Generic() ? two : plain).add(sh);
        }
        if (two.size() > 6) {
            return true;
        }
        for (int colour = 0; colour < 1 << two.size(); colour++) {
            final List<Integer> pays = new ArrayList<>();
            for (ManaCostShard sh : plain) {
                pays.add(pays(sh));
            }
            for (int i = 0; i < two.size(); i++) {
                if ((colour & 1 << i) != 0) {
                    pays.add(two.get(i).getColorMask() & ALL);
                } else {
                    pays.add(ALL | SNOW | GEN);
                    pays.add(ALL | SNOW | GEN);
                }
            }
            if (match(pays, units)) {
                return true;
            }
        }
        return false;
    }

    /** The units that pay a part: the engine's own test of a part against a type, and snow mana for {S}. */
    private static int pays(ManaCostShard sh) {
        if (sh.isSnow()) {
            return SNOW;
        }
        int m = sh == ManaCostShard.GENERIC ? GEN : 0;
        for (byte t : ManaAtom.MANATYPES) {
            if (sh.canBePaidWithManaOfColor(t)) {
                m |= t & 0xFF;
            }
        }
        return m;
    }

    private static boolean match(List<Integer> parts, List<Integer> units) {
        final int n = parts.size();
        if (n > units.size()) {
            return false;
        }
        final int[] by = new int[units.size()];
        Arrays.fill(by, -1);
        final int[] pays = new int[n];
        for (int i = 0; i < n; i++) {
            pays[i] = parts.get(i);
        }
        for (int i = 0; i < n; i++) {
            if (!place(i, pays, units, by, new boolean[units.size()])) {
                return false;
            }
        }
        return true;
    }

    private static boolean place(int part, int[] pays, List<Integer> units, int[] by, boolean[] seen) {
        for (int u = 0; u < by.length; u++) {
            if (seen[u] || (units.get(u) & pays[part]) == 0) {
                continue;
            }
            seen[u] = true;
            if (by[u] < 0 || place(by[u], pays, units, by, seen)) {
                by[u] = part;
                return true;
            }
        }
        return false;
    }
}
