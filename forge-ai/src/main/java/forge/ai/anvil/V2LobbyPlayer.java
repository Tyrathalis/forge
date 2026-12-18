package forge.ai.anvil;

import forge.ai.LobbyPlayerAi;
import forge.game.Game;
import forge.game.player.Player;

/** A seat of a game written in v2's frames: the heuristic's through the recording controller, or the model's
 *  through v2's controller when the seat has an answerer. */
public class V2LobbyPlayer extends LobbyPlayerAi {
    private final V2Answerer answerer;
    /** The seed of the seat's own draws, which are the environment's and not the answerer's (the stops' share). */
    private final long seed;

    public V2LobbyPlayer(String name) {
        this(name, null, 0);
    }

    public V2LobbyPlayer(String name, V2Answerer answerer, long seed) {
        super(name, null);
        this.answerer = answerer;
        this.seed = seed;
    }

    @Override
    public Player createIngamePlayer(Game game, final int id) {
        Player p = new Player(getName(), game, id);
        p.setFirstController(answerer == null ? new V2Recorder(game, p, this)
                : new V2Controller(game, p, this, answerer, seed));
        return p;
    }
}
