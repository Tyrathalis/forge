package forge.ai.anvil;

import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import forge.ai.AITest;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * v2's controller (O-096): the seat casts through the engine's own procedure under a mark, and an action the
 * engine refuses is undone in the callback that took the mark, so the game is the marked game again and the seat
 * is asked the same question without the refused continuation.
 */
public class V2ControllerTest extends AITest {

    /** Always the first option after the pass. */
    private static final class First implements V2Answerer {
        int asked;

        @Override
        public int one(final Game g, final Player p, final String callback, final int n, final boolean priority) {
            asked++;
            return 1;
        }

        @Override
        public double[] logp() {
            return new double[] {0.0};
        }

        @Override
        public String by() {
            return "model";
        }

        @Override
        public String name() {
            return "test";
        }

        @Override
        public Object save() {
            return asked;
        }

        @Override
        public void restore(final Object saved) {
            asked = (Integer) saved;
        }
    }

    private static String state(final Game game) {
        final StringBuilder sb = new StringBuilder();
        for (final Player p : game.getPlayers()) {
            sb.append(p.getName()).append(" life=").append(p.getLife()).append(" pool=")
                    .append(p.getManaPool().totalMana()).append('\n');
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

    private V2Controller seat(final Game game, final Player p, final V2Answerer answerer) {
        final V2Controller c = new V2Controller(game, p, p.getLobbyPlayer(), answerer);
        p.dangerouslySetController(c);
        return c;
    }

    @AfterMethod
    public void noProof() {
        V2Controller.proof = null;
    }

    @Test
    public void aCastThatCannotBePaidIsUndoneAndTheSeatIsAskedAgainWithoutIt() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Mountain", 2, p);
        addCardToZone("Hill Giant", p, ZoneType.Hand);
        final First answerer = new First();
        final V2Controller c = seat(game, p, answerer);

        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertEquals("the listing has no payability test, so the cast is offered", 1, chosen.size());
        final String before = state(game);
        final String statics = AnvilUndo.staticsText();

        AssertJUnit.assertFalse("two lands do not pay for a Hill Giant", c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals(before, state(game));
        AssertJUnit.assertEquals(statics, AnvilUndo.staticsText());
        AssertJUnit.assertSame("the seat's controller is the seat's again", c, p.getController());
        AssertJUnit.assertEquals("the answerer is as it was before the ask", 0, answerer.asked);

        AssertJUnit.assertNull("the refused cast is closed, so the seat passes", c.chooseSpellAbilityToPlay());
        AssertJUnit.assertEquals("an ask with the pass alone is not put to the answerer", 0, answerer.asked);
        AssertJUnit.assertEquals(before, state(game));
    }

    @Test
    public void aCastThatCanBePaidStands() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Mountain", 4, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        final V2Controller c = seat(game, p, new First());

        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertEquals(1, chosen.size());
        AssertJUnit.assertTrue(c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals(1, game.getStack().size());
        AssertJUnit.assertEquals(ZoneType.Stack, game.getCardState(giant).getZone().getZoneType());
        AssertJUnit.assertEquals(4, p.getCardsIn(ZoneType.Battlefield).stream().filter(Card::isTapped).count());
    }

    /** A proof that throws at the nth callback of every marked action. */
    private static final class ThrowAt implements V2Controller.Proof {
        final int at;
        int thrown;
        int undone;
        boolean clean = true;

        ThrowAt(final int at) {
            this.at = at;
        }

        @Override
        public void asked(final Game g, final Player p, final boolean again) {
        }

        @Override
        public int marking(final Game g, final Player p, final SpellAbility sa, final String option) {
            return MARK;
        }

        @Override
        public void marked(final Game g) {
        }

        @Override
        public int inject(final Game g, final int ordinal, final String callback, final boolean cancellable) {
            if (ordinal == at) {
                thrown++;
                return THROW;
            }
            return NONE;
        }

        @Override
        public void undone(final Game g, final Player p, final String option, final String why,
                final boolean injected, final boolean ok) {
            undone++;
            clean &= ok;
        }

        @Override
        public void committed(final Game g, final Player p) {
        }
    }

    @Test
    public void aThrowInsideAPayableCastIsUndoneAtEveryDepthItReaches() {
        int reached = 0;
        for (int at = 1; at <= 8; at++) {
            final Game game = initAndCreateGame();
            final Player p = game.getPlayers().get(1);
            addCards("Mountain", 4, p);
            addCardToZone("Hill Giant", p, ZoneType.Hand);
            final V2Controller c = seat(game, p, new First());
            final ThrowAt proof = new ThrowAt(at);
            V2Controller.proof = proof;

            final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
            final String before = state(game);
            final String statics = AnvilUndo.staticsText();
            final boolean played = c.playChosenSpellAbility(chosen.get(0));
            V2Controller.proof = null;
            if (proof.thrown == 0) {
                AssertJUnit.assertTrue("no callback " + at + " in this cast, so it stands", played);
                continue;
            }
            reached++;
            AssertJUnit.assertFalse("depth " + at, played);
            AssertJUnit.assertEquals("depth " + at, 1, proof.undone);
            AssertJUnit.assertTrue("depth " + at + ": the undo wrote everything back", proof.clean);
            AssertJUnit.assertEquals("depth " + at, before, state(game));
            AssertJUnit.assertEquals("depth " + at, statics, AnvilUndo.staticsText());
            AssertJUnit.assertSame(c, p.getController());
            AssertJUnit.assertNull("depth " + at + ": the refused cast is closed", c.chooseSpellAbilityToPlay());
        }
        AssertJUnit.assertTrue("a cast of a creature asks the seat something", reached > 0);
    }
}
