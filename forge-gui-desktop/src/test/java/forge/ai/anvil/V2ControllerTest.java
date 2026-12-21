package forge.ai.anvil;

import java.util.ArrayList;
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

    /** Always the first option after the pass, or the one a test names. */
    private static final class First implements V2Answerer {
        int asked;
        int pick = 1;

        /** A whole answer in an ask's form: at priority the option named, elsewhere the first option alone. */
        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            asked++;
            return List.of(a.priority ? pick : 0);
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

        // the listing's mana test would close this cast (V2CheckTest); with it off the cast is offered, as an
        // option the test cannot tell of is
        V2Frame.SKIP.add("pay");
        final List<SpellAbility> chosen;
        try {
            chosen = c.chooseSpellAbilityToPlay();
        } finally {
            V2Frame.SKIP.remove("pay");
        }
        AssertJUnit.assertEquals("with no mana test the cast is offered", 1, chosen.size());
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

    /** A proof that throws at the nth callback of every marked action, or (at 0) refuses an action that stood. */
    private static final class ThrowAt implements V2Controller.Proof {
        final int at;
        int thrown;
        int undone;
        boolean clean = true;
        String stoodAs;
        String why;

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
        public boolean stood(final Game g, final Player p) {
            if (at != 0) {
                return false;
            }
            stoodAs = state(g) + " waiting=" + g.getTriggerHandler().getWaitingTriggerCount();
            return true;
        }

        @Override
        public void undone(final Game g, final Player p, final String option, final String why,
                final boolean injected, final boolean ok) {
            undone++;
            clean &= ok;
            this.why = why;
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

    /** The undo after everything an action can do has been done: a creature with a dies trigger is sacrificed as
     *  a cost, the ability goes on the stack, the engine takes the action whole, and it is refused all the same. */
    @Test
    public void anActionThatStoodWithASacrificePaidIsUndoneWhole() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCard("Spawning Pit", p);
        final Card traveler = addCard("Doomed Traveler", p);
        final First answerer = new First();
        final V2Controller c = seat(game, p, answerer);
        final ThrowAt proof = new ThrowAt(0);
        V2Controller.proof = proof;

        List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        if (!String.valueOf(chosen.get(0)).contains("charge counter on")) {
            answerer.pick = 2;
            answerer.asked = 0;
            chosen = c.chooseSpellAbilityToPlay();
        }
        AssertJUnit.assertTrue(String.valueOf(chosen.get(0)), String.valueOf(chosen.get(0)).contains("charge counter on"));
        final String before = state(game) + " waiting=" + game.getTriggerHandler().getWaitingTriggerCount();
        final String statics = AnvilUndo.staticsText();

        AssertJUnit.assertFalse("the action stood and was refused all the same", c.playChosenSpellAbility(chosen.get(0)));
        V2Controller.proof = null;
        AssertJUnit.assertNotNull("the engine took the action whole before it was refused", proof.stoodAs);
        AssertJUnit.assertTrue("the creature was sacrificed and the ability was on the stack:\n" + proof.stoodAs,
                proof.stoodAs.contains("stack=1") && !proof.stoodAs.equals(before)
                && game.getCardState(traveler).getZone().getZoneType() == ZoneType.Battlefield);
        AssertJUnit.assertEquals("injected at the end", proof.why);
        AssertJUnit.assertEquals(1, proof.undone);
        AssertJUnit.assertTrue("the undo wrote everything back", proof.clean);
        AssertJUnit.assertEquals(before, state(game) + " waiting=" + game.getTriggerHandler().getWaitingTriggerCount());
        AssertJUnit.assertEquals(statics, AnvilUndo.staticsText());
        AssertJUnit.assertSame(c, p.getController());
        // nothing of the sacrifice is left to fire: the stack stays empty and no Spirit comes
        game.getTriggerHandler().runWaitingTriggers();
        AssertJUnit.assertEquals(0, game.getStack().size());
        AssertJUnit.assertEquals(2, p.getCardsIn(ZoneType.Battlefield).size());
    }
    /** Gives an ask the fewest picks it allows, and keeps the range it was asked in. */
    private static final class Least implements V2Answerer {
        int min = -1;
        int max = -1;

        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            if (a.priority) {
                return List.of(0);
            }
            min = a.min;
            max = a.max;
            final List<Integer> out = new java.util.ArrayList<>();
            for (int i = 0; i < a.min; i++) {
                out.add(i);
            }
            return a.form.equals("number") ? List.of(a.lo) : a.form.equals("set") ? out : List.of(0);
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
            return "least";
        }

        @Override
        public Object save() {
            return null;
        }

        @Override
        public void restore(final Object saved) {
        }
    }

    /** The engine asks a person for exactly as many abilities as an effect names (an independent review's case,
     *  12-18: asked as "up to", the seat could answer none and the effect did nothing). */
    @Test
    public void aChoiceAmongAbilitiesIsAskedForExactlyItsNumber() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Card provisioner = addCardToZone("Tireless Provisioner", p, ZoneType.Battlefield);
        game.getAction().checkStateEffects(true);
        final Least least = new Least();
        final V2Controller c = seat(game, p, least);
        final forge.game.spellability.SpellAbility choice =
                forge.game.ability.AbilityFactory.getAbility(provisioner.getSVar("TrigTokenChoice"), provisioner);
        choice.setActivatingPlayer(p);
        final List<forge.game.spellability.SpellAbility> got = c.chooseSpellAbilitiesForEffect(
                new java.util.ArrayList<>(choice.getAdditionalAbilityList("Choices")), choice, "Choose", 1,
                java.util.Map.of());
        AssertJUnit.assertEquals("the least the seat may pick", 1, least.min);
        AssertJUnit.assertEquals(1, least.max);
        AssertJUnit.assertEquals(1, got.size());
    }

    /** Rule 602.2a, O-170: an ability activated from a hand names its card on the stack, and the engine posts no
     *  reveal, so the tracker shows the card to the seat that does not hold it. */
    @Test
    public void aCardWhoseAbilityIsActivatedFromAHandIsShownToTheOtherSeat() throws java.io.IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final int other = game.getRegisteredPlayers().indexOf(game.getPlayers().get(0));
        addCards("Mountain", 4, p);
        final Card gates = addCardToZone("Talon Gates of Madara", p, ZoneType.Hand);
        final java.io.File f = java.io.File.createTempFile("v2frame", ".zst");
        V2Frame.open(f.getPath());
        try {
            V2Frame.startGame(0, 1L, game, "test");
            final First answerer = new First();
            final V2Controller c = seat(game, p, answerer);
            List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
            if (chosen.get(0).isLandAbility()) {
                answerer.pick = 2;
                chosen = c.chooseSpellAbilityToPlay();
            }
            AssertJUnit.assertFalse("the ability, not the land play", chosen.get(0).isLandAbility());
            V2Frame.flush();
            AssertJUnit.assertFalse("a card in a hand is hidden from the other seat",
                    V2Frame.know(game).has(other, gates.getId()));
            AssertJUnit.assertTrue(c.playChosenSpellAbility(chosen.get(0)));
            AssertJUnit.assertEquals(1, game.getStack().size());
            AssertJUnit.assertEquals(ZoneType.Hand, game.getCardState(gates).getZone().getZoneType());
            V2Frame.flush();
            AssertJUnit.assertTrue("its ability is on the stack, so the other seat is shown the card",
                    V2Frame.know(game).has(other, gates.getId()));
        } finally {
            V2Frame.close();
            f.delete();
            new java.io.File(f.getPath().substring(0, f.getPath().length() - 4) + ".idx.jsonl").delete();
        }
    }

    /** An answerer that answers nothing: a fault with a reason, or a server that is lost. */
    private static class Silent implements V2Answerer {
        String fault;
        String lost;

        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            return null;
        }

        @Override
        public String fault() {
            return fault;
        }

        @Override
        public String lost() {
            return lost;
        }

        @Override
        public double[] logp() {
            return new double[0];
        }

        @Override
        public String by() {
            return "model";
        }

        @Override
        public String name() {
            return "silent";
        }

        @Override
        public Object save() {
            return null;
        }

        @Override
        public void restore(final Object saved) {
        }
    }

    /** Contracts 2.2.3: a priority ask the model does not answer takes the heuristic's own choice, once, where
     *  it is one of the options, and the game goes on. */
    @Test
    public void aPriorityAskThatFaultsTakesTheHeuristicsChoiceAndTheGameGoesOn() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Mountain", 4, p);
        addCardToZone("Hill Giant", p, ZoneType.Hand);
        final Silent silent = new Silent();
        silent.fault = "model_error";
        final V2Controller c = seat(game, p, silent);

        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertFalse("a fault voids nothing", game.isGameOver());
        AssertJUnit.assertSame("the seat's controller is the seat's again", c, p.getController());
        if (chosen != null) {
            AssertJUnit.assertEquals(1, chosen.size());
            AssertJUnit.assertTrue("what the heuristic chose is played as the seat's own option is",
                    c.playChosenSpellAbility(chosen.get(0)));
        }
    }

    /** The ruling of 12-19: a lost server voids the game, and no stock answer stands in for it. */
    @Test
    public void aLostServerVoidsTheGame() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Mountain", 4, p);
        addCardToZone("Hill Giant", p, ZoneType.Hand);
        final Silent silent = new Silent();
        final V2Controller c = seat(game, p, silent);
        // the loss falls in the ask itself
        final V2Answerer falls = new Silent() {
            @Override
            public List<Integer> answer(final Game g, final Player q, final V2Ask a, final long s) {
                lost = "deadline";
                return null;
            }
        };
        final V2Controller d = seat(game, p, falls);
        AssertJUnit.assertNull(d.chooseSpellAbilityToPlay());
        AssertJUnit.assertTrue(game.isGameOver());
        AssertJUnit.assertEquals("wire_void", game.getAnvilCapReason());
        AssertJUnit.assertNotNull(c);
    }

    /** Answers the priority ask with the first option, and comes to a fault or loses its server at the first
     *  ask inside the action. */
    private static final class Inside extends Silent {
        boolean lose;
        int inner;

        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            if (a.priority) {
                return List.of(1);
            }
            inner++;
            if (lose) {
                lost = "deadline";
            } else {
                fault = "model_error";
            }
            return null;
        }
    }

    private List<SpellAbility> offeredUnpayableCharm(final V2Controller c) {
        V2Frame.SKIP.add("pay");
        try {
            return c.chooseSpellAbilityToPlay();
        } finally {
            V2Frame.SKIP.remove("pay");
        }
    }

    /** The review of 12-19, G1: a fault at an ask inside an action that the engine then refuses. The stock
     *  answer is applied, the action is undone whole, and the game goes on. */
    @Test
    public void aFaultInsideAnActionThatIsThenUndoneLeavesTheGameAsItWas() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Mountain", 1, p);
        addCardToZone("Boros Charm", p, ZoneType.Hand);
        final Inside inside = new Inside();
        final V2Controller c = seat(game, p, inside);
        final List<SpellAbility> chosen = offeredUnpayableCharm(c);
        AssertJUnit.assertEquals(1, chosen.size());
        final String before = state(game);

        AssertJUnit.assertFalse("one land does not pay for the charm", c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals("the charm's modes were asked inside the action", 1, inside.inner);
        AssertJUnit.assertEquals(before, state(game));
        AssertJUnit.assertFalse("a fault voids nothing", game.isGameOver());
        // a refusal after a fault establishes no prefix (O-181): the charm stays open, and is closed whole, a
        // truncation, at its third refusal
        for (int n = 2; n <= 3; n++) {
            final List<SpellAbility> again = offeredUnpayableCharm(c);
            AssertJUnit.assertNotNull("refusal " + (n - 1) + " leaves the charm open", again);
            AssertJUnit.assertFalse(c.playChosenSpellAbility(again.get(0)));
            AssertJUnit.assertEquals(before, state(game));
        }
        AssertJUnit.assertNull(c.chooseSpellAbilityToPlay());
        AssertJUnit.assertFalse(game.isGameOver());
    }

    /** The review of 12-19, G1: the server is lost at an ask inside an action that the engine then refuses.
     *  The undo puts the action's whole state back, the game's own flags with it, and the game is void all the
     *  same at the seat's next ask. */
    @Test
    public void aServerLostInsideAnActionThatIsThenUndoneStillVoidsTheGame() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Mountain", 1, p);
        addCardToZone("Boros Charm", p, ZoneType.Hand);
        final Inside inside = new Inside();
        inside.lose = true;
        final V2Controller c = seat(game, p, inside);
        final List<SpellAbility> chosen = offeredUnpayableCharm(c);
        AssertJUnit.assertEquals(1, chosen.size());

        c.playChosenSpellAbility(chosen.get(0));
        AssertJUnit.assertEquals(1, inside.inner);
        System.out.println("after the undo: over=" + game.isGameOver() + " cap=" + game.getAnvilCapReason());
        AssertJUnit.assertNull(c.chooseSpellAbilityToPlay());
        AssertJUnit.assertTrue(game.isGameOver());
        AssertJUnit.assertEquals("wire_void", game.getAnvilCapReason());
    }

    /** The third chain of 12-19: a void game's frame ends on the ask it was lost in. The undo of the action the
     *  loss fell in, its events and what the heuristic answers on the way out are written nowhere, and the end
     *  counts the asks and events the frame holds. */
    @Test
    public void aVoidGamesFrameEndsOnTheAskItWasLostIn() throws java.io.IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCards("Mountain", 1, p);
        addCardToZone("Boros Charm", p, ZoneType.Hand);
        final Inside inside = new Inside();
        inside.lose = true;
        final V2Controller c = seat(game, p, inside);
        final java.io.File file = java.io.File.createTempFile("v2void", ".zst");
        final List<String> lines = new ArrayList<>();
        V2Frame.open(file.getPath());
        V2Frame.tap = new V2Frame.Tap() {
            @Override
            public void start(final String gameId) {
            }

            @Override
            public void wrote(final byte[] line) {
                lines.add(new String(line, java.nio.charset.StandardCharsets.UTF_8).trim());
            }

            @Override
            public void end() {
            }
        };
        V2Frame.startGame(0, 1L, game, "test");
        try {
            final List<SpellAbility> chosen = offeredUnpayableCharm(c);
            AssertJUnit.assertEquals(1, chosen.size());
            c.playChosenSpellAbility(chosen.get(0));
            AssertJUnit.assertEquals(1, inside.inner);
            AssertJUnit.assertNull(c.chooseSpellAbilityToPlay());
            AssertJUnit.assertEquals("wire_void", game.getAnvilCapReason());
            final String lostAsk = lines.get(lines.size() - 1);
            AssertJUnit.assertTrue("the frame ends on the ask the loss fell in: " + lines,
                    lostAsk.startsWith("{\"k\":\"dec\"") && lostAsk.contains("chooseModeForAbility"));
            final int written = lines.size();
            V2Frame.endGame(game, "crash", "wire_void", List.of(0, 1), -1, 1, 0L);
            AssertJUnit.assertEquals("nothing but the end is written after it", written + 1, lines.size());
            int decs = 0;
            int evs = 0;
            for (final String l : lines) {
                decs += l.startsWith("{\"k\":\"dec\"") ? 1 : 0;
                evs += l.startsWith("{\"k\":\"ev\"") ? 1 : 0;
            }
            final String end = lines.get(lines.size() - 1);
            AssertJUnit.assertTrue(end, end.startsWith("{\"k\":\"end\",\"cause\":\"crash\",\"reason\":\"wire_void\""));
            AssertJUnit.assertTrue(end, end.contains("\"n\":{\"asks\":" + decs + ","));
            AssertJUnit.assertTrue(end, end.contains(",\"events\":" + evs + ","));
            // the loss inside the undone action and the next ask's void are one void (version 6, point 13)
            final java.util.regex.Matcher m = java.util.regex.Pattern.compile("\"wire_void:[^\"]*\":(\\d+)").matcher(end);
            int kinds = 0;
            while (m.find()) {
                kinds++;
                AssertJUnit.assertEquals("the void is counted once: " + end, "1", m.group(1));
            }
            AssertJUnit.assertEquals("one kind of void: " + end, 1, kinds);
        } finally {
            V2Frame.close();
            V2Frame.tap = null;
            file.delete();
            new java.io.File(file.getPath().substring(0, file.getPath().length() - 4) + ".idx.jsonl").delete();
        }
    }

    /** Interface version 6, point 13: a throw aimed at a cost part lands once the part's ask is written and the
     *  seat has answered it, so a refusal inside a cost part follows its answer. The proof is told where it
     *  landed, and the undo puts the game back. */
    @Test
    public void anAimedThrowAtACostPartLandsAfterTheSeatsAnswer() throws java.io.IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCard("Viscera Seer", p);
        addCard("Grizzly Bears", p);
        final V2Controller c = seat(game, p, new First());
        final java.io.File file = java.io.File.createTempFile("v2aim", ".zst");
        final List<String> lines = new ArrayList<>();
        V2Frame.open(file.getPath());
        V2Frame.tap = new V2Frame.Tap() {
            @Override
            public void start(final String gameId) {
            }

            @Override
            public void wrote(final byte[] line) {
                lines.add(new String(line, java.nio.charset.StandardCharsets.UTF_8).trim());
            }

            @Override
            public void end() {
            }
        };
        V2Frame.startGame(0, 1L, game, "test");
        final List<String> planned = new ArrayList<>();
        final List<String> landed = new ArrayList<>();
        V2Controller.proof = new V2Controller.Proof() {
            @Override
            public void asked(final Game g, final Player pl, final boolean again) {
            }

            @Override
            public int marking(final Game g, final Player pl, final SpellAbility sa, final String option) {
                return MARK;
            }

            @Override
            public void marked(final Game g) {
            }

            @Override
            public int inject(final Game g, final int ordinal, final String callback, final boolean cancellable) {
                if (callback.startsWith("getCostDecisionMaker")) {
                    planned.add(callback + " at line " + lines.size());
                    return THROW;
                }
                return NONE;
            }

            @Override
            public void landed(final Game g, final String callback, final String answered) {
                landed.add(callback + " | " + answered);
            }

            @Override
            public boolean stood(final Game g, final Player pl) {
                return false;
            }

            @Override
            public void undone(final Game g, final Player pl, final String option, final String why,
                    final boolean injected, final boolean clean) {
                landed.add("undone " + injected + " " + clean + " " + why);
            }

            @Override
            public void committed(final Game g, final Player pl) {
            }
        };
        try {
            final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
            AssertJUnit.assertEquals(1, chosen.size());
            AssertJUnit.assertTrue(String.valueOf(chosen.get(0)), String.valueOf(chosen.get(0)).contains("Scry"));
            final String before = state(game);
            AssertJUnit.assertFalse("the throw refuses the activation", c.playChosenSpellAbility(chosen.get(0)));
            AssertJUnit.assertEquals("one throw, planned at the cost part's ask: " + planned, 1, planned.size());
            AssertJUnit.assertEquals(landed.toString(), 2, landed.size());
            AssertJUnit.assertTrue(landed.toString(), landed.get(0).endsWith(" | " + V2CostAsks.CB));
            AssertJUnit.assertTrue(landed.toString(), landed.get(1).startsWith("undone true true injected throw"));
            int ask = -1;
            for (int i = 0; i < lines.size(); i++) {
                if (lines.get(i).startsWith("{\"k\":\"dec\"") && lines.get(i).contains("getCostDecisionMaker")) {
                    ask = i;
                }
            }
            AssertJUnit.assertTrue("the cost part's ask is written: " + lines, ask >= 0);
            final String s = lines.get(ask).replaceAll("^\\{\"k\":\"dec\",\"s\":(\\d+),.*$", "$1");
            AssertJUnit.assertTrue("its answer follows it: " + lines.get(ask + 1),
                    lines.get(ask + 1).startsWith("{\"k\":\"ret\",\"s\":" + s + ","));
            final int at = Integer.parseInt(planned.get(0).replaceAll(".* at line ", ""));
            AssertJUnit.assertTrue("the throw is planned once the answer is written (line " + at + ", answer at "
                    + (ask + 1) + ")", at > ask + 1);
            boolean undo = false;
            for (int i = ask + 2; i < lines.size(); i++) {
                undo |= lines.get(i).startsWith("{\"k\":\"mark\",\"m\":\"undo\"");
            }
            AssertJUnit.assertTrue("the action is undone after the answer: " + lines, undo);
            AssertJUnit.assertEquals(before, state(game));
            AssertJUnit.assertEquals(2, p.getCardsIn(ZoneType.Battlefield).size());
        } finally {
            V2Controller.proof = null;
            V2Frame.close();
            V2Frame.tap = null;
            file.delete();
            new java.io.File(file.getPath().substring(0, file.getPath().length() - 4) + ".idx.jsonl").delete();
        }
    }

    /** Comes to a fault at every priority ask, and answers every other ask with its first option. */
    private static final class FaultAtPriority extends Silent {
        final List<String> inner = new ArrayList<>();

        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            if (a.priority) {
                fault = "model_error";
                return null;
            }
            fault = null;
            inner.add(a.cb);
            return List.of(0);
        }
    }

    /** The review of 12-19, F6: the heuristic deliberates with targets, and what it leaves on its pick is not
     *  what the seat plays. The pick is played down the seat's own path, where the engine clears an ability's
     *  targets before its target step (SpellAbility.setupTargets) and the step is answered as it is for any
     *  option of the seat's: at interface version 4 by the stock answer, with no ask (O-119). */
    @Test
    public void aStockPickAtPriorityIsPlayedDownTheSeatsOwnPath() {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        final Player opp = game.getPlayers().get(0);
        addCards("Mountain", 1, p);
        addCardToZone("Shock", p, ZoneType.Hand);
        final Card bears = addCard("Grizzly Bears", opp);
        final FaultAtPriority answerer = new FaultAtPriority();
        final V2Controller c = seat(game, p, answerer);

        // The heuristic draws on the game's random numbers and passes some of the time (2 runs in 6 at the pin
        // and at version 5 alike); a pass asks again, as the engine does at the seat's next priority.
        List<SpellAbility> chosen = null;
        for (int i = 0; i < 40 && chosen == null; i++) {
            chosen = c.chooseSpellAbilityToPlay();
        }
        AssertJUnit.assertNotNull("the heuristic shocks the bears in one of 40 priorities", chosen);
        final SpellAbility sa = chosen.get(0);
        AssertJUnit.assertTrue(sa.usesTargeting());
        sa.resetTargets();
        sa.getTargets().add(p);     // what a deliberation might leave: the seat's own face
        AssertJUnit.assertTrue(c.playChosenSpellAbility(sa));
        AssertJUnit.assertEquals(1, game.getStack().size());
        final SpellAbility onStack = game.getStack().peekAbility();
        AssertJUnit.assertEquals("one target, the one the seat's answer named", 1,
                com.google.common.collect.Iterables.size(onStack.getTargets()));
        AssertJUnit.assertFalse("a target left on the pick before the play is not the play's target",
                com.google.common.collect.Iterables.contains(onStack.getTargets(), p));
        AssertJUnit.assertNotNull(bears);
    }
}
