package forge.ai.anvil;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.PlayerController;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * Two asks of the seat at a fault (registry O-203; checker B's N2 and N3 of 12-21): a search for several cards
 * takes the heuristic's single picks, where its own method for several returns null, and a number or a yes-no with
 * a map of parameters is asked once.
 */
public class V2FaultRoadsTest extends V2SeatFixture {

    private static void say(final String s) {
        System.out.println("[faults] " + s);
    }

    private Game brainstorm(final boolean recorder, final Script script, final StringBuilder sb) {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bs = addCardToZone("Brainstorm", p, ZoneType.Hand);
        addCardToZone("Grizzly Bears", p, ZoneType.Hand);
        addCardToZone("Forest", p, ZoneType.Hand);
        for (int i = 0; i < 6; i++) {
            addCardToZone("Island", p, ZoneType.Library);
        }
        if (recorder) {
            p.dangerouslySetController(new V2Recorder(game, p, p.getLobbyPlayer()));
        } else {
            sit(game, p, script);
        }
        frame(game);
        final int hand0 = p.getCardsIn(ZoneType.Hand).size();
        final int lib0 = p.getCardsIn(ZoneType.Library).size();
        final SpellAbility sa = bs.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        game.getAction().moveToStack(bs, sa);
        AbilityUtils.resolve(sa);
        sb.append("hand ").append(hand0).append("->").append(p.getCardsIn(ZoneType.Hand).size()).append(", library ")
                .append(lib0).append("->").append(p.getCardsIn(ZoneType.Library).size()).append("; asks:");
        for (final Dec d : decs()) {
            if (d.cb.contains("ForZoneChange") || d.cb.startsWith("confirmAction")) {
                sb.append("\n    ").append(d.name()).append(" form=").append(d.form).append(" min=").append(d.min)
                        .append(" max=").append(d.max).append(" ret=").append(ret(d.s));
            }
        }
        return game;
    }

    /** The asks of a line of {@link #brainstorm}, without what was answered. */
    private static String asks(final StringBuilder said) {
        return said.substring(said.indexOf("; asks:")).replaceAll(" ret=.*", "");
    }

    @Test
    public void aSearchForSeveralCardsAtAFaultIsTheHeuristicsSinglePicks() {
        final StringBuilder served = new StringBuilder();
        final Script s1 = new Script();
        Game g = brainstorm(false, s1, served);
        say("N2 v2 seat, answered: " + served + "\n  counters " + counters(g));
        closeFrame();
        final StringBuilder rec = new StringBuilder();
        g = brainstorm(true, null, rec);
        say("N2 recorded heuristic seat: " + rec);
        closeFrame();
        final String asked = asks(served);
        AssertJUnit.assertEquals("a put-back of two is two asks", 3, asked.split("\n").length);
        AssertJUnit.assertEquals("the served seat is asked what a recorded seat writes", asks(rec), asked);
        final StringBuilder faulted = new StringBuilder();
        final Script s2 = new Script();
        s2.on("chooseSingleCardForZoneChange", null, a -> FAULT);
        g = brainstorm(false, s2, faulted);
        final Map<String, Integer> n = counters(g);
        say("N2 v2 seat, the ask faulted: " + faulted + "\n  counters " + n);
        // Brainstorm draws three and puts back two, whoever answers: the hand ends one card smaller than it began
        // (Brainstorm itself is on the stack). Hand 3 -> 2+3-2 = 3.
        AssertJUnit.assertTrue("at a fault the mandatory put-back puts back nothing: " + faulted,
                faulted.toString().startsWith("hand 3->3"));
    }

    @Test
    public void anOverloadWithParametersAtAFaultAsksOnce() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card bolt = addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        final SpellAbility sa = bolt.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        final Script script = new Script();
        script.on("chooseNumber(SpellAbility,String,int,int,Map)", null, a -> FAULT);
        script.on("chooseNumber(SpellAbility,String,int,int)", null, a -> List.of(a.hi));
        script.on("chooseBinary(SpellAbility,String,BinaryChoiceType,Map)", null, a -> FAULT);
        script.on("chooseBinary(SpellAbility,String,BinaryChoiceType,Boolean)", null, a -> List.of(1));
        final V2Controller c = sit(game, p, script);
        frame(game);
        final int v = c.chooseNumber(sa, "how many", 0, 3, new HashMap<>());
        final int nAfterNumber = script.seen.size();
        final boolean yes = c.chooseBinary(sa, "which", PlayerController.BinaryChoiceType.HeadsOrTails,
                new HashMap<String, Object>());
        final List<Dec> ds = decs();
        final StringBuilder sb = new StringBuilder();
        for (final Dec d : ds) {
            sb.append("\n    ").append(d.cb).append(" call=").append(d.call).append(" par=").append(d.par)
                    .append(" ret=").append(ret(d.s));
        }
        say("N3 chooseNumber(Map) at a fault returned " + v + "; the answerer was asked " + nAfterNumber
                + " times for it; chooseBinary(Map) returned " + yes + "; asks put " + script.seen.size()
                + "\n  answerer saw " + script.dump() + "\n  frame" + sb + "\n  counters " + counters(game));
        AssertJUnit.assertEquals("one ask for one call of chooseNumber(Map)", 1, nAfterNumber);
    }

    /** An ask whose refused answer is in `out` faults, and the heuristic gives the refused answer again: it is no
     *  answer of the ask, so the row says who failed it and holds none. */
    @Test
    public void aFaultsHeuristicAnswerThatIsExcludedIsNotWritten() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card charm = addCardToZone("Izzet Charm", p, ZoneType.Hand);
        final SpellAbility sa = charm.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        final List<forge.game.spellability.AbilitySub> modes =
                sa.getAdditionalAbilityList("Choices");
        AssertJUnit.assertEquals(3, modes.size());
        final String cb = "chooseModeForAbility";
        final Script script = new Script();
        script.on(cb, null, a -> a.out.isEmpty() ? List.of(0) : FAULT);
        final V2Controller c = sit(game, p, script);
        frame(game);
        final V2Asks asks = new V2Asks(c, script);
        final List<forge.game.spellability.AbilitySub> first = List.of(modes.get(0));
        try (V2Asks.Scope sc = asks.excl()) {
            asks.chooseModeForAbility(sa, modes, 1, 1, false, () -> first);
            AssertJUnit.assertFalse(asks.refusedIn(sc, cb));
            sc.ex.begin();
            AssertJUnit.assertEquals("the heuristic's answer is played all the same", first,
                    asks.chooseModeForAbility(sa, modes, 1, 1, false, () -> first));
        }
        final List<Dec> ds = decs(cb, null);
        AssertJUnit.assertEquals(2, ds.size());
        AssertJUnit.assertTrue(ds.get(1).line, ds.get(1).line.contains("\"out\":[[0]]"));
        final String row = lines.stream().filter(l -> l.startsWith("{\"k\":\"ret\",\"s\":" + ds.get(1).s + ","))
                .findFirst().orElse("");
        AssertJUnit.assertTrue(row, row.contains("\"by\":\"fault\""));
        AssertJUnit.assertFalse("an excluded answer is no answer of the ask: " + row, row.contains("\"ans\""));
        AssertJUnit.assertEquals(Integer.valueOf(1), counters(game).get("fault_excluded:" + ds.get(1).cb));
    }
}
