package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.Predicate;

import com.google.common.collect.ImmutableList;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Multiset;

import forge.card.CardType;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.game.Game;
import forge.game.GameEntityCounterTable;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.card.CounterEnumType;
import forge.game.card.CounterType;
import forge.game.cost.*;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.player.PlayerController;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import forge.util.Aggregates;
import forge.util.Expressions;
import forge.util.TextUtil;

/**
 * The cost decisions of a seat that has no screen, part for part the ones a person's seat makes
 * (forge.player.HumanCostDecision in forge-gui). Each visit computes the candidates, the amounts and the
 * restrictions the person's visit computes, in the person's order of steps. Where the person's visit calls back
 * into its controller, this one makes the same call on the controller it was given. Where the person's visit puts
 * an input or a dialog on the screen, this one asks its {@link Chooser}. It consults no heuristic, draws from the
 * random stream only where the person's visit draws (a discard at random), and writes nothing to the game.
 *
 * The person's selection input takes at most as many cards as its list holds, so every selection's bounds are
 * lowered to the size of its list, as the input lowers them. A prompt is English text and is not localized: the
 * localizer's bundle belongs to the screen.
 */
class V2CostDecision extends CostDecisionMakerBase {

    /**
     * What a cost decision asks of the seat. {@code part} is the simple class name of the cost part being decided
     * (for instance "CostSacrifice") and {@code step} names the step within the part; a step that a part repeats
     * keeps one name. A null return ends the decision as a decline at every ask. {@code optional} says whether the
     * person has a cancel at that point; where it is false a caller returns null only when it cannot answer.
     */
    interface Chooser {
        /** A part of the cost is about to be decided: the asks until the next part are that part's. */
        default void part() {
        }

        /**
         * Between {@code min} and {@code max} distinct cards of {@code options}, in the order picked. Where
         * {@code whole} is not null the selection as a whole must pass it as well; one that does not is taken and
         * the decision declines, as it does for the person who confirms such a selection.
         */
        List<Card> cards(String part, String step, SpellAbility sa, List<Card> options, int min, int max,
                boolean optional, Predicate<List<Card>> whole);

        /** Yes or no, where the person has a confirmation that is not a callback of the controller. */
        boolean confirm(String part, String step, SpellAbility sa);

        /** One player of {@code options}. */
        Player player(String part, String step, SpellAbility sa, List<Player> options, boolean optional);
    }

    private final Chooser chooser;
    private final PlayerController controller;
    private final String orString;
    /** Whether the cost must be paid. Agreeing to pay life sets it for the parts decided after. */
    private boolean mandatory;

    V2CostDecision(final Chooser chooser, final PlayerController controller, final Player p, final boolean effect,
            final SpellAbility ability, final Card source) {
        this(chooser, controller, p, effect, ability, source, null);
    }

    V2CostDecision(final Chooser chooser, final PlayerController controller, final Player p, final boolean effect,
            final SpellAbility ability, final Card source, final String orString) {
        super(p, effect, ability, source);
        this.chooser = chooser;
        this.controller = controller;
        this.orString = orString;
        this.mandatory = ability.getPayCosts().isMandatory();
    }

    @Override
    public boolean paysRightAfterDecision() {
        return true;
    }

    // The asks

    /** A part's name in a step: the class the engine's visitor reads it as, which for a part the visitor has no
     *  visit of its own for is the class it extends (teamwork is a tap of creatures, waterbending a mana part). */
    /** Says that the next visit is of a new part, and hands this back for the visit. */
    V2CostDecision part() {
        chooser.part();
        return this;
    }

    static String name(final CostPart cost) {
        if (cost instanceof forge.game.cost.CostTeamwork) {
            return "CostTapType";
        }
        if (cost instanceof forge.game.cost.CostWaterbend) {
            return "CostPartMana";
        }
        return cost.getClass().getSimpleName();
    }

    /**
     * The person's selection input: between min and max cards of the list, each bound lowered to the list's size.
     * It returns null when the seat declines.
     */
    private List<Card> select(final CostPart cost, final String step, final Iterable<Card> list, final int min,
            final int max, final boolean cancel, final Predicate<List<Card>> whole) {
        final List<Card> options = Collections.unmodifiableList(Lists.newArrayList(list));
        final int lo = Math.min(min, options.size());
        final int hi = Math.min(max, options.size());
        final List<Card> picked = chooser.cards(name(cost), step, ability, options, lo, hi, cancel, whole);
        if (picked == null) {
            return null;
        }
        if (picked.size() < lo || picked.size() > hi || !options.containsAll(picked)
                || new HashSet<>(picked).size() != picked.size()) {
            throw new IllegalStateException("V2CostDecision: " + name(cost) + "/" + step + " was answered " + picked
                    + ", which is not " + lo + " to " + hi + " distinct cards of " + options);
        }
        return picked;
    }

    private List<Card> select(final CostPart cost, final String step, final Iterable<Card> list, final int min,
            final int max, final boolean cancel) {
        return select(cost, step, list, min, max, cancel, null);
    }

    /**
     * One card of the list, or null on a decline. An empty list declines without an ask: the person's input has
     * nothing to select there and the person's list dialog is not shown.
     */
    private Card pickOne(final CostPart cost, final String step, final Iterable<Card> list, final boolean cancel) {
        if (Iterables.isEmpty(list)) {
            return null;
        }
        final List<Card> picked = select(cost, step, list, 1, 1, cancel);
        return picked == null ? null : picked.get(0);
    }

    /** The person's dialog of players, which may be closed with none chosen and is not shown for an empty list. */
    private Player pickPlayer(final CostPart cost, final String step, final List<Player> players) {
        if (players.isEmpty()) {
            return null;
        }
        final List<Player> options = Collections.unmodifiableList(new ArrayList<>(players));
        final Player picked = chooser.player(name(cost), step, ability, options, true);
        if (picked != null && !options.contains(picked)) {
            throw new IllegalStateException("V2CostDecision: " + name(cost) + "/" + step + " was answered "
                    + picked + ", which is not one of " + options);
        }
        return picked;
    }

