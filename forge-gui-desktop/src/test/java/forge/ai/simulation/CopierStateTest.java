package forge.ai.simulation;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

import org.testng.Assert;
import org.testng.annotations.Test;

/**
 * State a GameCopier copy used to drop (ADR-0128, addendum): an effect card's replacement effects
 * and triggers, the turn a card entered its zone, and the link from an exiled card to what exiled it.
 */
public class CopierStateTest extends SimulationTest {

    private static Card named(Player p, ZoneType zone, String name) {
        for (Card c : p.getCardsIn(zone)) {
            if (name.equals(c.getName())) {
                return c;
            }
        }
        return null;
    }

    /** CR 903.9b: a commander that would go to its owner's library may go to the command zone instead. */
    @Test
    public void commanderEffectKeepsItsReplacementEffect() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Card commander = addCard("Grizzly Bears", p);
        p.addCommander(commander);
        game.getAction().checkStateEffects(true);

        Game copy = new GameCopier(game).makeCopy();
        Player cp = copy.getPlayers().get(1);
        Card cc = named(cp, ZoneType.Battlefield, "Grizzly Bears");
        Card effect = named(cp, ZoneType.Command, "Commander Effect");
        Assert.assertNotNull(effect);
        Assert.assertEquals(effect.getReplacementEffects().size(), 1);

