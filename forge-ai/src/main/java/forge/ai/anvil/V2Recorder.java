package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.apache.commons.lang3.tuple.ImmutablePair;

import forge.LobbyPlayer;
import forge.ai.PlayerControllerAi;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardView;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.Cost;
import forge.game.cost.CostPartMana;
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
 * heuristic and not on top of it.
 *
 * <p>A yes-or-no or a number ask is written before the heuristic answers. Any
 * other ask is written once the heuristic has answered, with the observation
 * taken before, since a heuristic answer the options do not hold is counted
 * and not written. A callback reached while options are listed or a cost is
 * tested (V2Probe) is never an ask. Attack, block, scry, surveil and combat
 * damage are rewritten from the heuristic's whole answer into the interface's
 * sequence of asks.
 *
 * <p>Not written: payment (payManaCost and the cost parts) and the heuristic's
 * target choices, which it makes inside its own deliberation.
 */
public class V2Recorder extends PlayerControllerAi {
    private SpellAbility pending;

    public V2Recorder(Game game, Player p, LobbyPlayer lp) {
        super(game, p, lp);
    }

    // ------------------------------------------------------------------
    // helpers

    private boolean live() {
        return V2Frame.on(getGame()) && !V2Probe.on();
    }

    private int seat(Player p) {
        return getGame().getRegisteredPlayers().indexOf(p);
    }

    private void count(String key) {
        V2Frame.count(getGame(), key);
    }

    private String obs() {
        return V2Frame.snapshot(getGame());
    }

    private V2Ask about(V2Ask a, SpellAbility sa) {
        if (sa != null) {
            SpellAbility u = V2Opt.unwrap(sa);
            a.host = u.getHostCard();
            a.ak = V2Opt.key(getGame(), u);
        }
        return a;
    }

    private void write(V2Ask a, List<Integer> picks) {
        long s = V2Frame.ask(getGame(), getPlayer(), a);
        V2Frame.answer(getGame(), s, a, picks, null);
    }

    private boolean yesNo(V2Ask a, java.util.function.BooleanSupplier body) {
        long s = V2Frame.ask(getGame(), getPlayer(), a);
        boolean r = body.getAsBoolean();
        V2Frame.answer(getGame(), s, a, List.of(r ? 1 : 0), null);
        return r;
    }

    private int number(V2Ask a, java.util.function.IntSupplier body) {
        long s = V2Frame.ask(getGame(), getPlayer(), a);
        int r = body.getAsInt();
        if (r < a.lo || r > a.hi) {
            count("number_outside:" + a.cb);
        }
        V2Frame.answer(getGame(), s, a, null, Math.max(a.lo, Math.min(a.hi, r)));
        return r;
    }

    private String entity(Object o) {
        if (o instanceof Card) {
            if (((Card) o).getZone() == null) {
                return null;        // a card in no zone is no card of the observation: the ask is not written
            }
            return V2Opt.card((Card) o);
        }
        if (o instanceof Player) {
            return V2Opt.player(seat((Player) o));
        }
        return null;
    }

    /** The places in `options` of `chosen`, in the order chosen; null when one is not there. */
    private static List<Integer> places(List<?> options, Iterable<?> chosen, boolean repeat) {
        List<Integer> out = new ArrayList<>();
        if (chosen == null) {
            return out;
        }
        for (Object c : chosen) {
            int at = -1;
            for (int i = 0; i < options.size(); i++) {
                if ((options.get(i) == c || options.get(i).equals(c)) && (repeat || !out.contains(i))) {
                    at = i;
                    break;
                }
            }
            if (at < 0) {
                return null;
            }
            out.add(at);
        }
        return out;
    }

    /** One of a list of cards or players, with `none` first when optional. */
    private void one(String cb, String obs, List<?> options, Object chosen, boolean optional, SpellAbility sa) {
        V2Ask a = about(new V2Ask(cb, "one"), sa);
        a.obs = obs;
        if (optional) {
            a.opts.add(V2Opt.lit("none"));
        }
        for (Object o : options) {
            String e = entity(o);
            if (e == null) {
                count("unrepresented:" + cb);
                return;
            }
            a.opts.add(e);
        }
        int at;
        if (chosen == null) {
            if (!optional && !options.isEmpty()) {
                count("unrepresented:" + cb);
                return;
            }
            at = 0;
        } else {
            List<Integer> p = places(options, List.of(chosen), false);
            if (p == null) {
                count("unrepresented:" + cb);
                return;
            }
            at = p.get(0) + (optional ? 1 : 0);
        }
        write(a, a.opts.isEmpty() ? List.of() : List.of(at));
    }

    private void set(String cb, String step, String obs, List<?> options, Iterable<?> chosen, int min, int max,
            SpellAbility sa, String subj, boolean whole) {
        V2Ask a = about(V2Ask.set(cb, Math.max(0, Math.min(min, options.size())), Math.max(0, Math.min(max, options.size()))), sa);
        a.obs = obs;
        a.step = step;
        a.subj = subj;
        a.whole = whole;
        for (Object o : options) {
            String e = entity(o);
            if (e == null) {
                count("unrepresented:" + cb);
                return;
            }
            a.opts.add(e);
        }
        List<Integer> p = places(options, chosen, false);
        if (p == null || p.size() < a.min || p.size() > a.max) {
            count("unrepresented:" + cb);
            return;
        }
        write(a, p);
    }

