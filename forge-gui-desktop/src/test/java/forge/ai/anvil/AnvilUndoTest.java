package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.ai.AITest;
import forge.ai.AiCardMemory;
import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;

/**
 * Anvil's undo of an action (O-095): a game that has gone on from a mark is the marked game again after the undo,
 * in what the heuristic remembers, the random stream and the id counters as much as in the cards, and it then
 * plays what it played the first time.
 */
public class AnvilUndoTest extends AITest {

    private static String state(final Game game) {
        final StringBuilder sb = new StringBuilder();
        sb.append(game.getPhaseHandler().getTurn()).append(' ').append(game.getPhaseHandler().getPhase()).append('\n');
        for (final Player p : game.getPlayers()) {
            sb.append(p.getName()).append(" life=").append(p.getLife()).append('\n');
            for (final ZoneType z : new ZoneType[] { ZoneType.Hand, ZoneType.Library, ZoneType.Battlefield,
                    ZoneType.Graveyard, ZoneType.Exile }) {
                sb.append(' ').append(z).append(':');
                for (final Card c : p.getCardsIn(z)) {
                    sb.append(' ').append(c.getName()).append('#').append(c.getId()).append(c.isTapped() ? "T" : "");
                }
                sb.append('\n');
            }
        }
        sb.append("stack=").append(game.getStack().size()).append(" log=").append(game.getGameLog().size());
        return sb.toString();
    }

    private Game aGame() {
        final Game game = initAndCreateGame();
        for (final Player p : game.getPlayers()) {
            fillLibrary(p, 30);
            addCards("Mountain", 4, p);
            addCards("Raging Goblin", 2, p);
            addCardToZone("Shock", p, ZoneType.Hand);
            addCardToZone("Hill Giant", p, ZoneType.Hand);
        }
        return game;
    }

    private List<String> play(final Game game, final int phases) {
        final List<String> seen = new ArrayList<>();
        for (int i = 0; i < phases && !game.isGameOver(); i++) {
            gameLoopUntilNextPhase(game);
            seen.add(state(game));
        }
        return seen;
    }

