package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.common.collect.Multiset;

import forge.card.MagicColor;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollectionView;

/**
 * The observation of a version-4 ask (store.schema.json, obs): the whole
 * state, with for each card the seats that know it. It is ObsSnapshot's
 * walk with the hidden-card tracker's knowledge in place of the engine's
 * look permission: `vis` is a list of seats, a library card some seat can
 * place is written with its place (`top`), and `rest` lists what each seat
 * has identified and cannot place. A card a card names (a chosen card, a
 * target) is a reference with `see`.
 */
final class V2Snap {
    private static final ZoneType[] ZONES = {
            ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command,
    };
    private static final String[] MANA_KEYS = {"W", "U", "B", "R", "G", "C"};

    private V2Snap() {
    }

    static void write(StringBuilder sb, Game g, V2Know know, boolean[] knowsList) {
        List<Player> players = new ArrayList<>(g.getRegisteredPlayers());
        PhaseHandler ph = g.getPhaseHandler();
        PhaseType pt = ph.getPhase();
        sb.append("{\"glob\":{\"turn\":").append(ph.getTurn()).append(",\"ph\":")
                .append(Obs.q(pt == null ? null : pt.toString()));
        int ap = players.indexOf(ph.getPlayerTurn());
        if (ap >= 0) {
            sb.append(",\"ap\":").append(ap);
        }
        if (g.getMonarch() != null) {
            sb.append(",\"mono\":").append(players.indexOf(g.getMonarch()));
        }
        if (g.getHasInitiative() != null) {
            sb.append(",\"init\":").append(players.indexOf(g.getHasInitiative()));
        }
        if (g.isDay()) {
            sb.append(",\"day\":\"day\"");
        } else if (g.isNight()) {
            sb.append(",\"day\":\"night\"");
        }
        sb.append("},\"players\":[");
        for (int i = 0; i < players.size(); i++) {
            Player p = players.get(i);
            sb.append(i > 0 ? "," : "").append("{\"life\":").append(p.getLife());
            if (p.hasLost()) {
                sb.append(",\"lost\":1");
            }
            counters(sb, p.getCounters());
            boolean any = false;
            for (int c = 0; c < MagicColor.WUBRGC.length; c++) {
                int n = p.getManaPool().getAmountOfColor(MagicColor.WUBRGC[c]);
                if (n > 0) {
                    sb.append(any ? "," : ",\"mana\":{").append('"').append(MANA_KEYS[c]).append("\":").append(n);
                    any = true;
                }
            }
            if (any) {
                sb.append('}');
            }
            if (p.getLandsPlayedThisTurn() > 0) {
                sb.append(",\"lands\":").append(p.getLandsPlayedThisTurn());
            }
            sb.append(",\"hand\":").append(p.getCardsIn(ZoneType.Hand).size())
                    .append(",\"lib\":").append(p.getCardsIn(ZoneType.Library).size());
            List<Card> commanders = p.getCommanders();
            if (!commanders.isEmpty()) {
                sb.append(",\"cmdcast\":[");
                for (int j = 0; j < commanders.size(); j++) {
                    sb.append(j > 0 ? "," : "").append(p.getCommanderCast(commanders.get(j)));
                }
                sb.append(']');
            }
            boolean dmg = false;
            for (Map.Entry<Card, Integer> e : p.getCommanderDamage()) {
                if (e.getValue() != null && e.getValue() > 0) {
                    sb.append(dmg ? "," : ",\"cdmg\":[").append("{\"e\":").append(e.getKey().getId())
                            .append(",\"n\":").append(e.getValue()).append('}');
                    dmg = true;
                }
            }
            if (dmg) {
                sb.append(']');
            }
            sb.append('}');
        }
        sb.append(']');

        Map<Integer, String> atk = new HashMap<>();
        Map<Integer, List<Integer>> blk = new HashMap<>();
        Combat combat = g.getCombat();
        if (combat != null) {
            for (Card attacker : combat.getAttackers()) {
                GameEntity def = combat.getDefenderByAttacker(attacker);
                if (def instanceof Player) {
                    atk.put(attacker.getId(), "{\"pi\":" + players.indexOf(def) + "}");
                } else if (def instanceof Card) {
                    atk.put(attacker.getId(), "{\"e\":" + ((Card) def).getId() + "}");
                }
                for (Card blocker : combat.getBlockers(attacker)) {
                    blk.computeIfAbsent(blocker.getId(), k -> new ArrayList<>()).add(attacker.getId());
                }
            }
        }

        sb.append(",\"ents\":[");
        boolean first = true;
        for (ZoneType z : ZONES) {
            List<Card> cards = new ArrayList<>();
            for (Player p : players) {
                for (Card c : p.getCardsIn(z)) {
                    cards.add(c);
                }
            }
            cards.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
            for (Card c : cards) {
                sb.append(first ? "" : ",");
                first = false;
                entity(sb, c, z, players.indexOf(c.getController()), players, know, atk, blk);
            }
        }
        for (V2Know.K k : know.knownLibrary()) {
            sb.append(first ? "" : ",");
            first = false;
            entity(sb, k.card, ZoneType.Library, k.zowner, players, know, atk, blk);
        }
        List<Card> stackCards = new ArrayList<>();
        for (Card c : g.getCardsIn(ZoneType.Stack)) {
            stackCards.add(c);
        }
        stackCards.sort((a, b) -> Integer.compare(a.getId(), b.getId()));
        for (Card c : stackCards) {
            sb.append(first ? "" : ",");
            first = false;
            entity(sb, c, ZoneType.Stack, players.indexOf(c.getController()), players, know, atk, blk);
        }
        sb.append(']');

        if (!g.getStack().isEmpty()) {
            sb.append(",\"stack\":[");
            int i = 0;
            for (SpellAbilityStackInstance si : g.getStack()) {
                SpellAbility sa = si.getSpellAbility();
                Card host = sa == null ? null : sa.getHostCard();
                sb.append(i++ > 0 ? "," : "").append("{\"e\":").append(host == null ? -1 : host.getId())
                        .append(",\"c\":").append(Math.max(0, players.indexOf(si.getActivatingPlayer())))
                        .append(",\"si\":").append(si.getId())
                        .append(",\"lbl\":").append(Obs.q(V2Opt.trunc(String.valueOf(sa == null ? si : sa))));
                String k = sa == null ? null : V2Opt.key(g, sa);
                if (k != null) {
                    sb.append(",\"ak\":\"").append(k).append('"');
                }
                if (si.getTargetChoices() != null && !si.getTargetChoices().isEmpty()) {
                    sb.append(",\"tgt\":[");
                    int j = 0;
                    for (Object tgt : si.getTargetChoices()) {
                        if (tgt instanceof Card) {
                            sb.append(j++ > 0 ? "," : "");
                            know.ref(sb, ((Card) tgt).getId(), null);
                        } else if (tgt instanceof Player) {
                            sb.append(j++ > 0 ? "," : "").append("{\"pi\":").append(players.indexOf(tgt)).append('}');
                        }
                    }
                    sb.append(']');
                }
                sb.append('}');
            }
            sb.append(']');
        }
        know.rest(sb, knowsList);
        sb.append('}');
    }

