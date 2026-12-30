package forge.ai.anvil;

import java.util.HashMap;
import java.util.List;
import java.util.function.Predicate;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CounterEnumType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * Boards the mana test left open, whatever the option, for one card it did not read (registry O-243). Each is read now:
 * the option is closed where the judge, the seat's own payment with every bound off, cannot pay it, and open where it
 * can.
 */
public class V2ManaReadTest extends V2SeatFixture {

    private void reads(final String what, final Game game, final Card host, final boolean payable) {
        reads(what, game, host, payable, null);
    }

    /** The listing reads the option, and says of it what the judge says. */
    private void reads(final String what, final Game game, final Card host, final boolean payable,
            final Predicate<V2Opt.Built> which) {
        final Player p = seatOf(game);
        settle(game);
        final V2Controller seat = sit(game, p, new Script());
        frame(game);
        final V2Opt.Built b = option(game, p, host, which);
        AssertJUnit.assertEquals(what + ": judged", payable, V2BoundTest.pays(seat, b, new HashMap<>()));
        AssertJUnit.assertNotNull(what, b.pay);
        AssertJUnit.assertNull(what + ": not read, " + b.pay.open, b.pay.open);
        AssertJUnit.assertEquals(what + ": listed " + b.shut, payable, b.shut == null);
    }

    /** Night's Whisper ({1}{B}) in the seat's hand, with so many Swamps. */
    private Card whisper(final Game game, final int swamps) {
        final Player p = seatOf(game);
        if (swamps > 0) {
            addCards("Swamp", swamps, p);
        }
        for (int i = 0; i < 4; i++) {
            addCardToZone("Island", p, ZoneType.Library);
        }
        return addCardToZone("Night's Whisper", p, ZoneType.Hand);
    }

    @Test
    public void aLandOfTwoOppositeConditionsMakesOneMana() {
        for (int swamps = 0; swamps < 2; swamps++) {
            for (final String land : List.of("River of Tears", "Gemstone Caverns")) {
                final Game game = initAndCreateGame();
                final Card c = ready(land, seatOf(game));
                if (land.startsWith("Gem")) {
                    c.setCounters(CounterEnumType.LUCK, 1);
                }
                reads(land + " and Swamps " + swamps, game, whisper(game, swamps), swamps == 1);
            }
        }
    }

    @Test
    public void anOpponentsCostStaticForItsOwnPlaysIsNotTheSeats() {
        for (int swamps = 1; swamps < 3; swamps++) {
            for (final String theirs : List.of("Helitrooper", "Party Thrasher")) {
                final Game game = initAndCreateGame();
                addCard(theirs, oppOf(game));
                reads(theirs + " and Swamps " + swamps, game, whisper(game, swamps), swamps == 2);
            }
        }
    }

    /** The seat's own Helitrooper takes {2} off an equip that targets it and nothing off a spell. */
    @Test
    public void aReductionByTargetCountsForWhatItCanApplyTo() {
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        ready("Helitrooper", p);
        final Card split = ready("Bonesplitter", p);
        reads("a free equip", game, split, true);
        for (int swamps = 1; swamps < 3; swamps++) {
            final Game other = initAndCreateGame();
            ready("Helitrooper", seatOf(other));
            reads("a spell beside it, Swamps " + swamps, other, whisper(other, swamps), swamps == 2);
        }
    }

    /** Ghostfire Slice ({2}{R}) costs {2} less where the opponent has something of two colours, and Wild Ride's harmonize
     *  ({4}{R}) as much less as a creature it taps has power. Each asks for its {R} whatever it saves. */
    @Test
    public void aCardsOwnReductionIsReadAtItsMost() {
        for (final String land : List.of("Island", "Mountain")) {
            Game game = initAndCreateGame();
            Player p = seatOf(game);
            addCards(land, land.equals("Island") ? 3 : 1, p);
            addCard("Glissa Sunslayer", oppOf(game));
            reads("Ghostfire Slice by " + land, game, addCardToZone("Ghostfire Slice", p, ZoneType.Hand), land.equals("Mountain"));
            game = initAndCreateGame();
            p = seatOf(game);
            addCards(land, 1, p);
            ready("Hill Giant", p);
            ready("Craw Wurm", p);
            reads("Wild Ride by " + land, game, addCardToZone("Wild Ride", p, ZoneType.Graveyard), land.equals("Mountain"));
        }
    }

