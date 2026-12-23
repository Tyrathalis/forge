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
 * Interface version 6, point 13 (registry O-192): where the undo point's aimed refusals land. A refusal the proof
 * plans at a step of the seat's own (a cost part, a payment) lands after the step's ask is written and answered. A
 * throw lands once the game has gone on from that answer, at the next callback the action reaches or at the
 * action's end; a cancel is the step's own result, given at the step's end. The proof aims at a cost part by the
 * name its asks are filed under, and is told where each refusal landed.
 *
 * The boards are the ones a review's checker reproduced the defects on: Viscera Seer's sacrifice with a creature
 * to choose, and Grizzly Bears cast from two lands that are not alike.
 */
public class V2AimedRefusalTest extends AITest {

    /** At priority the option named, elsewhere the first option alone. */
    private static final class First implements V2Answerer {
        int asked;

        @Override
        public List<Integer> answer(final Game g, final Player p, final V2Ask a, final long s) {
            asked++;
            return List.of(a.priority ? 1 : 0);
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

    /** The proof as the driver aims it (ForkUndoMeasure, -Danvil.v2.proof.at): the first callback of the open action
     *  whose name is the aimed one takes the plan, a cancel where the plan is one and the callback reads one, and a
     *  throw otherwise, and the plan is for a step that puts an ask (ASKED). With `anyStep` the plan is spent on the
     *  step whatever it asks, as a plan by depth is. */
    private final class Aimed implements V2Controller.Proof {
        final String name;
        final int plan;
        final Runnable atLanding;
        boolean anyStep;
        /** The callbacks of the aimed name passed before the plan is given. */
        int skip;
        /** Refuses an action that stood past a refusal that landed, as the driver does. */
        boolean refuseAtEnd;
        final List<String> refusals = new ArrayList<>();
        final List<String> injects = new ArrayList<>();
        /** The plans spent, when `anyStep`; and every plan given for a step that asks, spent or passed over. */
        final List<String> planned = new ArrayList<>();
        final List<String> given = new ArrayList<>();
        final List<String> passed = new ArrayList<>();
        final List<String> landed = new ArrayList<>();
        final List<String> undone = new ArrayList<>();
        /** The frame's lines when the refusal landed. */
        int linesAtLanding = -1;

        Aimed(final String name, final int plan, final Runnable atLanding) {
            this.name = name;
            this.plan = plan;
            this.atLanding = atLanding;
        }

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
            final int paren = callback.indexOf('(');
            final String n = paren < 0 ? callback : callback.substring(0, paren);
            injects.add(n + " cancellable=" + cancellable);
            if (!planned.isEmpty() || !landed.isEmpty() || !n.equals(name) || skip-- > 0) {
                return NONE;
            }
            final int mode = plan == CANCEL && cancellable ? CANCEL : THROW;
            if (anyStep) {
                planned.add((mode == CANCEL ? "cancel " : "throw ") + callback);
                return mode;
            }
            given.add((mode == CANCEL ? "cancel " : "throw ") + callback);
            return mode | ASKED;
        }

        @Override
        public void passed(final Game g, final String callback) {
            passed.add(callback);
        }

        @Override
        public void landed(final Game g, final int mode, final String callback, final String answered,
                final String at) {
            landed.add((mode == CANCEL ? "cancel " : "throw ") + callback + " | " + answered + " | " + at);
            linesAtLanding = lines.size();
            atLanding.run();
        }

        @Override
        public boolean stood(final Game g, final Player pl) {
            return refuseAtEnd && !landed.isEmpty();
        }

        @Override
        public void refusal(final String option, final String refusal) {
            refusals.add(refusal);
        }

        @Override
        public void undone(final Game g, final Player pl, final String option, final String why,
                final boolean injected, final boolean clean) {
            undone.add(injected + " " + clean + " " + why);
        }

        @Override
        public void committed(final Game g, final Player pl) {
        }
    }

    private final List<String> lines = new ArrayList<>();
    private java.io.File file;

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

    private V2Controller seat(final Game game, final Player p) throws java.io.IOException {
        final V2Controller c = new V2Controller(game, p, p.getLobbyPlayer(), new First());
        p.dangerouslySetController(c);
        file = java.io.File.createTempFile("v2aimed", ".zst");
        lines.clear();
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
        return c;
    }

