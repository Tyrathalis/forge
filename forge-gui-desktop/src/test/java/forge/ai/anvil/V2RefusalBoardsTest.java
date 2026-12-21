package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The boards of the reviews of 12-21 where a refusal closed or excluded what the seat can pay (registry O-181), each
 * turned round on its fix: the short rule blames a cost only where what the sources made did not depend on the
 * ability picked, and the last refused set of an ask stays on the option's path.
 */
public class V2RefusalBoardsTest extends V2SeatFixture {

    private static void say(final String s) {
        System.out.println("[boards] " + s);
    }

    private static void settle(final Game game) {
        game.getAction().checkStaticAbilities();
        game.getTriggerHandler().resetActiveTriggers();
    }

    private static List<List<Integer>> combos(final int n, final int k) {
        final List<List<Integer>> out = new ArrayList<>();
        combos(n, k, 0, new ArrayList<>(), out);
        return out;
    }

    private static void combos(final int n, final int k, final int from, final List<Integer> cur,
            final List<List<Integer>> out) {
        if (cur.size() == k) {
            out.add(new ArrayList<>(cur));
            return;
        }
        for (int i = from; i < n; i++) {
            cur.add(i);
            combos(n, k, i + 1, cur, out);
            cur.remove(cur.size() - 1);
        }
    }

