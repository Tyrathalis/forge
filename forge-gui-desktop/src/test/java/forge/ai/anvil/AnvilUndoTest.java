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
}
