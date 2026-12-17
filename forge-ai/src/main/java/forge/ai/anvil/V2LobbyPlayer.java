package forge.ai.anvil;

import java.util.Set;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.player.Player;

/** A seat the stock heuristic plays through the recording controller of the v2 frame writer. */
public class V2LobbyPlayer extends LobbyPlayerAi {
    private final AnvilBridge bridge;
    private final Set<String> bridgedTags;

    public V2LobbyPlayer(String name, AnvilBridge bridge, Set<String> bridgedTags) {
        super(name, null);
        this.bridge = bridge;
        this.bridgedTags = bridgedTags;
    }

    @Override
    public Player createIngamePlayer(Game game, final int id) {
        Player p = new Player(getName(), game, id);
        p.setFirstController(new V2Controller(game, p, this, bridge, bridgedTags));
        return p;
    }
}