    /**
     * A selection of n cards (n at least 1) in which every card after the first shares something with the first,
     * which is the rule of the person's input. It is asked as the first card and then the rest. The first is
     * offered only where enough other cards share with it, so that no first card leaves the selection without an
     * end; the selections that can be completed are the person's.
     */
    private List<Card> selectSharing(final CostPart cost, final Iterable<Card> list, final int n,
            final boolean cancel, final BiPredicate<Card, Card> sharesWithFirst) {
        final List<Card> all = Lists.newArrayList(list);
        final List<Card> firsts = new ArrayList<>();
        for (final Card first : all) {
            int others = 0;
            for (final Card c : all) {
                if (!c.equals(first) && sharesWithFirst.test(first, c)) {
                    others++;
                }
            }
            if (others >= n - 1) {
                firsts.add(first);
            }
        }
        if (firsts.isEmpty()) {
            return null;
        }
        final List<Card> head = select(cost, "first", firsts, 1, 1, cancel);
        if (head == null) {
            return null;
        }
        if (n == 1) {
            return head;
        }
        final Card first = head.get(0);
        final List<Card> sharers = new ArrayList<>();
        for (final Card c : all) {
            if (!c.equals(first) && sharesWithFirst.test(first, c)) {
                sharers.add(c);
            }
        }
        final List<Card> rest = select(cost, "rest", sharers, n - 1, n - 1, cancel);
        if (rest == null) {
            return null;
        }
        final List<Card> chosen = new ArrayList<>(head);
        chosen.addAll(rest);
        return chosen;
    }

    /** Counter types in the order of their names; the engine holds them in an order that differs by launch. */
    private static List<CounterType> byName(final Iterable<CounterType> types) {
        final List<CounterType> sorted = Lists.newArrayList(types);
        sorted.sort(Comparator.comparing(CounterType::getName));
        return sorted;
    }

    // The parts

    @Override
    public PaymentDecision visit(final CostAddMana cost) {
        return PaymentDecision.number(cost.getAbilityAmount(ability));
    }

    @Override
    public PaymentDecision visit(final CostChooseColor cost) {
        final int c = cost.getAbilityAmount(ability);
        return PaymentDecision.colors(player.getController().chooseColors("Choose a color", ability, c, c,
                ColorSet.WUBRG));
    }

    @Override
    public PaymentDecision visit(final CostChooseCreatureType cost) {
        final String choice = controller.chooseSomeType("Creature", ability, CardType.getAllCreatureTypes(), true);
        if (null == choice) {
            return null;
        }
        return PaymentDecision.type(choice);
    }

