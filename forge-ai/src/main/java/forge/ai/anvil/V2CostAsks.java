package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;

import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/**
 * The asks of a cost's parts for the model's seat (v2 interface, version 5, point 17): what a person's cost
 * decision ({@link V2CostDecision}) asks its screen is put to the seat. An ask is filed under the callback that
 * hands the engine the decision maker, and its step is the part's name and the step's, {@code CostSacrifice.cards}.
 *
 * The seat has chosen to pay before a part is decided (it chose the action, or said yes to the payment), so a
 * confirmation that only repeats that choice is answered yes and is no ask. A set the part's own test of the
 * whole refuses is closed by a `redo` and asked again; when the asks run out the part declines, as a person's
 * does who confirms such a set.
 */
final class V2CostAsks implements V2CostDecision.Chooser {
    static final String CB = "getCostDecisionMaker(Player,SpellAbility,boolean,String)";

    private final V2Asks asks;

    V2CostAsks(V2Asks asks) {
        this.asks = asks;
    }

    @Override
    public List<Card> cards(String part, String step, SpellAbility sa, List<Card> options0, int min, int max,
            boolean optional, Predicate<List<Card>> whole) {
        final List<Card> options = new ArrayList<>(options0);
        options.sort((x, y) -> Integer.compare(x.getId(), y.getId()));
        final String name = part + "." + step;
        try (V2Asks.Scope sc = asks.excl()) {
        for (int tries = 0; tries <= V2Asks.REASKS; tries++) {
            sc.ex.begin();
            // The picks of one part are steps of one invocation, so that a fault at a later pick closes them all
            // when the heuristic decides the part anew. A set the part tests whole is an invocation of its own:
            // its refusal takes back that set and nothing picked before it.
            final boolean shared = tries == 0 && whole == null && open != null;
            try (V2Asks.Call call = shared ? asks.reopen(open, CB) : asks.call(CB, tries)) {
                final List<Card> chosen;
                try {
                    chosen = asks.set(CB, name, tries == 0 ? asks.obs(options, null) : null, options, min, max, sa,
                            null, whole != null, V2Asks.<List<Card>>noStock());
                } catch (V2Asks.StepFault e) {
                    asks.redo(call, "fault:" + (e.why == null ? "record" : e.why));
                    throw e;
                }
                if (whole == null) {
                    open = call;
                    return chosen;
                }
                if (whole.test(chosen)) {
                    return chosen;
                }
                asks.count("whole_refused:" + CB);
                // the refused set is excluded from the asks that follow (interface version 6, point 1)
                final boolean spent = asks.refusedIn(sc, CB, tries >= V2Asks.REASKS);
                asks.redo(call, "refused");
                if (spent) {
                    break;
                }
            }
        }
        }
        asks.count("cost_declined:" + name);
        return null;
    }

    @Override
    public boolean confirm(String part, String step, SpellAbility sa) {
        asks.count("cost_confirmed:" + part);
        return true;
    }

    @Override
    public Player player(String part, String step, SpellAbility sa, List<Player> options, boolean optional) {
        try (V2Asks.Call call = open != null ? asks.reopen(open, CB) : asks.call(CB)) {
            final Player chosen;
            try {
                chosen = asks.one(CB, part + "." + step, null, false, asks.obs(), options, false, sa,
                        V2Asks.<Player>noStock());
            } catch (V2Asks.StepFault e) {
                asks.redo(call, "fault:" + (e.why == null ? "record" : e.why));
                throw e;
            }
            open = call;
            return chosen;
        }
    }

    /** The invocation the picks of the part being decided share; null before its first pick. */
    private V2Asks.Call open;

    @Override
    public void part() {
        open = null;
        if (asks.tape != null) {
            asks.tape.nextPart();
        }
    }
}
