package forge.ai.anvil;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

import org.apache.commons.lang3.StringUtils;

import forge.card.CardType;
import forge.game.card.Card;
import forge.game.cost.CostAdjustment;
import forge.game.player.Player;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityMode;

/**
 * Which static abilities that change a cost {@link V2Check} can read before the cast, and which restrictions on
 * mana it can believe: those that test nothing a cast moves, chooses or pays.
 */
final class V2CostStatics {
    private V2CostStatics() {
    }

    /** A cost static whose amount is not a number in its script. */
    static boolean counts(StaticAbility st) {
        return st.hasParam("Amount") && !StringUtils.isNumeric(st.getParam("Amount"));
    }

    /** The parameters of a cost static that read nothing a cast changes before the engine reads the cost. */
    private static final Set<String> COST_PARAMS = Set.of("Mode", "Description", "Amount",
            "Type", "ValidCard", "ValidSA", "ValidSpell", "Activator", "Affected", "EffectZone", "AffectedZone",
            "Cost", "Color", "Secondary", "IgnoreGeneric", "ForEachShard", "RaiseTo", "PlayerTurn", "Phases",
            "OnlyFirstSpell", "Condition");
    /** The conditions of a cost static that a cast cannot change: whose turn it is, and day or night. Any other
     *  (delirium, metalcraft) can be met by the card's move or by a part of the cost paid first. */
    private static final Set<String> COST_CONDITIONS = Set.of("PlayerTurn", "NotPlayerTurn", "Night", "Day");
    private static final boolean PRINT = Integer.getInteger("anvil.v2.check.audit.print", 0) > 0;
    private static final Set<String> PRINTED = ConcurrentHashMap.newKeySet();
    private static final String[] COST_FILTERS = {"ValidCard", "ValidSA", "ValidSpell", "Activator", "Affected"};
    /** The words of a filter that a cast does not change, beside the names of types: who and whose, the kind of
     *  ability, colours, and where a spell was cast from (which the read holds on the card). */
    private static final Set<String> PLAIN_WORDS = Set.of("Card", "Self", "You", "Opponent",
            "Player", "Activated", "Spell", "Static", "YouCtrl", "YouOwn", "OppCtrl", "OppOwn", "Other",
            "Permanent", "Historic", "token", "Colorless", "MultiColor", "MonoColor", "White", "Blue", "Black",
            "Red", "Green", "Equip", "Loyalty", "ManaAbility", "IsCommander", "Active");
    /** Words that read what the static's own card chose as it entered: fixed while that card is in play. */
    private static final Set<String> CHOSEN_WORDS = Set.of("ChosenType", "NamedCard");

    /** The words that say who pays by nothing a cast can change. */
    private static final Set<String> PAYERS = Set.of("You", "Opponent", "Player", "EnchantedBy", "Other", "Active");

    /** Whether a cost static can never be for what `p` pays: it names who it is for, by words that stay as they are
     *  through a cast, and `p` is not one of them. */
    static boolean neverFor(StaticAbility st, Player p) {
        final String who = st.getParam("Activator");
        if (who == null) {
            return false;
        }
        for (String word : who.split("[,+.]")) {
            if (!PAYERS.contains(word.trim())) {
                return false;
            }
        }
        return !st.matchesValidParam("Activator", p);
    }

    /** Whether a static that changes spells on the stack changes only those of its controller, who is not `p`. */
    static boolean onlyOthersSpells(StaticAbility st, Player p) {
        final String affected = st.getParam("Affected");
        if (affected == null || st.getHostCard() == null || st.getHostCard().getController() == p) {
            return false;
        }
        for (String one : affected.split(",")) {
            boolean yours = false;
            for (String word : one.split("[+.]")) {
                yours |= word.trim().equals("YouCtrl");
            }
            if (!yours) {
                return false;
            }
        }
        return true;
    }

    /** The most generic mana a cost static that is not read can add to a cost or take off it, where the static changes
     *  generic mana alone: its amount, and for a reduction by a count all there is. 0 where that is not known. */
    static int most(StaticAbility st) {
        if (st.checkMode(StaticAbilityMode.SetCost)) {
            return 0;
        }
        for (String key : new String[] {"Color", "Cost", "ForEachShard", "RaiseTo"}) {
            if (st.hasParam(key)) {
                return 0;
            }
        }
        if (counts(st)) {
            return st.checkMode(StaticAbilityMode.ReduceCost) ? Integer.MAX_VALUE : 0;
        }
        return Integer.parseInt(st.getParamOrDefault("Amount", "1"));
    }