    private static void entity(StringBuilder sb, Card c, ZoneType z, int zoneSeat, List<Player> players, V2Know know,
            Map<Integer, String> atk, Map<Integer, List<Integer>> blk) {
        V2Know.K k = know.of(c.getId());
        boolean hidden = z == ZoneType.Hand || z == ZoneType.Library;
        // a hand's or a library's card belongs to the zone's seat; elsewhere to its controller
        int ctrl = hidden && k != null && k.zowner >= 0 ? k.zowner : Math.max(0, zoneSeat);
        int own = players.indexOf(c.getOwner());
        sb.append("{\"e\":").append(c.getId()).append(",\"n\":").append(Obs.q(V2Know.nameOf(c)))
                .append(",\"z\":").append(Obs.q(z.toString().toLowerCase())).append(",\"c\":").append(ctrl);
        if (own >= 0 && own != ctrl) {
            sb.append(",\"o\":").append(own);
        }
        if (c.isToken() || c.isTokenCard() || c.isEmblem()) {
            sb.append(",\"tok\":1");
        }
        if (c.isTapped()) {
            sb.append(",\"tap\":1");
        }
        if (z == ZoneType.Battlefield && c.isSick()) {
            sb.append(",\"sick\":1");
        }
        boolean fd = c.isFaceDown() && !hidden;
        if (fd) {
            sb.append(",\"fd\":1");
        }
        if (c.getDamage() > 0) {
            sb.append(",\"dmg\":").append(c.getDamage());
        }
        if (z == ZoneType.Battlefield && c.isCreature()) {
            sb.append(",\"pt\":[").append(c.getNetPower()).append(',').append(c.getNetToughness()).append(']');
        }
        if (!hidden) {
            counters(sb, c.getCounters());
        }
        Card attachedTo = c.getAttachedTo();
        if (attachedTo != null) {
            sb.append(",\"att\":").append(attachedTo.getId());
        }
        if (!hidden) {
            choices(sb, c, players, know);
        }
        String atkRef = atk.get(c.getId());
        if (atkRef != null) {
            sb.append(",\"atk\":").append(atkRef);
        }
        List<Integer> blocking = blk.get(c.getId());
        if (blocking != null) {
            sb.append(",\"blk\":").append(blocking.toString().replace(" ", ""));
        }
        // who knows which card it is, where that is not the zone's default
        int knows = k == null ? 0 : k.knows;
        int dflt;
        if (z == ZoneType.Hand) {
            dflt = 1 << ctrl;
        } else if (z == ZoneType.Library) {
            dflt = 0;
        } else if (!fd) {
            dflt = know.all();
        } else {
            dflt = z == ZoneType.Battlefield ? 1 << ctrl : 0;
        }
        if (knows != dflt || z == ZoneType.Library) {
            V2Know.seatsField(sb, "vis", knows);
        }
        if (z == ZoneType.Library && k != null) {
            sb.append(",\"top\":").append(k.index);
        }
        if (k != null) {
            know.sg(sb, k);
        }
        sb.append('}');
    }

