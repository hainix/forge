package forge.game.ability.effects;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import forge.game.Game;
import forge.game.GameAction;
import forge.game.GameStage;
import forge.game.ability.AbilityKey;
import forge.game.ability.SpellAbilityEffect;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardLists;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.TriggerHandler;
import forge.game.trigger.TriggerType;
import forge.game.zone.PlayerZone;
import forge.game.zone.ZoneType;
import forge.util.collect.FCollectionView;

public class RestartGameEffect extends SpellAbilityEffect {
    @Override
    public void resolve(SpellAbility sa) {
        final Player activator = sa.getActivatingPlayer();
        final Game game = activator.getGame();
        FCollectionView<Player> players = game.getPlayers();

        // Don't grab Ante Zones
        List<ZoneType> restartZones = new ArrayList<>(Arrays.asList(ZoneType.Battlefield,
                ZoneType.Library, ZoneType.Graveyard, ZoneType.Hand, ZoneType.Exile));

        ZoneType leaveZone = ZoneType.smartValueOf(sa.getParam("RestrictFromZone"));
        restartZones.remove(leaveZone);
        String leaveRestriction = sa.getParamOrDefault("RestrictFromValid", "Card");

        //Card.resetUniqueNumber();
        // need this code here, otherwise observables fail
        forge.game.trigger.Trigger.resetIDs();
        TriggerHandler trigHandler = game.getTriggerHandler();
        trigHandler.clearDelayedTrigger();
        trigHandler.clearPlayerDefinedDelayedTrigger();
        trigHandler.suppressMode(TriggerType.ChangesZone);
        // Avoid Psychic Surgery trigger in new game
        trigHandler.suppressMode(TriggerType.Shuffled);
        try { // moxgate 0072: both suppressions are released in the finally, so a throw cannot silence zone-change triggers for good

        game.getPhaseHandler().restart();
        game.getUntap().clearCommands();
        game.getBeginOfCombat().clearCommands();
        game.getUpkeep().clearCommands();
        game.getEndOfCombat().clearCommands();
        game.getEndOfTurn().clearCommands();
        game.getCleanup().clearCommands();

        game.getStack().reset();
        game.clearCountersThisTurn();
        game.setMonarch(null);
        game.setHasInitiative(null);
        game.setDayTime(null);
        GameAction action = game.getAction();

        for (Player p: players) {
            p.setStartingLife(p.getStartingLife());
            p.clearCounters();
            p.resetSpellCastThisGame();
            p.onCleanupPhase();
            p.setLandsPlayedMyLastTurn(0);
            p.setSpellsCastLastTurn(0);
            p.setLifeLostLastTurn(0);
            p.resetCommanderStats();
            p.resetCompletedDungeons();
            p.resetRingTemptedYou();
            p.clearRingBearer();
            p.clearTheRing();
            p.setBlessing(false, null);
            p.clearController();

            CardCollection newLibrary = new CardCollection(p.getCardsIn(restartZones, false));
            if (leaveZone != null) {
                List<Card> filteredCards = CardLists.getValidCards(p.getCardsIn(leaveZone), leaveRestriction, p, sa.getHostCard(), sa);
                newLibrary.addAll(filteredCards);
            }

            // Only commanders stay in the command zone. Removing the commander effect stops its replacement offer below
            final PlayerZone command = p.getZone(ZoneType.Command);
            command.setCards(CardLists.filter(command.getCards(), Card::isCommander));

            for (Card c : newLibrary) {
                if (c.getIntensity(false) > 0) {
                    c.setIntensity(0);
                }
                action.moveToLibrary(c, 0, sa);
            }
            p.initVariantsZones(p.getRegisteredPlayer());

            p.shuffle(null);
        }

        // Karn Liberated ruling: commanders start the new game in the command zone. Moving them through the library
        // first splits a merged or melded commander, and catches one that another player controlled
        for (Player p : players) {
            for (Card c : CardLists.filter(p.getCardsIn(ZoneType.Library), Card::isCommander)) {
                final Card moved = action.moveTo(ZoneType.Command, c, sa, AbilityKey.newMap());
                // moxgate 0072: the move makes a NEW card object; point the commander list at it. Otherwise
                // getCommanders() keeps the stale library object (same id), so the commander reads "in the library"
                // and its command-zone cast and commander-damage tracking look at a dead card. The list matches by id,
                // so the old entry goes first.
                if (moved != null && moved != c && moved.getOwner() == p) {
                    for (final Card listed : new java.util.ArrayList<>(p.getCommanders())) {
                        if (listed.getId() == moved.getId() && listed != moved) {
                            p.removeCommander(listed);
                            p.addCommander(moved);
                        }
                    }
                }
            }
            if (!p.getCommanders().isEmpty()) {
                p.createCommanderEffect();
            }
        }

        } finally {
            trigHandler.clearSuppression(TriggerType.Shuffled);
            trigHandler.clearSuppression(TriggerType.ChangesZone);
        }

        game.resetTurnOrder();
        game.setAge(GameStage.RestartedByKarn);
        // For the rare case that you get to resolve it during another players turn
        game.getPhaseHandler().setPlayerTurn(activator);

        // The rest is handled by phaseHandler
    }

    /* (non-Javadoc)
     * @see forge.card.abilityfactory.AbilityFactoryAlterLife.SpellEffect#getStackDescription(java.util.Map, forge.card.spellability.SpellAbility)
     */
    @Override
    public String getStackDescription(SpellAbility sa) {
        String desc = sa.getParam("SpellDescription");

        if (desc == null) {
            desc = "Restart the game.";
        }

        return desc;
    }
}
