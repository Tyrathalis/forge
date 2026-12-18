package forge.ai.anvil;

import forge.game.card.Card;
import forge.game.cost.*;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/**
 * The cost decisions of a seat v2's controller holds: one for each part of a cost the engine pays. Each is the
 * heuristic's until it is built as an ask, and each call of the heuristic goes down the controller's one road to
 * it, counted as coverage under the part's name. The file was written once from ICostVisitor at the pin and is
 * ordinary source since.
 */
class V2Costs extends CostDecisionMakerBase {
    private final V2Base seat;
    private final CostDecisionMakerBase stock;

    V2Costs(V2Base seat, Player player, boolean effect, SpellAbility ability, Card source,
            CostDecisionMakerBase stock) {
        super(player, effect, ability, source);
        this.seat = seat;
        this.stock = stock;
    }

    @Override
    public boolean paysRightAfterDecision() {
        return stock.paysRightAfterDecision();
    }

    @Override
    public PaymentDecision visit(CostBehold cost) {
        return seat.stock("cost:CostBehold()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostBeholdExile cost) {
        return seat.stock("cost:CostBeholdExile()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostGainControl cost) {
        return seat.stock("cost:CostGainControl()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostChooseColor cost) {
        return seat.stock("cost:CostChooseColor()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostChooseCreatureType cost) {
        return seat.stock("cost:CostChooseCreatureType()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostCollectEvidence cost) {
        return seat.stock("cost:CostCollectEvidence()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostDiscard cost) {
        return seat.stock("cost:CostDiscard()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostDamage cost) {
        return seat.stock("cost:CostDamage()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostDraw cost) {
        return seat.stock("cost:CostDraw()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostExile cost) {
        return seat.stock("cost:CostExile()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostExileFromStack cost) {
        return seat.stock("cost:CostExileFromStack()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostExiledMoveToGrave cost) {
        return seat.stock("cost:CostExiledMoveToGrave()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostExert cost) {
        return seat.stock("cost:CostExert()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostEnlist cost) {
        return seat.stock("cost:CostEnlist()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostFlipCoin cost) {
        return seat.stock("cost:CostFlipCoin()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostForage cost) {
        return seat.stock("cost:CostForage()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostRollDice cost) {
        return seat.stock("cost:CostRollDice()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostMill cost) {
        return seat.stock("cost:CostMill()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostAddMana cost) {
        return seat.stock("cost:CostAddMana()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPayLife cost) {
        return seat.stock("cost:CostPayLife()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPayEnergy cost) {
        return seat.stock("cost:CostPayEnergy()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostGainLife cost) {
        return seat.stock("cost:CostGainLife()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPartMana cost) {
        return seat.stock("cost:CostPartMana()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPromiseGift cost) {
        return seat.stock("cost:CostPromiseGift()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPutCardToLib cost) {
        return seat.stock("cost:CostPutCardToLib()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostTap cost) {
        return seat.stock("cost:CostTap()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostSacrifice cost) {
        return seat.stock("cost:CostSacrifice()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostReturn cost) {
        return seat.stock("cost:CostReturn()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostReveal cost) {
        return seat.stock("cost:CostReveal()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostRevealChosen cost) {
        return seat.stock("cost:CostRevealChosen()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostRemoveAnyCounter cost) {
        return seat.stock("cost:CostRemoveAnyCounter()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostRemoveCounter cost) {
        return seat.stock("cost:CostRemoveCounter()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPutCounter cost) {
        return seat.stock("cost:CostPutCounter()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPutCounterYou cost) {
        return seat.stock("cost:CostPutCounterYou()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostUntapType cost) {
        return seat.stock("cost:CostUntapType()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostUntap cost) {
        return seat.stock("cost:CostUntap()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostUnattach cost) {
        return seat.stock("cost:CostUnattach()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostTapType cost) {
        return seat.stock("cost:CostTapType()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostPayShards cost) {
        return seat.stock("cost:CostPayShards()", () -> stock.visit(cost));
    }

    @Override
    public PaymentDecision visit(CostBlight cost) {
        return seat.stock("cost:CostBlight()", () -> stock.visit(cost));
    }

}
