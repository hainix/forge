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
package forge.game.phase;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;

import forge.game.*;
import forge.game.ability.AbilityKey;
import forge.game.ability.effects.AddTurnEffect;
import forge.game.ability.effects.SkipPhaseEffect;
import forge.game.card.*;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.CostEnlist;
import forge.game.cost.CostExert;
import forge.game.event.*;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.replacement.ReplacementResult;
import forge.game.replacement.ReplacementType;

import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbilityNoCleanupDamage;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerType;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.util.IHasForgeLog;
import forge.util.Localizer;
import forge.util.collect.FCollection;
import forge.util.TextUtil;

import org.apache.commons.lang3.time.StopWatch;

import java.util.*;


/**
 * <p>
 * Phase class.
 * </p>
 *
 * @author Forge
 * @version $Id: PhaseHandler.java 13001 2012-01-08 12:25:25Z Sloth $
 */
public class PhaseHandler implements IHasForgeLog {

    // used for debugging phase timing
    private final StopWatch sw = new StopWatch();

    // Start turn at 0, since we start even before first untap
    private PhaseType phase = null;
    private int turn = 0;

    private final Stack<ExtraTurn> extraTurns = new Stack<>();
    private final Map<PhaseType, Stack<ExtraPhase>> extraPhases = Maps.newEnumMap(PhaseType.class);

    private int nUpkeepsThisTurn = 0;
    private int nUpkeepsThisGame = 0;
    private int nCombatsThisTurn = 0;
    private int nMainsThisTurn = 0;
    private int nEndOfTurnsThisTurn = 0;
    private int planarDiceSpecialActionThisTurn = 0;

    private Player playerTurn = null;
    private Player playerPreviousTurn = null;

    // priority player

    private Player pPlayerPriority = null;
    private Player pFirstPriority = null;
    private Combat combat = null;
    private boolean skipDamageSteps = false;
    private boolean bRepeatCleanup = false;

    /** The need to next phase. */
    private boolean givePriorityToPlayer = false;

    private final Game game;


    public PhaseHandler(final Game game0) {
        game = game0;
    }

    public final PhaseType getPhase() {
        return phase;
    }
    private void setPhase(final PhaseType phase0) {
        if (phase == phase0) { return; }
        phase = phase0;
        game.updatePhaseForView();
    }

    public final int getTurn() {
        return turn;
    }

    public final boolean isPlayerTurn(final Player player) {
        // upstream: playerTurn.sharesTeamWith(player). moxgate 0046 residual: a head who has left the game is NOT on turn (nothing acts for a departed head)
        return player.equals(playerTurn) || (playerTurn != null && player.isInGame() && playerTurn.sharesTeamWith(player));
    }

    public final Player getPlayerTurn() {
        return playerTurn;
    }

    /**
     * moxgate 2HG stage 2 (CR 805.4): the heads whose turn it is. One player in every game except a shared-turns game
     * ({@code GameRules.sharedTeamTurns}, Two-Headed Giant), where it is {@link #getPlayerTurn the primary head} followed
     * by the in-game members of its team in seat order. The single {@code playerTurn} stays the one source of truth;
     * this set is derived from it and the teams, so nothing about it needs saving.
     */
    public final List<Player> getActivePlayers() {
        return headsOf(playerTurn);
    }

    /**
     * moxgate 2HG stage 3: the active heads that are still in the game, the ones a per-head turn action (untap, draw, cleanup,
     * the Phase triggers, "first matching head") acts for. {@link #getActivePlayers} keeps a primary head who has left, because
     * {@code playerTurn} stays the identity of the turn; nothing acts for a departed player. Never empty: if every head has
     * left (the game is ending) it is the plain active set.
     */
    public final List<Player> actingPlayers() {
        final List<Player> all = getActivePlayers();
        if (all.size() < 2 && (all.isEmpty() || all.get(0).isInGame())) {
            return all;
        }
        final List<Player> in = new ArrayList<>(all.size());
        for (final Player p : all) {
            if (p.isInGame()) {
                in.add(p);
            }
        }
        return in.isEmpty() ? all : in;
    }

    /**
     * moxgate 2HG stage 2 (CR 805.9): "the active player" when a card's controller {@code chooser} is asked. With several
     * active players the controller chooses which one the ability refers to; the heuristic is the chooser itself when it is
     * on turn, else the primary head. Always {@link #getPlayerTurn} outside a shared-turns game.
     */
    public final Player activePlayerFor(final Player chooser) {
        return chooser != null && isPlayerTurn(chooser) ? chooser : playerTurn;
    }

    /** moxgate 2HG stage 3: the active player chosen for an ability while its effect is applied, remembered so the prompt comes once per application. */
    private final Map<SpellAbility, Player> activePlayerChoices = new java.util.WeakHashMap<>();

    /** moxgate 2HG stage 3: the root abilities whose effects are being applied right now (nested when one effect resolves another). */
    private final List<SpellAbility> applyingRoots = new ArrayList<>();

    /**
     * moxgate 2HG stage 3: {@code AbilityUtils.resolveApiAbility} brackets the application of an ability's effect with this and
     * {@link #endApplyingEffect}. It is the ONLY time {@link #chooseActivePlayer} may prompt: a stack description, a state check
     * or an AI probe that merely mentions "the active player" never does.
     */
    public final void beginApplyingEffect(final SpellAbility sa) {
        // moxgate 0046 (release review 2026-11-04): this runs on every ability resolution of every game; only 805.9 reads it
        if (!game.getRules().isSharedTeamTurns()) {
            return;
        }
        applyingRoots.add(sa.getRootAbility());
    }

    /** The end of one {@link #beginApplyingEffect}; when no application of that root ability is left its picked active player is forgotten. */
    public final void endApplyingEffect(final SpellAbility sa) {
        if (!game.getRules().isSharedTeamTurns()) { // moxgate 0046: see beginApplyingEffect
            return;
        }
        final SpellAbility root = sa.getRootAbility();
        for (int i = applyingRoots.size() - 1; i >= 0; i--) {
            if (applyingRoots.get(i) == root) {
                applyingRoots.remove(i);
                break;
            }
        }
        for (final SpellAbility r : applyingRoots) {
            if (r == root) {
                return;
            }
        }
        synchronized (activePlayerChoices) {
            activePlayerChoices.remove(root);
        }
    }

    private boolean isApplyingEffectOf(final SpellAbility root) {
        for (final SpellAbility r : applyingRoots) {
            if (r == root) {
                return true;
            }
        }
        return false;
    }

    /**
     * moxgate 2HG stage 3 (CR 805.9): "the active player" an effect names. With several active players the ability's
     * CONTROLLER chooses which one the ability refers to, at the time its effect is applied. A human controller is asked once
     * per resolving ability (offered the active heads, answers cached for that ability); an AI controller, a state check, a
     * probe outside a resolution and every game with one active player get {@link #activePlayerFor}.
     */
    public final Player chooseActivePlayer(final Player chooser, final SpellAbility sa) {
        final Player fallback = activePlayerFor(chooser);
        if (chooser == null || sa == null || !game.getRules().isSharedTeamTurns() || !isApplyingEffectOf(sa.getRootAbility())) {
            return fallback;
        }
        final List<Player> heads = getActivePlayers();
        if (heads.size() < 2 || chooser.getController() == null || chooser.getController().isAI()) {
            return fallback;
        }
        final SpellAbility root = sa.getRootAbility();
        synchronized (activePlayerChoices) {
            final Player seen = activePlayerChoices.get(root);
            if (seen != null && heads.contains(seen)) {
                return seen;
            }
        }
        final Player picked = chooser.getController().chooseSingleEntityForEffect(new FCollection<>(heads), sa,
                Localizer.getInstance().getMessage("lblChoosePlayer"), null);
        final Player result = picked == null ? fallback : picked;
        synchronized (activePlayerChoices) {
            activePlayerChoices.put(root, result);
        }
        return result;
    }

    /** moxgate 2HG stage 2: is any of {@code players} on turn (a "PlayerTurn$ <defined players>" check)? */
    public final boolean isAnyPlayerTurn(final Iterable<? extends Player> players) {
        for (final Player p : players) {
            if (isPlayerTurn(p)) {
                return true;
            }
        }
        return false;
    }

    /**
     * The heads of {@code lead}'s turn: {@code lead} alone outside a shared-turns game; in a real Two-Headed Giant upstream's
     * {@code getSharedTeam()} (the lead, then its in-game mates in seat order); for Archenemy's shared hero turns (moxgate residual,
     * the heroes sit on both sides of the archenemy) in TURN order from the lead, wrapping round the table.
     */
    public final List<Player> headsOf(final Player lead) {
        if (lead == null) {
            return Collections.emptyList();
        }
        if (!game.getRules().hasSharedTeamTurns() || lead.getTeam() < 0) {
            return Collections.singletonList(lead);
        }
        if (!game.getRules().isSharedHeroTurns()) {
            return lead.getSharedTeam();
        }
        final List<Player> all = game.getRegisteredPlayers();
        final int start = all.indexOf(lead);
        final List<Player> out = new ArrayList<>(3);
        out.add(lead);
        for (int i = 1; i < all.size(); i++) {
            final Player p = all.get((start + i) % all.size());
            if (p != lead && p.isInGame() && p.getTeam() == lead.getTeam()) {
                out.add(p);
            }
        }
        return out;
    }

    /**
     * moxgate 2HG stage 2: the first in-game seat of {@code p}'s team, the head a team turn is filed under (the primary
     * head, CR 805.2: it begins the priority round and is the start of every active-player-first walk, which is
     * exactly 805.6/805.7). {@code p} itself unless the turns are shared.
     */
    public final Player firstOfTeam(final Player p) {
        if (p == null || !game.getRules().hasSharedTeamTurns() || p.getTeam() < 0) {
            return p;
        }
        if (!game.getRules().isSharedHeroTurns()) {
            return teamLead(p); // a real giant: upstream's lead (the first of the team in turn order)
        }
        // moxgate 2HG stage 3 (Archenemy heroes only): the head whose predecessor in turn order is not on the team (the start of its run round the
        // table: an Archenemy hero team is split by the archenemy's seat, so the first seat is not always its start)
        final List<Player> in = game.getPlayers();
        Player firstOfTeam = null;
        for (int i = 0; i < in.size(); i++) {
            final Player q = in.get(i);
            if (q.getTeam() != p.getTeam()) {
                continue;
            }
            if (firstOfTeam == null) {
                firstOfTeam = q;
            }
            if (in.get((i + in.size() - 1) % in.size()).getTeam() != p.getTeam()) {
                return q;
            }
        }
        return firstOfTeam != null ? firstOfTeam : p;
    }

