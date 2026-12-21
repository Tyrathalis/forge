package forge.ai.anvil;

import com.google.common.collect.ListMultimap;
import com.google.common.collect.Multimap;
import forge.LobbyPlayer;
import forge.card.ColorSet;
import forge.card.ICardFace;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.deck.Deck;
import forge.deck.DeckSection;
import forge.game.*;
import forge.game.ability.effects.RollDiceEffect;
import forge.game.card.*;
import forge.game.card.sticker.Sticker;
import forge.game.combat.Combat;
import forge.game.cost.*;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.Mana;
import forge.game.mana.ManaConversionMatrix;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.*;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.PlayerZone;
import forge.game.zone.ZoneType;
import forge.item.PaperCard;
import forge.util.ITriggerEvent;
import forge.util.collect.FCollectionView;
import org.apache.commons.lang3.tuple.ImmutablePair;
import org.apache.commons.lang3.tuple.Pair;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import forge.ai.PlayerControllerAi;
import forge.game.player.*;

/**
 * Every decision of the engine, answered by the heuristic under a coverage count: the floor v2's controller is built
 * up from. A callback v2 answers itself is overridden in {@link V2Controller}; what is left here is what the model's
 * seat does not answer yet, and each call of it is counted by callback in the game's end record. The file was
 * written once from PlayerController's abstract methods at the pin and is ordinary source since.
 */
abstract class V2Base extends PlayerController {
    V2Base(Game game, Player p, LobbyPlayer lp) {
        super(game, p, lp);
    }

    /** The heuristic's controller for this seat, installed as the seat's controller for the length of a call. */
    abstract PlayerControllerAi ai();

    /** Runs a call of the heuristic, counted under the callback's name. */
    abstract <T> T stock(String callback, java.util.function.Supplier<T> call);

    @Override
    public SpellAbility getAbilityToPlay(Card hostCard, List<SpellAbility> abilities, ITriggerEvent triggerEvent) {
        return stock("getAbilityToPlay(Card,List,ITriggerEvent)", () -> ai().getAbilityToPlay(hostCard, abilities, triggerEvent));
    }

