package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.ai.PlayerControllerAi;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The roads of a replayed play (V2Replay) after the review of 12-23: what an undo puts back, what the model's road
 * finds of the heuristic's answers, how two ends are compared, and what is noted. The model seat's block menu with
 * an attacker that must be blocked is here too.
 */
public class V2RoadTest extends V2SeatFixture {
    private static final String[] LANDS = {"Island", "Forest"};

    private Game main() {
        final Game game = initAndCreateGame();
        game.getPhaseHandler().devModeSet(PhaseType.MAIN2, seatOf(game));
        return game;
    }

    private V2Recorder record(final Game game, final Player p) {
        final V2Recorder rec = new V2Recorder(game, p, p.getLobbyPlayer());
        p.dangerouslySetController(rec);
        frame(game);
        return rec;
    }

    // ------------------------------------------------------------------
    // what the undo puts back

    /** Plays the ability of `name` whose class is anonymous, on a board of eight lands; the board after it. */
    private String playedFromHand(final String name, final boolean recorded) {
        final Game game = main();
        final Player p = seatOf(game);
        for (final String l : LANDS) {
            addCards(l, 4, p);
        }
        final Card c = addCardToZone(name, p, ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        final PlayerControllerAi seat = recorded ? record(game, p) : new PlayerControllerAi(game, p, p.getLobbyPlayer());
        p.dangerouslySetController(seat);
        SpellAbility way = null;
        for (final SpellAbility sa : c.getAllPossibleAbilities(p, true)) {
            if (sa.getClass().isAnonymousClass()) {
                way = sa;
            }
        }
        AssertJUnit.assertNotNull(name + " has an ability of an anonymous class", way);
        seat.playChosenSpellAbility(way);
        final Card now = game.getCardState(c);
        return name + ' ' + state(game).replaceAll("#\\d+", "") + " stack zone " + p.getCardsIn(ZoneType.Stack).size()
                + " face down " + now.isFaceDown() + ' ' + now.getCounters();
    }

    /** Morph, megamorph, disguise, foretell, plot and suspend are abilities of anonymous classes: a play of one that
     *  is undone and made again must find its host where the mark had it. */
    @Test
    public void aPlayOfAnAnonymousAbilityIsTheHeuristicsOwn() {
        for (final String n : new String[] {"Nantuko Vigilante", "Stratus Dancer", "Greenbelt Radical", "Saw It Coming",
                "Loan Shark", "Riftwing Cloudskate"}) {
            final String plain = playedFromHand(n, false);
            AssertJUnit.assertEquals(plain, playedFromHand(n, true));
            AssertJUnit.assertEquals(n + " stands as a replay", 1, marks("replay").size());
        }
    }

    // ------------------------------------------------------------------
    // what the model's road finds of the heuristic's answers

    /** The range of the X ask of Change of Plans, whose least number of targets is X, recorded with the heuristic's
     *  X and targets chosen: 0 to 3 on this board whatever they are. */
    @Test
    public void theXAskDoesNotShowHowManyTargetsWereChosen() {
        for (int n = 1; n <= 3; n++) {
            final Game game = main();
            final Player p = seatOf(game);
            addCards("Island", 5, p);
            final List<Card> bears = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                bears.add(ready("Runeclaw Bear", p));
            }
            final Card c = addCardToZone("Change of Plans", p, ZoneType.Hand);
            game.getAction().checkStateEffects(true);
            final V2Recorder rec = record(game, p);
            final SpellAbility sa = c.getFirstSpellAbility();
            sa.setActivatingPlayer(p);
            sa.setXManaCostPaid(n);
            sa.resetTargets();
            for (int i = 0; i < n; i++) {
                sa.getTargets().add(bears.get(i));
            }
            rec.playChosenSpellAbility(sa);
            final List<Dec> d = decs("announceRequirements(", null);
            AssertJUnit.assertEquals("X = " + n, 1, d.size());
            AssertJUnit.assertEquals("X = " + n, "0..3", d.get(0).lo + ".." + d.get(0).hi);
            AssertJUnit.assertEquals("X = " + n, 1, marks("replay").size());
            AssertJUnit.assertEquals("the game's own play keeps its targets", n,
                    game.getStack().peekAbility().getTargets().size());
        }
    }