    @AfterMethod
    public void shut() {
        V2Controller.proof = null;
        V2Frame.close();
        V2Frame.tap = null;
        if (file != null) {
            file.delete();
            new java.io.File(file.getPath().substring(0, file.getPath().length() - 4) + ".idx.jsonl").delete();
            file = null;
        }
    }

    /** The first ask of `callback` among the frame's first `upto` lines, as the index of its `dec`, with its `ret`
     *  required on the next line; -1 where none is written there. */
    private int answeredAsk(final String callback, final int upto) {
        for (int i = 0; i < Math.min(upto, lines.size()); i++) {
            if (lines.get(i).startsWith("{\"k\":\"dec\"") && lines.get(i).contains("\"" + callback + "(")) {
                final String s = lines.get(i).replaceAll("^\\{\"k\":\"dec\",\"s\":(\\d+),.*$", "$1");
                AssertJUnit.assertTrue("the ask's answer follows it: " + lines, i + 1 < upto
                        && lines.get(i + 1).startsWith("{\"k\":\"ret\",\"s\":" + s + ","));
                return i;
            }
        }
        return -1;
    }

    private boolean undoAfter(final int from) {
        for (int i = Math.max(0, from); i < lines.size(); i++) {
            if (lines.get(i).startsWith("{\"k\":\"mark\",\"m\":\"undo\"")) {
                return true;
            }
        }
        return false;
    }

    private static int creatures(final Player p) {
        int n = 0;
        for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
            n += c.isCreature() ? 1 : 0;
        }
        return n;
    }

