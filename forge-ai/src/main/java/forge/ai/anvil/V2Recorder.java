package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.Predicate;

import org.apache.commons.lang3.tuple.ImmutablePair;

import com.google.common.collect.ListMultimap;

import forge.LobbyPlayer;
import forge.card.ColorSet;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardView;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.cost.Cost;
import forge.game.cost.CostPartMana;
import forge.game.card.sticker.Sticker;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.ManaConversionMatrix;
import forge.game.player.DelayedReveal;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.player.PlayerView;
import forge.game.replacement.ReplacementEffect;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbility;
import forge.game.trigger.WrappedAbility;
import forge.game.zone.ZoneType;
import forge.util.ITriggerEvent;
import forge.util.collect.FCollectionView;

/**
 * The recording controller of the v2 frame writer: a seat the stock
 * heuristic plays (answerer "stock"), with each of its decisions written as
 * the ask and the answer the v2 interface gives that callback (Anvil's
 * anvil/v2/contract/callbacks.yaml). It changes no decision: every method
 * returns what the stock controller it extends returns. The seat the model
 * plays is not this class: it is V2Controller, which stands beside the
 * heuristic and not on top of it. It extends the harness's stock seat, so that
 * a loop is capped as that seat caps it (interface version 6, point 7).
 *
 * <p>A yes-or-no or a number ask is written before the heuristic answers. Any
 * other ask is written once the heuristic has answered, with the observation
 * taken before, since a heuristic answer the options do not hold is counted
 * and not written. A callback reached while options are listed or a cost is
 * tested (V2Probe) is never an ask. Attack, block, scry, surveil and combat
 * damage are rewritten from the heuristic's whole answer into the interface's
 * sequence of asks.
 *
 * <p>An action, an attack and a block are written from a replay (interface
 * version 7, points 5 to 7; V2Replay): the heuristic's play is made again on the
 * road of the model's seat with the heuristic's decisions given as the answers,
 * and the asks are the ones that road puts, payment and targets among them.
 * Where the two roads do not end alike the asks are written as this class
 * describes above, payment and targets are not, and the mark says so.
 */
public class V2Recorder extends CensusPlayerController {
    private SpellAbility pending;
    /** Why the listing's tests had closed the heuristic's last pick; null when they had not. */
    private String pickedShut;
    private static int shutStood;

    public V2Recorder(Game game, Player p, LobbyPlayer lp) {
        super(game, p, lp);
    }

    // ------------------------------------------------------------------
    // helpers

    /** The asks, built where the model's seat builds them (V2Asks); here the heuristic answers each. */
    private final V2Asks asks = new V2Asks(this, null);

    private boolean live() {
        return (V2Frame.on(getGame()) || V2Tape.capturing(getGame())) && !V2Probe.on();
    }

    /** The option of the last pick at priority, and the place of its ask. */
    private V2Opt.Built picked;
    private long pickedAt = -1;
    /** The X each option's ability held as it was listed, before the heuristic weighed it, where it held one. */
    private final Map<SpellAbility, Integer> listedX = new java.util.IdentityHashMap<>();

    private void count(String key) {
        V2Frame.count(getGame(), key);
    }

    private String obs() {
        return V2Frame.snapshot(getGame());
    }
    // ------------------------------------------------------------------
    // priority and the action it opens

    /** The listing the frame writes, which the stock seat does not make: its callbacks feed no loop count (Neon's
     *  review of the build, N12). */
    private List<V2Opt.Built> quietListing(forge.game.Game g) {
        Census.enterQuiet();
        try {
            return V2Opt.listingAll(g, getPlayer());
        } finally {
            Census.exitQuiet();
        }
    }

    @Override
    public List<SpellAbility> chooseSpellAbilityToPlay() {
        if (!live()) {
            return super.chooseSpellAbilityToPlay();
        }
        if (pending != null) {
            count("choice_not_played");
            V2Frame.passed(getGame(), getPlayer(), true);
            pending = null;
        }
        String obs = obs();
        List<V2Opt.Built> opts = quietListing(getGame());
        listedX.clear();
        for (V2Opt.Built b : opts) {
            if (b.way != null && b.way.base.getXManaCostPaid() != null) {
                listedX.put(b.way.base, b.way.base.getXManaCostPaid());
            }
        }
        List<SpellAbility> chosen;
        V2Probe.enterAll();     // the heuristic's own deliberation asks nothing, on whichever thread it runs
        try {
            chosen = super.chooseSpellAbilityToPlay();
        } finally {
            V2Probe.exitAll();
        }
        SpellAbility first = chosen == null || chosen.isEmpty() ? null : chosen.get(0);
        priority(obs, opts, first);
        pending = first;
        return chosen;
    }

