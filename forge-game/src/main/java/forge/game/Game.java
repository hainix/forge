/*
 * Forge: Play Magic: the Gathering.
 * Copyright (C) 2011  Forge Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package forge.game;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.HashBasedTable;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;
import com.google.common.collect.Sets;
import com.google.common.collect.Table;
import com.google.common.eventbus.EventBus;
import forge.GameCommand;
import forge.card.CardRarity;
import forge.card.CardStateName;
import forge.game.ability.AbilityKey;
import forge.game.card.*;
import forge.game.combat.Combat;
import forge.game.event.Event;
import forge.game.event.GameEventDayTimeChanged;
import forge.game.event.GameEventAddLog;
import forge.game.event.GameEventGameOutcome;
import forge.game.phase.Phase;
import forge.game.phase.PhaseHandler;
import forge.game.phase.PhaseType;
import forge.game.phase.Untap;
import forge.game.player.*;
import forge.game.replacement.ReplacementHandler;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityRestriction;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.staticability.StaticAbilityCantChangeDayTime;
import forge.game.trigger.TriggerHandler;
import forge.game.trigger.TriggerType;
import forge.game.undo.UndoManager;
import forge.game.zone.*;
import forge.trackable.Tracker;
import forge.util.*;
import forge.util.collect.FCollection;
import org.apache.commons.lang3.tuple.Pair;
import org.tinylog.Logger;
import org.tinylog.TaggedLogger;

import java.util.*;
import java.util.function.Predicate;

/**
 * Represents the state of a <i>single game</i>, a new instance is created for each game.
 */
public class Game {

    private static final TaggedLogger netLog = Logger.tag("NETWORK");

    private static int maxId = 0;
    private static int nextId() { return ++maxId; }

    private boolean noGUIUser;

    /** The ID. */
    private int id;
    private final GameRules rules;
    private final PlayerCollection allPlayers = new PlayerCollection();
    private final PlayerCollection ingamePlayers = new PlayerCollection();
    private final PlayerCollection lostPlayers = new PlayerCollection();
    private GameEntityViewMap<Player, PlayerView> playerCache = new GameEntityViewMap<Player, PlayerView>();

    private List<Card> activePlanes = null;

    public final Untap untap;
    public final Phase upkeep;
    public final Phase beginOfCombat;
    public final Phase endOfCombat;
    public final Phase endOfTurn;
    public final Phase cleanup;

    // to execute commands for "current" phase each time state based action is checked
    public final List<GameCommand> sbaCheckedCommandList;
    public final MagicStack stack;
    public final CostPaymentStack costPaymentStack = new CostPaymentStack();
    private final PhaseHandler phaseHandler;
    private final StaticEffects staticEffects = new StaticEffects();
    private final TriggerHandler triggerHandler = new TriggerHandler(this);
    private final ReplacementHandler replacementHandler = new ReplacementHandler(this);
    private final EventBus events = new EventBus("game events");
    private final GameLog gameLog = new GameLog();

    private final Zone stackZone = new Zone(ZoneType.Stack, this);
    public int AI_TIMEOUT = 5;
    // Whether heuristic AI players may refine their main phase choices with flat Monte Carlo rollouts.
    // False here on purpose: it is really set by the Match/Preferences (MATCH_AI_FLAT_MONTE_CARLO, default true),
    // and games copied for AI simulation never inherit it, so rollouts cannot recurse into themselves.
    public boolean AI_FLAT_MONTE_CARLO = false;
    // Whether Monte Carlo may use its maximum strength settings (bigger budgets, more lines and samples). Set by the
    // Match when it runs on a desktop; mobile ports keep the conservative profile values. Never inherited by copies.
    public boolean AI_FLAT_MONTE_CARLO_MAX = false;
    // Whether Monte Carlo uses the phone/tablet settings: attack search and a cheap look at the opponent's next turn on
    // top of the conservative profile values. Set by the Match on mobile ports; ignored when MAX is on. Never inherited.
    public boolean AI_FLAT_MONTE_CARLO_LITE = false;

    public boolean EXPERIMENTAL_RESTORE_SNAPSHOT = false;

    // True for the games the AI copies to play out its choices (rollouts): nothing that only matters for the real
    // game (like taking a snapshot to roll an AI cast back) has to be done there.
    private boolean simulationCopy = false;
    public boolean isSimulationCopy() {
        return simulationCopy;
    }
    public void markAsSimulationCopy() {
        simulationCopy = true;
    }
    // While this is false here, its really set by the Match/Preferences

    // If this merges with LKI In the future, it will need to change forms
    private GameSnapshot previousGameState = null;
    private CardCollection lastStateBattlefield = new CardCollection();
    private CardCollection lastStateGraveyard = new CardCollection();

    private CardZoneTable untilHostLeavesPlayTriggerList = new CardZoneTable();

    private Table<CounterType, Player, List<Pair<Card, Integer>>> countersAddedThisTurn = HashBasedTable.create();
    private Multimap<CounterType, Pair<GameEntity, Integer>> countersRemovedThisTurn = ArrayListMultimap.create();

    private List<Card> leftBattlefieldThisTurn = Lists.newArrayList();
    private List<Card> leftGraveyardThisTurn = Lists.newArrayList();
    // moxgate 0056: per-turn copy budgets behind the "this turn" lists below and above (forge.game.TurnHistory, patch 0030).
    // Each list keeps one entry per event so every count is exact; only the copy behind an entry is shared once one card
    // has made TurnHistory.COPIES_PER_KEY of them this turn. Cleared with their lists. 2026-11-26 r1: a loop held 515,440 Card objects.
    private final TurnHistory<Card> leftBattlefieldHistory = new TurnHistory<>();
    private final TurnHistory<Card> leftGraveyardHistory = new TurnHistory<>();
    private final TurnHistory<Card> countersAddedHistory = new TurnHistory<>();
    private final TurnHistory<Card> countersRemovedHistory = new TurnHistory<>();
    private final TurnHistory<Card> damageSourceHistory = new TurnHistory<>();
    private final TurnHistory<Card> damageTargetHistory = new TurnHistory<>();

    private FCollection<CardDamageHistory> globalDamageHistory = new FCollection<>();
    private IdentityHashMap<Pair<Integer, Boolean>, Pair<Card, GameEntity>> damageThisTurnLKI = new IdentityHashMap<>();

    private Map<Player, Card> topLibsCast = Maps.newHashMap();
    private Map<Card, Integer> facedownWhileCasting = Maps.newHashMap();

    private Player initiative;
    private Player monarch;
    private Player monarchBeginTurn;
    // moxgate 0056 treachery: the one per-Game holder of Treachery's state (Undercover facts, departed seats' last role); empty and unread when off
    public final IdentityFacts identityFacts = new IdentityFacts();
    private Player startingPlayer;

    private Direction turnOrder = Direction.getDefaultDirection();

    private Boolean daytime = null;

    private int numPiledGuessedSA;

    private long timestamp = 0;
    public final GameAction action;
    private final Match match;
    private GameStage age = GameStage.BeforeMulligan;
    private GameOutcome outcome;
    private DrawOffer drawOffer;

    private final Game maingame;
    private final GameView view;
    private final Tracker tracker = new Tracker();
    private final UndoManager undoManager = new UndoManager();
    // moxgate 0056 (perf, epoch; class GameEpoch in 0114): the per-Game mutation epoch.
    private final GameEpoch epoch = new GameEpoch(this);

    /**
     * Gets the id.
     *
     * @return the id
     */
    public int getId() {
        return this.id;
    }

    public Player getStartingPlayer() {
        return startingPlayer;
    }
    public void setStartingPlayer(final Player p) {
        startingPlayer = p;
    }

