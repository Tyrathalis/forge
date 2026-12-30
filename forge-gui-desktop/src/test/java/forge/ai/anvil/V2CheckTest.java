package forge.ai.anvil;

import java.util.List;

import org.testng.AssertJUnit;
import org.testng.annotations.Test;

import forge.ai.AITest;
import forge.game.Game;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * The listing's two tests (O-072; contracts 2.4.3 and 2.4.4): an option is closed only when its mana is shown to be
 * out of reach or its required targets cannot be chosen, and is left open where the tests cannot tell.
 */
public class V2CheckTest extends AITest {

    private static V2Opt.Built of(final Game game, final Player p, final Card host) {
        V2Opt.Built found = null;
        for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
            if (b.way.base.getHostCard() == host && !b.way.base.isLandAbility()) {
                AssertJUnit.assertNull("one option of " + host, found);
                found = b;
            }
        }
        AssertJUnit.assertNotNull("the engine's play test passes " + host, found);
        return found;
    }

    private Player seat(final Game game) {
        return game.getPlayers().get(1);
    }

    @Test
    public void tooFewLandsCloseACast() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Mountain", 3, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        AssertJUnit.assertEquals("pay:count", of(game, p, giant).shut);
        AssertJUnit.assertTrue("a closed option is not listed", V2Opt.listing(game, p).isEmpty());
    }

    @Test
    public void enoughLandsLeaveItOpen() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Mountain", 4, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, giant);
        AssertJUnit.assertNull(b.shut);
        AssertJUnit.assertNull("the bound was applied", b.pay.open);
        AssertJUnit.assertEquals(4, b.pay.need);
        AssertJUnit.assertEquals(4, b.pay.have);
    }

    @Test
    public void aTappedLandMakesNothing() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        final List<Card> lands = addCards("Mountain", 4, p);
        lands.get(0).tap(true, null, null);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        AssertJUnit.assertEquals("pay:count", of(game, p, giant).shut);
    }

    @Test
    public void theWrongColourClosesACast() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Island", 4, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        AssertJUnit.assertEquals("pay:colour", of(game, p, giant).shut);
    }

    @Test
    public void aSourceThatCostsManaCountsForWhatItNets() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Mountain", 2, p);
        addCard("Izzet Signet", p);
        // two lands and a Signet make three: one land pays for the Signet, which makes two
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        AssertJUnit.assertEquals("pay:count", of(game, p, giant).shut);
        addCards("Mountain", 1, p);
        AssertJUnit.assertNull(of(game, p, giant).shut);
    }

    @Test
    public void aSignetAloneCannotStart() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Izzet Signet", p);
        final Card bolt = addCardToZone("Shock", p, ZoneType.Hand);
        AssertJUnit.assertEquals("pay:count", of(game, p, bolt).shut);
    }

    @Test
    public void aSacrificeOutletCountsEachCreature() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Ashnod's Altar", p);
        addCards("Grizzly Bears", 2, p);
        final Card jugger = addCardToZone("Juggernaut", p, ZoneType.Hand);
        AssertJUnit.assertNull("two creatures make four colourless", of(game, p, jugger).shut);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        AssertJUnit.assertEquals("and no red", "pay:colour", of(game, p, giant).shut);
    }

    @Test
    public void aTriggerOnATapAddsItsManaToEachSourceThatTaps() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Mana Flare", p);
        addCards("Mountain", 1, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        AssertJUnit.assertEquals("one Mountain under Mana Flare makes two", "pay:count", of(game, p, giant).shut);
        addCards("Mountain", 1, p);
        final V2Opt.Built b = of(game, p, giant);
        AssertJUnit.assertNull("and two make four", b.shut);
        AssertJUnit.assertNull(b.pay.open);
        AssertJUnit.assertEquals(4, b.pay.have);
    }

    @Test
    public void aReplacementOfProducedManaLeavesEveryCastOpen() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Contamination", p);
        addCards("Mountain", 1, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, giant);
        AssertJUnit.assertNull("the bound does not read what the mana becomes", b.shut);
        AssertJUnit.assertEquals("board:replace", b.pay.open);
    }

    @Test
    public void convokeIsRead() {
        // interface version 6, point 2: a convoked creature pays one generic part or one of its colour. Four green
        // creatures pay Stoke the Flames' {2} and not its {R}{R}; two Mountains beside them pay the whole.
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Grizzly Bears", 4, p);
        final Card stoke = addCardToZone("Stoke the Flames", p, ZoneType.Hand);
        AssertJUnit.assertEquals("pay:colour", of(game, p, stoke).shut);
        addCards("Mountain", 2, p);
        final V2Opt.Built b = of(game, p, stoke);
        AssertJUnit.assertNull(b.shut);
        AssertJUnit.assertNull("the bound was applied", b.pay.open);
    }

    @Test
    public void aSpellWithNoTargetIsClosedAndWithOneIsOpen() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Forest", 1, p);
        final Card growth = addCardToZone("Giant Growth", p, ZoneType.Hand);
        AssertJUnit.assertEquals("tgt:targets", of(game, p, growth).shut);
        addCard("Grizzly Bears", game.getPlayers().get(0));
        AssertJUnit.assertNull(of(game, p, growth).shut);
    }

    @Test
    public void aKeywordCostsCountIsBoundedByWhatTheManaLeaves() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Mountain", 5, p);
        final Card chalice = addCardToZone("Everflowing Chalice", p, ZoneType.Hand);
        final forge.game.spellability.SpellAbility sa = chalice.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        final forge.game.cost.Cost two = new forge.game.cost.Cost("2", false);
        AssertJUnit.assertEquals("five lands pay a cost of two twice over a cost of nothing", 2,
                V2Opt.most(game, p, sa, two));
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        final forge.game.spellability.SpellAbility cast = giant.getFirstSpellAbility();
        cast.setActivatingPlayer(p);
        AssertJUnit.assertEquals("and no times over a cost of four", 0, V2Opt.most(game, p, cast, two));
        addCard("Contamination", p);
        AssertJUnit.assertEquals("a board the bound does not read gives no maximum", -1,
                V2Opt.most(game, p, cast, two));
    }

    @Test
    public void aLandWithTwoAbilitiesIsTappedOnce() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Volcanic Island", p);
        addCard("Island", p);
        final Card clique = addCardToZone("Vendilion Clique", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, clique);
        AssertJUnit.assertEquals("two lands make two mana, whatever each could make", "pay:count", b.shut);
        AssertJUnit.assertEquals(2, b.pay.have);
        final Card bolt = addCardToZone("Shock", p, ZoneType.Hand);
        AssertJUnit.assertNull("and the dual land's red pays for a red spell", of(game, p, bolt).shut);
    }

    @Test
    public void aCountedAmountIsReadAndAnAmountNotReadLeavesEveryCastOpen() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Gaea's Cradle", p);
        addCards("Grizzly Bears", 3, p);
        final Card giant = addCardToZone("Juggernaut", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, giant);
        AssertJUnit.assertEquals("three creatures make three", "pay:count", b.shut);
        AssertJUnit.assertEquals(3, b.pay.have);
        final Card colossus = addCardToZone("Darksteel Colossus", p, ZoneType.Hand);
        addCard("Bloom Tender", p).setSickness(false);
        AssertJUnit.assertNull("four creatures make four", of(game, p, giant).shut);
        final V2Opt.Built open = of(game, p, colossus);
        AssertJUnit.assertNull("a source whose amount is not its script's leaves the cast open", open.shut);
        AssertJUnit.assertEquals("board:amount", open.pay.open);
    }

    @Test
    public void aFilterLandAloneMakesOnlyItsColourlessMana() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Mystic Gate", p);
        final Card lions = addCardToZone("Savannah Lions", p, ZoneType.Hand);
        AssertJUnit.assertEquals("the filter needs a mana no other card makes", "pay:colour", of(game, p, lions).shut);
        addCard("Forest", p);
        AssertJUnit.assertNull("and with a second land it makes white", of(game, p, lions).shut);
    }

    @Test
    public void aCostThatFallsByWhatTheCastSacrificesIsNotRead() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Mountain", 3, p);
        addCards("Grizzly Bears", 2, p);
        final Card dargo = addCardToZone("Dargo, the Shipwrecker", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, dargo);
        AssertJUnit.assertNull("seven mana less two for each creature sacrificed is three", b.shut);
        AssertJUnit.assertEquals("an amount the engine counts from the spell itself", "x:cost", b.pay.open);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        AssertJUnit.assertEquals("and Dargo's own static leaves another card's cost read", "pay:count",
                of(game, p, giant).shut);
    }

    @Test
    public void floatingManaCounts() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Mountain", 3, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        AssertJUnit.assertEquals("pay:count", of(game, p, giant).shut);
        p.getManaPool().addMana(new forge.game.mana.Mana((byte) forge.card.mana.ManaAtom.RED, giant, null, p));
        AssertJUnit.assertNull(of(game, p, giant).shut);
    }
    /** Plays a listed option through the stock cast path, which moves the card to the stack and pays; true when
     *  the spell stood there paid. The four cases below are an independent review's (12-18): each was closed by a
     *  listing that read the card where it was, and each is cast here. */
    private static boolean cast(final Game game, final Player p, final V2Opt.Built b) {
        b.sa.setActivatingPlayer(p);
        return forge.ai.ComputerUtil.handlePlayingSpellAbility(p, b.sa, null) && !game.getStack().isEmpty();
    }

    @Test
    public void aReductionForSpellsCastFromAGraveyardIsRead() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Gravebreaker Lamia", p);
        final Card swamp = addCards("Swamp", 1, p).get(0);
        final Card souls = addCardToZone("Lingering Souls", p, ZoneType.Graveyard);
        final V2Opt.Built b = of(game, p, souls);
        AssertJUnit.assertNull("the flashback costs {B} beside the Lamia", b.shut);
        AssertJUnit.assertEquals(1, b.pay.need);
        AssertJUnit.assertNull("the card's cast ability is put back", souls.getCastSA());
        AssertJUnit.assertNull(souls.getCastFrom());
        AssertJUnit.assertTrue(cast(game, p, b));
        AssertJUnit.assertTrue(swamp.isTapped());
    }

    @Test
    public void manaThatOnlyAFlashbackSpellMaySpendIsCounted() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        final Card altar = addCard("Altar of the Lost", p);
        altar.setTapped(false);
        final Card souls = addCardToZone("Lingering Souls", p, ZoneType.Graveyard);
        final V2Opt.Built b = of(game, p, souls);
        AssertJUnit.assertNull("the Altar's two mana pay the flashback", b.shut);
        AssertJUnit.assertTrue(cast(game, p, b));
        AssertJUnit.assertTrue(altar.isTapped());
    }

    @Test
    public void aSpellGivenConvokeOnTheStackIsNotRead() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Chief Engineer", p);
        final List<Card> bears = addCards("Grizzly Bears", 3, p);
        final Card juggernaut = addCardToZone("Juggernaut", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, juggernaut);
        AssertJUnit.assertNull("four creatures convoke it", b.shut);
        AssertJUnit.assertEquals("stack:grant", b.pay.open);
        final Card chalice = addCardToZone("Everflowing Chalice", p, ZoneType.Hand);
        final forge.game.spellability.SpellAbility kicked = chalice.getFirstSpellAbility();
        kicked.setActivatingPlayer(p);
        AssertJUnit.assertEquals("and no bound is given for a count of kicks", -1,
                V2Opt.most(game, p, kicked, new forge.game.cost.Cost("2", false)));
        AssertJUnit.assertTrue(cast(game, p, b));
        for (final Card bear : bears) {
            AssertJUnit.assertTrue(bear.isTapped());
        }
    }

    @Test
    public void aCommanderWhoseTaxIsPaidWithLifeIsNotRead() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        final List<Card> lands = new java.util.ArrayList<>(addCards("Plains", 3, p));
        lands.addAll(addCards("Swamp", 2, p));
        final Card liesa = addCardToZone("Liesa, Shroud of Dusk", p, ZoneType.Command);
        p.addCommander(liesa);
        p.incCommanderCast(liesa);
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, p);
        game.getAction().checkStaticAbilities();
        final V2Opt.Built b = of(game, p, liesa);
        AssertJUnit.assertNull("five lands and 2 life cast her a second time", b.shut);
        AssertJUnit.assertEquals("stack:coststatic", b.pay.open);
        final int life = p.getLife();
        AssertJUnit.assertTrue(cast(game, p, b));
        AssertJUnit.assertEquals(life - 2, p.getLife());
    }

    /** The option of a card that casts the named face (an adventure's name, a split half's). */
    private static V2Opt.Built face(final Game game, final Player p, final Card host, final String name) {
        for (final V2Opt.Built b : V2Opt.listingAll(game, p)) {
            if (b.way.base.getHostCard() == host && b.sa.getCardState() != null
                    && name.equals(b.sa.getCardState().getName())) {
                return b;
            }
        }
        throw new AssertionError("no option casts " + name);
    }

    /** A second round of the review, 12-18: the cast puts the card in the face being cast before it reads a cost
     *  or asks a target, and the listing read the whole card. */
    @Test
    public void anAdventureIsNotReadAsTheCreatureItsCardIs() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Goblin Electromancer", p);
        final Card mountain = addCards("Mountain", 1, p).get(0);
        final Card giant = addCardToZone("Bonecrusher Giant", p, ZoneType.Hand);
        addCard("Grizzly Bears", game.getPlayers().get(0));
        final V2Opt.Built stomp = face(game, p, giant, "Stomp");
        AssertJUnit.assertNull("an instant of {1}{R} costs {R} beside the Electromancer", stomp.shut);
        AssertJUnit.assertEquals("face", stomp.pay.open);
        final V2Opt.Built creature = face(game, p, giant, "Bonecrusher Giant");
        AssertJUnit.assertEquals("the creature is read: three mana and one Mountain", "pay:count", creature.shut);
    }

    @Test
    public void aSplitHalfIsNotReadWithTheOtherHalfsColour() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Mountain", 2, p);
        addCard("Gloom", game.getPlayers().get(0));
        addCard("Ornithopter", game.getPlayers().get(0));
        final Card wear = addCardToZone("Wear // Tear", p, ZoneType.Hand);
        final V2Opt.Built b = face(game, p, wear, "Wear");
        AssertJUnit.assertNull("Wear is red alone, and Gloom raises white spells", b.shut);
        AssertJUnit.assertEquals("face", b.pay.open);
    }

    @Test
    public void aSplitHalfsTargetsAreNotCountedWithTheOtherHalfsColour() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Island", 2, p);
        addCard("Paladin en-Vec", game.getPlayers().get(0));
        final Card fire = addCardToZone("Fire // Ice", p, ZoneType.Hand);
        final V2Opt.Built ice = face(game, p, fire, "Ice");
        AssertJUnit.assertNull("Ice is blue, and the Paladin's protection is from red", ice.shut);
    }

    /** A third round of the review, 12-18: the engine chooses a spell's targets before it reads the cost, and a
     *  reduction counted from them was read as nothing. */
    @Test
    public void aReductionCountedFromTheSpellsTargetsIsReadAtItsMost() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Battlefield Thaumaturge", p);
        final Card mountain = addCards("Mountain", 1, p).get(0);
        addCard("Grizzly Bears", game.getPlayers().get(0));
        final Card strike = addCardToZone("Lightning Strike", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, strike);
        AssertJUnit.assertNull("it costs {R} at a creature beside the Thaumaturge", b.shut);
        AssertJUnit.assertNull("read with all it may take off", b.pay.open);
        AssertJUnit.assertFalse(mountain.isTapped());
    }

    @Test
    public void aCommandersReductionForEachTargetIsReadAtItsMost() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Hinata, Dawn-Crowned", p);
        addCards("Mountain", 1, p);
        final Card strike = addCardToZone("Lightning Strike", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, strike);
        AssertJUnit.assertNull("it costs {R} with one target beside Hinata", b.shut);
        AssertJUnit.assertNull("read with all it may take off", b.pay.open);
    }

    @Test
    public void aReductionCountedFromTheBattlefieldIsStillRead() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Island", 2, p);
        final Card frogmite = addCardToZone("Frogmite", p, ZoneType.Hand);
        AssertJUnit.assertEquals("four mana, no artifact and two lands", "pay:count", of(game, p, frogmite).shut);
        addCards("Ornithopter", 2, p);
        AssertJUnit.assertNull("affinity for artifacts takes two off", of(game, p, frogmite).shut);
    }

    /** A fourth round of the review, 12-18: the move to the stack is itself the event a reduction waits for. */
    @Test
    public void aReductionWithAConditionTheCastMeetsIsReadAtItsMost() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Lier, Disciple of the Drowned", p);
        addCards("Mountain", 1, p);
        addCards("Plains", 1, p);
        addCard("Grizzly Bears", game.getPlayers().get(0));
        final Card wilt = addCardToZone("Wilt in the Heat", p, ZoneType.Graveyard);
        game.getAction().checkStaticAbilities();
        final V2Opt.Built b = of(game, p, wilt);
        AssertJUnit.assertNull("it leaves the graveyard as it is cast, and costs {R}{W}", b.shut);
        AssertJUnit.assertNull("read with all it may take off", b.pay.open);
    }

    @Test
    public void aPlainReductionIsStillRead() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Goblin Electromancer", p);
        addCards("Mountain", 1, p);
        final Card strike = addCardToZone("Lightning Strike", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, strike);
        AssertJUnit.assertNull("{1}{R} less {1}", b.shut);
        AssertJUnit.assertNull("and the static is read", b.pay.open);
        AssertJUnit.assertEquals(1, b.pay.need);
    }

    /** A fifth round of the review, 12-18: a reduction that is no static, on the ability itself. */
    @Test
    public void anAbilitysOwnReductionCountedFromItsTargetIsNotRead() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        final Card officer = addCard("Raft Security Officer", p);
        officer.setSickness(false);
        addCards("Plains", 1, p);
        addCard("Grizzly Bears", game.getPlayers().get(0));
        final V2Opt.Built b = of(game, p, officer);
        AssertJUnit.assertNull("{2} less {1} at a creature of power 3 or less", b.shut);
        AssertJUnit.assertEquals("coststatic:param", b.pay.open);
    }

    /** Searing Blaze's second target is a creature "that player controls": before the first is aimed the engine
     *  counts no candidate for it, and the target test must not close the cast on that count (the check read of
     *  12-19 found the closed option played and standing). */
    @Test
    public void aTargetNamedByAnotherNodesTargetLeavesTheCastOpen() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        final Player opp = game.getPlayers().get(0);
        addCards("Mountain", 2, p);
        addCard("Runeclaw Bear", opp);
        final Card blaze = addCardToZone("Searing Blaze", p, ZoneType.Hand);
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, p);
        game.getAction().checkStateEffects(true);
        AssertJUnit.assertNull(of(game, p, blaze).shut);
    }

    /** Interface version 6, point 6: an opponent's Agatha's Soul Cauldron converts its controller's mana, not the
     *  seat's, so the seat's bound still holds (the reviews of version 5 as built, 12-20). */
    @Test
    public void anOpponentsConversionLeavesTheSeatsBound() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Agatha's Soul Cauldron", game.getPlayers().get(0));
        addCards("Mountain", 3, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        AssertJUnit.assertEquals("pay:count", of(game, p, giant).shut);
    }

    @Test
    public void theSeatsOwnConversionOpensItsBound() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCard("Agatha's Soul Cauldron", p);
        addCards("Mountain", 3, p);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        final V2Opt.Built b = of(game, p, giant);
        AssertJUnit.assertNull(b.shut);
        AssertJUnit.assertEquals("board:convert", b.pay.open);
    }

    /** Interface version 6, point 6: Logic Knot's target does not read X, so an empty stack closes it (it was
     *  offered 253 times in 240 games of version 5's served arm). */
    @Test
    public void anXSpellWhoseTargetsDoNotReadXIsCounted() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Island", 4, p);
        final Card knot = addCardToZone("Logic Knot", p, ZoneType.Hand);
        AssertJUnit.assertEquals("tgt:targets", of(game, p, knot).shut);
    }

    /** Blue Sun's Twilight targets a creature of mana value X or less: the count at the least X would close a
     *  cast that a larger X makes legal, so it is left open. */
    @Test
    public void anXSpellWhoseTargetsReadXIsLeftOpen() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        addCards("Island", 6, p);
        addCard("Hill Giant", game.getPlayers().get(0));
        final Card twilight = addCardToZone("Blue Sun's Twilight", p, ZoneType.Hand);
        game.getPhaseHandler().devModeSet(forge.game.phase.PhaseType.MAIN1, p);
        game.getAction().checkStateEffects(true);
        AssertJUnit.assertNull(of(game, p, twilight).shut);
    }

    /** Interface version 6, point 6: a snow part takes snow mana, so a plain Forest alone closes a cast of {S}. */
    @Test
    public void aSnowPartNeedsSnowMana() {
        for (int arm = 0; arm < 2; arm++) {
            final Game game = initAndCreateGame();
            final Player p = seat(game);
            addCard(arm == 0 ? "Forest" : "Snow-Covered Forest", p);
            final Card golem = addCardToZone("Icehide Golem", p, ZoneType.Hand);
            AssertJUnit.assertEquals("arm " + arm, arm == 0 ? "pay:colour" : null, of(game, p, golem).shut);
        }
    }

    /** Interface version 6, point 6: a part of {2/W} takes one white unit or two of any type (rule 107.4e).
     *  Spectral Procession is {2/W}{2/W}{2/W}. */
    @Test
    public void aTwoBridPartTakesOneOfItsColourOrTwoOthers() {
        final String[][] boards = {{"3", "0"}, {"0", "3"}, {"0", "6"}, {"1", "4"}, {"1", "3"}, {"2", "2"}};
        final boolean[] open = {true, false, true, true, false, true};
        for (int i = 0; i < boards.length; i++) {
            final Game game = initAndCreateGame();
            final Player p = seat(game);
            addCards("Plains", Integer.parseInt(boards[i][0]), p);
            addCards("Mountain", Integer.parseInt(boards[i][1]), p);
            final Card procession = addCardToZone("Spectral Procession", p, ZoneType.Hand);
            final String shut = of(game, p, procession).shut;
            AssertJUnit.assertEquals(boards[i][0] + " Plains and " + boards[i][1] + " Mountains: " + shut, open[i],
                    shut == null);
        }
    }

    private static List<String> payOptions(final Game game, final Player p, final Card host, final String cost) {
        final forge.game.spellability.SpellAbility sa = host.getFirstSpellAbility();
        sa.setActivatingPlayer(p);
        return V2Pay.optionsFor(game, p, new forge.game.mana.ManaCostBeingPaid(
                new forge.card.mana.ManaCost(new forge.card.mana.ManaCostParser(cost))), sa);
    }

    /** Interface version 6, point 6: a payment that cannot be finished offers nothing, though mana floats or life
     *  could be paid; the dead end comes before anything more is spent. */
    @Test
    public void aPaymentThatCannotBeFinishedOffersNeitherFloatingManaNorLife() {
        final Game game = initAndCreateGame();
        final Player p = seat(game);
        final Card giant = addCardToZone("Hill Giant", p, ZoneType.Hand);
        p.getManaPool().addMana(new forge.game.mana.Mana((byte) forge.card.MagicColor.RED, giant, null, p));
        AssertJUnit.assertEquals("one floating red pays {R}", 1, payOptions(game, p, giant, "R").size());
        AssertJUnit.assertTrue("one floating red cannot pay {R}{R}", payOptions(game, p, giant, "R R").isEmpty());
        AssertJUnit.assertTrue("life for {R/P} beside an unpayable {U}", payOptions(game, p, giant, "R/P U").isEmpty());
        AssertJUnit.assertFalse("life alone pays {R/P}", payOptions(game, p, giant, "R/P").isEmpty());
    }

    /** Interface version 6, point 6: Cemetery Prowler's reduction works on the battlefield, so in a hand its own
     *  static does not open the bound: two Forests close it and three leave it open with the bound applied. */
    @Test
    public void aReductionThatWorksElsewhereIsNotReadInAHand() {
        for (int forests = 2; forests <= 3; forests++) {
            final Game game = initAndCreateGame();
            final Player p = seat(game);
            addCards("Forest", forests, p);
            final Card prowler = addCardToZone("Cemetery Prowler", p, ZoneType.Hand);
            final V2Opt.Built b = of(game, p, prowler);
            AssertJUnit.assertEquals(forests + " Forests", forests == 2 ? "pay:count" : null, b.shut);
            if (forests == 3) {
                AssertJUnit.assertNull("the bound was applied", b.pay.open);
            }
        }
    }
}