    /** `all` is the listing with what its two tests closed left in: the ask offers what is open, and a pick of
     *  the heuristic among what is closed is counted, since a play that then stands shows a test closed a legal
     *  option (the soundness count of O-072). */
    private void priority(String obs, List<V2Opt.Built> all, SpellAbility sa) {
        Game g = getGame();
        List<V2Opt.Built> opts = new ArrayList<>();
        List<V2Opt.Built> shut = new ArrayList<>();
        for (V2Opt.Built b : all) {
            (b.shut == null ? opts : shut).add(b);
        }
        pickedShut = null;
        V2Ask a = new V2Ask("chooseSpellAbilityToPlay()", "one");
        a.priority = true;
        a.obs = obs;
        a.opts.add(V2Opt.lit("pass"));
        int pick = 0;
        if (sa != null) {
            int at = V2Opt.indexOf(g, getPlayer(), opts, sa);
            if (at < 0) {
                // Three kinds, counted apart. A mana ability, which the listing leaves out of a priority ask. An
                // ability the engine's play test refuses as the game stands, which the heuristic picks all the
                // same (a blocker's tap ability under summoning sickness). And a miss of the listing, which is
                // the one the zero-miss count reads (O-118).
                boolean refused = false;
                try {
                    refused = !sa.canPlay();
                } catch (RuntimeException e) {
                    count("can_play_error");
                }
                int closed = V2Opt.indexOf(g, getPlayer(), shut, sa);
                if (closed >= 0) {
                    pickedShut = shut.get(closed).shut;
                }
                String kind = sa.isManaAbility() ? "stock_pick_mana" : refused ? "stock_pick_refused"
                        : closed >= 0 ? "stock_pick_shut:" + pickedShut : "stock_pick_unlisted";
                V2Frame.note(g, kind, sa.getHostCard() + " in " + (sa.getHostCard() == null
                        || sa.getHostCard().getZone() == null ? null : sa.getHostCard().getZone().getZoneType())
                        + " | " + sa.getApi() + " | " + g.getPhaseHandler().getPhase() + " stack "
                        + g.getStack().size() + " | " + V2Opt.trunc(String.valueOf(sa)) + " | "
                        + V2Opt.why(g, getPlayer(), opts, sa));
                opts = new ArrayList<>(opts);
                opts.add(V2Opt.build(g, getPlayer(), sa, true));
                opts = V2Opt.merge(g, opts, false);
                at = V2Opt.indexOf(g, getPlayer(), opts, sa);
            }
            pick = at + 1;
        }
        for (V2Opt.Built b : opts) {
            a.opts.add(b.json());
        }
        picked = pick == 0 ? null : opts.get(pick - 1);
        long s = V2Frame.ask(g, getPlayer(), a);
        pickedAt = s;
        V2Frame.answer(g, s, a, List.of(pick), null);
        if (sa == null) {
            V2Frame.passed(g, getPlayer(), !a.forced);
        }
    }

    @Override
    public boolean playChosenSpellAbility(SpellAbility sa) {
        if (!live()) {
            return super.playChosenSpellAbility(sa);
        }
        Game g = getGame();
        if (sa != pending && sa.isLandAbility() && !sa.canPlay()) {
            // the heuristic answers a land with each way to play it, and the engine tries them all: after the
            // first the land is played, and the stock controller does nothing with the rest
            count("extra_play_void");
            return super.playChosenSpellAbility(sa);
        }
        if (sa != pending) {
            // a second play from one answer of the heuristic: the priority ask it stands for
            count("extra_play");
            priority(obs(), quietListing(g), sa);
        }
        pending = null;
        final String wasShut = pickedShut;
        pickedShut = null;
        V2Frame.openAction(g, getPlayer(), true);
        boolean failedBefore = getAi().hasFailedToCast(sa);
        boolean ok = false;
        try {
            ok = V2Replay.ON ? replayed(sa) : super.playChosenSpellAbility(sa);
        } finally {
            boolean failed = !failedBefore && getAi().hasFailedToCast(sa);
            if (failed) {
                // The engine returned the play to its owner by its own procedure, and no undo of ours ran: a tapped
                // land or a mana ability's side effect can stand, and what the play showed stays shown. The mark
                // says so, and the tracker is not put back (interface version 5, point 3; Anvil's registry O-169).
                V2Frame.rollbackAction(g, "not_played");
            } else {
                V2Frame.closeAction(g, true, null);
            }
            if (wasShut != null) {
                // the heuristic paid for, or aimed, what a test of the listing had closed
                String what = sa.getHostCard() + " | " + V2Opt.trunc(String.valueOf(sa)) + " | cost "
                        + sa.getPayCosts() + " | turn " + g.getPhaseHandler().getTurn();
                V2Frame.note(g, (failed ? "shut_pick_failed:" : "shut_pick_stood:") + wasShut, what);
                if (!failed && shutStood++ < 40) {
                    System.err.println("[v2-check] SHUT_STOOD " + wasShut + " | " + what);
                }
            }
        }
        return ok;
    }

    /** Plays the heuristic's pick, with its asks written from a replay on the model's road (V2Replay). */
    private boolean replayed(SpellAbility sa) {
        if (sa.isLandAbility() && plain(sa.getHostCard())) {
            // nothing of the land is asked as it is played, so its one ask is the priority ask, which is the same on
            // both roads: it is played as it is
            final long at = pickedAt;
            super.playChosenSpellAbility(sa);
            final boolean asked = V2Frame.lastAsk(getGame()) > at;
            count(asked ? "replay_failed:land_asked" : "replay:land_plain");
            V2Frame.replayed(getGame(), getPlayer(), at, asked ? "land_asked" : null);
            return true;
        }
        final V2Replay.Play play = new V2Replay.Play();
        final boolean failedBefore = getAi().hasFailedToCast(sa);
        play.kind = sa.isLandAbility() ? "land" : "action";
        play.from = pickedAt;
        play.opt = picked;
        play.x = picked == null || picked.way == null ? null : listedX.get(picked.way.base);
        play.why = picked == null || picked.way == null || picked.shut != null ? "unlisted" : null;
        play.also = play.why == null ? new Object[] {sa, picked.way.base} : new Object[] {sa};
        play.stock = () -> super.playChosenSpellAbility(sa) && (failedBefore || !getAi().hasFailedToCast(sa));
        play.note = aims(List.of(sa));
        V2Replay.run(this, play);
        return true;        // as the stock seat's own
    }

