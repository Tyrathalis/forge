package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Function;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * The legal answers of interface version 7 (points 12, 13, 15 and part of 14; docs/design/v2-interface.md). The
 * payment boards are those of the review check of 12-23 (check-pay.md), on which a source of two or more mana took
 * the needed colours in one fixed order: no order of the seat's picks paid, though a person could.
 */
public class V2LegalAnswersTest extends V2SeatFixture {

    /** Answers the asks of a cast in turn by a vector, 0 past its end, and records how many answers each had. */
    private static final class Vec {
        final int[] v;
        final List<Integer> width = new ArrayList<>();
        int at;

        Vec(final int[] v) {
            this.v = v;
        }

        List<Integer> take(final V2Ask a, final int x) {
            if (a.form.equals("number")) {
                return a.cb.startsWith("announce") && x >= 0 ? List.of(Math.max(a.lo, Math.min(a.hi, x)))
                        : List.of(a.lo + next(a.hi - a.lo + 1));
            }
            return a.form.equals("set") || a.form.equals("order") ? null : List.of(next(a.opts.size()));
        }

        private int next(final int w) {
            width.add(w);
            final int n = at < v.length ? v[at] : 0;
            at++;
            return Math.min(n, w - 1);
        }

        /** The next vector in turn; null when every one has been taken. */
        int[] after() {
            int k = width.size() - 1;
            final int[] cur = new int[width.size()];
            for (int i = 0; i < cur.length; i++) {
                cur[i] = i < v.length ? Math.min(v[i], width.get(i) - 1) : 0;
            }
            while (k >= 0 && cur[k] + 1 >= width.get(k)) {
                k--;
            }
            if (k < 0) {
                return null;
            }
            cur[k]++;
            return Arrays.copyOf(cur, k + 1);
        }
    }

    /** Every order of a cast's answers, each on a new game. */
    private static final class Orders {
        int runs;
        int stood;
        int best = -1;
        String last = "";
        final List<Seen> seen = new ArrayList<>();
    }

    private static final int MOST = 2500;

    private Orders orders(final List<String> board, final String spell, final int x, final boolean resolve) {
        final Orders out = new Orders();
        int[] v = new int[0];
        while (v != null && out.runs < MOST) {
            seed();
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            for (final String b : board) {
                addCard(b, p).setSickness(false);
            }
            for (int i = 0; i < 4; i++) {
                addCardToZone("Wastes", p, ZoneType.Library);
            }
            final Card s = addCardToZone(spell, p, ZoneType.Hand);
            game.getAction().checkStaticAbilities();
            final Vec vec = new Vec(v);
            final Script sc = new Script().play(s);
            sc.rules.add(a -> vec.take(a, x));
            sit(game, p, sc);
            frame(game);
            round(game);
            out.runs++;
            out.seen.addAll(sc.of("", null));
            out.last = sc.dump();
            if (zone(game, s) == ZoneType.Stack) {
                out.stood++;
                if (resolve) {
                    resolve(game);
                    out.best = Math.max(out.best, game.getCardState(s).getCounters(CounterEnumType.CHARGE));
                }
            }
            closeFrame();
            v = vec.after();
        }
        System.out.println("@@ " + board + " -> " + spell + ": " + out.stood + " of " + out.runs + " orders stand"
                + (resolve ? ", most counters " + out.best : ""));
        return out;
    }

    /** `asked`: more than one division pays, so the colours are asked and not only made. */
    private void paid(final List<String> board, final String spell, final boolean asked) {
        final Orders o = orders(board, spell, -1, false);
        AssertJUnit.assertTrue(board + " pays no order of " + spell + o.last, o.stood > 0);
        AssertJUnit.assertEquals("colours were asked", asked, o.seen.stream().anyMatch(s ->
                s.cb.startsWith("specifyManaCombo") && s.form.equals("number") && s.par >= 0));
    }

    private static final List<String> ROCKETS = List.of("Wastes", "Wastes", "Wastes", "Wizard's Rockets");
    private static final List<String> CATARACTS =
            List.of("Wastes", "Wastes", "Wastes", "Wastes", "Wastes", "Cascading Cataracts");
    private static final List<String> AXEBANE = List.of("Axebane Guardian", "Wall of Omens", "Wall of Omens", "Wastes");

    @Test
    public void rocketsPayTwoOfOneColour() {
        paid(ROCKETS, "Living Twister", true);
        paid(ROCKETS, "Feather, Radiant Arbiter", true);
        paid(ROCKETS, "Uurg, Spawn of Turg", true);
    }