    /** Forsaken Monument adds {C} to a tap for {C}; under the opponent's Urborg a Wastes also taps for {B}, which the
     *  Monument adds nothing to. Mind Stone ({2}) is paid by the {C} and not by the {B}. The seat picks the {B}:
     *  the failure is that pick's and not the cost's, and the Stone is offered again and cast (checker A's A1). */
    @Test
    public void aTapTheMonumentAddsNothingToIsThePicksFailure() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Urborg, Tomb of Yawgmoth", oppOf(game));
        addCard("Forsaken Monument", p);
        ready("Wastes", p);
        final Card stone = addCardToZone("Mind Stone", p, ZoneType.Hand);
        settle(game);
        final Script script = new Script().play(stone).play(stone).play(stone);
        script.on("payManaCost", "source", a -> {
            for (int i = 0; i < a.opts.size(); i++) {
                if (a.opts.get(i).contains("Add {B}") && !a.out.contains(List.of(i))) {
                    return List.of(i);
                }
            }
            return a.firstOpen();
        });
        sit(game, p, script);
        frame(game);
        for (int i = 0; i < 4 && zone(game, stone) == ZoneType.Hand; i++) {
            round(game);
        }
        final Map<String, Integer> n = counters(game);
        say("Mind Stone in " + zone(game, stone) + "; counters " + n);
        AssertJUnit.assertEquals("the payment is not called short: " + n, 0, (int) n.getOrDefault("pay_short", 0));
        AssertJUnit.assertTrue("Mind Stone is cast by the other pick: " + script.dump() + dumpDecs(),
                zone(game, stone) != ZoneType.Hand);
    }

    /** Eldrazi Temple's {C} and its {C}{C} for colorless Eldrazi, with a Forest, under Mycosynth Lattice (which
     *  leaves the payment's source bound off): Endless One at X=3 is paid by the {C}{C}. Where the seat picks the
     *  {C}, the failure is that pick's, and X=3 is not excluded (the Opus review's N8). */
    @Test
    public void anAbilityOfTheSameLandThatMakesLessIsThePicksFailure() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Eldrazi Temple", p);
        addCard("Forest", p);
        addCard("Mycosynth Lattice", p);
        game.getAction().checkStaticAbilities();
        final Card one = addCardToZone("Endless One", p, ZoneType.Hand);
        final Script script = new Script().play(one).play(one).play(one);
        script.on("announceRequirements", null,
                a -> a.lo <= 3 && a.hi >= 3 && !a.out.contains(List.of(3)) ? List.of(3) : List.of(1));
        script.on("payManaCost", null, a -> {
            for (int i = 0; i < a.opts.size(); i++) {
                if (a.opts.get(i).contains("\"Add {C}.\"") && !a.out.contains(List.of(i))) {
                    return List.of(i);
                }
            }
            return a.firstOpen();
        });
        script.on("", null, a -> a.firstOpen());
        sit(game, p, script);
        frame(game);
        for (int i = 0; i < 4 && zone(game, one) == ZoneType.Hand; i++) {
            round(game);
        }
        final Map<String, Integer> n = counters(game);
        final String decs = dumpDecs();
        say("Endless One in " + zone(game, one) + "; counters " + n);
        AssertJUnit.assertEquals("the payment is not called short: " + n, 0, (int) n.getOrDefault("pay_short", 0));
        AssertJUnit.assertFalse("X=3 is not excluded" + decs, decs.contains("\"out\":[3]"));
        AssertJUnit.assertTrue("Endless One is cast" + script.dump() + decs, zone(game, one) != ZoneType.Hand);
    }

    /** Reverse Engineer ({3}{U}{U}, improvise) with three Sky Diamonds and three Ornithopters: a set strands the
     *  cost where it holds fewer than two Ornithopters. The script answers five stranding sets, then a set of
     *  Ornithopters. */
    @Test
    public void theFifthStrandingSetLeavesTheSpellCastable() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final List<Card> diamonds = new ArrayList<>();
        final List<Card> thopters = new ArrayList<>();
        for (int i = 0; i < 3; i++) {
            final Card d = addCard("Sky Diamond", p);
            d.setTapped(false);
            diamonds.add(d);
        }
        for (int i = 0; i < 3; i++) {
            thopters.add(ready("Ornithopter", p));
        }
        final Card re = addCardToZone("Reverse Engineer", p, ZoneType.Hand);
        final Script script = new Script().play(re).play(re).play(re).play(re);
        final int[] strands = {0};
        final List<String> setAsks = new ArrayList<>();
        script.on("chooseCardsForConvokeOrImprovise", null, a -> {
            int t0 = 0;
            final List<Integer> isThopter = new ArrayList<>();
            for (int i = 0; i < a.opts.size(); i++) {
                boolean t = false;
                for (final Card c : thopters) {
                    if (find(List.of(a.opts.get(i)), e(c)) >= 0) {
                        t = true;
                    }
                }
                isThopter.add(t ? 1 : 0);
                t0 += t ? 1 : 0;
            }
            setAsks.add("min=" + a.min + " max=" + a.max + " opts=" + a.opts.size() + " thopters=" + t0 + " out="
                    + a.out);
            for (int k = a.min; k <= a.max; k++) {
                for (final List<Integer> cmb : combos(a.opts.size(), k)) {
                    int t = 0;
                    for (final int i : cmb) {
                        t += isThopter.get(i);
                    }
                    final boolean strand = t < 2;
                    if (strands[0] < 5 ? strand && !a.out.contains(cmb) : !strand && !a.out.contains(cmb)) {
                        if (strand) {
                            strands[0]++;
                        }
                        return cmb;
                    }
                }
            }
            return null;
        });
        sit(game, p, script);
        frame(game);
        final List<String> priority = new ArrayList<>();
        for (int i = 0; i < 4 && zone(game, re) == ZoneType.Hand; i++) {
            round(game);
        }
        for (final Seen s : script.seen) {
            if (s.priority) {
                priority.add("priority opts=" + s.opts.size() + " re=" + has(s.opts, e(re)) + " -> " + s.got);
            }
        }
        final Map<String, Integer> n = counters(game);
        say("Reverse Engineer in " + zone(game, re) + "; stranding sets answered " + strands[0] + "\n  set asks "
                + setAsks + "\n  priority asks " + priority + "\n  counters " + n);
        AssertJUnit.assertEquals("Reverse Engineer is cast once the seat answers a set that pays", ZoneType.Stack,
                zone(game, re));
    }

    /** Johann's Stopgap ({3}{U}, bargain, {2} less where bargained) with two Islands and an Ornithopter: the
     *  bargained cast is payable, and the test of an optional cost off priority leaves it open (checker B's N8). */
    @Test
    public void aCostTheCardLowersItselfIsOpenOffPriority() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Island", 2, p);
        ready("Ornithopter", p);
        addCard("Grizzly Bears", oppOf(game));
        final Card stop = addCardToZone("Johann's Stopgap", p, ZoneType.Hand);
        final Script script = new Script();
        final V2Controller c = sit(game, p, script);
        frame(game);
        final SpellAbility sa = stop.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        final List<OptionalCostValue> ocv = GameActionUtil.getOptionalCostValues(sa);
        final SpellAbility bargained = GameActionUtil.addOptionalCosts(sa, ocv);
        bargained.setActivatingPlayer(p);
        final boolean stock = forge.ai.ComputerUtilMana.canPayManaCost(bargained, p, 0, false);
        final boolean stockPlain = forge.ai.ComputerUtilMana.canPayManaCost(sa, p, 0, false);
        final StringBuilder listing = new StringBuilder();
        for (final V2Opt.Built x : V2Opt.listingAll(game, p)) {
            if (x.way.base.getHostCard() == stop) {
                listing.append("\n    ").append(x.way.optional).append(" shut=").append(x.shut);
            }
        }
        final List<OptionalCostValue> chosen = c.chooseOptionalCosts(sa, ocv);
        final Map<String, Integer> n = counters(game);
        say("Stopgap optional costs " + ocv + "; the heuristic pays bargained: " + stock + ", unbargained: "
                + stockPlain + "; the priority listing's Stopgap options:" + listing + "\n  chooseOptionalCosts asks "
                + script.dump() + " -> " + chosen + "\n  counters " + n);
        AssertJUnit.assertNull("the bargained cast is closed at an effect's cast: " + n,
                n.get("optional_cost_closed"));
    }

}