    /** Whether no face of a card changes how it enters: a land's own questions are all replacement effects. */
    private static boolean plain(Card land) {
        for (forge.card.CardStateName st : land.getStates()) {
            if (!land.getState(st).getReplacementEffects().isEmpty()) {
                return false;
            }
        }
        return true;
    }

    /** Notes the targets of what a play put on the stack, as the stack holds them: the heuristic's own object can
     *  be put back once it is there. What did not go on the stack is read as it is left. */
    private Consumer<V2Tape> aims(List<SpellAbility> played) {
        final List<SpellAbilityStackInstance> before = V2Asks.list(getGame().getStack());
        return t -> {
            final List<Card> held = new ArrayList<>();
            for (SpellAbilityStackInstance si : getGame().getStack()) {
                if (!before.contains(si)) {
                    t.aimed(si.getSpellAbility());
                    held.add(si.getSpellAbility().getHostCard());
                }
            }
            for (SpellAbility sa : played) {
                if (!held.contains(sa.getHostCard())) {
                    t.aimed(sa);
                }
            }
        };
    }

    // ------------------------------------------------------------------
    // plays and payments outside a priority action

    /** Whether the two roads of a play can be run here: the game is recorded, and this is no part of a play that is
     *  itself noted or replayed. */
    private boolean roads() {
        return V2Replay.ON && V2Frame.on(getGame()) && !V2Probe.on() && V2Tape.on(getGame()) == null;
    }

    /** A callback of a resolution in which the seat plays or pays, with its asks written from a replay. */
    private boolean effect(String kind, SpellAbility sa, BooleanSupplier stock, BooleanSupplier written,
            Predicate<V2Controller> model, Object... given) {
        final V2Replay.Play play = new V2Replay.Play();
        play.kind = kind;
        play.answers = true;
        // whatever the engine handed over: it may be held by nothing of the game, and a road may change it
        play.also = new Object[] {sa, sa.getRootAbility(), given};
        play.stock = stock;
        play.written = written;
        play.model = model;
        play.note = aims(List.of(sa));
        play.agreed = playAgreed;
        play.agreedAt = playAgreedAt;
        return V2Replay.run(this, play);
    }

    /** The play effect the heuristic last said yes to, which the model's seat is not asked again (O-195). */
    private SpellAbility playAgreed;
    private long playAgreedAt = -1;

    /** Whether playing an ability can ask the seat anything beside its place among others: targets, modes, a cost. The
     *  asks of its resolution are callbacks, which are written as they come. */
    private static boolean asksAtStack(SpellAbility sa) {
        for (SpellAbility n = V2Opt.unwrap(sa); n != null; n = n.getSubAbility()) {
            if (n.usesTargeting() || n.getApi() == ApiType.Charm || n.isSpell()
                    || n.getPayCosts() != null && !n.getPayCosts().isFree()
                            && !n.getPayCosts().getCostParts().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    @Override
    public void orderAndPlaySimultaneousSa(List<SpellAbility> activePlayerSAs) {
        boolean asked = false;
        for (SpellAbility sa : activePlayerSAs) {
            asked |= asksAtStack(sa);
        }
        if (!asked || !roads()) {
            super.orderAndPlaySimultaneousSa(activePlayerSAs);
            return;
        }
        final V2Replay.Play play = new V2Replay.Play();
        play.kind = "triggers";
        // the list itself too: an effect that copies spells hands over a list of its own, which nothing of the game
        // holds, and the heuristic empties it as it puts it in order
        play.also = new Object[] {activePlayerSAs, activePlayerSAs.toArray()};
        play.stock = () -> {
            super.orderAndPlaySimultaneousSa(activePlayerSAs);
            return true;
        };
        play.note = aims(activePlayerSAs);
        play.model = c -> {
            c.orderAndPlaySimultaneousSa(activePlayerSAs);
            return true;
        };
        V2Replay.run(this, play);
    }

    @Override
    public boolean playTrigger(Card host, WrappedAbility wrapperAbility, boolean isMandatory) {
        if (!roads() || !asksAtStack(wrapperAbility)) {
            return super.playTrigger(host, wrapperAbility, isMandatory);
        }
        final BooleanSupplier stock = () -> super.playTrigger(host, wrapperAbility, isMandatory);
        return effect("static_trigger", wrapperAbility, stock, stock,
                c -> c.playTrigger(host, wrapperAbility, isMandatory), host);
    }

    @Override
    public void playSpellAbilityNoStack(SpellAbility effectSA, boolean mayChooseNewTargets) {
        if (!roads() || !asksAtStack(effectSA)) {
            super.playSpellAbilityNoStack(effectSA, mayChooseNewTargets);
            return;
        }
        final BooleanSupplier stock = () -> {
            super.playSpellAbilityNoStack(effectSA, mayChooseNewTargets);
            return true;
        };
        effect("no_stack", effectSA, stock, stock, c -> {
            c.playSpellAbilityNoStack(effectSA, mayChooseNewTargets);
            return true;
        });
    }

    @Override
    public boolean payCombatCost(Card card, Cost cost, SpellAbility sa, String prompt) {
        final BooleanSupplier stock = () -> super.payCombatCost(card, cost, sa, prompt);
        if (!live()) {
            return stock.getAsBoolean();
        }
        if (cost.isOnlyManaCost() && cost.getTotalMana().isZero()) {
            return stock.getAsBoolean();        // nothing to pay, and no ask
        }
        if (!V2Controller.payable(getGame(), getPlayer(), cost, sa, new boolean[1])) {
            count("cannot_pay:payCombatCost(Card,Cost,SpellAbility,String)");
            return stock.getAsBoolean();
        }
        final BooleanSupplier written = () -> asks.payCombatCost(card, sa, stock);
        return !roads() ? written.getAsBoolean() : effect("combat_cost", sa, written, written,
                c -> c.payCombatCost(card, cost, sa, prompt), card, cost);
    }

    // ------------------------------------------------------------------
    // the asks (V2Asks builds each; the stock answer is this controller's own)

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        if (!live()) {
            return super.mulliganKeepHand(firstPlayer, cardsToReturn);
        }
        return asks.mulliganKeepHand(firstPlayer, () -> super.mulliganKeepHand(firstPlayer, cardsToReturn));
    }

    @Override
    public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options,
            Card cardToShow, Map<String, Object> params) {
        if (!live()) {
            return super.confirmAction(sa, mode, message, options, cardToShow, params);
        }
        final boolean yes = asks.confirmAction(sa, mode, cardToShow,
                () -> super.confirmAction(sa, mode, message, options, cardToShow, params));
        if (yes && sa != null && sa.getApi() == ApiType.Play && V2Tape.on(getGame()) == null) {
            playAgreed = sa;
            playAgreedAt = V2Frame.lastAsk(getGame());
        }
        return yes;
    }

    @Override
    public boolean confirmTrigger(WrappedAbility wrapper) {
        if (!live()) {
            return super.confirmTrigger(wrapper);
        }
        final SpellAbility wrapped = wrapper.getWrappedAbility();
        final Cost cost = wrapped == null ? null : wrapped.getPayCosts();
        if (cost != null && !V2Controller.payable(getGame(), getPlayer(), cost, wrapped, new boolean[1])) {
            count("cannot_pay:confirmTrigger(WrappedAbility)");
            return super.confirmTrigger(wrapper);       // a yes would be a no: no choice, and no ask
        }
        return asks.confirmTrigger(wrapper, () -> super.confirmTrigger(wrapper));
    }

    @Override
    public boolean confirmStaticApplication(Card hostCard, PlayerActionConfirmMode mode, String message, String logic) {
        if (!live()) {
            return super.confirmStaticApplication(hostCard, mode, message, logic);
        }
        return asks.confirmStaticApplication(hostCard,
                () -> super.confirmStaticApplication(hostCard, mode, message, logic));
    }

    @Override
    public boolean confirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA,
            GameEntity affected, String question) {
        if (!live()) {
            return super.confirmReplacementEffect(replacementEffect, effectSA, affected, question);
        }
        return asks.confirmReplacementEffect(effectSA, affected,
                () -> super.confirmReplacementEffect(replacementEffect, effectSA, affected, question));
    }

