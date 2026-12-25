package forge.ai.anvil;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.TreeSet;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostParser;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * The cards tapped for a keyword, and what a payment can turn on: the boards of the breaker of 12-22 (registry
 * O-201). Every play of an option is walked with the seat's own bounds applied, and one of them stands.
 */
public class V2SetOrderTest extends V2SeatFixture {

    private static V2Opt.Built option(final Game game, final Player p, final Card host) {
        for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
            if (b.way.base.getHostCard() == host && !b.way.base.isLandAbility()) {
                return b;
            }
        }
        return null;
    }

    /** Listed open, and some play of the seat's own stands. */
    private void pays(final String what, final Game game, final Player p, final Card card) {
        game.getAction().checkStaticAbilities();
        game.getTriggerHandler().resetActiveTriggers();
        final V2Controller seat = sit(game, p, new Script());
        frame(game);
        final V2Opt.Built b = option(game, p, card);
        AssertJUnit.assertNotNull(what + ": no option", b);
        final V2Judge.Walk walk = new V2Judge.Walk();
        boolean stood = false;
        boolean more = b.shut == null;
        for (int n = 0; more && !stood && n < 400; n++) {
            V2Judge.collect(false);
            stood = seat.audit.judge(b, walk, false).equals("stood");
            more = walk.next();
        }
        final Map<String, Integer> n = counters(game);
        closeFrame();
        AssertJUnit.assertTrue(what + ": listed " + b.shut + ", and no play of the seat stands: " + n, stood);
    }

    /** Jinnie Fay costs {R/G}{G}{G/W}: the Bears take {G} and one hybrid, the third card the other, in any order the
     *  cards came into play. */
    @Test
    public void aSetPaysTwoHybridsWhateverTheOrderOfItsCards() {
        final String g = "Grizzly Bears";
        for (final String third : new String[] {"Raging Goblin", "Savannah Lions"}) {
            for (final String[] ms : new String[][] {{g, g, third}, {g, third, g}, {third, g, g}}) {
                final Game game = initAndCreateGame();
                final Player p = seatOf(game);
                ready("Fallaji Wayfarer", p).setTapped(true);
                for (final String m : ms) {
                    ready(m, p);
                }
                pays("Jinnie Fay by " + Arrays.toString(ms), game, p,
                        addCardToZone("Jinnie Fay, Jetmir's Second", p, ZoneType.Hand));
            }
        }
    }

    /** A card of two colours the cost does not hold pays a generic part: Meddling Mage for Stoke the Flames. */
    @Test
    public void aCardOfTwoOtherColoursPaysAGenericPart() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 2, p);
        ready("Meddling Mage", p);
        ready("Azorius Guildmage", p);
        addCard("Grizzly Bears", oppOf(game));
        pays("Stoke the Flames by two white and blue cards", game, p,
                addCardToZone("Stoke the Flames", p, ZoneType.Hand));
    }

    /** At 1 life Pristine Talisman's life pays for Myr Convert's mana. */
    @Test
    public void aSourceThatGainsLifePaysForOneThatCostsLife() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Pristine Talisman", p);
        ready("Myr Convert", p);
        p.setLife(1, null);
        pays("Mind Stone at 1 life", game, p, addCardToZone("Mind Stone", p, ZoneType.Hand));
    }

    /** Pili-Pala is tapped for improvise and then untapped for the blue mana. */
    @Test
    public void aCardTappedForAKeywordIsUntappedForMana() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCard("Island", p);
        addCards("Wastes", 4, p);
        ready("Pili-Pala", p);
        pays("Reverse Engineer with Pili-Pala", game, p, addCardToZone("Reverse Engineer", p, ZoneType.Hand));
    }

    /** Where {@code orderMatters} says no, trying every order finds nothing the set's own order does not: the parts
     *  left are the same. Read on random costs and sets of cards. */
    @Test
    public void whereOrderDoesNotMatterEveryOrderIsOne() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        final Card[] cards = {ready("Savannah Lions", p), ready("Fugitive Wizard", p), ready("Raging Goblin", p),
            ready("Grizzly Bears", p), ready("Ornithopter", p), ready("Meddling Mage", p), ready("Watchwolf", p),
            ready("Savannah Lions", p), ready("Raging Goblin", p), ready("Grizzly Bears", p)};
        final String[] parts = {"W", "U", "R", "G", "WU", "RG", "GW", "2W", "2R", "WP", "1", "2"};
        final Random r = new Random(20261222L);
        int no = 0;
        int differ = 0;
        for (int n = 0; n < 20000; n++) {
            final StringBuilder s = new StringBuilder();
            int generic = 0;
            for (int k = 1 + r.nextInt(4); k > 0; k--) {
                final String part = parts[r.nextInt(parts.length)];
                if (part.length() == 1 && Character.isDigit(part.charAt(0))) {
                    generic += part.charAt(0) - '0';
                } else {
                    s.append(' ').append(part);
                }
            }
            final ManaCostBeingPaid cost = new ManaCostBeingPaid(
                    new ManaCost(new ManaCostParser((generic > 0 ? generic + "" : "") + s)));
            final List<Card> set = new ArrayList<>(Arrays.asList(cards));
            Collections.shuffle(set, r);
            final List<Card> some = new ArrayList<>(set.subList(0, 1 + r.nextInt(4)));
            final Set<String> own = new TreeSet<>();
            final Set<String> any = new TreeSet<>();
            V2Sets.payingOrder(some, cost, false, left -> own.add(left.toString(false, null)) && false, false);
            V2Sets.payingOrder(some, cost, false, left -> any.add(left.toString(false, null)) && false, true);
            if (V2Sets.orderMatters(some, cost)) {
                differ += own.equals(any) ? 0 : 1;
            } else {
                no++;
                AssertJUnit.assertEquals("cost " + cost + " by " + some, any, own);
            }
        }
        System.out.println("order: " + no + " costs where it does not matter; " + differ + " others where it did");
        AssertJUnit.assertTrue("the read is empty: " + no + ", " + differ, no > 1000 && differ > 100);
    }
}
