package forge.ai.anvil;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.Test;

import com.google.common.collect.ArrayListMultimap;

import forge.StaticData;
import forge.ai.AITest;
import forge.card.ICardFace;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardFactory;
import forge.game.combat.Combat;
import forge.game.cost.Cost;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;
import forge.util.collect.FCollection;

/**
 * The recorded heuristic seat asked as the served seat is (interface version 7, points 5 to 8 and 14): what the
 * frame holds of an action, an attack and a block, and that the game is the one the heuristic plays unrecorded.
 */
public class V2ReplayTest extends AITest {
    private final List<String> lines = new ArrayList<>();
    private File file;

    private void open(final Game game) throws IOException {
        file = File.createTempFile("v2replay", ".zst");
        lines.clear();
        V2Frame.open(file.getPath());
        V2Frame.tap = new V2Frame.Tap() {
            @Override
            public void start(final String gameId) {
            }

            @Override
            public void wrote(final byte[] line) {
                lines.add(new String(line, StandardCharsets.UTF_8).trim());
            }

            @Override
            public void end() {
            }
        };
        V2Frame.startGame(0, 1L, game, "test");
    }

    @AfterMethod
    public void close() {
        V2Frame.close();
        V2Frame.tap = null;
        if (file != null) {
            file.delete();
            new File(file.getPath().substring(0, file.getPath().length() - 4) + ".idx.jsonl").delete();
            file = null;
        }
    }

    private List<String> of(final String... parts) {
        final List<String> out = new ArrayList<>();
        for (final String l : lines) {
            boolean all = true;
            for (final String p : parts) {
                all &= l.contains(p);
            }
            if (all) {
                out.add(l);
            }
        }
        return out;
    }

    private static V2Recorder seat(final Game game, final Player p) {
        final V2Recorder rec = new V2Recorder(game, p, p.getLobbyPlayer());
        p.dangerouslySetController(rec);
        return rec;
    }

    private static String state(final Game game) {
        final StringBuilder sb = new StringBuilder("rng " + MyRandom.callCount() + " " + AnvilUndo.staticsText());
        for (final Card c : game.getCardsInGame()) {
            sb.append('\n').append(c.getId()).append(c.getName()).append(c.getZone()).append(c.isTapped());
        }
        return sb.append(game.getStack()).toString();
    }

    /** A spell as the heuristic hands it to be played: its target picked. */
    private static SpellAbility aimed(final Card host, final Card at) {
        final SpellAbility sa = host.getFirstSpellAbility();
        sa.setActivatingPlayer(host.getController());
        sa.resetTargets();
        sa.getTargets().add(at);
        return sa;
    }