    @Override
    public boolean payCostToPreventEffect(Cost cost, SpellAbility sa, boolean alreadyPaid, FCollectionView<Player> allPayers) {
        if (!live()) {
            return super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
        }
        final BooleanSupplier stock = () -> super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
        if (alreadyPaid || !V2Controller.payable(getGame(), getPlayer(), cost, sa, new boolean[1])) {
            count(alreadyPaid ? "unless_already_paid"
                    : "cannot_pay:payCostToPreventEffect(Cost,SpellAbility,boolean,FCollectionView)");
            return stock.getAsBoolean();        // no choice, and no ask (interface version 7, point 7)
        }
        final BooleanSupplier written = () -> asks.payCostToPreventEffect(sa, allPayers, stock);
        return !roads() ? written.getAsBoolean() : effect("unless", sa, written, written,
                c -> c.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers), cost, allPayers);
    }

    @Override
    public boolean playSaFromPlayEffect(SpellAbility tgtSA) {
        if (!live()) {
            return super.playSaFromPlayEffect(tgtSA);
        }
        final BooleanSupplier written = () -> asks.playSaFromPlayEffect(tgtSA, () -> super.playSaFromPlayEffect(tgtSA));
        if (!roads()) {
            return written.getAsBoolean();
        }
        try {
            return effect("effect_cast", tgtSA, written, written, c -> {
                V2Controller.unaimed(tgtSA);        // the heuristic may have aimed it while it weighed it
                return c.playSaFromPlayEffect(tgtSA);
            });
        } finally {
            playAgreed = null;
        }
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultVal) {
        if (!live()) {
            return super.chooseBinary(sa, question, kindOfChoice, defaultVal);
        }
        return asks.chooseBinary(false, sa, kindOfChoice, () -> super.chooseBinary(sa, question, kindOfChoice, defaultVal));
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Map<String, Object> params) {
        if (!live()) {
            return super.chooseBinary(sa, question, kindOfChoice, params);
        }
        return asks.chooseBinary(true, sa, kindOfChoice, () -> super.chooseBinary(sa, question, kindOfChoice, params));
    }

    @Override
    public boolean willPutCardOnTop(Card c) {
        if (!live()) {
            return super.willPutCardOnTop(c);
        }
        return asks.willPutCardOnTop(c, () -> super.willPutCardOnTop(c));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        if (!live()) {
            return super.chooseNumber(sa, title, min, max);
        }
        return asks.chooseNumber(false, sa, min, max, () -> super.chooseNumber(sa, title, min, max));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max, Map<String, Object> params) {
        if (!live()) {
            return super.chooseNumber(sa, title, min, max, params);
        }
        return asks.chooseNumber(true, sa, min, max, () -> super.chooseNumber(sa, title, min, max, params));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, List<Integer> options, Player relatedPlayer) {
        if (!live()) {
            return super.chooseNumber(sa, title, options, relatedPlayer);
        }
        return asks.chooseNumber(sa, options, relatedPlayer, () -> super.chooseNumber(sa, title, options, relatedPlayer));
    }

    @Override
    public int chooseNumberForKeywordCost(SpellAbility sa, Cost cost, KeywordInterface keyword, String prompt, int max) {
        if (!live()) {
            return super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max);
        }
        return asks.chooseNumberForKeywordCost(sa, cost, max,
                () -> super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max));
    }

    @Override
    public Player chooseStartingPlayer(boolean isFirstGame) {
        if (!live()) {
            return super.chooseStartingPlayer(isFirstGame);
        }
        return asks.chooseStartingPlayer(() -> super.chooseStartingPlayer(isFirstGame));
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal,
            SpellAbility sa, String title, boolean isOptional, Player targetedPlayer, Map<String, Object> params) {
        if (!live()) {
            return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params);
        }
        return asks.chooseSingleEntityForEffect(optionList, delayedReveal, sa, isOptional, targetedPlayer,
                () -> super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer,
                        params));
    }

    @Override
    public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
            CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
        if (!live()) {
            return super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt,
                    isOptional, decider);
        }
        return asks.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, isOptional,
                () -> super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt,
                        isOptional, decider));
    }

    @Override
    public SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
            Map<String, Object> params) {
        if (!live()) {
            return super.chooseSingleSpellForEffect(spells, sa, title, params);
        }
        return asks.chooseSingleSpellForEffect(spells, sa, () -> super.chooseSingleSpellForEffect(spells, sa, title, params));
    }

    @Override
    public SpellAbility getAbilityToPlay(Card hostCard, List<SpellAbility> abilities, ITriggerEvent triggerEvent) {
        if (!live()) {
            return super.getAbilityToPlay(hostCard, abilities, triggerEvent);
        }
        return asks.getAbilityToPlay(abilities, () -> super.getAbilityToPlay(hostCard, abilities, triggerEvent));
    }

    @Override
    public ReplacementEffect chooseSingleReplacementEffect(List<ReplacementEffect> possibleReplacers) {
        if (!live()) {
            return super.chooseSingleReplacementEffect(possibleReplacers);
        }
        return asks.chooseSingleReplacementEffect(possibleReplacers,
                () -> super.chooseSingleReplacementEffect(possibleReplacers));
    }

    @Override
    public StaticAbility chooseSingleStaticAbility(List<StaticAbility> possibleStatics) {
        if (V2Frame.on(getGame()) && V2Probe.on()) {
            count("probe:chooseSingleStaticAbility");
        }
        if (!live()) {
            return super.chooseSingleStaticAbility(possibleStatics);
        }
        return asks.chooseSingleStaticAbility(possibleStatics, () -> super.chooseSingleStaticAbility(possibleStatics));
    }

    @Override
    public byte chooseColor(String message, SpellAbility sa, ColorSet colors) {
        if (!live()) {
            return super.chooseColor(message, sa, colors);
        }
        return asks.chooseColor(sa, colors, () -> super.chooseColor(message, sa, colors));
    }

    @Override
    public byte chooseColorAllowColorless(String message, Card card, ColorSet colors) {
        if (!live()) {
            return super.chooseColorAllowColorless(message, card, colors);
        }
        return asks.chooseColorAllowColorless(card, colors, () -> super.chooseColorAllowColorless(message, card, colors));
    }

    @Override
    public ColorSet chooseColors(String message, SpellAbility sa, int min, int max, ColorSet options) {
        if (!live()) {
            return super.chooseColors(message, sa, min, max, options);
        }
        return asks.chooseColors(sa, min, max, options, () -> super.chooseColors(message, sa, min, max, options));
    }

    @Override
    public CounterType chooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        if (!live()) {
            return super.chooseCounterType(options, sa, prompt, params);
        }
        return asks.chooseCounterType(options, sa, () -> super.chooseCounterType(options, sa, prompt, params));
    }

    @Override
    public String chooseProtectionType(SpellAbility sa, List<String> choices) {
        if (!live()) {
            return super.chooseProtectionType(sa, choices);
        }
        return asks.chooseProtectionType(sa, choices, () -> super.chooseProtectionType(sa, choices));
    }

    @Override
    public String chooseSomeType(String kindOfType, SpellAbility sa, Collection<String> validTypes, boolean isOptional) {
        if (!live()) {
            return super.chooseSomeType(kindOfType, sa, validTypes, isOptional);
        }
        return asks.chooseSomeType(sa, validTypes, () -> super.chooseSomeType(kindOfType, sa, validTypes, isOptional));
    }

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        if (!live()) {
            return super.tuckCardsViaMulligan(hand, cardsToReturn);
        }
        return asks.tuckCardsViaMulligan(hand, cardsToReturn, () -> super.tuckCardsViaMulligan(hand, cardsToReturn));
    }

    @Override
    public <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max,
            DelayedReveal delayedReveal, SpellAbility sa, String title, Player targetedPlayer, Map<String, Object> params) {
        if (!live()) {
            return super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params);
        }
        return asks.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, targetedPlayer,
                () -> super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params));
    }

    @Override
    public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min,
            int max, boolean isOptional, Map<String, Object> params) {
        if (!live()) {
            return super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        }
        return asks.chooseCardsForEffect(sourceList, sa, min, max, isOptional,
                () -> super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params));
    }

    @Override
    public CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection validCards, int min, int max,
            DelayedReveal delayedReveal) {
        if (!live()) {
            return super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal);
        }
        return asks.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal,
                () -> super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        if (!live()) {
            return super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
        }
        return asks.chooseCardsToDiscardToMaximumHandSize(numDiscard,
                () -> super.chooseCardsToDiscardToMaximumHandSize(numDiscard));
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets,
            String message) {
        if (!live()) {
            return super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        }
        return asks.choosePermanentsToSacrifice(sa, min, max, validTargets,
                () -> super.choosePermanentsToSacrifice(sa, min, max, validTargets, message));
    }

    @Override
    public CardCollectionView chooseCardsToRevealFromHand(int min, int max, CardCollectionView valid) {
        if (!live()) {
            return super.chooseCardsToRevealFromHand(min, max, valid);
        }
        return asks.chooseCardsToRevealFromHand(min, max, valid,
                () -> super.chooseCardsToRevealFromHand(min, max, valid));
    }

    @Override
    public List<SpellAbility> chooseSaToActivateFromOpeningHand(List<SpellAbility> usableFromOpeningHand) {
        if (!live()) {
            return super.chooseSaToActivateFromOpeningHand(usableFromOpeningHand);
        }
        return asks.chooseSaToActivateFromOpeningHand(usableFromOpeningHand,
                () -> super.chooseSaToActivateFromOpeningHand(usableFromOpeningHand));
    }

    @Override
    public org.apache.commons.lang3.tuple.Pair<forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject>
            chooseTarget(SpellAbility sa, List<org.apache.commons.lang3.tuple.Pair<
                    forge.game.spellability.SpellAbilityStackInstance, forge.game.GameObject>> allTargets) {
        if (!live()) {
            return super.chooseTarget(sa, allTargets);
        }
        return asks.chooseTarget(sa, allTargets, () -> super.chooseTarget(sa, allTargets));
    }

    @Override
    public String chooseKeywordForPump(List<String> options, SpellAbility sa, String prompt, Card tgtCard) {
        if (!live()) {
            return super.chooseKeywordForPump(options, sa, prompt, tgtCard);
        }
        return asks.chooseKeywordForPump(options, sa, tgtCard, () -> super.chooseKeywordForPump(options, sa, prompt, tgtCard));
    }

    // the asks of points 5 and 8, which the recorded seat writes as v2's seat asks them (Neon's review of the
    // build, N22)

    @Override
    public String chooseCardName(SpellAbility sa, java.util.function.Predicate<forge.card.ICardFace> cpp, String valid,
            String message) {
        if (!live()) {
            return super.chooseCardName(sa, cpp, valid, message);
        }
        return asks.cardName("chooseCardName(SpellAbility,Predicate,String,String)", sa,
                V2Names.menu(getGame(), cpp), () -> super.chooseCardName(sa, cpp, valid, message));
    }

    @Override
    public String chooseCardName(SpellAbility sa, List<forge.card.ICardFace> faces, String message) {
        if (!live()) {
            return super.chooseCardName(sa, faces, message);
        }
        List<String> names = new java.util.ArrayList<>();
        for (forge.card.ICardFace f : faces) {
            if (f != null && !names.contains(f.getName())) {
                names.add(f.getName());
            }
        }
        return asks.cardName("chooseCardName(SpellAbility,List,String)", sa, names,
                () -> super.chooseCardName(sa, faces, message));
    }

    @Override
    public boolean chooseCardsPile(SpellAbility sa, CardCollectionView pile1, CardCollectionView pile2, String faceUp) {
        if (!live()) {
            return super.chooseCardsPile(sa, pile1, pile2, faceUp);
        }
        return asks.chooseCardsPile(sa, pile1, pile2, faceUp, () -> super.chooseCardsPile(sa, pile1, pile2, faceUp));
    }

    @Override
    public List<Card> chooseCardsForSplice(SpellAbility sa, List<Card> cards) {
        if (!live()) {
            return super.chooseCardsForSplice(sa, cards);
        }
        return asks.chooseCardsForSplice(sa, cards, () -> super.chooseCardsForSplice(sa, cards));
    }

    @Override
    public int chooseNumberForCostReduction(final SpellAbility sa, final int min, final int max) {
        if (!live()) {
            return super.chooseNumberForCostReduction(sa, min, max);
        }
        return asks.chooseNumberForCostReduction(sa, min, max, () -> super.chooseNumberForCostReduction(sa, min, max));
    }

    @Override
    public forge.card.ICardFace chooseSingleCardFace(SpellAbility sa, List<forge.card.ICardFace> faces, String message) {
        if (!live()) {
            return super.chooseSingleCardFace(sa, faces, message);
        }
        return asks.chooseSingleCardFace(sa, faces, () -> super.chooseSingleCardFace(sa, faces, message));
    }

    @Override
    public List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
            int num, Map<String, Object> params) {
        if (!live()) {
            return super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params);
        }
        return asks.chooseSpellAbilitiesForEffect(spells, sa, num,
                () -> super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params));
    }

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num,
            boolean allowRepeat) {
        if (!live()) {
            return super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
        }
        return asks.chooseModeForAbility(sa, possible, min, num, allowRepeat,
                () -> super.chooseModeForAbility(sa, possible, min, num, allowRepeat));
    }

    @Override
    public CardCollectionView chooseCardsToDelve(int genericAmount, CardCollection grave) {
        if (V2Frame.on(getGame()) && V2Probe.on()) {
            count("probe:chooseCardsToDelve");
        }
        if (!live()) {
            return super.chooseCardsToDelve(genericAmount, grave);
        }
        return asks.chooseCardsToDelve(genericAmount, grave, () -> super.chooseCardsToDelve(genericAmount, grave));
    }

    @Override
    public Map<Card, ManaCostShard> chooseCardsForConvokeOrImprovise(SpellAbility sa, ManaCost manaCost,
            CardCollectionView untappedCards, boolean artifacts, boolean creatures, Integer maxReduction) {
        if (V2Frame.on(getGame()) && V2Probe.on()) {
            count("probe:chooseCardsForConvokeOrImprovise");
        }
        if (!live()) {
            return super.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures, maxReduction);
        }
        return asks.chooseCardsForConvokeOrImprovise(sa, untappedCards,
                () -> super.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts, creatures,
                        maxReduction));
    }

    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        if (!live()) {
            return super.orderSimultaneousSa(activePlayerSAs);
        }
        // The ask's answer is v2's convention, the person's controller's: its first item resolves first. The
        // heuristic's list is pushed as it stands, so its first item resolves last: it is written turned round,
        // and turned back for the heuristic's own push (registry O-202; the user, 12-21).
        return V2Asks.turned(asks.orderSimultaneousSa(activePlayerSAs,
                () -> V2Asks.turned(super.orderSimultaneousSa(activePlayerSAs))));
    }

    @Override
    public CardCollectionView orderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
        if (!live()) {
            return super.orderMoveToZoneList(cards, destinationZone, source);
        }
        return asks.orderMoveToZoneList(cards, destinationZone, source, () -> super.orderMoveToZoneList(cards, destinationZone, source));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN) {
        if (!live()) {
            return super.arrangeForScry(topN);
        }
        return asks.arrangeForScry(topN, () -> super.arrangeForScry(topN));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN) {
        if (!live()) {
            return super.arrangeForSurveil(topN);
        }
        return asks.arrangeForSurveil(topN, () -> super.arrangeForSurveil(topN));
    }

    @Override
    public Object vote(SpellAbility sa, String prompt, List<Object> options, ListMultimap<Object, Player> votes,
            Player forPlayer, boolean optional) {
        if (!live()) {
            return super.vote(sa, prompt, options, votes, forPlayer, optional);
        }
        return asks.vote(sa, options, optional, () -> super.vote(sa, prompt, options, votes, forPlayer, optional));
    }

    @Override
    public CardCollectionView chooseCardsToDiscardUnlessType(int num, CardCollectionView hand, String[] unlessTypes,
            SpellAbility sa) {
        if (!live()) {
            return super.chooseCardsToDiscardUnlessType(num, hand, unlessTypes, sa);
        }
        return asks.chooseCardsToDiscardUnlessType(num, hand, unlessTypes, sa,
                () -> super.chooseCardsToDiscardUnlessType(num, hand, unlessTypes, sa));
    }

    @Override
    public List<Card> exertAttackers(List<Card> attackers) {
        if (!live()) {
            return super.exertAttackers(attackers);
        }
        return asks.exertAttackers(attackers, () -> super.exertAttackers(attackers));
    }

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        if (!live()) {
            super.declareAttackers(attacker, combat);
            return;
        }
        final Runnable stock = () -> super.declareAttackers(attacker, combat);
        if (!V2Replay.ON || V2Tape.capturing(getGame()) || !asks.canAttack(attacker)) {
            asks.declareAttackers(attacker, combat, stock);
            return;
        }
        final V2Replay.Play play = declaration("attack", combat, stock,
                () -> asks.declareAttackers(attacker, combat, stock));
        play.note = t -> {
            final List<Card> all = V2Asks.list(combat.getAttackers());
            t.declaration("declareAttackers(Player,Combat)", "attackers", all);
            for (Card c : all) {
                t.declared(c, combat.getDefenderByAttacker(c));
            }
        };
        play.model = c -> {
            c.declareAttackers(attacker, combat);
            return true;
        };
        V2Replay.run(this, play);
    }

    private V2Replay.Play declaration(String kind, Combat combat, Runnable stock, Runnable written) {
        final V2Replay.Play play = new V2Replay.Play();
        play.kind = kind;
        play.combat = combat;
        play.also = new Object[] {combat};
        play.stock = () -> {
            stock.run();
            return true;
        };
        play.written = () -> {
            written.run();
            return true;
        };
        return play;
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        if (!live()) {
            super.declareBlockers(defender, combat);
            return;
        }
        final Runnable stock = () -> super.declareBlockers(defender, combat);
        if (!V2Replay.ON || V2Tape.capturing(getGame()) || !asks.canBlock(defender, combat)) {
            asks.declareBlockers(defender, combat, stock);
            return;
        }
        final V2Replay.Play play = declaration("block", combat, stock,
                () -> asks.declareBlockers(defender, combat, stock));
        play.note = t -> {
            for (Card b : defender.getCreaturesInPlay()) {
                t.declared(b, V2Asks.<Card>list(combat.getAttackersBlockedBy(b)));
            }
        };
        play.model = c -> {
            c.declareBlockers(defender, combat);
            return true;
        };
        V2Replay.run(this, play);
    }

    @Override
    public Map<Card, Integer> assignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining,
            int damageDealt, GameEntity defender, boolean overrideOrder) {
        if (!live()) {
            return super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
        }
        return V2Damage.record(asks, attacker, blockers, damageDealt, defender, overrideOrder,
                () -> super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder));
    }

    // ------------------------------------------------------------------
    // what the seat is shown

    @Override
    public void reveal(CardCollectionView cards, ZoneType zone, Player owner, String messagePrefix, boolean addSuffix) {
        if (V2Frame.on(getGame())) {
            asks.shown(V2Asks.<Card>list(cards), zone, asks.seat(owner), "reveal");
        }
        super.reveal(cards, zone, owner, messagePrefix, addSuffix);
    }

    @Override
    public void reveal(List<CardView> cards, ZoneType zone, PlayerView owner, String messagePrefix, boolean addSuffix) {
        if (V2Frame.on(getGame())) {
            List<Card> found = new ArrayList<>();
            for (CardView cv : cards) {
                Card c = getGame().findByView(cv);
                if (c != null) {
                    found.add(c);
                }
            }
            int o = -1;
            List<Player> ps = getGame().getRegisteredPlayers();
            for (int i = 0; i < ps.size(); i++) {
                if (ps.get(i).getView() == owner) {
                    o = i;
                }
            }
            asks.shown(found, zone, o, "reveal");
        }
        super.reveal(cards, zone, owner, messagePrefix, addSuffix);
    }

    @Override
    public void notifyOfValue(SpellAbility saSource, GameObject realtedTarget, String value) {
        if (V2Frame.on(getGame())) {
            Card host = saSource == null ? null : saSource.getHostCard();
            V2Frame.value(getGame(), asks.seat(getPlayer()), host == null ? -1 : host.getId(), value);
        }
        super.notifyOfValue(saSource, realtedTarget, value);
    }

    // ------------------------------------------------------------------
    // counted and not written

    /** The catalogue's asks this seat writes nowhere but in a replay, by name: each call of one is counted
     *  (interface version 7, point 8). A new override of one here takes it off the list. */
    private static final java.util.Set<String> LEFT_OUT = java.util.Set.of(
            "addKeywordCost", "announceRequirements", "chooseCardToKeepStickers",
            "chooseCardsForEffectMultiple", "chooseCardsForZoneChange", "chooseContraptionsToCrank",
            "chooseDiceToReroll", "chooseFlipResult", "chooseNewTargetsFor",
            "choosePDRollToIgnore", "choosePermanentsToDestroy", "choosePlayerToAssistPayment",
            "chooseRollSwapValue", "chooseRollToIgnore", "chooseRollToModify",
            "chooseRollToSwap", "chooseSector", "chooseSingleCardState",
            "chooseSprocket", "chooseStartingHand", "chooseSticker",
            "chooseStickerNamePosition", "confirmBidAction",
            "divideShield", "enlistAttackers", "helpPayForAssistSpell",
            "orderAttackers", "orderBlocker", "orderBlockers",
            "payCostDuringRoll", "specifyManaCombo");

    // four the census does not pass

    @Override
    public boolean addKeywordCost(SpellAbility sa, Cost cost, KeywordInterface inst, String prompt) {
        called(getGame(), getPlayer(), "addKeywordCost");
        return super.addKeywordCost(sa, cost, inst, prompt);
    }

    @Override
    public Card chooseCardToKeepStickers(CardCollectionView options) {
        called(getGame(), getPlayer(), "chooseCardToKeepStickers");
        return super.chooseCardToKeepStickers(options);
    }

    @Override
    public Sticker chooseSticker(List<Sticker> options, Card target, SpellAbility sa, boolean isOptional) {
        called(getGame(), getPlayer(), "chooseSticker");
        return super.chooseSticker(options, target, sa, isOptional);
    }

    @Override
    public int chooseStickerNamePosition(Sticker sticker, Card target) {
        called(getGame(), getPlayer(), "chooseStickerNamePosition");
        return super.chooseStickerNamePosition(sticker, target);
    }

    /** Every callback of a stock seat passes here (Census.rec). */
    static void called(Game g, Player p, String callback) {
        if (LEFT_OUT.contains(callback) && V2Frame.on(g) && !V2Probe.on() && p != null
                && p.getController() instanceof V2Recorder) {
            V2Frame.count(g, "unwritten:" + callback);
        }
    }

    @Override
    public List<OptionalCostValue> chooseOptionalCosts(SpellAbility chosen, List<OptionalCostValue> optionalCostValues) {
        if (V2Frame.on(getGame())) {
            count(V2Probe.on() ? "probe:chooseOptionalCosts" : "live:chooseOptionalCosts");
        }
        return super.chooseOptionalCosts(chosen, optionalCostValues);
    }

    @Override
    public boolean payManaCost(ManaCost toPay, CostPartMana costPartMana, SpellAbility sa, String prompt,
            ManaConversionMatrix matrix, boolean effect) {
        // while a play is noted its decisions are the tape's, and a trigger's cost of nothing is no payment
        if (live() && !V2Tape.capturing(getGame()) && toPay != null && !toPay.isZero()) {
            count("unwritten:payManaCost");
        }
        return super.payManaCost(toPay, costPartMana, sa, prompt, matrix, effect);
    }

    @Override
    public boolean chooseTargetsFor(SpellAbility currentAbility) {
        if (live() && !V2Tape.capturing(getGame())) {     // while a play is noted its decisions are the tape's
            count("unwritten:chooseTargetsFor");
        }
        return super.chooseTargetsFor(currentAbility);
    }
}