    /** Whether a cost static that is not read may leave `sa` cheaper than the engine prices it now: a raise it holds now
     *  may not apply at the cast, and a reduction of its kind of ability may apply only then. */
    static boolean mayApply(StaticAbility st, SpellAbility sa) {
        if (st.checkMode(StaticAbilityMode.RaiseCost)) {
            return CostAdjustment.staticAppliesTo(sa, st);
        }
        final String type = st.getParamOrDefault("Type", "");
        if (type.equals("Spell") || type.equals("Foretell") && sa.isSpell()) {
            return sa.isSpell() && type.equals("Spell");
        }
        boolean any = false;
        for (String one : st.getParamOrDefault("ValidSpell", "").split(",")) {
            any |= !(sa.isSpell() ? one.startsWith("Activated") : one.startsWith("Spell"));
        }
        return any && !(type.equals("Ability") && sa.isSpell());
    }

    /** Whether a word of a filter reads only what the card is: a type, a colour, an owner, a controller. */
    private static boolean plainWord(String word, Card source) {
        String w = word.trim();
        if (w.startsWith("!")) {
            w = w.substring(1);
        }
        if (w.isEmpty() || PLAIN_WORDS.contains(w) || w.startsWith("wasCast")) {
            return true;
        }
        if (CHOSEN_WORDS.contains(w)) {
            return source != null && source.isInPlay();
        }
        if (w.startsWith("non") && w.length() > 3) {
            w = w.substring(3);
        }
        return CardType.isACardType(w) || CardType.isASupertype(w) || CardType.isASubType(w);
    }

    /**
     * A cost static the listing does not read. The cast moves the card, chooses and pays before the engine reads
     * the mana cost: the card goes to the stack and leaves its zone, modes, values and targets are chosen, and the
     * parts of the cost that are not mana may be paid first. A static is therefore read only when everything it
     * tests is known not to move with any of that: its parameters are all of the plain kind (no condition, no
     * presence test, no number asked, nothing of a target), its amount is a number or a count the cast leaves
     * alone, and its filters hold only plain words. Every other is unread, whatever it would do: a rule
     * that named the hazards one at a time would miss some (Wilt in the Heat, {2} less "if a card left your
     * graveyard this turn", cast from the graveyard).
     */
    static boolean costStaticUnread(StaticAbility st) {
        return costStaticUnread(st, null, false);
    }

    /** `sa`: the option whose own card holds the static, which lets a static whose amount the cast reads from
     *  the spell itself be read where {@link #relativeRead} says so; `announced`: the cast has announced its
     *  values. */
    static boolean costStaticUnread(StaticAbility st, SpellAbility sa, boolean announced) {
        final boolean unread = costStaticUnread0(st, sa, announced);
        if (unread && PRINT && PRINTED.add(String.valueOf(st.getHostCard()).replaceAll(" \\(\\d+\\)$", ""))) {
            System.out.println("[v2-check] COSTSTATIC " + st.getHostCard() + " | " + st.getMapParams());
        }
        return unread;
    }