    private void order(String cb, String step, String obs, List<?> options, Iterable<?> chosen, SpellAbility sa) {
        V2Ask a = about(new V2Ask(cb, "order"), sa);
        a.obs = obs;
        a.step = step;
        for (Object o : options) {
            String e = entity(o);
            if (e == null) {
                count("unrepresented:" + cb);
                return;
            }
            a.opts.add(e);
        }
        a.min = a.max = options.size();
        List<Integer> p = places(options, chosen, false);
        if (p == null || p.size() != options.size()) {
            count("unrepresented:" + cb);
            return;
        }
        write(a, p);
    }

    private void abilities(String cb, String form, String obs, List<SpellAbility> options, Iterable<SpellAbility> chosen,
            int min, int max, boolean rep, SpellAbility sa) {
        V2Ask a = about(new V2Ask(cb, form), sa);
        a.obs = obs;
        List<V2Opt.Built> built = new ArrayList<>();
        for (SpellAbility o : options) {
            built.add(V2Opt.build(getGame(), getPlayer(), o, false));
        }
        List<V2Opt.Built> merged = V2Opt.merge(getGame(), built, form.equals("order"));
        for (V2Opt.Built b : merged) {
            a.opts.add(b.json());
        }
        int n = merged.size();
        a.rep = rep;
        if (form.equals("order")) {
            a.min = a.max = n;
        } else if (form.equals("set")) {
            a.min = Math.max(0, rep ? min : Math.min(min, n));
            a.max = Math.max(a.min, rep ? max : Math.min(max, n));
        }
        List<Integer> p = new ArrayList<>();
        if (chosen != null) {
            for (SpellAbility c : chosen) {
                int at = V2Opt.indexOf(getGame(), getPlayer(), merged, c);
                if (at < 0 || (!rep && p.contains(at))) {
                    count("unrepresented:" + cb);
                    return;
                }
                p.add(at);
            }
        }
        if (form.equals("one") ? p.size() != 1 && n > 0 : form.equals("order") ? p.size() != n : p.size() < a.min || p.size() > a.max) {
            count("unrepresented:" + cb);
            return;
        }
        write(a, a.opts.isEmpty() ? List.of() : p);
    }

    private static List<Card> list(Iterable<Card> cards) {
        List<Card> out = new ArrayList<>();
        if (cards != null) {
            for (Card c : cards) {
                out.add(c);
            }
        }
        return out;
    }

    /** Whether `cards` are the top cards of one library in their order: a seat shown them learns their places. */
    private static boolean isTop(List<Card> cards) {
        if (cards.isEmpty() || cards.get(0) == null || cards.get(0).getZone() == null
                || !cards.get(0).getZone().is(ZoneType.Library)) {
            return false;
        }
        Player owner = cards.get(0).getZone().getPlayer();
        CardCollectionView lib = owner.getCardsIn(ZoneType.Library);
        if (lib.size() < cards.size()) {
            return false;
        }
        for (int i = 0; i < cards.size(); i++) {
            if (lib.get(i).getId() != cards.get(i).getId()) {
                return false;
            }
        }
        return true;
    }

    private void shown(List<Card> cards, ZoneType zone, int owner, String how) {
        shown(cards, zone, owner, how, isTop(cards));
    }

    /** `place`: the seat also learns where in a library the cards are. A
     *  showing of cards the seat knows already is not written. */
    private void shown(List<Card> cards, ZoneType zone, int owner, String how, boolean place) {
        if (!V2Frame.news(getGame(), seat(getPlayer()), cards)) {
            return;
        }
        V2Frame.show(getGame(), seat(getPlayer()), cards, place,
                zone == null ? "none" : zone.toString().toLowerCase(), owner, how);
    }

    /** The observation of an ask that chooses among cards. A choice among
     *  cards shows them to the seat that chooses, and the engine posts
     *  nothing for it: the cards a delayed reveal holds and the options in a
     *  library or a hand are shown first, so that the observation holds every
     *  card an option names. A seat that searches a library sees it in its
     *  order (rule 701.19), so it learns the places too. */
    private String obs(Iterable<?> options, DelayedReveal dr) {
        if (dr != null) {
            List<Card> found = new ArrayList<>();
            for (CardView cv : dr.getCards()) {
                Card c = getGame().findByView(cv);
                if (c != null) {
                    found.add(c);
                }
            }
            disclose(found, "look");
        }
        List<Card> cards = new ArrayList<>();
        if (options != null) {
            for (Object o : options) {
                if (o instanceof Card) {
                    cards.add((Card) o);
                }
            }
        }
        disclose(cards, "choice");
        return obs();
    }

    private void disclose(List<Card> cards, String how) {
        List<Card> left = new ArrayList<>(cards);
        while (!left.isEmpty()) {
            forge.game.zone.Zone z = left.get(0).getZone();
            List<Card> group = new ArrayList<>();
            for (Card c : left) {
                if (c.getZone() == z) {
                    group.add(c);
                }
            }
            left.removeAll(group);
            if (z != null && (z.is(ZoneType.Library) || z.is(ZoneType.Hand))) {
                shown(group, z.getZoneType(), seat(z.getPlayer()), how, z.is(ZoneType.Library));
            }
        }
    }

    // ------------------------------------------------------------------
    // priority and the action it opens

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
        List<V2Opt.Built> opts = V2Opt.listing(getGame(), getPlayer());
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

