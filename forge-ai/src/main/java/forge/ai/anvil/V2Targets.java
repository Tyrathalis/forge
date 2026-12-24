package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardUtil;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetChoices;
import forge.game.spellability.TargetRestrictions;
import forge.game.staticability.StaticAbilityMustTarget;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.util.Aggregates;

/**
 * The model's seat chooses targets as a person does (v2 interface, version 5, point 18): each targeting node of an
 * ability is one set ask over what the engine lets a person choose, and the set is then given to the engine one
 * target at a time under the tests a person's choices pass. A set those tests refuse is closed by a `redo` and
 * asked again; a node that divides an amount is then one number ask for each target but the last. Targets chosen
 * at random are the engine's own procedure.
 *
 * This is the screenless twin of forge-gui's {@code TargetSelection}, {@code InputSelectTargets} and the three
 * target callbacks of {@code PlayerControllerHuman}. It has no cancel: where a person could cancel a choice that
 * is not mandatory, the seat has chosen the action already, and the least set is the least the engine takes.
 */
final class V2Targets {
    static final String CB = "chooseTargetsFor(SpellAbility)";
    static final String NEW = "chooseNewTargetsFor(SpellAbility,Predicate,boolean)";

    private V2Targets() {
    }

    /** {@code PlayerControllerHuman.chooseTargetsForStep}. */
    static boolean choose(V2Controller seat, V2Asks asks, SpellAbility sa, BooleanSupplier stock) {
        boolean canFilterMustTarget = true;
        for (SpellAbility up = sa.getParent(); up != null; up = up.getParent()) {
            canFilterMustTarget &= !up.usesTargeting();
        }
        for (SpellAbility down = sa.getSubAbility(); down != null; down = down.getSubAbility()) {
            canFilterMustTarget &= !down.usesTargeting();
        }
        try {
            final V2Asks.Call[] made = new V2Asks.Call[1];
            if (!select(seat, asks, CB, sa, null, null, null, canFilterMustTarget, made)) {
                return false;
            }
            return divide(seat, asks, sa, made[0]);
        } catch (V2Asks.StepFault e) {
            sa.resetTargets();
            return V2Pay.fault(asks, CB, e, () -> stock.getAsBoolean());
        }
    }

    /** {@code PlayerControllerHuman.chooseNewTargetsFor}. */
    static TargetChoices chooseNew(V2Controller seat, V2Asks asks, SpellAbility ability, Predicate<GameObject> filter,
            boolean optional, Supplier<TargetChoices> stock) {
        final SpellAbility sa = ability.isWrapper() ? ((WrappedAbility) ability).getWrappedAbility() : ability;
        if (!sa.usesTargeting()) {
            return null;
        }
        final TargetChoices old = sa.getTargets();
        final long before = V2Frame.lastAsk(seat.getGame());
        try {
            final V2Asks.Call[] made = new V2Asks.Call[1];
            if (optional) {
                // a person may leave the targets as they are by cancelling: the seat is asked first
                try (V2Asks.Call call = asks.call(NEW)) {
                    V2Ask a = asks.about(V2Ask.yesNo(NEW), sa);
                    a.step = "change";
                    if (asks.step(a).get(0) == 0) {
                        return null;
                    }
                    made[0] = call;
                }
            }
            sa.clearTargets();
            final List<Integer> values = sa.isDividedAsYouChoose() ? new ArrayList<>(old.getDividedValues()) : null;
            if (select(seat, asks, NEW, sa, old.size(), values, filter, false, made)) {
                return sa.getTargets();
            }
            sa.setTargets(old);
            // the new targets did not stand, and the old ones are kept: the yes and the asks after it are marked
            // (point 10; Astra's review of the build, 5b)
            seat.dropIfRefused(false, before + 1, "retarget_refused");
            return null;
        } catch (V2Asks.StepFault e) {
            sa.setTargets(old);
            return V2Pay.fault(asks, NEW, e, stock);
        }
    }

    /** What a person may still choose for a node, and the tests of {@code InputSelectTargets} on one choice. */
    private static final class Node {
        final List<Object> options = new ArrayList<>();
        final List<String> json = new ArrayList<>();
        boolean stackOnly;
    }

