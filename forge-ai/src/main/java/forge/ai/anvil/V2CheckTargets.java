package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.apache.commons.lang3.StringUtils;

import forge.game.Game;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.player.Player;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetRestrictions;

/**
 * The target test of the option listing ({@link V2Check} says what it closes and what it leaves open): whether an
 * option's required targets and modes can be chosen.
 */
final class V2CheckTargets {
    private V2CheckTargets() {
    }

    /**
     * Why `sa` cannot be given its required targets, or null. An ability that needs more targets than it has
     * candidates cannot be cast (the engine's count: TargetRestrictions.getNumCandidates). A modal ability is
     * closed when fewer of its modes can be chosen than it must choose, by the engine's own rule for a mode
     * (CharmEffect.makePossibleOptions, read here without its writes). Targets left on an ability by an earlier
     * cast would narrow the count, so an ability that holds any is left open and counted.
     */
    static String targets(Game g, Player p, SpellAbility sa) {
        return V2Check.asCast(sa, () -> targets0(g, p, sa));
    }

    private static String targets0(Game g, Player p, SpellAbility sa) {
        try {
            if (sa.isLandAbility()) {
                return null;
            }
            final String recast = V2Check.recast(sa, sa.getHostCard(), p);
            if (recast != null) {
                V2Frame.count(g, "tgt_open:" + recast);
                return null;
            }
            // what a cast sets before or while it targets, and a count taken now would not hold: a value it
            // announces, and the targets an earlier cast left anywhere on the chain (a node reads the others')
            // an X in the cost changes the count only where a node reads it (Logic Knot's target does not)
            final Cost cost = sa.getPayCosts();
            final boolean x = cost != null && cost.hasXInAnyCostPart();
            if (sa.getApi() == ApiType.Charm) {
                // a mode's candidates may turn on the value too (Confront the Past returns a planeswalker of mana value
                // X or less, none at the X the listing holds; O-197): its modes are not counted
                if ((x || sa.hasParam("Announce") || sa.hasParam("AnnounceType")) && readsX(sa)) {
                    V2Frame.count(g, "tgt_open:x");
                    return null;
                }
                return charm(g, sa);
            }
            if (sa.hasParam("Announce") || sa.hasParam("AnnounceType") || (x && readsX(sa))) {
                V2Frame.count(g, "tgt_open:x");
                return null;
            }
            for (SpellAbility node = sa; node != null; node = node.getSubAbility()) {
                if (node.usesTargeting() && node.getTargets() != null && !node.getTargets().isEmpty()) {
                    V2Frame.count(g, "tgt_open:stale");
                    return null;
                }
            }
            for (SpellAbility node = sa; node != null; node = node.getSubAbility()) {
                String why = node(g, node);
                if (why != null) {
                    return why;
                }
            }
        } catch (RuntimeException e) {
            V2Frame.count(g, "tgt_open:error:" + e.getClass().getSimpleName());
        }
        return null;
    }

    /** An X named as a value in a parameter: the variable alone, or after a comparison (`cmcLEX`). */
    private static final Pattern X_VALUE =
            Pattern.compile("(?<![A-Za-z])X(?![A-Za-z])|(LE|GE|EQ|LT|GT|NE)X(?![A-Za-z])");