    public DrawOffer getDrawOffer() {
        return drawOffer;
    }
    public void setDrawOffer(final DrawOffer drawOffer) {
        this.drawOffer = drawOffer;
    }

    public Player getMonarch() {
        return monarch;
    }
    public void setMonarch(final Player p) {
        monarch = p;
    }

    public Player getMonarchBeginTurn() {
        return monarchBeginTurn;
    }
    public void setMonarchBeginTurn(Player monarchBeginTurn) {
        this.monarchBeginTurn = monarchBeginTurn;
    }

    public Player getHasInitiative() {
        return initiative;
    }
    public void setHasInitiative(final Player p) {
        initiative = p;
    }

    public CardZoneTable getUntilHostLeavesPlayTriggerList() {
        return untilHostLeavesPlayTriggerList;
    }

    public CardCollectionView getLastStateBattlefield() {
        return lastStateBattlefield;
    }
    public CardCollectionView getLastStateGraveyard() {
        return lastStateGraveyard;
    }

    public UndoManager getUndoManager() {
        return undoManager;
    }

    public void stashGameState() {
        // Take a snapshot of the current state to restore to previous state
        if (EXPERIMENTAL_RESTORE_SNAPSHOT) {
            previousGameState = new GameSnapshot(this);
            previousGameState.makeCopy();
        }
    }

    public boolean restoreGameState() {
        // Restore game state snapshot
        if (previousGameState == null || !EXPERIMENTAL_RESTORE_SNAPSHOT) {
            return false;
        }

        previousGameState.restoreGameState(this);
        return true;
    }

    public void copyLastState() {
        lastStateBattlefield.clear();
        lastStateGraveyard.clear();
        Map<Integer, Card> cachedMap = Maps.newHashMap();
        for (final Player p : getPlayers()) {
            lastStateBattlefield.addAll(p.getZone(ZoneType.Battlefield).getLKICopy(cachedMap));
            lastStateGraveyard.addAll(p.getZone(ZoneType.Graveyard).getLKICopy(cachedMap));
        }
    }

    public CardCollectionView copyLastState(ZoneType type) {
        final CardCollection result = new CardCollection(0);
        final Map<Integer, Card> cachedMap = Maps.newHashMap();
        for (final Player p : getPlayers()) {
            // the LKI copies of different players' cards are distinct: no duplicate check needed
            result.addAllUnique(p.getZone(type).getLKICopy(cachedMap).getCards());
        }
        return result;
    }


    public CardCollectionView copyLastStateBattlefield() {
        return copyLastState(ZoneType.Battlefield);
    }

    public CardCollectionView copyLastStateGraveyard() {
        return copyLastState(ZoneType.Graveyard);
    }

    public void updateLastStateForCard(Card c) {
        if (c == null || c.getZone() == null) {
            return;
        }

        ZoneType zone = c.getZone().getZoneType();
        CardCollection lookup = zone.equals(ZoneType.Battlefield) ? lastStateBattlefield
                : zone.equals(ZoneType.Graveyard) ? lastStateGraveyard
                : null;

        if (lookup != null) {
            lastStateBattlefield.remove(c);
            lastStateGraveyard.remove(c);
            lookup.add(CardCopyService.getLKICopy(c));
        }
    }

    public Player getPlayer(PlayerView playerView) {
        return playerCache.get(playerView);
    }

    public Player getPlayer(int id) {
        for (Player p : allPlayers) {
            if (p.getId() == id) {
                return p;
            }
        }
        return null;
    }

    // methods that deal with saving, retrieving and clearing LKI information about cards on zone change
    private final Table<Integer, Long, Card> changeZoneLKIInfo = HashBasedTable.create();
    /**
     * moxgate 0056: most look-back entries kept. The table is cleared only when the stack empties, and a loop that never
     * lets it empty added one copy per zone change (2026-11-26 r1). Past this, the oldest entry is dropped (a lookup that
     * misses falls back to the card itself, exactly as for a card that never changed zones).
     */
    public static final int CHANGE_ZONE_LKI_INFO_CAP = 5000;
    /** moxgate 0056: {id, timestamp} of every entry of {@link #changeZoneLKIInfo}, oldest first, to find what to drop. */
    private final java.util.ArrayDeque<long[]> changeZoneLKIOrder = new java.util.ArrayDeque<>();
    public final void addChangeZoneLKIInfo(Card lki) {
        if (lki == null) {
            return;
        }
        if (changeZoneLKIInfo.put(lki.getId(), lki.getGameTimestamp(), lki) == null) {
            changeZoneLKIOrder.add(new long[] { lki.getId(), lki.getGameTimestamp() });
            while (changeZoneLKIOrder.size() > CHANGE_ZONE_LKI_INFO_CAP) {
                final long[] oldest = changeZoneLKIOrder.poll();
                changeZoneLKIInfo.remove((int) oldest[0], oldest[1]);
            }
        }
    }
    public final Card getChangeZoneLKIInfo(Card c) {
        if (c == null) {
            return null;
        }
        return Objects.requireNonNullElse(changeZoneLKIInfo.get(c.getId(), c.getGameTimestamp()), c);
    }
    public final void clearChangeZoneLKIInfo() {
        changeZoneLKIInfo.clear();
        changeZoneLKIOrder.clear();
    }

    // moxgate 0056: readers of both lists filter the copies ("creatures that left the battlefield this turn") and count them
    public void addLeftBattlefieldThisTurn(Card lki) {
        leftBattlefieldThisTurn.add(lki == null ? null : leftBattlefieldHistory.keep(TurnHistory.key(lki.getId(), 0), lki));
    }
    public void addLeftGraveyardThisTurn(Card lki) {
        leftGraveyardThisTurn.add(lki == null ? null : leftGraveyardHistory.keep(TurnHistory.key(lki.getId(), 0), lki));
    }

    public List<Card> getLeftBattlefieldThisTurn() {
        return leftBattlefieldThisTurn;
    }
    public List<Card> getLeftGraveyardThisTurn() {
        return leftGraveyardThisTurn;
    }

    public void clearLeftBattlefieldThisTurn() {
        leftBattlefieldThisTurn.clear();
        leftBattlefieldHistory.clear();
    }
    public void clearLeftGraveyardThisTurn() {
        leftGraveyardThisTurn.clear();
        leftGraveyardHistory.clear();
    }

    public Game(Iterable<RegisteredPlayer> players0, GameRules rules0, Match match0) {
        this(players0, rules0, match0, null, -1);
    }

    public Game(Iterable<RegisteredPlayer> players0, GameRules rules0, Match match0, Game maingame0, int startingLife) { /* no more zones to map here */
        rules = rules0;
        match = match0;
        maingame = maingame0;
        this.id = nextId();

        int highestTeam = -1;
        for (RegisteredPlayer psc : players0) {
            // Track highest team number for auto assigning unassigned teams
            int teamNum = psc.getTeamNumber();
            if (teamNum > highestTeam) {
                highestTeam = teamNum;
            }
        }

        // View needs to be done before PlayerController
        view = new GameView(this);

        int plId = 0;
        for (RegisteredPlayer psc : players0) {
            IGameEntitiesFactory factory = (IGameEntitiesFactory)psc.getPlayer();
            // If the Registered Player already has a pre-assigned ID, use that. Otherwise, assign a new one.
            Integer id = psc.getId();
            Player pl = factory.createIngamePlayer(this, id == null ? plId++ : id);
            allPlayers.add(pl);
            ingamePlayers.add(pl);
            playerCache.put(pl);
            if (startingLife != -1) {
                pl.setStartingLife(startingLife);
            } else {
                pl.setStartingLife(psc.getStartingLife());
            }
            pl.setMaxHandSize(psc.getStartingHand());
            pl.setStartingHandSize(psc.getStartingHand());

            if (psc.getManaShards() > 0) {
                pl.setNumManaShards(psc.getManaShards());
            }
            int teamNum = psc.getTeamNumber();
            if (teamNum == -1) {
                // RegisteredPlayer doesn't have an assigned team, set it to 1 higher than the highest found team number
                teamNum = ++highestTeam;
                psc.setTeamNumber(teamNum);
            }

            pl.setTeam(teamNum);
        }

        action = new GameAction(this);
        stack = new MagicStack(this);
        phaseHandler = new PhaseHandler(this);

        untap = new Untap(this);
        upkeep = new Phase(PhaseType.UPKEEP);
        beginOfCombat = new Phase(PhaseType.COMBAT_BEGIN);
        endOfCombat = new Phase(PhaseType.COMBAT_END);
        endOfTurn = new Phase(PhaseType.END_OF_TURN);
        cleanup = new Phase(PhaseType.CLEANUP);

        sbaCheckedCommandList = new ArrayList<>();

        view.updatePlayers(this);

        subscribeToEvents(gameLog.getEventVisitor());
    }

