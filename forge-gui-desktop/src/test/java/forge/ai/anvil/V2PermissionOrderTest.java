package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.staticability.StaticAbility;
import forge.game.zone.ZoneType;

/** The options that permissions to play one card give are listed in the order the permissions were made, whatever the
 *  ids of the abilities that grant them: an id counts on from one game of a process to the next, so an order by its
 *  hash differs with the launch. */
public class V2PermissionOrderTest extends V2SeatFixture {
    @Test
    public void permissionsAreListedInTheOrderTheyWereMade() {
        // a new game each time, so that the ids stand elsewhere in the table and some pair is turned round
        for (int i = 0; i < 20; i++) {
            final Game game = initAndCreateGame();
            final Player p = game.getPlayers().get(0);
            game.getPhaseHandler().devModeSet(PhaseType.MAIN1, p);
            final Card first = addCardToZone("Icetill Explorer", p, ZoneType.Battlefield);
            for (int k = 0; k < i; k++) {
                StaticAbility.create("Mode$ Continuous | Description$ x", first, first.getCurrentState(), true);
            }
            final Card second = addCardToZone("Icetill Explorer", p, ZoneType.Battlefield);
            final Card land = addCardToZone("Forest", p, ZoneType.Graveyard);
            game.getAction().checkStateEffects(true);
            final List<String> got = new ArrayList<>();
            for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
                if (b.id.contains("\"e\":" + land.getId() + "}")) {
                    got.add(b.occ);
                }
            }
            AssertJUnit.assertEquals("game " + i, List.of("\"perm\":{\"e\":" + first.getId() + "}",
                    "\"perm\":{\"e\":" + second.getId() + "}"), got);
        }
    }
}