    private static boolean isMandatory(SpellAbility sa) {
        return sa.isTrigger() || sa.getTargetRestrictions().getMandatory();
    }

    /** {@code TargetSelection.chooseTargets}, with the whole node as one ask. */
    private static boolean select(V2Controller seat, V2Asks asks, String cb, SpellAbility sa, Integer numTargets,
            Collection<Integer> divisionValues, Predicate<GameObject> filter, boolean canFilterMustTarget,
            V2Asks.Call[] made) {
        final Game g = seat.getGame();
        final Player me = seat.getPlayer();
        final TargetRestrictions tgt = sa.getTargetRestrictions();
        final int minTargets = numTargets != null ? numTargets : sa.getMinTargets();
        final int maxTargets = numTargets != null ? numTargets : sa.getMaxTargets();
        final int numTargeted = sa.getTargets().size();
        final boolean hasEnoughTargets = minTargets == 0 || numTargeted >= minTargets;
        final boolean hasAllTargets = numTargeted == maxTargets && maxTargets > 0;
        if (maxTargets == 0 && minTargets == 0) {
            return true;
        }
        if (hasAllTargets || sa.isDividedAsYouChoose() && divisionValues == null && sa.getStillToDivide() == 0) {
            return true;
        }
        final List<ZoneType> zones = tgt.getZone();
        final Node node = new Node();
        boolean mustTargetFiltered = false;
        // a Flagbearer that can be targeted is not among the targets yet: the engine takes no choice without one
        boolean flag = false;
        if (zones.size() == 1 && zones.get(0) == ZoneType.Stack) {
            node.stackOnly = true;
            final int n = g.getStack().size();
            int i = 0;
            for (final SpellAbilityStackInstance si : g.getStack()) {
                final SpellAbility onStack = si.getSpellAbility();
                final int at = n - 1 - i++;
                if (sa.canTargetSpellAbility(onStack) && !sa.getTargets().contains(onStack)) {
                    final Card host = onStack.getHostCard();
                    node.options.add(onStack);
                    node.json.add("{\"id\":{\"e\":" + (host == null ? -1 : host.getId()) + ",\"ns\":\"stack\",\"at\":"
                            + at + "},\"lbl\":" + Obs.q(V2Opt.trunc(String.valueOf(onStack))) + "}");
                }
            }
        } else {
            final List<GameEntity> candidates = tgt.getAllCandidates(sa);
            boolean hasEnoughCandidates = candidates.size() >= minTargets - numTargeted;
            if (tgt.isDifferentControllers() || tgt.isForEachPlayer()) {
                final PlayerCollection controllers = new PlayerCollection();
                for (GameEntity c : candidates) {
                    if (c instanceof Card) {
                        controllers.add(((Card) c).getController());
                    }
                }
                hasEnoughCandidates &= controllers.size() >= minTargets - numTargeted;
            }
            if (!hasEnoughCandidates && !hasEnoughTargets) {
                return false;
            }
            if (isMandatory(sa) && candidates.isEmpty() && hasEnoughTargets) {
                return true;
            }
            if (tgt.isRandomTarget() && numTargets == null) {
                final List<GameEntity> choices = new ArrayList<>();
                final int top = Math.min(candidates.size(), maxTargets);
                final int bot = minTargets > 0 ? minTargets : 1;
                final int num = tgt.isRandomNumTargets() ? Aggregates.randomInt(bot, top) : minTargets;
                for (int i = 0; i < num; i++) {
                    final GameEntity choice = Aggregates.random(candidates);
                    if (choice != null) {
                        choices.add(choice);
                        candidates.remove(choice);
                    }
                }
                return sa.getTargets().addAll(choices);
            }
            List<Card> validTargets = CardUtil.getValidCardsToTarget(sa);
            if (canFilterMustTarget) {
                flag = !StaticAbilityMustTarget.meetsMustTargetRestriction(sa);
                mustTargetFiltered = StaticAbilityMustTarget.filterMustTargetCards(me, validTargets, sa) || flag;
            }
            final boolean aura = sa.isSpell() && sa.getHostCard().isAura();
            final List<Card> cards = new ArrayList<>();
            for (Card c : validTargets) {
                if ((filter == null || filter.test(c)) && !sa.getTargets().contains(c) && c.canBeTargetedBy(sa)
                        && !(aura && c.cantBeAttachedMsg(sa.getHostCard(), sa) != null)) {
                    cards.add(c);
                }
            }
            cards.sort((x, y) -> Integer.compare(x.getId(), y.getId()));
            if (!mustTargetFiltered) {
                for (final Player p : g.getPlayers()) {
                    if (sa.getTargets().contains(p) || p.hasLost() || !sa.canTarget(p)
                            || (aura && !p.canBeAttached(sa.getHostCard(), sa)) || (filter != null && !filter.test(p))) {
                        continue;
                    }
                    node.options.add(p);
                    node.json.add(asks.entity(p));
                }
            }
            for (Card c : cards) {
                final String e = asks.entity(c);
                if (e != null) {
                    node.options.add(c);
                    node.json.add(e);
                }
            }
            if (node.options.isEmpty() && mustTargetFiltered) {
                return false;
            }
        }
        int hi = Math.min(maxTargets - numTargeted, node.options.size());
        if (sa.isDividedAsYouChoose() && divisionValues == null) {
            hi = Math.min(hi, sa.getStillToDivide() - numTargeted);       // each target takes one at the least
        }
        if (divisionValues != null) {
            hi = Math.min(hi, divisionValues.size());
        }
        int lo = Math.max(0, minTargets - numTargeted);
        // Several targets of which one must be a Flagbearer are two steps of one invocation: one of the Flagbearers,
        // then the rest among everything (interface version 7, point 15), as a person's input asks again once the
        // Flagbearer is picked ({@code InputSelectTargets.addTarget}).
        final boolean more = flag && hi > 0 && maxTargets - numTargeted > 1;
        if (flag) {
            lo = 1;
            hi = Math.min(hi, 1);
        }
        if (hi < lo) {
            return false;
        }
        if (hi <= 0) {
            return sa.isMinTargetChosen() || minTargets == 0;
        }
        // tests that read the targets chosen before: the engine then judges the set whole
        final boolean whole = (hi > 1 || numTargeted > 0) && (tgt.isWithoutSameCreatureType()
                || tgt.isWithSameCreatureType()
                || tgt.isWithSameCardType() || sa.hasParam("MaxTotalTargetCMC") || sa.hasParam("MaxTotalTargetPower")
                || tgt.isSameController() || tgt.isDifferentControllers() || tgt.isForEachPlayer()
                || tgt.isEqualToughness() || tgt.isDifferentCMC() || tgt.isDifferentNames());
        String why = "reask_exhausted";
        try (V2Asks.Scope sc = asks.excl()) {
        for (int tries = 0; tries <= V2Asks.REASKS; tries++) {
            sc.ex.begin();
            // the first asks join the invocation a step before opened (a yes to changing the targets); the
            // invocation that stands is handed back, for the division that follows
            try (V2Asks.Call call = tries == 0 && made[0] != null ? asks.reopen(made[0], cb) : asks.call(cb, tries)) {
                final V2Ask a = asks.about(V2Ask.set(cb, lo, hi), sa);
                a.step = "target";
                a.whole = whole;
                a.objs = node.options;
                a.opts.addAll(node.json);
                final List<Integer> picks;
                try {
                    picks = asks.step(a);
                } catch (V2Asks.StepFault e) {
                    asks.redo(call, "fault:" + (e.why == null ? "record" : e.why));
                    throw e;
                }
                final List<Object> added = new ArrayList<>();
                // the targets chosen by a step before this one count in the tests that read them
                final List<Object> held = new ArrayList<>();
                sa.getTargets().getTargetEntities().forEach(held::add);
                String refused = null;
                Card last = numTargeted == 0 ? null : lastCard(held);
                List<Integer> order = picks;
                if (sa.hasParam("MaxTotalTargetPower") || sa.hasParam("MaxTotalTargetCMC")) {
                    // The engine checks a total as each target is added, so a set whose total holds is refused
                    // in an order that passes the limit on the way (a negative power last). A set is a set: it is
                    // added smallest first, where no running total passes the larger of the first and the whole
                    // (O-181; Astra's review of the build, 3b).
                    order = new ArrayList<>(picks);
                    order.sort(java.util.Comparator.comparingInt(
                            (Integer i) -> node.options.get(i) instanceof Card ? sa.hasParam("MaxTotalTargetPower")
                                    ? ((Card) node.options.get(i)).getNetPower()
                                    : ((Card) node.options.get(i)).getCMC() : 0));
                }
                for (int at : order) {
                    final Object o = node.options.get(at);
                    refused = node.stackOnly ? null : refuse(sa, tgt, held, o, last);
                    if (refused == null && !(o instanceof SpellAbility ? sa.getTargets().add((SpellAbility) o)
                            : sa.getTargets().add((GameEntity) o))) {
                        refused = "not_added";
                    }
                    if (refused != null) {
                        break;
                    }
                    added.add(o);
                    held.add(o);
                    if (o instanceof Card) {
                        last = (Card) o;
                    }
                }
                if (refused == null) {
                    if (divisionValues != null) {
                        final boolean divided;
                        try {
                            divided = pickDivision(asks, cb, sa, added, divisionValues);
                        } catch (V2Asks.StepFault e) {
                            asks.redo(call, "fault:" + (e.why == null ? "record" : e.why));
                            throw e;
                        }
                        if (!divided) {
                            return false;
                        }
                    }
                    made[0] = call;
                    if (!more) {
                        return true;
                    }
                    break;
                }
                for (Object o : added) {
                    sa.getTargets().remove((GameObject) o);
                }
                asks.count("whole_refused:" + cb);
                asks.count("target_refused:" + refused + (whole ? "" : ":unflagged"));
                // the refused set is excluded from the asks that follow (interface version 6, point 1)
                final boolean spent = asks.refusedIn(sc, cb);
                if (spent) {
                    why = "exhausted";
                }
                // the last refusal is the fault the heuristic then aims for
                asks.redo(call, tries < V2Asks.REASKS && !spent ? "refused" : "fault:" + why);
                if (spent) {
                    break;
                }
            }
        }
        }
        if (sa.getTargets().size() > numTargeted) {
            return select(seat, asks, cb, sa, numTargets, divisionValues, filter, canFilterMustTarget, made);
        }
        final V2Asks.StepFault exhausted = new V2Asks.StepFault();
        exhausted.why = why;
        throw exhausted;
    }

