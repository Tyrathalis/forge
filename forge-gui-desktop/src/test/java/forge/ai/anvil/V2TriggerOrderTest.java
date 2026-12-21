package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * The order of simultaneous triggers has one meaning on every seat (registry O-202; the user, 12-21): the first
 * item of the order ask's answer resolves first. Soul Warden and Impact Tremors trigger together when a creature
 * enters (checker B's N1): on v2's seat, on a recorded heuristic seat and at a fault of v2's ask, the card the
 * written answer names first is on top of the stack.
 */
public class V2TriggerOrderTest extends V2SeatFixture {

    private static String top(final Game g) {
        final SpellAbility sa = g.getStack().isEmpty() ? null : g.getStack().peekAbility();
        return sa == null ? "empty" : sa.getHostCard().getName();
    }

    private Card[] board(final Game game, final Player p) {
        final Card warden = addCard("Soul Warden", p);
        final Card tremors = addCard("Impact Tremors", p);
        game.getTriggerHandler().resetActiveTriggers();
        return new Card[] {warden, tremors};
    }

    private void enter(final Game game, final Player p) {
        final Card bears = addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        game.getAction().moveToPlay(bears, p, null, null);
        round(game);
    }

    /** The name of the card the frame's order answer names first. */
    private String first(final Card[] b) {
        final List<Dec> d = decs("orderSimultaneousSa", null);
        AssertJUnit.assertEquals("one order ask" + dumpDecs(), 1, d.size());
        final String line = d.get(0).line;
        final int at = line.indexOf(",\"opts\":[");
        final int w = line.indexOf(e(b[0]), at);
        final int t = line.indexOf(e(b[1]), at);
        AssertJUnit.assertTrue("both triggers are options: " + line, at >= 0 && w >= 0 && t >= 0);
        final String ret = ret(d.get(0).s);
        final Matcher m = Pattern.compile("\\d+").matcher(ret.substring(ret.indexOf('[')));
        AssertJUnit.assertTrue("an answer: " + ret, m.find());
        final int pick = Integer.parseInt(m.group());
        final Card[] inOrder = w < t ? b : new Card[] {b[1], b[0]};
        System.out.println("[order] answer " + ret + " names " + inOrder[pick].getName() + " first; top " + top(game(d)));
        return inOrder[pick].getName();
    }

    private Game last;

    private Game game(final Object unused) {
        return last;
    }

    @Test
    public void onV2sSeatTheFirstItemResolvesFirst() {
        final Game game = last = initAndCreateGame();
        final Player p = seatOf(game);
        final Card[] b = board(game, p);
        final Script script = new Script();
        script.on("orderSimultaneousSa", null, a -> picks(a, e(b[1]), e(b[0])));
        sit(game, p, script);
        frame(game);
        enter(game, p);
        AssertJUnit.assertEquals("Impact Tremors was named first", "Impact Tremors", first(b));
        AssertJUnit.assertEquals("the first item is on top", "Impact Tremors", top(game));
    }

    @Test
    public void onARecordedSeatTheFirstItemResolvesFirst() {
        final Game game = last = initAndCreateGame();
        final Player p = seatOf(game);
        final Card[] b = board(game, p);
        final List<String> pushed = new ArrayList<>();
        p.dangerouslySetController(new V2Recorder(game, p, p.getLobbyPlayer()) {
            @Override
            public List<SpellAbility> orderSimultaneousSa(final List<SpellAbility> l) {
                final List<SpellAbility> out = super.orderSimultaneousSa(l);
                for (final SpellAbility sa : out) {
                    pushed.add(sa.getHostCard().getName());
                }
                return out;
            }
        });
        frame(game);
        enter(game, p);
        AssertJUnit.assertEquals("two triggers on the stack", 2, game.getStack().size());
        AssertJUnit.assertEquals("the written answer's first item is on top", top(game), first(b));
        AssertJUnit.assertEquals("the heuristic pushed its own order, whose last item is on top", top(game),
                pushed.get(pushed.size() - 1));
    }

    @Test
    public void atAFaultTheHeuristicsOrderIsPushedAsTheHeuristicPushesIt() {
        // the recorded seat's stack for this board is the heuristic's own
        final Game ref = initAndCreateGame();
        final Player rp = seatOf(ref);
        board(ref, rp);
        rp.dangerouslySetController(new V2Recorder(ref, rp, rp.getLobbyPlayer()));
        frame(ref);
        enter(ref, rp);
        final String heuristicTop = top(ref);

        final Game game = last = initAndCreateGame();
        final Player p = seatOf(game);
        final Card[] b = board(game, p);
        final Script script = new Script();
        script.on("orderSimultaneousSa", null, a -> FAULT);
        sit(game, p, script);
        frame(game);
        enter(game, p);
        AssertJUnit.assertEquals("two triggers on the stack", 2, game.getStack().size());
        AssertJUnit.assertEquals("the heuristic's order stands as the heuristic would have pushed it", heuristicTop,
                top(game));
        AssertJUnit.assertEquals("the written answer's first item is on top", top(game), first(b));
    }
}