    private void priority(String obs, List<V2Opt.Built> opts, SpellAbility sa) {
        Game g = getGame();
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
                String kind = sa.isManaAbility() ? "stock_pick_mana" : refused ? "stock_pick_refused"
                        : "stock_pick_unlisted";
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
        long s = V2Frame.ask(g, getPlayer(), a);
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
            priority(obs(), V2Opt.listing(g, getPlayer()), sa);
        }
        pending = null;
        V2Frame.openAction(g, getPlayer(), true);
        boolean failedBefore = getAi().hasFailedToCast(sa);
        boolean ok = false;
        try {
            ok = super.playChosenSpellAbility(sa);
        } finally {
            boolean failed = !failedBefore && getAi().hasFailedToCast(sa);
            V2Frame.closeAction(g, !failed, failed ? "not_played" : null);
        }
        return ok;
    }

    // ------------------------------------------------------------------
    // yes or no

    @Override
    public boolean mulliganKeepHand(Player firstPlayer, int cardsToReturn) {
        if (!live()) {
            return super.mulliganKeepHand(firstPlayer, cardsToReturn);
        }
        return yesNo(V2Ask.yesNo("mulliganKeepHand(Player,int)"), () -> super.mulliganKeepHand(firstPlayer, cardsToReturn));
    }

    @Override
    public boolean confirmAction(SpellAbility sa, PlayerActionConfirmMode mode, String message, List<String> options,
            Card cardToShow, Map<String, Object> params) {
        if (!live()) {
            return super.confirmAction(sa, mode, message, options, cardToShow, params);
        }
        V2Ask a = about(V2Ask.yesNo("confirmAction(SpellAbility,PlayerActionConfirmMode,String,List,Card,Map)"), sa);
        a.q = mode == null ? null : String.valueOf(mode);
        return yesNo(a, () -> super.confirmAction(sa, mode, message, options, cardToShow, params));
    }

    @Override
    public boolean confirmTrigger(WrappedAbility wrapper) {
        if (!live()) {
            return super.confirmTrigger(wrapper);
        }
        return yesNo(about(V2Ask.yesNo("confirmTrigger(WrappedAbility)"), wrapper), () -> super.confirmTrigger(wrapper));
    }

    @Override
    public boolean confirmReplacementEffect(ReplacementEffect replacementEffect, SpellAbility effectSA,
            GameEntity affected, String question) {
        if (!live()) {
            return super.confirmReplacementEffect(replacementEffect, effectSA, affected, question);
        }
        V2Ask a = about(V2Ask.yesNo("confirmReplacementEffect(ReplacementEffect,SpellAbility,GameEntity,String)"), effectSA);
        return yesNo(a, () -> super.confirmReplacementEffect(replacementEffect, effectSA, affected, question));
    }

    @Override
    public boolean payCostToPreventEffect(Cost cost, SpellAbility sa, boolean alreadyPaid, FCollectionView<Player> allPayers) {
        if (!live()) {
            return super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers);
        }
        V2Ask a = about(V2Ask.yesNo("payCostToPreventEffect(Cost,SpellAbility,boolean,FCollectionView)"), sa);
        return yesNo(a, () -> super.payCostToPreventEffect(cost, sa, alreadyPaid, allPayers));
    }

    @Override
    public boolean playSaFromPlayEffect(SpellAbility tgtSA) {
        if (!live()) {
            return super.playSaFromPlayEffect(tgtSA);
        }
        return yesNo(about(V2Ask.yesNo("playSaFromPlayEffect(SpellAbility)"), tgtSA), () -> super.playSaFromPlayEffect(tgtSA));
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Boolean defaultVal) {
        if (!live()) {
            return super.chooseBinary(sa, question, kindOfChoice, defaultVal);
        }
        V2Ask a = about(V2Ask.yesNo("chooseBinary(SpellAbility,String,BinaryChoiceType,Boolean)"), sa);
        a.q = String.valueOf(kindOfChoice);
        return yesNo(a, () -> super.chooseBinary(sa, question, kindOfChoice, defaultVal));
    }

    @Override
    public boolean chooseBinary(SpellAbility sa, String question, BinaryChoiceType kindOfChoice, Map<String, Object> params) {
        if (!live()) {
            return super.chooseBinary(sa, question, kindOfChoice, params);
        }
        V2Ask a = about(V2Ask.yesNo("chooseBinary(SpellAbility,String,BinaryChoiceType,Map)"), sa);
        a.q = String.valueOf(kindOfChoice);
        return yesNo(a, () -> super.chooseBinary(sa, question, kindOfChoice, params));
    }

    @Override
    public boolean willPutCardOnTop(Card c) {
        if (!live()) {
            return super.willPutCardOnTop(c);
        }
        V2Ask a = V2Ask.yesNo("willPutCardOnTop(Card)");
        a.host = c;
        return yesNo(a, () -> super.willPutCardOnTop(c));
    }

    // ------------------------------------------------------------------
    // numbers

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max) {
        if (!live()) {
            return super.chooseNumber(sa, title, min, max);
        }
        return number(about(V2Ask.number("chooseNumber(SpellAbility,String,int,int)", min, max), sa),
                () -> super.chooseNumber(sa, title, min, max));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, int min, int max, Map<String, Object> params) {
        if (!live()) {
            return super.chooseNumber(sa, title, min, max, params);
        }
        return number(about(V2Ask.number("chooseNumber(SpellAbility,String,int,int,Map)", min, max), sa),
                () -> super.chooseNumber(sa, title, min, max, params));
    }

    @Override
    public int chooseNumber(SpellAbility sa, String title, List<Integer> options, Player relatedPlayer) {
        if (!live()) {
            return super.chooseNumber(sa, title, options, relatedPlayer);
        }
        String obs = obs();
        int r = super.chooseNumber(sa, title, options, relatedPlayer);
        V2Ask a = about(new V2Ask("chooseNumber(SpellAbility,String,List,Player)", "one"), sa);
        a.obs = obs;
        List<Integer> distinct = new ArrayList<>();
        for (Integer o : options) {
            if (!distinct.contains(o)) {
                distinct.add(o);
                a.opts.add(V2Opt.num(o));
            }
        }
        if (distinct.contains(r)) {
            write(a, List.of(distinct.indexOf(r)));
        } else {
            count("unrepresented:" + a.cb);
        }
        return r;
    }

    @Override
    public int chooseNumberForKeywordCost(SpellAbility sa, Cost cost, KeywordInterface keyword, String prompt, int max) {
        if (!live()) {
            return super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max);
        }
        V2Ask a = about(V2Ask.number("chooseNumberForKeywordCost(SpellAbility,Cost,KeywordInterface,String,int)", 0, max), sa);
        return number(a, () -> super.chooseNumberForKeywordCost(sa, cost, keyword, prompt, max));
    }

    // ------------------------------------------------------------------
    // one of a list

    @Override
    public Player chooseStartingPlayer(boolean isFirstGame) {
        if (!live()) {
            return super.chooseStartingPlayer(isFirstGame);
        }
        String obs = obs();
        Player r = super.chooseStartingPlayer(isFirstGame);
        one("chooseStartingPlayer(boolean)", obs, new ArrayList<>(getGame().getRegisteredPlayers()), r, false, null);
        return r;
    }

    @Override
    public <T extends GameEntity> T chooseSingleEntityForEffect(FCollectionView<T> optionList, DelayedReveal delayedReveal,
            SpellAbility sa, String title, boolean isOptional, Player targetedPlayer, Map<String, Object> params) {
        if (!live()) {
            return super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params);
        }
        String obs = obs(optionList, delayedReveal);
        T r = super.chooseSingleEntityForEffect(optionList, delayedReveal, sa, title, isOptional, targetedPlayer, params);
        one("chooseSingleEntityForEffect(FCollectionView,DelayedReveal,SpellAbility,String,boolean,Player,Map)", obs,
                new ArrayList<>(optionList), r, isOptional, sa);
        return r;
    }

    @Override
    public Card chooseSingleCardForZoneChange(ZoneType destination, List<ZoneType> origin, SpellAbility sa,
            CardCollection fetchList, DelayedReveal delayedReveal, String selectPrompt, boolean isOptional, Player decider) {
        if (!live()) {
            return super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt,
                    isOptional, decider);
        }
        String obs = obs(fetchList, delayedReveal);
        List<Card> options = list(fetchList);
        Card r = super.chooseSingleCardForZoneChange(destination, origin, sa, fetchList, delayedReveal, selectPrompt,
                isOptional, decider);
        one("chooseSingleCardForZoneChange(ZoneType,List,SpellAbility,CardCollection,DelayedReveal,String,boolean,Player)",
                obs, options, r, isOptional, sa);
        return r;
    }

    @Override
    public SpellAbility chooseSingleSpellForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
            Map<String, Object> params) {
        if (!live()) {
            return super.chooseSingleSpellForEffect(spells, sa, title, params);
        }
        String obs = obs();
        List<SpellAbility> options = new ArrayList<>(spells);
        SpellAbility r = super.chooseSingleSpellForEffect(spells, sa, title, params);
        abilities("chooseSingleSpellForEffect(List,SpellAbility,String,Map)", "one", obs, options,
                r == null ? null : List.of(r), 1, 1, false, sa);
        return r;
    }

    @Override
    public SpellAbility getAbilityToPlay(Card hostCard, List<SpellAbility> abilities, ITriggerEvent triggerEvent) {
        if (!live()) {
            return super.getAbilityToPlay(hostCard, abilities, triggerEvent);
        }
        String obs = obs();
        List<SpellAbility> options = new ArrayList<>(abilities);
        SpellAbility r = super.getAbilityToPlay(hostCard, abilities, triggerEvent);
        abilities("getAbilityToPlay(Card,List,ITriggerEvent)", "one", obs, options, r == null ? null : List.of(r), 1, 1,
                false, null);
        return r;
    }

    private <T extends forge.game.CardTraitBase> T trait(String cb, String tag, List<T> options,
            java.util.function.Supplier<T> body) {
        String obs = obs();
        List<T> opts = new ArrayList<>(options);
        T r = body.get();
        V2Ask a = new V2Ask(cb, "one");
        a.obs = obs;
        List<String> seen = new ArrayList<>();
        int at = -1;
        for (T t : opts) {
            String o = V2Opt.trait(getGame(), t, tag);
            String same = o.substring(0, o.indexOf(",\"eng\""));
            if (seen.contains(same)) {
                // alike in everything the frame holds: one option
                count("options_merged");
                if (t == r && at < 0) {
                    at = seen.indexOf(same);
                }
                continue;
            }
            if (t == r) {
                at = seen.size();
            }
            seen.add(same);
            a.opts.add(o);
        }
        if (at < 0 && !a.opts.isEmpty()) {
            count("unrepresented:" + cb);
        } else {
            write(a, a.opts.isEmpty() ? List.of() : List.of(at));
        }
        return r;
    }

    @Override
    public ReplacementEffect chooseSingleReplacementEffect(List<ReplacementEffect> possibleReplacers) {
        if (!live()) {
            return super.chooseSingleReplacementEffect(possibleReplacers);
        }
        return trait("chooseSingleReplacementEffect(List)", "R", possibleReplacers,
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
        return trait("chooseSingleStaticAbility(List)", "S", possibleStatics,
                () -> super.chooseSingleStaticAbility(possibleStatics));
    }

    private static final String[] COLOR_NAMES = {"W", "U", "B", "R", "G"};

    private List<Byte> colors(ColorSet set, V2Ask a, boolean colorless) {
        List<Byte> out = new ArrayList<>();
        for (int i = 0; i < MagicColor.WUBRG.length; i++) {
            if (set == null || set.hasAnyColor(MagicColor.WUBRG[i])) {
                out.add(MagicColor.WUBRG[i]);
                a.opts.add(V2Opt.sym("color", COLOR_NAMES[i]));
            }
        }
        if (colorless) {
            out.add((byte) 0);
            a.opts.add(V2Opt.sym("color", "C"));
        }
        return out;
    }

    @Override
    public byte chooseColor(String message, SpellAbility sa, ColorSet colors) {
        if (!live()) {
            return super.chooseColor(message, sa, colors);
        }
        String obs = obs();
        byte r = super.chooseColor(message, sa, colors);
        V2Ask a = about(new V2Ask("chooseColor(String,SpellAbility,ColorSet)", "one"), sa);
        a.obs = obs;
        List<Byte> opts = colors(colors, a, false);
        if (opts.contains(r)) {
            write(a, List.of(opts.indexOf(r)));
        } else {
            count("unrepresented:" + a.cb);
        }
        return r;
    }

    @Override
    public byte chooseColorAllowColorless(String message, Card card, ColorSet colors) {
        if (!live()) {
            return super.chooseColorAllowColorless(message, card, colors);
        }
        String obs = obs();
        byte r = super.chooseColorAllowColorless(message, card, colors);
        V2Ask a = new V2Ask("chooseColorAllowColorless(String,Card,ColorSet)", "one");
        a.obs = obs;
        a.host = card;
        List<Byte> opts = colors(colors, a, true);
        if (opts.contains(r)) {
            write(a, List.of(opts.indexOf(r)));
        } else {
            count("unrepresented:" + a.cb);
        }
        return r;
    }

    @Override
    public ColorSet chooseColors(String message, SpellAbility sa, int min, int max, ColorSet options) {
        if (!live()) {
            return super.chooseColors(message, sa, min, max, options);
        }
        String obs = obs();
        ColorSet r = super.chooseColors(message, sa, min, max, options);
        V2Ask a = about(V2Ask.set("chooseColors(String,SpellAbility,int,int,ColorSet)", 0, 0), sa);
        a.obs = obs;
        List<Byte> opts = colors(options, a, false);
        a.min = Math.max(0, Math.min(min, opts.size()));
        a.max = Math.max(a.min, Math.min(max, opts.size()));
        List<Integer> picks = new ArrayList<>();
        for (int i = 0; i < opts.size(); i++) {
            if (r != null && r.hasAnyColor(opts.get(i))) {
                picks.add(i);
            }
        }
        if (picks.size() < a.min || picks.size() > a.max) {
            count("unrepresented:" + a.cb);
        } else {
            write(a, picks);
        }
        return r;
    }

    private void symbol(String cb, String sp, String obs, Collection<?> options, Object chosen, SpellAbility sa) {
        V2Ask a = about(new V2Ask(cb, "one"), sa);
        a.obs = obs;
        List<String> names = new ArrayList<>();
        for (Object o : options) {
            String n = String.valueOf(o);
            if (!names.contains(n)) {
                names.add(n);
                a.opts.add(V2Opt.sym(sp, n));
            }
        }
        int at = chosen == null ? -1 : names.indexOf(String.valueOf(chosen));
        if (at < 0 && !names.isEmpty()) {
            count("unrepresented:" + cb);
        } else {
            write(a, names.isEmpty() ? List.of() : List.of(at));
        }
    }

    @Override
    public CounterType chooseCounterType(List<CounterType> options, SpellAbility sa, String prompt, Map<String, Object> params) {
        if (!live()) {
            return super.chooseCounterType(options, sa, prompt, params);
        }
        String obs = obs();
        List<CounterType> opts = new ArrayList<>(options);
        CounterType r = super.chooseCounterType(options, sa, prompt, params);
        symbol("chooseCounterType(List,SpellAbility,String,Map)", "counter", obs, opts, r, sa);
        return r;
    }

    @Override
    public String chooseSomeType(String kindOfType, SpellAbility sa, Collection<String> validTypes, boolean isOptional) {
        if (!live()) {
            return super.chooseSomeType(kindOfType, sa, validTypes, isOptional);
        }
        String obs = obs();
        List<String> opts = new ArrayList<>(validTypes);
        String r = super.chooseSomeType(kindOfType, sa, validTypes, isOptional);
        symbol("chooseSomeType(String,SpellAbility,Collection,boolean)", "type", obs, opts, r, sa);
        return r;
    }

    // ------------------------------------------------------------------
    // sets

    @Override
    public CardCollectionView tuckCardsViaMulligan(CardCollectionView hand, int cardsToReturn) {
        if (!live()) {
            return super.tuckCardsViaMulligan(hand, cardsToReturn);
        }
        String obs = obs();
        List<Card> opts = list(hand);
        CardCollectionView r = super.tuckCardsViaMulligan(hand, cardsToReturn);
        set("tuckCardsViaMulligan(CardCollectionView,int)", null, obs, opts, r, cardsToReturn, cardsToReturn, null, null, false);
        return r;
    }

    @Override
    public <T extends GameEntity> List<T> chooseEntitiesForEffect(FCollectionView<T> optionList, int min, int max,
            DelayedReveal delayedReveal, SpellAbility sa, String title, Player targetedPlayer, Map<String, Object> params) {
        if (!live()) {
            return super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params);
        }
        String obs = obs(optionList, delayedReveal);
        List<T> opts = new ArrayList<>(optionList);
        List<T> r = super.chooseEntitiesForEffect(optionList, min, max, delayedReveal, sa, title, targetedPlayer, params);
        set("chooseEntitiesForEffect(FCollectionView,int,int,DelayedReveal,SpellAbility,String,Player,Map)", null, obs,
                opts, r, min, max, sa, null, false);
        return r;
    }

    @Override
    public CardCollectionView chooseCardsForEffect(CardCollectionView sourceList, SpellAbility sa, String title, int min,
            int max, boolean isOptional, Map<String, Object> params) {
        if (!live()) {
            return super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        }
        String obs = obs(sourceList, null);
        List<Card> opts = list(sourceList);
        CardCollectionView r = super.chooseCardsForEffect(sourceList, sa, title, min, max, isOptional, params);
        set("chooseCardsForEffect(CardCollectionView,SpellAbility,String,int,int,boolean,Map)", null, obs, opts, r,
                isOptional ? 0 : min, max, sa, null, false);
        return r;
    }

    @Override
    public CardCollection chooseCardsToDiscardFrom(Player p, SpellAbility sa, CardCollection validCards, int min, int max,
            DelayedReveal delayedReveal) {
        if (!live()) {
            return super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal);
        }
        String obs = obs(validCards, delayedReveal);
        List<Card> opts = list(validCards);
        CardCollection r = super.chooseCardsToDiscardFrom(p, sa, validCards, min, max, delayedReveal);
        set("chooseCardsToDiscardFrom(Player,SpellAbility,CardCollection,int,int,DelayedReveal)", null, obs, opts, r, min,
                max, sa, null, false);
        return r;
    }

    @Override
    public CardCollectionView chooseCardsToDiscardToMaximumHandSize(int numDiscard) {
        if (!live()) {
            return super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
        }
        String obs = obs();
        List<Card> opts = list(getPlayer().getCardsIn(ZoneType.Hand));
        CardCollectionView r = super.chooseCardsToDiscardToMaximumHandSize(numDiscard);
        set("chooseCardsToDiscardToMaximumHandSize(int)", null, obs, opts, r, numDiscard, numDiscard, null, null, false);
        return r;
    }

    @Override
    public CardCollectionView choosePermanentsToSacrifice(SpellAbility sa, int min, int max, CardCollectionView validTargets,
            String message) {
        if (!live()) {
            return super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        }
        String obs = obs();
        List<Card> opts = list(validTargets);
        CardCollectionView r = super.choosePermanentsToSacrifice(sa, min, max, validTargets, message);
        set("choosePermanentsToSacrifice(SpellAbility,int,int,CardCollectionView,String)", null, obs, opts, r, min, max, sa,
                null, false);
        return r;
    }

    @Override
    public List<SpellAbility> chooseSpellAbilitiesForEffect(List<SpellAbility> spells, SpellAbility sa, String title,
            int num, Map<String, Object> params) {
        if (!live()) {
            return super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params);
        }
        String obs = obs();
        List<SpellAbility> opts = new ArrayList<>(spells);
        List<SpellAbility> r = super.chooseSpellAbilitiesForEffect(spells, sa, title, num, params);
        abilities("chooseSpellAbilitiesForEffect(List,SpellAbility,String,int,Map)", "set", obs, opts, r, 0, num, false, sa);
        return r;
    }

    @Override
    public List<AbilitySub> chooseModeForAbility(SpellAbility sa, List<AbilitySub> possible, int min, int num,
            boolean allowRepeat) {
        if (!live()) {
            return super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
        }
        String obs = obs();
        List<SpellAbility> opts = new ArrayList<>(possible);
        List<AbilitySub> r = super.chooseModeForAbility(sa, possible, min, num, allowRepeat);
        abilities("chooseModeForAbility(SpellAbility,List,int,int,boolean)", "set", obs, opts,
                r == null ? null : new ArrayList<SpellAbility>(r), r == null || r.isEmpty() ? 0 : min, num, allowRepeat, sa);
        return r;
    }

    @Override
    public CardCollectionView chooseCardsToDelve(int genericAmount, CardCollection grave) {
        if (V2Frame.on(getGame()) && V2Probe.on()) {
            count("probe:chooseCardsToDelve");
        }
        if (!live()) {
            return super.chooseCardsToDelve(genericAmount, grave);
        }
        String obs = obs();
        List<Card> opts = list(grave);
        CardCollectionView r = super.chooseCardsToDelve(genericAmount, grave);
        set("chooseCardsToDelve(int,CardCollection)", null, obs, opts, r, 0, genericAmount, null, null, false);
        return r;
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
        String obs = obs();
        List<Card> opts = list(untappedCards);
        Map<Card, ManaCostShard> r = super.chooseCardsForConvokeOrImprovise(sa, manaCost, untappedCards, artifacts,
                creatures, maxReduction);
        set("chooseCardsForConvokeOrImprovise(SpellAbility,ManaCost,CardCollectionView,boolean,boolean,Integer)", null, obs,
                opts, r == null ? null : r.keySet(), 0, opts.size(), sa, null, false);
        return r;
    }

    @Override
    public List<OptionalCostValue> chooseOptionalCosts(SpellAbility chosen, List<OptionalCostValue> optionalCostValues) {
        if (V2Frame.on(getGame())) {
            count(V2Probe.on() ? "probe:chooseOptionalCosts" : "live:chooseOptionalCosts");
        }
        return super.chooseOptionalCosts(chosen, optionalCostValues);
    }

    // ------------------------------------------------------------------
    // orders and arrangements

    @Override
    public List<SpellAbility> orderSimultaneousSa(List<SpellAbility> activePlayerSAs) {
        if (!live()) {
            return super.orderSimultaneousSa(activePlayerSAs);
        }
        String obs = obs();
        List<SpellAbility> opts = new ArrayList<>(activePlayerSAs);
        List<SpellAbility> r = super.orderSimultaneousSa(activePlayerSAs);
        abilities("orderSimultaneousSa(List)", "order", obs, opts, r, opts.size(), opts.size(), false, null);
        return r;
    }

    @Override
    public CardCollectionView orderMoveToZoneList(CardCollectionView cards, ZoneType destinationZone, SpellAbility source) {
        if (!live()) {
            return super.orderMoveToZoneList(cards, destinationZone, source);
        }
        String obs = obs(cards, null);
        List<Card> opts = list(cards);
        CardCollectionView r = super.orderMoveToZoneList(cards, destinationZone, source);
        order("orderMoveToZoneList(CardCollectionView,ZoneType,SpellAbility)", null, obs, opts, r, source);
        V2Frame.arranger(getGame(), seat(getPlayer()));
        return r;
    }

    private ImmutablePair<CardCollection, CardCollection> arrange(String cb, CardCollection topN, boolean orderRest,
            java.util.function.Supplier<ImmutablePair<CardCollection, CardCollection>> body) {
        List<Card> opts = list(topN);
        if (!opts.isEmpty() && opts.get(0).getZone() != null) {
            shown(opts, ZoneType.Library, seat(opts.get(0).getZone().getPlayer()), "look");
        }
        String obs = obs();
        ImmutablePair<CardCollection, CardCollection> r = body.get();
        List<Card> top = r == null ? new ArrayList<>() : list(r.getLeft());
        List<Card> rest = r == null ? new ArrayList<>() : list(r.getRight());
        set(cb, "keep", obs, opts, top, 0, opts.size(), null, null, false);
        if (top.size() > 1) {
            List<Card> sorted = new ArrayList<>(top);
            sorted.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
            order(cb, "order", null, sorted, top, null);
        }
        if (orderRest && rest.size() > 1) {
            List<Card> sorted = new ArrayList<>(rest);
            sorted.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
            order(cb, "order", null, sorted, rest, null);
        }
        V2Frame.arranger(getGame(), seat(getPlayer()));
        return r;
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForScry(CardCollection topN) {
        if (!live()) {
            return super.arrangeForScry(topN);
        }
        return arrange("arrangeForScry(CardCollection)", topN, true, () -> super.arrangeForScry(topN));
    }

    @Override
    public ImmutablePair<CardCollection, CardCollection> arrangeForSurveil(CardCollection topN) {
        if (!live()) {
            return super.arrangeForSurveil(topN);
        }
        return arrange("arrangeForSurveil(CardCollection)", topN, false, () -> super.arrangeForSurveil(topN));
    }

    // ------------------------------------------------------------------
    // combat, rewritten from the heuristic's whole answer

    @Override
    public void declareAttackers(Player attacker, Combat combat) {
        if (!live()) {
            super.declareAttackers(attacker, combat);
            return;
        }
        String cb = "declareAttackers(Player,Combat)";
        String obs = obs();
        List<Card> can = new ArrayList<>();
        for (Card c : attacker.getCreaturesInPlay()) {
            if (CombatUtil.canAttack(c)) {
                can.add(c);
            }
        }
        can.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
        List<GameEntity> defenders = new ArrayList<>(combat.getDefenders());
        super.declareAttackers(attacker, combat);
        List<Card> chosen = new ArrayList<>();
        for (Card c : combat.getAttackers()) {
            if (c.getController() == attacker) {
                chosen.add(c);
            }
        }
        chosen.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
        if (!can.containsAll(chosen)) {
            count("unrepresented:" + cb);
            return;
        }
        set(cb, "attackers", obs, can, chosen, 0, can.size(), null, null, true);
        if (defenders.size() < 2) {
            return;
        }
        for (Card c : chosen) {
            List<GameEntity> may = new ArrayList<>();
            for (GameEntity d : defenders) {
                if (CombatUtil.canAttack(c, d)) {
                    may.add(d);
                }
            }
            GameEntity d = combat.getDefenderByAttacker(c);
            if (may.size() < 2 || !may.contains(d)) {
                continue;
            }
            V2Ask a = new V2Ask(cb, "one");
            a.step = "defender";
            a.subj = "{\"e\":" + c.getId() + "}";
            a.whole = true;
            for (GameEntity m : may) {
                a.opts.add(entity(m));
            }
            write(a, List.of(may.indexOf(d)));
        }
    }

    @Override
    public void declareBlockers(Player defender, Combat combat) {
        if (!live()) {
            super.declareBlockers(defender, combat);
            return;
        }
        String cb = "declareBlockers(Player,Combat)";
        String obs = obs();
        List<Card> blockers = new ArrayList<>();
        List<List<Card>> may = new ArrayList<>();
        List<Card> mine = new ArrayList<>();
        for (Card c : defender.getCreaturesInPlay()) {
            mine.add(c);
        }
        mine.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
        for (Card b : mine) {
            if (!CombatUtil.canBlock(b, combat)) {
                continue;
            }
            List<Card> atk = new ArrayList<>();
            for (Card a : combat.getAttackers()) {
                if (CombatUtil.canBlock(a, b, combat)) {
                    atk.add(a);
                }
            }
            if (!atk.isEmpty()) {
                atk.sort((x, y) -> Integer.compare(x.getId(), y.getId()));
                blockers.add(b);
                may.add(atk);
            }
        }
        super.declareBlockers(defender, combat);
        boolean firstAsk = true;
        for (int i = 0; i < blockers.size(); i++) {
            Card b = blockers.get(i);
            List<Card> blocked = list(combat.getAttackersBlockedBy(b));
            if (!may.get(i).containsAll(blocked)) {
                count("unrepresented:" + cb);
                continue;
            }
            set(cb, "blocker", firstAsk ? obs : null, may.get(i), blocked, 0, Math.max(1, blocked.size()), null,
                    "{\"e\":" + b.getId() + "}", true);
            firstAsk = false;
        }
    }

    @Override
    public Map<Card, Integer> assignCombatDamage(Card attacker, CardCollectionView blockers, CardCollectionView remaining,
            int damageDealt, GameEntity defender, boolean overrideOrder) {
        if (!live()) {
            return super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
        }
        String cb = "assignCombatDamage(Card,CardCollectionView,CardCollectionView,int,GameEntity,boolean)";
        String obs = obs();
        Map<Card, Integer> r = super.assignCombatDamage(attacker, blockers, remaining, damageDealt, defender, overrideOrder);
        if (r == null) {
            return r;
        }
        // the recipients in the engine's order: the blockers, then the defender where the map names it (a null key)
        List<Card> recipients = new ArrayList<>();
        for (Card b : blockers) {
            recipients.add(b);
        }
        if (r.containsKey(null)) {
            recipients.add(null);
        }
        int left = damageDealt;
        boolean firstAsk = true;
        for (int i = 0; i + 1 < recipients.size(); i++) {
            Card to = recipients.get(i);
            int n = r.getOrDefault(to, 0);
            V2Ask a = V2Ask.number(cb, 0, Math.max(0, left));
            a.step = "amount";
            a.host = attacker;
            a.obs = firstAsk ? obs : null;
            a.subj = to != null ? "{\"e\":" + to.getId() + "}"
                    : defender instanceof Player ? "{\"pi\":" + seat((Player) defender) + "}"
                    : defender instanceof Card ? "{\"e\":" + ((Card) defender).getId() + "}" : null;
            firstAsk = false;
            long s = V2Frame.ask(getGame(), getPlayer(), a);
            V2Frame.answer(getGame(), s, a, null, Math.max(0, Math.min(left, n)));
            left -= n;
        }
        return r;
    }

    // ------------------------------------------------------------------
    // what the seat is shown

    @Override
    public void reveal(CardCollectionView cards, ZoneType zone, Player owner, String messagePrefix, boolean addSuffix) {
        if (V2Frame.on(getGame())) {
            shown(list(cards), zone, seat(owner), "reveal");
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
            shown(found, zone, o, "reveal");
        }
        super.reveal(cards, zone, owner, messagePrefix, addSuffix);
    }

    @Override
    public void notifyOfValue(SpellAbility saSource, GameObject realtedTarget, String value) {
        if (V2Frame.on(getGame())) {
            Card host = saSource == null ? null : saSource.getHostCard();
            V2Frame.value(getGame(), seat(getPlayer()), host == null ? -1 : host.getId(), value);
        }
        super.notifyOfValue(saSource, realtedTarget, value);
    }

    // ------------------------------------------------------------------
    // counted and not written

    @Override
    public boolean payManaCost(ManaCost toPay, CostPartMana costPartMana, SpellAbility sa, String prompt,
            ManaConversionMatrix matrix, boolean effect) {
        if (live()) {
            count("unwritten:payManaCost");
        }
        return super.payManaCost(toPay, costPartMana, sa, prompt, matrix, effect);
    }

    @Override
    public boolean chooseTargetsFor(SpellAbility currentAbility) {
        if (live()) {
            count("unwritten:chooseTargetsFor");
        }
        return super.chooseTargetsFor(currentAbility);
    }
}