    @Override
    public void playSpellAbilityNoStack(SpellAbility effectSA, boolean mayChoseNewTargets) {
        stock("playSpellAbilityNoStack(SpellAbility,boolean)", () -> {
            ai().playSpellAbilityNoStack(effectSA, mayChoseNewTargets);
            return null;
        });
    }

    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        return stock("orderSimultaneousSa(List)", () -> ai().orderSimultaneousSa(activePlayerSAs));
    }

    @Override
    public void orderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
        stock("orderAndPlaySimultaneousSa(List)", () -> {
            ai().orderAndPlaySimultaneousSa(activePlayerSAs);
            return null;
        });
    }

    @Override
    public boolean playTrigger(Card host, WrappedAbility wrapperAbility, boolean isMandatory) {
        return stock("playTrigger(Card,WrappedAbility,boolean)", () -> ai().playTrigger(host, wrapperAbility, isMandatory));
    }

    @Override
    public boolean playSaFromPlayEffect(SpellAbility tgtSA) {
        return stock("playSaFromPlayEffect(SpellAbility)", () -> ai().playSaFromPlayEffect(tgtSA));
    }

    @Override
    public List<PaperCard> sideboard(final Deck deck, GameType gameType, String message) {
        Census.entered(getGame(), getPlayer(), "sideboard", "message", message);
        return stock("sideboard(Deck,GameType,String)", () -> ai().sideboard(deck, gameType, message));
    }

    @Override
    public List<PaperCard> chooseCardsYouWonToAddToDeck(List<PaperCard> losses) {
        Census.entered(getGame(), getPlayer(), "chooseCardsYouWonToAddToDeck", "losses", Census.sz(losses));
        return stock("chooseCardsYouWonToAddToDeck(List)", () -> ai().chooseCardsYouWonToAddToDeck(losses));
    }

    @Override
    public Map<Card, Integer> assignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining, int damageDealt, GameEntity defender, boolean overrideOrder) {
        return stock("assignCombatDamage(Card,CardCollectionView,CardCollectionView,int,GameEntity,boolean)", () -> ai().assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder));
    }

    @Override
    public Map<GameEntity, Integer> divideShield(Card effectSource, Map<GameEntity, Integer> affected, int shieldAmount) {
        Census.entered(getGame(), getPlayer(), "divideShield", "effectSource", Census.str(effectSource), "affected", Census.sz(affected), "shieldAmount", shieldAmount);
        return stock("divideShield(Card,Map,int)", () -> ai().divideShield(effectSource, affected, shieldAmount));
    }

    @Override
    public Map<Byte, Integer> specifyManaCombo(SpellAbility sa, ColorSet colorSet, int manaAmount, boolean different) {
        return stock("specifyManaCombo(SpellAbility,ColorSet,int,boolean)", () -> ai().specifyManaCombo(sa, colorSet, manaAmount, different));
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets, String message) {
        return stock("choosePermanentsToSacrifice(SpellAbility,int,int,CardCollectionView,String)", () -> ai().choosePermanentsToSacrifice(sa, min, max, validTargets, message));
    }

    @Override
    public CardCollectionView choosePermanentsToDestroy(SpellAbility sa, int min, int max, CardCollectionView validTargets, String message) {
        Census.entered(getGame(), getPlayer(), "choosePermanentsToDestroy", "sa", Census.str(sa), "min", min, "max", max, "validTargets", Census.sz(validTargets), "message", message);
        return stock("choosePermanentsToDestroy(SpellAbility,int,int,CardCollectionView,String)", () -> ai().choosePermanentsToDestroy(sa, min, max, validTargets, message));
    }

    @Override
    public Integer announceRequirements(SpellAbility ability, int min, int max, String announce) {
        return stock("announceRequirements(SpellAbility,int,int,String)", () -> ai().announceRequirements(ability, min, max, announce));
    }

    @Override
    public TargetChoices chooseNewTargetsFor(SpellAbility ability, Predicate<GameObject> filter, boolean optional) {
        return stock("chooseNewTargetsFor(SpellAbility,Predicate,boolean)", () -> ai().chooseNewTargetsFor(ability, filter, optional));
    }

    @Override
    public boolean chooseTargetsFor(SpellAbility currentAbility) {
        return stock("chooseTargetsFor(SpellAbility)", () -> ai().chooseTargetsFor(currentAbility));
    }

    @Override
    public Pair<SpellAbilityStackInstance, GameObject> chooseTarget(SpellAbility sa, List<Pair<SpellAbilityStackInstance, GameObject>> allTargets) {
        return stock("chooseTarget(SpellAbility,List)", () -> ai().chooseTarget(sa, allTargets));
    }

    @Override
    public boolean helpPayForAssistSpell(ManaCostBeingPaid cost, SpellAbility sa, int max, int requested) {
        Census.entered(getGame(), getPlayer(), "helpPayForAssistSpell", "sa", Census.str(sa), "max", max, "requested", requested);
        return stock("helpPayForAssistSpell(ManaCostBeingPaid,SpellAbility,int,int)", () -> ai().helpPayForAssistSpell(cost, sa, max, requested));
    }

    @Override
    public Player choosePlayerToAssistPayment(FCollectionView<Player> optionList, SpellAbility sa, String title, int max) {
        Census.entered(getGame(), getPlayer(), "choosePlayerToAssistPayment", "optionList", Census.sz(optionList), "sa", Census.str(sa), "title", title, "max", max);
        return stock("choosePlayerToAssistPayment(FCollectionView,SpellAbility,String,int)", () -> ai().choosePlayerToAssistPayment(optionList, sa, title, max));
    }

    @Override
    public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min, int max, boolean isOptional, Map<String, Object> params) {
        return stock("chooseCardsForEffect(CardCollectionView,SpellAbility,String,int,int,boolean,Map)", () -> ai().chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params));
    }

    @Override
    public CardCollection chooseCardsForEffectMultiple(Map<String, CardCollection> validMap, SpellAbility sa, String title, boolean isOptional) {
        Census.entered(getGame(), getPlayer(), "chooseCardsForEffectMultiple", "validMap", Census.sz(validMap), "sa", Census.str(sa), "title", title, "isOptional", isOptional);
        return stock("chooseCardsForEffectMultiple(Map,SpellAbility,String,boolean)", () -> ai().chooseCardsForEffectMultiple(validMap, sa, title, isOptional));
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal, SpellAbility sa, String title, boolean isOptional, Player relatedPlayer, Map<String, Object> params) {
        return stock("chooseSingleEntityForEffect(FCollectionView,DelayedReveal,SpellAbility,String,boolean,Player,Map)", () -> ai().chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, relatedPlayer, params));
    }

    @Override
    public <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max, DelayedReveal delayedReveal, SpellAbility sa, String title, Player relatedPlayer, Map<String, Object> params) {
        return stock("chooseEntitiesForEffect(FCollectionView,int,int,DelayedReveal,SpellAbility,String,Player,Map)", () -> ai().chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, relatedPlayer, params));
    }

    @Override
    public List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title, int num, Map<String, Object> params) {
        return stock("chooseSpellAbilitiesForEffect(List,SpellAbility,String,int,Map)", () -> ai().chooseSpellAbilitiesForEffect(spells, sa, title, num, params));
    }

    @Override
    public SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title, Map<String, Object> params) {
        return stock("chooseSingleSpellForEffect(List,SpellAbility,String,Map)", () -> ai().chooseSingleSpellForEffect(spells, sa, title, params));
    }

    @Override
    public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options, Card cardToShow, Map<String, Object> params) {
        return stock("confirmAction(SpellAbility,PlayerActionConfirmMode,String,List,Card,Map)", () -> ai().confirmAction(sa, mode, message, options, cardToShow, params));
    }

    @Override
    public boolean confirmBidAction(SpellAbility sa, PlayerActionConfirmMode bidlife, String string, int bid, Player winner) {
        Census.entered(getGame(), getPlayer(), "confirmBidAction", "sa", Census.str(sa), "string", string, "bid", bid, "winner", Census.str(winner));
        return stock("confirmBidAction(SpellAbility,PlayerActionConfirmMode,String,int,Player)", () -> ai().confirmBidAction(sa, bidlife, string, bid, winner));
    }

    @Override
    public boolean confirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA, GameEntity affected, String question) {
        return stock("confirmReplacementEffect(ReplacementEffect,SpellAbility,GameEntity,String)", () -> ai().confirmReplacementEffect(replacementEffect, effectSA, affected, question));
    }

    @Override
    public boolean confirmStaticApplication(Card hostCard, PlayerActionConfirmMode mode, String message, String logic) {
        return stock("confirmStaticApplication(Card,PlayerActionConfirmMode,String,String)", () -> ai().confirmStaticApplication(hostCard, mode, message, logic));
    }

    @Override
    public boolean confirmTrigger(WrappedAbility sa) {
        return stock("confirmTrigger(WrappedAbility)", () -> ai().confirmTrigger(sa));
    }

    @Override
    public List<Card> exertAttackers(List<Card> attackers) {
        Census.entered(getGame(), getPlayer(), "exertAttackers", "attackers", Census.sz(attackers));
        return stock("exertAttackers(List)", () -> ai().exertAttackers(attackers));
    }

    @Override
    public List<Card> enlistAttackers(List<Card> attackers) {
        Census.entered(getGame(), getPlayer(), "enlistAttackers", "attackers", Census.sz(attackers));
        return stock("enlistAttackers(List)", () -> ai().enlistAttackers(attackers));
    }

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        stock("declareAttackers(Player,Combat)", () -> {
            ai().declareAttackers(attacker, combat);
            return null;
        });
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        stock("declareBlockers(Player,Combat)", () -> {
            ai().declareBlockers(defender, combat);
            return null;
        });
    }

    @Override
    public CardCollection orderBlockers(Card attacker, CardCollection blockers) {
        Census.entered(getGame(), getPlayer(), "orderBlockers", "attacker", Census.str(attacker), "blockers", Census.sz(blockers));
        return stock("orderBlockers(Card,CardCollection)", () -> ai().orderBlockers(attacker, blockers));
    }

    @Override
    public CardCollection orderBlocker(final Card attacker, final Card blocker, final CardCollection oldBlockers) {
        Census.entered(getGame(), getPlayer(), "orderBlocker", "attacker", Census.str(attacker), "blocker", Census.str(blocker), "oldBlockers", Census.sz(oldBlockers));
        return stock("orderBlocker(Card,Card,CardCollection)", () -> ai().orderBlocker(attacker, blocker, oldBlockers));
    }

    @Override
    public CardCollection orderAttackers(Card blocker, CardCollection attackers) {
        Census.entered(getGame(), getPlayer(), "orderAttackers", "blocker", Census.str(blocker), "attackers", Census.sz(attackers));
        return stock("orderAttackers(Card,CardCollection)", () -> ai().orderAttackers(blocker, attackers));
    }

    @Override
    public void reveal(CardCollectionView cards, ZoneType zone, Player owner, String messagePrefix, boolean addMsgSuffix) {
        stock("reveal(CardCollectionView,ZoneType,Player,String,boolean)", () -> {
            ai().reveal(cards, zone, owner, messagePrefix, addMsgSuffix);
            return null;
        });
    }

    @Override
    public void reveal(List<CardView> cards, ZoneType zone, PlayerView owner, String messagePrefix, boolean addMsgSuffix) {
        stock("reveal(List,ZoneType,PlayerView,String,boolean)", () -> {
            ai().reveal(cards, zone, owner, messagePrefix, addMsgSuffix);
            return null;
        });
    }

    @Override
    public void notifyOfValue(SpellAbility saSource, GameObject realtedTarget, String value) {
        stock("notifyOfValue(SpellAbility,GameObject,String)", () -> {
            ai().notifyOfValue(saSource, realtedTarget, value);
            return null;
        });
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN) {
        return stock("arrangeForScry(CardCollection)", () -> ai().arrangeForScry(topN));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN) {
        return stock("arrangeForSurveil(CardCollection)", () -> ai().arrangeForSurveil(topN));
    }

    @Override
    public boolean willPutCardOnTop(Card c) {
        return stock("willPutCardOnTop(Card)", () -> ai().willPutCardOnTop(c));
    }

    @Override
    public CardCollectionView orderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
        return stock("orderMoveToZoneList(CardCollectionView,ZoneType,SpellAbility)", () -> ai().orderMoveToZoneList(cards, destinationZone, source));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardFrom(Player playerDiscard, SpellAbility sa, CardCollection validCards, int min, int max, DelayedReveal delayedReveal) {
        return stock("chooseCardsToDiscardFrom(Player,SpellAbility,CardCollection,int,int,DelayedReveal)", () -> ai().chooseCardsToDiscardFrom(playerDiscard, sa, validCards, min, max, delayedReveal));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardUnlessType(int min, CardCollectionView hand, String[] unlessTypes, SpellAbility sa) {
        Census.entered(getGame(), getPlayer(), "chooseCardsToDiscardUnlessType", "min", min, "hand", Census.sz(hand), "sa", Census.str(sa));
        return stock("chooseCardsToDiscardUnlessType(int,CardCollectionView,String[],SpellAbility)", () -> ai().chooseCardsToDiscardUnlessType(min, hand, unlessTypes, sa));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        return stock("chooseCardsToDiscardToMaximumHandSize(int)", () -> ai().chooseCardsToDiscardToMaximumHandSize(numDiscard));
    }

    @Override
    public CardCollectionView chooseCardsToDelve(int genericAmount, CardCollection grave) {
        return stock("chooseCardsToDelve(int,CardCollection)", () -> ai().chooseCardsToDelve(genericAmount, grave));
    }

    @Override
    public Map<Card, ManaCostShard> chooseCardsForConvokeOrImprovise(SpellAbility sa, ManaCost manaCost, CardCollectionView untappedCards, boolean artifacts, boolean creatures, Integer maxReduction) {
        return stock("chooseCardsForConvokeOrImprovise(SpellAbility,ManaCost,CardCollectionView,boolean,boolean,Integer)", () -> ai().chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction));
    }

    @Override
    public List<Card> chooseCardsForSplice(SpellAbility sa, List<Card> cards) {
        return stock("chooseCardsForSplice(SpellAbility,List)", () -> ai().chooseCardsForSplice(sa, cards));
    }

    @Override
    public CardCollectionView chooseCardsToRevealFromHand(int min, int max, CardCollectionView valid) {
        return stock("chooseCardsToRevealFromHand(int,int,CardCollectionView)", () -> ai().chooseCardsToRevealFromHand(min, max, valid));
    }

    @Override
    public List<SpellAbility> chooseSaToActivateFromOpeningHand(List<SpellAbility> usableFromOpeningHand) {
        return stock("chooseSaToActivateFromOpeningHand(List)", () -> ai().chooseSaToActivateFromOpeningHand(usableFromOpeningHand));
    }

    @Override
    public Player chooseStartingPlayer(boolean isFirstGame) {
        return stock("chooseStartingPlayer(boolean)", () -> ai().chooseStartingPlayer(isFirstGame));
    }

    @Override
    public PlayerZone chooseStartingHand(List<PlayerZone> zones) {
        Census.entered(getGame(), getPlayer(), "chooseStartingHand", "zones", Census.sz(zones));
        return stock("chooseStartingHand(List)", () -> ai().chooseStartingHand(zones));
    }

    @Override
    public Mana chooseManaFromPool(List<Mana> manaChoices) {
        return stock("chooseManaFromPool(List)", () -> ai().chooseManaFromPool(manaChoices));
    }

    @Override
    public String chooseSomeType(String kindOfType, SpellAbility sa, Collection<String> validTypes, boolean isOptional) {
        return stock("chooseSomeType(String,SpellAbility,Collection,boolean)", () -> ai().chooseSomeType(kindOfType, sa, validTypes, isOptional));
    }

    @Override
    public String chooseSector(Card assignee, String ai, List<String> sectors) {
        Census.entered(getGame(), getPlayer(), "chooseSector", "assignee", Census.str(assignee), "ai", ai, "sectors", Census.sz(sectors));
        return stock("chooseSector(Card,String,List)", () -> ai().chooseSector(assignee, ai, sectors));
    }

    @Override
    public Sticker chooseSticker(List<Sticker> options, Card target, SpellAbility sa, boolean isOptional) {
        return stock("chooseSticker(List,Card,SpellAbility,boolean)", () -> ai().chooseSticker(options, target, sa, isOptional));
    }

    @Override
    public int chooseStickerNamePosition(Sticker sticker, Card target) {
        return stock("chooseStickerNamePosition(Sticker,Card)", () -> ai().chooseStickerNamePosition(sticker, target));
    }

    @Override
    public Card chooseCardToKeepStickers(CardCollectionView options) {
        return stock("chooseCardToKeepStickers(CardCollectionView)", () -> ai().chooseCardToKeepStickers(options));
    }

    @Override
    public List<Card> chooseContraptionsToCrank(List<Card> contraptions) {
        Census.entered(getGame(), getPlayer(), "chooseContraptionsToCrank", "contraptions", Census.sz(contraptions));
        return stock("chooseContraptionsToCrank(List)", () -> ai().chooseContraptionsToCrank(contraptions));
    }

    @Override
    public int chooseSprocket(Card assignee, List<Integer> sprockets) {
        Census.entered(getGame(), getPlayer(), "chooseSprocket", "assignee", Census.str(assignee), "sprockets", Census.sz(sprockets));
        return stock("chooseSprocket(Card,List)", () -> ai().chooseSprocket(assignee, sprockets));
    }

    @Override
    public PlanarDice choosePDRollToIgnore(List<PlanarDice> rolls) {
        Census.entered(getGame(), getPlayer(), "choosePDRollToIgnore", "rolls", Census.sz(rolls));
        return stock("choosePDRollToIgnore(List)", () -> ai().choosePDRollToIgnore(rolls));
    }

    @Override
    public Integer chooseRollToIgnore(List<Integer> rolls) {
        Census.entered(getGame(), getPlayer(), "chooseRollToIgnore", "rolls", Census.sz(rolls));
        return stock("chooseRollToIgnore(List)", () -> ai().chooseRollToIgnore(rolls));
    }

    @Override
    public List<Integer> chooseDiceToReroll(List<Integer> rolls) {
        Census.entered(getGame(), getPlayer(), "chooseDiceToReroll", "rolls", Census.sz(rolls));
        return stock("chooseDiceToReroll(List)", () -> ai().chooseDiceToReroll(rolls));
    }

    @Override
    public Integer chooseRollToModify(List<Integer> rolls) {
        Census.entered(getGame(), getPlayer(), "chooseRollToModify", "rolls", Census.sz(rolls));
        return stock("chooseRollToModify(List)", () -> ai().chooseRollToModify(rolls));
    }

    @Override
    public RollDiceEffect.DieRollResult chooseRollToSwap(List<RollDiceEffect.DieRollResult> rolls) {
        Census.entered(getGame(), getPlayer(), "chooseRollToSwap", "rolls", Census.sz(rolls));
        return stock("chooseRollToSwap(List)", () -> ai().chooseRollToSwap(rolls));
    }

    @Override
    public String chooseRollSwapValue(List<String> swapChoices, Integer currentResult, int power, int toughness) {
        Census.entered(getGame(), getPlayer(), "chooseRollSwapValue", "swapChoices", Census.sz(swapChoices), "currentResult", currentResult, "power", power, "toughness", toughness);
        return stock("chooseRollSwapValue(List,Integer,int,int)", () -> ai().chooseRollSwapValue(swapChoices, currentResult, power, toughness));
    }

    @Override
    public Object vote(SpellAbility sa, String prompt, List<Object> options, ListMultimap<Object, Player> votes, Player forPlayer, boolean optional) {
        Census.entered(getGame(), getPlayer(), "vote", "sa", Census.str(sa), "prompt", prompt, "options", Census.sz(options), "votes", Census.sz(votes), "forPlayer", Census.str(forPlayer), "optional", optional);
        return stock("vote(SpellAbility,String,List,ListMultimap,Player,boolean)", () -> ai().vote(sa, prompt, options, votes, forPlayer, optional));
    }

    @Override
    public boolean mulliganKeepHand(Player player, int cardsToReturn) {
        return stock("mulliganKeepHand(Player,int)", () -> ai().mulliganKeepHand(player, cardsToReturn));
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        return stock("tuckCardsViaMulligan(CardCollectionView,int)", () -> ai().tuckCardsViaMulligan(hand, cardsToReturn));
    }

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        return stock("chooseSpellAbilityToPlay()", () -> ai().chooseSpellAbilityToPlay());
    }

    @Override
    public boolean playChosenSpellAbility(SpellAbility sa) {
        return stock("playChosenSpellAbility(SpellAbility)", () -> ai().playChosenSpellAbility(sa));
    }

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num, boolean allowRepeat) {
        return stock("chooseModeForAbility(SpellAbility,List,int,int,boolean)", () -> ai().chooseModeForAbility(sa, possible, min, num, allowRepeat));
    }

    @Override
    public int chooseNumberForCostReduction(final SpellAbility sa, final int min, final int max) {
        return stock("chooseNumberForCostReduction(SpellAbility,int,int)", () -> ai().chooseNumberForCostReduction(sa, min, max));
    }

    @Override
    public int chooseNumberForKeywordCost(SpellAbility sa, Cost cost, KeywordInterface keyword, String prompt, int max) {
        return stock("chooseNumberForKeywordCost(SpellAbility,Cost,KeywordInterface,String,int)", () -> ai().chooseNumberForKeywordCost(sa, cost, keyword, prompt, max));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        return stock("chooseNumber(SpellAbility,String,int,int)", () -> ai().chooseNumber(sa, title, min, max));
    }

    // The overloads with a map of parameters: the engine's default sends each to the overload without one, which
    // on v2's seat is the seat's own ask, so a fault's stock answer asked a second time (registry O-203; checker
    // B's N3, 12-21). The heuristic's own are called here.
    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max, Map<String, Object> params) {
        return stock("chooseNumber(SpellAbility,String,int,int,Map)", () -> ai().chooseNumber(sa, title, min, max, params));
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Map<String, Object> params) {
        return stock("chooseBinary(SpellAbility,String,BinaryChoiceType,Map)", () -> ai().chooseBinary(sa, question, kindOfChoice, params));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, List<Integer> values, Player relatedPlayer) {
        return stock("chooseNumber(SpellAbility,String,List,Player)", () -> ai().chooseNumber(sa, title, values, relatedPlayer));
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultChoice) {
        return stock("chooseBinary(SpellAbility,String,BinaryChoiceType,Boolean)", () -> ai().chooseBinary(sa, question, kindOfChoice, defaultChoice));
    }

    @Override
    public boolean chooseFlipResult(SpellAbility sa, Player flipper, boolean call) {
        Census.entered(getGame(), getPlayer(), "chooseFlipResult", "sa", Census.str(sa), "flipper", Census.str(flipper), "call", call);
        return stock("chooseFlipResult(SpellAbility,Player,boolean)", () -> ai().chooseFlipResult(sa, flipper, call));
    }

    @Override
    public byte chooseColor(String message, SpellAbility sa, ColorSet colors) {
        return stock("chooseColor(String,SpellAbility,ColorSet)", () -> ai().chooseColor(message, sa, colors));
    }

    @Override
    public byte chooseColorAllowColorless(String message, Card c, ColorSet colors) {
        return stock("chooseColorAllowColorless(String,Card,ColorSet)", () -> ai().chooseColorAllowColorless(message, c, colors));
    }

    @Override
    public ColorSet chooseColors(String message, SpellAbility sa, int min, int max, ColorSet options) {
        return stock("chooseColors(String,SpellAbility,int,int,ColorSet)", () -> ai().chooseColors(message, sa, min, max, options));
    }

    @Override
    public ICardFace chooseSingleCardFace(SpellAbility sa, String message, Predicate<ICardFace> cpp, String name) {
        Census.entered(getGame(), getPlayer(), "chooseSingleCardFace", "sa", Census.str(sa), "message", message, "name", name);
        return stock("chooseSingleCardFace(SpellAbility,String,Predicate,String)", () -> ai().chooseSingleCardFace(sa, message, cpp, name));
    }

    @Override
    public ICardFace chooseSingleCardFace(SpellAbility sa, List<ICardFace> faces, String message) {
        return stock("chooseSingleCardFace(SpellAbility,List,String)", () -> ai().chooseSingleCardFace(sa, faces, message));
    }

    @Override
    public CardState chooseSingleCardState(SpellAbility sa, List<CardState> states, String message, Map<String, Object> params) {
        Census.entered(getGame(), getPlayer(), "chooseSingleCardState", "sa", Census.str(sa), "states", Census.sz(states), "message", message, "params", Census.sz(params));
        return stock("chooseSingleCardState(SpellAbility,List,String,Map)", () -> ai().chooseSingleCardState(sa, states, message, params));
    }

    @Override
    public boolean chooseCardsPile(SpellAbility sa, CardCollectionView pile1, CardCollectionView pile2, String faceUp) {
        return stock("chooseCardsPile(SpellAbility,CardCollectionView,CardCollectionView,String)", () -> ai().chooseCardsPile(sa, pile1, pile2, faceUp));
    }

    @Override
    public CounterType chooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        return stock("chooseCounterType(List,SpellAbility,String,Map)", () -> ai().chooseCounterType(options, sa, prompt, params));
    }

    @Override
    public String chooseKeywordForPump(List<String> options, SpellAbility sa, String prompt, Card tgtCard) {
        return stock("chooseKeywordForPump(List,SpellAbility,String,Card)", () -> ai().chooseKeywordForPump(options, sa, prompt, tgtCard));
    }

    @Override
    public boolean confirmPayment(CostPart costPart, String string, SpellAbility sa) {
        return stock("confirmPayment(CostPart,String,SpellAbility)", () -> ai().confirmPayment(costPart, string, sa));
    }

    @Override
    public ReplacementEffect chooseSingleReplacementEffect(List<ReplacementEffect> possibleReplacers) {
        return stock("chooseSingleReplacementEffect(List)", () -> ai().chooseSingleReplacementEffect(possibleReplacers));
    }

    @Override
    public StaticAbility chooseSingleStaticAbility(List<StaticAbility> possibleReplacers) {
        return stock("chooseSingleStaticAbility(List)", () -> ai().chooseSingleStaticAbility(possibleReplacers));
    }

    @Override
    public String chooseProtectionType(SpellAbility sa, List<String> choices) {
        return stock("chooseProtectionType(SpellAbility,List)", () -> ai().chooseProtectionType(sa, choices));
    }

    @Override
    public void revealAnte(String message, Multimap<Player, PaperCard> removedAnteCards) {
        Census.entered(getGame(), getPlayer(), "revealAnte", "message", message, "removedAnteCards", Census.sz(removedAnteCards));
        stock("revealAnte(String,Multimap)", () -> {
            ai().revealAnte(message, removedAnteCards);
            return null;
        });
    }

    @Override
    public void revealAISkipCards(String message, Map<Player, Map<DeckSection, List<? extends PaperCard>>> deckCards) {
        Census.entered(getGame(), getPlayer(), "revealAISkipCards", "message", message, "deckCards", Census.sz(deckCards));
        stock("revealAISkipCards(String,Map)", () -> {
            ai().revealAISkipCards(message, deckCards);
            return null;
        });
    }

    @Override
    public void revealUnsupported(Map<Player, List<PaperCard>> unsupported) {
        Census.entered(getGame(), getPlayer(), "revealUnsupported", "unsupported", Census.sz(unsupported));
        stock("revealUnsupported(Map)", () -> {
            ai().revealUnsupported(unsupported);
            return null;
        });
    }

    @Override
    public List<OptionalCostValue> chooseOptionalCosts(SpellAbility choosen, List<OptionalCostValue> optionalCostValues) {
        return stock("chooseOptionalCosts(SpellAbility,List)", () -> ai().chooseOptionalCosts(choosen, optionalCostValues));
    }

    @Override
    public List<CostPart> orderCosts(List<CostPart> costs) {
        return stock("orderCosts(List)", () -> ai().orderCosts(costs));
    }

    @Override
    public boolean payCostToPreventEffect(Cost cost, SpellAbility sa, boolean alreadyPaid, FCollectionView<Player> allPayers) {
        return stock("payCostToPreventEffect(Cost,SpellAbility,boolean,FCollectionView)", () -> ai().payCostToPreventEffect(cost, sa, alreadyPaid, allPayers));
    }

    @Override
    public boolean payCostDuringRoll(Cost cost, SpellAbility sa) {
        return stock("payCostDuringRoll(Cost,SpellAbility)", () -> ai().payCostDuringRoll(cost, sa));
    }

    @Override
    public boolean payCombatCost(Card card, Cost cost, SpellAbility sa, String prompt) {
        return stock("payCombatCost(Card,Cost,SpellAbility,String)", () -> ai().payCombatCost(card, cost, sa, prompt));
    }

    @Override
    public boolean payManaCost(ManaCost toPay, CostPartMana costPartMana, SpellAbility sa, String prompt, ManaConversionMatrix matrix, boolean effect) {
        return stock("payManaCost(ManaCost,CostPartMana,SpellAbility,String,ManaConversionMatrix,boolean)", () -> ai().payManaCost(toPay, costPartMana, sa, prompt, matrix, effect));
    }

    @Override
    public boolean applyManaToCost(ManaCostBeingPaid toPay, SpellAbility ability, String prompt, ManaConversionMatrix matrix, boolean effect) {
        return stock("applyManaToCost(ManaCostBeingPaid,SpellAbility,String,ManaConversionMatrix,boolean)", () -> ai().applyManaToCost(toPay, ability, prompt, matrix, effect));
    }

    @Override
    public CardCollectionView chooseCardsForCost(CardCollectionView optionList, SpellAbility sa, CostPartWithList cpl, int amount, boolean isOptional, String prompt) {
        return stock("chooseCardsForCost(CardCollectionView,SpellAbility,CostPartWithList,int,boolean,String)", () -> ai().chooseCardsForCost(optionList, sa, cpl, amount, isOptional, prompt));
    }

    @Override
    public CostDecisionMakerBase getCostDecisionMaker(Player player, SpellAbility ability, boolean effect, String orString) {
        return stock("getCostDecisionMaker(Player,SpellAbility,boolean,String)", () -> ai().getCostDecisionMaker(player, ability, effect, orString));
    }

    @Override
    public String chooseCardName(SpellAbility sa, Predicate<ICardFace> cpp, String valid, String message) {
        return stock("chooseCardName(SpellAbility,Predicate,String,String)", () -> ai().chooseCardName(sa, cpp, valid, message));
    }

    @Override
    public String chooseCardName(SpellAbility sa, List<ICardFace> faces, String message) {
        return stock("chooseCardName(SpellAbility,List,String)", () -> ai().chooseCardName(sa, faces, message));
    }

    @Override
    public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
        return stock("chooseSingleCardForZoneChange(ZoneType,List,SpellAbility,CardCollection,DelayedReveal,String,boolean,Player)", () -> ai().chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt, isOptional, decider));
    }

    @Override
    public List<Card> chooseCardsForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa, CardCollection fetchList, int min, int max, DelayedReveal delayedReveal, String selectPrompt, Player decider) {
        return stock("chooseCardsForZoneChange(ZoneType,List,SpellAbility,CardCollection,int,int,DelayedReveal,String,Player)", () -> ai().chooseCardsForZoneChange(destination, origin, sa, fetchList, min, max, delayedReveal, selectPrompt, decider));
    }

    @Override
    public void autoPassCancel() {
        Census.entered(getGame(), getPlayer(), "autoPassCancel");
        stock("autoPassCancel()", () -> {
            ai().autoPassCancel();
            return null;
        });
    }

    @Override
    public void awaitNextInput() {
        Census.entered(getGame(), getPlayer(), "awaitNextInput");
        stock("awaitNextInput()", () -> {
            ai().awaitNextInput();
            return null;
        });
    }

    @Override
    public void cancelAwaitNextInput() {
        Census.entered(getGame(), getPlayer(), "cancelAwaitNextInput");
        stock("cancelAwaitNextInput()", () -> {
            ai().cancelAwaitNextInput();
            return null;
        });
    }

}