    @Test
    public void anUndoneStretchOfPlayLeavesTheMarkedGameAndPlaysAgainTheSame() {
        final Game game = aGame();
        MyRandom.setRandom(new Random(7));
        play(game, 3);
        final Player ai = game.getPlayers().get(1);
        final AiCardMemory memory = ((PlayerControllerAi) ai.getController()).getAi().getCardMemory();

        final String before = state(game);
        final AnvilUndo.Mark mark = AnvilUndo.mark(game);
        AssertJUnit.assertNotNull(mark);
        final String statics = AnvilUndo.staticsText();
        final int remembered = memory.snapshotAll().values().stream().mapToInt(s -> s.size()).sum();

        final List<String> first = play(game, 12);
        for (final Card c : ai.getCardsIn(ZoneType.Library)) {
            memory.rememberCard(c, AiCardMemory.MemorySet.REVEALED_CARDS); // enough to grow the set's table
        }
        ai.shuffle(null);
        AssertJUnit.assertFalse("the game went on", before.equals(state(game)));
        AssertJUnit.assertFalse("the counters went on", statics.equals(AnvilUndo.staticsText()));

        AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));
        AssertJUnit.assertEquals(before, state(game));
        AssertJUnit.assertEquals(statics, AnvilUndo.staticsText());
        AssertJUnit.assertEquals(remembered, memory.snapshotAll().values().stream().mapToInt(s -> s.size()).sum());

        AssertJUnit.assertEquals("the same play from the same state", first, play(game, 12));
    }

    @Test
    public void aMarkServesMoreThanOneUndo() {
        final Game game = aGame();
        MyRandom.setRandom(new Random(11));
        play(game, 2);
        final String before = state(game);
        final AnvilUndo.Mark mark = AnvilUndo.mark(game);
        final List<String> first = play(game, 6);
        AssertJUnit.assertTrue(AnvilUndo.undo(mark));
        AssertJUnit.assertEquals(before, state(game));
        AssertJUnit.assertEquals(first, play(game, 6));
        AssertJUnit.assertTrue(AnvilUndo.undo(mark));
        AssertJUnit.assertEquals(before, state(game));
        AssertJUnit.assertEquals(first, play(game, 6));
    }

    // ---- what an Opus instance's review of the first proof found the undo to leave (12-17)

    @Test
    public void theIdCountersAreNamedBeforeAnyObjectOfTheirClassIsSeen() {
        final String statics = AnvilUndo.staticsText();
        for (final String name : new String[] { "Game.maxId", "SpellAbility.maxId", "SpellAbilityStackInstance.maxId",
                "Trigger.maxId", "StaticAbility.maxId", "ReplacementEffect.maxId", "CombatView.nextId" }) {
            AssertJUnit.assertTrue(name + " in " + statics, statics.contains(name + "="));
        }
    }

    @Test
    public void aStackEntryMadeAfterTheMarkGivesItsIdBack() throws Exception {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Mountain", 2, p);
        final Card shock = addCardToZone("Shock", p, ZoneType.Hand);
        final java.lang.reflect.Field maxId =
                forge.game.spellability.SpellAbilityStackInstance.class.getDeclaredField("maxId");
        maxId.setAccessible(true);
        final int before = maxId.getInt(null);
        final AnvilUndo.Mark mark = AnvilUndo.mark(game);
        final forge.game.spellability.SpellAbility sa = shock.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        sa.resetTargets();
        sa.getTargets().add(game.getPlayers().get(0));
        game.getStack().add(sa);
        AssertJUnit.assertTrue("a stack entry took an id", maxId.getInt(null) > before);
        AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));
        AssertJUnit.assertEquals(before, maxId.getInt(null));
        AssertJUnit.assertEquals(0, game.getStack().size());
    }

    @Test
    public void dividedAmountsAndTargetControllersGoBackWithTheTargets() throws Exception {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Player opp = game.getPlayers().get(0);
        final Card c = addCardToZone("Shock", p, ZoneType.Hand);
        final Card bear = addCard("Grizzly Bears", opp);
        final forge.game.spellability.SpellAbility sa = c.getFirstSpellAbility();
        sa.resetTargets();
        sa.getTargets().add(opp);
        sa.getTargets().addDividedAllocation(opp, 2);
        final java.lang.reflect.Field controllers =
                forge.game.spellability.TargetChoices.class.getDeclaredField("cardControllers");
        controllers.setAccessible(true);

        final AnvilUndo.Mark mark = AnvilUndo.mark(game);
        sa.getTargets().addDividedAllocation(opp, 5);
        sa.getTargets().add(bear);
        sa.getTargets().addDividedAllocation(bear, 1);
        AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));

        AssertJUnit.assertEquals(1, sa.getTargets().size());
        AssertJUnit.assertEquals(Integer.valueOf(2), sa.getTargets().getDividedValue(opp));
        AssertJUnit.assertNull(sa.getTargets().getDividedValue(bear));
        AssertJUnit.assertEquals(2, sa.getTargets().getTotalDividedValue());
        AssertJUnit.assertTrue(((java.util.Map<?, ?>) controllers.get(sa.getTargets())).isEmpty());
    }

    @Test
    public void aDisplayCardBuiltInsideAnUndoneStretchIsDroppedWithTheIdsItDrew() {
        // Card.getCardForUi keeps the display card of a paper card in a static map, and building one draws
        // ability ids. A view asks for it the first time a double-faced card moves. Kept across an undo it
        // would hold ids the rewound counters hand out again, and the game that goes on would not draw them
        // when it next needs the card (the two arms of the undo point's proof parted on this, 12-18).
        final Game game = initAndCreateGame();
        final Card c = addCard("Delver of Secrets", game.getPlayers().get(1));
        final Card held = addCard("Raging Goblin", game.getPlayers().get(1));
        final Card before = Card.getCardForUi(held.getPaperCard());
        final AnvilUndo.Mark mark = AnvilUndo.mark(game);
        final String statics = AnvilUndo.staticsText();
        final int built = Card.uiCardCount();
        Card.getCardForUi(c.getPaperCard());
        AssertJUnit.assertEquals("the display card was not built here; the case needs a card no test has shown",
                built + 1, Card.uiCardCount());
        AssertJUnit.assertFalse("building it drew no id", statics.equals(AnvilUndo.staticsText()));
        AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));
        AssertJUnit.assertEquals(statics, AnvilUndo.staticsText());
        AssertJUnit.assertSame("a display card built before the mark is kept", before,
                Card.getCardForUi(held.getPaperCard()));
        // the game that goes on builds it, and draws the ids the game never marked would
        Card.getCardForUi(c.getPaperCard());
        AssertJUnit.assertEquals(built + 1, Card.uiCardCount());
    }

    @Test
    public void aTextChangeHeldAtTheMarkOutlivesTheUndo() {
        final List<String> ends = new ArrayList<>();
        for (final boolean undo : new boolean[] { false, true }) {
            final Game game = initAndCreateGame();
            final Card c = addCard("Raging Goblin", game.getPlayers().get(1));
            c.addChangedTextColorWord("Red", "Blue", 1000L, 0);
            if (undo) {
                final AnvilUndo.Mark mark = AnvilUndo.mark(game);
                c.addChangedTextColorWord("Green", "White", 2000L, 0);
                AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));
                AssertJUnit.assertEquals("{Red=Blue}", String.valueOf(c.getChangedTextColorWords()));
            }
            // the game goes on: a third change comes, then the first one ends
            c.addChangedTextColorWord("Black", "Green", 3000L, 0);
            final String afterAdd = String.valueOf(new java.util.TreeMap<>(c.getChangedTextColorWords()));
            c.removeChangedTextColorWord(1000L, 0);
            ends.add(afterAdd + " then " + new java.util.TreeMap<>(c.getChangedTextColorWords()));
        }
        AssertJUnit.assertEquals("the undone game goes on as the game never marked", ends.get(0), ends.get(1));
    }

    @Test
    @SuppressWarnings("unchecked")
    public void aMapFilledByMergePastWhatPutAllowsGoesBackInItsTable() throws Exception {
        // HashMap.merge tests the table's limit before it adds and put after, so a map filled by merge holds 13
        // entries in a table of 16, where put has grown it to 32. The stack's count of repeating triggers is one.
        final Game game = initAndCreateGame();
        final java.lang.reflect.Field f = forge.game.zone.MagicStack.class.getDeclaredField("triggerRepeats");
        f.setAccessible(true);
        final java.util.Map<Integer, Integer> repeats = (java.util.Map<Integer, Integer>) f.get(game.getStack());
        final int[] ids = {50128, 50112, 50113, 50130, 50134, 50151, 50135, 50136, 50121, 50139, 50158, 50094, 50143};
        for (final int id : ids) {
            repeats.merge(id, 1, Integer::sum);
        }
        final String before = repeats.toString();
        final java.util.Map<Integer, Integer> byPut = new java.util.HashMap<>();
        for (final int id : ids) {
            byPut.put(id, 1);
        }
        AssertJUnit.assertFalse("the case is a real one: put gives another order", before.equals(byPut.toString()));
        final AnvilUndo.Mark mark = AnvilUndo.mark(game);
        for (int i = 0; i < 40; i++) {
            repeats.merge(60000 + i, 1, Integer::sum);
        }
        AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));
        AssertJUnit.assertEquals(before, repeats.toString());
        repeats.merge(50200, 1, Integer::sum); // and it grows where it would have: at the next entry
        final java.util.Map<Integer, Integer> played = new java.util.HashMap<>();
        for (final int id : ids) {
            played.merge(id, 1, Integer::sum);
        }
        played.merge(50200, 1, Integer::sum);
        AssertJUnit.assertEquals(played.toString(), repeats.toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    public void theTokenPinsOfAGameGoBackThoughTheirTableGrew() throws Exception {
        final Game game = initAndCreateGame();
        final java.lang.reflect.Field f = forge.game.card.token.TokenInfo.class.getDeclaredField("TOKEN_EDITION_PINS");
        f.setAccessible(true);
        final java.util.Map<Game, java.util.Map<String, String>> all =
                (java.util.Map<Game, java.util.Map<String, String>>) f.get(null);
        final java.util.Map<String, String> pins = new java.util.concurrent.ConcurrentHashMap<>();
        all.put(game, pins);
        for (int i = 0; i < 11; i++) {
            pins.put("token" + i, "SET" + i);
        }
        final String before = String.valueOf(forge.game.card.token.TokenInfo.snapshotPins(game));
        final AnvilUndo.Mark mark = AnvilUndo.mark(game);
        for (int i = 11; i < 200; i++) {
            pins.put("token" + i, "SET" + i); // the table grows, and does not shrink when it is emptied
        }
        pins.put("token3", "OTHER");
        AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));
        AssertJUnit.assertEquals(11, pins.size());
        AssertJUnit.assertEquals(before, String.valueOf(forge.game.card.token.TokenInfo.snapshotPins(game)));

        final Game fresh = initAndCreateGame(); // a game with no pins at its mark has none after the undo
        final AnvilUndo.Mark none = AnvilUndo.mark(fresh);
        final java.util.Map<String, String> made = new java.util.concurrent.ConcurrentHashMap<>();
        made.put("token", "SET");
        all.put(fresh, made);
        AssertJUnit.assertTrue(none.problems.toString(), AnvilUndo.undo(none));
        AssertJUnit.assertNull(forge.game.card.token.TokenInfo.snapshotPins(fresh));
    }

    @Test
    public void whatTheHeuristicCachedAfterTheMarkIsForgottenAndWhatItHeldAtTheMarkIsKept() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final int[] worked = new int[1];
        final java.util.function.Supplier<Integer> work = () -> ++worked[0];
        forge.ai.AiCache.clear();
        AssertJUnit.assertEquals(Integer.valueOf(1), forge.ai.AiCache.getCached("anvilTest", work, null, p, "held"));
        final AnvilUndo.Mark mark = AnvilUndo.mark(game);
        AssertJUnit.assertEquals(Integer.valueOf(2), forge.ai.AiCache.getCached("anvilTest", work, null, p, "after"));
        AssertJUnit.assertEquals(Integer.valueOf(2), forge.ai.AiCache.getCached("anvilTest", work, null, p, "after"));
        AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));
        // the entry of the undone stretch is gone, so the work is done again; the entry held at the mark answers
        AssertJUnit.assertEquals(Integer.valueOf(3), forge.ai.AiCache.getCached("anvilTest", work, null, p, "after"));
        AssertJUnit.assertEquals(Integer.valueOf(1), forge.ai.AiCache.getCached("anvilTest", work, null, p, "held"));
        // and a cache the heuristic cleared after the mark is the mark's again
        AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));
        forge.ai.AiCache.clear();
        AssertJUnit.assertTrue(mark.problems.toString(), AnvilUndo.undo(mark));
        AssertJUnit.assertEquals(Integer.valueOf(1), forge.ai.AiCache.getCached("anvilTest", work, null, p, "held"));
        forge.ai.AiCache.clear();
    }

    /** A cost keeps no copy of the battlefield or the graveyard past its payment: each copy holds the one before it,
     *  and a turn of a thousand sacrifices held them all (registry O-242). */
    @Test
    public void aPaidCostLetsGoOfTheStateItWasPaidIn() throws Exception {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        fillLibrary(p, 5);
        addCards("Swamp", 1, p);
        addCard("Raging Goblin", p);
        final Card rites = addCardToZone("Village Rites", p, ZoneType.Hand);
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN2, p);
        game.getAction().checkStateEffects(true);
        final forge.game.spellability.SpellAbility sa = rites.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        final forge.game.cost.CostSacrifice sac = sa.getPayCosts().getCostPartByType(forge.game.cost.CostSacrifice.class);
        final java.lang.reflect.Field f = forge.game.cost.CostPartWithList.class.getDeclaredField("table");
        f.setAccessible(true);
        final forge.game.card.CardZoneTable table = (forge.game.card.CardZoneTable) f.get(sac);
        sac.payAsDecided(p, forge.game.cost.PaymentDecision.card(p.getCreaturesInPlay()), sa, false);
        AssertJUnit.assertTrue(p.getCreaturesInPlay().isEmpty());
        AssertJUnit.assertFalse("the payment itself reads the copies", table.getLastStateBattlefield().isEmpty());
        sac.resetLists();
        AssertJUnit.assertTrue(table.getLastStateBattlefield().isEmpty());
        AssertJUnit.assertTrue(table.getLastStateGraveyard().isEmpty());
    }
}