    @Override
    public PaymentDecision visit(final CostCollectEvidence cost) {
        final CardCollection list = CardLists.filter(player.getCardsIn(ZoneType.Graveyard),
                CardPredicates.canExiledBy(ability, isEffect()));
        final int total = AbilityUtils.calculateAmount(source, cost.getAmount(), ability);
        final List<Card> chosen = select(cost, "cards", list, 0, list.size(), true,
                s -> CardLists.getTotalCMC(s) >= total);
        if (chosen == null || CardLists.getTotalCMC(chosen) < total) {
            return null;
        }
        return PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostDiscard cost) {
        CardCollectionView hand = player.getCardsIn(ZoneType.Hand);
        final String discardType = cost.getType();

        if (cost.payCostFromSource()) {
            return hand.contains(source) ? PaymentDecision.card(source) : null;
        }

        if (discardType.equals("Hand")) {
            if (!mandatory && !controller.confirmPayment(cost, "Do you want to discard your hand?", ability)) {
                return null;
            }
            if (hand.size() > 1 && ability.getActivatingPlayer() != null) {
                hand = ability.getActivatingPlayer().getController().orderMoveToZoneList(hand, ZoneType.Graveyard,
                        ability);
            }
            return PaymentDecision.card(hand);
        }

        if (discardType.equals("LastDrawn")) {
            final Card lastDrawn = player.getLastDrawnCard();
            return hand.contains(lastDrawn) ? PaymentDecision.card(lastDrawn) : null;
        }

        int c = cost.getAbilityAmount(ability);

        if (discardType.equals("Random")) {
            // The cards are drawn from the game's random stream here, at the decision, as the person's are.
            CardCollectionView randomSubset = new CardCollection(Aggregates.random(hand, c));
            if (randomSubset.size() > 1 && ability.getActivatingPlayer() != null) {
                randomSubset = ability.getActivatingPlayer().getController().orderMoveToZoneList(randomSubset,
                        ZoneType.Graveyard, ability);
            }
            return PaymentDecision.card(randomSubset);
        }
        if (discardType.contains("+WithDifferentNames")) {
            // One card at a time; a card that shares a name with one chosen leaves the list.
            final CardCollection discarded = new CardCollection();
            while (c > 0) {
                final Card first = pickOne(cost, "card", hand, true);
                if (first == null) {
                    return null;
                }
                discarded.add(first);
                hand = CardLists.filter(hand, CardPredicates.sharesNameWith(first).negate());
                c--;
            }
            return PaymentDecision.card(discarded);
        }
        if (discardType.contains("+WithSameName")) {
            final String type = TextUtil.fastReplace(discardType, "+WithSameName", "");
            hand = CardLists.getValidCards(hand, type.split(";"), player, source, ability);
            final CardCollectionView valid = hand;
            hand = CardLists.filter(hand, c1 -> {
                for (final Card card : valid) {
                    if (!card.equals(c1) && card.getName().equals(c1.getName())) {
                        return true;
                    }
                }
                return false;
            });
            if (c == 0) {
                return PaymentDecision.card(new CardCollection());
            }
            // One card at a time; after the first only cards of its name stay in the list.
            final CardCollection discarded = new CardCollection();
            while (c > 0) {
                final Card first = pickOne(cost, "card", hand, true);
                if (first == null) {
                    return null;
                }
                discarded.add(first);
                final CardCollection filteredHand = CardLists.filter(hand, CardPredicates.nameEquals(first.getName()));
                filteredHand.remove(first);
                hand = filteredHand;
                c--;
            }
            return PaymentDecision.card(discarded);
        }

        hand = CardLists.getValidCards(hand, discardType.split(";"), player, source, ability);
        if (hand.size() < 1) {
            return null;
        }

        final List<Card> chosen = select(cost, "cards", hand, c, c, !mandatory);
        if (chosen == null || chosen.size() != c) {
            return null;
        }
        return PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostDamage cost) {
        final int c = cost.getAbilityAmount(ability);
        if (controller.confirmPayment(cost, "Do you want " + source + " to deal " + c + " damage to you?", ability)) {
            return PaymentDecision.number(c);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostDraw cost) {
        if (!cost.canPay(ability, player, isEffect())) {
            return null;
        }

        final int c = cost.getAbilityAmount(ability);
        final List<Player> res = cost.getPotentialPlayers(player, ability);

        final String message;
        if (orString != null && !orString.isEmpty()) {
            if (res.contains(player)) {
                message = "Do you want to draw " + c + " card(s)? (or: " + orString + ")";
            } else {
                message = "Do you want to let that player draw " + c + " card(s)? (or: " + orString + ")";
            }
        } else {
            message = "Draw " + c + " card(s)?";
        }

        if (!controller.confirmPayment(cost, message, ability)) {
            return null;
        }

        final PaymentDecision decision = PaymentDecision.players(res);
        decision.c = c;
        return decision;
    }

    @Override
    public PaymentDecision visit(final CostExile cost) {
        String type = cost.getType();
        Card onlyPayable = null;
        if (cost.payCostFromSource()) {
            onlyPayable = source;
        }
        if (type.equals("OriginalHost")) {
            onlyPayable = ability.getOriginalHost();
        }

        if (onlyPayable != null) {
            if (onlyPayable.canExiledBy(ability, isEffect()) && onlyPayable.getZone() == player.getZone(cost.from.get(0))
                    && controller.confirmPayment(cost, "Exile " + onlyPayable + "?", ability)) {
                return PaymentDecision.card(onlyPayable);
            }
            return null;
        }

        boolean fromTopGrave = false;
        if (type.contains("FromTopGrave")) {
            type = TextUtil.fastReplace(type, "FromTopGrave", "");
            fromTopGrave = true;
        }
        boolean totalCMCgreater = false;
        String totalM = null;
        if (type.contains("+withTotalCMCEQ")) {
            totalM = type.split("withTotalCMCEQ")[1];
            type = TextUtil.fastReplace(type, TextUtil.concatNoSpace("+withTotalCMCEQ", totalM), "");
        }
        if (type.contains("+withTotalCMCGE")) {
            totalCMCgreater = true;
            totalM = type.split("withTotalCMCGE")[1];
            type = TextUtil.fastReplace(type, TextUtil.concatNoSpace("+withTotalCMCGE", totalM), "");
        }
        String totalManaSymbolsColor = null;
        String totalManaSymbolsCmp = null;
        if (type.contains("+withTotalManaSymbols_")) {
            final String[] details = type.split("withTotalManaSymbols_")[1].split("_");
            totalManaSymbolsColor = details[0];
            totalManaSymbolsCmp = details[1];
            type = TextUtil.fastReplace(type,
                    TextUtil.concatNoSpace("+withTotalManaSymbols_", totalManaSymbolsColor, "_", totalManaSymbolsCmp), "");
        }
        boolean sharedType = false;
        if (type.contains("+withSharedCardType")) {
            sharedType = true;
            type = TextUtil.fastReplace(type, "+withSharedCardType", "");
        }
        int nTypes = -1;
        if (type.contains("+withTypesGE")) {
            final String num = type.split("withTypesGE")[1];
            type = TextUtil.fastReplace(type, TextUtil.concatNoSpace("+withTypesGE", num), "");
            nTypes = Integer.parseInt(num);
        }

        final Game game = player.getGame();
        CardCollection list;
        if (cost.zoneRestriction != 1) {
            list = new CardCollection(game.getCardsIn(cost.from));
        } else {
            list = new CardCollection(player.getCardsIn(cost.from));
        }

        if (type.equals("All")) {
            final String question = "Exile all " + list.size() + " card(s) from your " + cost.from.get(0) + "?";
            if (controller.confirmPayment(cost, question, ability)) {
                return PaymentDecision.card(list);
            }
            return null;
        }
        list = CardLists.getValidCards(list, type.split(";"), player, source, ability);
        list = CardLists.filter(list, CardPredicates.canExiledBy(ability, isEffect()));

        if (totalM != null) {
            // At least the needed count of cards, whose mana values must total the amount (or reach it).
            final int needed = Integer.parseInt(cost.getAmount().split("\\+")[0]);
            final int total = AbilityUtils.calculateAmount(source, totalM, ability);
            final boolean reach = totalCMCgreater;
            final List<Card> chosen = select(cost, "cards", list, needed, list.size(), true, s -> {
                final int sum = CardLists.getTotalCMC(s);
                return reach ? sum >= total : sum == total;
            });
            if (chosen == null) {
                return null;
            }
            final int sum = CardLists.getTotalCMC(chosen);
            if ((sum != total && !totalCMCgreater) || (sum < total && totalCMCgreater)) {
                return null;
            }
            return PaymentDecision.card(chosen);
        }

        if (totalManaSymbolsColor != null) {
            // At least the needed count of cards, whose mana symbols of one color must compare as the cost says.
            final int needed = Integer.parseInt(cost.getAmount().split("\\+")[0]);
            final byte color = MagicColor.fromName(totalManaSymbolsColor);
            final String cmp = totalManaSymbolsCmp;
            final int right = AbilityUtils.calculateAmount(source, cmp.substring(2), ability);
            final List<Card> chosen = select(cost, "cards", list, needed, list.size(), true,
                    s -> Expressions.compare(CardLists.getTotalChroma(s, color), cmp, right));
            if (chosen == null || !Expressions.compare(CardLists.getTotalChroma(chosen, color), cmp, right)) {
                return null;
            }
            return PaymentDecision.card(chosen);
        }

        if (nTypes > -1) {
            // At least one card, which together must have the number of card types the cost names.
            final int types = nTypes;
            final List<Card> chosen = select(cost, "cards", list, 1, list.size(), true,
                    s -> Expressions.compare(AbilityUtils.countCardTypesFromList(s, false), "GE", types));
            if (chosen == null
                    || !Expressions.compare(AbilityUtils.countCardTypesFromList(chosen, false), "GE", nTypes)) {
                return null;
            }
            return PaymentDecision.card(chosen);
        }

        final int c = cost.getAbilityAmount(ability);

        if (list.size() < c) {
            return null;
        }

        if (c == 0) {
            return PaymentDecision.number(c);
        }

        if (cost.from.size() == 1) {
            final ZoneType fromZone = cost.from.get(0);
            if (fromZone == ZoneType.Battlefield || fromZone == ZoneType.Hand) {
                final List<Card> chosen = select(cost, "cards", list, c, c, !mandatory);
                return chosen == null ? null : PaymentDecision.card(chosen);
            }

            if (fromZone == ZoneType.Library) {
                return exileFromTop(cost, c);
            }
        }
        if (fromTopGrave) {
            return exileFromTopGraveType(c, list);
        }
        if (cost.zoneRestriction != 0) {
            return exileFromMiscZone(cost, c, list, sharedType);
        }

        // The cards must come from one player's zone: only players who own enough of them are offered.
        final List<Player> payableZone = new ArrayList<>();
        for (final Player p : game.getPlayers()) {
            final CardCollection enoughType = CardLists.filter(list, CardPredicates.isOwner(p));
            if (enoughType.size() < c) {
                list.removeAll(enoughType);
            } else {
                payableZone.add(p);
            }
        }
        return exileFromSame(cost, list, c, payableZone);
    }

    /** The owner whose zone is exiled from, and then the cards; the person has no cancel at the cards. */
    private PaymentDecision exileFromSame(final CostExile cost, final CardCollectionView list, final int nNeeded,
            final List<Player> payableZone) {
        if (nNeeded == 0) {
            return PaymentDecision.number(0);
        }
        final Player p = pickPlayer(cost, "owner", payableZone);
        if (p == null) {
            return null;
        }

        final CardCollection typeList = CardLists.filter(list, CardPredicates.isOwner(p));
        if (typeList.size() < nNeeded) {
            return null;
        }

        final List<Card> chosen = select(cost, "cards", typeList, nNeeded, nNeeded, false);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    private PaymentDecision exileFromTop(final CostExile cost, final int nNeeded) {
        final CardCollectionView list = player.getCardsIn(ZoneType.Library, nNeeded);
        if (!controller.confirmPayment(cost, "Exile " + nNeeded + " card(s) from the top of your library?", ability)) {
            return null;
        }
        return PaymentDecision.card(list);
    }

    private PaymentDecision exileFromMiscZone(final CostExile cost, final int nNeeded, final CardCollection typeList,
            final boolean sharedType) {
        // A trigger that can only ever exile its one card is a confirmation, not a choice of card.
        if (cost.zoneRestriction == -1 && ability.isTrigger() && nNeeded == 1 && typeList.size() == 1) {
            if (controller.confirmPayment(cost, "Exile " + typeList.getFirst() + "?", ability)) {
                return PaymentDecision.card(typeList.getFirst());
            }
            return null;
        }

        if (!sharedType) {
            // The person's dialog lets fewer be chosen, which cancels the payment. The seat chose to pay when it
            // chose the action, so it is asked for exactly what the part needs, as every other part asks.
            if (typeList.size() < nNeeded) {
                return null;
            }
            final List<Card> chosen = select(cost, "cards", typeList, nNeeded, nNeeded, false);
            if (chosen == null || chosen.size() < nNeeded) {
                return null;
            }
            return PaymentDecision.card(chosen);
        }

        if (typeList.size() < nNeeded) {
            return null;
        }

        // Every card after the first must share a card type with the first.
        final List<Card> chosen = selectSharing(cost, typeList, nNeeded, !mandatory,
                (first, c) -> first.sharesCardTypeWith(c));
        if (chosen == null || chosen.size() < nNeeded) {
            return null;
        }
        return PaymentDecision.card(chosen);
    }

    private PaymentDecision exileFromTopGraveType(final int nNeeded, final CardCollection typeList) {
        Collections.reverse(typeList);
        return PaymentDecision.card(Iterables.limit(typeList, nNeeded));
    }

    @Override
    public PaymentDecision visit(final CostExileFromStack cost) {
        final Game game = player.getGame();

        final String type = cost.getType();
        final List<SpellAbility> saList = new ArrayList<>();
        final List<Card> cardList = new ArrayList<>();

        for (final SpellAbilityStackInstance si : game.getStack()) {
            final Card stC = si.getSourceCard();
            final SpellAbility stSA = si.getSpellAbility().getRootAbility();
            if (stC.isValid(cost.getType().split(";"), ability.getActivatingPlayer(), source, ability) && stSA.isSpell()) {
                saList.add(stSA);
                cardList.add(stC);
            }
        }

        if (type.equals("All")) {
            return PaymentDecision.spellabilities(saList);
        }
        final int c = cost.getAbilityAmount(ability);

        if (saList.size() < c) {
            return null;
        }

        // The person picks a spell by its description. Here a spell is picked as its card on the stack, which
        // names one spell only while no two spells there are one card.
        if (new HashSet<>(cardList).size() != cardList.size()) {
            return null;
        }

        final List<SpellAbility> exiled = new ArrayList<>();
        for (int i = 0; i < c; i++) {
            final Card picked = pickOne(cost, "spell", cardList, true);
            if (picked == null) {
                return null;
            }
            final int at = cardList.indexOf(picked);
            exiled.add(saList.remove(at));
            cardList.remove(at);
        }
        return PaymentDecision.spellabilities(exiled);
    }

    @Override
    public PaymentDecision visit(final CostExiledMoveToGrave cost) {
        final int c = cost.getAbilityAmount(ability);

        final Player activator = ability.getActivatingPlayer();
        final CardCollection list = CardLists.getValidCards(activator.getGame().getCardsIn(ZoneType.Exile),
                cost.getType().split(";"), activator, source, ability);

        if (list.size() < c) {
            return null;
        }
        int min = c;
        if (ability.isOptionalTrigger()) {
            min = 0;
        }
        // The person's dialog has no cancel; fewer cards than the cost names decline.
        final List<Card> chosen = select(cost, "cards", list, min, c, false);
        if (chosen == null || chosen.size() < c) {
            return null;
        }
        return PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostExert cost) {
        final CardCollectionView list = CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield),
                cost.getType().split(";"), player, source, ability);

        if (cost.payCostFromSource()) {
            if (source.getController() == ability.getActivatingPlayer() && source.isInPlay()) {
                return controller.confirmPayment(cost, "Exert " + source + "?", ability)
                        ? PaymentDecision.card(source) : null;
            }
            return null;
        }

        final int c = cost.getAbilityAmount(ability);
        if (0 == c) {
            return PaymentDecision.number(0);
        }
        if (list.size() < c) {
            return null;
        }
        final List<Card> chosen = select(cost, "cards", list, c, c, true);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostEnlist cost) {
        final CardCollectionView list = CostEnlist.getCardsForEnlisting(player);
        if (list.isEmpty()) {
            return null;
        }
        final List<Card> chosen = select(cost, "cards", list, 1, 1, true);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostFlipCoin cost) {
        final int c = cost.getAbilityAmount(ability);
        if (!controller.confirmPayment(cost, "Do you want to flip " + c + " coin(s)?", ability)) {
            return null;
        }
        return PaymentDecision.number(c);
    }