    private Game board(final Player[] seats) {
        final Game game = initAndCreateGame();
        seats[0] = game.getPlayers().get(0);
        seats[1] = game.getPlayers().get(1);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN2, seats[1]);
        return game;
    }

    /** A removal spell: the payment and the target are asked, and the game is left where the heuristic leaves it. */
    @Test
    public void anActionIsAskedAsTheServedSeatIs() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        addCards("Swamp", 3, s[1]);
        final Card bear = addCard("Grizzly Bears", s[0]);
        final Card dragon = addCard("Shivan Dragon", s[0]);
        final Card blade = addCardToZone("Doom Blade", s[1], ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = seat(game, s[1]);
        open(game);

        rec.playChosenSpellAbility(aimed(blade, dragon));

        AssertJUnit.assertSame("the seat is its own again", rec, s[1].getController());
        AssertJUnit.assertEquals(1, game.getStack().size());
        final List<String> pays = of("\"cb\":\"payManaCost(");
        AssertJUnit.assertEquals(lines.toString(), 2, pays.size());
        AssertJUnit.assertTrue(pays.get(0), pays.get(0).contains("\"need\":"));
        final List<String> aims = of("\"cb\":\"chooseTargetsFor(");
        AssertJUnit.assertEquals(1, aims.size());
        AssertJUnit.assertTrue(aims.get(0), aims.get(0).contains("{\"e\":" + bear.getId() + "}")
                && aims.get(0).contains("{\"e\":" + dragon.getId() + "}"));
        final List<String> marks = of("\"m\":\"replay\"");
        AssertJUnit.assertEquals(lines.toString(), 1, marks.size());
        AssertJUnit.assertTrue(marks.get(0), marks.get(0).contains(",\"from\":0,"));
        AssertJUnit.assertEquals("a cast is written once", 1, of("\"kind\":\"SpellAbilityCast\"").size());
        AssertJUnit.assertEquals(1, of("\"m\":\"commit\"").size());
        long s0 = 0;
        for (final String l : of("\"k\":\"dec\"")) {
            AssertJUnit.assertTrue("the places count on: " + l, l.contains("\"s\":" + s0++ + ","));
        }
    }

    /** The same play with and without the replay: the board, the random stream and the counters are one. */
    @Test
    public void theReplayLeavesNothingBehind() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        addCards("Swamp", 3, s[1]);
        final Card dragon = addCard("Shivan Dragon", s[0]);
        final Card blade = addCardToZone("Doom Blade", s[1], ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = seat(game, s[1]);
        final SpellAbility sa = aimed(blade, dragon);
        final AnvilUndo.Mark mark = AnvilUndo.mark(game, sa);
        rec.playChosenSpellAbility(sa);
        AssertJUnit.assertEquals(1, game.getStack().size());
        final String plain = state(game);
        AssertJUnit.assertTrue(AnvilUndo.undo(mark));

        open(game);
        rec.playChosenSpellAbility(sa);
        AssertJUnit.assertEquals(lines.toString(), 1, of("\"m\":\"replay\"").size());
        AssertJUnit.assertEquals(plain, state(game));
    }

    /** An attack's ask shows the board before it: no attacker is in the observation, and no creature is tapped. */
    @Test
    public void anAttacksAskDoesNotShowItsAnswer() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        final Card dragon = addCard("Shivan Dragon", s[1]);
        dragon.setSickness(false);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, s[1]);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = seat(game, s[1]);
        final Combat combat = new Combat(s[1]);
        game.getPhaseHandler().setCombat(combat);
        open(game);
        rec.declareAttackers(s[1], combat);
        AssertJUnit.assertTrue("it attacks", combat.isAttacking(dragon));
        final List<String> asks = of("\"cb\":\"declareAttackers(");
        AssertJUnit.assertEquals(lines.toString(), 1, asks.size());
        AssertJUnit.assertFalse(asks.get(0), asks.get(0).contains("\"atk\""));
        AssertJUnit.assertEquals(1, of("\"m\":\"replay\"", "\"from\":0").size());
    }

    /** Two blockers beside one another: neither ask shows the block, the most is the creature's own, and the
     *  second creature's ask is put after the first's answer stands. */
    @Test
    public void eachBlockersAskIsReadFromTheBlockSoFar() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        final Card wurm = addCard("Craw Wurm", s[0]);
        final Card one = addCard("Shivan Dragon", s[1]);
        final Card two = addCard("Air Elemental", s[1]);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, s[0]);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = seat(game, s[1]);
        final Combat combat = new Combat(s[0]);
        combat.addAttacker(wurm, s[1]);
        game.getPhaseHandler().setCombat(combat);
        s[1].setLife(5, null);
        open(game);
        rec.declareBlockers(s[1], combat);
        final List<String> asks = of("\"cb\":\"declareBlockers(");
        AssertJUnit.assertEquals(lines.toString(), 2, asks.size());
        AssertJUnit.assertFalse(asks.get(0), asks.get(0).contains("\"blk\""));
        for (final String ask : asks) {
            AssertJUnit.assertTrue(ask, ask.contains("\"max\":1"));
        }
        AssertJUnit.assertEquals(1, of("\"m\":\"replay\"").size());
        AssertJUnit.assertTrue(combat.isBlocking(one) || combat.isBlocking(two));
    }

    /** Vote, discard-unless and exert are asks, answered with what the heuristic answers. */
    @Test
    public void aVoteAnExertAndADiscardUnlessAreAsks() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        final Card magister = addCard("Magister of Worth", s[1]);
        final Card crasher = addCard("Ahn-Crop Crasher", s[1]);
        final Card land = addCardToZone("Swamp", s[1], ZoneType.Hand);
        final Card bear = addCardToZone("Grizzly Bears", s[1], ZoneType.Hand);
        final V2Recorder rec = seat(game, s[1]);
        open(game);
        final SpellAbility sa = magister.getTriggers().get(0).ensureAbility();
        sa.setActivatingPlayer(s[1]);
        final List<Object> options = new ArrayList<>(sa.getAdditionalAbilityList("Choices"));
        AssertJUnit.assertEquals(2, options.size());
        final Object voted = rec.vote(sa, "", options, ArrayListMultimap.create(), s[1], false);
        AssertJUnit.assertEquals(1, of("\"cb\":\"vote(").size());
        AssertJUnit.assertEquals(1, of("\"k\":\"ret\",\"s\":0,", "\"picks\":[" + options.indexOf(voted) + "]").size());

        rec.exertAttackers(List.of(crasher));
        final String exert = of("\"cb\":\"exertAttackers(").get(0);
        AssertJUnit.assertTrue(exert, exert.contains("\"min\":0,\"max\":1"));

        final CardCollectionView hand = new CardCollection(List.of(land, bear));
        final CardCollectionView gone = rec.chooseCardsToDiscardUnlessType(2, hand, new String[] {"Land"}, sa);
        AssertJUnit.assertEquals(1, gone.size());
        final String discard = of("\"cb\":\"chooseCardsToDiscardUnlessType(").get(0);
        AssertJUnit.assertTrue(discard, discard.contains("\"min\":1,\"max\":2") && discard.contains("\"whole\":true"));
    }

    /** A heuristic's play the rules refuse is no label: the mark says why, and the game goes on as the heuristic's. */
    @Test
    public void aPlayTheRulesRefuseIsNoLabel() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        addCards("Swamp", 3, s[1]);
        final Card black = addCard("Vampire Nighthawk", s[0]);
        addCard("Grizzly Bears", s[0]);
        addCard("Shivan Dragon", s[0]);
        final Card blade = addCardToZone("Doom Blade", s[1], ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = seat(game, s[1]);
        open(game);
        rec.playChosenSpellAbility(aimed(blade, black));
        AssertJUnit.assertEquals(lines.toString(), 1, of("\"m\":\"replay_failed\"", "\"why\":\"illegal\"").size());
        AssertJUnit.assertEquals(0, of("\"m\":\"replay\"").size());
        AssertJUnit.assertEquals("the heuristic's own play stands", 1, game.getStack().size());
        AssertJUnit.assertSame(rec, s[1].getController());
    }

    /** A payment that prevents an effect is asked where it can be paid, with the call it is made in, and not else. */
    @Test
    public void aPaymentThatCannotBeMadeIsNoAsk() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        final Card leak = addCardToZone("Mana Leak", s[0], ZoneType.Hand);
        final SpellAbility sa = leak.getFirstSpellAbility();
        sa.setActivatingPlayer(s[0]);
        final Cost cost = new Cost("3", true);
        final V2Recorder rec = seat(game, s[1]);
        open(game);
        AssertJUnit.assertFalse(rec.payCostToPreventEffect(cost, sa, false, new FCollection<>(s[1])));
        AssertJUnit.assertEquals(lines.toString(), 0, of("\"k\":\"dec\"").size());
        addCards("Swamp", 3, s[1]);
        game.getAction().checkStateEffects(true);
        rec.payCostToPreventEffect(cost, sa, false, new FCollection<>(s[1]));
        AssertJUnit.assertEquals(lines.toString(), 1, of("\"cb\":\"payCostToPreventEffect(").size());
        AssertJUnit.assertEquals(lines.toString(), 1, of("\"m\":\"replay").size());
    }

    /** The heuristic names a card from the other seat's hand or library, and the answer says it read them. */
    @Test
    public void aNameIsMarkedAsReadFromHiddenCards() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        final Card needle = addCard("Pithing Needle", s[1]);
        final V2Recorder rec = seat(game, s[1]);
        open(game);
        final SpellAbility sa = needle.getReplacementEffects().getFirst().ensureAbility();
        sa.setActivatingPlayer(s[1]);
        final List<ICardFace> faces = List.of(StaticData.instance().getCommonCards().getFaceByName("Shivan Dragon"),
                StaticData.instance().getCommonCards().getFaceByName("Grizzly Bears"));
        final String name = rec.chooseCardName(sa, faces, "");
        AssertJUnit.assertNotNull(name);
        AssertJUnit.assertEquals(lines.toString(), 1, of("\"k\":\"ret\"", "\"reads_hidden\":true").size());
        AssertJUnit.assertNotNull(rec.chooseCardName(sa, f -> !f.getType().isLand(), "Card.nonLand", ""));
        final int names = of("\"cb\":\"chooseCardName(").size();
        AssertJUnit.assertEquals("both ways to ask for a name", 2, names);
        AssertJUnit.assertEquals(names, of("\"k\":\"ret\"", "\"reads_hidden\":true").size());
    }

    /** A Flagbearer among several targets is a step of its own, and the heuristic's targets answer both steps. */
    @Test
    public void aFlagbearersStepIsAnsweredFromTheTargets() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        addCards("Mountain", 5, s[1]);
        final Card bear = addCard("Grizzly Bears", s[0]);
        addCard("Shivan Dragon", s[0]);
        final Card guard = addCard("Coalition Honor Guard", s[0]);
        final Card bolt = addCardToZone("Jagged Lightning", s[1], ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = seat(game, s[1]);
        open(game);
        final SpellAbility sa = aimed(bolt, guard);
        sa.getTargets().add(bear);
        rec.playChosenSpellAbility(sa);
        AssertJUnit.assertEquals(marks(), 1, of("\"m\":\"replay\"").size());
        AssertJUnit.assertEquals(marks(), 2, of("\"cb\":\"chooseTargetsFor(").size());
    }

    /** What a filter land makes is a choice of the served seat, answered with what the heuristic made. */
    @Test
    public void aFilterLandsColoursAreTheHeuristics() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        addCard("Island", s[1]);
        addCard("Mystic Gate", s[1]);
        addCard("Plains", s[1]);
        final Card aven = addCardToZone("Aven Interrupter", s[1], ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = seat(game, s[1]);
        open(game);
        final SpellAbility sa = aven.getFirstSpellAbility();
        sa.setActivatingPlayer(s[1]);
        rec.playChosenSpellAbility(sa);
        AssertJUnit.assertEquals(1, game.getStack().size());
        AssertJUnit.assertEquals(marks(), 1, of("\"m\":\"replay\"").size());
    }

    /** To forage is asked as a Food or none, and then as three cards of the graveyard. */
    @Test
    public void aForageIsAnsweredFromWhatPaidIt() throws IOException {
        final Player[] s = new Player[2];
        final Game game = board(s);
        addCards("Forest", 2, s[1]);
        final Card camellia = addCard("Camellia, the Seedmiser", s[1]);
        addCard("Golden Egg", s[1]);
        for (int i = 0; i < 4; i++) {
            addCardToZone("Grizzly Bears", s[1], ZoneType.Graveyard);
        }
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = seat(game, s[1]);
        open(game);
        SpellAbility forage = null;
        for (final SpellAbility sa : camellia.getSpellAbilities()) {
            forage = sa.isActivatedAbility() ? sa : forage;
        }
        forage.setActivatingPlayer(s[1]);
        rec.playChosenSpellAbility(forage);
        AssertJUnit.assertEquals(1, game.getStack().size());
        AssertJUnit.assertEquals(marks(), 1, of("\"m\":\"replay\"").size());
        AssertJUnit.assertFalse(marks(), of("\"step\":\"CostForage.food\"").isEmpty());
    }

    /** Storm's copies, put on the stack together: what is recorded leaves both of them on it. */
    @Test
    public void copiesGoOnTheStackAsTheyDoUnrecorded() throws IOException {
        final int[] held = new int[2];
        for (int recorded = 0; recorded < 2; recorded++) {
            final Player[] s = new Player[2];
            final Game game = board(s);
            addCards("Mountain", 8, s[1]);
            final Card eruption = addCardToZone("Elemental Eruption", s[1], ZoneType.Hand);
            game.getAction().checkStateEffects(true);
            final V2Recorder rec = seat(game, s[1]);
            final SpellAbility sa = eruption.getFirstSpellAbility();
            sa.setActivatingPlayer(s[1]);
            rec.playChosenSpellAbility(sa);
            final SpellAbility cast = game.getStack().peekAbility();
            // a list of the effect's own, as CopySpellAbilityEffect hands over
            final List<SpellAbility> copies = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                final SpellAbility copy = CardFactory.copySpellAbilityAndPossiblyHost(cast, cast, s[1]);
                copy.setMayChooseNewTargets(true);
                copies.add(copy);
            }
            if (recorded == 1) {
                open(game);
            }
            rec.orderAndPlaySimultaneousSa(copies);
            held[recorded] = game.getStack().size();
        }
        AssertJUnit.assertEquals(marks(), held[0], held[1]);
        AssertJUnit.assertEquals(marks(), 1, of("\"m\":\"replay\"").size());
    }

    private String marks() {
        return of("\"k\":\"mark\"").toString() + of("\"k\":\"dec\"").size();
    }

    /** A modal spell an effect casts: the heuristic sets its modes as it weighs the spell and is never asked for them,
     *  and the replay's asks are the same whatever was weighed before the cast. */
    @Test
    public void theModesOfASpellAnEffectCastsAreNoted() throws IOException {
        final List<String> asks = new ArrayList<>();
        for (int weighed = -1; weighed < 2; weighed++) {
            MyRandom.setRandom(new java.util.Random(5));
            final Game game = initAndCreateGame();
            final Player p = game.getPlayers().get(1);
            game.getPhaseHandler().devModeSet(PhaseType.MAIN2, p);
            for (int i = 0; i < 5; i++) {
                addCardToZone("Runeclaw Bear", p, ZoneType.Library);
            }
            addCards("Swamp", 4, p);
            addCard("Hill Giant", game.getPlayers().get(0));
            final Card c = addCardToZone("Sheoldred's Edict", p, ZoneType.Hand);
            game.getAction().checkStateEffects(true);
            final V2Recorder rec = seat(game, p);
            open(game);
            final SpellAbility sa = c.getFirstSpellAbility();
            sa.setActivatingPlayer(p);
            if (weighed >= 0) {
                final List<forge.game.spellability.AbilitySub> pick = new ArrayList<>(
                        forge.game.ability.effects.CharmEffect.makePossibleOptions(sa).subList(weighed, weighed + 1));
                sa.setChosenList(pick);
                forge.game.ability.effects.CharmEffect.chainAbilities(sa, pick);
            }
            AssertJUnit.assertTrue(rec.playSaFromPlayEffect(sa));
            V2Frame.flush();
            AssertJUnit.assertEquals(String.join("\n", lines), 1, of("\"k\":\"mark\"", "\"m\":\"replay\"").size());
            final List<String> modes = of("\"k\":\"dec\"", "chooseModeForAbility(");
            AssertJUnit.assertEquals(String.join("\n", lines), 1, modes.size());
            AssertJUnit.assertEquals(1, game.getStack().size());
            final StringBuilder all = new StringBuilder();
            for (final String l : of("\"k\":\"dec\"")) {
                all.append(l.replaceAll("\"(st|s|t|ts)\":\\d+", "")).append('\n');
            }
            asks.add(all.toString());
            close();
        }
        AssertJUnit.assertEquals(asks.get(0), asks.get(1));
        AssertJUnit.assertEquals(asks.get(0), asks.get(2));
    }
}
