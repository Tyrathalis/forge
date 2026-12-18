package forge.ai.anvil;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.player.Player;

/** A seat the stock heuristic plays through the recording controller of the v2 frame writer. */
public class V2LobbyPlayer extends LobbyPlayerAi {
    public V2LobbyPlayer(String name) {
        super(name, null);
    }

    @Override
    public Player createIngamePlayer(Game game, final int id) {
        Player p = new Player(getName(), game, id);
        p.setFirstController(new V2Recorder(game, p, this));
        return p;
    }
}