    private static boolean costStaticUnread0(StaticAbility st, SpellAbility sa, boolean announced) {
        final boolean relative = relativeRead(st, sa, announced);
        for (String key : st.getMapParams().keySet()) {
            if (!COST_PARAMS.contains(key) && !(relative && key.equals("Relative"))) {
                return true;
            }
        }
        // "the first spell each turn" is plain: the engine counts a spell as cast once it is paid for
        // (MagicStack.add), so the listing and the cast count alike
        if (st.hasParam("Condition") && !COST_CONDITIONS.contains(st.getParam("Condition"))) {
            return true;
        }
        if (counts(st) && !relative && !costCountedNow(st)) {
            return true;
        }
        for (String filter : COST_FILTERS) {
            final String v = st.getParam(filter);
            if (v == null) {
                continue;
            }
            for (String word : v.split("[,+.]")) {
                if (!plainWord(word, st.getHostCard())) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Whether a static of the option's own card, whose amount the engine counts from the spell itself (Relative), is
     * read all the same. Two kinds are:
     * <ul>
     * <li>a raise counted from the spell's targets, which the engine reads before the spell has any: its count is
     * then the least the cast can make it (Fireball's {1} for each target beyond the first);</li>
     * <li>once the cast has announced its values, an amount counted from those values alone (March of Otherworldly
     * Light's {2} less for each card exiled, the number of exiled cards being announced first).</li>
     * </ul>
     */
    static boolean relativeRead(StaticAbility st, SpellAbility sa, boolean announced) {
        if (sa == null || !st.hasParam("Relative") || st.getHostCard() != sa.getHostCard()) {
            return false;
        }
        final String amount = st.getParam("Amount");
        if (amount == null) {
            return false;
        }
        String expr = st.hasSVar(amount) ? st.getSVar(amount) : null;
        if (expr == null) {
            return false;
        }
        if (st.checkMode(StaticAbilityMode.RaiseCost) && expr.startsWith("TargetedObjects$Amount")) {
            for (SpellAbility node = sa; node != null; node = node.getSubAbility()) {
                if (node.usesTargeting() && node.getTargets() != null && !node.getTargets().isEmpty()) {
                    return false;       // targets an earlier cast left: the count is not the least
                }
            }
            return true;
        }
        if (!announced || !sa.hasParam("Announce")) {
            return false;
        }
        final Set<String> vars = new HashSet<>();
        for (String v : sa.getParam("Announce").split(",")) {
            vars.add(v.trim());
        }
        // follow the amount's references (SVar$Name, with an operation after a slash) to announced values
        for (int depth = 0; depth < 6 && expr != null; depth++) {
            if (!expr.startsWith("SVar$")) {
                return false;
            }
            final String name = expr.substring("SVar$".length()).split("/")[0];
            if (vars.contains(name)) {
                return true;
            }
            expr = st.hasSVar(name) ? st.getSVar(name) : null;
        }
        return false;
    }

    /** Whether a restriction on what mana may be spent on reads only plain things of the spell. One that fails
     *  in the listing is believed only then: any other may pass once the cast has chosen (a kicked spell, a
     *  mana value with X in it), and its mana is counted as if it could be spent. */
    static boolean believed(AbilityManaPart part) {
        if (part == null) {
            return true;
        }
        for (String all : new String[] {part.getManaRestrictions(), part.getExtraManaRestriction()}) {
            if (all == null || all.isEmpty()) {
                continue;
            }
            for (String r : all.split(",")) {
                if (r.equals("nonSpell") || r.equals("CumulativeUpkeep") || r.equals("CantPayGenericCosts")
                        || r.startsWith("CostContains") || r.startsWith("CantCastSpellFrom")) {
                    continue;
                }
                for (String word : r.split("[+.]")) {
                    if (!plainWord(word, part.getSourceCard())) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /** What a cost static's amount may be counted from and still be, in the listing, what the cast will count. */
    private static final String[] COST_COUNTS = {"Count$Valid ", "Count$Party", "Count$CardPower",
        "Count$CardCounters.", "Count$Devotion.", "Count$Domain", "Count$StartingPlayer", "Number$"};
    /** What an amount must not read: what the cast sets before the engine reads the cost (its targets, a chosen
     *  value, what was paid), the stack the spell will be on, and another amount this does not follow. */
    private static final String[] COST_READS = {"Target", "Chosen", "Remembered", "Stack", "Spell", "Cast", "Paid",
        "Optional", "Kick", "SVar", "Compare"};

    /** Whether a counted cost static's amount is the same in the listing as in the cast. The engine chooses a spell's
     *  targets before it reads the cost, so an amount counted from them is nothing in a listing and something in the
     *  cast (Battlefield Thaumaturge and Hinata, Dawn-Crowned take {1} off for each target). An amount the engine
     *  counts from the spell itself (Relative, AffectedX) is not read, and any other is read only where it is a count
     *  of the battlefield or of a card there. A reduction may also count a graveyard: the cast can only take the spell
     *  out of one, which makes the true reduction no larger. A raise may not, for the same reason turned round. */
    private static boolean costCountedNow(StaticAbility st) {
        final String amount = st.getParam("Amount");
        if ("Undaunted".equals(amount)) {
            return true;
        }
        if ("AffectedX".equals(amount) || st.hasParam("Relative")) {
            return false;
        }
        final String expr = st.hasSVar(amount) ? st.getSVar(amount) : null;
        if (expr == null || expr.isEmpty()) {
            return false;
        }
        for (String w : COST_READS) {
            if (expr.contains(w)) {
                return false;
            }
        }
        final boolean raise = st.checkMode(StaticAbilityMode.RaiseCost);
        if (raise && (expr.startsWith("Count$CardPower") || expr.startsWith("Count$CardCounters."))) {
            return false;       // a spell's own counters do not follow it to the stack, and the raise would fall
        }
        for (String ok : COST_COUNTS) {
            if (expr.startsWith(ok)) {
                return true;
            }
        }
        return !raise && expr.startsWith("Count$ValidGraveyard ");
    }
}
