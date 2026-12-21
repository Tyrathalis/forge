package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.PlayerController;
import forge.game.spellability.SpellAbility;

/**
 * Interface version 6, point 7 (registry O-188): a loop is capped as the stock controller caps it. v2's seat and a
 * recorded heuristic seat count a streak of identical callbacks (the method, the player and the scalar arguments,
 * one streak a game) as `Census.loopCheck` counts the stock seat's, and cap it at the same count. In a game whose
 * frame is written, a streak made only of probes is named `loop:probe:<method>`, which gives no outcome
 * (ADR-0147).
 */
public class V2LoopTest extends V2SeatFixture {

    private static final int TRIP = 256;

    private enum Seat { STOCK, RECORDER, V2 }

    private Game game;
    private SpellAbility sa;
    private V2SeatFixture.Script script;

    private PlayerController sit(final Seat seat, final boolean framed) {
        game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bears = addCardToZone("Grizzly Bears", p, forge.game.zone.ZoneType.Hand);
        sa = bears.getFirstSpellAbility();
        final PlayerController c;
        switch (seat) {
            case STOCK:
                c = new CensusPlayerController(game, p, p.getLobbyPlayer());
                break;
            case RECORDER:
                c = new V2Recorder(game, p, p.getLobbyPlayer());
                break;
            default:
                script = new V2SeatFixture.Script();
                c = new V2Controller(game, p, p.getLobbyPlayer(), script);
                break;
        }
        p.dangerouslySetController(c);
        if (framed) {
            frame(game);
        }
        return c;
    }

    /** Calls `call` up to `n` times, and returns the call the game was capped at (0: not capped). */
    private int run(final int n, final Consumer<Integer> call) {
        for (int i = 1; i <= n; i++) {
            call.accept(i);
            if (game.isGameOver()) {
                return i;
            }
        }
        return 0;
    }

    private void capped(final String why, final int at, final int expectedAt, final String reason) {
        AssertJUnit.assertEquals(why + ": the call the game is capped at", expectedAt, at);
        AssertJUnit.assertTrue(why + ": over", game.isGameOver());
        AssertJUnit.assertEquals(why + ": the reason", reason, game.getAnvilCapReason());
        AssertJUnit.assertNotNull(why + ": the cap writes an outcome (Astra's review of the build, 7c)",
                game.getOutcome());
        AssertJUnit.assertEquals(why + ": a cap is a draw", GameEndReason.Draw, game.getOutcome().getWinCondition());
    }

    // ------------------------------------------------------------------
    // the overloads with parameters: the stock seat's AI answers them without a count, and so does every seat

    /** `chooseNumber` and `chooseBinary` with parameters are overridden by the AI and never reach the stock seat's
     *  count, so no seat caps on them: v2's seat counts as the stock seat counts (Neon's review of version 6 as
     *  built, section 9, checked here). */
    @Test
    public void theOverloadsWithParametersCapNoSeat() {
        for (final Seat seat : Seat.values()) {
            for (final boolean framed : new boolean[] {false, true}) {
                if (seat == Seat.V2 && !framed) {
                    continue;
                }
                final PlayerController c = sit(seat, framed);
                AssertJUnit.assertEquals(seat + " framed=" + framed + ": numbers with parameters", 0,
                        run(TRIP + 4, i -> c.chooseNumber(sa, "t", 0, 3, new java.util.HashMap<>())));
                closeFrame();
                final PlayerController d = sit(seat, framed);
                AssertJUnit.assertEquals(seat + " framed=" + framed + ": yes or no with parameters", 0,
                        run(TRIP + 4, i -> d.chooseBinary(sa, "q",
                                forge.game.player.PlayerController.BinaryChoiceType.HeadsOrTails,
                                new java.util.HashMap<>())));
                closeFrame();
            }
        }
    }

    // ------------------------------------------------------------------
    // 255 and 256 identical callbacks, on each seat

    @Test
    public void the256thIdenticalCallbackCapsEachSeatAsTheStockSeat() {
        for (final Seat seat : Seat.values()) {
            for (final boolean framed : new boolean[] {false, true}) {
                if (seat == Seat.V2 && !framed) {
                    continue;       // v2's seat always writes its frame
                }
                final PlayerController c = sit(seat, framed);
                final int at = run(TRIP - 1, i -> c.chooseNumber(sa, "t", 0, 3));
                AssertJUnit.assertEquals(seat + " framed=" + framed + ": 255 do not cap", 0, at);
                AssertJUnit.assertFalse(game.isGameOver());
                // the call that capped, counted from the first (Neon's review of the build, N24)
                final int last = run(1, i -> c.chooseNumber(sa, "t", 0, 3));
                capped(seat + " framed=" + framed, TRIP - 1 + last, TRIP, "loop:chooseNumber");
                closeFrame();
            }
        }
    }

