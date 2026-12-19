package forge.ai.anvil;

import forge.game.card.Card;
import forge.game.cost.*;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/**
 * The cost decisions of a seat v2's controller holds: one for each part of a cost the engine pays. Each is the
 * seat's own ({@link V2CostDecision}, a person's decision put as asks) where the callback is an ask of the seat's,
 * and the heuristic's beneath a listing or a cost test and at a fault of a step, by the controller's one road to
 * it under the part's name. The file was written once from ICostVisitor at the pin and is
 * ordinary source since.
 */
class V2Costs extends CostDecisionMakerBase {
    private final V2Controller seat;
    private final CostDecisionMakerBase stock;
    /** The seat's own decisions, as asks (interface version 5, point 17); null: every part is the heuristic's. */
    private final CostDecisionMakerBase mine;

    V2Costs(V2Controller seat, Player player, boolean effect, SpellAbility ability, Card source,
            CostDecisionMakerBase stock, CostDecisionMakerBase mine) {
        super(player, effect, ability, source);
        this.seat = seat;
        this.stock = stock;
        this.mine = mine;
    }

    /** A person's parts are paid as each is decided, and the seat's are a person's. A cost tested beneath a
     *  listing is the heuristic's whole. */
    /** The seat's own decision maker, told that a new part begins. */
    private forge.game.cost.CostDecisionMakerBase mine() {
        if (mine instanceof V2CostDecision) {
            ((V2CostDecision) mine).part();
        }
        return mine;
    }

    @Override
    public boolean paysRightAfterDecision() {
        return mine != null && seat.asksCosts() ? mine.paysRightAfterDecision() : stock.paysRightAfterDecision();
    }

    @Override
    public PaymentDecision visit(CostBehold cost) {
        return seat.cost("cost:CostBehold()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostBeholdExile cost) {
        return seat.cost("cost:CostBeholdExile()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostGainControl cost) {
        return seat.cost("cost:CostGainControl()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostChooseColor cost) {
        return seat.cost("cost:CostChooseColor()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostChooseCreatureType cost) {
        return seat.cost("cost:CostChooseCreatureType()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostCollectEvidence cost) {
        return seat.cost("cost:CostCollectEvidence()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostDiscard cost) {
        return seat.cost("cost:CostDiscard()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostDamage cost) {
        return seat.cost("cost:CostDamage()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostDraw cost) {
        return seat.cost("cost:CostDraw()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostExile cost) {
        return seat.cost("cost:CostExile()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostExileFromStack cost) {
        return seat.cost("cost:CostExileFromStack()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostExiledMoveToGrave cost) {
        return seat.cost("cost:CostExiledMoveToGrave()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostExert cost) {
        return seat.cost("cost:CostExert()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostEnlist cost) {
        return seat.cost("cost:CostEnlist()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostFlipCoin cost) {
        return seat.cost("cost:CostFlipCoin()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostForage cost) {
        return seat.cost("cost:CostForage()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostRollDice cost) {
        return seat.cost("cost:CostRollDice()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostMill cost) {
        return seat.cost("cost:CostMill()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostAddMana cost) {
        return seat.cost("cost:CostAddMana()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPayLife cost) {
        return seat.cost("cost:CostPayLife()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPayEnergy cost) {
        return seat.cost("cost:CostPayEnergy()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostGainLife cost) {
        return seat.cost("cost:CostGainLife()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPartMana cost) {
        return seat.cost("cost:CostPartMana()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPromiseGift cost) {
        return seat.cost("cost:CostPromiseGift()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPutCardToLib cost) {
        return seat.cost("cost:CostPutCardToLib()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostTap cost) {
        return seat.cost("cost:CostTap()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostSacrifice cost) {
        return seat.cost("cost:CostSacrifice()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostReturn cost) {
        return seat.cost("cost:CostReturn()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostReveal cost) {
        return seat.cost("cost:CostReveal()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostRevealChosen cost) {
        return seat.cost("cost:CostRevealChosen()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostRemoveAnyCounter cost) {
        return seat.cost("cost:CostRemoveAnyCounter()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostRemoveCounter cost) {
        return seat.cost("cost:CostRemoveCounter()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPutCounter cost) {
        return seat.cost("cost:CostPutCounter()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPutCounterYou cost) {
        return seat.cost("cost:CostPutCounterYou()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostUntapType cost) {
        return seat.cost("cost:CostUntapType()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostUntap cost) {
        return seat.cost("cost:CostUntap()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostUnattach cost) {
        return seat.cost("cost:CostUnattach()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostTapType cost) {
        return seat.cost("cost:CostTapType()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPayShards cost) {
        return seat.cost("cost:CostPayShards()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostBlight cost) {
        return seat.cost("cost:CostBlight()", mine == null ? null : () -> mine().visit(cost), () -> stock.visit(cost));
    }

}
