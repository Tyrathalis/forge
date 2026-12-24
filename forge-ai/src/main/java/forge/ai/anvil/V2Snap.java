package forge.ai.anvil;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.google.common.collect.Multiset;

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
 * The observation of an ask (store.schema.json, obs): the whole
 * state, with for each card the seats that know it. It is ObsSnapshot's
 * walk with the hidden-card tracker's knowledge in place of the engine's
 * look permission: `vis` is a list of seats, a library card some seat can
 * place is written with its place (`top`), and `rest` lists what each seat
 * has identified and cannot place. A card a card names (a chosen card, a
 * target) is a reference with `see`.
 *
 * <p>At interface version 5: a phased-out permanent is listed in its zone
 * with `ph` (point 6), commander damage names the commander by its owner and
 * its place among the owner's commanders (point 7), a stack entry holds no
 * engine id and names a target that is another entry by that entry's place
 * from the bottom of the stack (points 8 and 9).
 *
 * <p>At interface version 7: a card is named by the face that is up and says
 * its types, colours and keywords wherever it is not its printed front face
 * ({@link #ownWords}), a stack entry holds what was announced ({@link V2Stack}),
 * and the public marks and links of cards, the seat that plays first, speed,
 * the Ring and tied mana are written ({@link V2Marks}).
 */
final class V2Snap {
    private static final ZoneType[] ZONES = {
            ZoneType.Battlefield, ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command, ZoneType.Merged,
    };
    static final String[] MANA_KEYS = {"W", "U", "B", "R", "G", "C"};

    private V2Snap() {
    }

    /** `first`: the seat the engine settled as the first to play; -1 while it has settled none. */
    static void write(StringBuilder sb, Game g, V2Know know, boolean[] knowsList, int first0) {
        List<Player> players = new ArrayList<>(g.getRegisteredPlayers());
        PhaseHandler ph = g.getPhaseHandler();
        PhaseType pt = ph.getPhase();
        sb.append("{\"glob\":{\"turn\":").append(ph.getTurn()).append(",\"ph\":")
                .append(Obs.q(pt == null ? null : pt.toString()));
        int ap = players.indexOf(ph.getPlayerTurn());
        if (ap >= 0) {
            sb.append(",\"ap\":").append(ap);
            if (ph.getPlayerTurn().isExtraTurn()) {
                sb.append(",\"xt\":1");
            }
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
        // the engine names the starting player before the mulligans; an action from an opening hand can change it
        int starts = g.getStartingPlayer() != null ? players.indexOf(g.getStartingPlayer()) : first0;
        if (starts >= 0) {
            sb.append(",\"first\":").append(starts);
        }
        sb.append("},\"players\":[");
        know.readCommanders();
        for (int i = 0; i < players.size(); i++) {
            Player p = players.get(i);
            sb.append(i > 0 ? "," : "").append("{\"life\":").append(p.getLife());
            if (p.hasLost()) {
                sb.append(",\"lost\":1");
            }
            counters(sb, p.getCounters());
            boolean any = false;
            // The pool is indexed by mana type, colourless its own (ManaAtom.COLORLESS); MagicColor's colourless is
            // 0 and finds nothing (O-197).
            for (int c = 0; c < forge.card.mana.ManaAtom.MANATYPES.length; c++) {
                int n = p.getManaPool().getAmountOfColor(forge.card.mana.ManaAtom.MANATYPES[c]);
                if (n > 0) {
                    sb.append(any ? "," : ",\"mana\":{").append('"').append(MANA_KEYS[c]).append("\":").append(n);
                    any = true;
                }
            }
            if (any) {
                sb.append('}');
                tiedMana(sb, p);
            }
            if (p.getSpeed() > 0) {
                sb.append(",\"speed\":").append(p.getSpeed());
            }
            if (p.getNumRingTemptedYou() > 0) {
                sb.append(",\"ring\":").append(p.getNumRingTemptedYou());
            }
            if (p.getLandsPlayedThisTurn() > 0) {
                sb.append(",\"lands\":").append(p.getLandsPlayedThisTurn());
            }
            if (p.getSpellsCastThisTurn() > 0) {
                sb.append(",\"cast\":").append(p.getSpellsCastThisTurn());
            }
            if (p.getNumDrawnThisTurn() > 0) {
                sb.append(",\"drawn\":").append(p.getNumDrawnThisTurn());
            }
            limits(sb, p, ph);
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
            commanderDamage(sb, g, p, know);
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
                // with the permanents that are phased out, as the tracker walks them (V2Know.detect)
                for (Card c : p.getCardsIn(z, false)) {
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

        // the stack from the top, as the engine walks it: the first entry resolves next
        List<SpellAbilityStackInstance> stack = new ArrayList<>();
        for (SpellAbilityStackInstance si : g.getStack()) {
            stack.add(si);
        }
        if (!stack.isEmpty()) {
            sb.append(",\"stack\":[");
            for (int i = 0; i < stack.size(); i++) {
                SpellAbilityStackInstance si = stack.get(i);
                SpellAbility sa = si.getSpellAbility();
                // no engine id of the entry (point 9): an entry is named by its place (point 8)
                sb.append(i > 0 ? "," : "").append("{\"e\":").append(stackHost(si))
                        .append(",\"c\":").append(Math.max(0, players.indexOf(si.getActivatingPlayer())))
                        .append(",\"lbl\":").append(Obs.q(V2Opt.trunc(String.valueOf(sa == null ? si : sa))));
                String k = sa == null ? null : V2Opt.key(g, sa);
                if (k != null) {
                    sb.append(',').append(V2Frame.akField(g, V2Opt.hostOf(sa), k));
                }
                if (sa != null) {
                    List<Object> parts = new ArrayList<>();
                    V2Stack.parts(g, parts, sa, false);
                    V2Frame.write(g, sb, parts);
                }
                sb.append('}');
            }
            sb.append(']');
        }
        know.rest(sb, knowsList);
        sb.append('}');
    }

    /** A stack entry's host as the observation names it: its ability's card, -1 where it has none. */
    static int stackHost(SpellAbilityStackInstance si) {
        SpellAbility sa = si.getSpellAbility();
        Card host = sa == null ? null : sa.getHostCard();
        return host == null ? -1 : host.getId();
    }

    /** The place of an ability's entry in a stack listed from the top, counted from the bottom (the identity's
     *  `at`: an entry keeps its place while others are put above it); -1 when it is not on the stack. The entry
     *  is found as the engine finds it (MagicStack.getInstanceMatchingSpellAbilityID). */
    static int stackPlace(List<SpellAbilityStackInstance> fromTop, SpellAbility sa) {
        for (int pass = 0; pass < 2; pass++) {
            for (int i = 0; i < fromTop.size(); i++) {
                SpellAbility on = fromTop.get(i).getSpellAbility();
                if (on != null && (pass == 0 ? on == sa : on.getId() == sa.getId())) {
                    return fromTop.size() - 1 - i;
                }
            }
        }
        return -1;
    }

    /**
     * The combat damage a player has taken from each commander, as {o, k, n}: the seat that owns the commander,
     * the commander's place in that seat's `cmd` list of the game record, and the damage. It names no card, so it
     * never names one a seat has lost sight of (point 7). In the order of owner and place. A card that was made a
     * commander after the game began is in no seat's `cmd`; its damage has no entry and is counted.
     */
    private static void commanderDamage(StringBuilder sb, Game g, Player p, V2Know know) {
        List<int[]> rows = new ArrayList<>();
        for (Map.Entry<Card, Integer> e : p.getCommanderDamage()) {
            if (e.getValue() == null || e.getValue() <= 0) {
                continue;
            }
            int[] place = know.commander(e.getKey());
            if (place == null) {
                V2Frame.count(g, "cdmg_unplaced");
                continue;
            }
            rows.add(new int[] {place[0], place[1], e.getValue()});
        }
        if (rows.isEmpty()) {
            return;
        }
        rows.sort((a, b) -> a[0] != b[0] ? Integer.compare(a[0], b[0]) : Integer.compare(a[1], b[1]));
        sb.append(",\"cdmg\":[");
        for (int i = 0; i < rows.size(); i++) {
            int[] r = rows.get(i);
            sb.append(i > 0 ? "," : "").append("{\"o\":").append(r[0]).append(",\"k\":").append(r[1])
                    .append(",\"n\":").append(r[2]).append('}');
        }
        sb.append(']');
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
        // face down as the tracker holds it: a card a play effect turns face up for a moment stays face down
        boolean fd = (c.isFaceDown() || k != null && k.fd) && !hidden;
        if (fd) {
            sb.append(",\"fd\":1");
        }
        if (z == ZoneType.Battlefield && c.isPhasedOut()) {
            sb.append(",\"ph\":1");       // phased out: still where it was, and every seat knows it (point 6)
        }
        if (c.getDamage() > 0) {
            sb.append(",\"dmg\":").append(c.getDamage());
        }
        boolean fdPublic = fd && c.isFaceDown() && (z == ZoneType.Battlefield || z == ZoneType.Stack);
        if (z == ZoneType.Battlefield && c.isCreature() || fdPublic && c.isCreature()) {
            sb.append(",\"pt\":[").append(c.getNetPower()).append(',').append(c.getNetToughness()).append(']');
        }
        if (fdPublic) {
            faceDown(sb, c);
        } else if (!fd && !hidden && ownWords(c)) {
            faceDown(sb, c);
        }
        if (!hidden) {
            counters(sb, c.getCounters());
        }
        // a card merged with a permanent (mutate) is public and a part of it, and says which
        Card attachedTo = z == ZoneType.Merged ? c.getMergedToCard() : c.getAttachedTo();
        if (attachedTo != null) {
            sb.append(",\"att\":").append(attachedTo.getId());
        } else if (c.getPlayerAttachedTo() != null) {
            sb.append(",\"attp\":").append(players.indexOf(c.getPlayerAttachedTo()));
        }
        if (!hidden) {
            choices(sb, c, fd, players, know);
            V2Marks.write(sb, c, z, fd, players, know);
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

    /**
     * The public characteristics of a face-down permanent or spell (interface version 6, point 4; rule 708.2): its
     * types, colours and keywords as the face-down rule and later effects give them, every seat's to see. A
     * face-down Yedora that is a Forest is a Forest; a disguised card has ward. Written in sorted order.
     */
    private static void faceDown(StringBuilder sb, Card c) {
        // all three, an empty list included: a card that lost every colour or keyword says so (O-196)
        list(sb, "ty", types(c.getType()));
        list(sb, "col", colours(c.getColor()));
        List<String> kw = keywords(c.getKeywords());
        // and what the engine keeps apart from them, since it is no keyword by rule and binds play as one does
        // ("CARDNAME can't block.", "This card doesn't untap during your next untap step.")
        for (String s : c.getHiddenExtrinsicKeywords()) {
            kw.add(V2Know.ENGINE_ID.matcher(s.startsWith("HIDDEN ") ? s.substring(7) : s).replaceAll(""));
        }
        java.util.Collections.sort(kw);
        list(sb, "kw", kw);
    }

    /**
     * Whether a face-up card is written with its own `ty`, `col` and `kw` (interface version 7, point 1). A reader has
     * a row for a card's printed front face and for nothing else, so whatever is not that face says what it is: a
     * token, a copy, a card with another face up, a card with a set of characteristics laid over it (a mutated
     * permanent, a prototyped spell), one with no name, and one an effect has changed.
     */
    static boolean ownWords(Card c) {
        return c.isToken() || c.isTokenCard() || c.isEmblem() || V2Know.copyOrClone(c)
                || c.getCurrentStateName() != forge.card.CardStateName.Original || V2Know.otherState(c)
                || c.getName().isEmpty() || changed(c);
    }

    /** The limits a player is under where they are not the rules' own, and the extra turns it is owed. Read from the
     *  view where the player's getter would ask its controller. */
    private static void limits(StringBuilder sb, Player p, PhaseHandler ph) {
        int lands = p.getView().hasUnlimitedLandPlay() ? -1 : Math.max(0, p.getMaxLandPlays());
        if (lands != 1) {
            sb.append(",\"landmax\":").append(lands);
        }
        int hand = p.isUnlimitedHandSize() ? -1 : Math.max(0, p.getMaxHandSize());
        if (hand != 7) {
            sb.append(",\"handmax\":").append(hand);
        }
        int turns = ph.countExtraTurns(p);
        if (turns > 0) {
            sb.append(",\"xturns\":").append(turns);
        }
    }

    /** The floating mana with a restriction or a rider (interface version 7, point 9), alike units together, in the
     *  order of the pool's keys and then of the text. */
    private static void tiedMana(StringBuilder sb, Player p) {
        Map<String, Integer> alike = new java.util.TreeMap<>();     // the key's place, then the text
        for (forge.game.mana.Mana m : p.getManaPool()) {
            String r = tie(m.getManaAbility());
            if (!r.isEmpty()) {
                alike.merge(manaKey(m.getColor()) + r, 1, Integer::sum);
            }
        }
        if (alike.isEmpty()) {
            return;
        }
        sb.append(",\"manar\":[");
        int i = 0;
        for (Map.Entry<String, Integer> e : alike.entrySet()) {
            sb.append(i++ > 0 ? "," : "").append("{\"m\":\"").append(MANA_KEYS[e.getKey().charAt(0) - '0'])
                    .append("\",\"n\":").append(e.getValue()).append(",\"r\":").append(Obs.q(e.getKey().substring(1)))
                    .append('}');
        }
        sb.append(']');
    }

    /** What a unit of mana is tied to, as the engine writes it: where it may be spent, then what spending it does.
     *  Empty for mana that is tied to nothing. */
    private static String tie(forge.game.spellability.AbilityManaPart mp) {
        if (mp == null) {
            return "";
        }
        List<String> out = new ArrayList<>();
        for (String s : new String[] {mp.getManaRestrictions(), mp.getExtraManaRestriction()}) {
            if (s != null && !s.isEmpty()) {
                out.add(s);
            }
        }
        if (mp.isCannotCounterPaidWith()) {
            out.add("AddsNoCounter");
        }
        if (mp.getKeywords() != null && !mp.getKeywords().isEmpty()) {
            out.add("AddsKeywords:" + mp.getKeywords());
        }
        if (mp.addsCounters(null)) {
            out.add("AddsCounters");
        }
        if (mp.getTriggersWhenSpent()) {
            out.add("TriggersWhenSpent");
        }
        if (mp.isPersistentMana()) {
            out.add("PersistentMana");
        }
        if (mp.isCombatMana()) {
            out.add("CombatMana");
        }
        return V2Know.ENGINE_ID.matcher(String.join("|", out)).replaceAll("");
    }

    /** The place of a colour of mana among the pool's keys; colourless where it is none of them. */
    static int manaKey(byte colour) {
        for (int i = 0; i < forge.card.mana.ManaAtom.MANATYPES.length; i++) {
            if (forge.card.mana.ManaAtom.MANATYPES[i] == colour) {
                return i;
            }
        }
        return MANA_KEYS.length - 1;
    }

    /**
     * Whether an effect makes a face-up card's types, colours or keywords differ from its printed card's (interface
     * version 6, point 4; O-196): an animated land, flying from an aura, a colour an effect sets. The printed card is
     * the card's current state before any change, which is what its name's row of the card table holds. Where it
     * differs, the card is written with `ty`, `col` and `kw` as a face-down card is, and a reader takes them over the
     * row.
     */
    static boolean changed(Card c) {
        forge.game.card.CardState st = c.getCurrentState();
        if (c.getHiddenExtrinsicKeywords().iterator().hasNext()) {
            return true;
        }
        if (!types(c.getType()).equals(types(c.getOriginalType()))) {
            return true;
        }
        if (c.getColor().getColor() != st.getColor().getColor()) {
            return true;
        }
        List<forge.game.keyword.KeywordInterface> printed = new ArrayList<>(st.getIntrinsicKeywords());
        if (st.getStateName() == forge.card.CardStateName.Original) {
            for (forge.card.CardStateName half : new forge.card.CardStateName[] {
                    forge.card.CardStateName.LeftSplit, forge.card.CardStateName.RightSplit}) {
                if (c.hasState(half)) {
                    printed.addAll(c.getState(half).getIntrinsicKeywords());
                }
            }
        }
        return !keywords(c.getKeywords()).equals(keywords(printed));
    }

    /** A type line as sorted words; every creature type is the one word AllCreatureTypes. */
    private static List<String> types(forge.card.CardTypeView t) {
        List<String> ty = new ArrayList<>();
        for (Object o : t.getSupertypes()) {
            ty.add(String.valueOf(o));
        }
        for (Object o : t.getCoreTypes()) {
            ty.add(String.valueOf(o));
        }
        for (String s : t.getSubtypes()) {
            ty.add(s);
        }
        if (t.hasAllCreatureTypes()) {
            ty.add("AllCreatureTypes");
        }
        java.util.Collections.sort(ty);
        return ty;
    }

    private static List<String> colours(forge.card.ColorSet cs) {
        List<String> col = new ArrayList<>();
        for (byte b : forge.card.MagicColor.WUBRG) {
            if (cs.hasAnyColor(b)) {
                col.add(forge.card.MagicColor.toShortString(b));
            }
        }
        return col;
    }

    /**
     * Keywords as a seat reads them: a keyword the engine defines, by its name and its parameter (Ward:2,
     * Protection:Card.Red), never its description, and a player it names only as Player, since the engine's string
     * holds the player's lobby name (Protection:Player.PlayerUID_1:<name>) and the chosen player is in `cho`. An
     * engine-internal keyword (ETBReplacement:...) is no characteristic and is left out.
     */
    static List<String> keywords(Iterable<forge.game.keyword.KeywordInterface> kis) {
        List<String> kw = new ArrayList<>();
        for (forge.game.keyword.KeywordInterface ki : kis) {
            if (ki.getOriginal() == null || ki.getKeyword() == forge.game.keyword.Keyword.UNDEFINED) {
                continue;
            }
            String[] parts = V2Know.ENGINE_ID.matcher(ki.getOriginal()).replaceAll("").split(":", 3);
            kw.add(parts.length < 2 ? parts[0] : parts[0] + ":" + (parts[1].startsWith("Player") ? "Player" : parts[1]));
        }
        java.util.Collections.sort(kw);
        return kw;
    }

    private static void list(StringBuilder sb, String key, List<String> xs) {
        sb.append(",\"").append(key).append("\":[");
        for (int i = 0; i < xs.size(); i++) {
            sb.append(i > 0 ? "," : "").append(Obs.q(xs.get(i)));
        }
        sb.append(']');
    }

    /** What was chosen for a card, read from the view (the table's public
     *  knowledge). A chosen card is a reference, never a bare id. */
    private static void choices(StringBuilder sb, Card c, boolean fd, List<Player> players, V2Know know) {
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
        // the choices that say which card this is are not written of one that lies face down
        if (!fd) {
            String mode = c.getChosenMode();
            if (mode != null && !mode.isEmpty() && !V2Marks.secretMode(c)) {
                ch.append(",\"mode\":[").append(Obs.q(mode)).append(']');     // the engine holds the last one chosen
            }
            if (c.getChosenEvenOdd() != null) {
                ch.append(",\"parity\":").append(Obs.q(c.getChosenEvenOdd().name().toLowerCase(java.util.Locale.ROOT)));
            }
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