    public GameView getView() {
        return view;
    }

    public Tracker getTracker() {
        return tracker;
    }

    /**
     * Gets the players who are still fighting to win.
     */
    public final PlayerCollection getPlayers() {
        return ingamePlayers;
    }

    public final PlayerCollection getLostPlayers() {
        return lostPlayers;
    }

    /**
     * Gets the players who are still fighting to win, in turn order.
     */
    public final PlayerCollection getPlayersInTurnOrder() {
        if (getTurnOrder().isDefaultDirection()) {
            return ingamePlayers;
        }
        final PlayerCollection players = new PlayerCollection(ingamePlayers);
        Collections.reverse(players);
        return players;
    }

    public final PlayerCollection getPlayersInTurnOrder(Player p) {
        // with at most two players left, either direction gives the same list once rotated to start
        // at p, so the turn order check, which scans every card for a reversal effect, cannot matter
        final boolean directionIrrelevant = ingamePlayers.size() <= 2 && ingamePlayers.contains(p);
        final PlayerCollection players = new PlayerCollection(
                directionIrrelevant ? ingamePlayers : getPlayersInTurnOrder());
        if (!players.contains(p)) {
            p = getNextPlayerAfter(p);
        }
        int i = players.indexOf(p);
        Collections.rotate(players, -i);
        return players;
    }

    /**
     * Gets the players who participated in match (regardless of outcome).
     * <i>Use this in UI and after match calculations</i>
     */
    public final PlayerCollection getRegisteredPlayers() {
        return allPlayers;
    }

    public final Untap getUntap() {
        return untap;
    }
    public final Phase getUpkeep() {
        return upkeep;
    }
    public final Phase getBeginOfCombat() {
        return beginOfCombat;
    }
    public final Phase getEndOfCombat() {
        return endOfCombat;
    }
    public final Phase getEndOfTurn() {
        return endOfTurn;
    }
    public final Phase getCleanup() {
        return cleanup;
    }

    public void addSBACheckedCommand(final GameCommand c) {
        sbaCheckedCommandList.add(c);
    }
    public final void runSBACheckedCommands() {
        for (final GameCommand c : sbaCheckedCommandList) {
            c.run();
        }
        sbaCheckedCommandList.clear();
    }

    public final StaticEffects getStaticEffects() {
        return staticEffects;
    }
    // moxgate 0056 (perf, epoch; class GameEpoch in 0114)
    public final GameEpoch epoch() {
        return epoch;
    }
    public final ReplacementHandler getReplacementHandler() {
        return replacementHandler;
    }
    public final TriggerHandler getTriggerHandler() {
        return triggerHandler;
    }
    public final PhaseHandler getPhaseHandler() {
        return phaseHandler;
    }

    public final void updateTurnForView() {
        view.updateTurn(phaseHandler);
    }
    public final void updatePhaseForView() {
        view.updatePhase(phaseHandler);
    }
    public final void updatePlayerTurnForView() {
        view.updatePlayerTurn(phaseHandler);
    }

    public final MagicStack getStack() {
        return stack;
    }
    public final void updateStackForView() {
        view.updateStack(stack);
    }

    public final Combat getCombat() {
        return getPhaseHandler().getCombat();
    }
    public final void updateCombatForView() {
        view.updateCombat(getCombat());
    }

    public final GameLog getGameLog() {
        return gameLog;
    }

    public final Zone getStackZone() {
        return stackZone;
    }

    public CardCollectionView getCardsPlayerCanActivateInStack() {
        return CardLists.filter(stackZone.getCards(), c -> {
            for (final SpellAbility sa : c.getSpellAbilities()) {
                // AbilitySub is the one SpellAbility constructed without a restriction object
                // (SpellAbility.java:210-212 builds one only when the instance is NOT an
                // AbilitySub), and a sub-ability has no activation zone of its own -- it runs as
                // part of its parent, so it can never be the Stack activation this is looking
                // for. Skipping it is the same answer the dereference was reaching for, minus the
                // NullPointerException that killed the game worker:
                //
                //     session s13: runGame failed: java.lang.NullPointerException: Cannot invoke
                //     "forge.game.spellability.SpellAbilityRestriction.getZone()" because the
                //     return value of "forge.game.spellability.SpellAbility.getRestrictions()"
                //     is null at forge.game.Game.getCardsPlayerCanActivateInStack
                //
                // This runs from MagicStack.add on essentially every cast, so a single
                // sub-ability reachable through a stack card's getSpellAbilities() ends the game.
                final SpellAbilityRestriction restrict = sa.getRestrictions();
                if (restrict == null) {
                    continue;
                }
                final ZoneType restrictZone = restrict.getZone();
                if (ZoneType.Stack == restrictZone) {
                    return true;
                }
            }
            return false;
        });
    }

    /**
     * The Direction in which the turn order of this Game currently proceeds.
     */
    public final Direction getTurnOrder() {
        if (phaseHandler.getPlayerTurn() != null && phaseHandler.getPlayerTurn().isTurnOrderReversed()) {
            return turnOrder.getOtherDirection();
        }
    	return turnOrder;
    }
    public final void reverseTurnOrder() {
    	turnOrder = turnOrder.getOtherDirection();
    }
    public final void resetTurnOrder() {
    	turnOrder = Direction.getDefaultDirection();
    }

    /**
     * Create and return the next timestamp.
     */
    public final long getNextTimestamp() {
        timestamp = getTimestamp() + 1;
        return getTimestamp();
    }
    public final long getTimestamp() {
        return timestamp;
    }