    /**
     * CR 805.4 (each team takes turns): who begins the turn after the current one. A real giant: upstream's {@link #nextTurnLead()}.
     * Archenemy's heroes (moxgate residual): the next player in turn order, skipping every remaining member of the current team,
     * filed under the first head of the next team.
     */
    private Player nextTurnPlayer() {
        if (!game.getRules().isSharedHeroTurns()) {
            return nextTurnLead();
        }
        Player next = game.getNextPlayerAfter(playerTurn);
        if (next == null || playerTurn.getTeam() < 0) {
            return next;
        }
        for (int guard = game.getRegisteredPlayers().size(); guard > 0 && next.getTeam() == playerTurn.getTeam(); guard--) {
            next = game.getNextPlayerAfter(next);
        }
        return firstOfTeam(next);
    }

    public final void setPlayerTurn(final Player playerTurn0) {
        // moxgate 0046 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        if (playerTurn == playerTurn0) { return; }
        playerTurn = playerTurn0;
        game.updatePlayerTurnForView();
        resetPriority();
    
        } finally {
            epoch_.exit();
        }
    }

    /**
     * True if the next turn is this player's, or under shared team turns their team's (CR 805.4). Upstream 2.0.16 API (the AI asks it);
     * moxgate 0046: answered through {@link #headsOf}, i.e. by {@code GameRules.sharedTeamTurns}, so a shared-turns game of ours
     * (Two-Headed Giant, Archenemy heroes) answers by team, and every other game by the single player.
     */
    public final boolean isPlayerNextTurn(final Player player) {
        return headsOf(getNextTurn()).contains(player);
    }

    /** Upstream: the team member who stands for the team as its active player (a real giant's lead). */
    private Player teamLead(final Player p) {
        if (!game.getRules().hasSharedTeamTurns()) {
            return p;
        }
        return Iterables.getFirst(game.getPlayersInTurnOrder().filter(p::sameTeam), p);
    }

    /** Upstream: the first player of the next team (a real giant's next turn). */
    private Player nextTurnLead() {
        Player next = game.getNextPlayerAfter(playerTurn);
        while (next != null && next != playerTurn && isPlayerTurn(next)) {
            next = game.getNextPlayerAfter(next);
        }
        return next;
    }

    public final Player getPreviousPlayerTurn() {
        return playerPreviousTurn;
    }

    public final Player getPriorityPlayer() {
        return pPlayerPriority;
    }
    public final void setPriority(final Player p) {
        pFirstPriority = p;
        pPlayerPriority = p;
    }
    public final void resetPriority() {
        setPriority(playerTurn);
    }

    public final boolean inCombat() { return combat != null; }
    public final Combat getCombat() { return combat; }

    private void advanceToNextPhase() {
        // moxgate 0046 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        PhaseType oldPhase = phase;
        boolean isTopsy = playerTurn.isPhasesReversed();
        boolean turnEnded = false;
        // moxgate 0046: set when the phase entered is the first of an inserted group (see ExtraPhase.isGroupStart)
        boolean additionalPhase = false;

        game.getStack().clearUndoStack(); //can't undo action from previous phase

        if (bRepeatCleanup) { // for when Cleanup needs to repeat itself
            bRepeatCleanup = false;
        } else {
            // If the phase that's ending has a stack of additional phases
            // Take the LIFO one and move to that instead of the normal one
            ExtraPhase extraPhase = null;
            if (extraPhases.containsKey(phase)) {
                extraPhase = extraPhases.get(phase).pop();
                additionalPhase = extraPhase.isGroupStart();
                PhaseType nextPhase = extraPhase.getPhase();
                // If no more additional phases are available, remove it from the map
                // and let the next add, reput the key
                if (extraPhases.get(phase).isEmpty()) {
                    extraPhases.remove(phase);
                }
                setPhase(nextPhase);
            } else {
                turnEnded = PhaseType.isLast(phase, isTopsy);
                setPhase(PhaseType.getNext(phase, isTopsy));
            }

            if (turnEnded) {
                turn++;
                extraPhases.clear();
                game.updateTurnForView();
                game.fireEvent(new GameEventTurnBegan(PlayerView.get(playerTurn), turn));

                // moxgate 2HG stage 2: every head of the active team begins its turn (CR 805.4)
                for (final Player head : getActivePlayers()) {
                    // Tokens starting game in play should suffer from Sum. Sickness
                    for (final Card c : head.getCardsIn(ZoneType.Battlefield, false)) {
                        if (head.getTurn() > 0 || !c.isStartsGameInPlay()) {
                            c.setSickness(false);
                        }
                    }
                    head.incrementTurn();
                    if (playerTurn.isExtraTurn()) {
                        head.incrementExtraTurnsPlayed();
                    }

                    final int lands = CardLists.count(head.getLandsInPlay(), CardPredicates.UNTAPPED);
                    head.setNumPowerSurgeLands(lands);
                }
            }

            // moxgate 2HG stage 2 (CR 805.8): a phase skipped by an effect on ANY head is skipped by the team, once
            // (every head's replacement is asked, so a skip effect on each head is consumed together)
            ReplacementResult repres = ReplacementResult.NotReplaced;
            for (final Player head : getActivePlayers()) {
                final Map<AbilityKey, Object> repRunParams = AbilityKey.mapFromAffected(head);
                repRunParams.put(AbilityKey.Phase, phase);
                final ReplacementResult one = game.getReplacementHandler().run(ReplacementType.BeginPhase, repRunParams);
                if (one != ReplacementResult.NotReplaced && repres == ReplacementResult.NotReplaced) {
                    repres = one;
                }
            }
            if (repres != ReplacementResult.NotReplaced) {
                // Currently there is no effect to skip entire beginning phase
                // If in the future that kind of effect is added, need to handle it too.
                // Handle skipping of entire combat phase
                if (phase == PhaseType.COMBAT_BEGIN) {
                    setPhase(PhaseType.COMBAT_END);
                }
                advanceToNextPhase();
                return;
            }

            if (extraPhase != null) {
                for (Trigger deltrig : extraPhase.getDelayedTriggers()) {
                    game.getTriggerHandler().registerThisTurnDelayedTrigger(deltrig);
                }
            }
        }

        // moxgate 0046: "Additional" comes from the extra-phase bookkeeping, not from "not the natural next phase":
        // an extra combat inserted right after main 1 is the natural next phase, and the regular combat the turn
        // resumes to afterwards is not, so the old test marked the wrong combat (br-20261105-0hyl5v).
        String phaseType = oldPhase == phase ? "Repeat" : additionalPhase ? "Additional" : "";
        game.fireEvent(new GameEventTurnPhase(playerTurn, phase, phaseType));
    
        } finally {
            epoch_.exit();
        }
    }

    private boolean isSkippingPhase(final PhaseType phase) {
        switch (phase) {
            case DRAW:
                // moxgate 2HG stage 2 (CR 810.6 / 103.8b): the team that plays first skips its first draw
                // upstream: two players, or a giant. moxgate residual: Archenemy's heroes share turns without sharing life, and the archenemy (CR 103.8c) draws on turn 1
                return turn == 1 && (game.getPlayers().size() == 2 || (game.getRules().hasSharedTeamTurns() && !game.getRules().isSharedHeroTurns()));

            case COMBAT_BEGIN:
            case COMBAT_DECLARE_ATTACKERS:
                for (final Player head : getActivePlayers()) {
                    if (!head.isInGame()) { // moxgate 2HG stage 2: a head that left skips the team's combat (Player.isSkippingCombat was !isInGame(); upstream removed it)
                        return true;
                    }
                }
                return false;

            case COMBAT_DECLARE_BLOCKERS:
                skipDamageSteps = !inCombat() || combat.getAttackers().isEmpty();
                //$FALL-THROUGH$
            case COMBAT_FIRST_STRIKE_DAMAGE:
            case COMBAT_DAMAGE:
                return skipDamageSteps;

            default:
                return false;
        }
    }

    // CR 514.1
    private void discardToHandSize(final Player player) {
        final int handSize = player.getZone(ZoneType.Hand).size();
        final int max = player.getMaxHandSize();
        int numDiscard = player.isUnlimitedHandSize() || handSize <= max || handSize == 0 ? 0 : handSize - max;
        if (numDiscard <= 0) {
            return;
        }
        final CardZoneTable zoneMovements = new CardZoneTable(game.getLastStateBattlefield(), game.getLastStateGraveyard());
        Map<AbilityKey, Object> moveParams = AbilityKey.newMap();
        AbilityKey.addCardZoneTableParams(moveParams, zoneMovements);

        final CardCollection discarded = new CardCollection();
        List<Card> discardedBefore = Lists.newArrayList(player.getDiscardedThisTurn());
        for (Card c : player.getController().chooseCardsToDiscardToMaximumHandSize(numDiscard)) {
            Card moved = player.discard(c, null, false, moveParams);
            if (moved != null) {
                discarded.add(moved);
            }
        }
        zoneMovements.triggerChangesZoneAll(game, null);

        if (!discarded.isEmpty()) {
            final Map<AbilityKey, Object> runParams = AbilityKey.mapFromPlayer(player);
            runParams.put(AbilityKey.Cards, discarded);
            runParams.put(AbilityKey.Cause, null);
            runParams.put(AbilityKey.DiscardedBefore, discardedBefore);
            game.getTriggerHandler().runTrigger(TriggerType.DiscardedAll, runParams, false);
        }
    }

    private void onPhaseBegin() {
        // moxgate 0046 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        boolean skipped = false;
        // moxgate 2HG stage 2: the heads whose turn this is, fixed for the phase (one player outside a shared-turns game)
        final List<Player> activeHeads = actingPlayers();

        game.getTriggerHandler().resetActiveTriggers();
        game.getUndoManager().barrier("Phase Begin.");
        if (isSkippingPhase(phase)) {
            skipped = true;
            givePriorityToPlayer = false;
        } else  {
            // Perform turn-based actions
            switch (phase) {
                case UNTAP:
                    givePriorityToPlayer = false;
                    for (final Player head : activeHeads) {
                        game.getUntap().executeUntil(head);
                    }
                    game.getUntap().executeAt();
                    break;

                case UPKEEP:
                    nUpkeepsThisTurn++;
                    nUpkeepsThisGame++;
                    for (final Player head : activeHeads) {
                        game.getUpkeep().executeUntil(head);
                    }
                    game.getUpkeep().executeAt();

                    for (final Player head : activeHeads) {
                        if (head.getCardsIn(ZoneType.Battlefield).anyMatch(Card::isContraption)) {
                            head.advanceCrankCounter();
                        }
                    }

                    break;

                case DRAW:
                    for (Player p : game.getPlayers()) {
                        p.resetNumDrawnThisDrawStep();
                    }
                    // moxgate 2HG stage 2 (CR 805.4b): each player on the active team draws
                    for (final Player head : activeHeads) {
                        head.drawCard();
                    }
                    break;

                case MAIN1:
                    nMainsThisTurn++;

                    for (final Player head : activeHeads) {
                        if (head.isArchenemy()) {
                            head.setSchemeInMotion(null);
                        }
                    }

                    GameEntityCounterTable table = new GameEntityCounterTable();
                    // CR 703.4f
                    for (final Player head : activeHeads) {
                        for (Card c : head.getCardsIn(ZoneType.Battlefield)) {
                            if (c.isSaga() && c.hasChapter()) {
                                c.addCounter(CounterEnumType.LORE, 1, head, table);
                            }
                        }
                    }
                    table.replaceCounterEffect(game, null);

                    // CR 703.4g
                    for (final Player head : activeHeads) {
                        if (head.getCardsIn(ZoneType.Battlefield).anyMatch(Card::isAttraction)) {
                            head.rollToVisitAttractions();
                        }
                    }

                    break;

                case COMBAT_BEGIN:
                    nCombatsThisTurn++;
                    combat = new Combat(playerTurn);
                    for (final Player head : activeHeads) {
                        game.getBeginOfCombat().executeUntil(head);
                    }
                    //PhaseUtil.verifyCombat();
                    break;

                case COMBAT_DECLARE_ATTACKERS:
                    combat.initConstraints();
                    game.getStack().freezeStack(null);
                    declareAttackersTurnBasedAction();
                    game.getStack().unfreezeStack();

                    givePriorityToPlayer = inCombat();
                    break;

                case COMBAT_DECLARE_BLOCKERS:
                    combat.removeAbsentCombatants();
                    game.getStack().freezeStack(null);
                    declareBlockersTurnBasedAction();
                    game.getStack().unfreezeStack();
                    break;

                case COMBAT_FIRST_STRIKE_DAMAGE:
                    if (combat.removeAbsentCombatants()) {
                        game.updateCombatForView();
                    }

                    // no first strikers, skip this step
                    if (!combat.assignCombatDamage(true)) {
                        givePriorityToPlayer = false;
                    } else {
                        combat.dealAssignedDamage();
                    }
                    break;

                case COMBAT_DAMAGE:
                    if (combat.removeAbsentCombatants()) {
                        game.updateCombatForView();
                    }

                    if (!combat.assignCombatDamage(false)) {
                        givePriorityToPlayer = false;
                    } else {
                        combat.dealAssignedDamage();
                    }
                    break;

                case COMBAT_END:
                    // End Combat always happens
                    for (final Card c : game.getCardsIn(ZoneType.Battlefield)) {
                        for (final Player head : activeHeads) {
                            c.onEndOfCombat(head);
                        }
                    }
                    game.getEndOfCombat().executeAt();

                    //SDisplayUtil.showTab(EDocID.REPORT_STACK.getDoc());
                    break;

                case MAIN2:
                    nMainsThisTurn++;
                    //SDisplayUtil.showTab(EDocID.REPORT_STACK.getDoc());
                    break;

                case END_OF_TURN:
                    nEndOfTurnsThisTurn++;
                    for (final Player head : activeHeads) {
                        game.getEndOfTurn().executeUntil(head);
                        head.getController().resetAtEndOfTurn();
                    }

                    game.getEndOfTurn().executeAt();
                    break;

                case CLEANUP:
                    // moxgate 2HG stage 2 (CR 805.4 / 514.1): each head of the active team discards to its own hand size
                    for (final Player head : activeHeads) {
                        discardToHandSize(head);
                    }

                    // CR 514.2
                    for (final Card c : game.getCardsIncludePhasingIn(ZoneType.Battlefield)) {
                        if (!StaticAbilityNoCleanupDamage.damageNotRemoved(c)) {
                            c.setDamage(0);
                        }
                        c.setHasBeenDealtDeathtouchDamage(false);
                    }
                    game.getEndOfTurn().executeUntil();
                    for (final Player head : activeHeads) {
                        game.getEndOfTurn().executeUntilEndOfPhase(head);
                        game.getEndOfTurn().registerUntilEndCommand(head);
                        game.getEndOfCombat().registerUntilEndCommand(head);
                    }

                    for (Player player : game.getPlayers()) {
                        player.getController().autoPassCancel(); // autopass won't wrap to next turn
                    }

                    nUpkeepsThisTurn = 0;
                    nCombatsThisTurn = 0;
                    nMainsThisTurn = 0;
                    nEndOfTurnsThisTurn = 0;
                    game.getStack().resetMaxDistinctSources();

                    // CR 514.3
                    givePriorityToPlayer = false;

                    // CR 514.3a - part for state-based actions
                    if (game.getAction().checkStateEffects(true)) {
                        bRepeatCleanup = true;
                        givePriorityToPlayer = true;
                    }
                    break;

                default:
                    break;
            }
        }

        if (!skipped) {
            // Run triggers if phase isn't being skipped
            // moxgate 2HG stage 2 (CR 805.4d): once per head of the active team; TriggerPhase lets only the primary head's
            // pass fire a trigger that names no player (see its performTest)
            for (final Player head : activeHeads) {
                final Map<AbilityKey, Object> runParams = AbilityKey.mapFromPlayer(head);
                //runParams.put(AbilityKey.Phase, phase.nameForScripts);
                game.getTriggerHandler().runTrigger(TriggerType.Phase, runParams, false);
            }
        }

        // This line fixes Combat Damage triggers not going off when they should
        game.getStack().unfreezeStack();

        // CR 514.3a
        if (phase == PhaseType.CLEANUP && (!game.getStack().isEmpty() || game.getStack().hasSimultaneousStackEntries())) {
            bRepeatCleanup = true;
            givePriorityToPlayer = true;
        }
    
        } finally {
            epoch_.exit();
        }
    }

    private void onPhaseEnd() {
        // moxgate 0046 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        // If the Stack isn't empty why is nextPhase being called?
        if (!game.getStack().isEmpty()) {
            throw new IllegalStateException("Phase.nextPhase() is called, but Stack isn't empty.");
        }

        final Map<Player, Integer> lossMap = Maps.newHashMap();
        for (Player p : game.getPlayers()) {
            int burn = p.getManaPool().clearPool(true).size();

            if (p.getManaPool().hasBurn()) {
                final int lost = p.loseLife(burn, false, true, null);
                if (lost > 0) {
                    lossMap.put(p, lost);
                }
            }
        }
        if (!lossMap.isEmpty()) { // Run triggers if any player actually lost life
            final Map<AbilityKey, Object> runLifeLostParams = AbilityKey.mapFromPIMap(lossMap);
            game.getTriggerHandler().runTrigger(TriggerType.LifeLostAll, runLifeLostParams, false);
        }

        switch (phase) {
            case UPKEEP:
                for (Card c : game.getCardsIncludePhasingIn(ZoneType.Battlefield)) {
                    for (final Player head : getActivePlayers()) {
                        c.getDamageHistory().setNotAttackedSinceLastUpkeepOf(head);
                        c.getDamageHistory().setNotBlockedSinceLastUpkeepOf(head);
                        c.getDamageHistory().setNotBeenBlockedSinceLastUpkeepOf(head);
                        if (head.equals(c.getController()) && c.getTurnInZone() < game.getPhaseHandler().getTurn()) {
                            c.setCameUnderControlSinceLastUpkeep(false);
                        }
                    }
                }
                for (final Player head : getActivePlayers()) {
                    game.getUpkeep().executeUntilEndOfPhase(head);
                    game.getUpkeep().registerUntilEndCommand(head);
                }
                break;

            case UNTAP:
                for (final Player head : getActivePlayers()) {
                    game.getUntap().executeUntilEndOfPhase(head);
                }
                break;

            case COMBAT_END:
                GameEventCombatEnded eventEndCombat = null;
                if (inCombat()) {
                    List<Card> attackers = combat.getAttackers();
                    List<Card> blockers = combat.getAllBlockers();
                    eventEndCombat = GameEventCombatEnded.fromCards(attackers, blockers);
                }
                endCombat();

                if (eventEndCombat != null) {
                    game.fireEvent(eventEndCombat);
                }
                break;

            case CLEANUP:
                if (!bRepeatCleanup) {
                    // only call onCleanupPhase when Cleanup is not repeated
                    game.onCleanupPhase();
                    // set previous player
                    playerPreviousTurn = this.getPlayerTurn();
                    setPlayerTurn(handleNextTurn());

                    // start effects for next turn (do this first for ControlPlayer)
                    game.getCleanup().executeUntil();
                    // done this after check state effects, so it only has effect next check
                    for (final Player head : getActivePlayers()) {
                        game.getCleanup().executeUntil(head);
                    }

                    handleMultiplayerEffects();

                    // "Trigger" for begin turn to get around a phase skipping
                    // (moxgate 2HG stage 2: once per head of the team whose turn begins)
                    for (final Player head : getActivePlayers()) {
                        final Map<AbilityKey, Object> runParams = AbilityKey.mapFromPlayer(head);
                        game.getTriggerHandler().runTrigger(TriggerType.TurnBegin, runParams, false);
                    }
                }
                planarDiceSpecialActionThisTurn = 0;
                // Play the End Turn sound
                game.fireEvent(new GameEventTurnEnded());
                game.getUndoManager().barrier("Turn Ended.");
                break;
            default: // no action
        }
    
        } finally {
            epoch_.exit();
        }
    }

    /** moxgate 2HG stage 2: how many times the team's combined declaration is re-asked before the engine's default attack is used. */
    private static final int MAX_TEAM_DECLARATION_ROUNDS = 3;

    private void declareAttackersTurnBasedAction() {
        final Player whoDeclares = Objects.requireNonNullElse(playerTurn.getDeclaresAttackers(), playerTurn);
        // moxgate 2HG stage 2 (CR 805.10b): the active team has ONE combined attack. Each head declares its own creatures
        // (a head with none to send is not asked), the declaration is validated once as a whole, and every cost below is
        // paid by the head whose creature carries it. One head outside a shared-turns game: everything as it was.
        final List<Player> heads = combat.getAttackingPlayers();
        final boolean shared = heads.size() > 1;

        if (CombatUtil.canAttack(playerTurn)) {
            boolean success = false;
            int teamRounds = 0;
            do {
                if (game.isGameOver()) { // they just like to close window at any moment
                    return;
                }

                if (shared && teamRounds >= MAX_TEAM_DECLARATION_ROUNDS + 2) {
                    // even the default attack keeps failing (an attack cost nobody can pay): nobody attacks this combat
                    combat.clearAttackers();
                    break;
                }
                if (shared && ++teamRounds > MAX_TEAM_DECLARATION_ROUNDS) {
                    // moxgate 2HG stage 2: the heads' declarations are each fine alone but the union keeps failing (a human who
                    // cannot see the partner's choice, two AI heads each repairing only their own). Re-asking can no longer
                    // converge, so the team gets the engine's own minimum-violation attack, which validates by construction.
                    combat.clearAttackers();
                    for (final Map.Entry<Card, GameEntity> legal : combat.getAttackConstraints().getLegalAttackers().getLeft().entrySet()) {
                        combat.addAttacker(legal.getKey(), legal.getValue());
                    }
                    whoDeclares.getController().notifyOfValue(null, null, "Attack declaration invalid, using the default attack");
                } else {
                for (final Player head : heads) {
                    if (shared && CombatUtil.getPossibleAttackers(head).isEmpty()) {
                        continue;
                    }
                    final Player declarer = shared ? Objects.requireNonNullElse(head.getDeclaresAttackers(), head) : whoDeclares;
                    if (!game.getUndoManager().isOwner(declarer)) {
                        game.getUndoManager().barrier("Opponent declared attackers");
                    }
                    try {
                        declarer.getController().declareAttackers(head, combat);
                    } catch (final RuntimeException ex) {
                        // moxgate 0030 (owner 2026-11-11: one throw must not end the game): an AI whose attack declaration throws
                        // attacks with nothing it is not forced to send; a human seat never gets this (the throw unwinds as before)
                        if (!declarer.getController().isAI() || !game.getStack().throwRecovery().contain(ex, "AI declareAttackers", null)) {
                            throw ex;
                        }
                        abandonAiAttack(head, ex);
                    }
                }
                }
                combat.removeAbsentCombatants();

                success = CombatUtil.validateAttackers(combat);
                if (!success) {
                    whoDeclares.getController().notifyOfValue(null, null, "Attack declaration invalid");
                    continue;
                }

                final CardCollection untapFromCancel = new CardCollection();
                // do a full loop first so attackers can't be used to pay for Propaganda
                for (final Card attacker : combat.getAttackers()) {
                    if (!attacker.attackVigilance()) {
                        // set tapped to true without firing triggers because it may affect propaganda costs
                        attacker.setTapped(true);
                        untapFromCancel.add(attacker);
                    }
                }

                // CR 508.1g
                List<Card> possibleExerters;
                if (!shared) {
                    possibleExerters = CombatUtil.getOptionalAttackCostCreatures(combat.getAttackers(), CostExert.class);
                    if (!possibleExerters.isEmpty()) {
                        possibleExerters = whoDeclares.getController().exertAttackers(possibleExerters);
                    }

                    List<Card> possibleEnlisters = CombatUtil.getOptionalAttackCostCreatures(combat.getAttackers(), CostEnlist.class);
                    if (!possibleEnlisters.isEmpty()) {
                        // TODO might want to skip if can't be paid
                        possibleEnlisters = whoDeclares.getController().enlistAttackers(possibleEnlisters);
                        possibleExerters.addAll(possibleEnlisters);
                    }
                } else {
                    possibleExerters = new ArrayList<>();
                    for (final Player head : heads) {
                        final Player declarer = Objects.requireNonNullElse(head.getDeclaresAttackers(), head);
                        final CardCollection mine = CardLists.filterControlledBy(combat.getAttackers(), head);
                        final List<Card> exerters = CombatUtil.getOptionalAttackCostCreatures(mine, CostExert.class);
                        if (!exerters.isEmpty()) {
                            possibleExerters.addAll(declarer.getController().exertAttackers(exerters));
                        }
                        final List<Card> enlisters = CombatUtil.getOptionalAttackCostCreatures(mine, CostEnlist.class);
                        if (!enlisters.isEmpty()) {
                            possibleExerters.addAll(declarer.getController().enlistAttackers(enlisters));
                        }
                    }
                }

                for (final Card attacker : combat.getAttackers()) {
                    // TODO currently doesn't refund previous attackers (can really only happen if you cancel paying for a creature with an attack requirement that could be satisfied without a tax)
                    final boolean canAttack = CombatUtil.checkPropagandaEffects(game, attacker, combat, possibleExerters);

                    if (!canAttack) {
                        combat.removeFromCombat(attacker);
                        if (untapFromCancel.contains(attacker)) {
                            attacker.setTapped(false);
                        }
                        success = CombatUtil.validateAttackers(combat);
                        if (!success) {
                            for (Card c : untapFromCancel) {
                                c.setTapped(false);
                            }
                            // might have been sacrificed while paying
                            combat.removeAbsentCombatants();
                            combat.initConstraints();
                            break;
                        }
                    }
                }
            } while (!success);

            CardCollection tapped = new CardCollection();
            for (final Card attacker : combat.getAttackers()) {
                if (!attacker.attackVigilance()) {
                    attacker.setTapped(false);
                    if (attacker.tap(true, null, null)) tapped.add(attacker);
                }
            }
            if (!tapped.isEmpty()) {
                final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
                runParams.put(AbilityKey.Cards, tapped);
                game.getTriggerHandler().runTrigger(TriggerType.TapAll, runParams, false);
            }
        }

        if (game.isGameOver()) { // they just like to close window at any moment
            return;
        }

        game.getTriggerHandler().resetActiveTriggers();

        // moxgate 0046 treachery (702.TR02a, 508.1): note who declared an attacker at a Leader player (a creature put onto the
        // battlefield attacking never passes through here)
        if (game.getRules().isTreachery()) {
            forge.game.IdentityRules.onAttackersDeclared(game, combat);
        }

        // Prepare and fire event 'attackers declared'
        Multimap<GameEntity, Card> attackersMap = ArrayListMultimap.create();
        for (GameEntity ge : combat.getDefenders()) {
            attackersMap.putAll(ge, combat.getAttackersOf(ge));
        }
        if (shared) {
            // moxgate 2HG (game log, CR 805.10b/c): every head declared its OWN creatures, so the declaration is announced once per
            // attacking head, for the creatures that head controls. The stock single event names playerTurn (the primary head), and
            // the log formatter writes "<that player> assigned <every attacker> to attack ...", crediting the partner's creatures
            // to the primary head (and, for a human primary, to "You"). A head with no attackers announces nothing.
            boolean announced = false;
            for (final Player head : heads) {
                final Multimap<GameEntity, Card> own = ArrayListMultimap.create();
                for (GameEntity ge : combat.getDefenders()) {
                    own.putAll(ge, CardLists.filterControlledBy(combat.getAttackersOf(ge), head));
                }
                if (!own.isEmpty()) {
                    game.fireEvent(new GameEventAttackersDeclared(head, own));
                    announced = true;
                }
            }
            if (!announced) {
                game.fireEvent(new GameEventAttackersDeclared(playerTurn, attackersMap));
            }
        } else {
            game.fireEvent(new GameEventAttackersDeclared(playerTurn, attackersMap));
        }

        // fire AttackersDeclared trigger
        // (moxgate 2HG stage 2, CR 805.10c: once per attacking head, for the creatures that head controls)
        if (!combat.getAttackers().isEmpty()) {
            for (final Player head : heads) {
                final CardCollection mine = shared ? CardLists.filterControlledBy(combat.getAttackers(), head) : combat.getAttackers();
                if (mine.isEmpty()) {
                    continue;
                }
                final Player attackingPlayer = shared ? head : combat.getAttackingPlayer();
                List<GameEntity> attackedTarget = new ArrayList<>();
                for (GameEntity ge : combat.getDefenders()) {
                    final CardCollection aimed = shared ? CardLists.filterControlledBy(combat.getAttackersOf(ge), head) : combat.getAttackersOf(ge);
                    if (!aimed.isEmpty()) {
                        final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
                        runParams.put(AbilityKey.Attackers, aimed);
                        runParams.put(AbilityKey.AttackingPlayer, attackingPlayer);
                        runParams.put(AbilityKey.AttackedTarget, Collections.singletonList(ge));
                        attackedTarget.add(ge);
                        game.getTriggerHandler().runTrigger(TriggerType.AttackersDeclaredOneTarget, runParams, false);
                    }
                }
                final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
                runParams.put(AbilityKey.Attackers, mine);
                runParams.put(AbilityKey.AttackingPlayer, attackingPlayer);
                runParams.put(AbilityKey.AttackedTarget, attackedTarget);
                game.getTriggerHandler().runTrigger(TriggerType.AttackersDeclared, runParams, false);
            }
        }

        for (final Card c : combat.getAttackers()) {
            CombatUtil.checkDeclaredAttacker(game, c, combat, true);
        }

        game.getTriggerHandler().resetActiveTriggers();
        game.updateCombatForView();
        game.fireEvent(new GameEventCombatChanged());
    }

    /** moxgate 2HG stage 2: the defending heads whose attacked entities {@code p} protects with its blocks: p itself outside a giant, p and its teammates in one. */
    private List<Player> defendingHeads(final Player p) {
        if (!game.getRules().isSharedTeamTurns() || p.getTeam() < 0) {
            return Collections.singletonList(p);
        }
        final List<Player> out = new ArrayList<>(2);
        out.add(p);
        for (final Player mate : p.getTeamMates(false)) {
            out.add(mate);
        }
        return out;
    }

    /** moxgate 2HG stage 2 (CR 805.10d): is a TEAMMATE of {@code p} attacked (itself, or the planeswalkers and battles it holds)? Never outside a giant. */
    private boolean isTeamAttacked(final Player p) {
        if (!game.getRules().isSharedTeamTurns() || p.getTeam() < 0) {
            return false;
        }
        for (final Player mate : p.getTeamMates(false)) {
            if (combat.isPlayerAttacked(mate)) {
                return true;
            }
        }
        return false;
    }

    /**
     * moxgate 2HG stage 3 (CR 509.1b / 805.10d): remove the blockers whose "can't block alone", "unless at least two other
     * creatures block" or "unless a creature with greater power also blocks" is not met. The group is the blockers
     * {@code scope} controls, or, in a shared-turns game, every blocker of {@code scope}'s whole team.
     */
    private void pruneGroupBlockRules(final Player scope) {
        boolean reachedSteadyState;
        do {
            reachedSteadyState = true;
            final List<Card> remainingBlockers = new ArrayList<>();
            for (final Card b : combat.getAllBlockers()) {
                if (b.getController() == scope || (game.getRules().isSharedTeamTurns() && scope.getTeam() >= 0
                        && b.getController().getTeam() == scope.getTeam())) {
                    remainingBlockers.add(b);
                }
            }
            for (Card c : remainingBlockers) {
                boolean removeBlocker = false;
                boolean cantBlockAlone = c.hasKeyword("CARDNAME can't attack or block alone.") || c.hasKeyword("CARDNAME can't block alone.");
                if (remainingBlockers.size() < 2 && cantBlockAlone) {
                    removeBlocker = true;
                } else if (remainingBlockers.size() < 3 && c.hasKeyword("CARDNAME can't block unless at least two other creatures block.")) {
                    removeBlocker = true;
                } else if (c.hasKeyword("CARDNAME can't block unless a creature with greater power also blocks.")) {
                    removeBlocker = true;
                    int power = c.getNetPower();
                    // Note: This is O(n^2), but there shouldn't generally be many creatures with the above keyword.
                    for (Card c2 : remainingBlockers) {
                        if (c2.getNetPower() > power) {
                            removeBlocker = false;
                            break;
                        }
                    }
                }
                if (removeBlocker) {
                    combat.undoBlockingAssignment(c);
                    reachedSteadyState = false;
                }
            }
        } while (!reachedSteadyState);
    }

    /** The blockers-declared event for {@code p}: defender => (many) attacker => (many) blocker. */
    private void fireBlockersDeclared(final Player p) {
        if (game.getRules().isSharedTeamTurns() && p.getTeam() >= 0) {
            fireTeamBlockersDeclared(p);
            return;
        }
        Map<GameEntity, Multimap<Card, Card>> blockers = Maps.newHashMap();
        for (final Player defender : defendingHeads(p)) {
            for (GameEntity ge : combat.getDefendersControlledBy(defender)) {
                Multimap<Card, Card> protectThisDefender = MultimapBuilder.hashKeys().arrayListValues().build();
                for (Card att : combat.getAttackersOf(ge)) {
                    protectThisDefender.putAll(att, combat.getBlockers(att).isEmpty() ? List.of(att) : combat.getBlockers(att));
                }
                blockers.put(ge, protectThisDefender);
            }
        }
        game.fireEvent(new GameEventBlockersDeclared(p, blockers));
    }

    /**
     * moxgate 2HG (game log): the blockers-declared event of one head of a defending team on a shared turn (a giant, or the
     * Archenemy's heroes, a team of two or three). The stock event names every
     * defender of the team, and the log formatter writes one sentence per defender, so each head's event repeated the
     * team's sentences and the partner's copy (attributed to the partner, the event's player) named the attacked head.
     * Now an event carries only what its head declared: the "didn't block" line of an attacker aimed at this head that
     * nobody on the team blocked, and the blockers THIS head put on any attacker aimed at the team (an attacker aimed at the
     * partner is keyed under this head, so the sentence names the head who blocked). Heads with nothing to say fire nothing.
     */
    private void fireTeamBlockersDeclared(final Player p) {
        final Map<GameEntity, Multimap<Card, Card>> blockers = Maps.newHashMap();
        for (final Player defender : defendingHeads(p)) {
            final boolean own = defender.equals(p);
            for (final GameEntity ge : combat.getDefendersControlledBy(defender)) {
                for (final Card att : combat.getAttackersOf(ge)) {
                    final List<Card> all = combat.getBlockers(att);
                    final List<Card> mine = new ArrayList<>();
                    for (final Card b : all) {
                        if (p.equals(b.getController())) {
                            mine.add(b);
                        }
                    }
                    final List<Card> row;
                    if (all.isEmpty()) {
                        if (!own) {
                            continue; // the attacked head says it
                        }
                        row = List.of(att);
                    } else if (mine.isEmpty()) {
                        continue;
                    } else {
                        row = mine;
                    }
                    blockers.computeIfAbsent(own ? ge : p, k -> MultimapBuilder.hashKeys().arrayListValues().build()).putAll(att, row);
                }
            }
        }
        if (!blockers.isEmpty()) {
            game.fireEvent(new GameEventBlockersDeclared(p, blockers));
        }
    }

    private void declareBlockersTurnBasedAction() {
        Player p = playerTurn;
        final boolean sharedBlock = game.getRules().isSharedTeamTurns() && playerTurn.getTeam() >= 0;
        final List<Player> walked = new ArrayList<>();

        do {
            p = game.getNextPlayerAfter(p);
            // Apply Odric's effect here
            Player whoDeclaresBlockers = Objects.requireNonNullElse(p.getDeclaresBlockers(), p);
            // moxgate 2HG stage 2 (CR 805.10d): the defending team has one combined block, so a head whose partner is
            // the one attacked still declares its blockers (they may block creatures aimed at the partner)
            if (combat.isPlayerAttacked(p) || isTeamAttacked(p)) {
                if (CombatUtil.canBlock(p, combat)) {
                    // Replacement effects (for Camouflage)
                    final Map<AbilityKey, Object> repRunParams = AbilityKey.mapFromAffected(p);
                    repRunParams.put(AbilityKey.Player, whoDeclaresBlockers);
                    ReplacementResult repres = game.getReplacementHandler().run(ReplacementType.DeclareBlocker, repRunParams);
                    if (repres == ReplacementResult.NotReplaced) {
                        if (!game.getUndoManager().isOwner(whoDeclaresBlockers)) {
                            game.getUndoManager().barrier("Opponent declared blockers");
                        }
                        // If not replaced, run normal declare blockers
                        try {
                            whoDeclaresBlockers.getController().declareBlockers(p, combat);
                        } catch (final RuntimeException ex) {
                            // moxgate 0030: an AI whose block declaration throws blocks with nothing (a human seat never gets this)
                            if (!whoDeclaresBlockers.getController().isAI() || !game.getStack().throwRecovery().contain(ex, "AI declareBlockers", null)) {
                                throw ex;
                            }
                            for (final Card blocker : new ArrayList<>(CardLists.filterControlledBy(combat.getAllBlockers(), p))) {
                                combat.removeFromCombat(blocker);
                            }
                        }
                    }
                }
            }
            else { continue; }

            if (game.isGameOver()) { // they just like to close window at any moment
                return;
            }

            // Handles removing cards like Mogg Flunkies from combat if group block didn't occur
            for (Card blocker : CardLists.filterControlledBy(combat.getAllBlockers(), p)) {
                final List<Card> attackers = combat.getAttackersBlockedBy(blocker);
                for (Card attacker : attackers) {
                    boolean hasPaid = CombatUtil.payRequiredBlockCosts(game, blocker, attacker);

                    if (!hasPaid) {
                        combat.removeBlockAssignment(attacker, blocker);
                    }
                }
            }

            // We may need to do multiple iterations removing blockers, since removing one may invalidate
            // others. The loop below is structured so that if no blockers were removed, no extra passes
            // are needed.
            // moxgate 2HG stage 3 (CR 805.10d): a defending TEAM has one combined block, so in a shared-turns game these
            // group rules are judged once, over the team's blockers, after every head has declared (below the walk).
            if (!sharedBlock) {
                pruneGroupBlockRules(p);
            }

            // Player is done declaring blockers - redraw UI at this point

            if (sharedBlock) {
                walked.add(p); // moxgate 2HG stage 3: announced after the team's block has been judged as a whole
            } else {
                fireBlockersDeclared(p);
            }
            // moxgate (0046 part 2): an active player who has left the game can never be p again,
            // so stop once the walk is about to come back round to the player after them.
        } while (p != playerTurn
                && !(playerTurn.hasLost() && game.getNextPlayerAfter(p) == game.getNextPlayerAfter(playerTurn)));

        if (sharedBlock) {
            // moxgate 2HG stage 3 (CR 805.10d): the combined block of each defending team is judged as a whole
            final Set<Integer> judged = new HashSet<>();
            for (final Card b : new ArrayList<>(combat.getAllBlockers())) {
                // a defender on no team (team < 0) is its own group: key it by player so two such players never share a verdict
                if (judged.add(b.getController().getTeam() >= 0 ? b.getController().getTeam() : -1000 - b.getController().getId())) {
                    pruneGroupBlockRules(b.getController());
                }
            }
        }

        for (final Player w : walked) {
            fireBlockersDeclared(w);
        }

        // CR 509.2
        combat.orderBlockersForDamageAssignment();
        // CR 509.3
        combat.orderAttackersForDamageAssignment();

        combat.removeAbsentCombatants();

        combat.fireTriggersForUnblockedAttackers(game);

        final List<Card> declaredBlockers = combat.getAllBlockers();
        if (!declaredBlockers.isEmpty()) {
            final List<Card> blockedAttackers = Lists.newArrayList();
            for (final Card blocker : declaredBlockers) {
                for (final Card blockedAttacker : combat.getAttackersBlockedBy(blocker)) {
                    if (!blockedAttackers.contains(blockedAttacker)) {
                        blockedAttackers.add(blockedAttacker);
                    }
                }
            }
            final Map<AbilityKey, Object> bdRunParams = AbilityKey.newMap();
            bdRunParams.put(AbilityKey.Blockers, declaredBlockers);
            bdRunParams.put(AbilityKey.Attackers, blockedAttackers);
            game.getTriggerHandler().runTrigger(TriggerType.BlockersDeclared, bdRunParams, false);
        }

        for (final Card c1 : combat.getAllBlockers()) {
            if (c1.getDamageHistory().getCreatureBlockedThisCombat()) {
                continue;
            }

            final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
            runParams.put(AbilityKey.Blocker, c1);
            runParams.put(AbilityKey.Attackers, combat.getAttackersBlockedBy(c1));
            game.getTriggerHandler().runTrigger(TriggerType.Blocks, runParams, false);

            c1.getDamageHistory().setCreatureBlockedThisCombat(true);
            c1.getDamageHistory().clearNotBlockedSinceLastUpkeepOf();
        }

        List<Card> blocked = Lists.newArrayList();
        Map<Integer, Card> lkiCache = Maps.newHashMap();

        for (final Card a : combat.getAttackers()) {
            if (combat.isBlocked(a)) {
                a.getDamageHistory().clearNotBeenBlockedSinceLastUpkeepOf();
            }

            final List<Card> blockers = combat.getBlockers(a);
            if (blockers.isEmpty()) {
                continue;
            }

            blocked.add(a);

            {
                final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
                runParams.put(AbilityKey.Attacker, a);
                runParams.put(AbilityKey.Blockers, blockers);
                runParams.put(AbilityKey.Defender, combat.getDefenderByAttacker(a));
                runParams.put(AbilityKey.DefendingPlayer, combat.getDefenderPlayerByAttacker(a));
                game.getTriggerHandler().runTrigger(TriggerType.AttackerBlocked, runParams, false);
            }

            // Run this trigger once for each blocker
            for (final Card b : blockers) {
                b.addBlockedThisTurn(CardCopyService.getLKICopy(a, lkiCache));
                a.addBlockedByThisTurn(CardCopyService.getLKICopy(b, lkiCache));

            	final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
                runParams.put(AbilityKey.Attacker, a);
                runParams.put(AbilityKey.Blocker, b);
            	game.getTriggerHandler().runTrigger(TriggerType.AttackerBlockedByCreature, runParams, false);
            }

            a.getDamageHistory().setCreatureGotBlockedThisCombat(true);
        }

        if (!blocked.isEmpty()) {
            final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
            runParams.put(AbilityKey.Attackers, blocked);
            game.getTriggerHandler().runTrigger(TriggerType.AttackerBlockedOnce, runParams, false);
        }

        game.updateCombatForView();
        game.fireEvent(new GameEventCombatChanged());
    }

    public void restart() {
        extraPhases.clear();
        extraTurns.clear();
        turn = 0;
    }

    private Player handleNextTurn() {
        game.getStack().onNextTurn();

        game.getTriggerHandler().clearThisTurnDelayedTrigger();

        Player next = getNextActivePlayer();
        while (!next.isInGame()) {
            next = getNextActivePlayer();
        }

        for (final Player head : headsOf(next)) {
            game.getTriggerHandler().handlePlayerDefinedDelTriggers(head);
        }

        for (final Card c : game.getCardsIncludePhasingIn(ZoneType.Battlefield)) {
            c.setStartedTheTurnUntapped(c.isUntapped());
        }

        game.setMonarchBeginTurn(game.getMonarch());

        if (game.getRules().hasAppliedVariant(GameType.Planechase)) {
            for (Card p :game.getActivePlanes()) {
                if (p != null) {
                    p.setController(next, 0);
                    game.getAction().controllerChangeZoneCorrection(p);
                }
            }
        }
        return next;
    }

    private Player getNextActivePlayer() {
        // moxgate patch 0046: cooperative kill chokepoint, the same idiom as patch 0004's
        // CardLists.filter / GameAction.checkStateEffects and patch 0043's counter-table loop.
        //
        // This method is the body of TWO loops that have no progress guarantee and, before this
        // check, crossed no chokepoint at all:
        //
        //   1. handleNextTurn's `while (!next.isInGame()) { next = getNextActivePlayer(); }` a few
        //      lines above. isInGame() is `getOutcome() == null`, while getNextPlayerAfter walks
        //      `ingamePlayers`. Those two can disagree -- a player whose outcome has been set but
        //      who has not yet been removed from ingamePlayers (a concede racing the game-over
        //      pass) is returned forever, and nothing in the loop advances playerTurn, so the same
        //      player comes back on every iteration and the condition can never become false.
        //   2. this method's own `return getNextActivePlayer();` tail call when a BeginTurn
        //      replacement fires.
        //
        // Each iteration runs a full ReplacementHandler.run(BeginTurn) -> getReplacementList ->
        // Game.forEachCardInGame walk, so a wedged turn change is a RUNNABLE, CPU-pegged thread,
        // not a parked one: it ignores concede(), it ignores dispose(), and it ignored 140
        // delivered interrupts over 15s with the interrupt flag still set the whole time
        // (measured 2026-08-31, SacrificeTokenAbilityOfferTest and BestowOfferTest, both stuck in
        // ReplacementHandler.getReplacementList under PhaseHandler.java:839). In production that
        // pegs a core and hangs a player's game past dispose(), and the watchdog's only remaining
        // escalation is a process restart that takes every other live match with it.
        //
        // Why a chokepoint and not a bound on the loop: capping the walk would change which player
        // takes the next turn (or invent one), i.e. a rules answer. This check changes nothing
        // about a run that completes normally -- it never trips unless the thread has already been
        // told to die -- and only matters to a game that has already been cancelled.
        if (Thread.currentThread().isInterrupted()) {
            throw new forge.game.InterruptedGameLoopError();
        }
        ExtraTurn extraTurn = !extraTurns.isEmpty() ? extraTurns.pop() : null;
        // moxgate 2HG stage 2 (CR 805.4, 805.8): turns pass team to team, filed under the team's first head
        Player nextPlayer = extraTurn != null ? firstOfTeam(extraTurn.getPlayer()) : nextTurnPlayer();
        // The bottom of the extra turn stack is the normal turn
        boolean isExtraTurn = !extraTurns.isEmpty();

        final List<Player> nextHeads = headsOf(nextPlayer);
        for (final Player head : nextHeads) {
            head.setExtraTurnCount(getExtraTurnForPlayer(head));
        }

        // moxgate 2HG stage 2 (CR 805.8): a turn skipped by an effect on ANY head is skipped by the team, once (every head's
        // BeginTurn replacement is asked, so a skip effect on each head is consumed together); one head outside a giant
        ReplacementResult repres = ReplacementResult.NotReplaced;
        for (final Player head : nextHeads) {
            final Map<AbilityKey, Object> repRunParams = AbilityKey.mapFromAffected(head);
            repRunParams.put(AbilityKey.ExtraTurn, isExtraTurn);
            final ReplacementResult one = game.getReplacementHandler().run(ReplacementType.BeginTurn, repRunParams);
            if (one != ReplacementResult.NotReplaced && repres == ReplacementResult.NotReplaced) {
                repres = one;
            }
        }
        if (repres != ReplacementResult.NotReplaced) {
            if (extraTurn == null) {
                setPlayerTurn(nextPlayer);
            }
            return getNextActivePlayer();
        }

        for (final Player head : nextHeads) {
            head.setExtraTurn(isExtraTurn);
        }
        if (extraTurn != null) {
            for (Trigger deltrig : extraTurn.getDelayedTriggers()) {
                game.getTriggerHandler().registerThisTurnDelayedTrigger(deltrig);
            }
            if (extraTurn.isSkipUntap()) {
                SkipPhaseEffect.createSkipPhaseEffect(extraTurn.getSkipUntapSA(), nextPlayer, null, null, "Untap");
            }
            if (extraTurn.isCantSetSchemesInMotion()) {
                AddTurnEffect.createCantSetSchemesInMotionEffect(extraTurn.getCantSetSchemesInMotionSA());
            }
        }
        return nextPlayer;
    }

    public final boolean is(final PhaseType phase0, final Player player0) {
        // moxgate 2HG stage 2: "that phase of player0's turn" holds for any head of the active team
        // moxgate 0046 (release review 2026-11-04): nobody (null) is never on turn, as in the stock code
        return phase == phase0 && player0 != null && isPlayerTurn(player0);
    }
    public final boolean is(final PhaseType phase0) {
        return phase == phase0;
    }

    public final Player getNextTurn() {
        if (extraTurns.isEmpty()) {
            return nextTurnPlayer();
        }
        return firstOfTeam(extraTurns.peek().getPlayer());
    }

    public final ExtraTurn addExtraTurn(final Player player) {
        Player previous = null;
        // use a stack to handle extra turns, make sure the bottom of the stack restores original turn order
        if (extraTurns.isEmpty()) {
            extraTurns.push(new ExtraTurn(nextTurnPlayer()));
        } else {
            previous = extraTurns.peek().getPlayer();
        }

        ExtraTurn result = extraTurns.push(new ExtraTurn(player));
        for (final Player p : game.getPlayers()) {
            p.setExtraTurnCount(getExtraTurnForPlayer(p));
        }

        // get all players where the view should be updated
        List<Player> toUpdate = Lists.newArrayList(player);
        if (previous != null) {
            toUpdate.add(previous);
        }
        game.fireEvent(new GameEventPlayerStatsChanged(toUpdate));

        return result;
    }

    /**
     * Add an extra phase between afterPhase and nextPhase
     * @param afterPhase The phase to add extra phase after
     * @param extraPhaseList The list of extra phase(s) to be added
     * @param nextPhase The original next phase following afterPhase, after extra phase the flow will return to this phase
     * @return returns the added ExtraPhase object
     */
    public final ExtraPhase addExtraPhase(final PhaseType afterPhase, final List<PhaseType> extraPhaseList, PhaseType nextPhase) {
        // 500.8. Some effects can add phases to a turn. They do this by adding the phases directly after the specified phase.
        // If multiple extra phases are created after the same phase, the most recently created phase will occur first.
        for (int i = 0; i < extraPhaseList.size(); i++) {
            PhaseType extra = extraPhaseList.get(i);
            if (!extraPhases.containsKey(extra)) {
                extraPhases.put(extra, new Stack<>());
            }
            if (i < extraPhaseList.size() - 1 ) {
                extraPhases.get(extra).push(new ExtraPhase(extraPhaseList.get(i + 1))); // a hop inside the group
            } else {
                if (extraPhases.containsKey(afterPhase) && !extraPhases.get(afterPhase).isEmpty()) {
                    // Extra phase(s) was inserted already, link to the first step of inserted extra phase(s)
                    extraPhases.get(extra).push(extraPhases.get(afterPhase).pop());
                } else {
                    extraPhases.get(extra).push(new ExtraPhase(nextPhase)); // the resume to the ordinary flow
                }
            }
        }
        if (!extraPhases.containsKey(afterPhase)) {
            extraPhases.put(afterPhase, new Stack<>());
        }
        return extraPhases.get(afterPhase).push(new ExtraPhase(extraPhaseList.get(0), true));
    }

    public final boolean hasExtraPhaseAfter(final PhaseType afterPhase, final PhaseType extraPhase) {
        final Stack<ExtraPhase> phases = extraPhases.get(afterPhase);
        return phases != null && !phases.isEmpty() && phases.peek().getPhase() == extraPhase;
    }

    // moxgate patch 0046 (Forge Truth): the turn's shape, answered by the engine instead of re-derived by
    // a host that has to copy the private skip rules and can only peek one extra phase deep. These only
    // READ: they never pop an extra-phase stack, never touch skipDamageSteps, never fire an event.

    /**
     * Would the engine skip {@code p} if it began now? The same rules {@code isSkippingPhase} applies,
     * minus its one side effect: the engine settles the damage steps at declare blockers by writing
     * {@code skipDamageSteps}, so a plain call to it would change a live combat. Before blockers are
     * declared nobody knows whether the damage steps will be skipped, so they read "not skipped".
     */
    public final boolean willSkipPhase(final PhaseType p) {
        switch (p) {
            case COMBAT_DECLARE_BLOCKERS:
            case COMBAT_FIRST_STRIKE_DAMAGE:
            case COMBAT_DAMAGE:
                if (phase == null || !phase.isAfter(PhaseType.COMBAT_DECLARE_ATTACKERS) || !phase.isBefore(PhaseType.MAIN2)) {
                    return false;
                }
                return !inCombat() || combat.getAttackers().isEmpty();
            default:
                return isSkippingPhase(p);
        }
    }

    /** The extra-phase stacks as plain lists, top of each stack last, so a lookahead can pop a copy. */
    private Map<PhaseType, List<PhaseType>> copyOfExtraPhases() {
        final Map<PhaseType, List<PhaseType>> copy = Maps.newEnumMap(PhaseType.class);
        for (final Map.Entry<PhaseType, Stack<ExtraPhase>> e : extraPhases.entrySet()) {
            final List<PhaseType> l = new ArrayList<>();
            for (final ExtraPhase x : e.getValue()) {
                l.add(x.getPhase());
            }
            copy.put(e.getKey(), l);
        }
        return copy;
    }

    /** One hop of advanceToNextPhase on {@code sim}: the top of the extra-phase stack if one waits, else
     *  the next in order. Null when the turn ends there. */
    private PhaseType hopOn(final PhaseType from, final Map<PhaseType, List<PhaseType>> sim) {
        final List<PhaseType> waiting = sim.get(from);
        if (waiting != null && !waiting.isEmpty()) {
            return waiting.remove(waiting.size() - 1);
        }
        final boolean isTopsy = playerTurn != null && playerTurn.isPhasesReversed();
        return PhaseType.isLast(from, isTopsy) ? null : PhaseType.getNext(from, isTopsy);
    }

    private PhaseType nextRealPhaseOn(final PhaseType from, final Map<PhaseType, List<PhaseType>> sim) {
        PhaseType p = hopOn(from, sim);
        for (int guard = 0; p != null && willSkipPhase(p) && guard < 32; guard++) {
            p = hopOn(p, sim);
        }
        return p;
    }

    /** The phase the engine will actually begin after the current one (extra phases honoured, skipped
     *  phases passed over), or null when the turn ends here or the game has not started. */
    public final PhaseType nextRealPhase() {
        return phase == null ? null : nextRealPhaseOn(phase, copyOfExtraPhases());
    }

    /** True while a combat's declaration is still to come this turn: standing at the beginning of combat
     *  with attackers not yet declared, or when walking the engine's own hops reaches COMBAT_BEGIN
     *  (every stacked extra combat counts). Effects that skip a phase when it begins (BeginPhase
     *  replacements) cannot be asked, so such a combat still reads as ahead. */
    public final boolean isCombatAhead() {
        if (phase == null) {
            return false;
        }
        if (phase == PhaseType.COMBAT_BEGIN && !willSkipPhase(PhaseType.COMBAT_DECLARE_ATTACKERS)) {
            return true;
        }
        final Map<PhaseType, List<PhaseType>> sim = copyOfExtraPhases();
        PhaseType p = nextRealPhaseOn(phase, sim);
        for (int guard = 0; p != null && guard < 128; guard++) {
            if (p == PhaseType.COMBAT_BEGIN) {
                return true;
            }
            p = nextRealPhaseOn(p, sim);
        }
        return false;
    }

    public final boolean isFirstCombat() {
        return nCombatsThisTurn == 1;
    }
    public final int getNumCombat() {
        return nCombatsThisTurn;
    }

    public final int getNumUpkeep() {
        return nUpkeepsThisTurn;
    }

    public final boolean isFirstUpkeep() {
        return is(PhaseType.UPKEEP) && nUpkeepsThisTurn == 0;
    }

    public final boolean isFirstUpkeepThisGame() {
        return is(PhaseType.UPKEEP) && nUpkeepsThisGame == 0;
    }

    public final int getNumMain() {
        return nMainsThisTurn;
    }

    public final boolean beforeFirstPostCombatMainEnd() {
        return nMainsThisTurn <= (is(PhaseType.MAIN2) ? 2 : 1);
    }

    public final boolean skippedDeclareBlockers() {
        return skipDamageSteps;
    }

    public final int getNumEndOfTurn() {
        return nEndOfTurnsThisTurn;
    }

    private final static boolean DEBUG_PHASES = false;

    public void setupFirstTurn(Player goesFirst, Runnable startGameHook) {
        if (phase != null) {
            throw new IllegalStateException("Turns already started, call this only once per game");
        }

        setPlayerTurn(firstOfTeam(goesFirst));
        advanceToNextPhase();
        onPhaseBegin();

        // don't even offer priority, because it's untap of 1st turn now
        givePriorityToPlayer = false;

        if (startGameHook != null) {
            startGameHook.run();
            givePriorityToPlayer = true;
        }
    }

    public void startFirstTurn(Player goesFirst) {
        startFirstTurn(goesFirst, null);
    }
    public void startFirstTurn(Player goesFirst, Runnable startGameHook) {
        // moxgate 0046 (perf, epoch; class GameEpoch in 0114): this method runs the whole game loop, so it is NOT a boundary; the opening
        // assignments of the first player are announced once, up front.
        game.epoch().bumpAll();
        setupFirstTurn(goesFirst, startGameHook);
        mainGameLoop();
    
    }

    /** moxgate 0030: a contained AI throw left the stack frozen (a cast that threw between freezing and adding): thaw it so the stack runs. */
    private void unfreezeAfterContainedThrow() {
        final forge.game.zone.MagicStack st = game.getStack();
        if (st.isFrozen() && !st.isResolving()) {
            try {
                st.unfreezeStack();
            } catch (final RuntimeException again) {
                st.clearFrozen();
            }
        }
    }

    /**
     * moxgate 0030: leave the game in a legal state after an AI cast or activation threw half way. The spell goes back to the
     * zone it was cast from when it sits in the stack zone without a stack entry, and the stack is unfrozen (frozen triggers join it).
     * Costs the AI had already paid are NOT refunded: nothing in the engine can undo them.
     */
    private void abandonAiPlay(final SpellAbility sa, final Zone originZone, final RuntimeException original) {
        try {
            unfreezeAfterContainedThrow();
            final Card host = sa.getHostCard();
            if (sa.isSpell() && host != null && !host.isCopiedSpell() && host.isInZone(ZoneType.Stack)
                    && game.getStack().getSpellMatchingHost(host) == null && originZone != null
                    && originZone.getZoneType() != ZoneType.Stack) {
                game.getAction().moveTo(originZone.getZoneType(), host, null, null);
            }
        } catch (final RuntimeException rollbackFailed) {
            original.addSuppressed(rollbackFailed);
            throw original;
        }
    }

    /** moxgate 0030: an AI whose attack declaration threw attacks with the engine's own minimum-violation declaration (nothing it is not forced to send). */
    private void abandonAiAttack(final Player head, final RuntimeException original) {
        try {
            combat.clearAttackersControlledBy(head);
            for (final Map.Entry<Card, GameEntity> legal : combat.getAttackConstraints().getLegalAttackers().getLeft().entrySet()) {
                if (head.equals(legal.getKey().getController())) {
                    combat.addAttacker(legal.getKey(), legal.getValue());
                }
            }
        } catch (final RuntimeException fallbackFailed) {
            original.addSuppressed(fallbackFailed);
            throw original;
        }
    }

    public void mainGameLoop() {
        // MAIN GAME LOOP
        while (!game.isGameOver() && game.getAge() != GameStage.RestartedByKarn) {
            mainLoopStep();
        }
    }

    public void mainLoopStep() {
        if (givePriorityToPlayer) {
            if (DEBUG_PHASES) {
                sw.start();
            }

            List<SpellAbility> chosenSa = null;

            int loopCount = 0;
            do {
                if (checkStateBasedEffects()) {
                    // state-based effects check could lead to game over
                    return;
                }
                if (pPlayerPriority.hasLost()) {
                    // CR 800.4a If the player who left the game had priority at the time they left,
                    // priority passes to the next player in turn order who's still in the game.
                    break;
                }
                // CR 117.3 A player receives priority once state-based actions are done, and again after each thing they do
                game.fireEvent(new GameEventPlayerPriority(PlayerView.get(playerTurn), phase, PlayerView.get(getPriorityPlayer())));
                game.stashGameState();

                try {
                    chosenSa = pPlayerPriority.getController().chooseSpellAbilityToPlay();
                } catch (final RuntimeException ex) {
                    // moxgate 0030 (owner 2026-11-11: one throw must not end the game): an AI whose priority decision throws passes.
                    // A human seat never gets this: its throw unwinds exactly as before.
                    if (!pPlayerPriority.getController().isAI() || !game.getStack().throwRecovery().contain(ex, "AI priority", null)) {
                        throw ex;
                    }
                    unfreezeAfterContainedThrow();
                    chosenSa = null;
                }

                if (chosenSa == null) {
                    break; // that means 'I pass'
                }

                // An opponent (AI or remote human) acted: the player now knows something, so no undo past this point
                if (!game.getUndoManager().isOwner(pPlayerPriority)) {
                    game.getUndoManager().barrier("Opponent acted");
                }

                if (DEBUG_PHASES) {
                    System.out.print("... " + pPlayerPriority + " plays " + chosenSa);
                }

                boolean rollback = false;
                boolean aiPlayAborted = false;
                for (SpellAbility sa : chosenSa) {
                    Card saHost = sa.getHostCard();
                    final Zone originZone = saHost.getZone();
                    final CardZoneTable triggerList = new CardZoneTable(game.getLastStateBattlefield(), game.getLastStateGraveyard());

                    boolean played;
                    try {
                        played = pPlayerPriority.getController().playChosenSpellAbility(sa);
                    } catch (final RuntimeException ex) {
                        // moxgate 0030: an AI cast or activation that throws half way is abandoned and the AI passes. Forge has no
                        // rollback for a half-paid play (the snapshot restore is experimental and off), so what the AI already paid
                        // stays paid; the spell goes back to where it was cast from and the stack is unfrozen. A human never gets this.
                        if (!pPlayerPriority.getController().isAI() || !game.getStack().throwRecovery().contain(ex, "AI play", saHost)) {
                            throw ex;
                        }
                        abandonAiPlay(sa, originZone, ex);
                        aiPlayAborted = true;
                        break;
                    }
                    if (played) {
                        // 117.3c If a player has priority when they cast a spell, activate an ability, [play a land]
                        // that player receives priority afterward.
                        pFirstPriority = pPlayerPriority; // all opponents have to pass before stack is allowed to resolve
                    } else if (game.EXPERIMENTAL_RESTORE_SNAPSHOT) {
                        rollback = true;
                    }

                    saHost = game.getCardState(saHost);
                    final Zone currentZone = saHost.getZone();

                    // Need to check if Zone did change
                    if (currentZone != null && originZone != null && !currentZone.equals(originZone) && (sa.isSpell() || sa.isLandAbility())) {
                        // currently there can be only one Spell put on the Stack at once, or Land Abilities be played
                        triggerList.put(originZone.getZoneType(), currentZone.getZoneType(), saHost);
                        triggerList.triggerChangesZoneAll(game, sa);
                    }
                }
                // Don't copy last state if we're in the middle of rolling back a spell...
                if (!rollback) {
                    game.copyLastState();
                }
                if (aiPlayAborted) {
                    break; // moxgate 0030: the AI passes after an abandoned play
                }
                loopCount++;
            } while (loopCount < 999 || !pPlayerPriority.getController().isAI());

            if (loopCount >= 999 && pPlayerPriority.getController().isAI()) {
                aiLog.warn("AI looped too much with: " + chosenSa);
            }

            if (DEBUG_PHASES) {
                sw.stop();
                System.out.print("... passed in " + sw.getTime()/1000f + " s\n");
                System.out.println("\t\tStack: " + game.getStack());
                sw.reset();
            }
        }
        else if (DEBUG_PHASES) {
            System.out.print(" >> (no priority given to " + getPriorityPlayer() + ")\n");
        }

        Player nextPlayer = game.getNextPlayerAfter(getPriorityPlayer());

        if (game.isGameOver() || nextPlayer == null) {
            // conceded?
            return;
        }

        if (DEBUG_PHASES) {
            System.out.println(TextUtil.concatWithSpace(playerTurn.toString(),TextUtil.addSuffix(phase.toString(),":"), pPlayerPriority.toString(),"is active, previous was", nextPlayer.toString()));
        }
        boolean nobodyPassed = false;
        if (pFirstPriority.hasLost()) {
            // a player who left never receives priority again, so their successor takes their place as first
            pFirstPriority = game.getNextPlayerAfter(pFirstPriority);
            // if the holder left too and nobody between them remains, no player still in the game has passed
            nobodyPassed = pPlayerPriority.hasLost() && pFirstPriority == nextPlayer;
        }
        if (pFirstPriority == nextPlayer && !nobodyPassed) {
            if (game.getStack().isEmpty()) {
                if (playerTurn.hasLost()) {
                    setPriority(game.getNextPlayerAfter(playerTurn));
                } else {
                    setPriority(playerTurn);
                }

                givePriorityToPlayer = true;
                onPhaseEnd();
                advanceToNextPhase();
                onPhaseBegin();
            }
            else if (!game.getStack().hasSimultaneousStackEntries()) {
                game.getStack().resolveStack();
            }
        } else {
            pPlayerPriority = nextPlayer;
        }

        // If ever the karn's ultimate resolved
        if (game.getAge() == GameStage.RestartedByKarn) {
            setPhase(null);
            game.updatePhaseForView();
            game.fireEvent(new GameEventGameRestarted(PlayerView.get(playerTurn)));
            return;
        }

        for (final Player p : game.getPlayers()) {
            p.setHasPriority(getPriorityPlayer() == p);
        }
    }

    private boolean checkStateBasedEffects() {
        final Set<Card> allAffectedCards = new HashSet<>();
        do {
            // CR 704.3 Whenever a player would get priority, the game checks ... for state-based actions,
            game.getAction().checkStateEffects(false, allAffectedCards);
            if (game.isGameOver()) {
                // state-based effects check could lead to game over
                return true;
            }
        } while (game.getStack().addAllTriggeredAbilitiesToStack()); //loop so long as something was added to stack

        if (game.getStack().isEmpty()) {
            game.getStack().clearTriggerRepeats();
            // moxgate fill (b) (patch 0030): the lifetime count clears on an empty stack too
            game.getStack().clearLifetimeTriggerRepeats();
        }

        if (!allAffectedCards.isEmpty()) {
            game.fireEvent(new GameEventCardStatsChanged(allAffectedCards));
            // Update flashback views after static abilities have been recalculated,
            // so play-from-zone abilities (e.g. Bolas's Citadel) are reflected
            game.getPlayers().forEach(Player::updateFlashbackForView);
        }
        return false;
    }

    public final boolean devAdvanceToPhase(PhaseType targetPhase) {
        return devAdvanceToPhase(targetPhase, null);
    }

    /**
     * For AI simulation on a copy of the game that is in the declare attackers step: runs the declaration again (the
     * attacking player's controller is asked, attackers tap, attack triggers fire), after the caller has cleared the
     * attackers of the copied combat.
     */
    public final void devDeclareAttackers() {
        declareAttackersTurnBasedAction();
    }

    /**
     * For AI simulation on a copy of the game: plays on from the current phase through the end of this turn into the
     * given phase of the next turn (upkeep, draw step and so on all really happen, so the next player draws their
     * card). Like {@link #devAdvanceToPhase(PhaseType, Runnable)} it does not hand out priority.
     *
     * @return false if the game ended, state based effects ended it, or the turn order is reversed (not simulated)
     */
    public final boolean devAdvanceThroughTurnEnd(PhaseType targetPhase, Runnable resolver) {
        if (playerTurn.isPhasesReversed()) {
            return false;
        }
        final int startTurn = turn;
        int guard = 0;
        while (turn == startTurn || phase.isBefore(targetPhase, false)) {
            if (++guard > 60 || game.isGameOver() || checkStateBasedEffects()) {
                return false;
            }
            if (resolver != null) {
                resolver.run();
            }
            onPhaseEnd();
            // ending a phase (end of turn effects, cleanup) can put triggers on the stack: they must be gone before the next one
            for (int i = 0; resolver != null && i < 3 && !game.getStack().isEmpty() && !game.isGameOver(); i++) {
                resolver.run();
            }
            advanceToNextPhase();
            onPhaseBegin();
        }
        checkStateBasedEffects();
        return !game.isGameOver();
    }
    public final boolean devAdvanceToPhase(PhaseType targetPhase, Runnable resolver) {
        boolean isTopsy = playerTurn.isPhasesReversed();
        while (phase.isBefore(targetPhase, isTopsy)) {
            if (checkStateBasedEffects()) {
                return false;
            }
            if (resolver != null) {
                resolver.run();
                if (game.isGameOver()) {
                    // resolving the stack ended the game, leaving effects on it that nothing will ever resolve
                    return false;
                }
            }
            onPhaseEnd();
            advanceToNextPhase();
            onPhaseBegin();
        }
        checkStateBasedEffects();
        return true;
    }

    // this is a hack for the setup game state mode, do not use outside of devSetupGameState code
    // as it avoids calling any of the phase effects that may be necessary in a less enforced context
    public final void devModeSet(final PhaseType phase0, final Player player0, boolean endCombat, int cturn) {
        if (phase0 != null) {
            setPhase(phase0);
        }
        if (player0 != null) {
            setPlayerTurn(player0);
        }
        turn = cturn;

        game.fireEvent(new GameEventTurnPhase(playerTurn, phase, "dev"));
        if (endCombat) {
            endCombat(); // not-null can be created only when declare attackers phase begins
        }
    }
    public final void devModeSet(final PhaseType phase0, final Player player0) {
        devModeSet(phase0, player0, true, 1);
    }

    public final void devModeSet(final PhaseType phase0, final Player player0, int cturn) {
        devModeSet(phase0, player0, true, cturn);
    }

    public final void devModeSet(final PhaseType phase0, final Player player0, boolean endCombat) {
        devModeSet(phase0, player0, endCombat, 0);
    }

    public final void endCombatPhaseByEffect() {
        endCombat();
        game.getAction().checkStateEffects(true);
        setPhase(PhaseType.COMBAT_END);
        advanceToNextPhase();
    }

    public final void endTurnByEffect() {
        extraPhases.clear();
        setPhase(PhaseType.CLEANUP);
        game.fireEvent(new GameEventTurnPhase(playerTurn, phase, ""));
        onPhaseBegin();
    }

    public int getPlanarDiceSpecialActionThisTurn() {
        return planarDiceSpecialActionThisTurn;
    }
    public void incPlanarDiceSpecialActionThisTurn() {
        planarDiceSpecialActionThisTurn++;
    }

    public String debugPrintState(boolean hasPriority) {
        return String.format("%s's %s [%sP] %s", playerTurn, phase.nameForUi, hasPriority ? "+" : "-", getPriorityPlayer());
    }

    // just to avoid exposing variable to outer classes
    public void onStackResolved() {
        givePriorityToPlayer = true;
    }

    public void endCombat() {
        game.getEndOfCombat().executeUntil();
        for (final Player head : getActivePlayers()) {
            game.getEndOfCombat().executeUntilEndOfPhase(head);
        }
        if (inCombat()) {
            combat.endCombat();
            combat = null;
        }
        game.updateCombatForView();
    }

    public void setCombat(Combat combat) {
        this.combat = combat;
    }

    /**
     * returns the continuous extra turn count
     * @param p
     * @return int
     */
    public int getExtraTurnForPlayer(final Player p) {
        if (this.extraTurns.isEmpty() || this.extraTurns.size() < 2) {
            return 0;
        }

        int count = 0;
        // skip the first element
        for (final ExtraTurn et : extraTurns.subList(1, extraTurns.size())) {
            if (!et.getPlayer().sharesTeamWith(p)) {
                break;
            }
            count += 1;
        }
        return count;
    }

    private void handleMultiplayerEffects() {
        // CR 800.4m When a player leaves the game, any continuous effects with durations that last until that
        // player’s next turn or until a specific point in that turn will last until that turn would have begun
        int oldPlayerIdx = game.getRegisteredPlayers().indexOf(playerPreviousTurn);
        final int playerIdx = game.getRegisteredPlayers().indexOf(playerTurn);
        final int direction = game.getTurnOrder().getShift();
        while (oldPlayerIdx != playerIdx) {
            oldPlayerIdx += direction;
            if (oldPlayerIdx < 0) {
                oldPlayerIdx = game.getRegisteredPlayers().size() - 1;
            } else if (oldPlayerIdx > game.getRegisteredPlayers().size() - 1) {
                oldPlayerIdx = 0;
            }
            Player p = game.getRegisteredPlayers().get(oldPlayerIdx);
            if (p.hasLost()) {
                // CR 702.26n
                Untap.doPhasing(p);

                game.getUntap().executeUntil(p);
                game.getUpkeep().executeUntil(p);
                game.getUpkeep().executeUntilEndOfPhase(p);
                game.getEndOfCombat().executeUntilEndOfPhase(p);
                game.getEndOfTurn().executeUntil(p);
                game.getEndOfTurn().executeUntilEndOfPhase(p);
                game.getCleanup().executeUntil(p);
            }
        }
    }
}
