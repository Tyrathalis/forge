package forge.ai.anvil;

import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

import forge.card.CardType;
import forge.card.MagicColor;
import forge.game.Game;
import forge.game.player.Player;
import forge.util.Localizer;

/**
 * What a reader is given of a value the engine tells a seat (notifyOfValue; the event Value's `val`): the numbers,
 * symbols and players its text is, when it is nothing else (Anvil's docs/design/v2-interface.md, interface version 7,
 * point 4). The text itself is for people and holds players' names. It is read as the engine writes it, in the
 * language the engine writes it in, and a text that is none of the forms below gives nothing.
 */
final class V2Value {
    private static final Pattern NUMBER = Pattern.compile("-?\\d{1,9}");
    private static final Pattern SYMBOLS = Pattern.compile("(\\{[A-Za-z0-9/]+\\})+");

    private V2Value() {
    }

    /** `val` as a JSON list, or null. */
    static String of(Game g, String text) {
        final List<String> refs = text == null ? null : refs(g, text.trim(), true);
        return refs == null ? null : "[" + String.join(",", refs) + "]";
    }

    private static List<String> refs(Game g, String v, boolean whole) {
        if (NUMBER.matcher(v).matches()) {
            return List.of("{\"num\":" + Integer.parseInt(v) + "}");
        }
        final List<String> out = new ArrayList<>();
        if (SYMBOLS.matcher(v).matches()) {
            for (String sy : v.substring(1, v.length() - 1).split("\\}\\{")) {
                out.add(symbol(sy));
            }
            return out;
        }
        final Player named = player(g, v);
        if (named != null) {
            return List.of(ref(g, named));
        }
        if (whole) {
            // "{0} picked {1}": what a player chose, a player among other things
            for (Player p : g.getRegisteredPlayers()) {
                final String form = Localizer.getInstance().getMessage("lblPlayerPickedChosen", p, "\u0001");
                final int at = form.indexOf('\u0001');
                if (at >= 0 && v.length() > form.length() - 1 && v.startsWith(form.substring(0, at))
                        && v.endsWith(form.substring(at + 1))) {
                    return refs(g, v.substring(at, v.length() - (form.length() - at - 1)), false);
                }
            }
        }
        if (CardType.isABasicLandType(v) || CardType.isALandType(v) || CardType.isACreatureType(v)) {
            return List.of(symbol(v));
        }
        // colours, one or several as the engine joins them ("red", "white and blue", "red, green and blue")
        String rest = v;
        while (!rest.isEmpty()) {
            MagicColor.Color found = null;
            for (MagicColor.Color c : MagicColor.Color.values()) {
                final String name = c.getTranslatedName();
                if (rest.regionMatches(true, 0, name, 0, name.length()) && (rest.length() == name.length()
                        || !Character.isLetter(rest.charAt(name.length())))) {
                    found = c;
                    rest = rest.substring(name.length());
                    break;
                }
            }
            if (found == null) {
                return null;
            }
            out.add(symbol(found.getShortName()));
            if (!rest.isEmpty()) {
                final String next = JOIN.matcher(rest).replaceFirst("");
                if (next.isEmpty() || next.length() == rest.length()) {
                    return null;
                }
                rest = next;
            }
        }
        return out.isEmpty() ? null : out;
    }

    /** What stands between two members of a list the engine joins (Lang.joinHomogenous). */
    private static final Pattern JOIN = Pattern.compile("^(,? and |, ?)");

    /** The one player of this name; null where there is none or more than one. */
    private static Player player(Game g, String name) {
        Player found = null;
        for (Player p : g.getRegisteredPlayers()) {
            if (name.equals(p.toString())) {
                if (found != null) {
                    return null;
                }
                found = p;
            }
        }
        return found;
    }

    private static String ref(Game g, Player p) {
        return "{\"pi\":" + g.getRegisteredPlayers().indexOf(p) + "}";
    }

    private static String symbol(String sy) {
        return "{\"sy\":" + Obs.q(sy) + "}";
    }
}
