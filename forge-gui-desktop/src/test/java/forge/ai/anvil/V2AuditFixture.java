package forge.ai.anvil;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;

import org.testng.annotations.AfterMethod;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;

/**
 * What the tests of the audit of the payment bounds share: the audit itself run on one option of a board, on the road a
 * game takes ({@code V2Audit.audit}), and what it counted. Each class prints what it saw under a tag of its own.
 */
abstract class V2AuditFixture extends V2SeatFixture {
    private final String tag;
    /** The seat of the last audit. */
    V2Controller seat;

    V2AuditFixture(final String tag) {
        this.tag = tag;
    }

    void say(final String s) {
        System.out.println("[" + tag + "] " + s);
    }

    @AfterMethod
    public void unplant() {
        V2Judge.PLANT = null;
        V2Audit.CLOSURES = false;
    }

    /** The audit of the first option of `card`. */
    Map<String, Integer> audit(final Game game, final Player p, final Card card) {
        return audit(game, p, card, null, 0, null, false);
    }

    /** The audit of the first option of `card` that `which` takes (null: any), and what it counted; `shut` closes the
     *  option first (null: as listed), and `salt` is the count of options the seat has judged before. */
    Map<String, Integer> audit(final Game game, final Player p, final Card card, final String shut, final long salt,
            final Predicate<V2Opt.Built> which, final boolean quiet) {
        seat = sit(game, p, new Script());
        frame(game);
        final V2Opt.Built b = option(game, p, card, which);
        if (shut != null) {
            b.shut = shut;
        }
        try {
            final Field f = V2Audit.class.getDeclaredField("judgedOptions");
            f.setAccessible(true);
            f.setLong(seat.audit, salt);
        } catch (ReflectiveOperationException e) {
            throw new AssertionError(e);
        }
        seat.audit.audit(game, p, List.of(b));
        final Map<String, Integer> shown = new TreeMap<>();
        for (final Map.Entry<String, Integer> e : counters(game).entrySet()) {
            final String k = e.getKey();
            if (k.startsWith("audit") || k.startsWith("judge") || k.startsWith("cut_") || k.startsWith("planted")
                    || k.startsWith("undo")) {
                shown.put(k, e.getValue());
            }
        }
        if (!quiet) {
            say(card + (V2Judge.PLANT == null ? "" : " planted " + V2Judge.PLANT) + " salt " + salt + ": listed "
                    + b.shut + " pay.open " + (b.pay == null ? "off" : b.pay.open) + "; " + shown);
        }
        return shown;
    }

    /** The sum of the counters whose names begin with `prefix`. */
    static int at(final Map<String, Integer> n, final String prefix) {
        int out = 0;
        for (final Map.Entry<String, Integer> e : n.entrySet()) {
            out += e.getKey().startsWith(prefix) ? e.getValue() : 0;
        }
        return out;
    }
}