    @Test
    public void cataractsPayTwoOfOneColour() {
        paid(CATARACTS, "Moritte of the Frost", true);
        paid(CATARACTS, "Maja, Bretagard Protector", true);
    }

    @Test
    public void axebaneGuardianPaysTwoOfOneColour() {
        paid(AXEBANE, "Mystic Snake", false);
        paid(AXEBANE, "Uurg, Spawn of Turg", false);
    }

    @Test
    public void filterLandsPayThroughEachOther() {
        paid(List.of("Cascade Bluffs", "Rugged Prairie", "Island"), "Mantis Rider", true);
        paid(List.of("Cascade Bluffs", "Mystic Gate", "Mountain"), "Mantis Rider", true);
    }

    /** A spell that counts colours is paid with as many as its sources make. */
    @Test
    public void sunburstCountsTheColoursPicked() {
        AssertJUnit.assertEquals(2, orders(List.of("Arcane Sanctum", "Arcane Sanctum"), "Engineered Explosives", 2, true).best);
        AssertJUnit.assertEquals(3, orders(List.of("Arcane Sanctum", "Arcane Sanctum", "Arcane Sanctum"),
                "Engineered Explosives", 3, true).best);
        AssertJUnit.assertEquals(2, orders(List.of("Sulfur Falls", "Sulfur Falls"), "Engineered Explosives", 2, true).best);
        AssertJUnit.assertEquals(2, orders(List.of("Sulfur Falls", "Island"), "Engineered Explosives", 2, true).best);
        AssertJUnit.assertEquals(2, orders(List.of("Shivan Reef", "Shivan Reef"), "Engineered Explosives", 2, true).best);
    }

    /** A source of one mana is not asked for a spell that counts nothing. */
    @Test
    public void aSpellThatCountsNothingIsPaidAsBefore() {
        final Orders o = orders(List.of("Sulfur Falls", "Sulfur Falls"), "Goblin Electromancer", -1, false);
        AssertJUnit.assertEquals(o.runs, o.stood);
        AssertJUnit.assertTrue(o.seen.stream().noneMatch(s -> s.cb.startsWith("chooseColor") && s.opts.size() > 1));
    }

    // ------------------------------------------------------------------

    /** One cast by a script, and the asks it met. */
    private Script cast(final Game game, final Player p, final Card s, final Function<Script, Script> rules) {
        final Script sc = rules.apply(new Script().play(s));
        game.getAction().checkStaticAbilities();
        sit(game, p, sc);
        frame(game);
        round(game);
        return sc;
    }

    /** The rows of the frame under a callback and a step, forced ones among them. */
    private List<Dec> rows(final String cb, final String step) {
        final List<Dec> out = new ArrayList<>();
        for (final String l : lines) {
            if (l.contains("\"cb\":\"" + cb) && l.contains("\"step\":\"" + step)) {
                out.add(new Dec(l));
            }
        }
        return out;
    }

    private String written(final String cb) {
        return lines.stream().filter(l -> l.contains("\"cb\":\"" + cb) && l.contains("\"opts\"")).findFirst().orElse("");
    }