    /** The same of a cast an effect makes, which the heuristic may have aimed while it weighed it. */
    @Test
    public void anEffectsCastDoesNotShowTheTargetsWeighed() {
        for (int n = 1; n <= 3; n++) {
            final Game game = main();
            final Player p = seatOf(game);
            addCards("Island", 5, p);
            final List<Card> bears = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                bears.add(ready("Runeclaw Bear", p));
            }
            final Card c = addCardToZone("Change of Plans", p, ZoneType.Hand);
            game.getAction().checkStateEffects(true);
            final V2Recorder rec = record(game, p);
            final SpellAbility sa = c.getFirstSpellAbility();
            sa.setActivatingPlayer(p);
            sa.resetTargets();
            for (int i = 0; i < n; i++) {
                sa.getTargets().add(bears.get(i));
            }
            rec.playSaFromPlayEffect(sa);
            final List<Dec> d = decs("announceRequirements(", null);
            AssertJUnit.assertFalse("asked for X " + marks("replay") + marks("replay_failed"), d.isEmpty());
            AssertJUnit.assertEquals(n + " aimed", "0..3", d.get(0).lo + ".." + d.get(0).hi);
        }
    }

    /** The first ask of `callback` as the frame holds it, its picture of the board with it. */
    private String asked(final String callback) {
        for (final String l : records("dec")) {
            if (l.contains("\"cb\":\"" + callback)) {
                return l;
            }
        }
        throw new AssertionError("no ask of " + callback);
    }

    /** The heuristic keeps on the ability how often it will pay a multikicker, which the picture of the stack shows:
     *  the ask reads the same whatever it chose. */
    @Test
    public void theKickerAskDoesNotShowHowOftenItWillBePaid() {
        String before = null;
        for (int n = 1; n <= 2; n++) {
            forge.util.MyRandom.setRandom(new java.util.Random(20261219L));
            final Game game = main();
            final Player p = seatOf(game);
            addCards("Island", 6, p);
            final Card c = addCardToZone("Everflowing Chalice", p, ZoneType.Hand);
            game.getAction().checkStateEffects(true);
            final V2Recorder rec = record(game, p);
            final SpellAbility sa = c.getFirstSpellAbility();
            sa.setActivatingPlayer(p);
            sa.setOptionalKeywordAmount(c.getKeywords(forge.game.keyword.Keyword.MULTIKICKER).iterator().next(), n);
            rec.playChosenSpellAbility(sa);
            AssertJUnit.assertEquals(1, marks("replay").size());
            final String ask = asked("chooseNumberForKeywordCost(").replaceAll("\"[st]\":\\d+", "");
            AssertJUnit.assertFalse(ask, ask.contains("Multikicker\""));
            AssertJUnit.assertTrue(before == null || before.equals(ask));
            before = ask;
        }
    }

    /** The X the heuristic settled on is not on the ability while the seat is asked for it. */
    @Test
    public void theXAskDoesNotShowTheXChosen() {
        for (final String cast : new String[] {"Stroke of Genius", "Genesis Wave"}) {
            final Game game = main();
            final Player p = seatOf(game);
            addCards("Island", 5, p);
            addCards("Forest", 4, p);
            final Card c = addCardToZone(cast, p, ZoneType.Hand);
            game.getAction().checkStateEffects(true);
            final V2Recorder rec = record(game, p);
            final SpellAbility sa = c.getFirstSpellAbility();
            sa.setActivatingPlayer(p);
            sa.setXManaCostPaid(3);
            if (sa.usesTargeting()) {
                sa.resetTargets();
                sa.getTargets().add(p);
            }
            rec.playChosenSpellAbility(sa);
            AssertJUnit.assertEquals(cast, 1, marks("replay").size());
            final String ask = asked("announceRequirements(");
            AssertJUnit.assertFalse(ask, ask.contains("\"x\":3"));
        }
    }

    // ------------------------------------------------------------------
    // the comparison

    /** The heuristic's road taken again for the game where the replay failed, and going another way than it did when
     *  it was noted: the undo left something behind, and the game is void. */
    @Test
    public void aRoadThatChangesAfterAFailedReplayIsSeen() {
        final Game game = main();
        final Player p = seatOf(game);
        final V2Recorder rec = record(game, p);
        final int[] runs = new int[1];
        final V2Replay.Play play = new V2Replay.Play();
        play.kind = "test";
        play.stock = () -> {
            if (++runs[0] > 1) {
                p.setLife(7, null);         // what no undo put back
            }
            return true;
        };
        play.model = c -> {
            throw V2Tape.failed("unanswered", "chooseSomeType(X)");
        };
        V2Replay.run(rec, play);
        AssertJUnit.assertEquals(2, runs[0]);
        AssertJUnit.assertEquals("unanswered:chooseSomeType", play.why);
        AssertJUnit.assertTrue("the game is void", game.isGameOver());
        AssertJUnit.assertEquals("undo_void", game.getAnvilCapReason());
    }

    /** The reason a play whose replay chose `other` in place of `noted` is refused with; null where it stood. */
    private String chosenApart(final java.util.function.BiConsumer<Card, Integer> choose) {
        final Game game = main();
        final Player p = seatOf(game);
        final Card c = addCard("Unclaimed Territory", p);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = record(game, p);
        final V2Replay.Play play = new V2Replay.Play();
        play.kind = "test";
        play.stock = () -> {
            choose.accept(c, 0);
            return true;
        };
        play.model = m -> {
            choose.accept(c, 1);
            return true;
        };
        V2Replay.run(rec, play);
        AssertJUnit.assertFalse(game.isGameOver());
        return play.why;
    }

    /** What a card has chosen is compared: a replay that chose another type, colour, name, number or player is not
     *  the heuristic's play. */
    @Test
    public void aCardsChoicesAreCompared() {
        AssertJUnit.assertNull(chosenApart((c, n) -> c.setChosenType("Elf")));
        AssertJUnit.assertEquals("unlike:cards", chosenApart((c, n) -> c.setChosenType(n == 0 ? "Elf" : "Goblin")));
        AssertJUnit.assertEquals("unlike:cards", chosenApart((c, n) -> c.setChosenColors(List.of(n == 0 ? "red" : "blue"))));
        AssertJUnit.assertEquals("unlike:cards", chosenApart((c, n) -> c.setNamedCards(List.of(n == 0 ? "Forest" : "Island"))));
        AssertJUnit.assertEquals("unlike:cards", chosenApart((c, n) -> c.setChosenNumber(n + 1)));
        AssertJUnit.assertEquals("unlike:cards", chosenApart((c, n) -> c.setChosenPlayer(c.getGame().getPlayers().get(n))));
    }

    /** Two modes of one kind of effect are told apart by what they say. */
    @Test
    public void theModesOfOneEffectAreToldApart() {
        final Game game = main();
        final Player p = seatOf(game);
        addCards("Swamp", 2, p);
        ready("Runeclaw Bear", oppOf(game));
        final Card edict = addCardToZone("Sheoldred's Edict", p, ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = record(game, p);
        final V2Replay.Play play = new V2Replay.Play();
        final SpellAbility sa = edict.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        final List<forge.game.spellability.AbilitySub> modes =
                forge.game.ability.effects.CharmEffect.makePossibleOptions(sa);
        play.kind = "test";
        play.also = new Object[] {sa, modes};
        play.stock = () -> {
            forge.game.ability.effects.CharmEffect.chainAbilities(sa, new ArrayList<>(modes.subList(0, 1)));
            game.getStack().add(sa);
            return true;
        };
        play.model = m -> {
            forge.game.ability.effects.CharmEffect.chainAbilities(sa, new ArrayList<>(modes.subList(1, 2)));
            game.getStack().add(sa);
            return true;
        };
        V2Replay.run(rec, play);
        AssertJUnit.assertEquals("unlike:stack", play.why);
    }

    /** Two abilities of one card on the stack are two targets. */
    @Test
    public void theAbilitiesOfOneCardAreTwoTargets() {
        final Game game = main();
        final Player p = seatOf(game);
        final Card staff = addCard("Staff of Domination", oppOf(game));
        final Card c = addCardToZone("Tale's End", p, ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        for (SpellAbility a : staff.getNonManaAbilities()) {
            a.setActivatingPlayer(oppOf(game));
            if (!a.usesTargeting()) {
                game.getStack().add(a);
            }
        }
        AssertJUnit.assertTrue(game.getStack().size() > 1);
        final V2Recorder rec = record(game, p);
        final SpellAbility sa = c.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        final List<SpellAbility> at = new ArrayList<>();
        game.getStack().forEach(si -> at.add(si.getSpellAbility()));
        final V2Replay.Play play = new V2Replay.Play();
        play.kind = "test";
        play.also = new Object[] {sa};
        play.stock = () -> aimed(game, sa, at.get(0));
        play.model = m -> aimed(game, sa, at.get(1));
        V2Replay.run(rec, play);
        AssertJUnit.assertEquals("unlike:stack", play.why);
    }

    /** Two occurrences of one trigger put on the stack in the other order are another play. */
    @Test
    public void theOccurrencesOfOneTriggerAreToldApart() {
        final Game game = main();
        final Player p = seatOf(game);
        final Card staff = addCard("Staff of Domination", p);
        final Card one = ready("Runeclaw Bear", p);
        final Card two = ready("Runeclaw Bear", p);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = record(game, p);
        final V2Replay.Play play = new V2Replay.Play();
        play.kind = "test";
        play.stock = () -> twice(game, staff, one, two);
        play.model = m -> twice(game, staff, two, one);
        V2Replay.run(rec, play);
        AssertJUnit.assertEquals("unlike:stack", play.why);
    }

    private static boolean twice(final Game game, final Card host, final Card... about) {
        for (final Card c : about) {
            final SpellAbility sa = host.getNonManaAbilities().get(0).copy();
            sa.setActivatingPlayer(host.getController());
            sa.setTriggeringObject(forge.game.ability.AbilityKey.Card, c);
            game.getStack().add(sa);
        }
        return true;
    }

    private static boolean aimed(final Game game, final SpellAbility sa, final SpellAbility at) {
        sa.resetTargets();
        sa.getTargets().add(at);
        game.getStack().add(sa);
        return true;
    }

    /** A failure the replay met and something above swallowed is remembered; a later ask of one answer without a
     *  note does not clear it. */
    @Test
    public void anEarlierFailureIsNotForgottenAtAForcedAsk() {
        final Game game = initAndCreateGame();
        final V2Tape tape = new V2Tape(game, seatOf(game));
        final V2Ask a = new V2Ask("chooseSomeType(X)", "one");
        a.opts.add("{}");
        tape.replay();
        try {
            AssertJUnit.assertEquals(List.of(0), tape.answer(a, o -> null));
            AssertJUnit.assertNull("one legal answer needs no note", tape.broken());
            V2Tape.failed("not_offered", "payManaCost(X)");
            AssertJUnit.assertEquals(List.of(0), tape.answer(a, o -> null));
            AssertJUnit.assertEquals("not_offered:payManaCost", tape.broken());
        } finally {
            V2Tape.off();
        }
    }

    // ------------------------------------------------------------------
    // a clock on another thread

    private static final class Clock {
        private final Runnable ring;
        private int rung;

        Clock(final Runnable ring) {
            this.ring = ring;
        }

        @com.google.common.eventbus.Subscribe
        public void cast(final GameEventSpellAbilityCast e) {
            if (rung++ == 0) {
                ring.run();
            }
        }
    }

    /** A clock that ends the game while a road is run that will be undone: the game is still over after it. */
    @Test
    public void aGameEndedInsideAnUndoneRoadStaysOver() {
        final Game game = main();
        final Player p = seatOf(game);
        addCards("Swamp", 3, p);
        final Card dragon = addCard("Shivan Dragon", oppOf(game));
        final Card blade = addCardToZone("Doom Blade", p, ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        final V2Recorder rec = record(game, p);
        final boolean[] inside = new boolean[1];
        final Clock clock = new Clock(() -> {
            final Thread t = new Thread(() -> AnvilUndo.endGame(game, GameEndReason.Draw));
            t.start();
            try {
                t.join();
            } catch (final InterruptedException e) {
                throw new AssertionError(e);
            }
            inside[0] = game.isGameOver();
        });
        game.subscribeToEvents(clock);
        final SpellAbility sa = blade.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        sa.resetTargets();
        sa.getTargets().add(dragon);
        rec.playChosenSpellAbility(sa);
        AssertJUnit.assertTrue("the clock rang", clock.rung > 0);
        AssertJUnit.assertFalse("the end did not land inside the road", inside[0]);
        AssertJUnit.assertTrue("the game the clock ended is over", game.isGameOver());
        AssertJUnit.assertEquals("the play was replayed first", 1, marks("replay").size());
        AssertJUnit.assertEquals("one end", 1, game.getMatch().getOutcomes().size());
    }

    /** The same with a play the seat in play makes and the engine refuses, which is undone. */
    @Test
    public void aGameEndedInsideAnUndoneActionStaysOver() {
        final Game game = main();
        final Player p = seatOf(game);
        addCards("Swamp", 2, p);
        final Card dragon = ready("Shivan Dragon", oppOf(game));
        ready("Runeclaw Bear", oppOf(game));
        final Card blade = addCardToZone("Doom Blade", p, ZoneType.Hand);
        game.getAction().checkStateEffects(true);
        final boolean[] rang = new boolean[1];
        final Script sc = new Script().play(blade).on("chooseTargetsFor(", null, a -> {
            if (!rang[0]) {
                rang[0] = true;
                AnvilUndo.endGame(game, GameEndReason.Draw);
                AssertJUnit.assertFalse("not while the action is open", game.isGameOver());
                throw new IllegalStateException("the action is undone");
            }
            return picks(a, e(dragon));
        });
        sit(game, p, sc);
        frame(game);
        round(game);
        AssertJUnit.assertTrue(rang[0]);
        AssertJUnit.assertTrue(game.isGameOver());
    }

    // ------------------------------------------------------------------
    // the cost of an attack

    /** Propaganda: the attack's cost is asked and paid on the model's road as the heuristic pays it. */
    @Test
    public void theCostOfAnAttackIsReplayed() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player opp = oppOf(game);
        addCard("Propaganda", opp);
        addCards("Forest", 2, p);
        final Card bear = ready("Runeclaw Bear", p);
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_ATTACKERS, p);
        game.getAction().checkStateEffects(true);
        record(game, p);
        final Combat combat = new Combat(p);
        combat.addAttacker(bear, opp);
        game.getPhaseHandler().setCombat(combat);
        AssertJUnit.assertTrue(CombatUtil.checkPropagandaEffects(game, bear, combat, List.of()));
        AssertJUnit.assertEquals(2, tapped(p, "Forest"));
        final List<Dec> d = decs("payCombatCost(", null);
        AssertJUnit.assertEquals(1, d.size());
        AssertJUnit.assertTrue(d.get(0).line, d.get(0).line.contains("\"subj\":{" + e(bear) + "}"));
        AssertJUnit.assertTrue(ret(d.get(0).s), ret(d.get(0).s).contains("[1]"));
        AssertJUnit.assertEquals(2, decs("payManaCost(", null).size());
        AssertJUnit.assertEquals(1, marks("replay").size());
        AssertJUnit.assertEquals(0, marks("replay_failed").size());
    }

    // ------------------------------------------------------------------
    // a block

    private static String names(final List<String> attackers, final List<String> blockers, final int[][] by) {
        final StringBuilder sb = new StringBuilder();
        for (final int[] w : by) {
            sb.append(blockers.get(w[0])).append(" blocks ").append(attackers.get(w[1])).append("; ");
        }
        return sb.toString();
    }

    /** Whether the engine takes a block, and whether the seat in play can give it. */
    private boolean[] block(final List<String> attackers, final List<String> blockers, final int[][] by) {
        final Game game = initAndCreateGame();
        final Player opp = oppOf(game);
        final Player p = seatOf(game);
        final List<Card> at = new ArrayList<>();
        final List<Card> mine = new ArrayList<>();
        attackers.forEach(n -> at.add(ready(n, opp)));
        blockers.forEach(n -> mine.add(ready(n, p)));
        game.getPhaseHandler().devModeSet(PhaseType.COMBAT_DECLARE_BLOCKERS, opp);
        game.getAction().checkStateEffects(true);
        final Combat whole = new Combat(opp);
        final Combat combat = new Combat(opp);
        for (final Card a : at) {
            whole.addAttacker(a, p);
            combat.addAttacker(a, p);
        }
        for (final int[] w : by) {
            whole.addBlocker(at.get(w[1]), mine.get(w[0]));
        }
        final boolean legal = CombatUtil.validateBlocks(whole, p) == null;
        game.getPhaseHandler().setCombat(combat);
        final Matcher[] m = new Matcher[1];
        final V2Controller c = sit(game, p, new Script().on("declareBlockers(", "blocker", x -> {
            m[0] = Pattern.compile("\\{\"e\":(\\d+)}").matcher(x.subj);
            AssertJUnit.assertTrue(m[0].matches());
            for (final int[] w : by) {
                if (mine.get(w[0]).getId() == Integer.parseInt(m[0].group(1)) && has(x.opts, e(at.get(w[1])))) {
                    return picks(x, e(at.get(w[1])));
                }
            }
            return List.of();
        }));
        frame(game);
        c.declareBlockers(p, combat);
        boolean given = true;
        for (final int[] w : by) {
            given &= combat.isBlocking(mine.get(w[0]), at.get(w[1]));
        }
        return new boolean[] {legal, given};
    }

    /** With an attacker that must be blocked if able, a creature may be given another one, since a later creature
     *  can block the first; the whole block is judged once it is declared. */
    @Test
    public void aBlockThatALaterCreatureMakesLegalCanBeGiven() {
        final List<String> lure = List.of("Gaea's Protector", "Craw Wurm");
        final List<String> two = List.of("Air Elemental", "Shivan Dragon");
        for (final int[][] by : new int[][][] {{{0, 1}, {1, 0}}, {{0, 0}, {1, 1}}, {{0, 0}, {1, 0}}}) {
            final boolean[] r = block(lure, two, by);
            AssertJUnit.assertTrue("the engine takes it: " + names(lure, two, by), r[0]);
            AssertJUnit.assertTrue("the seat can give it: " + names(lure, two, by), r[1]);
        }
        AssertJUnit.assertFalse("a block that leaves it unblocked is refused", block(lure, two, new int[][] {{0, 1}, {1, 1}})[0]);
        // a lure on every creature is each one's own requirement, which no other creature meets
        final List<String> all = List.of("Prized Unicorn", "Craw Wurm");
        AssertJUnit.assertFalse(block(all, two, new int[][] {{0, 1}, {1, 0}})[0]);
    }
}