    @Override
    public PaymentDecision visit(final CostForage cost) {
        final CardCollection food = CardLists.filter(player.getCardsIn(ZoneType.Battlefield),
                CardPredicates.isType("Food"), CardPredicates.canBeSacrificedBy(ability, isEffect()));
        final CardCollection exile = CardLists.filter(player.getCardsIn(ZoneType.Graveyard),
                CardPredicates.canExiledBy(ability, isEffect()));
        if (!food.isEmpty() && exile.size() >= 3) {
            // both ways are open: a Food to sacrifice, or none for three cards of the graveyard (interface version 7,
            // point 15)
            final List<Card> chosen = select(cost, "food", food, 0, 1, !mandatory);
            if (chosen == null) {
                return null;
            }
            if (!chosen.isEmpty()) {
                return PaymentDecision.card(chosen);
            }
            food.clear();
        }
        if (!food.isEmpty() && controller.confirmPayment(cost, "Sacrifice Food", ability)) {
            final List<Card> chosen = select(cost, "food", food, 1, 1, !mandatory);
            return chosen == null ? null : PaymentDecision.card(chosen);
        }
        if (exile.size() >= 3) {
            final List<Card> chosen = select(cost, "exile", exile, 3, 3, !mandatory);
            return chosen == null ? null : PaymentDecision.card(chosen);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostRollDice cost) {
        final int c = cost.getAbilityAmount(ability);
        if (!controller.confirmPayment(cost, "Do you want to roll " + c + " d" + cost.getType() + "?", ability)) {
            return null;
        }
        return PaymentDecision.number(c);
    }

    @Override
    public PaymentDecision visit(final CostGainControl cost) {
        final int c = cost.getAbilityAmount(ability);

        final CardCollectionView list = player.getCardsIn(ZoneType.Battlefield);
        CardCollectionView validCards = CardLists.getValidCards(list, cost.getType().split(";"), player, source, ability);
        validCards = CardLists.filter(validCards, crd -> crd.canBeControlledBy(player));

        // The person has no cancel here.
        final List<Card> chosen = select(cost, "cards", validCards, c, c, false);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostGainLife cost) {
        final List<Player> oppsThatCanGainLife = new ArrayList<>();
        for (final Player opp : cost.getPotentialTargets(player, ability)) {
            if (opp.canGainLife()) {
                oppsThatCanGainLife.add(opp);
            }
        }

        if (cost.getCntPlayers() == Integer.MAX_VALUE) {
            return PaymentDecision.players(oppsThatCanGainLife);
        }

        final Player picked = pickPlayer(cost, "player", oppsThatCanGainLife);
        if (picked == null) {
            return null;
        }
        return PaymentDecision.players(Lists.newArrayList(picked));
    }

    @Override
    public PaymentDecision visit(final CostMill cost) {
        final int c = cost.getAbilityAmount(ability);

        final String message;
        if (orString != null && !orString.isEmpty()) {
            message = "Do you want to mill " + c + " card(s)? (or: " + orString + ")";
        } else {
            message = "Mill " + c + " card(s) from your library?";
        }

        if (!controller.confirmPayment(cost, message, ability)) {
            return null;
        }
        return PaymentDecision.number(c);
    }

    @Override
    public PaymentDecision visit(final CostPayLife cost) {
        final int c = cost.getAbilityAmount(ability);

        if (mandatory) {
            return PaymentDecision.number(c);
        }

        final String message;
        if (orString != null && !orString.isEmpty()) {
            message = "Do you want to pay " + c + " life? (or: " + orString + ")";
        } else {
            message = "Pay " + c + " life?";
        }

        if (player.canPayLife(c, isEffect(), ability) && controller.confirmPayment(cost, message, ability)) {
            // Once life is agreed to, the parts decided after it may not be cancelled, unless the game can
            // restore its state.
            if (!player.getGame().EXPERIMENTAL_RESTORE_SNAPSHOT) {
                mandatory = true;
            }
            return PaymentDecision.number(c);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostPayEnergy cost) {
        final int c = cost.getAbilityAmount(ability);
        if (player.canPayEnergy(c) && controller.confirmPayment(cost, "Pay " + c + " {E}?", ability)) {
            return PaymentDecision.number(c);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostPayShards cost) {
        final int c = cost.getAbilityAmount(ability);
        if (player.canPayShards(c) && controller.confirmPayment(cost, "Pay " + c + " {M} (Mana Shards)?", ability)) {
            return PaymentDecision.number(c);
        }
        return null;
    }

    @Override
    public PaymentDecision visit(final CostPartMana cost) {
        // Mana is paid after the decision, by the engine's payment of the seat.
        return new PaymentDecision(0);
    }

    @Override
    public PaymentDecision visit(final CostPromiseGift cost) {
        final PlayerCollection opponents = cost.getPotentialPlayers(player, ability);
        final Player giftee = controller.chooseSingleEntityForEffect(opponents, null, ability,
                "Choose an opponent to promise a gift", false, null, null);
        if (giftee == null) {
            return null;
        }
        return PaymentDecision.players(Lists.newArrayList(giftee));
    }

    @Override
    public PaymentDecision visit(final CostPutCardToLib cost) {
        final int c = cost.getAbilityAmount(ability);

        final CardCollection list = CardLists.getValidCards(cost.sameZone ? player.getGame().getCardsIn(cost.getFrom())
                : player.getCardsIn(cost.getFrom()), cost.getType().split(";"), player, source, ability);

        if (cost.payCostFromSource()) {
            return source.getZone() == player.getZone(cost.from)
                    && controller.confirmPayment(cost, "Put " + source + " into your library?", ability)
                    ? PaymentDecision.card(source) : null;
        }

        if (cost.from == ZoneType.Hand) {
            final List<Card> chosen = select(cost, "cards", list, c, c, true);
            return chosen == null ? null : PaymentDecision.card(chosen);
        }

        if (cost.sameZone) {
            // The cards must come from one player's zone: only players who own enough of them are offered.
            final List<Player> payableZone = new ArrayList<>();
            for (final Player p : player.getGame().getPlayers()) {
                final CardCollectionView enoughType = CardLists.filter(list, CardPredicates.isOwner(p));
                if (enoughType.size() < c) {
                    list.removeAll(enoughType);
                } else {
                    payableZone.add(p);
                }
            }
            return putFromSame(cost, list, c, payableZone);
        }
        return putFromMiscZone(cost, c, list);
    }

    /** One card at a time, each of which the person may decline. */
    private PaymentDecision putFromMiscZone(final CostPutCardToLib cost, final int nNeeded, final CardCollection typeList) {
        if (typeList.size() < nNeeded) {
            return null;
        }

        final CardCollection chosen = new CardCollection();
        final List<Card> left = Lists.newArrayList(typeList);
        for (int i = 0; i < nNeeded; i++) {
            final Card picked = pickOne(cost, "card", left, true);
            if (picked == null) {
                return null;
            }
            left.remove(picked);
            chosen.add(picked);
        }
        return PaymentDecision.card(chosen);
    }

    /** The owner whose zone the cards leave, and then one card at a time. */
    private PaymentDecision putFromSame(final CostPutCardToLib cost, final CardCollectionView list, final int nNeeded,
            final List<Player> payableZone) {
        if (nNeeded == 0) {
            return PaymentDecision.number(0);
        }

        final Player p = pickPlayer(cost, "owner", payableZone);
        if (p == null) {
            return null;
        }

        final CardCollection typeList = CardLists.filter(list, CardPredicates.isOwner(p));
        return putFromMiscZone(cost, nNeeded, typeList);
    }

    @Override
    public PaymentDecision visit(final CostPutCounter cost) {
        final int c = cost.getAbilityAmount(ability);

        if (cost.payCostFromSource()) {
            // An unless-cost is one the player might not want to pay.
            if (isEffect() && ability.hasParam("UnlessCost") && !controller.confirmPayment(cost,
                    "Put " + c + " " + cost.getCounter().getName() + " counter(s) on " + ability.getHostCard() + "?",
                    ability)) {
                return null;
            }
            return PaymentDecision.card(source);
        }

        CardCollectionView typeList = CardLists.getValidCards(source.getGame().getCardsIn(ZoneType.Battlefield),
                cost.getType().split(";"), player, ability.getHostCard(), ability);
        typeList = CardLists.filter(typeList, CardPredicates.canReceiveCounters(cost.getCounter()));

        if (typeList.isEmpty()) {
            return null;
        }

        final List<Card> chosen = select(cost, "cards", typeList, 1, 1, !mandatory);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostPutCounterYou cost) {
        final int c = cost.getAbilityAmount(ability);
        if (!controller.confirmPayment(cost,
                "Put " + c + " " + cost.getCounter().getName() + " counter(s) on " + controller.getPlayer() + "?",
                ability)) {
            return null;
        }
        return PaymentDecision.number(c);
    }

    @Override
    public PaymentDecision visit(final CostBlight cost) {
        return this.visit((CostPutCounter) cost);
    }

    @Override
    public PaymentDecision visit(final CostReturn cost) {
        final int c = cost.getAbilityAmount(ability);

        if (cost.payCostFromSource()) {
            final Card card = ability.getHostCard();
            if (card.getController() == player && card.isInPlay()) {
                return controller.confirmPayment(cost, "Return " + card + " to hand?", ability)
                        ? PaymentDecision.card(card) : null;
            }
            return null;
        }

        final CardCollectionView validCards = CardLists.getValidCards(
                ability.getActivatingPlayer().getCardsIn(ZoneType.Battlefield), cost.getType().split(";"), player,
                source, ability);

        if (validCards.size() < c) {
            return null;
        }

        final List<Card> chosen = select(cost, "cards", validCards, c, c, !mandatory);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostReveal cost) {
        if (cost.payCostFromSource()) {
            return PaymentDecision.card(source);
        }
        if (cost.getType().equals("Hand")) {
            return PaymentDecision.card(player.getCardsIn(ZoneType.Hand));
        }
        if (cost.getType().equals("SameColor")) {
            final int num = cost.getAbilityAmount(ability);
            final CardCollectionView from = player.getCardsIn(cost.getRevealFrom());
            final CardCollectionView hand = CardLists.filter(from, c -> {
                for (final Card card : from) {
                    if (!card.equals(c) && card.sharesColorWith(c)) {
                        return true;
                    }
                }
                return false;
            });
            if (num == 0) {
                return PaymentDecision.number(0);
            }
            // The person's input takes as many cards as the list holds when it holds fewer than the cost names,
            // and takes none from an empty list.
            final int n = Math.min(num, hand.size());
            final List<Card> chosen;
            if (n == 0) {
                chosen = select(cost, "cards", hand, 0, 0, !mandatory);
            } else {
                // Every card after the first must share a color with the first.
                chosen = selectSharing(cost, hand, n, !mandatory, (first, c) -> c.sharesColorWith(first));
            }
            return chosen == null ? null : PaymentDecision.card(chosen);
        }

        final int num = cost.getAbilityAmount(ability);

        CardCollectionView hand = player.getCardsIn(cost.getRevealFrom());
        hand = CardLists.getValidCards(hand, cost.getType().split(";"), player, source, ability);

        if (hand.size() < num) {
            return null;
        }
        if (num == 0) {
            return PaymentDecision.number(0);
        }
        // Exactly enough cards are revealed without an ask, unless the cost comes from a play effect, which the
        // player might not want to pay.
        if (!ability.isCastFromPlayEffect() && hand.size() == num) {
            return PaymentDecision.card(hand);
        }

        final List<Card> chosen = select(cost, "cards", hand, num, num, !mandatory);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostBehold cost) {
        final int num = cost.getAbilityAmount(ability);

        CardCollectionView hand = player.getCardsIn(cost.getRevealFrom());
        hand = CardLists.getValidCards(hand, cost.getType().split(";"), player, source, ability);

        if (hand.size() < num) {
            return null;
        }

        final List<Card> chosen = select(cost, "cards", hand, num, num, !mandatory);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostBeholdExile cost) {
        return this.visit((CostBehold) cost);
    }

    @Override
    public PaymentDecision visit(final CostRevealChosen cost) {
        return PaymentDecision.number(1);
    }

    @Override
    public PaymentDecision visit(final CostRemoveAnyCounter cost) {
        final int c = cost.getAbilityAmount(ability);
        final String type = cost.getType();
        final CounterType counterType = cost.counter;

        CardCollectionView list;
        if (cost.payCostFromSource()) {
            list = new CardCollection(ability.getHostCard());
        } else {
            list = CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield), type.split(";"), player, source, ability);
        }
        list = CardLists.filter(list, CardPredicates.hasCounters());

        // The person takes one counter at a time by selecting its card, the same card as often as it has counters
        // left, and may cancel at every selection. A card is offered while a selection of it would take a counter.
        final GameEntityCounterTable counterTable = new GameEntityCounterTable();
        if (c <= 0) {
            // The person's input for no counter is accepted as it stands, or cancelled.
            return select(cost, "card", list, 0, 0, true) == null ? null : PaymentDecision.counters(counterTable);
        }
        while (counterTable.totalValues() < c) {
            final List<Card> open = new ArrayList<>();
            for (final Card card : list) {
                if (counterType != null) {
                    if (card.canRemoveCounters(counterType)
                            && card.getCounters(counterType) > counterTable.get(null, card, counterType)) {
                        open.add(card);
                    }
                } else if (!removable(card, counterTable).isEmpty()) {
                    open.add(card);
                }
            }
            final Card card = pickOne(cost, "card", open, true);
            if (card == null) {
                return null;
            }
            CounterType cType = counterType;
            if (cType == null) {
                final List<CounterType> types = removable(card, counterTable);
                cType = controller.chooseCounterType(types, ability, "Select type of counters to remove", null);
                if (cType == null || !types.contains(cType)) {
                    return null;
                }
            }
            counterTable.put(null, card, cType, 1);
        }
        return PaymentDecision.counters(counterTable);
    }

    /** The counter types a card has left beside the table's, of those that can be removed from it, by name. */
    private static List<CounterType> removable(final Card card, final GameEntityCounterTable counterTable) {
        final List<CounterType> types = new ArrayList<>();
        for (final CounterType ct : byName(counterTable.filterToRemove(card).elementSet())) {
            if (card.canRemoveCounters(ct)) {
                types.add(ct);
            }
        }
        return types;
    }

    @Override
    public PaymentDecision visit(final CostRemoveCounter cost) {
        final String amount = cost.getAmount();
        final String type = cost.getType();
        final CounterType cntrs = cost.counter;
        final boolean anyCounters = cntrs == null;
        final GameEntityCounterTable counterTable;

        int cntRemoved = 1;
        if (!amount.equals("All")) {
            cntRemoved = cost.getAbilityAmount(ability);
        }

        if (cost.payCostFromSource()) {
            final int maxCounters = anyCounters ? source.getNumAllCounters() : source.getCounters(cntrs);
            if (amount.equals("All")) {
                if (!chooser.confirm(name(cost), "all", ability)) {
                    return null;
                }
                cntRemoved = maxCounters;
            } else if (ability != null && !ability.isPwAbility()) {
                // A planeswalker's ability is not confirmed.
                if (maxCounters < cntRemoved) {
                    return null;
                }
                if (!controller.confirmPayment(cost, "Remove " + amount + " " + (anyCounters ? "" : cntrs.getName())
                        + " counter(s) from " + source + "?", ability)) {
                    return null;
                }
            }

            if (maxCounters < cntRemoved) {
                return null;
            }
            counterTable = generateCounterTable(source, cntrs, cntRemoved >= 0 ? cntRemoved : maxCounters, ability);
            if (counterTable == null || counterTable.isEmpty()) {
                return null;
            }
            return PaymentDecision.counters(counterTable);

        } else if (type.equals("OriginalHost")) {
            final Card origHost = ability.getOriginalHost();
            final int maxCounters = anyCounters ? origHost.getNumAllCounters() : origHost.getCounters(cntrs);
            if (amount.equals("All")) {
                cntRemoved = maxCounters;
            }
            if (maxCounters < cntRemoved) {
                return null;
            }

            counterTable = generateCounterTable(origHost, cntrs, cntRemoved >= 0 ? cntRemoved : maxCounters, ability);
            if (counterTable == null || counterTable.isEmpty()) {
                return null;
            }
            return PaymentDecision.counters(counterTable);
        }

        CardCollectionView validCards = CardLists.getValidCards(player.getCardsIn(cost.zone), type.split(";"), player,
                source, ability);
        // All the counters come from one card.
        validCards = anyCounters ? CardLists.filterAnyCounters(validCards, cntRemoved)
                : CardLists.filter(validCards, CardPredicates.hasCounter(cntrs, cntRemoved));
        if (validCards.isEmpty()) {
            return null;
        }

        final Card selected = pickOne(cost, "card", validCards, true);
        if (selected == null) {
            return null;
        }

        counterTable = generateCounterTable(selected, cntrs, cntRemoved, ability);
        if (counterTable == null || counterTable.isEmpty()) {
            return null;
        }
        return PaymentDecision.counters(counterTable);
    }

    /**
     * The counters taken from one card. A cost of one counter type takes that type. A cost of any type takes the
     * card's one type when it has one, and otherwise asks the controller of the card's controller for a type and
     * then a number, until enough are taken. It returns null when a callback gives no type or a number below the
     * least it was asked for, where the person's dialog would be shown again.
     */
    private GameEntityCounterTable generateCounterTable(final Card c, final CounterType cType, int cntToRemove,
            final SpellAbility sa) {
        final GameEntityCounterTable counterTable = new GameEntityCounterTable();
        if (cType != null) {
            counterTable.put(null, c, cType, cntToRemove);
            return counterTable;
        }
        Multiset<CounterType> cMap = counterTable.filterToRemove(c);
        for (final CounterType ct : ImmutableList.copyOf(cMap.elementSet())) {
            if (!c.canRemoveCounters(ct)) {
                cMap.remove(ct);
            }
        }
        if (cMap.isEmpty()) {
            return counterTable;
        }
        if (cMap.elementSet().size() == 1) {
            counterTable.put(null, c, cMap.elementSet().iterator().next(), cntToRemove);
            return counterTable;
        }
        while (cntToRemove > 0) {
            final PlayerController pc = c.getController().getController();

            final CounterType chosen = pc.chooseCounterType(byName(cMap.elementSet()), sa,
                    "Select type of counters to remove", null);
            if (chosen == null) {
                return null;
            }

            final int max = Math.min(cntToRemove, cMap.count(chosen));
            final int remaining = cMap.size();
            final int min = Math.max(1, max - remaining);
            final int chosenAmount = pc.chooseNumber(sa, "Select the number of " + chosen.getName()
                    + " counters to remove", min, max, null);
            if (chosenAmount < min) {
                return null;
            }

            counterTable.put(null, c, chosen, chosenAmount);
            cMap = counterTable.filterToRemove(c);
            cntToRemove -= chosenAmount;
        }
        return counterTable;
    }

    @Override
    public PaymentDecision visit(final CostSacrifice cost) {
        final String amount = cost.getAmount();
        String type = cost.getType();

        if (cost.payCostFromSource()) {
            if (source.getController() == ability.getActivatingPlayer() && source.canBeSacrificedBy(ability, isEffect())
                    && (mandatory || controller.confirmPayment(cost, "Sacrifice " + source + "?", ability))) {
                return PaymentDecision.card(source);
            }
            return null;
        }

        if (type.equals("OriginalHost")) {
            final Card host = ability.getOriginalHost();
            if (host.getController() == ability.getActivatingPlayer() && host.canBeSacrificedBy(ability, isEffect())
                    && controller.confirmPayment(cost, "Sacrifice " + host + "?", ability)) {
                return PaymentDecision.card(host);
            }
            return null;
        }

        boolean differentNames = false;
        if (type.contains("+WithDifferentNames")) {
            type = type.replace("+WithDifferentNames", "");
            differentNames = true;
        }

        CardCollectionView list = CardLists.filter(player.getCardsIn(ZoneType.Battlefield),
                CardPredicates.canBeSacrificedBy(ability, isEffect()));
        list = CardLists.getValidCards(list, type.split(";"), player, source, ability);

        if (amount.equals("All")) {
            return PaymentDecision.card(list);
        }

        int c = cost.getAbilityAmount(ability);
        if (0 == c) {
            return PaymentDecision.number(0);
        }
        if (differentNames) {
            // One card at a time; a card that shares a name with one chosen leaves the list.
            final CardCollection chosen = new CardCollection();
            while (c > 0) {
                final Card first = pickOne(cost, "card", list, true);
                if (first == null) {
                    return null;
                }
                chosen.add(first);
                list = CardLists.filter(list, CardPredicates.sharesNameWith(first).negate());
                c--;
            }
            return PaymentDecision.card(chosen);
        }

        if (list.size() < c) {
            return null;
        }

        final List<Card> chosen = select(cost, "cards", list, c, c, !mandatory);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostTap cost) {
        return PaymentDecision.number(1);
    }

    @Override
    public PaymentDecision visit(final CostTapType cost) {
        String type = cost.getType();
        final String amount = cost.getAmount();

        if (type.equals("OriginalHost")) {
            final Card host = ability.getOriginalHost();
            if (host.canTap()) {
                return PaymentDecision.card(host);
            }
            return null;
        }

        boolean sameType = false;
        if (type.contains(".sharesCreatureTypeWith")) {
            sameType = true;
            type = TextUtil.fastReplace(type, ".sharesCreatureTypeWith", "");
        }

        boolean totalPower = false;
        String totalP = "";
        if (type.contains("+withTotalPowerGE")) {
            totalPower = true;
            totalP = type.split("withTotalPowerGE")[1];
            type = TextUtil.fastReplace(type, TextUtil.concatNoSpace("+withTotalPowerGE", totalP), "");
        }

        CardCollection typeList = CardLists.getValidCards(player.getCardsIn(ZoneType.Battlefield), type.split(";"),
                player, source, ability);
        typeList = CardLists.filter(typeList, ability.isCrew() ? CardPredicates.CAN_CREW : CardPredicates.CAN_TAP);

        Integer c = null;
        if (!amount.equals("Any")) {
            c = cost.getAbilityAmount(ability);
        }

        if (c != null && c == 0) {
            return PaymentDecision.number(0);
        }

        if (sameType) {
            if (c == null) {
                return null;
            }
            final CardCollection all = typeList;
            typeList = CardLists.filter(typeList, c12 -> {
                for (final Card card : all) {
                    if (!card.equals(c12) && card.sharesCreatureTypeWith(c12)) {
                        return true;
                    }
                }
                return false;
            });

            // One card at a time; only cards that share a creature type with every card chosen stay in the list.
            final CardCollection tapped = new CardCollection();
            for (int n = c; n > 0; n--) {
                final Card first = pickOne(cost, "card", typeList, true);
                if (first == null) {
                    return null;
                }
                tapped.add(first);
                typeList = CardLists.filter(typeList, c1 -> c1.sharesCreatureTypeWith(first));
                typeList.remove(first);
            }
            return PaymentDecision.card(tapped);
        }

        if (totalPower) {
            // Any number of cards, whose power must total at least the amount (crewing a vehicle).
            final int i = Integer.parseInt(totalP);
            final List<Card> chosen = select(cost, "cards", typeList, 0, typeList.size(), true,
                    s -> CardLists.getTotalPower(s, ability) >= i);
            if (chosen == null || CardLists.getTotalPower(chosen, ability) < i) {
                return null;
            }
            return PaymentDecision.card(chosen);
        }

        if (c == null || c > typeList.size()) {
            return null;
        }

        final List<Card> chosen = select(cost, "cards", typeList, c, c, !mandatory);
        return chosen == null ? null : PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostUntapType cost) {
        CardCollection typeList = CardLists.getValidCards(player.getGame().getCardsIn(ZoneType.Battlefield),
                cost.getType().split(";"), player, source, ability);
        typeList = CardLists.filter(typeList, c -> c.canUntap(null, false)
                && (c.getCounters(CounterEnumType.STUN) == 0 || c.canRemoveCounters(CounterEnumType.STUN)));
        final int c = cost.getAbilityAmount(ability);
        final List<Card> chosen = select(cost, "cards", typeList, c, c, true);
        if (chosen == null || chosen.size() != c) {
            return null;
        }
        return PaymentDecision.card(chosen);
    }

    @Override
    public PaymentDecision visit(final CostUntap cost) {
        return PaymentDecision.number(1);
    }

    @Override
    public PaymentDecision visit(final CostUnattach cost) {
        final CardCollection cardToUnattach = cost.findCardToUnattach(source, player, ability);
        if (cardToUnattach.size() == 1
                && controller.confirmPayment(cost, "Unattach " + cardToUnattach.getFirst() + "?", ability)) {
            return PaymentDecision.card(cardToUnattach.getFirst());
        }
        if (cardToUnattach.size() > 1) {
            final int c = cost.getAbilityAmount(ability);
            final List<Card> chosen = select(cost, "cards", cardToUnattach, c, c, true);
            if (chosen == null || chosen.size() != c) {
                return null;
            }
            return PaymentDecision.card(chosen);
        }
        return null;
    }
}