    private static int tapped(final Player p) {
        int n = 0;
        for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
            n += c.isTapped() ? 1 : 0;
        }
        return n;
    }

    /** Viscera Seer with a second creature: the sacrifice is a choice, so the cost part puts an ask. */
    private Aimed seer(final int plan, final int[] creaturesAtLanding) throws java.io.IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCard("Viscera Seer", p);
        addCard("Grizzly Bears", p);
        final V2Controller c = seat(game, p);
        final Aimed proof = new Aimed("getCostDecisionMaker", plan, () -> creaturesAtLanding[0] = creatures(p));
        V2Controller.proof = proof;
        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertEquals(1, chosen.size());
        AssertJUnit.assertTrue(String.valueOf(chosen.get(0)), String.valueOf(chosen.get(0)).contains("Scry"));
        final String before = state(game);
        AssertJUnit.assertFalse("the refusal undoes the activation", c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals("the undo puts the game back", before, state(game));
        AssertJUnit.assertEquals(2, creatures(p));
        return proof;
    }

    /** Grizzly Bears from a Forest and a Mountain: the lands are not alike, so the payment's first ask is a choice. */
    private Aimed bears(final int plan, final int[] tappedAtLanding) throws java.io.IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCard("Forest", p);
        addCard("Mountain", p);
        addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final V2Controller c = seat(game, p);
        final Aimed proof = new Aimed("payManaCost", plan, () -> tappedAtLanding[0] = tapped(p));
        V2Controller.proof = proof;
        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertEquals(1, chosen.size());
        final String before = state(game);
        AssertJUnit.assertFalse("the refusal undoes the cast", c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals("the undo puts the game back", before, state(game));
        AssertJUnit.assertEquals(0, tapped(p));
        return proof;
    }

    /** Defects 2 and 3: a throw aimed at a cost part by the name its asks are filed under is planned at the part's
     *  opening, and lands when the engine has taken the seat's answer: the creature is sacrificed. The engine's
     *  next callback is the ability's mana part, which is nothing to pay and the heuristic's to decide. */
    @Test
    public void aThrowAimedAtACostPartLandsOnceTheEngineHasPaidThePart() throws java.io.IOException {
        final int[] left = {-1};
        final Aimed proof = seer(V2Controller.Proof.THROW, left);
        AssertJUnit.assertEquals("the proof's name meets the part's opening, where a cancel can be read: "
                + proof.injects, "getCostDecisionMaker cancellable=true", proof.injects.get(0));
        AssertJUnit.assertEquals(proof.given.toString(), List.of("throw " + V2CostAsks.CB), proof.given);
        AssertJUnit.assertEquals(proof.landed.toString(), List.of("throw " + V2CostAsks.CB + " | " + V2CostAsks.CB
                + " | cost:CostPartMana()"), proof.landed);
        AssertJUnit.assertEquals("the sacrifice was paid when the throw landed", 1, left[0]);
        final int ask = answeredAsk("getCostDecisionMaker", proof.linesAtLanding);
        AssertJUnit.assertTrue("the cost part's ask and answer are written before the throw lands: " + lines, ask >= 0);
        AssertJUnit.assertTrue("the action is undone after it: " + lines, undoAfter(proof.linesAtLanding));
        AssertJUnit.assertEquals(proof.undone.toString(), 1, proof.undone.size());
        AssertJUnit.assertTrue(proof.undone.toString(), proof.undone.get(0).startsWith("true true injected throw"));
    }

    /** Defects 1 and 3: a cancel aimed at a cost part is the part declined, and it is given once the part's ask is
     *  written and answered. Before the fix the proof's name never met a callback that reads a cancel. */
    @Test
    public void aCancelAimedAtACostPartLandsAfterItsAskIsAnswered() throws java.io.IOException {
        final int[] left = {-1};
        final Aimed proof = seer(V2Controller.Proof.CANCEL, left);
        AssertJUnit.assertEquals(proof.given.toString(), List.of("cancel " + V2CostAsks.CB), proof.given);
        AssertJUnit.assertEquals(proof.landed.toString(), List.of("cancel " + V2CostAsks.CB + " | " + V2CostAsks.CB
                + " | the step's end"), proof.landed);
        AssertJUnit.assertEquals("a declined part is not paid", 2, left[0]);
        final int ask = answeredAsk("getCostDecisionMaker", proof.linesAtLanding);
        AssertJUnit.assertTrue("the cost part's ask and answer are written before the cancel: " + lines, ask >= 0);
        AssertJUnit.assertTrue("the action is undone after it: " + lines, undoAfter(proof.linesAtLanding));
        AssertJUnit.assertEquals(proof.undone.toString(), 1, proof.undone.size());
        AssertJUnit.assertTrue(proof.undone.toString(), proof.undone.get(0).startsWith("true true "));
    }

    /** A cancel at a mana ability's cost refuses the activation alone: the payment asks for another source and the
     *  cast stands, so the driver refuses it at its end. No replay follows that path, since the land taps when it is
     *  picked again, and the refusal excludes nothing. */
    @Test
    public void aCancelThePaymentWentOnFromExcludesNoPrefix() throws java.io.IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCard("Forest", p);
        addCard("Mountain", p);
        addCard("Taiga", p);
        addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        final V2Controller c = seat(game, p);
        final Aimed proof = new Aimed("getCostDecisionMaker", V2Controller.Proof.CANCEL, () -> { });
        proof.anyStep = true;
        proof.skip = 1;             // the spell's own mana part; the next is the first land's tap
        proof.refuseAtEnd = true;
        V2Controller.proof = proof;
        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertEquals(1, chosen.size());
        AssertJUnit.assertFalse(c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals(proof.landed.toString(), 1, proof.landed.size());
        AssertJUnit.assertTrue("the payment dropped the pick and went on: " + lines,
                lines.stream().anyMatch(l -> l.contains("activation_refused")));
        AssertJUnit.assertTrue(proof.undone.toString(), proof.undone.get(0).endsWith("injected at the end"));
        AssertJUnit.assertEquals(List.of(V2Excl.UNATTRIBUTED), proof.refusals);
    }

    /** Defect 1: a cancel aimed at a payment is the payment given up, and it is given after the payment's asks are
     *  written and answered, where it returned before the first of them. */
    @Test
    public void aCancelAimedAtAPaymentLandsAfterItsSourcesAreAsked() throws java.io.IOException {
        final int[] tappedThen = {-1};
        final Aimed proof = bears(V2Controller.Proof.CANCEL, tappedThen);
        AssertJUnit.assertEquals(proof.given.toString(), List.of("cancel " + V2Pay.CB), proof.given);
        AssertJUnit.assertEquals(proof.landed.toString(), List.of("cancel " + V2Pay.CB + " | " + V2Pay.CB
                + " | the step's end"), proof.landed);
        final int ask = answeredAsk("payManaCost", proof.linesAtLanding);
        AssertJUnit.assertTrue("a source ask and its answer are written before the cancel: " + lines, ask >= 0);
        AssertJUnit.assertEquals("both lands were tapped when the payment was given up", 2, tappedThen[0]);
        AssertJUnit.assertTrue("the action is undone after it: " + lines, undoAfter(proof.linesAtLanding));
        AssertJUnit.assertEquals(proof.undone.toString(), 1, proof.undone.size());
        AssertJUnit.assertTrue(proof.undone.toString(), proof.undone.get(0).startsWith("true true "));
    }

    /** Defect 2: a throw aimed at a payment lands at the payment's next ask, when the source the seat chose is
     *  tapped, where it landed between the answer and the tap. */
    @Test
    public void aThrowAimedAtAPaymentLandsOnceTheChosenSourceIsTapped() throws java.io.IOException {
        final int[] tappedThen = {-1};
        final Aimed proof = bears(V2Controller.Proof.THROW, tappedThen);
        AssertJUnit.assertEquals(proof.given.toString(), List.of("throw " + V2Pay.CB), proof.given);
        AssertJUnit.assertEquals(proof.landed.toString(), List.of("throw " + V2Pay.CB + " | " + V2Pay.CB + " | "
                + V2Pay.CB), proof.landed);
        AssertJUnit.assertEquals("the first source was tapped when the throw landed", 1, tappedThen[0]);
        final int ask = answeredAsk("payManaCost", proof.linesAtLanding);
        AssertJUnit.assertTrue("a source ask and its answer are written before the throw: " + lines, ask >= 0);
        AssertJUnit.assertTrue("the action is undone after it: " + lines, undoAfter(proof.linesAtLanding));
        AssertJUnit.assertEquals(proof.undone.toString(), 1, proof.undone.size());
        AssertJUnit.assertTrue(proof.undone.toString(), proof.undone.get(0).startsWith("true true injected throw"));
    }

    /** A throw whose answer is the last thing the action asks lands at the action's end, with the cost paid and
     *  the spell on the stack: Llanowar Elves from one Forest, whose one source ask is forced and still written. */
    @Test
    public void aThrowAfterTheLastAnswerLandsAtTheActionsEnd() throws java.io.IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCard("Forest", p);
        addCardToZone("Llanowar Elves", p, ZoneType.Hand);
        final V2Controller c = seat(game, p);
        final int[] then = {-1, -1};
        final Aimed proof = new Aimed("payManaCost", V2Controller.Proof.THROW, () -> {
            then[0] = tapped(p);
            then[1] = game.getStack().size();
        });
        V2Controller.proof = proof;
        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertEquals(1, chosen.size());
        final String before = state(game);
        AssertJUnit.assertFalse(c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals(before, state(game));
        AssertJUnit.assertEquals(proof.landed.toString(), List.of("throw " + V2Pay.CB + " | " + V2Pay.CB
                + " | the action's end"), proof.landed);
        AssertJUnit.assertEquals("the Forest was tapped", 1, then[0]);
        AssertJUnit.assertEquals("the spell was on the stack", 1, then[1]);
        AssertJUnit.assertTrue(answeredAsk("payManaCost", proof.linesAtLanding) >= 0);
        AssertJUnit.assertEquals(proof.undone.toString(), 1, proof.undone.size());
        AssertJUnit.assertTrue(proof.undone.toString(), proof.undone.get(0).startsWith("true true injected throw"));
    }

    /** A step that puts no ask has no answer to land after: Sakura-Tribe Elder sacrifices itself, which is no
     *  choice and no ask. A throw planned there lands at the step's end, and the proof is told that no ask came
     *  before it, so the report counts it apart from the refusals that followed an answer. */
    @Test
    public void aThrowAtACostPartThatPutsNoAskIsRecordedAsFollowingNone() throws java.io.IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCard("Sakura-Tribe Elder", p);
        final V2Controller c = seat(game, p);
        final Aimed proof = new Aimed("getCostDecisionMaker", V2Controller.Proof.THROW, () -> { });
        proof.anyStep = true;
        V2Controller.proof = proof;
        final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
        AssertJUnit.assertEquals(1, chosen.size());
        final String before = state(game);
        AssertJUnit.assertFalse(c.playChosenSpellAbility(chosen.get(0)));
        AssertJUnit.assertEquals(before, state(game));
        AssertJUnit.assertEquals(proof.landed.toString(), List.of("throw " + V2CostAsks.CB + " | null | the step's end"),
                proof.landed);
        AssertJUnit.assertEquals("no ask of the cost part is in the frame: " + lines, -1,
                answeredAsk("getCostDecisionMaker", lines.size()));
    }

    /** An aimed plan is for a step that puts an ask, and is not spent on one that puts none: most cost parts ask
     *  nothing, a tap or a sacrifice of the card itself, and a plan spent there follows no answer. Sakura-Tribe
     *  Elder's own sacrifice is passed over, the activation stands, and the proof is told and asked again. */
    @Test
    public void anAimedPlanIsNotSpentOnAStepThatPutsNoAsk() throws java.io.IOException {
        final Game game = initAndCreateGame();
        final Player p = game.getPlayers().get(1);
        addCard("Sakura-Tribe Elder", p);
        final V2Controller c = seat(game, p);
        for (final int plan : new int[] {V2Controller.Proof.THROW, V2Controller.Proof.CANCEL}) {
            final Aimed proof = new Aimed("getCostDecisionMaker", plan, () -> { });
            V2Controller.proof = proof;
            final List<SpellAbility> chosen = c.chooseSpellAbilityToPlay();
            AssertJUnit.assertEquals(1, chosen.size());
            final String option = String.valueOf(chosen.get(0));
            if (plan == V2Controller.Proof.CANCEL) {
                AssertJUnit.assertTrue("the plan was given at the part's opening: " + proof.given
                        + " for " + option, c.playChosenSpellAbility(chosen.get(0)));
                AssertJUnit.assertEquals("the Elder is sacrificed: the activation stood", 0, creatures(p));
            } else {
                // the throw is tried first, on the same board, with the proof refusing the action at its end so
                // that the board is there again for the cancel
                AssertJUnit.assertTrue(c.playChosenSpellAbility(chosen.get(0)));
                AssertJUnit.assertEquals(0, creatures(p));
                addCard("Sakura-Tribe Elder", p);
            }
            AssertJUnit.assertFalse("a plan was given: " + proof.injects, proof.given.isEmpty());
            AssertJUnit.assertEquals("the proof is told of each plan passed over, so it holds none as injected",
                    proof.given.size(), proof.passed.size());
            AssertJUnit.assertEquals("and nothing landed", List.of(), proof.landed);
            AssertJUnit.assertEquals("and nothing was undone", List.of(), proof.undone);
        }
    }

    /** The proof's record says where each refusal landed, in the keys scripts/b1_ctl_proof_report.py counts: a
     *  refusal that followed no ask is never counted among those after the model's answer. */
    @Test
    public void theProofsRecordNamesWhereARefusalLanded() {
        final int thrown = V2Controller.Proof.THROW;
        final int cancel = V2Controller.Proof.CANCEL;
        AssertJUnit.assertEquals(List.of("after " + V2CostAsks.CB, "landed at the action's end"),
                V2Controller.Proof.landing(thrown, V2CostAsks.CB, true, V2CostAsks.CB, "the action's end"));
        AssertJUnit.assertEquals(List.of("after " + V2Pay.CB, "landed at payManaCost"),
                V2Controller.Proof.landing(thrown, V2Pay.CB, true, V2Pay.CB, V2Pay.CB));
        AssertJUnit.assertEquals(List.of("cancel after " + V2Pay.CB),
                V2Controller.Proof.landing(cancel, V2Pay.CB, true, V2Pay.CB, "the step's end"));
        AssertJUnit.assertEquals(List.of("no ask before throw " + V2CostAsks.CB),
                V2Controller.Proof.landing(thrown, V2CostAsks.CB, true, null, "the step's end"));
        AssertJUnit.assertEquals(List.of("no ask before cancel " + V2CostAsks.CB),
                V2Controller.Proof.landing(cancel, V2CostAsks.CB, true, null, "the step's end"));
        AssertJUnit.assertEquals("a refusal at a callback the heuristic answers has no landing", List.of(),
                V2Controller.Proof.landing(thrown, "chooseSingleEntity(x)", false, null, null));
    }
}