    @Test
    public void aStockAnswerOfV2sSeatIsOneCallbackAndNotTwo() {
        // A fault is answered by the seat's heuristic, a CensusPlayerController, which counts the callback again at
        // once: the second count is the same call's and is skipped, so the seat is capped at 256 and not at 128.
        final PlayerController c = sit(Seat.V2, true);
        script.on("chooseNumber", null, a -> V2SeatFixture.FAULT);
        final int at = run(TRIP, i -> c.chooseNumber(sa, "t", 0, 3));
        capped("v2 faulted", at, TRIP, "loop:chooseNumber");
    }

    @Test
    public void changedArgumentsAndInterleavedCallbacksDoNotCap() {
        for (final Seat seat : Seat.values()) {
            final PlayerController c = sit(seat, seat == Seat.V2);
            AssertJUnit.assertEquals(seat + ": a changed scalar argument starts a new streak", 0,
                    run(3 * TRIP, i -> c.chooseNumber(sa, "t", 0, 3 + i % 2)));
            final Player other = oppOf(game);
            other.dangerouslySetController(new CensusPlayerController(game, other, other.getLobbyPlayer()));
            AssertJUnit.assertEquals(seat + ": the other seat's callback between breaks the streak", 0,
                    run(3 * TRIP, i -> {
                        c.chooseNumber(sa, "t", 0, 3);
                        other.getController().chooseNumber(sa, "t", 0, 3);
                    }));
            AssertJUnit.assertFalse(game.isGameOver());
            closeFrame();
        }
    }

    @Test
    public void aStreakOfProbesIsNamedApartInAFramedGame() {
        for (final Seat seat : Seat.values()) {
            for (final boolean framed : new boolean[] {false, true}) {
                if (seat == Seat.V2 && !framed) {
                    continue;
                }
                final PlayerController c = sit(seat, framed);
                V2Probe.enter();
                final int at;
                try {
                    at = run(TRIP, i -> c.chooseNumber(sa, "t", 0, 3));
                } finally {
                    V2Probe.exit();
                }
                capped(seat + " framed=" + framed + " probes", at, TRIP,
                        framed ? "loop:probe:chooseNumber" : "loop:chooseNumber");
                closeFrame();
            }
        }
    }

    @Test
    public void aStreakWithOneCallbackThatIsNoProbeIsAGamesLoop() {
        final PlayerController c = sit(Seat.RECORDER, true);
        c.chooseNumber(sa, "t", 0, 3);
        V2Probe.enter();
        final int at;
        try {
            at = run(TRIP, i -> c.chooseNumber(sa, "t", 0, 3));
        } finally {
            V2Probe.exit();
        }
        capped("one live call then probes", at, TRIP - 1, "loop:chooseNumber");
    }

    @Test
    public void aSeatsOwnLoopWithNoProgressIsCappedAsTheStockSeats() {
        // The seat is asked for priority again and again and passes each time, with no callback between: the
        // stock seat's streak of `chooseSpellAbilityToPlay`.
        for (final Seat seat : Seat.values()) {
            final PlayerController c = sit(seat, seat == Seat.V2);
            final int at = run(TRIP, i -> c.chooseSpellAbilityToPlay());
            capped(seat + " priority", at, TRIP, "loop:chooseSpellAbilityToPlay");
            closeFrame();
        }
    }

    @Test
    public void afterTheCapV2sSeatAnswersTheLeastAndAsksNoAnswererAndWritesNothing() {
        final PlayerController c = sit(Seat.V2, true);
        run(TRIP, i -> c.chooseNumber(sa, "t", 0, 3));
        AssertJUnit.assertTrue(game.isGameOver());
        final int asked = script.seen.size();
        final int written = lines.size();
        AssertJUnit.assertEquals("the least answer", 0, c.chooseNumber(sa, "t", 0, 3));
        AssertJUnit.assertEquals("no answerer is asked after the cap", asked, script.seen.size());
        AssertJUnit.assertEquals("nothing is written after the cap", written, lines.size());
        final List<String> ends = new ArrayList<>();
        V2Frame.endGame(game, "cap", game.getAnvilCapReason(), List.of(), -1, 1, 0);
        for (final String l : lines) {
            if (l.startsWith("{\"k\":\"end\"")) {
                ends.add(l);
            }
        }
        AssertJUnit.assertEquals(1, ends.size());
        AssertJUnit.assertTrue(ends.get(0), ends.get(0).contains("\"loop\":{\"cb\":\"chooseNumber\",\"streak\":256}"));
        AssertJUnit.assertTrue(ends.get(0), ends.get(0).contains("\"reason\":\"loop:chooseNumber\""));
    }
}