    public void dangerouslySetTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }

    /**
     * Snapshot support: aligns this game's fresh-card-id counters with the
     * source game's, so a copy that preserves original card ids can never
     * collide with ids handed out for cards created after the copy.
     */
    public void dangerouslySyncCardIdCounters(Game from) {
        this.cardIdCounter = from.cardIdCounter;
        this.hiddenCardIdCounter = from.hiddenCardIdCounter;
    }

    public final GameOutcome getOutcome() {
        return outcome;
    }

    public final Game getMaingame() {
        return maingame;
    }

    public synchronized boolean isGameOver() {
        return age == GameStage.GameOver;
    }

    public synchronized void setGameOver(GameEndReason reason) {
        // early exit in case many events causing a game over have fired
        if (isGameOver()) {
            return;
        }

        for (Player p : allPlayers) {
            p.clearController();
        }
        age = GameStage.GameOver;

        for (Player p : getPlayers()) {
            p.onGameOver();
        }

        final GameOutcome result = new GameOutcome(reason, getRegisteredPlayers());
        result.setTurnsPlayed(getPhaseHandler().getTurn());

        outcome = result;
        if (maingame == null) {
            match.addGamePlayed(this);
        }

        view.updateGameOver(this);

        // The log shall listen to events and generate text internally
        if (maingame == null) {
            fireEvent(new GameEventGameOutcome(result, match.getOutcomes()));
        }
    }

    public Zone getZoneOf(final Card card) {
        return card == null ? null : card.getLastKnownZone();
    }

    public CardCollectionView getCardsIn(final ZoneType zone) {
        if (zone == ZoneType.Stack) {
            return getStackZone().getCards();
        }
        return getPlayers().getCardsIn(zone);
    }

    public CardCollectionView getCardsIncludePhasingIn(final ZoneType zone) {
        if (zone == ZoneType.Stack) {
            return getStackZone().getCards();
        }

        final PlayerCollection players = getPlayers();
        final int playerCount = players.size();
        final CardCollection cards = new CardCollection(0);

        for (int pi = 0; pi < playerCount; pi++) {
            // a card is in one zone of one player only: no duplicate check needed
            cards.addAllUnique(players.get(pi).getCardsIn(zone, false));
        }
        return cards;
    }

    // cached: ZoneType.values() clones the array on every call
    private static final ZoneType[] ALL_ZONE_TYPES = ZoneType.values();

    // z is a single zone type, so the cards of the different players (and the stack) are all distinct
    private void addCardsIn(final CardCollection cards, final ZoneType z, final PlayerCollection players, final int playerCount) {
        if (z == ZoneType.Stack) {
            cards.addAllUnique(getStackZone().getCards());
            return;
        }
        for (int i = 0; i < playerCount; i++) {
            cards.addAllUnique(players.get(i).getCardsIn(z));
        }
    }

    public CardCollectionView getCardsIn(final Iterable<ZoneType> zones) {
        if (zones == null) {
            return CardCollection.EMPTY;
        }

        final PlayerCollection players = getPlayers();
        final int playerCount = players.size();

        if (zones instanceof EnumSet<?>) {
            final Set<ZoneType> zoneSet = (Set<ZoneType>) zones;
            // one pass: a separate sizing pass would call getCardsIn(z) twice per player and zone (it can allocate)
            final CardCollection enumCards = new CardCollection(0);
            for (final ZoneType z : ALL_ZONE_TYPES) {
                if (zoneSet.contains(z)) {
                    addCardsIn(enumCards, z, players, playerCount);
                }
            }
            return enumCards;
        }

        final CardCollection cards = new CardCollection(0);

        for (final ZoneType z : zones) {
            if (z == ZoneType.Stack) {
                final Collection<Card> stack = getStackZone().getCards();
                if (!stack.isEmpty()) {
                    cards.ensureCapacity(cards.size() + stack.size());
                    cards.addAll(stack);
                }
                continue;
            }

            for (int pi = 0; pi < playerCount; pi++) {
                final Collection<Card> playerCards = players.get(pi).getCardsIn(z);
                final int s = playerCards.size();
                if (s > 0) {
                    cards.ensureCapacity(cards.size() + s);
                    cards.addAll(playerCards);
                }
            }
        }
        return cards;
    }

    public CardCollectionView getCardsInOwnedBy(final Iterable<ZoneType> zones, Player p) {
        if (p == null || zones == null) {
            return CardCollection.EMPTY;
        }
        final PlayerCollection players = getPlayers();
        final int playerCount = players.size();
        final CardCollection cards = new CardCollection(0);

        for (final ZoneType z : zones) {
            if (z == ZoneType.Stack) {
                final Collection<Card> stack = getStackZone().getCards();
                if (!stack.isEmpty()) {
                    cards.ensureCapacity(cards.size() + stack.size());
                    cards.addAll(stack);
                }
                continue;
            }

            for (int pi = 0; pi < playerCount; pi++) {
                final Collection<Card> pc = players.get(pi).getCardsIn(z, false);
                final int s = pc.size();
                if (s > 0) {
                    cards.ensureCapacity(cards.size() + s);
                    cards.addAll(pc);
                }
            }
        }
        return CardLists.filter(cards, CardPredicates.isOwner(p));
    }

    public boolean isCardExiled(final Card c) {
        return getCardsIn(ZoneType.Exile).contains(c);
    }

    public boolean isCardInPlay(final String cardName) {
        return getCardsIn(ZoneType.Battlefield).anyMatch(CardPredicates.nameEquals(cardName));
    }

    public boolean isCardInCommand(final String cardName) {
        return getCardsIn(ZoneType.Command).anyMatch(CardPredicates.nameEquals(cardName));
    }

    public CardCollectionView getColoredCardsInPlay(final byte color) {
        final PlayerCollection players = getPlayers();
        final int playerCount = players.size();
        final CardCollection cards = new CardCollection(0);

        for (int pi = 0; pi < playerCount; pi++) {
            // a permanent is on one player's battlefield only: no duplicate check needed
            cards.addAllUnique(players.get(pi).getColoredCardsInPlay(color));
        }
        return cards;
    }

    private static class CardStateVisitor implements Visitor<Card> {
        Card found = null;
        Card old = null;

        private CardStateVisitor(final Card card) {
            this.old = card;
        }

        @Override
        public boolean visit(Card object) {
            if (object.equals(old)) {
                found = object;
            }
            return found == null;
        }

        public Card getFound(final Card notFound) {
            return found == null ? notFound : found;
        }
    }

    public Card getCardState(final Card card) {
        return getCardState(card, card);
    }
    public Card getCardState(final Card card, final Card notFound) {
        CardStateVisitor visit = new CardStateVisitor(card);
        this.forEachCardInGame(visit, true);
        return visit.getFound(notFound);
    }

    private static class CardIdVisitor implements Visitor<Card> {
        Card found = null;
        int id;

        private CardIdVisitor(final int id) {
            this.id = id;
        }

        @Override
        public boolean visit(Card object) {
            if (this.id == object.getId()) {
                found = object;
            }
            return found == null;
        }

        public Card getFound() {
            return found;
        }
    }

    public Card findByView(CardView view) {
        if (view == null) {
            return null;
        }
        CardIdVisitor visit = new CardIdVisitor(view.getId());
        if (ZoneType.Stack.equals(view.getZone())) {
            visit.visitAll(getStackZone());
        } else if (view.getController() != null && view.getZone() != null) {
            Player p = getPlayer(view.getController());
            if (p != null) {
                visit.visitAll(p.getZone(view.getZone()));
            }
        }
        // Zone-specific search may miss if the view has stale zone info
        // (e.g. IdRef resolved from a tracker that wasn't updated after a
        // zone change). Fall back to global search.
        if (visit.getFound() == null) {
            forEachCardInGame(visit);
        }
        Card found = visit.getFound();
        if (found == null) {
            netLog.error("findByView: id={} (zone={}, controller={}) not found in any zone — returning null",
                    view.getId(), view.getZone(), view.getController());
        }
        return found;
    }

    public Card findById(int id) {
        CardIdVisitor visit = new CardIdVisitor(id);
        this.forEachCardInGame(visit);
        return visit.getFound();
    }

    public void forEachCardInGame(Visitor<Card> visitor) {
        forEachCardInGame(visitor, false);
    }
    // Allows visiting cards in game without allocating a temporary list.
    public void forEachCardInGame(Visitor<Card> visitor, boolean withSideboard) {
        for (final Player player : getPlayers()) {
            if (!visitor.visitAll(player.getZone(ZoneType.Graveyard).getCards())) {
                return;
            }
            if (!visitor.visitAll(player.getZone(ZoneType.Hand).getCards())) {
                return;
            }
            if (!visitor.visitAll(player.getZone(ZoneType.Library).getCards())) {
                return;
            }
            if (!visitor.visitAll(player.getZone(ZoneType.Battlefield).getCards(false))) {
                return;
            }
            if (!visitor.visitAll(player.getZone(ZoneType.Exile).getCards())) {
                return;
            }
            if (!visitor.visitAll(player.getCardsIn(ZoneType.PART_OF_COMMAND_ZONE))) {
                return;
            }
            if (withSideboard && !visitor.visitAll(player.getZone(ZoneType.Sideboard).getCards())) {
                return;
            }
            if (!visitor.visitAll(player.getInboundTokens())) {
                return;
            }
        }
        visitor.visitAll(getStackZone().getCards());
    }
    public CardCollectionView getCardsInGame() {
        final PlayerCollection players = getPlayers();
        final int playerCount = players.size();
        final CardCollection all = new CardCollection(0);

        // Same zones and order as forEachCardInGame (PerfPatchFollowUpRulesTest compares them). Every card is in
        // exactly one of these places, so the duplicate check (and the hash table it builds) is skipped.
        for (int pi = 0; pi < playerCount; pi++) {
            final Player player = players.get(pi);
            all.addAllUnique(player.getZone(ZoneType.Graveyard).getCards());
            all.addAllUnique(player.getZone(ZoneType.Hand).getCards());
            all.addAllUnique(player.getZone(ZoneType.Library).getCards());
            all.addAllUnique(player.getZone(ZoneType.Battlefield).getCards(false));
            all.addAllUnique(player.getZone(ZoneType.Exile).getCards());
            all.addAllUnique(player.getCardsIn(ZoneType.PART_OF_COMMAND_ZONE));
            all.addAllUnique(player.getInboundTokens());
        }

        all.addAllUnique(getStackZone().getCards());

        return all;
    }

    public final GameAction getAction() {
        return action;
    }

    public final Match getMatch() {
        return match;
    }

    /**
     * moxgate 0056 part 3 (br-20261128-8s9ogj): the first player after {@code leaving} in turn order whose outcome is not
     * set yet. getNextPlayerAfter looks at ingamePlayers, which onPlayerLost trims late, while checkGameOverCondition marks
     * EVERY loser of one state check first; so the seat "after" the leaver can be a loser too and must not inherit the
     * leaver's Effects or run their triggers. Falls back to getNextPlayerAfter when everyone is out.
     */
    public Player getNextPlayerStillInGame(final Player leaving) {
        final int total = allPlayers.size();
        final int shift = getTurnOrder().getShift();
        int i = allPlayers.indexOf(leaving);
        if (i >= 0) {
            Player cand;
            do { // one lap at most: it ends back on the leaver
                i = ((i + shift) % total + total) % total;
                cand = allPlayers.get(i);
                if (cand != leaving && cand.isInGame()) {
                    return cand;
                }
            } while (cand != leaving);
        }
        return getNextPlayerAfter(leaving);
    }

    /**
     * Get the player whose turn it is after a given player's turn, taking turn
     * order into account.
     * @param playerTurn a {@link Player}, or {@code null}.
     * @return A {@link Player}, whose turn comes after the current player, or
     * {@code null} if there are no players in the game.
     */
    public Player getNextPlayerAfter(final Player playerTurn) {
        return getNextPlayerAfter(playerTurn, getTurnOrder());
    }

    /**
     * Get the player whose turn it is after a given player's turn, taking turn
     * order into account.
     * @param playerTurn a {@link Player}, or {@code null}.
     * @param turnOrder a {@link Direction}
     * @return A {@link Player}, whose turn comes after the current player, or
     * {@code null} if there are no players in the game.
     */
    public Player getNextPlayerAfter(final Player playerTurn, final Direction turnOrder) {
        int iPlayer = ingamePlayers.indexOf(playerTurn);

        if (ingamePlayers.isEmpty()) {
            return null;
        }

        final int shift = turnOrder.getShift();
        if (-1 == iPlayer) { // if playerTurn has just lost
        	final int totalNumPlayers = allPlayers.size();
            int iAlive;
            iPlayer = allPlayers.indexOf(playerTurn);
            do {
                iPlayer = (iPlayer + shift) % totalNumPlayers;
                if (iPlayer < 0) {
                	iPlayer += totalNumPlayers;
                }
                iAlive = ingamePlayers.indexOf(allPlayers.get(iPlayer));
            } while (iAlive < 0);
            iPlayer = iAlive;
        } else { // for the case playerTurn hasn't died
        	final int numPlayersInGame = ingamePlayers.size();
        	iPlayer = (iPlayer + shift) % numPlayersInGame;
        	if (iPlayer < 0) {
        		iPlayer += numPlayersInGame;
        	}
        }

        return ingamePlayers.get(iPlayer);
    }

    public int getPosition(Player player, Player startingPlayer) {
        int startPosition = ingamePlayers.indexOf(startingPlayer);
        int myPosition = ingamePlayers.indexOf(player);
        if (startPosition > myPosition) {
            myPosition += ingamePlayers.size();
        }

        return myPosition - startPosition + 1;
    }

    /**
     * moxgate 2HG stage 3 (CR 724.4 / 725.4, 805.9): who takes the crown or the initiative when {@code leaving} holds it and
     * leaves: the active player, or the next player in turn order when the active player is the one leaving. In a
     * shared-turns game several heads are the active player; the first of them still in the game other than the leaver
     * (the primary head first) takes it, and only if none is left does it pass to the next player in turn order. One
     * active player (the player whose turn it is, as before) in every other game.
     */
    private Player heirOfTheTurn(final Player leaving) {
        final Player turn = getPhaseHandler().getPlayerTurn();
        if (getRules().isSharedTeamTurns()) {
            for (final Player head : getPhaseHandler().getActivePlayers()) {
                if (head != leaving && head.isInGame() && !head.hasLost()) {
                    return head;
                }
            }
            return getNextPlayerAfter(leaving);
        }
        return leaving.equals(turn) ? getNextPlayerAfter(leaving) : turn;
    }


    public void onPlayerLost(Player p) {
        // moxgate 0056 (perf, epoch; class GameEpoch in 0114): action boundary
        final GameEpoch epoch_ = epoch;
        epoch_.enter();
        try {
        //set for Avatar
        p.setHasLost(true);
        // moxgate 0056 treachery (702.TR01a, 907.12): as the player loses, their identities turn face up (no unveil trigger) and
        // the game remembers their team, before anything of theirs leaves
        if (rules.isTreachery()) {
            IdentityRules.revealOnLeaving(p);
        }
        // CR 800.4 Losing a Multiplayer game
        CardCollectionView cards = this.getCardsInGame();
        boolean planarControllerLost = false;
        boolean planarOwnerLost = false;
        boolean isMultiplayer = getPlayers().size() > 2;
        CardZoneTable triggerList = new CardZoneTable(getLastStateBattlefield(), getLastStateGraveyard());
        CardCollection ceasingCards = new CardCollection();

        // CR 702.142f & 707.9
        // If a player leaves the game, all face-down cards that player owns must be revealed to all players.
        // At the end of each game, all face-down cards must be revealed to all players.
        if (isMultiplayer) {
            p.revealFaceDownCards();
        } else {
            for (Player pl : getPlayers()) {
                pl.revealFaceDownCards();
            }
        }

        for (Card c : cards) {
            // CR 800.4d if card is controlled by opponent, LTB should trigger
            // moxgate 0056 part 3: not for a Command-zone Effect that survives the loss (it moves to the next player
            // below): its leave trigger is what ends "until X leaves the battlefield" for the loser's cards.
            if (c.getOwner().equals(p) && c.getController().equals(p)
                    && !(c.getEffectSource() != null && !c.isEmblem() && p.getZone(ZoneType.Command).contains(c))) {
                getTriggerHandler().clearActiveTriggers(c, null);
            }
        }

        if (getActivePlanes() != null) {
            for (Card c : getActivePlanes()) {
                if (c.getController().equals(p)) {
                    planarControllerLost = true;
                }
                if (c.getOwner().equals(p)) {
                    planarOwnerLost = true;
                }
            }
        }

        for (Card c : cards) {
            if (isMultiplayer) {
                // unattach all "Enchant Player"
                c.removeAttachedTo(p);
                if (c.getOwner().equals(p)) {
                    // moxgate 0056 treachery (907.11b): an identity its owner no longer controls stays in the game
                    if (rules.isTreachery() && IdentityRules.staysWithController(c, p)) {
                        continue;
                    }
                    // check that it wasn't cleaned up already
                    if (c.getEffectSource() != null && !c.isEmblem() && p.getZone(ZoneType.Command).contains(c)) {
                        c.getZone().remove(c);
                        // move effect to another player so they continue to work
                        getNextPlayerStillInGame(p).getZone(ZoneType.Command).add(c);
                    } else {
                        // moxgate 0056 part 3: the strip of references to this card runs AFTER the leave triggers (below)
                        ceasingCards.add(c);
                        triggerList.put(c.getZone().getZoneType(), null, c);
                        getAction().ceaseToExist(c, false);
                    }
                } else {
                    // return stolen permanents
                    if (c.isInPlay() && (c.getController().equals(p) || c.getZone().getPlayer().equals(p))) {
                        c.removeTempController(p);
                        getAction().controllerChangeZoneCorrection(c);
                    }
                    c.removeTempController(p);
                    // return stolen spells
                    // moxgate patch 0056 part 2: a stack card with no cast SA (a copy, a restored or mid-payment
                    // stack host) has no stolen spell to hand back; looking it up NPE'd the loss processing.
                    if (c.isInZone(ZoneType.Stack) && c.getCastSA() != null) {
                        SpellAbilityStackInstance si = getStack().getInstanceMatchingSpellAbilityID(c.getCastSA());
                        if (si != null) {
                            si.setActivatingPlayer(c.getController());
                        }
                    }
                    if (c.getController().equals(p) && !(c.isPlane() || c.isPhenomenon())) {
                        getAction().exile(c, null, null);
                        triggerList.put(ZoneType.Battlefield, c.getZone().getZoneType(), c);
                    }
                }
            } else {
                c.forceTurnFaceUp();
            }
        }

        triggerList.triggerChangesZoneAll(this, null);

        // moxgate 0056 part 3 (br-20261128-8s9ogj, Oubliette / Out of Time / Lucius the Eternal): drop the references to
        // the cards that left the game only now. A surviving Command-zone Effect (moved to the next player above) keys
        // its leave trigger on Card.IsImprinted / Card.IsRemembered, so stripping before the triggers ran left the
        // trigger nothing to match and the phased-out creature stayed out for good (CR 800.4a).
        for (Card c : ceasingCards) {
            for (Card cc : cards) {
                cc.removeImprintedCard(c);
                cc.removeEncodedCard(c);
                cc.removeRemembered(c);
                cc.removeAttachedTo(c);
                cc.removeAttachedCard(c);
            }
        }

        // CR 901.6 If the current planar controller would leave the game, instead the next player
        // in turn order that wouldn't leave the game becomes the planar controller
        if (planarControllerLost) {
            for (Card c : getActivePlanes()) {
                if (!c.getOwner().equals(p)) {
                    c.setController(getNextPlayerAfter(p), 0);
                    getAction().controllerChangeZoneCorrection(c);
                }
            }
        }
        // CR 901.10 When a player leaves the game, all objects owned by that player except abilities
        // from phenomena leave the game. (See rule 800.4a.) If that includes a face-up plane card
        // or phenomenon card, the planar controller turns the top card of his or her planar deck face up
        if (planarOwnerLost) {
            Player planarController = getPhaseHandler().getPlayerTurn();
            if (planarController.equals(p)) {
                planarController = getNextPlayerAfter(p);
            }
            CardCollection planesLeavingGame =  new CardCollection();
            for (Card c : getActivePlanes()) {
                if (c.getOwner().equals(p)) {
                    planesLeavingGame.add(c);
                    planarController.removeCurrentPlane(c);
                }
            }
            final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
            runParams.put(AbilityKey.Cards, planesLeavingGame);
            getTriggerHandler().runTrigger(TriggerType.PlaneswalkedFrom, runParams, false);
            planarController.planeswalk(null);
        }

        if (p.isMonarch()) {
            // CR 724.4 if the player who lost was the Monarch, someone else will be the monarch
            // TODO need to check rules if it should try the next player if able
            getAction().becomeMonarch(heirOfTheTurn(p), p.getMonarchSet());
        }

        if (p.hasInitiative()) {
            // CR 725.4 If the player who has the initiative leaves the game, the active player takes the initiative
            // If the active player is leaving the game or if there is no active player, the next player in turn order takes the initiative.
            getAction().takeInitiative(heirOfTheTurn(p), p.getInitiativeSet());
        }

        // Remove leftover items from
        getStack().removeInstancesControlledBy(p);

        ingamePlayers.remove(p);
        lostPlayers.add(p);

        // free any mindslaves
        for (Player pl : getPlayers()) {
            pl.removeController(p);
        }

        final Map<AbilityKey, Object> runParams = AbilityKey.mapFromPlayer(p);
        runParams.put(AbilityKey.LastStateBattlefield, triggerList.getLastStateBattlefield());
        getTriggerHandler().runTrigger(TriggerType.LosesGame, runParams, false);

        getTriggerHandler().onPlayerLost(p);
    
        } finally {
            epoch_.exit();
        }
    }

    /**
     * Fire only the events after they became real for gamestate and won't get replaced.<br>
     * The events are sent to UI, log and sound system. Network listeners are under development.
     */
    public void fireEvent(final Event event) {
        events.post(event);
    }
    public void subscribeToEvents(final Object subscriber) {
        events.register(subscriber);
    }

    public GameRules getRules() {
        return rules;
    }

    public List<Card> getActivePlanes() {
        return activePlanes;
    }
    public void setActivePlanes(List<Card> activePlane0) {
        activePlanes = activePlane0;
    }

    public GameStage getAge() {
        return age;
    }
    public void setAge(GameStage value) {
        age = value;
    }

    private int cardIdCounter = 0, hiddenCardIdCounter = 0;
    public int nextCardId() {
        return ++cardIdCounter;
    }
    public int nextHiddenCardId() {
        return ++hiddenCardIdCounter;
    }

    public Multimap<Player, Card> chooseCardsForAnte(final boolean matchRarity, final boolean includeBasicLands) {
        Multimap<Player, Card> anteed = ArrayListMultimap.create();

        if (matchRarity) {
            boolean onePlayerHasTimeShifted = false;

            List<CardRarity> validRarities = new ArrayList<>(Arrays.asList(CardRarity.values()));
            for (final Player player : getPlayers()) {
                final Set<CardRarity> playerRarity = getValidRarities(player.getCardsIn(ZoneType.Library));
                if (!onePlayerHasTimeShifted) {
                    onePlayerHasTimeShifted = playerRarity.contains(CardRarity.Special);
                }
                validRarities.retainAll(playerRarity);
            }

            if (validRarities.size() == 0) { //If no possible rarity matches were found, use the original method to choose antes
                for (Player player : getPlayers()) {
                    chooseRandomCardsForAnte(player, anteed, includeBasicLands);
                }
                return anteed;
            }

            //If possible, don't ante basic lands (unless the option to include them is enabled)
            if (!includeBasicLands) {
                if (validRarities.size() > 1) {
                    validRarities.remove(CardRarity.BasicLand);
                } else if (validRarities.size() == 1 && validRarities.get(0) == CardRarity.BasicLand) {
                    for (Player player : getPlayers()) {
                        chooseRandomCardsForAnte(player, anteed, includeBasicLands);
                    }
                    return anteed;
                }
            }

            if (validRarities.contains(CardRarity.Special)) {
                onePlayerHasTimeShifted = false;
            }

            CardRarity anteRarity = validRarities.get(MyRandom.getRandom().nextInt(validRarities.size()));

            System.out.println("Rarity chosen for ante: " + anteRarity.name());

            for (final Player player : getPlayers()) {
                CardCollection library = new CardCollection(player.getCardsIn(ZoneType.Library));
                CardCollection toRemove = new CardCollection();

                //Remove all cards that aren't of the chosen rarity
                for (Card card : library) {
                    if (onePlayerHasTimeShifted && card.getRarity() == CardRarity.Special) {
                        //Since Time Shifted cards don't have a traditional rarity, they're wildcards
                        continue;
                    } else if (anteRarity == CardRarity.MythicRare || anteRarity == CardRarity.Rare) {
                        //Rare and Mythic Rare cards are considered the same rarity, just as in booster packs
                        //Otherwise it's possible to never lose Mythic Rare cards if you choose opponents carefully
                        //It also lets you win Mythic Rare cards when you don't have any to ante
                        if (card.getRarity() != CardRarity.MythicRare && card.getRarity() != CardRarity.Rare) {
                            toRemove.add(card);
                        }
                    } else {
                        if (card.getRarity() != anteRarity) {
                            toRemove.add(card);
                        }
                    }
                }

                library.removeAll(toRemove);

                if (library.size() > 0) { //Make sure that matches were found. If not, use the original method to choose antes
                    Card ante = library.get(MyRandom.getRandom().nextInt(library.size()));
                    anteed.put(player, ante);
                } else {
                    chooseRandomCardsForAnte(player, anteed, includeBasicLands);
                }
            }
        }
        else {
            for (Player player : getPlayers()) {
                chooseRandomCardsForAnte(player, anteed, includeBasicLands);
            }
        }
        return anteed;
    }

    private void chooseRandomCardsForAnte(final Player player, final Multimap<Player, Card> anteed, final boolean includeBasicLands) {
        final CardCollectionView lib = player.getCardsIn(ZoneType.Library);
        if (includeBasicLands) {
            Card ante = Aggregates.random(lib);
            if (ante != null) {
                anteed.put(player, ante);
            }
            return;
        }
        Predicate<Card> goodForAnte = CardPredicates.BASIC_LANDS.negate();
        Card ante = Aggregates.random(IterableUtil.filter(lib, goodForAnte));
        if (ante == null) {
            fireEvent(new GameEventAddLog(GameLogEntryType.ANTE, "Only basic lands found. Will ante one of them"));
            ante = Aggregates.random(lib);
        }
        anteed.put(player, ante);
    }

    private static Set<CardRarity> getValidRarities(final Iterable<Card> cards) {
        final Set<CardRarity> rarities = new HashSet<>();
        for (final Card card : cards) {
            if (card.getRarity() == CardRarity.Rare || card.getRarity() == CardRarity.MythicRare) {
                //Since both rare and mythic rare are considered the same, adding both rarities
                //massively increases the odds chances of the game picking rare cards to ante.
                //This is a little unfair, so we add just one of the two.
                rarities.add(CardRarity.Rare);
            } else {
                rarities.add(card.getRarity());
            }
        }
        return rarities;
    }

    public void clearCaches() {
        lastStateBattlefield.clear();
        lastStateGraveyard.clear();
        //playerCache.clear();
    }

    // Does the player control any cards that care about the order of cards in the graveyard?
    public boolean isGraveyardOrdered(final Player p) {
        for (Card c : p.getAllCards()) {
            if (c.hasSVar("NeedsOrderedGraveyard")) {
                return true;
            } else if (c.getOriginalState(CardStateName.Original).hasSVar("NeedsOrderedGraveyard")) {
                return true;
            }
        }
        for (Card c : p.getOpponents().getCardsIn(ZoneType.Battlefield)) {
            // Bone Dancer is important when an opponent has it active on the battlefield
            if ("opponent".equalsIgnoreCase(c.getSVar("NeedsOrderedGraveyard"))) {
                return true;
            }
        }
        return false;
    }

    public Player getControlVote() {
        Player result = null;
        long maxValue = 0;
        for (Player p : getPlayers()) {
            Long v = p.getHighestControlVote();
            if (v != null && v > maxValue) {
                maxValue = v;
                result = p;
            }
        }
        return result;
    }

    public void incPiledGuessedSA() {
        numPiledGuessedSA++;
    }
    public int getNumPiledGuessedSA() {
        return numPiledGuessedSA;
    }
    public void resetNumPiledGuessedSA() {
        numPiledGuessedSA = 0;
    }

    public void onCleanupPhase() {
        resetNumPiledGuessedSA();
        clearLeftBattlefieldThisTurn();
        clearLeftGraveyardThisTurn();
        clearCountersThisTurn();
        clearGlobalDamageHistory();
        // some cards need this info updated even after a player lost, so don't skip them
        for (Player player : getRegisteredPlayers()) {
            player.onCleanupPhase();
        }
        for (final Card c : getCardsIncludePhasingIn(ZoneType.Battlefield)) {
            // under shared team turns this was also the turn of the card's controller
            c.onCleanupPhase(getPhaseHandler().isPlayerTurn(c.getController()) ? c.getController() : getPhaseHandler().getPlayerTurn());
        }
        for (final Card card : getCardsInGame()) {
            card.resetActivationsPerTurn();
        }
    }

    public void addCounterAddedThisTurn(Player putter, CounterType cType, Card card, Integer value) {
        if (putter == null || card == null || value <= 0) {
            return;
        }
        List<Pair<Card, Integer>> result = countersAddedThisTurn.get(cType, putter);
        if (result == null) {
            result = Lists.newArrayList();
            countersAddedThisTurn.put(cType, putter, result);
        }
        // moxgate 0056: readers sum the values of the rows whose card matches a filter; the copy is shared past the budget
        result.add(Pair.of(countersAddedHistory.keep(TurnHistory.key(card.getId(), 0), () -> CardCopyService.getLKICopy(card)), value));
    }

    public int getCounterAddedThisTurn(CounterType cType, String validPlayer, String validCard, Card source, Player sourceController, CardTraitBase ctb) {
        int result = 0;
        Set<CounterType> types;
        if (cType == null) {
            types = countersAddedThisTurn.rowKeySet();
        } else if (!countersAddedThisTurn.containsRow(cType)) {
            return result;
        } else {
            types = Sets.newHashSet(cType);
        }
        for (CounterType type : types) {
            for (Map.Entry<Player, List<Pair<Card, Integer>>> e : countersAddedThisTurn.row(type).entrySet()) {
                if (e.getKey().isValid(validPlayer.split(","), sourceController, source, ctb)) {
                    for (Pair<Card, Integer> p : e.getValue()) {
                        if (p.getKey().isValid(validCard.split(","), sourceController, source, ctb)) {
                            result += p.getValue();
                        }
                    }
                }
            }
        }
        return result;
    }
    public int getCounterAddedThisTurn(CounterType cType, Card card) {
        int result = 0;
        Set<CounterType> types;
        if (cType == null) {
            types = countersAddedThisTurn.rowKeySet();
        } else if (!countersAddedThisTurn.containsRow(cType)) {
            return result;
        } else {
            types = Sets.newHashSet(cType);
        }
        for (CounterType type : types) {
            for (List<Pair<Card, Integer>> l : countersAddedThisTurn.row(type).values()) {
                for (Pair<Card, Integer> p : l) {
                    if (p.getKey().equalsWithGameTimestamp(card)) {
                        result += p.getValue();
                    }
                }
            }
        }
        return result;
    }

    /**
     * moxgate patch 0056: the raw (counter type, putter) -> [(LKI card, amount)] rows behind
     * {@link #getCounterAddedThisTurn} (which folds player and card identity away), read-only, for snapshotting.
     */
    public Table<CounterType, Player, List<Pair<Card, Integer>>> getCountersAddedThisTurnRows() {
        return com.google.common.collect.Tables.unmodifiableTable(countersAddedThisTurn);
    }

    public void clearCountersThisTurn() {
        countersAddedThisTurn.clear();
        countersRemovedThisTurn.clear();
        countersAddedHistory.clear();
        countersRemovedHistory.clear();
    }

    public void addCounterRemovedThisTurn(CounterType cType, Card card, Integer value) {
        countersRemovedThisTurn.put(cType, Pair.of(countersRemovedHistory.keep(TurnHistory.key(card.getId(), 0), () -> CardCopyService.getLKICopy(card)), value));
    }
    public void addCounterRemovedThisTurn(CounterType cType, Player player, Integer value) {
        countersRemovedThisTurn.put(cType, Pair.of(player, value));
    }

    public int getCounterRemovedThisTurn(CounterType cType, String valid, Card source, Player sourceController, CardTraitBase ctb) {
        int result = 0;
        for (Pair<GameEntity, Integer> p : countersRemovedThisTurn.get(cType)) {
            if (p.getKey().isValid(valid.split(","), sourceController, source, ctb)) {
                result += p.getValue();
            }
        }
        return result;
    }

    /**
     * Gets the damage instances done this turn.
     * @param isCombat if true only combat damage matters, pass null for both
     * @param anyIsEnough if true returns early once result has an entry
     * @param validSourceCard
     * @param validTargetEntity
     * @param source
     * @param sourceController
     * @param ctb
     * @return List<Integer> for each source
     */
    public List<Integer> getDamageDoneThisTurn(Boolean isCombat, boolean anyIsEnough, String validSourceCard, String validTargetEntity, Card source, Player sourceController, CardTraitBase ctb) {
        final List<Integer> dmgList = Lists.newArrayList();
        for (CardDamageHistory cdh : globalDamageHistory) {
            int dmg = cdh.getDamageDoneThisTurn(isCombat, anyIsEnough, validSourceCard, validTargetEntity, source, sourceController, ctb);
            if (dmg == 0) {
                continue;
            }

            dmgList.add(dmg);

            if (anyIsEnough) {
                break;
            }
        }

        return dmgList;
    }

    public int getSingleMaxDamageDoneThisTurn() {
        return globalDamageHistory.stream().flatMap(cdh -> cdh.getAllDmgInstances().stream()).
                mapToInt(dmg -> dmg.getLeft()).max().orElse(0);
    }

    public void addGlobalDamageHistory(CardDamageHistory cdh, Pair<Integer, Boolean> dmg, Card source, GameEntity target) {
        globalDamageHistory.add(cdh);
        damageThisTurnLKI.put(dmg, Pair.of(source, target));
    }
    public void clearGlobalDamageHistory() {
        globalDamageHistory.clear();
        damageThisTurnLKI.clear();
        damageSourceHistory.clear();
        damageTargetHistory.clear();
    }

    /**
     * moxgate 0056: the look-back copy of a damage source for {@link #addGlobalDamageHistory}: {@code fresh} for the first
     * {@link TurnHistory#COPIES_PER_KEY} events of one source this turn, then that source's newest copy (one damage event
     * per entry stays; the readers filter the source and target of each event).
     */
    public Card damageSourceCopy(Card source, java.util.function.Supplier<Card> fresh) {
        return damageSourceHistory.keep(TurnHistory.key(source.getId(), 0), fresh);
    }
    /** moxgate 0056: {@link #damageSourceCopy} for the damaged entity; a player is its own look-back, only a card is copied. */
    public GameEntity damageTargetCopy(GameEntity target, java.util.function.Supplier<GameEntity> fresh) {
        if (!(target instanceof Card)) {
            return fresh.get();
        }
        return damageTargetHistory.keep(TurnHistory.key(((Card) target).getId(), 0), () -> (Card) fresh.get());
    }

    public Pair<Card, GameEntity> getDamageLKI(Pair<Integer, Boolean> dmg) {
        return damageThisTurnLKI.get(dmg);
    }

    public Card getTopLibForPlayer(Player P) {
        return topLibsCast.get(P);
    }
    public void setTopLibsCast() {
        for (Player p : getPlayers()) {
            topLibsCast.put(p, p.getTopXCardsFromLibrary(1).isEmpty() ? null : p.getTopXCardsFromLibrary(1).get(0));
        }
    }
    public void clearTopLibsCast(SpellAbility sa) {
        // if nothing left to pay
        if (sa.getActivatingPlayer().getPaidForSA() == null) {
            topLibsCast.clear();
            for (Card c : facedownWhileCasting.keySet()) {
                // maybe it was discarded as payment?
                if (c.isInZone(ZoneType.Hand)) {
                    c.forceTurnFaceUp();

                    // If an effect allows or instructs a player to reveal the card as it’s being drawn,
                    // it’s revealed after the spell becomes cast or the ability becomes activated.
                    final Map<AbilityKey, Object> runParams = AbilityKey.mapFromCard(c);
                    runParams.put(AbilityKey.Number, facedownWhileCasting.get(c));
                    runParams.put(AbilityKey.Player, c.getOwner());
                    runParams.put(AbilityKey.CanReveal, true);
                    // need to hold trigger to clear list first
                    getTriggerHandler().runTrigger(TriggerType.Drawn, runParams, true);
                }
            }
            facedownWhileCasting.clear();
        }
    }
    public void addFacedownWhileCasting(Card c, int numDrawn) {
        facedownWhileCasting.put(c, numDrawn);
    }

    public boolean isDay() {
        return this.daytime != null && this.daytime == false;
    }
    public boolean isNight() {
        return this.daytime != null && this.daytime == true;
    }
    public boolean isNeitherDayNorNight() {
        return this.daytime == null;
    }

    public Boolean getDayTime() {
        return this.daytime;
    }
    public void setDayTime(Boolean value) {
        if (StaticAbilityCantChangeDayTime.cantChangeDay(this, value)) {
            return;
        }
        Boolean previous = this.daytime;
        this.daytime = value;

        if (previous != null && value != null && previous != value) {
            Map<AbilityKey, Object> params = AbilityKey.newMap();
            this.getTriggerHandler().runTrigger(TriggerType.DayTimeChanges, params, false);
        }
        if (!isNeitherDayNorNight())
            fireEvent(new GameEventDayTimeChanged(isDay()));
    }

    public boolean isVoid() {
        return getLeftBattlefieldThisTurn().stream().anyMatch(c -> !c.isLand()) ||
                getStack().getSpellsCastThisTurn().stream().anyMatch(SpellAbility::isWarp);
    }

    public int getAITimeout() {
        return AI_TIMEOUT;
    }
    public boolean getAIFlatMonteCarlo() {
        return AI_FLAT_MONTE_CARLO;
    }
    public boolean getAIFlatMonteCarloMax() {
        return AI_FLAT_MONTE_CARLO_MAX;
    }
    public boolean getAIFlatMonteCarloLite() {
        return AI_FLAT_MONTE_CARLO_LITE;
    }
    public boolean isNoGUIUser() {
        return noGUIUser;
    }
    public void setNoGUIUser() {
        noGUIUser = true;
    }
}