    private static Card lastCard(List<Object> chosen) {
        for (int i = chosen.size() - 1; i >= 0; i--) {
            if (chosen.get(i) instanceof Card) {
                return (Card) chosen.get(i);
            }
        }
        return null;
    }

    /** The tests of {@code InputSelectTargets.onCardSelected} and {@code onPlayerSelected} that read the targets
     *  chosen before this one. Null: the choice stands. */
    private static String refuse(SpellAbility sa, TargetRestrictions tgt, List<Object> chosen, Object o, Card last) {
        if (o instanceof Player) {
            return sa.canTarget((Player) o) ? null : "cannot_target";
        }
        final Card card = (Card) o;
        if (!card.canBeTargetedBy(sa)) {
            return "cannot_target";
        }
        if (tgt.isWithoutSameCreatureType() && last != null && card.sharesCreatureTypeWith(last)) {
            return "shares_creature_type";
        }
        if (tgt.isWithSameCreatureType() && last != null && !card.sharesCreatureTypeWith(last)) {
            return "no_shared_creature_type";
        }
        if (tgt.isWithSameCardType() && last != null && !card.sharesCardTypeWith(last)) {
            return "no_shared_card_type";
        }
        if (sa.hasParam("MaxTotalTargetCMC")) {
            final int max = tgt.getMaxTotalCMC(sa.getHostCard(), sa);
            if (max > 0 && Aggregates.sum(sa.getTargets().getTargetCards(), Card::getCMC) + card.getCMC() > max) {
                return "mana_value_limit";
            }
        }
        if (sa.hasParam("MaxTotalTargetPower")) {
            final int max = tgt.getMaxTotalPower(sa.getHostCard(), sa);
            if (max > 0
                    && Aggregates.sum(sa.getTargets().getTargetCards(), Card::getNetPower) + card.getNetPower() > max) {
                return "power_limit";
            }
        }
        final List<Player> controllers = new ArrayList<>();
        final List<Integer> toughness = new ArrayList<>();
        final List<Integer> cmcs = new ArrayList<>();
        for (Object c : chosen) {
            if (c instanceof Card) {
                controllers.add(((Card) c).getController());
                toughness.add(((Card) c).getNetToughness());
                cmcs.add(((Card) c).getCMC());
                if (tgt.isDifferentNames() && ((Card) c).sharesNameWith(card)) {
                    return "same_name";
                }
            }
        }
        if (tgt.isSameController() && !controllers.isEmpty() && !controllers.contains(card.getController())) {
            return "other_controller";
        }
        if ((tgt.isDifferentControllers() || tgt.isForEachPlayer()) && controllers.contains(card.getController())) {
            return "same_controller";
        }
        if (tgt.isEqualToughness() && !toughness.isEmpty() && !toughness.contains(card.getNetToughness())) {
            return "unequal_toughness";
        }
        if (tgt.isDifferentCMC() && cmcs.contains(card.getCMC())) {
            return "same_mana_value";
        }
        return null;
    }

