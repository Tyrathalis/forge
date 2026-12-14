package forge.ai.anvil;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

import org.testng.Assert;
import org.testng.annotations.Test;

import forge.ai.simulation.GameCopier;
import forge.ai.simulation.SimulationTest;
import forge.game.Game;
import forge.game.ability.AbilityFactory;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The lookahead search's option identity (SearchDirective.OptionId): the
 * option a searched window indexed is the option forced on each copy and on
 * the mainline, where the label alone does not tell options apart. The board
 * holds five lands in hand (each prints "Play land"; two are the same card)
 * and two Merfolk Looters in play (one label, two hosts).
 */
public class SearchOptionIdentityTest extends SimulationTest {
    private static final String PLAY_LAND = "Play land";

    /** Answers the natural ask with `natural` (0 = pass) and a forbid-decline
     *  ask with its one option; counts both. */
    private static class PlanBridge implements AnvilBridge {
        int natural = 0;
        int naturalAsks = 0;
        int forcedAsks = 0;

        @Override
        public int selectOne(String tag, List<String> optionLabels) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int[] selectK(String tag, int n, int k) {
            throw new UnsupportedOperationException();
        }

        @Override
        public boolean bool(String tag) {
            throw new UnsupportedOperationException();
        }

        @Override
        public int intInRange(String tag, int min, int max) {
            throw new UnsupportedOperationException();
        }

        @Override
        public CastPlanAnswer priorityCastPlan(String tag, List<String> optionLabels, String observation,
                int attempt, boolean forbidDecline) {
            if (forbidDecline) {
                forcedAsks++;
                Assert.assertEquals(optionLabels.size(), 2, "a forced ask offers pass and one option");
                return new CastPlanAnswer(1, false, List.of(), false, 0);
            }
            naturalAsks++;
            return new CastPlanAnswer(natural, false, List.of(), false, 0);
        }
    }

    private static final class Board {
        Game game;
        Player p;
        List<Card> lands = new ArrayList<>();
        List<Card> looters = new ArrayList<>();
        List<SpellAbility> options;
        SearchDirective.OptionId[] ids;

        /** The scan index of the option hosted by `host`. */
        int optionOf(Card host) {
            for (int i = 0; i < ids.length; i++) {
                if (ids[i].host == host.getId()) {
                    return i;
                }
            }
            throw new AssertionError("no option on " + host);
        }
    }