    /** Season of Loss: five pawprints, modes of one, two and three. */
    private Game season(final Function<V2Ask, List<Integer>> modes, final Script[] out) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Swamp", 5, p);
        for (final Player q : game.getPlayers()) {
            ready("Grizzly Bears", q);
            ready("Hill Giant", q);
            for (int i = 0; i < 8; i++) {
                addCardToZone("Swamp", q, ZoneType.Library);
            }
        }
        out[0] = cast(game, p, addCardToZone("Season of Loss", p, ZoneType.Hand),
                s -> s.on("chooseModeForAbility", null, modes));
        return game;
    }

    @Test
    public void aModeBudgetIsWrittenAndHeld() {
        final Script[] sc = new Script[1];
        final List<Integer> open = new ArrayList<>();
        season(a -> {
            open.addAll(a.open(List.of(2)).still);
            AssertJUnit.assertTrue("three and two", a.takes(List.of(2, 1), null));
            AssertJUnit.assertFalse("three and three", a.takes(List.of(2, 2), null));
            AssertJUnit.assertFalse("five threes", a.takes(List.of(2, 2, 2, 2, 2), null));
            AssertJUnit.assertTrue(a.takes(List.of(0, 0, 0, 0, 0), null));
            AssertJUnit.assertTrue(a.open(List.of(2, 1)).still.isEmpty());
            return List.of(2, 1);
        }, sc);
        final String line = written("chooseModeForAbility");
        AssertJUnit.assertTrue(line, line.contains("\"cond\":{\"budget\":{\"total\":5,\"w\":[1,2,3]}}"));
        AssertJUnit.assertEquals("after the three", List.of(0, 1), open);
    }

    /** Random and judged answers keep to the budget, and the judge walks each answer once. */
    @Test
    public void theInstrumentsKeepToTheBudget() {
        final Script[] sc = new Script[1];
        final boolean[] ran = {false};
        season(a -> {
            for (int seed = 0; seed < 200; seed++) {
                AssertJUnit.assertTrue(a.takes(new V2Answerer.Random(seed).answer(null, null, a, 0), null));
                AssertJUnit.assertTrue(a.takes(V2Judge.seeded(seed).pick(a), null));
            }
            final List<List<Integer>> all = V2Judge.answers(a);
            // the multisets of weights 1, 2 and 3 that sum to at most 5
            AssertJUnit.assertEquals(16, all.size());
            AssertJUnit.assertEquals(16, a.total(100));
            AssertJUnit.assertEquals(16, new java.util.HashSet<>(all).size());
            all.forEach(x -> AssertJUnit.assertTrue(a.takes(x, null)));
            ran[0] = true;
            return List.of();
        }, sc);
        AssertJUnit.assertTrue(ran[0]);
    }

    /** A fault leaves the heuristic's modes, within the budget. */
    @Test
    public void aFaultKeepsToTheBudget() {
        final Script[] sc = new Script[1];
        final Game game = season(a -> FAULT, sc);
        int sum = 0;
        for (forge.game.spellability.SpellAbility s = game.getStack().peekAbility(); s != null; s = s.getSubAbility()) {
            sum += s.hasParam("Pawprint") && s.getParent() != null ? Integer.parseInt(s.getParam("Pawprint")) : 0;
        }
        AssertJUnit.assertTrue("over the budget: " + sum, sum <= 5);
    }

    @Test
    public void theSourceHeadingsAreNoOptions() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card tender = ready("Burrenton Forge-Tender", p);
        final Card goblin = ready("Raging Goblin", oppOf(game));
        final Script sc = cast(game, p, tender, s -> s.on("chooseSingleEntityForEffect", null,
                a -> picks(a, e(goblin))));
        resolve(game);
        final String ask = written("chooseSingleEntityForEffect");
        AssertJUnit.assertTrue(sc.dump() + lines, ask.contains(e(goblin)) && !ask.contains("\"e\":-"));
        AssertJUnit.assertTrue(counters(game).keySet().stream().noneMatch(k -> k.startsWith("rowless")
                || k.startsWith("fault")));
    }

    private Script mimeoplasm(final int yes, final Game[] out) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Swamp", p);
        addCard("Forest", p);
        addCards("Island", 3, p);
        for (final String c : new String[] {"Grizzly Bears", "Hill Giant", "Raging Goblin"}) {
            addCardToZone(c, p, ZoneType.Graveyard);
        }
        final Card mimeo = addCardToZone("The Mimeoplasm", p, ZoneType.Hand);
        final Script sc = cast(game, p, mimeo, s -> s.on("confirm", null, a -> List.of(yes)));
        resolve(game);
        out[0] = game;
        return sc;
    }

    @Test
    public void anAllOrNoneChoiceIsNoneOrTheWholeCount() {
        final Game[] g = new Game[1];
        final Script yes = mimeoplasm(1, g);
        final List<Seen> two = yes.of("chooseCardsForEffect", null);
        AssertJUnit.assertTrue(yes.dump(), two.size() >= 1);
        AssertJUnit.assertEquals(yes.dump(), 2, two.get(0).min);
        AssertJUnit.assertEquals(2, two.get(0).max);
        AssertJUnit.assertEquals(2, seatOf(g[0]).getCardsIn(ZoneType.Exile).size());
        closeFrame();
        final Script no = mimeoplasm(0, g);
        AssertJUnit.assertTrue(no.dump(), no.of("chooseCardsForEffect", null).isEmpty());
        AssertJUnit.assertEquals(3, seatOf(g[0]).getCardsIn(ZoneType.Graveyard).stream()
                .filter(c -> !c.getName().equals("The Mimeoplasm")).count());
    }

    /** A recorded heuristic's answer is written as the same two asks, and is what it was. */
    @Test
    public void aRecordedAllOrNoneChoiceIsTwoAsks() {
        for (final int take : new int[] {0, 1, 2}) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            final List<Card> dead = new ArrayList<>();
            for (final String c : new String[] {"Grizzly Bears", "Hill Giant", "Raging Goblin"}) {
                dead.add(addCardToZone(c, p, ZoneType.Graveyard));
            }
            final Card mimeo = addCardToZone("The Mimeoplasm", p, ZoneType.Hand);
            frame(game);
            final forge.game.spellability.SpellAbility sa =
                    mimeo.getReplacementEffects().get(0).ensureAbility();
            final forge.game.card.CardCollection stock = new forge.game.card.CardCollection(dead.subList(0, take));
            final Iterable<Card> got = new V2Asks(p.getController(), null).chooseCardsForEffect(
                    new forge.game.card.CardCollection(dead), sa, 2, 2, true, () -> stock);
            AssertJUnit.assertSame(stock, got);
            final boolean set = !written("chooseCardsForEffect").isEmpty();
            AssertJUnit.assertEquals("asked whether, " + take, take != 1, !written("confirmAction").isEmpty());
            AssertJUnit.assertEquals("asked which, " + take, take == 2, set);
            closeFrame();
        }
    }

    /** "Up to two" stays any count: the scripts give the engine no least count for it. */
    @Test
    public void upToTwoMayBeOne() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Swamp", 4, p);
        addCards("Mountain", 4, p);
        addCard("Jeweled Lotus", p);
        final Card doom = addCard("Mount Doom", p);
        addCard("Fynn, the Fangbearer", p);
        addCard("Sword of the Animist", p);
        final Card bears = ready("Grizzly Bears", oppOf(game));
        ready("Hill Giant", oppOf(game));
        final Script sc = new Script().play(doom, "up to two");
        sc.on("chooseCardsForEffect", null, a -> picks(a, e(bears)));
        game.getAction().checkStaticAbilities();
        sit(game, p, sc);
        frame(game);
        round(game);
        resolve(game);
        final List<Seen> two = sc.of("chooseCardsForEffect", null);
        AssertJUnit.assertEquals(sc.dump(), 1, two.size());
        AssertJUnit.assertEquals(0, two.get(0).min);
        AssertJUnit.assertEquals(1, oppOf(game).getCreaturesInPlay().size());
    }

    // ------------------------------------------------------------------

    private Script flag(final String spell, final Game[] out, final Card[] s, final Function<V2Ask, List<Integer>> t) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player o = oppOf(game);
        addCards("Swamp", 3, p);
        addCards("Volcanic Island", 3, p);
        ready("Grizzly Bears", o);
        ready("Hill Giant", o);
        ready("Standard Bearer", o);
        s[0] = addCardToZone(spell, p, ZoneType.Hand);
        out[0] = game;
        return cast(game, p, s[0], x -> x.on("chooseTargetsFor", "target", t));
    }

    @Test
    public void oneOfSeveralTargetsIsAFlagbearerAndTheRestAreFree() {
        final Game[] g = new Game[1];
        final Card[] s = new Card[1];
        final Script sc = flag("Reckless Spite", g, s, a -> List.of(0));
        final List<Dec> t = rows("chooseTargetsFor", "target");
        AssertJUnit.assertEquals(sc.dump(), 2, t.size());
        AssertJUnit.assertTrue("the Flagbearer first", t.get(0).forced && t.get(0).line.contains("Standard Bearer"));
        AssertJUnit.assertEquals("then either of the others", 2, sc.of("chooseTargetsFor", null).get(0).opts.size());
        AssertJUnit.assertEquals("one invocation", t.get(0).call, t.get(1).call);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(g[0], s[0]));
        AssertJUnit.assertEquals(2, g[0].getStack().peekAbility().getTargets().size());
        closeFrame();
        // a divided amount: the Flagbearer and a player
        final Script el = flag("Electrolyze", g, s, a -> has(a.opts, "\"pi\":0") ? picks(a, "\"pi\":0") : List.of(0));
        AssertJUnit.assertEquals(el.dump(), ZoneType.Stack, zone(g[0], s[0]));
        AssertJUnit.assertEquals(el.dump(), 2, g[0].getStack().peekAbility().getTargets().size());
        closeFrame();
        final Script doom = flag("Doom Blade", g, s, a -> List.of(0));
        AssertJUnit.assertEquals(doom.dump(), 1, rows("chooseTargetsFor", "target").size());
    }

    /** With no other creature the Flagbearer is still a target that must be chosen: a player alone is refused. */
    @Test
    public void aLoneFlagbearerIsChosenBeforeAPlayer() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Volcanic Island", 3, p);
        final Card bearer = ready("Standard Bearer", oppOf(game));
        final Card s = addCardToZone("Electrolyze", p, ZoneType.Hand);
        final Script sc = cast(game, p, s, x -> x.on("chooseTargetsFor", "target", a -> List.of(0)));
        final Dec first = rows("chooseTargetsFor", "target").get(0);
        AssertJUnit.assertTrue(sc.dump(), first.forced && first.line.contains(e(bearer)) && first.min == 1);
        AssertJUnit.assertEquals(ZoneType.Stack, zone(game, s));
    }

    private Script forage(final boolean food, final int take, final Game[] out) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card f = ready("Thornvault Forager", p);
        if (food) {
            addCard("Golden Egg", p);
        }
        for (int i = 0; i < 4; i++) {
            addCardToZone("Forest", p, ZoneType.Graveyard);
        }
        final Script sc = new Script().play(f, "Forage");
        sc.on("getCostDecisionMaker", "CostForage.food", a -> take == 0 && a.min == 0 ? List.of() : List.of(0));
        sit(game, p, sc);
        frame(game);
        round(game);
        out[0] = game;
        return sc;
    }

    @Test
    public void forageBesideAFoodGoesBothWays() {
        final Game[] g = new Game[1];
        final Script none = forage(true, 0, g);
        AssertJUnit.assertEquals(none.dump(), 3, seatOf(g[0]).getCardsIn(ZoneType.Exile).size());
        AssertJUnit.assertEquals(1, seatOf(g[0]).getCardsIn(ZoneType.Battlefield).stream()
                .filter(c -> c.getName().equals("Golden Egg")).count());
        closeFrame();
        final Script egg = forage(true, 1, g);
        AssertJUnit.assertEquals(egg.dump(), 0, seatOf(g[0]).getCardsIn(ZoneType.Exile).size());
        closeFrame();
        final Script alone = forage(false, 0, g);
        AssertJUnit.assertTrue(alone.dump(), alone.of("getCostDecisionMaker", "CostForage.food").isEmpty());
        AssertJUnit.assertEquals(3, seatOf(g[0]).getCardsIn(ZoneType.Exile).size());
    }

    @Test
    public void convokeOffersColourlessOnlyWhereAGenericPartIsLeft() {
        for (final boolean generic : new boolean[] {false, true}) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCard("Plains", p);
            addCard("Savannah", p);
            addCards("Wastes", generic ? 1 : 0, p);
            final Card dog = ready("Watchwolf", p);
            final Card s = addCardToZone("March of the Multitudes", p, ZoneType.Hand);
            final Script sc = cast(game, p, s, x -> x.on("announce", null, a -> List.of(generic ? 1 : 0))
                    .on("chooseCardsForConvoke", null, a -> picks(a, e(dog))));
            final List<Seen> c = sc.of("chooseColorAllowColorless", null);
            AssertJUnit.assertEquals(sc.dump(), 1, c.size());
            AssertJUnit.assertEquals(sc.dump(), generic, has(c.get(0).opts, "\"sy\":\"C\""));
            AssertJUnit.assertEquals(sc.dump(), generic ? 3 : 2, c.get(0).opts.size());
            closeFrame();
        }
    }

    /** The cost an X unless-cost asks is a number: Logic Knot's X as it was announced. */
    @Test
    public void anUnlessCostNamesItsNumber() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player o = oppOf(game);
        addCards("Forest", 5, p);
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final Script sc = new Script().play(bears);
        sit(game, p, sc);
        frame(game);
        round(game);
        final Card knot = addCardToZone("Logic Knot", o, ZoneType.Hand);
        final forge.game.spellability.SpellAbility sa = knot.getFirstSpellAbility();
        sa.setActivatingPlayer(o);
        sa.setXManaCostPaid(2);
        sa.getTargets().add(game.getStack().peekAbility());
        game.getAction().moveToStack(knot, sa);
        game.getStack().addAndUnfreeze(sa);
        resolve(game);
        final List<Seen> pay = sc.of("payCostToPreventEffect", null);
        AssertJUnit.assertEquals(sc.dump(), 1, pay.size());
        AssertJUnit.assertEquals("[{\"num\":2}]", pay.get(0).need);
    }
}