    private static String ref(V2Asks asks, Object o) {
        return o instanceof Player ? "{\"pi\":" + asks.seat((Player) o) + "}"
                : o instanceof Card ? "{\"e\":" + ((Card) o).getId() + "}" : null;
    }

    /** New targets of a divided ability take the amounts the old ones had: one of what is left for each
     *  ({@code InputSelectTargets.onDividedAsYouChoose}). */
    private static boolean pickDivision(V2Asks asks, String cb, SpellAbility sa, List<Object> targets,
            Collection<Integer> values) {
        final List<Integer> left = new ArrayList<>(values);
        for (Object t : targets) {
            if (left.isEmpty()) {
                return false;
            }
            final List<Integer> distinct = new ArrayList<>(new java.util.TreeSet<>(left));
            final V2Ask a = asks.about(new V2Ask(cb, "one"), sa);
            a.step = "divide";
            a.subj = ref(asks, t);
            for (int v : distinct) {
                a.opts.add(V2Opt.num(v));
            }
            final Integer v = distinct.get(asks.step(a).get(0));
            left.remove(v);
            sa.addDividedAllocation((GameObject) t, v);
        }
        return true;
    }

    /** The amount an ability divides among its targets as its player chooses: the second half of
     *  {@code PlayerControllerHuman.chooseTargetsForStep}. Each target takes one at the least. */
    private static boolean divide(V2Controller seat, V2Asks asks, SpellAbility sa, V2Asks.Call node) {
        final List<GameEntity> targets = new ArrayList<>();
        for (GameEntity e : sa.getTargets().getTargetEntities()) {
            targets.add(e);
        }
        final int size = targets.size();
        int amount = sa.getStillToDivide();
        if (size == 0 || amount <= 0) {
            return true;
        }
        if (sa.hasParam("DividedUpTo")) {
            amount = seat.chooseNumber(sa, "How many?", size, amount);
        }
        if (size == 1) {
            sa.addDividedAllocation(targets.get(0), amount);
        } else if (size == amount) {
            for (GameEntity e : targets) {
                sa.addDividedAllocation(e, 1);
            }
        } else if (amount == 0) {
            for (GameEntity e : targets) {
                sa.addDividedAllocation(e, 0);
            }
        } else if (size > amount) {
            return false;
        } else {
            int left = amount;
            try (V2Asks.Call call = asks.reopen(node, CB)) {
                for (int i = 0; i < size; i++) {
                    final int after = size - 1 - i;         // the targets still to be given their one
                    int n = left - after;
                    if (after > 0) {
                        final V2Ask a = asks.about(V2Ask.number(CB, 1, left - after), sa);
                        a.step = "divide";
                        a.objs = List.of(targets.get(i));
                        a.subj = ref(asks, targets.get(i));
                        try {
                            n = asks.stepNumber(a);
                        } catch (V2Asks.StepFault e) {
                            // the targets answered in this invocation do not stand: the heuristic aims and divides
                            asks.redo(call, "fault:" + (e.why == null ? "record" : e.why));
                            throw e;
                        }
                    }
                    sa.addDividedAllocation(targets.get(i), n);
                    left -= n;
                }
            }
            if (sa.getStillToDivide() > 0) {
                return false;
            }
        }
        return true;
    }
}