    /** Curse of Silence raises the named card by {2}. It is read without the raise: too little for the card itself is
     *  closed, and what pays is open, whether or not the raise applies. */
    @Test
    public void aRaiseThatIsNotReadIsLeftOut() {
        for (final boolean named : new boolean[] {false, true}) {
            for (int swamps = 1; swamps < 5; swamps++) {
                if (named && (swamps == 2 || swamps == 3)) {
                    continue;       // the raise makes these too few, and the listing leaves them open
                }
                final Game game = initAndCreateGame();
                final Card curse = addCard("Curse of Silence", oppOf(game));
                curse.addNamedCard(named ? "Night's Whisper" : "Shock");
                curse.attachToEntity(seatOf(game), null);
                reads("named " + named + " Swamps " + swamps, game, whisper(game, swamps), swamps >= 2);
            }
        }
    }

    @Test
    public void anExertedLandTurnsNoOtherSourceOn() {
        for (int lands = 0; lands < 2; lands++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            untapped("Arena of Glory", p);
            ready("Temple of the False God", p);
            reads("Arena and Swamps " + lands, game, whisper(game, lands), lands == 1);
        }
        for (int mountains = 0; mountains < 2; mountains++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            untapped("Arena of Glory", p);
            ready("Temple of the False God", p);
            if (mountains > 0) {
                addCards("Mountain", mountains, p);
            }
            // {R} into the Arena makes {R}{R}: Hill Giant ({3}{R}) stays out of reach and Goblin Piker ({1}{R}) does not
            reads("Arena and Mountains " + mountains, game, addCardToZone("Goblin Piker", p, ZoneType.Hand), mountains == 1);
            reads("Arena and Mountains " + mountains, game, addCardToZone("Hill Giant", p, ZoneType.Hand), false);
        }
    }

    @Test
    public void manaForTappingOthersIsBoundedByThoseThatCanBeTapped() {
        for (int elves = 1; elves < 4; elves++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            ready("Birchlore Rangers", p);
            for (int i = 0; i < elves; i++) {
                ready("Elvish Visionary", p);
            }
            reads("Rangers and Elves " + elves, game, whisper(game, 0), elves == 3);
        }
    }

    @Test
    public void aStorageLandMakesNoMoreThanItsCounters() {
        for (int counters = 1; counters < 3; counters++) {
            final Game game = initAndCreateGame();
            final Card reef = ready("Dreadship Reef", seatOf(game));
            reef.setTapped(true);
            reef.setCounters(CounterEnumType.STORAGE, counters);
            reads("counters " + counters, game, whisper(game, 1), counters == 2);
        }
    }

    /** The adventure of Bonecrusher Giant ({1}{R}), alone and beside a static that reads what a spell is. */
    @Test
    public void anotherFaceIsReadWhereNothingAsksWhatItIs() {
        final Predicate<V2Opt.Built> stomp = b -> b.way.base.isAdventure();
        for (int mountains = 1; mountains < 3; mountains++) {
            final Game game = initAndCreateGame();
            final Player p = seatOf(game);
            addCards("Mountain", mountains, p);
            reads("Stomp, Mountains " + mountains, game, addCardToZone("Bonecrusher Giant", p, ZoneType.Hand),
                    mountains == 2, stomp);
        }
        final Game game = initAndCreateGame();
        final Player p = seatOf(game);
        addCards("Mountain", 1, p);
        addCard("Thalia, Guardian of Thraben", oppOf(game));
        final Card giant = addCardToZone("Bonecrusher Giant", p, ZoneType.Hand);
        settle(game);
        sit(game, p, new Script());
        frame(game);
        AssertJUnit.assertEquals("face", option(game, p, giant, stomp).pay.open);
    }
}