    private Board board() {
        Board b = new Board();
        b.game = initAndCreateGame();
        b.p = b.game.getPlayers().get(1);
        Player opp = b.game.getPlayers().get(0);
        for (String land : new String[] { "Forest", "Island", "Mountain", "Plains", "Forest" }) {
            b.lands.add(addCardToZone(land, b.p, ZoneType.Hand));
        }
        for (int i = 0; i < 2; i++) {
            Card looter = addCard("Merfolk Looter", b.p); // {T}: Draw a card, then discard a card.
            looter.setSickness(false);
            b.looters.add(looter);
        }
        for (int i = 0; i < 6; i++) {
            addCardToZone("Runeclaw Bear", b.p, ZoneType.Library);
            addCardToZone(i % 2 == 0 ? "Swamp" : "Runeclaw Bear", opp, ZoneType.Library);
        }
        addCardToZone("Swamp", opp, ZoneType.Hand);
        b.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, b.p);
        b.game.getAction().checkStateEffects(true);
        b.options = AnvilOptions.priorityOptions(b.game, b.p);
        b.ids = SearchDirective.OptionId.of(b.options);
        return b;
    }

    private static PlayerControllerAnvil bridgeSeat(Player p, AnvilBridge bridge) {
        PlayerControllerAnvil c = new PlayerControllerAnvil(p.getGame(), p, p.getLobbyPlayer(), bridge,
                Set.of(PlayerControllerAnvil.TAG_PRIORITY));
        p.dangerouslySetController(c);
        return c;
    }

    /** A copy determinized as the search's copies are (AnvilRun.determinize):
     *  every library reshuffled, the other seat's hand resampled. */
    private static Game determinizedCopy(Game game, String actingName, long seed) {
        Game copy = new GameCopier(game).makeCopy();
        Random rng = new Random(seed);
        for (Player p : copy.getPlayers()) {
            List<Card> lib = new ArrayList<>();
            for (Card c : p.getZone(ZoneType.Library)) {
                lib.add(c);
            }
            if (!p.getName().equals(actingName)) {
                List<Card> hand = new ArrayList<>();
                for (Card c : p.getZone(ZoneType.Hand)) {
                    hand.add(c);
                }
                int n = hand.size();
                List<Card> pool = new ArrayList<>(hand);
                pool.addAll(lib);
                Collections.shuffle(pool, rng);
                p.getZone(ZoneType.Hand).setCards(new ArrayList<>(pool.subList(0, n)));
                lib = new ArrayList<>(pool.subList(n, pool.size()));
            }
            Collections.shuffle(lib, rng);
            p.getZone(ZoneType.Library).setCards(lib);
        }
        return copy;
    }

    private static Player seat(Game copy, Player p) {
        for (Player cp : copy.getPlayers()) {
            if (cp.getName().equals(p.getName())) {
                return cp;
            }
        }
        throw new AssertionError("no seat " + p.getName());
    }

    /** A record whose candidates are the scan's options (index 0 = pass),
     *  every one valued 0.40 but `best` (a candidate index, or -1) at 0.90. */
    private static SearchDirective.Pending pending(Board b, int best, StringBuilder row,
            SearchDirective.OptionId[] ids) {
        int n = b.ids.length + 1;
        String[] cands = new String[n];
        double[] v = new double[n];
        Arrays.fill(v, 0.40);
        for (int i = 1; i < n; i++) {
            cands[i] = ids[i].label;
        }
        if (best >= 0) {
            v[best] = 0.90;
        }
        return new SearchDirective.Pending("{\"ev\":\"search\"", row::append, cands, v, 0.05, 0.0, 1L,
                null, null, 0, 0.0, 0.0, Double.NaN, ids, b.ids);
    }

    /** A record built by hand: ids[0] = null (pass), no scan. */
    private static SearchDirective.Pending handmade(StringBuilder row, double[] v, SearchDirective.OptionId... ids) {
        String[] cands = new String[ids.length];
        for (int i = 0; i < ids.length; i++) {
            cands[i] = ids[i] == null ? null : ids[i].label;
        }
        return new SearchDirective.Pending("{\"ev\":\"search\"", row::append, cands, v, 0.05, 0.0, 1L,
                null, null, 0, 0.0, 0.0, Double.NaN, ids, null);
    }

    /** An activated ability on `host` that prints "Do the thing." whatever
     *  its effect is: two effects give two options with one host and one
     *  label and two ability keys; one effect twice gives twins with one key. */
    private static SpellAbility variant(Card host, String effect) {
        SpellAbility sa = AbilityFactory.getAbility(
                "AB$ " + effect + " | Cost$ 0 | SpellDescription$ Do the thing.", host);
        sa.setActivatingPlayer(host.getController());
        return sa;
    }

    private static final String DRAW = "Draw | NumCards$ 1";
    private static final String GAIN = "GainLife | LifeAmount$ 1";
    private static final String LOSE = "LoseLife | LifeAmount$ 1";

    private static SearchDirective.OptionId[] candIds(Board b) {
        SearchDirective.OptionId[] ids = new SearchDirective.OptionId[b.ids.length + 1];
        System.arraycopy(b.ids, 0, ids, 1, b.ids.length);
        return ids;
    }

    @Test
    public void theBoardHoldsOptionsOneLabelCannotTellApart() {
        Board b = board();
        Set<Integer> landHosts = new HashSet<>();
        Set<Integer> looterHosts = new HashSet<>();
        String looterLabel = null;
        for (SearchDirective.OptionId id : b.ids) {
            Assert.assertEquals(id.ord, 0, "one option per host and label on this board");
            Assert.assertEquals(b.options.get(id.oi).getHostCard().getId(), id.host);
            if (PLAY_LAND.equals(id.label)) {
                landHosts.add(id.host);
            }
            for (Card looter : b.looters) {
                if (looter.getId() == id.host) {
                    looterHosts.add(id.host);
                    Assert.assertTrue(looterLabel == null || looterLabel.equals(id.label),
                            "the two Looters print one label");
                    looterLabel = id.label;
                    Assert.assertNotNull(id.ak);
                }
            }
        }
        Assert.assertEquals(landHosts.size(), 5, "five Play land options on five hosts");
        Assert.assertEquals(looterHosts.size(), 2, "one option on each Looter");
        // the ability key is the one the option's dec entry carries
        StringBuilder dec = new StringBuilder();
        Obs.ak(dec, b.options.get(0));
        Assert.assertEquals(dec.toString(), ",\"ak\":\"" + b.ids[0].ak + "\"");
    }

    @Test
    public void eachOptionsCopyForcesItsOwnHost() {
        Board b = board();
        for (int i = 0; i < b.ids.length; i++) {
            SearchDirective.OptionId id = b.ids[i];
            for (long roll = 0; roll < 3; roll++) {
                Game copy = determinizedCopy(b.game, b.p.getName(), 1000 + roll);
                Player cp = seat(copy, b.p);
                // the directive's own match
                SearchDirective dir = SearchDirective.arm(copy, cp.getName(), id.label, id);
                SearchDirective.Window w = dir.window(AnvilOptions.priorityOptions(copy, cp), true);
                Assert.assertEquals(w.kind, SearchDirective.W_FORCE, "option " + i + " (" + id.label + ")");
                Assert.assertEquals(w.ask.size(), 1);
                Assert.assertEquals(w.ask.get(0).getHostCard().getId(), id.host, "option " + i);
                Assert.assertSame(w.ask.get(0).getHostCard().getGame(), copy);
                SearchDirective.clear(copy);
                // the seat's forced play on the copy
                PlanBridge bridge = new PlanBridge();
                PlayerControllerAnvil ctrl = bridgeSeat(cp, bridge);
                dir = SearchDirective.arm(copy, cp.getName(), id.label, id);
                try {
                    List<SpellAbility> played = ctrl.chooseSpellAbilityToPlay();
                    Assert.assertNotNull(played, "option " + i + " voided: " + dir.voidReason);
                    Assert.assertEquals(played.get(0).getHostCard().getId(), id.host, "option " + i);
                    Assert.assertEquals(bridge.forcedAsks, 1);
                    Assert.assertNull(dir.outcome);
                } finally {
                    SearchDirective.clear(copy);
                }
            }
        }
    }

    @Test
    public void theLabelAloneForcesTheFirstMatch() {
        // the fault the identity removes, kept where a directive is armed by
        // its label alone: every Play land copy forces the first land
        Board b = board();
        Game copy = determinizedCopy(b.game, b.p.getName(), 7);
        Player cp = seat(copy, b.p);
        SearchDirective dir = SearchDirective.arm(copy, cp.getName(), PLAY_LAND);
        SearchDirective.Window w = dir.window(AnvilOptions.priorityOptions(copy, cp), true);
        Assert.assertEquals(w.ask.get(0).getHostCard().getId(), b.lands.get(0).getId());
        SearchDirective.clear(copy);
    }

    @Test
    public void theMainlineForcesTheIndexedHost() {
        List<Card> hosts = new ArrayList<>();
        Board first = board();
        hosts.addAll(first.lands);
        hosts.addAll(first.looters);
        for (int h = 0; h < hosts.size(); h++) {
            Board b = board();
            Card host = h < b.lands.size() ? b.lands.get(h) : b.looters.get(h - b.lands.size());
            int cand = b.optionOf(host) + 1;
            StringBuilder row = new StringBuilder();
            SearchDirective.OptionId[] ids = candIds(b);
            PlanBridge bridge = new PlanBridge(); // the natural pick is a pass
            PlayerControllerAnvil ctrl = bridgeSeat(b.p, bridge);
            SearchDirective.expectNatural(b.game, pending(b, cand, row, ids));
            List<SpellAbility> played = ctrl.chooseSpellAbilityToPlay();
            Assert.assertNotNull(played, row.toString());
            Assert.assertEquals(played.get(0).getHostCard().getId(), host.getId(), row.toString());
            Assert.assertSame(played.get(0).getHostCard(), host);
            Assert.assertEquals(bridge.naturalAsks, 1);
            Assert.assertEquals(bridge.forcedAsks, 1);
            String r = row.toString();
            Assert.assertTrue(r.contains("\"nat\":\"pass\""), r);
            Assert.assertTrue(r.contains("\"act_o\":" + cand + ","), r);
            Assert.assertTrue(r.contains("\"applied\":\"act\""), r);
            Assert.assertTrue(r.contains("\"act_e\":" + host.getId() + ","), r);
            Assert.assertTrue(r.contains("\"act_k\":\"" + ids[cand].ak + "\""), r);
            Assert.assertFalse(r.contains("nat_e"), r);
        }
    }

    @Test
    public void theNaturalPickIsTheCandidateOnItsHost() {
        Board b = board();
        Card third = b.lands.get(2);
        int cand = b.optionOf(third) + 1;
        StringBuilder row = new StringBuilder();
        PlanBridge bridge = new PlanBridge();
        bridge.natural = cand; // the natural ask's labels: pass, then the scan
        PlayerControllerAnvil ctrl = bridgeSeat(b.p, bridge);
        SearchDirective.OptionId[] ids = candIds(b);
        SearchDirective.expectNatural(b.game, pending(b, -1, row, ids));
        List<SpellAbility> played = ctrl.chooseSpellAbilityToPlay();
        Assert.assertSame(played.get(0).getHostCard(), third);
        String r = row.toString();
        Assert.assertTrue(r.contains("\"nat\":\"Play land\""), r);
        Assert.assertTrue(r.contains("\"nat_e\":" + third.getId() + ","), r);
        Assert.assertTrue(r.contains("\"nat_o\":" + cand + ","), r);
        Assert.assertTrue(r.contains("\"by\":\"natural\""), r);
        Assert.assertFalse(r.contains("nat_amb"), r);
        Assert.assertEquals(bridge.forcedAsks, 0);

        // the same pick by its label alone is the first Play land candidate
        SearchDirective.Pending p = pending(b, -1, new StringBuilder(), ids);
        Assert.assertEquals(p.decide(PLAY_LAND).natIdx, b.optionOf(b.lands.get(0)) + 1);
        Assert.assertEquals(p.decide(PLAY_LAND, SearchDirective.OptionId.ofPick(b.options.get(cand - 1))).natIdx,
                cand);
        // a pick on a host that is no candidate is not searched
        Assert.assertEquals(p.decide(PLAY_LAND, new SearchDirective.OptionId(987654, PLAY_LAND, -1)).by,
                "nat_unsearched");
    }

    @Test
    public void resolutionUsesTheAbilityKey() {
        Board b = board();
        Card host = b.looters.get(0);
        SpellAbility draw = variant(host, DRAW);
        SpellAbility gain = variant(host, GAIN);
        SearchDirective.OptionId[] ids = SearchDirective.OptionId.of(List.of(draw, gain));
        Assert.assertEquals(ids[0].label, ids[1].label, "the two print alike");
        Assert.assertEquals(ids[0].host, ids[1].host);
        Assert.assertNotEquals(ids[0].ak, ids[1].ak, "and are two abilities");
        Assert.assertEquals(ids[0].ord, 0);
        Assert.assertEquals(ids[1].ord, 0, "the ordinal counts within host, label and key");
        Assert.assertEquals(ids[1].n, 1);
        final int unresolved = SearchDirective.OptionId.UNRESOLVED;
        // the order reversed on the copy
        Assert.assertEquals(ids[0].resolve(List.of(gain, draw)), 1);
        Assert.assertEquals(ids[1].resolve(List.of(gain, draw)), 0);
        // the preceding sibling removed
        Assert.assertEquals(ids[1].resolve(List.of(gain)), 0);
        // ... and the one that is left is never taken for the one removed
        Assert.assertEquals(ids[0].resolve(List.of(gain)), unresolved);
        // one inserted ahead of both
        SpellAbility lose = variant(host, LOSE);
        Assert.assertEquals(ids[0].resolve(List.of(lose, draw, gain)), 1);
        Assert.assertEquals(ids[1].resolve(List.of(lose, draw, gain)), 2);
        // a singleton whose key changed
        SearchDirective.OptionId solo = SearchDirective.OptionId.of(List.of(draw))[0];
        Assert.assertEquals(solo.resolve(List.of(gain)), unresolved);
        Assert.assertEquals(solo.resolve(List.of(draw)), 0);
        // the same ability on another host
        Assert.assertEquals(solo.resolve(List.of(variant(b.looters.get(1), DRAW), gain)), unresolved);
        // the label not offered at all
        Assert.assertEquals(solo.resolve(b.options), SearchDirective.OptionId.NO_LABEL);
        Assert.assertEquals(solo.resolve(List.of()), SearchDirective.OptionId.NO_LABEL);
        // twins with one key: the ordinal among them, wherever the sibling sits
        SpellAbility draw2 = variant(host, DRAW);
        SearchDirective.OptionId[] tw = SearchDirective.OptionId.of(List.of(draw, gain, draw2));
        Assert.assertEquals(tw[0].ak, tw[2].ak);
        Assert.assertEquals(new int[] { tw[0].ord, tw[1].ord, tw[2].ord }, new int[] { 0, 0, 1 });
        Assert.assertEquals(new int[] { tw[0].n, tw[1].n, tw[2].n }, new int[] { 2, 1, 2 });
        Assert.assertEquals(tw[2].resolve(List.of(gain, lose, draw, draw2)), 3);
        Assert.assertEquals(tw[0].resolve(List.of(gain, lose, draw, draw2)), 2);
        Assert.assertEquals(tw[1].resolve(List.of(draw, draw2, gain)), 2);
        // a twin gone from the copy: the one left is never taken for it
        Assert.assertEquals(tw[2].resolve(List.of(draw)), unresolved);
        Assert.assertEquals(tw[2].resolve(List.of(gain, draw2)), unresolved);
        Assert.assertEquals(tw[0].resolve(List.of(gain, draw2)), 1);
        // three twins: the third is unresolved whether one or two are left
        SpellAbility draw3 = variant(host, DRAW);
        SearchDirective.OptionId[] tri = SearchDirective.OptionId.of(List.of(draw, draw2, draw3));
        Assert.assertEquals(tri[2].ord, 2);
        Assert.assertEquals(tri[2].resolve(List.of(draw, draw2, draw3)), 2);
        Assert.assertEquals(tri[2].resolve(List.of(draw, draw2)), unresolved);
        Assert.assertEquals(tri[2].resolve(List.of(draw)), unresolved);
        // an identity without a key (a tape line of host and ordinal): by position among host and label
        SearchDirective.OptionId keyless = new SearchDirective.OptionId(host.getId(), ids[0].label, 1);
        Assert.assertFalse(keyless.keyed);
        Assert.assertEquals(keyless.resolve(List.of(draw, gain)), 1);
        Assert.assertEquals(keyless.resolve(List.of(gain)), unresolved);

        // the directive forces what the identity resolves to, and names each refusal
        SearchDirective dir = SearchDirective.arm(b.game, b.p.getName(), ids[0].label, ids[0]);
        SearchDirective.Window w = dir.window(new ArrayList<>(List.of(gain, draw)), true);
        Assert.assertEquals(w.kind, SearchDirective.W_FORCE);
        Assert.assertSame(w.ask.get(0), draw);
        SearchDirective.clear(b.game);
        dir = SearchDirective.arm(b.game, b.p.getName(), ids[0].label, ids[0]);
        Assert.assertEquals(dir.window(new ArrayList<>(List.of(gain)), true).kind, SearchDirective.W_VOID);
        Assert.assertEquals(dir.voidReason, "id_unresolved");
        Assert.assertTrue(SearchDirective.OptionId.isIdentityVoid(dir.voidReason));
        SearchDirective.clear(b.game);
        dir = SearchDirective.arm(b.game, b.p.getName(), ids[0].label, ids[0]);
        Assert.assertEquals(dir.window(new ArrayList<>(b.options), true).kind, SearchDirective.W_VOID);
        Assert.assertEquals(dir.voidReason, "no_option");
        Assert.assertTrue(SearchDirective.OptionId.isIdentityVoid(dir.voidReason));
        Assert.assertFalse(SearchDirective.OptionId.isIdentityVoid("heur_refuse"));
        Assert.assertFalse(SearchDirective.OptionId.isIdentityVoid(null));
        SearchDirective.clear(b.game);
    }

    @Test
    public void anAmbiguousNaturalPickIsNotGuessed() {
        // three candidates on one host with one label: one with key aa, twins
        // with key bb. Unequal values: had the pick been taken for the lower
        // twin (0.50), the margin to the upper (0.90) would clear the bar and
        // the upper twin would be forced.
        SearchDirective.OptionId aa = new SearchDirective.OptionId(7, "X", 0, "aa", 0, 1);
        SearchDirective.OptionId bb0 = new SearchDirective.OptionId(7, "X", 0, "bb", 1, 2);
        SearchDirective.OptionId bb1 = new SearchDirective.OptionId(7, "X", 1, "bb", 2, 2);
        double[] v = { 0.40, 0.40, 0.50, 0.90 };
        StringBuilder row = new StringBuilder();
        // the upper twin's path carries a surface whose second answer clears
        // the bar, and a deep round is armed: a decision on a candidate arms
        // that answer and reaches the deep gate
        SearchDirective.Pending.SurfAnswers[] surf = new SearchDirective.Pending.SurfAnswers[4];
        surf[3] = new SearchDirective.Pending.SurfAnswers(0, 0, "s", new int[][] { { 0 }, { 1 } },
                new double[] { 0.40, 0.95 }, 0);
        final int[] deepRuns = { 0 };
        SearchDirective.Pending.DeepRound deep = (set, ans) -> {
            deepRuns[0]++;
            return new SearchDirective.Pending.DeepRound.Result(new double[4], "[]");
        };
        SearchDirective.OptionId[] ids = { null, aa, bb0, bb1 };
        SearchDirective.Pending p = new SearchDirective.Pending("{\"ev\":\"search\"", row::append,
                new String[] { null, "X", "X", "X" }, v, 0.05, 0.0, 1L, surf, deep, 1, 0.0, 0.0, Double.NaN, ids, null);
        // the key tells aa apart
        SearchDirective.Pending.Decision d = p.decide("X", new SearchDirective.OptionId(7, "X", -1, "aa", -1));
        Assert.assertEquals(d.natIdx, 1);
        Assert.assertEquals(d.natAmb, 0);
        Assert.assertEquals(d.by, "search");
        Assert.assertEquals(d.actIdx, 3);
        Assert.assertNotNull(d.arm(p), "a decision on a candidate arms the surface answer");
        Assert.assertEquals(d.deepBy, "gate", "and reaches the deep round's gate");
        // a pick with key bb that is placed in no scan: either twin
        SearchDirective.OptionId pick = new SearchDirective.OptionId(7, "X", -1, "bb", -1);
        d = p.decide("X", pick);
        Assert.assertEquals(d.by, "nat_ambiguous");
        Assert.assertEquals(d.natIdx, -1);
        Assert.assertEquals(d.natAmb, 2);
        Assert.assertEquals(d.actIdx, -1, "nothing is sampled");
        Assert.assertTrue(Double.isNaN(d.margin), "no margin from a guessed index");
        Assert.assertNull(d.arm(p), "no surface armed");
        Assert.assertEquals(d.ansBy, "off");
        Assert.assertEquals(d.deepBy, "off", "no deep round");
        Assert.assertEquals(deepRuns[0], 0);
        p.complete("X", pick, d, "natural", null, null);
        String r = row.toString();
        Assert.assertTrue(r.contains("\"nat\":\"X\",\"nat_e\":7,\"nat_k\":\"bb\",\"nat_amb\":2,"), r);
        Assert.assertTrue(r.contains("\"by\":\"nat_ambiguous\",\"applied\":\"natural\""), r);
        Assert.assertFalse(r.contains("nat_o"), r);
        Assert.assertFalse(r.contains("margin"), r);
        Assert.assertFalse(r.contains("act_o"), r);
        // the same pick placed in the natural ask's list: its ordinal names the twin
        d = p.decide("X", new SearchDirective.OptionId(7, "X", 1, "bb", 2));
        Assert.assertEquals(d.natIdx, 3);
        Assert.assertEquals(d.by, "natural", "the natural is the best option");
        d = p.decide("X", new SearchDirective.OptionId(7, "X", 0, "bb", 1));
        Assert.assertEquals(d.natIdx, 2);
        Assert.assertEquals(d.by, "search");
        Assert.assertEquals(d.actIdx, 3);
        // a pick without a key fits all three
        d = p.decide("X", new SearchDirective.OptionId(7, "X", -1));
        Assert.assertEquals(d.by, "nat_ambiguous");
        Assert.assertEquals(d.natAmb, 3);
        // a row without a verdict (telemetry only) counts it too
        row.setLength(0);
        p.complete("X", pick, null, null, null, null);
        Assert.assertTrue(row.toString().contains("\"nat_amb\":2"), row.toString());
        Assert.assertFalse(row.toString().contains("nat_o"), row.toString());
    }

    @Test
    public void aConflictingKeyIsNeverTheNaturalPick() {
        // one candidate on the host with the label, and its key is another
        SearchDirective.OptionId aa = new SearchDirective.OptionId(7, "X", 0, "aa", 0, 1);
        StringBuilder row = new StringBuilder();
        SearchDirective.Pending p = handmade(row, new double[] { 0.90, 0.40 }, null, aa);
        SearchDirective.OptionId pick = new SearchDirective.OptionId(7, "X", -1, "zz", -1);
        SearchDirective.Pending.Decision d = p.decide("X", pick);
        Assert.assertEquals(d.natIdx, -1);
        Assert.assertEquals(d.natAmb, 0);
        Assert.assertEquals(d.by, "nat_unsearched");
        Assert.assertEquals(d.actIdx, -1);
        p.complete("X", pick, d, "natural", null, null);
        Assert.assertTrue(row.toString().contains("\"nat_e\":7,\"nat_k\":\"zz\",\"scan_mis\":null,"), row.toString());
        Assert.assertFalse(row.toString().contains("nat_o"), row.toString());
        // the matching key is the candidate
        Assert.assertEquals(p.decide("X", new SearchDirective.OptionId(7, "X", -1, "aa", -1)).natIdx, 1);
    }

    @Test
    public void aPickPastTheCapIsNotACandidate() {
        // the scan held twins (n = 2); the cap kept the first
        SearchDirective.OptionId bb0 = new SearchDirective.OptionId(7, "X", 0, "bb", 0, 2);
        SearchDirective.Pending p = handmade(new StringBuilder(), new double[] { 0.90, 0.40 }, null, bb0);
        // placed on the twin that was cut
        SearchDirective.Pending.Decision d = p.decide("X", new SearchDirective.OptionId(7, "X", 1, "bb", 1));
        Assert.assertEquals(d.by, "nat_unsearched");
        Assert.assertEquals(d.natIdx, -1);
        Assert.assertEquals(d.natAmb, 0);
        // placed on the twin that was kept
        Assert.assertEquals(p.decide("X", new SearchDirective.OptionId(7, "X", 0, "bb", 0)).natIdx, 1);
        // placed nowhere: it may be the twin that was cut
        d = p.decide("X", new SearchDirective.OptionId(7, "X", -1, "bb", -1));
        Assert.assertEquals(d.by, "nat_ambiguous");
        Assert.assertEquals(d.natAmb, 2);
        Assert.assertEquals(d.actIdx, -1);
    }

    @Test
    public void theNaturalAsksListIsComparedWithTheScan() {
        SearchDirective.OptionId[] scan = { new SearchDirective.OptionId(7, "X", 0, "aa", 0, 1),
                new SearchDirective.OptionId(7, "X", 0, "bb", 1, 2), new SearchDirective.OptionId(7, "X", 1, "bb", 2, 2) };
        SearchDirective.OptionId unplaced = new SearchDirective.OptionId(7, "X", -1, "bb", -1);
        StringBuilder row = new StringBuilder();
        SearchDirective.Pending p = new SearchDirective.Pending("{\"ev\":\"search\"", row::append,
                new String[] { null, "X", "X", "X" }, new double[] { 0.4, 0.4, 0.5, 0.9 }, 0.05, 0.0, 1L,
                null, null, 0, 0.0, 0.0, Double.NaN,
                new SearchDirective.OptionId[] { null, scan[0], scan[1], scan[2] }, scan);
        // the same list: the pick is placed where the ask found it
        Assert.assertSame(p.naturalScan(scan.clone(), 2, unplaced), scan[2]);
        Assert.assertEquals(p.scanMis, Integer.valueOf(0));
        p.complete("X", scan[2], null, null, null, null);
        Assert.assertTrue(row.toString().contains("\"nat_o\":3,\"scan_mis\":0"), row.toString());
        // two options swapped: two positions differ, and the place is not trusted
        Assert.assertSame(p.naturalScan(new SearchDirective.OptionId[] { scan[1], scan[0], scan[2] }, 2, unplaced),
                unplaced);
        Assert.assertEquals(p.scanMis, Integer.valueOf(2));
        // one missing, one with another key
        Assert.assertEquals(SearchDirective.OptionId.mismatches(scan,
                new SearchDirective.OptionId[] { scan[0], new SearchDirective.OptionId(7, "X", 0, "cc", 1) }), 2);
        // twins in the other order are the same list (one host, label and key)
        Assert.assertEquals(SearchDirective.OptionId.mismatches(scan,
                new SearchDirective.OptionId[] { scan[0], scan[2], scan[1] }), 0);
        // a seat whose ask keeps no list: not compared, and said so on the row
        row.setLength(0);
        Assert.assertSame(p.naturalScan(null, -1, unplaced), unplaced);
        Assert.assertNull(p.scanMis);
        p.complete("X", unplaced, null, null, null, null);
        Assert.assertTrue(row.toString().contains("\"nat_amb\":2,\"scan_mis\":null"), row.toString());
    }

    /** The board with three more options on the first Looter that print
     *  alike: twins with one key and a third with another. */
    private Board twinBoard() {
        Board b = board();
        Card host = b.looters.get(0);
        for (String effect : new String[] { DRAW, GAIN, DRAW }) {
            host.addSpellAbility(variant(host, effect));
        }
        b.options = AnvilOptions.priorityOptions(b.game, b.p);
        b.ids = SearchDirective.OptionId.of(b.options);
        return b;
    }

    /** The scan indices of the options that print "Do the thing.". */
    private static List<Integer> things(Board b) {
        List<Integer> at = new ArrayList<>();
        for (int i = 0; i < b.ids.length; i++) {
            if (b.ids[i].label.contains("Do the thing")) {
                at.add(i);
            }
        }
        return at;
    }

    @Test
    public void aBridgedPickAmongTwinsIsPlacedByReference() {
        Board b = twinBoard();
        List<Integer> at = things(b);
        Assert.assertEquals(at.size(), 3, b.options.toString());
        SearchDirective.OptionId first = b.ids[at.get(0)], other = b.ids[at.get(1)], second = b.ids[at.get(2)];
        Assert.assertEquals(first.ak, second.ak, "twins");
        Assert.assertNotEquals(first.ak, other.ak);
        Assert.assertEquals(new int[] { first.ord, other.ord, second.ord }, new int[] { 0, 0, 1 });
        Assert.assertEquals(second.n, 2);
        // the seat's natural ask picks the SECOND twin; the first twin is the
        // best option. Taken for the first twin, the pick would have margin 0.
        int cand = at.get(2) + 1;
        StringBuilder row = new StringBuilder();
        PlanBridge bridge = new PlanBridge();
        bridge.natural = cand;
        PlayerControllerAnvil ctrl = bridgeSeat(b.p, bridge);
        SearchDirective.expectNatural(b.game, pending(b, at.get(0) + 1, row, candIds(b)));
        List<SpellAbility> played = ctrl.chooseSpellAbilityToPlay();
        String r = row.toString();
        Assert.assertTrue(r.contains("\"nat_e\":" + second.host + ",\"nat_k\":\"" + second.ak + "\",\"nat_o\":" + cand
                + ",\"scan_mis\":0,"), r);
        Assert.assertFalse(r.contains("nat_amb"), r);
        Assert.assertTrue(r.contains("\"by\":\"search\",\"margin\":0.50000,\"act_o\":" + (at.get(0) + 1) + ","), r);
        Assert.assertTrue(r.contains("\"applied\":\"act\""), r);
        // the forced ask rescans: what it played is the first twin's host, label and key
        Assert.assertEquals(SearchDirective.OptionId.hostId(played.get(0)), first.host);
        Assert.assertEquals(Census.str(played.get(0)), first.label);
        Assert.assertEquals(AbilityKey.peek(played.get(0)), first.ak);
        Assert.assertTrue(r.contains("\"act_e\":" + first.host + ",\"act_k\":\"" + first.ak + "\""), r);
        Assert.assertEquals(bridge.forcedAsks, 1);
    }

    @Test
    public void aHeuristicSeatsPickAmongTwinsIsNotGuessed() {
        // a seat that does not bridge priority keeps no list: its pick is
        // placed nowhere, the row says the scans were not compared, and a
        // pick the key does not single out is not taken for either twin
        Board b = twinBoard();
        List<Integer> at = things(b);
        SearchDirective.OptionId second = b.ids[at.get(2)];
        StringBuilder row = new StringBuilder();
        SearchDirective.Pending p = pending(b, at.get(0) + 1, row, candIds(b));
        SearchDirective.OptionId pick = SearchDirective.OptionId.ofPick(b.options.get(at.get(2)));
        Assert.assertSame(p.naturalScan(null, -1, pick), pick);
        SearchDirective.Pending.Decision d = p.decide(second.label, pick);
        Assert.assertEquals(d.by, "nat_ambiguous");
        Assert.assertEquals(d.natAmb, 2);
        Assert.assertEquals(d.actIdx, -1);
        // the third option's key singles it out
        d = p.decide(second.label, SearchDirective.OptionId.ofPick(b.options.get(at.get(1))));
        Assert.assertEquals(d.natIdx, at.get(1) + 1);
        Assert.assertEquals(d.by, "search");

        // the seat itself: the heuristic's own pick, completed without a list
        PlayerControllerAnvil ctrl = new PlayerControllerAnvil(b.game, b.p, b.p.getLobbyPlayer(), new PlanBridge(),
                Set.of());
        b.p.dangerouslySetController(ctrl);
        SearchDirective.Pending telemetry = new SearchDirective.Pending("{\"ev\":\"search\"", row::append,
                p.cands, p.values, Double.NaN, 0.0, 1L, null, null, 0, 0.0, 0.0, Double.NaN, p.ids, p.scan);
        row.setLength(0);
        SearchDirective.expectNatural(b.game, telemetry);
        ctrl.chooseSpellAbilityToPlay();
        Assert.assertTrue(row.toString().contains("\"scan_mis\":null"), row.toString());
    }

    @Test
    public void anUnresolvedIdentityOnACopyIsVoid() {
        Board b = board();
        Card third = b.lands.get(2);
        SearchDirective.OptionId id = b.ids[b.optionOf(third)];

        // the host is gone from the copy; four other lands still print the label
        Game copy = determinizedCopy(b.game, b.p.getName(), 11);
        Player cp = seat(copy, b.p);
        cp.getZone(ZoneType.Hand).remove(copy.findById(third.getId()));
        PlanBridge bridge = new PlanBridge();
        PlayerControllerAnvil ctrl = bridgeSeat(cp, bridge);
        SearchDirective dir = SearchDirective.arm(copy, cp.getName(), id.label, id);
        Assert.assertNull(ctrl.chooseSpellAbilityToPlay());
        Assert.assertEquals(dir.outcome, "void");
        Assert.assertEquals(dir.voidReason, "id_unresolved");
        Assert.assertTrue(copy.isGameOver());
        Assert.assertEquals(bridge.forcedAsks + bridge.naturalAsks, 0, "no other Play land was asked for");
        SearchDirective.clear(copy);

        // the host is there, but offers no second option with the label
        copy = determinizedCopy(b.game, b.p.getName(), 12);
        cp = seat(copy, b.p);
        dir = SearchDirective.arm(copy, cp.getName(), id.label, new SearchDirective.OptionId(id.host, id.label, 1));
        Assert.assertEquals(dir.window(AnvilOptions.priorityOptions(copy, cp), true).kind, SearchDirective.W_VOID);
        Assert.assertEquals(dir.voidReason, "id_unresolved");
        SearchDirective.clear(copy);

        // no option prints the label: void, with its own reason
        dir = SearchDirective.arm(copy, cp.getName(), "No such option",
                new SearchDirective.OptionId(id.host, "No such option", 0));
        Assert.assertEquals(dir.window(AnvilOptions.priorityOptions(copy, cp), true).kind, SearchDirective.W_VOID);
        Assert.assertEquals(dir.outcome, "void");
        Assert.assertEquals(dir.voidReason, "no_option");
        SearchDirective.clear(copy);

        // a directive armed by its label alone (the replay copy) voids as it did: no reason
        dir = SearchDirective.arm(copy, cp.getName(), "No such option");
        Assert.assertEquals(dir.window(AnvilOptions.priorityOptions(copy, cp), true).kind, SearchDirective.W_VOID);
        Assert.assertNull(dir.voidReason);
        SearchDirective.clear(copy);
    }

    @Test
    public void anUnresolvedIdentityOnTheMainlineIsActVoid() {
        Board b = board();
        int cand = b.optionOf(b.lands.get(2)) + 1;
        SearchDirective.OptionId[] ids = candIds(b);
        ids[cand] = new SearchDirective.OptionId(987654, PLAY_LAND, 0); // a host that offers nothing
        StringBuilder row = new StringBuilder();
        PlanBridge bridge = new PlanBridge();
        PlayerControllerAnvil ctrl = bridgeSeat(b.p, bridge);
        SearchDirective.expectNatural(b.game, pending(b, cand, row, ids));
        List<SpellAbility> played = ctrl.chooseSpellAbilityToPlay();
        Assert.assertTrue(played == null || played.isEmpty(), "the natural line (a pass) played");
        Assert.assertEquals(bridge.forcedAsks, 0, "no other Play land was asked for");
        String r = row.toString();
        Assert.assertTrue(r.contains("\"applied\":\"act_void\""), r);
        Assert.assertTrue(r.contains("\"act_vr\":\"id_unresolved\""), r);
        Assert.assertFalse(r.contains("act_e"), r);
    }

    // ------------------------------------------------------------------
    // A modal spell: the heuristic's evaluation of a Charm (CharmAi, inside
    // canPlaySa) chains the modes it chose onto the spell in place, and
    // leaves them there on a spell it then does not cast; a copy, built from
    // the card, has none.

    private static final class CharmBoard {
        Game game;
        Player p;
        Card charm;
        Card land;
        List<SpellAbility> options;
        SearchDirective.OptionId[] ids;
        int at;

        SpellAbility sa() {
            return options.get(at);
        }
    }

    /** Abzan Charm in the seat's hand with its mana and a creature in play,
     *  and a creature with power 3 on the other side (the exile mode's
     *  target); with
     *  `landInHand`, a Forest in hand too. The seat is the one whose AI does
     *  not simulate: the heuristic as a heuristic seat runs it. */
    private CharmBoard charmBoard(boolean landInHand) {
        CharmBoard b = new CharmBoard();
        b.game = initAndCreateGame();
        b.p = b.game.getPlayers().get(0);
        Player opp = b.game.getPlayers().get(1);
        b.charm = addCardToZone("Abzan Charm", b.p, ZoneType.Hand);
        if (landInHand) {
            b.land = addCardToZone("Forest", b.p, ZoneType.Hand);
        }
        for (String land : new String[] { "Plains", "Swamp", "Forest" }) {
            addCard(land, b.p);
        }
        addCard("Runeclaw Bear", b.p).setSickness(false); // the counters mode's target
        addCard("Hill Giant", opp);
        for (int i = 0; i < 6; i++) {
            addCardToZone("Runeclaw Bear", b.p, ZoneType.Library);
            addCardToZone("Runeclaw Bear", opp, ZoneType.Library);
        }
        b.game.getPhaseHandler().devModeSet(PhaseType.MAIN1, b.p);
        b.game.getAction().checkStateEffects(true);
        b.options = AnvilOptions.priorityOptions(b.game, b.p);
        b.ids = SearchDirective.OptionId.of(b.options);
        b.at = -1;
        for (int i = 0; i < b.ids.length; i++) {
            if (b.ids[i].host == b.charm.getId()) {
                b.at = i;
                break;
            }
        }
        Assert.assertTrue(b.at >= 0, "the Charm is offered: " + b.options);
        Assert.assertNull(b.sa().getSubAbility(), "no mode is chained before the heuristic looks");
        return b;
    }

    /** A record whose candidates are the Charm board's scan (index 0 = pass),
     *  every one valued 0.40 but `best` at 0.90; bar NaN = telemetry only. */
    private static SearchDirective.Pending charmPending(CharmBoard b, int best, StringBuilder row, double bar) {
        int n = b.ids.length + 1;
        String[] cands = new String[n];
        SearchDirective.OptionId[] ids = new SearchDirective.OptionId[n];
        double[] v = new double[n];
        Arrays.fill(v, 0.40);
        for (int i = 1; i < n; i++) {
            cands[i] = b.ids[i - 1].label;
            ids[i] = b.ids[i - 1];
        }
        if (best >= 0) {
            v[best] = 0.90;
        }
        return new SearchDirective.Pending("{\"ev\":\"search\"", row::append, cands, v, bar, 0.0, 1L,
                null, null, 0, 0.0, 0.0, Double.NaN, ids, b.ids);
    }

    @Test
    public void aModalSpellsIdentityLeavesOutTheModesTheHeuristicChained() {
        CharmBoard b = charmBoard(false);
        SearchDirective.OptionId scanned = b.ids[b.at];
        SpellAbility sa = b.sa();
        final String printed = String.valueOf(sa);
        ((forge.ai.PlayerControllerAi) b.p.getController()).getAi().canPlaySa(sa);
        Assert.assertNotNull(sa.getSubAbility(), "the heuristic chained the modes it chose onto the spell");
        Assert.assertNotEquals(AbilityKey.peek(sa), scanned.ak, "which moves the ability's own key");
        // and its printed form: the spell's own text, a space and the chain's
        Assert.assertEquals(String.valueOf(sa), printed + " " + sa.getSubAbility().toUnsuppressedString());
        Assert.assertEquals(AbilityKey.peekUnchained(sa), scanned.ak);
        // the identity is the one the scan read before the heuristic looked
        Assert.assertTrue(SearchDirective.OptionId.ofPick(sa).sameAbility(scanned),
                SearchDirective.OptionId.ofPick(sa).ak + " vs " + scanned.ak);
        SearchDirective.OptionId[] rescanned = SearchDirective.OptionId.of(b.options);
        Assert.assertTrue(rescanned[b.at].sameAbility(scanned));
        // the dec key is the ability as it stands: it moved, and a scan
        // compared with one read before counts the move
        Assert.assertEquals(rescanned[b.at].dk, AbilityKey.peek(sa));
        Assert.assertEquals(scanned.dk, scanned.ak);
        Assert.assertEquals(SearchDirective.OptionId.mismatches(b.ids, rescanned), 1);
        Assert.assertEquals(scanned.resolve(b.options), b.at);
        // a copy is built from the card and has no chain: the identity read on
        // the mainline after the heuristic chained its modes resolves there
        for (long roll = 0; roll < 3; roll++) {
            Game copy = determinizedCopy(b.game, b.p.getName(), 50 + roll);
            List<SpellAbility> opts = AnvilOptions.priorityOptions(copy, seat(copy, b.p));
            int i = rescanned[b.at].resolve(opts);
            Assert.assertTrue(i >= 0, "roll " + roll + ": " + i);
            Assert.assertEquals(opts.get(i).getHostCard().getId(), b.charm.getId());
            Assert.assertNull(opts.get(i).getSubAbility());
        }
    }

    @Test
    public void aModalActivatedAbilityLeftChainedIsReadWithoutItsModes() {
        // Bow of Nylea's activated Charm: an activation abandoned after its
        // modes were chosen (CharmEffect.makeChoices, then a failed target
        // or payment) leaves the chosen mode chained on the permanent's ability
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(0);
        Player opp = game.getPlayers().get(1);
        Card bow = addCard("Bow of Nylea", p);
        for (int i = 0; i < 3; i++) {
            addCard("Forest", p);
        }
        addCard("Runeclaw Bear", p).setSickness(false);
        addCard("Hill Giant", opp);
        for (int i = 0; i < 6; i++) {
            addCardToZone("Runeclaw Bear", p, ZoneType.Library);
            addCardToZone("Runeclaw Bear", opp, ZoneType.Library);
        }
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, p);
        game.getAction().checkStateEffects(true);
        List<SpellAbility> options = AnvilOptions.priorityOptions(game, p);
        int at = -1;
        for (int i = 0; i < options.size(); i++) {
            if (options.get(i).getHostCard() == bow) {
                at = i;
            }
        }
        Assert.assertTrue(at >= 0, "the Bow's ability is offered: " + options);
        SpellAbility sa = options.get(at);
        Assert.assertFalse(sa.isSpell());
        Assert.assertEquals(sa.getApi(), forge.game.ability.ApiType.Charm);
        Assert.assertNull(sa.getSubAbility());
        SearchDirective.OptionId clean = SearchDirective.OptionId.of(options)[at];
        List<forge.game.spellability.AbilitySub> modes = forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
        forge.game.ability.effects.CharmEffect.chainAbilities(sa, new ArrayList<>(modes.subList(0, 1)));
        Assert.assertNotNull(sa.getSubAbility(), "the chosen mode is left chained");
        Assert.assertNotEquals(AbilityKey.peek(sa), clean.ak, "which moves the ability's own key");
        SearchDirective.OptionId stale = SearchDirective.OptionId.of(options)[at];
        Assert.assertTrue(stale.sameAbility(clean), stale.ak + " vs " + clean.ak);
        Assert.assertEquals(stale.label, clean.label);
        Assert.assertEquals(stale.dk, AbilityKey.peek(sa), "the dec key is the ability as it stands");
        Assert.assertTrue(SearchDirective.OptionId.ofPick(sa).sameAbility(clean));
        // a copy, built from the card, has no chain: the identity read with the chain left on resolves there
        for (long roll = 0; roll < 3; roll++) {
            Game copy = determinizedCopy(game, p.getName(), 70 + roll);
            List<SpellAbility> opts = AnvilOptions.priorityOptions(copy, seat(copy, p));
            int i = stale.resolve(opts);
            Assert.assertTrue(i >= 0, "roll " + roll + ": " + i);
            Assert.assertEquals(opts.get(i).getHostCard().getId(), bow.getId());
            Assert.assertNull(opts.get(i).getSubAbility());
        }
    }

    @Test
    public void aHeuristicSeatsModalPickIsItsCandidate() {
        CharmBoard b = charmBoard(false);
        SearchDirective.OptionId scanned = b.ids[b.at];
        PlayerControllerAnvil ctrl = new PlayerControllerAnvil(b.game, b.p, b.p.getLobbyPlayer(), new PlanBridge(),
                Set.of());
        b.p.dangerouslySetController(ctrl);
        StringBuilder row = new StringBuilder();
        SearchDirective.expectNatural(b.game, charmPending(b, -1, row, Double.NaN));
        List<SpellAbility> played = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(played, "the heuristic casts the Charm");
        Assert.assertSame(played.get(0).getHostCard(), b.charm);
        Assert.assertNotNull(played.get(0).getSubAbility(), "with its modes chained");
        String r = row.toString();
        // nat_k is the pick as it was played; nat_k_u the key it was matched by
        Assert.assertTrue(r.contains("\"nat_e\":" + b.charm.getId() + ",\"nat_k\":\""
                + AbilityKey.peek(played.get(0)) + "\",\"nat_k_u\":\"" + scanned.ak + "\",\"nat_o\":"
                + (b.at + 1) + ",\"scan_mis\":null"), r);
    }

    @Test
    public void aBridgedSeatsHeuristicRealizationOfAModalSpellIsPlaced() {
        // the M0 bridge (no cast plan): the network picks the Charm and the
        // heuristic sets it up (canPlaySa), chaining its modes onto the very
        // object the ask's scan holds, before the row reads the scan
        CharmBoard b = charmBoard(false);
        SearchDirective.OptionId scanned = b.ids[b.at];
        final int pick = b.at + 1;
        PlanBridge bridge = new PlanBridge() {
            @Override
            public int selectOne(String tag, List<String> optionLabels) {
                return pick;
            }

            @Override
            public CastPlanAnswer priorityCastPlan(String tag, List<String> optionLabels, String observation,
                    int attempt, boolean forbidDecline) {
                return null;
            }
        };
        PlayerControllerAnvil ctrl = bridgeSeat(b.p, bridge);
        StringBuilder row = new StringBuilder();
        SearchDirective.expectNatural(b.game, charmPending(b, -1, row, Double.NaN));
        List<SpellAbility> played = ctrl.chooseSpellAbilityToPlay();
        Assert.assertNotNull(played, "the heuristic set the Charm up: " + row);
        Assert.assertSame(played.get(0), b.sa());
        Assert.assertNotNull(played.get(0).getSubAbility(), "with its modes chained");
        String r = row.toString();
        Assert.assertTrue(r.contains("\"nat_e\":" + b.charm.getId() + ",\"nat_k\":\"" + scanned.ak + "\",\"nat_o\":"
                + (b.at + 1) + ",\"scan_mis\":0"), r);
    }

    @Test
    public void aHeuristicSeatsForcedModalSpellRecordsItsScannedKey() {
        // the heuristic plays its land; the search forces the Charm, which the
        // heuristic then realizes (chaining its modes)
        CharmBoard b = charmBoard(true);
        SearchDirective.OptionId scanned = b.ids[b.at];
        PlayerControllerAnvil ctrl = new PlayerControllerAnvil(b.game, b.p, b.p.getLobbyPlayer(), new PlanBridge(),
                Set.of());
        b.p.dangerouslySetController(ctrl);
        StringBuilder row = new StringBuilder();
        SearchDirective.expectNatural(b.game, charmPending(b, b.at + 1, row, 0.05));
        List<SpellAbility> played = ctrl.chooseSpellAbilityToPlay();
        String r = row.toString();
        Assert.assertNotNull(played, r);
        Assert.assertSame(played.get(0).getHostCard(), b.charm, r);
        Assert.assertNotNull(played.get(0).getSubAbility(), "with its modes chained");
        Assert.assertTrue(r.contains("\"act_o\":" + (b.at + 1) + ","), r);
        Assert.assertTrue(r.contains("\"applied\":\"act\""), r);
        Assert.assertTrue(r.contains("\"act_e\":" + b.charm.getId() + ",\"act_k\":\"" + scanned.ak + "\""), r);
    }

    @Test
    public void theTapeCarriesTheIdentityAndOldLinesStillParse() {
        // host, ordinal and key
        SearchDirective.OptionId id = new SearchDirective.OptionId(123, PLAY_LAND, 0, "0123456789abcdef", 4, 1);
        AnswerTape.Search a = new AnswerTape.Search(1, AnswerTape.Search.ACT, PLAY_LAND, 2, 1, new int[] { 0, 3 },
                "", id);
        Assert.assertEquals(a.line(), "srch\t1\tact\tPlay land\t2,1,0,3\t=\t123,0,0123456789abcdef");
        AnswerTape.Search back = AnswerTape.Search.parse(a.line().split("\t", -1));
        Assert.assertEquals(back.optionId().host, 123);
        Assert.assertEquals(back.optionId().ord, 0);
        Assert.assertEquals(back.optionId().ak, "0123456789abcdef");
        Assert.assertTrue(back.optionId().keyed);
        Assert.assertEquals(back.optionId().label, PLAY_LAND);
        Assert.assertEquals(back.armAnswer, new int[] { 0, 3 });
        Assert.assertEquals(back.armLabel, "");
        Assert.assertEquals(back.line(), a.line());
        // a hostless ability has no key: the third part is there and empty
        a = new AnswerTape.Search(0, AnswerTape.Search.ACT, "X", -1, 0, null, null,
                new SearchDirective.OptionId(-1, "X", 2, null, 0, 3));
        Assert.assertEquals(a.line(), "srch\t0\tact\tX\t-\t\t-1,2,");
        back = AnswerTape.Search.parse(a.line().split("\t", -1));
        Assert.assertTrue(back.optionId().keyed);
        Assert.assertNull(back.optionId().ak);
        Assert.assertEquals(back.optionId().ord, 2);
        // the two-part form (host and ordinal): an identity without a key
        a = new AnswerTape.Search(0, AnswerTape.Search.ACT, PLAY_LAND, -1, 0, null, null, -1, 2);
        Assert.assertEquals(a.line(), "srch\t0\tact\tPlay land\t-\t\t-1,2");
        back = AnswerTape.Search.parse(a.line().split("\t", -1));
        Assert.assertEquals(back.optionId().host, -1);
        Assert.assertEquals(back.optionId().ord, 2);
        Assert.assertFalse(back.optionId().keyed);
        Assert.assertEquals(back.armKind, -1);
        Assert.assertEquals(back.line(), a.line());
        // a line without an identity is written as it was, and parses to none
        a = new AnswerTape.Search(0, AnswerTape.Search.ACT, PLAY_LAND, -1, 0, null, null);
        Assert.assertEquals(a.line(), "srch\t0\tact\tPlay land\t-\t");
        Assert.assertNull(new AnswerTape.Search(0, AnswerTape.Search.PASS, null, -1, 0, null, null,
                (SearchDirective.OptionId) null).optionId());
        Assert.assertNull(AnswerTape.Search.parse("srch\t0\tact\tPlay land\t-\t".split("\t", -1)).optionId());
        Assert.assertNull(AnswerTape.Search.parse("srch\t0\tact\tPlay land\t2,1,0,3\t=".split("\t", -1)).optionId());
        // a seventh field that is no identity is none, and the line still parses
        for (String bad : new String[] { "", "5", "x", "a,b", "5,", ",5", "5,x,aa", "5,-1", "5,-1,aa", ",", ",," }) {
            back = AnswerTape.Search.parse(("srch\t0\tact\tPlay land\t-\t\t" + bad).split("\t", -1));
            Assert.assertNull(back.optionId(), "'" + bad + "'");
            Assert.assertEquals(back.label, PLAY_LAND);
        }
    }

    private static ReplayBridge replay(String... lines) throws Exception {
        Path f = Files.createTempFile("tape", ".tsv");
        List<String> all = new ArrayList<>();
        all.add("G\t7\t42\tmtg.priority");
        all.addAll(Arrays.asList(lines));
        Files.write(f, all, StandardCharsets.UTF_8);
        Map<Integer, AnswerTape.Game> games = AnswerTape.read(f.toString());
        Files.delete(f);
        ReplayBridge rb = new ReplayBridge(games);
        rb.gameStart("g7", 42L);
        return rb;
    }

    @Test
    public void aTapedForcedDecisionReplaysToItsCard() throws Exception {
        String pass = "plan\t" + PlayerControllerAnvil.TAG_PRIORITY + "\t0\t0\t0\t0\t";
        String take = "plan\t" + PlayerControllerAnvil.TAG_PRIORITY + "\t1\t0\t0\t0\t";
        // with its identity: the third land
        Board b = board();
        Card third = b.lands.get(2);
        int seat = b.game.getRegisteredPlayers().indexOf(b.p);
        ReplayBridge rb = replay(pass, new AnswerTape.Search(seat, AnswerTape.Search.ACT, PLAY_LAND, -1, 0, null,
                null, third.getId(), 0).line(), take);
        List<SpellAbility> played = bridgeSeat(b.p, rb).chooseSpellAbilityToPlay();
        Assert.assertSame(played.get(0).getHostCard(), third);
        Assert.assertEquals(rb.used(), 3);
        // host, ordinal and key
        b = board();
        third = b.lands.get(2);
        SearchDirective.OptionId id = b.ids[b.optionOf(third)];
        rb = replay(pass, new AnswerTape.Search(seat, AnswerTape.Search.ACT, PLAY_LAND, -1, 0, null, null, id).line(),
                take);
        played = bridgeSeat(b.p, rb).chooseSpellAbilityToPlay();
        Assert.assertSame(played.get(0).getHostCard(), third);
        Assert.assertEquals(rb.used(), 3);
        // the same line with another ability's key forces nothing: the natural line (a pass) stands
        b = board();
        rb = replay(pass, new AnswerTape.Search(seat, AnswerTape.Search.ACT, PLAY_LAND, -1, 0, null, null,
                new SearchDirective.OptionId(id.host, PLAY_LAND, 0, "0000000000000000", -1)).line());
        played = bridgeSeat(b.p, rb).chooseSpellAbilityToPlay();
        Assert.assertTrue(played == null || played.isEmpty());
        Assert.assertEquals(rb.used(), 2);
        // a line taped before identities: the first Play land, as before
        b = board();
        rb = replay(pass, "srch\t" + seat + "\tact\t" + PLAY_LAND + "\t-\t", take);
        played = bridgeSeat(b.p, rb).chooseSpellAbilityToPlay();
        Assert.assertSame(played.get(0).getHostCard(), b.lands.get(0));
        Assert.assertEquals(rb.used(), 3);
    }
}