    /** What was chosen for a card, read from the view (the table's public
     *  knowledge). A chosen card is a reference, never a bare id. */
    private static void choices(StringBuilder sb, Card c, List<Player> players, V2Know know) {
        CardView v = c.getView();
        if (v == null) {
            return;
        }
        StringBuilder ch = new StringBuilder();
        List<String> cols = v.getChosenColors();
        if (cols != null && !cols.isEmpty()) {
            ch.append(",\"col\":[");
            for (int i = 0; i < cols.size(); i++) {
                ch.append(i > 0 ? "," : "").append(Obs.q(cols.get(i)));
            }
            ch.append(']');
        }
        String t = v.getChosenType();
        if (t != null && !t.isEmpty()) {
            ch.append(",\"typ\":").append(Obs.q(t));
        }
        String t2 = v.getChosenType2();
        if (t2 != null && !t2.isEmpty()) {
            ch.append(",\"typ2\":").append(Obs.q(t2));
        }
        String num = v.getChosenNumber();
        if (num != null && !num.isEmpty()) {
            try {
                ch.append(",\"num\":").append(Integer.parseInt(num));
            } catch (NumberFormatException ignored) {
            }
        }
        PlayerView pl = v.getChosenPlayer();
        if (pl != null) {
            for (int i = 0; i < players.size(); i++) {
                if (players.get(i).getView() == pl) {
                    ch.append(",\"pl\":{\"pi\":").append(i).append('}');
                    break;
                }
            }
        }
        FCollectionView<CardView> cards = v.getChosenCards();
        if (cards != null && !cards.isEmpty()) {
            ch.append(",\"ent\":[");
            int i = 0;
            for (CardView cv : cards) {
                ch.append(i++ > 0 ? "," : "");
                know.ref(ch, cv.getId(), null);
            }
            ch.append(']');
        }
        List<String> named = v.getNamedCard();
        if (named != null && !named.isEmpty()) {
            ch.append(",\"nam\":[");
            for (int i = 0; i < named.size(); i++) {
                ch.append(i > 0 ? "," : "").append(Obs.q(named.get(i)));
            }
            ch.append(']');
        }
        if (ch.length() > 0) {
            sb.append(",\"cho\":{").append(ch, 1, ch.length()).append('}');
        }
    }

    private static void counters(StringBuilder sb, Multiset<CounterType> counters) {
        if (counters == null || counters.isEmpty()) {
            return;
        }
        sb.append(",\"cnt\":{");
        int i = 0;
        for (Multiset.Entry<CounterType> e : counters.entrySet()) {
            sb.append(i++ > 0 ? "," : "").append(Obs.q(e.getElement().toString())).append(':').append(e.getCount());
        }
        sb.append('}');
    }
}
