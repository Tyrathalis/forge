package forge.ai.anvil;

import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * A cast by an effect the seat agreed to at the effect's own question is one attempt from that agreement (registry
 * O-193; the reviews of 12-21, live game 16 of the deeper audit): a Miracle the seat says yes to and cannot pay
 * for is asked once, and the mark that drops the refused cast begins at that yes.
 */
public class V2MiracleTest extends V2SeatFixture {

    @Test
    public void aRefusedMiracleCastDropsItsYes() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCardToZone("Temporal Mastery", p, ZoneType.Library);
        final Script script = new Script();
        script.on("", null, a -> a.form.equals("yes_no") ? List.of(1) : a.firstOpen());
        sit(game, p, script);
        frame(game);
        p.drawCard();
        for (int i = 0; i < 6; i++) {
            round(game);
        }
        final List<Dec> confirm = decs("confirmAction", null);
        final List<Dec> play = decs("playSaFromPlayEffect", null);
        final List<String> drops = marks("drop");
        System.out.println("[miracle] asks " + script.dump() + "\n drops " + drops + "\n counters " + counters(game));
        AssertJUnit.assertFalse("the seat was asked whether to cast" + dumpDecs(), confirm.isEmpty());
        AssertJUnit.assertTrue("the cast is asked once, at the effect's question" + dumpDecs(), play.isEmpty());
        AssertJUnit.assertEquals("one refused cast: " + drops, 1, drops.size());
        final long yes = confirm.get(confirm.size() - 1).s;
        AssertJUnit.assertTrue("the drop begins at the yes (" + yes + "): " + drops.get(0),
                drops.get(0).contains("\"from\":" + yes + ",") && drops.get(0).contains("cast_refused"));
    }
}