        game.getAction().moveToLibrary(commander, 0, null);
        copy.getAction().moveToLibrary(cc, 0, null);
        Assert.assertEquals(game.getCardState(commander).getZone().getZoneType(), ZoneType.Command);
        Assert.assertEquals(copy.getCardState(cc).getZone().getZoneType(), ZoneType.Command);
    }

    @Test
    public void aCardKeepsTheTurnItEnteredItsZone() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Card old = addCard("Grizzly Bears", p);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, p, 5);
        old.setTurnInZone(2);
        Card fresh = addCard("Runeclaw Bear", p);
        fresh.setTurnInZone(5);
        Assert.assertFalse(old.enteredThisTurn());
        Assert.assertTrue(fresh.enteredThisTurn());

        Game copy = new GameCopier(game).makeCopy();
        Player cp = copy.getPlayers().get(1);
        Assert.assertFalse(named(cp, ZoneType.Battlefield, "Grizzly Bears").enteredThisTurn());
        Assert.assertTrue(named(cp, ZoneType.Battlefield, "Runeclaw Bear").enteredThisTurn());
    }

    @Test
    public void anExiledCardKeepsWhatExiledIt() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Card bridge = addCard("Mosswort Bridge", p);
        Card hidden = addCardToZone("Craterhoof Behemoth", p, ZoneType.Exile);
        hidden.setExiledWith(bridge);
        hidden.setExiledBy(p);
        bridge.addExiledCard(hidden);
        game.getAction().checkStateEffects(true);

        Game copy = new GameCopier(game).makeCopy();
        Player cp = copy.getPlayers().get(1);
        Card cBridge = named(cp, ZoneType.Battlefield, "Mosswort Bridge");
        Card cHidden = named(cp, ZoneType.Exile, "Craterhoof Behemoth");
        Assert.assertSame(cHidden.getExiledWith(), cBridge);
        Assert.assertSame(cHidden.getExiledBy(), cp);
        Assert.assertEquals(cBridge.getExiledCards().size(), 1);
        Assert.assertSame(cBridge.getExiledCards().getFirst(), cHidden);
    }

    /** A floating mana names the player whose pool it is in, and a refund returns it there: a copy's mana
     *  must name the copy's player, or a payment rolled back in the copy pays into the original game. */
    @Test
    public void floatingManaInACopyBelongsToTheCopysPlayer() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Card forest = addCard("Forest", p);
        p.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.GREEN, forest, null, p));

        Game copy = new GameCopier(game).makeCopy();
        Player cp = copy.getPlayers().get(1);
        int n = 0;
        for (forge.game.mana.Mana m : cp.getManaPool()) {
            Assert.assertSame(m.getPlayer(), cp);
            n++;
        }
        Assert.assertEquals(n, 1);
        // what a refund does with paying mana: back to the pool of the player the mana names
        for (forge.game.mana.Mana m : com.google.common.collect.Lists.newArrayList(cp.getManaPool())) {
            m.getPlayer().getManaPool().addMana(m);
        }
        Assert.assertEquals(p.getManaPool().totalMana(), 1);
        Assert.assertEquals(cp.getManaPool().totalMana(), 2);
    }

    /** An optional replacement reads its "you" from the effect's ability: on a copied effect card that
     *  must be the copy's player, or the copy asks the original game's controller. */
    @Test
    public void aCopiedEffectCardsAbilitiesActForTheCopysPlayer() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Card commander = addCard("Grizzly Bears", p);
        p.addCommander(commander);
        game.getAction().checkStateEffects(true);
        Card effect = named(p, ZoneType.Command, "Commander Effect");
        effect.getReplacementEffects().iterator().next().ensureAbility().setActivatingPlayer(p);

        Game copy = new GameCopier(game).makeCopy();
        Player cp = copy.getPlayers().get(1);
        Card ce = named(cp, ZoneType.Command, "Commander Effect");
        Assert.assertSame(ce.getReplacementEffects().iterator().next().getOverridingAbility().getActivatingPlayer(), cp);
    }

    /** crewedByThisTurn / saddledByThisTurn must be remapped to the copy's cards, never aliased to the original. */
    @Test
    public void crewedAndSaddledCollectionsAreRemappedToCopy() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Card vehicle = addCard("Grizzly Bears", p);
        Card pilot = addCard("Runeclaw Bear", p);
        forge.game.card.CardCollection crew = new forge.game.card.CardCollection();
        crew.add(pilot);
        vehicle.setCrewedByThisTurn(crew);
        forge.game.card.CardCollection saddlers = new forge.game.card.CardCollection();
        saddlers.add(pilot);
        vehicle.setSaddledByThisTurn(saddlers);

        Game copy = new GameCopier(game).makeCopy();
        Player cp = copy.getPlayers().get(1);
        Card cVehicle = named(cp, ZoneType.Battlefield, "Grizzly Bears");
        Card cPilot = named(cp, ZoneType.Battlefield, "Runeclaw Bear");
        Assert.assertNotNull(cVehicle.getCrewedByThisTurn());
        Assert.assertEquals(cVehicle.getCrewedByThisTurn().size(), 1);
        Assert.assertSame(cVehicle.getCrewedByThisTurn().getFirst(), cPilot);
        Assert.assertNotSame(cVehicle.getCrewedByThisTurn(), vehicle.getCrewedByThisTurn());

        Assert.assertNotNull(cVehicle.getSaddledByThisTurn());
        Assert.assertEquals(cVehicle.getSaddledByThisTurn().size(), 1);
        Assert.assertSame(cVehicle.getSaddledByThisTurn().getFirst(), cPilot);
        Assert.assertNotSame(cVehicle.getSaddledByThisTurn(), vehicle.getSaddledByThisTurn());
    }

    /** A crew or saddle member that changed zones is found by its id; one that is gone is left out and counted. */
    @Test
    public void aCrewMemberThatMovedIsFoundAndOneThatIsGoneIsCounted() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Card vehicle = addCard("Grizzly Bears", p);
        Card pilot = addCard("Runeclaw Bear", p);
        Card gone = new Card(game.nextCardId(), game);
        forge.game.card.CardCollection crew = new forge.game.card.CardCollection();
        crew.add(pilot);
        crew.add(gone);
        vehicle.setCrewedByThisTurn(crew);
        forge.game.card.CardCollection saddlers = new forge.game.card.CardCollection();
        saddlers.add(gone);
        vehicle.setSaddledByThisTurn(saddlers);
        // the zone change makes a new object with the pilot's id; the crew list still holds the old one
        game.getAction().moveToGraveyard(pilot, null);
        Assert.assertNotSame(named(p, ZoneType.Graveyard, "Runeclaw Bear"), pilot);

        GameCopier copier = new GameCopier(game);
        Game copy = copier.makeCopy();
        Player cp = copy.getPlayers().get(1);
        Card cVehicle = named(cp, ZoneType.Battlefield, "Grizzly Bears");
        Assert.assertEquals(cVehicle.getCrewedByThisTurn().size(), 1);
        Assert.assertSame(cVehicle.getCrewedByThisTurn().getFirst(), named(cp, ZoneType.Graveyard, "Runeclaw Bear"));
        Assert.assertEquals(cVehicle.getSaddledByThisTurn().size(), 0);
        Assert.assertEquals(copier.getSkipCount(GameCopier.NoCounterpart.CREW_MEMBER), 1);
        Assert.assertEquals(copier.getSkipCount(GameCopier.NoCounterpart.SADDLE_MEMBER), 1);
        Assert.assertEquals(copier.getSkipCount(GameCopier.NoCounterpart.UNMAPPED_CARD), 0);

        // what find() does not have is counted before it throws
        Assert.assertThrows(RuntimeException.class, () -> copier.find(gone));
        Assert.assertEquals(copier.getSkipCount(GameCopier.NoCounterpart.UNMAPPED_CARD), 1);
        final forge.game.spellability.SpellAbility notCopied = vehicle.getSpellAbilities().get(0);
        Assert.assertThrows(RuntimeException.class, () -> copier.find(notCopied));
        Assert.assertEquals(copier.getSkipCount(GameCopier.NoCounterpart.UNMAPPED_ABILITY), 1);
    }

    /**
     * Nothing done to a copy reaches the game it was copied from: the original's state reads the same after the
     * copy is made, after a spell is cast and paid for in the copy, after that is rolled back, and after the spell
     * is cast again and resolves. This is the property the harness's copy-leak guard checks at run time.
     */
    @Test
    public void playingACopyForwardLeavesTheOriginalUntouched() {
        Game game = initAndCreateGame();
        Player p = game.getPlayers().get(1);
        Player opp = game.getPlayers().get(0);
        addCard("Mountain", p);
        addCard("Mountain", p);
        addCard("Grizzly Bears", p);
        addCard("Runeclaw Bear", opp);
        addCardToZone("Lightning Bolt", p, ZoneType.Hand);
        Card forest = addCard("Forest", p);
        p.getManaPool().addManaNoEvent(new forge.game.mana.Mana(forge.card.MagicColor.GREEN, forest, null, p));
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, p);
        game.getAction().checkStateEffects(true);
        final String original = forge.ai.anvil.Obs.stateJson(game);

        GameCopier copier = new GameCopier(game);
        Game copy = copier.makeCopy();
        Assert.assertEquals(forge.ai.anvil.Obs.stateJson(game), original, "making the copy");
        for (GameCopier.NoCounterpart kind : GameCopier.NoCounterpart.values()) {
            Assert.assertEquals(copier.getSkipCount(kind), 0, kind.name());
        }
        Player cp = copy.getPlayers().get(1);
        Player cOpp = copy.getPlayers().get(0);

        final forge.game.undo.UndoManager.Mark mark = copy.getUndoManager().markForRollback(copy);
        Assert.assertNotNull(mark);
        Assert.assertTrue(cast(named(cp, ZoneType.Hand, "Lightning Bolt"), cp, cOpp));
        Assert.assertEquals(copy.getStack().size(), 1);
        Assert.assertTrue(named(cp, ZoneType.Battlefield, "Mountain").isTapped()
                || cp.getCardsIn(ZoneType.Battlefield).anyMatch(Card::isTapped));
        Assert.assertEquals(forge.ai.anvil.Obs.stateJson(game), original, "a cast and its payment in the copy");

        Assert.assertTrue(copy.getUndoManager().rollbackTo(copy, mark));
        Assert.assertTrue(copy.getStack().isEmpty());
        Assert.assertEquals(forge.ai.anvil.Obs.stateJson(game), original, "the rollback in the copy");

        Assert.assertTrue(cast(named(cp, ZoneType.Hand, "Lightning Bolt"), cp, cOpp));
        playUntilStackClear(copy);
        Assert.assertEquals(cOpp.getLife(), opp.getLife() - 3);
        Assert.assertEquals(forge.ai.anvil.Obs.stateJson(game), original, "the spell resolving in the copy");
        Assert.assertNotNull(named(p, ZoneType.Hand, "Lightning Bolt"));
        Assert.assertEquals(p.getManaPool().totalMana(), 1);
        Assert.assertTrue(game.getStack().isEmpty());
    }

    private static boolean cast(Card spell, Player caster, Player target) {
        final forge.game.spellability.SpellAbility sa = spell.getSpellAbilities().get(0);
        sa.setActivatingPlayer(caster);
        return forge.ai.ComputerUtil.handlePlayingSpellAbility(caster, sa, chosen -> {
            chosen.resetTargets();
            chosen.getTargets().add(target);
        });
    }

    /**
     * A player who has left the game is in the copy's player map (as a player who has left), so the copier asks the
     * original game who is still playing: the departed commander in a survivor's damage table and a card the
     * departed player owns in a survivor's command zone are both left out and counted (Anvil ADR-0131, ADR-0142).
     */
    @Test
    public void testWhatADepartedPlayerLeftIsLeftOutAndCounted() {
        Game game = initAndCreateGame(false, 3);
        Player leaving = game.getPlayers().get(0);
        Player survivor = game.getPlayers().get(1);
        game.getPhaseHandler().devModeSet(PhaseType.MAIN1, survivor);
        Card commander = addCard("Grizzly Bears", leaving);
        leaving.addCommander(commander);
        survivor.addCommanderDamage(commander, 5);
        leaving.setLife(0, null);
        game.getAction().checkStateEffects(true);
        Assert.assertTrue(leaving.hasLost());

        Card leftover = addCardToZone("Grizzly Bears", leaving, ZoneType.Hand);
        leftover.getZone().remove(leftover);
        leftover.setEffectSource(commander); // an effect names its source, which the copy's command-zone pass reads
        survivor.getZone(ZoneType.Command).add(leftover);
        Assert.assertTrue(game.getCardsIn(ZoneType.Command).contains(leftover));

        GameCopier copier = new GameCopier(game);
        Game copy = copier.makeCopy();

        Assert.assertEquals(copy.getPlayers().size(), 2);
        Assert.assertEquals(copier.getSkipCount(GameCopier.NoCounterpart.DEPARTED_COMMANDER), 1);
        Assert.assertEquals(copier.getSkipCount(GameCopier.NoCounterpart.DEPARTED_PLAYERS_CARD), 1);
        for (Card c : copy.getCardsIn(ZoneType.Command)) {
            Assert.assertNotEquals(c.getId(), leftover.getId());
        }
    }
}