    /** Whether any targeting node of the chain names X among the parameters that say what it may target and how
     *  many (ValidTgts, Target*, Tgt*), so that its candidates or its count turn on the announced value. A node
     *  that names none is counted as it stands whatever X is (Logic Knot's X is its `UnlessCost`). */
    private static boolean readsX(SpellAbility sa) {
        final Set<String> announced = new HashSet<>();
        for (String key : new String[] {"Announce", "AnnounceType"}) {
            if (sa.hasParam(key)) {
                for (String v : sa.getParam(key).split(",")) {
                    announced.add(v.trim());
                }
            }
        }
        final List<SpellAbility> nodes = new ArrayList<>();
        for (SpellAbility node = sa; node != null; node = node.getSubAbility()) {
            nodes.add(node);
        }
        // a charm's modes and what each leads to (O-197)
        for (AbilitySub ch : sa.getAdditionalAbilityList("Choices")) {
            for (SpellAbility node = ch; node != null; node = node.getSubAbility()) {
                nodes.add(node);
            }
        }
        for (SpellAbility node : nodes) {
            if (!node.usesTargeting()) {
                continue;
            }
            for (Map.Entry<String, String> e : node.getMapParams().entrySet()) {
                final String k = e.getKey();
                final boolean aims = k.equals("ValidTgts") || k.startsWith("Target") || k.startsWith("Tgt");
                if (aims && e.getValue() != null && namesX(node, e.getValue(), announced, 0)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final Pattern COMPARED = Pattern.compile("(LE|GE|EQ|LT|GT|NE)([A-Za-z0-9_]+)$");

    /** Whether a parameter's value names X, an announced value, or a variable of the script that reads either
     *  (Erebos's Intervention's `XX`, Count$xPaid twice over): what it names cannot be read before the cast sets
     *  it. A variable is followed six deep. */
    private static boolean namesX(SpellAbility node, String value, Set<String> announced, int depth) {
        if (X_VALUE.matcher(value).find() || value.contains("xPaid")) {
            return true;
        }
        if (depth > 6) {
            return true;
        }
        for (String w : value.split("[^A-Za-z0-9_]+")) {
            if (w.isEmpty()) {
                continue;
            }
            final Matcher m = COMPARED.matcher(w);
            for (String name : m.find() ? new String[] {w, m.group(2)} : new String[] {w}) {
                if (announced.contains(name)) {
                    return true;
                }
                if (node.hasSVar(name) && namesX(node, node.getSVar(name), announced, depth + 1)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final String[] DEPENDS = {"TargetsWithDefinedController", "TargetsWithSharedCardType",
        "TargetsWithControllerProperty", "TargetsWithRelatedProperty", "TargetingPlayerControls",
        "MaxTotalTargetCMC", "MaxTotalTargetPower"};

    private static String node(Game g, SpellAbility node) {
        if (!node.usesTargeting()) {
            return null;
        }
        if (node.hasParam("TargetingPlayer")) {
            V2Frame.count(g, "tgt_open:chooser");
            return null;
        }
        // a count that reads what another node targets, or a number the cast has yet to set, is not taken
        for (String param : DEPENDS) {
            if (node.hasParam(param)) {
                V2Frame.count(g, "tgt_open:depends");
                return null;
            }
        }
        if (related(node)) {
            V2Frame.count(g, "tgt_open:depends");
            return null;
        }
        if (node.hasParam("TargetMin") && !StringUtils.isNumeric(node.getParam("TargetMin"))) {
            V2Frame.count(g, "tgt_open:computed");
            return null;
        }
        final TargetRestrictions tr = node.getTargetRestrictions();
        final int min = node.getMinTargets();
        if (min <= 0) {
            return null;
        }
        return tr.getNumCandidates(node) < min ? "targets" : null;
    }

    /** Whether a node's candidates are named by what another node of the cast targets (a creature "that player
     *  controls"): before the cast aims the other node the count reads none, and would close a legal cast. */
    private static boolean related(SpellAbility node) {
        final TargetRestrictions tr = node.getTargetRestrictions();
        if (tr == null || tr.getValidTgts() == null) {
            return false;
        }
        for (final String valid : tr.getValidTgts()) {
            if (valid != null && valid.contains("Target")) {
                return true;
            }
        }
        return false;
    }

    private static String charm(Game g, SpellAbility sa) {
        if (sa.isCopied() || sa.isEntwine() || sa.hasParam("CanRepeatModes")) {
            return null;
        }
        final Card source = sa.getHostCard();
        if (source.getZone() == null) {
            return null;
        }
        if (sa.hasParam("ChoiceRestriction")) {
            V2Frame.count(g, "tgt_open:charm_restriction");
            return null;
        }
        // a number of modes the cast has yet to set (an X) is not read
        if (!StringUtils.isNumeric(sa.getParamOrDefault("CharmNum", "1"))
                || !StringUtils.isNumeric(sa.getParamOrDefault("MinCharmNum", "1"))) {
            V2Frame.count(g, "tgt_open:computed");
            return null;
        }
        int can = 0;
        for (AbilitySub ch : sa.getAdditionalAbilityList("Choices")) {
            if (ch.getTargets() != null && !ch.getTargets().isEmpty()) {
                V2Frame.count(g, "tgt_open:stale");
                return null;
            }
            if (!(ch.usesTargeting() && ch.getMinTargets() > 0 && ch.getTargetRestrictions().getNumCandidates(ch) == 0)) {
                can++;
            } else {
                if (related(ch)) {
                    V2Frame.count(g, "tgt_open:depends");
                    return null;
                }
                for (String param : DEPENDS) {
                    if (ch.hasParam(param)) {
                        V2Frame.count(g, "tgt_open:depends");
                        return null;
                    }
                }
            }
        }
        final int num = AbilityUtils.calculateAmount(source, sa.getParamOrDefault("CharmNum", "1"), sa);
        final int min = sa.hasParam("MinCharmNum")
                ? AbilityUtils.calculateAmount(source, sa.getParam("MinCharmNum"), sa) : num;
        return min > can ? "modes" : null;
    }
}
