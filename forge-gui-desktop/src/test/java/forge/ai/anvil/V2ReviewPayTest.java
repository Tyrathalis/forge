package forge.ai.anvil;

import java.util.Map;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/** Review cases: boards where a payable cost is not paid by the seat. */
public class V2ReviewPayTest extends V2SeatFixture {

    /** A card exiled with Intellect Devourer is cast with mana spent as though of any colour: {1}{U}{U} from three
     *  Mountains is payable (the heuristic pays it), so the cast must stand. */
    @Test
    public void manaOfAnyColourFromAMayPlayOptionPaysTheCast() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Player o = oppOf(game);
        final Card dev = addCard("Intellect Devourer", p);
        addCards("Mountain", 3, p);
        final Card warrior = addCardToZone("Phantom Warrior", o, ZoneType.Exile);
        warrior.setExiledWith(dev);
        warrior.setExiledBy(p);
        dev.addExiledCard(warrior);
        game.getAction().checkStaticAbilities();
        final Script script = new Script().play(warrior);
        sit(game, p, script);
        frame(game);
        round(game);
        final Map<String, Integer> n = noStock(game);
        AssertJUnit.assertEquals("the cast is payable with three Mountains as mana of any colour: counters " + n
                + script.dump() + dumpDecs(), ZoneType.Stack, zone(game, warrior));
    }

    /** Vault Skirge {1}{B/P}: the seat pays the Phyrexian part with life, then its answer to the next step faults
     *  and the heuristic pays the {1}. The cast stands, so the 2 life the seat chose must be paid. */
    @Test
    public void lifeChosenForAPhyrexianPartIsPaidWhenALaterStepFaults() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Mountain", p);
        addCard("Forest", p);
        final Card skirge = addCardToZone("Vault Skirge", p, ZoneType.Hand);
        final Script script = new Script().play(skirge);
        final int[] asked = {0};
        script.on("payManaCost", "source", a -> asked[0]++ == 0 ? picks(a, "\"lit\":\"life\"") : FAULT);
        sit(game, p, script);
        frame(game);
        final int life = p.getLife();
        round(game);
        AssertJUnit.assertEquals("the cast stands" + script.dump() + dumpDecs(), ZoneType.Stack, zone(game, skirge));
        AssertJUnit.assertEquals("the life chosen for {B/P} is paid: counters " + noStock(game), life - 2, p.getLife());
    }
}
