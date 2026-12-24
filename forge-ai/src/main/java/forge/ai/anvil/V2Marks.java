package forge.ai.anvil;

import java.util.Collection;
import java.util.List;
import java.util.TreeMap;
import java.util.TreeSet;

import forge.game.CardTraitBase;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

/**
 * A card's public marks and links (Anvil's docs/design/v2-interface.md, interface version 7, point 10): what the
 * rules make every player keep in mind of a card in a zone all see. Never called for a card in a hand or a library.
 * It reads the game through getters that change nothing.
 */
final class V2Marks {
    private V2Marks() {
    }

    /** `fd`: the card lies face down. A mark that would say which card it is, a door or a level, is not written of
     *  such a one. */
    static void write(StringBuilder sb, Card c, ZoneType z, boolean fd, List<Player> players, V2Know know) {
        links(sb, c, fd, know);
        if (!fd && c.getCurrentRoom() != null && !c.getCurrentRoom().isEmpty()) {
            sb.append(",\"room\":").append(Obs.q(c.getCurrentRoom()));
        }
        if (!fd && z == ZoneType.Battlefield && c.isClassCard() && c.getClassLevel() > 0) {
            sb.append(",\"lvl\":").append(c.getClassLevel());
        }
        if (!fd && c.getProtectingPlayer() != null && players.contains(c.getProtectingPlayer())) {
            sb.append(",\"prot\":").append(players.indexOf(c.getProtectingPlayer()));
        }
        final TreeSet<String> st = new TreeSet<>();
        mark(st, "monstrous", c.isMonstrous());
        mark(st, "renowned", c.isRenowned());
        mark(st, "suspected", c.isSuspected());
        mark(st, "saddled", c.isSaddled());
        mark(st, "solved", c.isSolved());
        mark(st, "harnessed", c.isHarnessed());
        mark(st, "ringbearer", c.isRingBearer());
        mark(st, "foretold", c.isForetold());
        mark(st, "plotted", c.isPlotted());
        mark(st, "detained", c.isDetained());
        for (Player p : players) {
            mark(st, "exerted", c.isExertedBy(p));      // until that player's next untap step has passed it over
        }
        if (!fd && z == ZoneType.Battlefield && c.isRoom()) {
            for (String door : c.getUnlockedRoomNames()) {
                st.add("door:" + door);
            }
        }
        if (!st.isEmpty()) {
            sb.append(",\"st\":[");
            int i = 0;
            for (String s : st) {
                sb.append(i++ > 0 ? "," : "").append(Obs.q(s));
            }
            sb.append(']');
        }
        if (c.isGoaded()) {
            final TreeSet<Integer> seats = new TreeSet<>();
            for (Player p : c.getGoadMap().values()) {
                seats.add(players.indexOf(p));
            }
            seats.remove(-1);
            if (!seats.isEmpty()) {
                sb.append(",\"goad\":").append(seats.toString().replace(" ", ""));
            }
        }
    }

    private static void mark(Collection<String> st, String name, boolean on) {
        if (on) {
            st.add(name);
        }
    }

    // ------------------------------------------------------------------
    // links

    /**
     * The cards a permanent is linked to and still reads, in the order of their ids. The engine notes every card an
     * ability of a permanent exiled, and uses its imprint as a scratch list for looks and reveals, so a link is
     * written only where the linked card is, as the same object, in a zone all see, and where the permanent's own
     * abilities refer to such cards. An encoded, a haunting and a paired card are linked by rule.
     */
    private static void links(StringBuilder sb, Card c, boolean fd, V2Know know) {
        final TreeMap<Integer, Card> out = new TreeMap<>();
        if (c.hasExiledCard() || c.hasImprintedCard()) {
            // a face-down permanent has none of its card's abilities, and a link would say that it had one
            final String text = fd ? "" : script(c);
            final boolean until = text.contains("UntilHostLeavesPlay") || text.contains("UntilLoseControlOfHost");
            for (Card x : c.getExiledCards()) {
                if (until || text.contains("ExiledWith") || text.contains("Remembered") && c.isRemembered(x)) {
                    link(out, c, x, false);
                }
            }
            if (text.contains("Imprinted")) {
                for (Card x : c.getImprintedCards()) {
                    link(out, c, x, true);
                }
            }
        }
        all(out, c, c.getEncodedCards());
        all(out, c, c.getHauntedBy());
        link(out, c, c.getHaunting(), true);
        link(out, c, c.getPairedWith(), true);
        if (out.isEmpty()) {
            return;
        }
        sb.append(",\"link\":[");
        int i = 0;
        for (int id : out.keySet()) {
            sb.append(i++ > 0 ? "," : "");
            know.ref(sb, id, null);
        }
        sb.append(']');
    }

    private static void all(TreeMap<Integer, Card> out, Card c, CardCollectionView xs) {
        for (Card x : xs) {
            link(out, c, x, true);
        }
    }

    private static void link(TreeMap<Integer, Card> out, Card c, Card x0, boolean permanent) {
        if (x0 == null || x0.getId() == c.getId()) {
            return;
        }
        final Game g = c.getGame();
        final Card x = g.getCardState(x0, null);
        if (x == null || !x.equalsWithGameTimestamp(x0)) {
            return;         // it has moved since, and the link ended with the object
        }
        if (x.isInZone(ZoneType.Exile) || permanent && x.isInZone(ZoneType.Battlefield)) {
            out.put(x.getId(), x);
        }
    }

    /** Whether a card's mode was chosen in secret: the engine keeps such a mode where it keeps an open one, and the
     *  script alone says which it is. No card of the pools chooses one so. */
    static boolean secretMode(Card c) {
        for (String s : c.getSVars().values()) {
            if (s.contains("SetChosenMode$") && s.contains("Secretly$")) {
                return true;
            }
        }
        return false;
    }

    /** The scripts of everything a card can do as it stands, for a search in them. */
    private static String script(Card c) {
        final StringBuilder sb = new StringBuilder(1024);
        sb.append(c.getSVars().values());
        for (CardTraitBase t : c.getTriggers()) {
            sb.append(t.getMapParams()).append(t.getSVars().values());
        }
        for (CardTraitBase t : c.getStaticAbilities()) {
            sb.append(t.getMapParams()).append(t.getSVars().values());
        }
        for (CardTraitBase t : c.getReplacementEffects()) {
            sb.append(t.getMapParams()).append(t.getSVars().values());
        }
        for (SpellAbility sa : c.getSpellAbilities()) {
            int links = 0;
            for (SpellAbility s = sa; s != null && links < 32; s = s.getSubAbility(), links++) {
                sb.append(s.getMapParams()).append(s.getSVars().values());
            }
        }
        return sb.toString();
    }
}
