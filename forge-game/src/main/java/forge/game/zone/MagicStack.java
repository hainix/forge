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
package forge.game.zone;

import com.google.common.collect.Lists;
import com.google.common.collect.Sets;

import forge.game.*;
import forge.game.ability.AbilityKey;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.ability.effects.PlayEffect;
import forge.game.card.Card;
import forge.game.card.CardCopyService;
import forge.game.event.*;
import forge.game.keyword.Keyword;
import forge.game.mana.Mana;
import forge.game.mana.ManaRefundService;
import forge.game.player.Player;
import forge.game.player.PlayerPredicates;
import forge.game.spellability.AbilityStatic;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.TargetChoices;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerType;
import forge.util.IterableUtil;
import forge.util.TextUtil;

import java.util.*;
import java.util.Map.Entry;
import java.util.concurrent.LinkedBlockingDeque;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.stream.Collectors;

/**
 * <p>
 * MagicStack class.
 * </p>
 *
 * @author Forge
 * @version $Id$
 */
public class MagicStack /* extends MyObservable */ implements Iterable<SpellAbilityStackInstance> {
    private static final int MAX_TRIGGER_REPEATS = 50;
    /**
     * How often the same card may fail to be put on the stack (illegal targets after the costs were paid) in one turn
     * before the AI stops trying it again, see {@link #hasRepeatedlyFailedToAdd(Card)}.
     */
    public static final int MAX_ILLEGAL_ADDITIONS_PER_TURN = 2;

    private final List<SpellAbility> simultaneousStackEntryList = Lists.newArrayList();
    private final List<SpellAbility> activePlayerSAs = Lists.newArrayList();

    // They don't provide a LIFO queue, so had to use a deque
    private final Deque<SpellAbilityStackInstance> stack = new LinkedBlockingDeque<>();
    private final Stack<SpellAbilityStackInstance> frozenStack = new Stack<>();
    private final Stack<SpellAbility> undoStack = new Stack<>();
    private Player undoStackOwner;

    private SpellAbility primaryAbility = null;
    private boolean frozen = false;
    private boolean bResolving = false;

    private final List<SpellAbility> thisTurnCast = Lists.newArrayList();
    private List<Card> lastTurnCast = Lists.newArrayList();
    private final List<SpellAbility> thisTurnActivated = Lists.newArrayList();
    /**
     * moxgate 0030: distinct history copies kept per ability per turn. A loop run (the host's loop shortcut runs up to
     * 1,000,000 passes) activated one ability thousands of times a turn, and every activation kept its own LKI copy for the
     * rest of the turn: 2026-11-26 r1, 14,794 records pinned ~10 GB until the heap gate refused every new game. Past this
     * many copies of one ability, later activations reuse the newest copy: {@link #getAbilityActivatedThisTurn()} keeps
     * one entry per activation (counts stay exact) and every "this turn" filter reads a copy of that same ability.
     */
    public static final int HISTORY_COPIES_PER_ABILITY = 8;
    /** moxgate 0030: per (host card id, ability id) this turn: how many copies were made and the newest one. */
    private static final class HistoryCopies {
        int made;
        SpellAbility newest;
    }
    private final Map<Long, HistoryCopies> historyCopies = new HashMap<>();
    /**
     * moxgate 0030: the budget behind {@link #thisTurnCast} (forge.game.TurnHistory). Storm and every "spells cast this
     * turn" read count entries, so each cast stays one entry; the first {@link TurnHistory#COPIES_PER_KEY} casts of one card
     * id in a turn get a record of their own, later casts reuse the newest record of that card (2026-11-26 r1: a cast
     * record carries whole-board snapshots, and a loop recast one card thousands of times a turn).
     */
    private final TurnHistory<SpellAbility> castHistory = new TurnHistory<>();

    private SpellAbility curResolving = null;
    private final Map<Integer, Integer> triggerRepeats = new HashMap<>();
    /** Card id -> how often it could not be added to the stack this turn because its targets were not legal. */
    private final Map<Integer, Integer> illegalAdditions = new HashMap<>();

    private final Game game;

    // moxgate patch 0030: upstream's repeat count for a mandatory trigger that keeps coming back before anyone acts (a CR 104.4b
    // draw; MAX_TRIGGER_REPEATS and triggerRepeats, declared above) is extended by the fills below. Upstream's own
    // isRepeatingTrigger / clearTriggerRepeats are replaced by ours further down, so there is exactly one guard.
    // moxgate fill (a): a trigger id counts at most once per resolution epoch, so a simultaneous batch
    // (60 creatures entering under one Soul Warden) is ONE repeat, not sixty.
    private int resolutionEpoch = 0;
    private final Map<Integer, Integer> lastCountedEpoch = new HashMap<>();
    // moxgate fill (b): a coarse lifetime count per trigger id that life loss does NOT clear, so a
    // loop that drains life every cycle (Exquisite Blood + Marauding Blight-Priest at 1,000,000 life)
    // still ends. Cleared by a non-trigger add, MagicStack.reset and an empty stack, never by life loss.
    private static final int MAX_LIFETIME_TRIGGER_REPEATS = 1000;
    private final Map<Integer, Integer> lifetimeTriggerRepeats = new HashMap<>();
    // moxgate 0030 (loop feature complete, Task B): a PLAYER-DIRECTED loop run (the host's runner live for a seat, accepted by
    // the table) is bounded by its own count, goal, wall clock and the stack-depth guard below, so neither repeat count
    // may draw it (a 10,000-pass trigger-only run is legitimate; the 1000 lifetime cap is for AI and accidental loops).
    // The host installs a supplier that READS the live runner state, never a flag: a run that dies by a throw must not
    // leave the guard off. Default: never exempt.
    private volatile BooleanSupplier playerDirectedLoop = () -> false;

    public final void setPlayerDirectedLoop(final BooleanSupplier live) {
        playerDirectedLoop = live == null ? () -> false : live;
    }

    /** True while the host says a player-directed loop run is live; a throwing supplier reads as false (the guard stays on). */
    public final boolean isPlayerDirectedLoop() {
        try {
            return playerDirectedLoop.getAsBoolean();
        } catch (final RuntimeException e) {
            return false;
        }
    }
    // moxgate progress rule (patch 0030, br-20261026-ul43yy): the soft count above only counts while the game makes
    // no progress. Progress = a NEW RECORD LOW, since the count began, of any of these finite measures: the number
    // of non-trigger objects (cast spells, activated abilities) on the stack, the stack depth at this trigger's own
    // adds (triggers included: a pile of landfall triggers resolving one by one is progress, br-20261105-eilm2y), any
    // player's library size, any player's life total. A new record low resets the soft count (never the lifetime
    // count). The baseline is captured when counting starts and cleared wherever the counts are cleared.
    private boolean progressBaselineSet = false;
    private int minNonTriggerOnStack = 0;
    // The depth record is kept PER trigger id: the pile being built (56 landfall triggers going on one by one at
    // depth 0, 1, 2 ...) must not set a low that the repeating trigger's own adds (at depth 55, 54 ...) can never beat.
    private final Map<Integer, Integer> minStackDepthById = new HashMap<>();
    // ... and its last add's depth: a jump of MAX_TRIGGER_REPEATS or more is a batch of new triggers (more lands entering under the
    // Swarms), a new pile whose own drain starts a fresh record (br-20261129-6ntaqm); the old low could not be beaten inside the cap.
    private final Map<Integer, Integer> lastStackDepthById = new HashMap<>();
    private final Map<Integer, Integer> minLifeSeen = new HashMap<>();
    private final Map<Integer, Integer> minLibrarySeen = new HashMap<>();

    // moxgate patch 0030 (loops lane): per-turn (activator, host NAME, ability description) activation
    // counts, the engine state behind the AI's run-away cap (ComputerUtil.activationCapReached).
    private final ActivationCapTracker activationCaps = new ActivationCapTracker();

    public ActivationCapTracker getActivationCaps() {
        return activationCaps;
    }

    // moxgate 0030 (owner 2026-11-11: one throw must not end the game): per-game containment of a RuntimeException thrown by
    // a single game action; off until the host enables it. Asked by resolveStack below and by PhaseHandler's AI decisions.
    private final ThrowRecovery throwRecovery;

    public final ThrowRecovery throwRecovery() {
        return throwRecovery;
    }

    public MagicStack(Game gameState) {
        game = gameState;
        throwRecovery = new ThrowRecovery(gameState);
    }

    public final boolean isFrozen() {
        return frozen;
    }
    public final void setFrozen(final boolean frozen0) {
        frozen = frozen0;
    }

    private int maxDistinctSources = 0;
    public int getMaxDistinctSources() { return maxDistinctSources; }
    public void resetMaxDistinctSources() { maxDistinctSources = 0; }

    public final void reset() {
        // moxgate 0030 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        simultaneousStackEntryList.clear();
        frozen = false;
        primaryAbility = null;
        lastTurnCast.clear();
        thisTurnCast.clear();
        castHistory.clear();
        thisTurnActivated.clear();
        historyCopies.clear();
        curResolving = null;
        triggerRepeats.clear();
        lifetimeTriggerRepeats.clear();
        lastCountedEpoch.clear();
        clearProgressBaseline();
        activationCaps.clear();
        illegalAdditions.clear();
        frozenStack.clear();
        clearUndoStack();
        clear();

        } finally {
            epoch_.exit();
        }
    }

    public final boolean isSplitSecondOnStack() {
        for (SpellAbilityStackInstance si : stack) {
            if (si.isSpell() && si.getSourceCard().hasKeyword(Keyword.SPLIT_SECOND)) {
                return true;
            }
        }
        return false;
    }

    public final void freezeStack(SpellAbility ability) {
        if (primaryAbility == null) {
            // Only the first ability to freeze the stack is considered the primary ability
            primaryAbility = ability;
        }
        frozen = true;
    }

    public final void addAndUnfreeze(final SpellAbility ability) {
        final Card source = ability.getHostCard();

        // if the ability is a spell, but not a copied spell and its not already
        // on the stack zone, move there
        // Why is this happening here instead of add()?
        if (ability.isSpell() && !source.isCopiedSpell()) {
            if (!source.isInZone(ZoneType.Stack)) {
                ability.setHostCard(game.getAction().moveToStack(source, ability));
            }
            if (ability.equals(source.getCastSA())) {
                SpellAbility cause = ability.copy(CardCopyService.getLKICopy(source), true);

                cause.setLastStateBattlefield(game.getLastStateBattlefield());
                cause.setLastStateGraveyard(game.getLastStateGraveyard());

                source.setCastSA(cause);
            }
            source.cleanupExiledWith();
        }

        add(ability);
        if (primaryAbility == null || ability.equals(primaryAbility)) {
            unfreezeStack();
        } // else is for mana abilities
    }

    public final void unfreezeStack() {
        frozen = false;
        primaryAbility = null;

        // Add all Frozen Abilities onto the stack
        while (!frozenStack.isEmpty()) {
            final SpellAbilityStackInstance si = frozenStack.pop();
            add(si.getSpellAbility(), si);
        }
        // Add all waiting triggers onto the stack
        game.getTriggerHandler().resetActiveTriggers();
        game.getTriggerHandler().runWaitingTriggers();
    }

    public final void clearFrozen() {
        // TODO: frozen triggered abilities and undoable costs have nasty consequences
        frozen = false;
        frozenStack.clear();
    }

    public final boolean isResolving() {
        return bResolving;
    }
    public final void setResolving(final boolean b) {
        bResolving = b;
    }

    public final boolean isResolving(Card c) {
        if (!isResolving()) {
            return false;
        }
        return c.equals(curResolving.getHostCard());
    }

    public final SpellAbility getResolvingAbility() {
        return curResolving;
    }

    public final void add(SpellAbility sp) {
        add(sp, null, SpellAbilityStackInstance.nextId());
    }
    public final void add(SpellAbility sp, int id) {
        add(sp, null, id);
    }

    public final void add(SpellAbility sp, SpellAbilityStackInstance si) {
        add(sp, si, si.getId());
    }

    public final void add(SpellAbility sp, SpellAbilityStackInstance si, int id) {
        // moxgate 0030 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        final Card source = sp.getHostCard();
        sp.setDilemmaFacedBy(null); // moxgate 0030: a cast on the stack is final, so a later rollback of this object un-faces nothing (CR 700.17)

        // if activating player slips through the cracks, assign activating
        // Player to the controller here
        if (sp.getActivatingPlayer() == null) {
            sp.setActivatingPlayer(source.getController());
            System.out.println(source.getName() + " - activatingPlayer not set before adding to stack.");
        }
        Player activator = sp.getActivatingPlayer();

        // Stop infinite loop. E.g. Scalelord Reckoner mirrormatch with only triggering targets is a draw.
        // CR 104.4b the same goes for a mandatory trigger that keeps coming back before the stack clears
        final boolean stackTooDeep = game.getStack().size() > 999;
        if (stackTooDeep || (si == null && isRepeatingTrigger(sp))) {
            // Moxgate: name the cause; the log used to say every player "has accepted that the game is a draw".
            final String drawCause = stackTooDeep
                    ? "Game drawn: the stack reached 1,000 objects (loop guard)"
                    : "Game drawn: a mandatory trigger kept repeating (loop guard)";
            for (Player p : game.getPlayers()) {
                p.intentionalDraw(drawCause);
            }
            game.setGameOver(GameEndReason.Draw);
            return;
        }

        recordUndoableActions(sp);

        // Mana Abilities go straight through
        if (sp.isManaAbility()) {
            // this can matter, if e.g. Vhal, Candlekeep Researcher toughness changes from tapping
            game.getAction().checkStaticAbilities();

            // moxgate 0151: the activation is counted and its cast triggers held AFTER the mana is made, so a mana ability the
            // player took back at its color / combination prompt (TakeBack) leaves no count or trigger behind.
            AbilityUtils.resolve(sp);

            if (!sp.isCopied() && !sp.isTrigger()) {
                // Copied abilities aren't activated, so they shouldn't change these values
                addAbilityActivatedThisTurn(sp);
            }

            Map<AbilityKey, Object> runParams = AbilityKey.newMap();
            runParams.put(AbilityKey.Activator, activator);
            runParams.put(AbilityKey.SpellAbility, sp);
            game.getTriggerHandler().runTrigger(TriggerType.SpellAbilityCast, runParams, true);
            if (sp.isActivatedAbility()) {
                game.getTriggerHandler().runTrigger(TriggerType.AbilityCast, runParams, true);
            }

            runParams = AbilityKey.mapFromCard(source);
            runParams.put(AbilityKey.SpellAbility, sp);
            game.getTriggerHandler().runTrigger(TriggerType.AbilityResolves, runParams, false);

            game.fireEvent(new GameEventAddLog(GameLogEntryType.MANA, source + " - " + sp));
            sp.resetOnceResolved();

            // parts are paid sequentially, so collect directly or some trigger might get lost
            if (game.costPaymentStack.peek() != null) {
                game.getTriggerHandler().collectTriggerForWaiting();
            }
            return;
        }

        if (sp.isSpell()) {
            source.setController(activator, 0);

            if (source.isFaceDown() && !sp.isCastFaceDown()) {
                source.turnFaceUp(null);
            }

            // force the card be altered for alt states
            source.setSplitStateToPlayAbility(sp);

            // copied always add to stack zone
            if (source.isCopiedSpell()) {
                game.getStackZone().add(source);
            }
        }

        if (!sp.isCopied() && !hasLegalTargeting(sp)) {
            abortIllegalAddition(sp, source);
            return;
        }

        if (sp instanceof AbilityStatic || (sp.isTrigger() && sp.getTrigger().getOverridingAbility() instanceof AbilityStatic)) {
            AbilityUtils.resolve(sp);
            // AbilityStatic should do nothing below
            return;
        }

        if (si == null && sp.isActivatedAbility() && !sp.isCopied()) {
            // if not already copied use a fresh instance
            SpellAbility original = sp;
            sp = sp.copy(sp.getHostCard(), activator, false, true);
            sp.setOriginalAbility(original);
            original.clearTargets();
            original.setXManaCostPaid(null);
            if (original.getApi() == ApiType.Charm) {
                // reset chain
                original.setSubAbility(null);
            }
        }

        if (frozen && !sp.hasParam("IgnoreFreeze") && !sp.isCastFromPlayEffect()) {
            si = new SpellAbilityStackInstance(sp, id);
            frozenStack.push(si);
            return;
        }

        if (sp.isAbility() && !sp.isCopied() && !sp.isTrigger()) {
            addAbilityActivatedThisTurn(sp);
        }

        if (null == sp.getActivatingPlayer()) {
            sp.setActivatingPlayer(sp.getHostCard().getController());
            System.out.println(sp.getHostCard().getName() + " - activatingPlayer not set before adding to stack.");
        }

        // moxgate patch 0030 (loops lane): count what the stack actually saw -- spells cast, activated
        // abilities and OPTIONAL triggers the AI said yes to -- by (activator, host name, description),
        // for the AI's run-away cap. Mandatory triggers are bounded by isRepeatingTrigger.
        if (!sp.isCopied() && (sp.isSpell() || sp.isActivatedAbility() || (sp.isTrigger() && sp.isOptionalTrigger()))) {
            // An AI activation also hands over the game state, for the proven-no-op count: the same key found
            // in the same state again means the previous activation changed nothing.
            activationCaps.record(ActivationCapTracker.key(activator, source, sp.getDescription()), activator,
                    activator != null && activator.getController().isAI() ? () -> GameStateFingerprint.of(game) : null);
        }

        if (sp.isSpell() && sp.getMayPlay() != null && sp.getMayPlay().hasParam("ReplaceGraveyard")) {
            PlayEffect.addReplaceGraveyardEffect(sp.getHostCard(), sp.getMayPlay().getHostCard(), sp, sp, sp.getMayPlay().getParam("ReplaceGraveyard"));
        }
        si = si == null ? new SpellAbilityStackInstance(sp, id) : si;

        stack.addFirst(si);

        int distinctSources = 0;
        Set<Integer> sources = new TreeSet<>();
        for (SpellAbilityStackInstance s : stack) {
            if (s.isSpell()) {
                distinctSources++;
            } else {
                sources.add(s.getSourceCard().getId());
            }
        }
        distinctSources += sources.size();
        if (distinctSources > maxDistinctSources) maxDistinctSources = distinctSources;

        // 2012-07-21 the following comparison needs to move below the pushes but somehow screws up priority
        // When it's down there. That makes absolutely no sense to me, so i'm putting it back for now
        if (!(sp.isTrigger() || (sp instanceof AbilityStatic))) {
            // when something is added we need to setPriority
            game.getPhaseHandler().setPriority(sp.getActivatingPlayer());
        }

        sp.getHostCard().getGame().getAction().checkStaticAbilities(false);
        sp.getHostCard().getGame().getTriggerHandler().resetActiveTriggers();

        // Copied spells aren't cast per se so triggers shouldn't run for them.
        Map<AbilityKey, Object> runParams = AbilityKey.newMap();

        if (sp.isSpell() && !sp.isCopied()) {
            final Card lki = sp.equals(source.getCastSA()) ? source.getCastSA().getHostCard() : CardCopyService.getLKICopy(source);
            runParams.put(AbilityKey.CardLKI, lki);
            thisTurnCast.add(castRecord(sp, source, lki));
            sp.getActivatingPlayer().addSpellCastThisTurn();

            // Add expend mana
            Map<Player, Long> expendPlayers = sp.getPayingMana().stream().collect(Collectors.groupingBy(Mana::getPlayer, Collectors.counting()));

            for (Entry<Player, Long> entry : expendPlayers.entrySet()) {
                entry.getKey().addExpentThisTurn((int)(long)entry.getValue(), sp);
            }
        }

        runParams.put(AbilityKey.Activator, activator);
        runParams.put(AbilityKey.SpellAbility, sp);
        runParams.put(AbilityKey.CurrentStormCount, thisTurnCast.size());
        runParams.put(AbilityKey.CurrentCastSpells, getSpellCardsCastThisTurn());

        game.updateStackForView();
        game.fireEvent(new GameEventSpellAbilityCast(sp, si, stack.size() - 1));

        if (!sp.isCopied()) {
            // Run SpellAbilityCast triggers
            game.getTriggerHandler().runTrigger(TriggerType.SpellAbilityCast, runParams, true);

            sp.applyPayingManaEffects();

            // Run SpellCast triggers
            if (sp.isSpell()) {
                if (source.isCommander() && source.getCastFrom() != null && ZoneType.Command == source.getCastFrom().getZoneType()
                        && source.getOwner().equals(activator)) {
                    activator.incCommanderCast(source);
                }
                game.getTriggerHandler().runTrigger(TriggerType.SpellCast, runParams, true);
            }

            // Run AbilityCast triggers
            if (sp.isActivatedAbility()) {
                game.getTriggerHandler().runTrigger(TriggerType.AbilityCast, runParams, true);
            }

            if (sp.getMaxWaterbend() != null) {
                activator.triggerElementalBend(TriggerType.Waterbend);
            }

            // Run Cycled triggers
            if (sp.isCycling()) {
                activator.addCycled(sp);
            }

            if (sp.isCrew() && source.getType().hasSubtype("Vehicle")) {
                Iterable<Card> crews = sp.getPaidList("Tapped", true);
                if (crews != null) {
                    for (Card c : crews) {
                        Map<AbilityKey, Object> crewParams = AbilityKey.mapFromCard(source);
                        crewParams.put(AbilityKey.Crew, c);
                        game.getTriggerHandler().runTrigger(TriggerType.Crewed, crewParams, false);
                    }
                }
            }
            if (sp.isKeyword(Keyword.SADDLE) && source.getType().hasSubtype("Mount")) {
                Iterable<Card> crews = sp.getPaidList("Tapped", true);
                if (crews != null) {
                    for (Card c : crews) {
                        Map<AbilityKey, Object> saddleParams = AbilityKey.mapFromCard(source);
                        saddleParams.put(AbilityKey.Crew, c);
                        game.getTriggerHandler().runTrigger(TriggerType.Saddled, saddleParams, false);
                    }
                }
            }
            if (sp.isKeyword(Keyword.STATION) && (source.getType().hasSubtype("Spacecraft") || source.getType().hasSubtype("Planet"))) {
                Iterable<Card> crews = sp.getPaidList("Tapped", true);
                if (crews != null) {
                    for (Card c : crews) {
                        Map<AbilityKey, Object> stationParams = AbilityKey.mapFromCard(source);
                        stationParams.put(AbilityKey.Crew, c);
                        game.getTriggerHandler().runTrigger(TriggerType.Stationed, stationParams, false);
                    }
                }
            }
        } else {
            // Run Copy triggers
            if (sp.isSpell()) {
                game.getTriggerHandler().runTrigger(TriggerType.SpellCopy, runParams, false);
            }
            game.getTriggerHandler().runTrigger(TriggerType.SpellAbilityCopy, runParams, false);
        }
        if (sp.isSpell()) {
            game.getTriggerHandler().runTrigger(TriggerType.SpellCastOrCopy, runParams, false);
        }

        // Run BecomesTarget triggers
        // Create a new object, since the triggers aren't happening right away
        List<TargetChoices> chosenTargets = sp.getAllTargetChoices();
        if (!chosenTargets.isEmpty()) {
            Set<GameObject> distinctObjects = Sets.newHashSet();
            for (final TargetChoices tc : chosenTargets) {
                for (final GameObject tgt : tc) {
                    // Track distinct objects so Becomes targets don't trigger for things like:
                    // Seeds of Strength
                    if (!distinctObjects.add(tgt)) {
                        continue;
                    }

                    runParams = AbilityKey.newMap();
                    runParams.put(AbilityKey.SourceSA, sp);
                    runParams.put(AbilityKey.Target, tgt);
                    if (tgt instanceof Card c) {
                        if (!c.hasBecomeTargetThisTurn()) {
                            runParams.put(AbilityKey.FirstTime, null);
                        }
                        if (c.isValiant(activator)) {
                            runParams.put(AbilityKey.Valiant, null);
                        }
                        c.addTargetFromThisTurn(activator);
                    }
                    game.getTriggerHandler().runTrigger(TriggerType.BecomesTarget, runParams, false);
                }
            }
            runParams = AbilityKey.newMap();
            runParams.put(AbilityKey.SourceSA, sp);
            runParams.put(AbilityKey.Targets, distinctObjects);
            runParams.put(AbilityKey.Cause, sp.getHostCard());
            for (SpellAbility saWalk = sp; saWalk != null; saWalk = saWalk.getSubAbility()) {
                if (saWalk.usesTargeting() && saWalk.getTargetRestrictions().isRandomTarget() && !saWalk.getTargets().isEmpty()) {
                    runParams.put(AbilityKey.Random, true);
                    break;
                }
            }
            game.getTriggerHandler().runTrigger(TriggerType.BecomesTargetOnce, runParams, false);
        }

        if (commitCrimeCheck(activator, chosenTargets)) {
            activator.commitCrime();
        }

        game.fireEvent(new GameEventZone(ZoneType.Stack, sp, EventValueChangeType.Added));

        if (!game.getCardsPlayerCanActivateInStack().isEmpty()) {
            // This is a bit of a hack that forces the update of externally activatable cards in flashback zone (e.g. Lightning Storm).
            game.getPlayers().forEach(Player::updateFlashbackForView);
        }
    
        } finally {
            epoch_.exit();
        }
    }

    private boolean isRepeatingTrigger(final SpellAbility sp) {
        if (!sp.isTrigger()) {
            // a player did something
            triggerRepeats.clear();
            lifetimeTriggerRepeats.clear();
            lastCountedEpoch.clear();
            clearProgressBaseline();
        }
        if (!sp.isMandatory()) {
            return false;
        }
        final int id = sp.getSourceTrigger();
        for (final SpellAbilityStackInstance si : stack) {
            if (si.isStateTrigger(id)) {
                return false;
            }
        }
        // moxgate 0030 (Task B): a player-directed run counts nothing, so nothing is left over when it ends
        if (isPlayerDirectedLoop()) {
            return false;
        }
        // moxgate progress rule: a repeat only counts toward the soft cap while nothing records a new low
        if (recordsNewLow(id)) {
            triggerRepeats.clear();
        }
        // moxgate fill (a): at most one count per id per resolution epoch
        final Integer seen = lastCountedEpoch.put(id, resolutionEpoch);
        if (seen != null && seen == resolutionEpoch) {
            return false;
        }
        // moxgate fill (b): the lifetime count also covers targeted mandatory triggers (Sanguine Bond)
        if (lifetimeTriggerRepeats.merge(id, 1, Integer::sum) > MAX_LIFETIME_TRIGGER_REPEATS) {
            return true;
        }
        if (sp.usesTargeting()) {
            return false;
        }
        return triggerRepeats.merge(id, 1, Integer::sum) > MAX_TRIGGER_REPEATS;
    }

    public final void clearTriggerRepeats() {
        triggerRepeats.clear();
        clearProgressBaseline();
    }

    private void clearProgressBaseline() {
        progressBaselineSet = false;
        minNonTriggerOnStack = 0;
        minStackDepthById.clear();
        lastStackDepthById.clear();
        minLifeSeen.clear();
        minLibrarySeen.clear();
    }

    /**
     * moxgate progress rule: true when the game just reached a NEW RECORD LOW, since the baseline was captured (the
     * first counted repeat after the counts were last cleared), of the non-trigger objects on the stack, the stack
     * depth AT THIS TRIGGER'S OWN ADDS (triggers included), any player's library size or any player's life total.
     * All four are finite, so a loop that keeps setting records ends by itself; a loop that never does (gain 2, lose
     * 1; a trigger that re-adds itself at the same depth) is not making progress however often it repeats. The first
     * call only captures the baseline.
     */
    private boolean recordsNewLow(final int triggerId) {
        boolean record = false;
        int nonTrigger = 0;
        for (final SpellAbilityStackInstance si : stack) {
            if (!si.getSpellAbility().isTrigger()) {
                nonTrigger++;
            }
        }
        if (progressBaselineSet && nonTrigger < minNonTriggerOnStack) {
            record = true;
        }
        if (!progressBaselineSet || nonTrigger < minNonTriggerOnStack) {
            minNonTriggerOnStack = nonTrigger;
        }
        // moxgate 0030 (br-20261105-eilm2y): a stack made only of triggers (56 landfall triggers, one lifegain
        // trigger per resolution) shrinks by one per cycle, which the non-trigger count above never sees.
        final int depth = stack.size();
        final Integer lowDepth = minStackDepthById.get(triggerId);
        final Integer lastDepth = lastStackDepthById.put(triggerId, depth);
        if (lowDepth == null || depth < lowDepth || depth - lastDepth >= MAX_TRIGGER_REPEATS) {
            record |= lowDepth != null;
            minStackDepthById.put(triggerId, depth);
        }
        for (final Player p : game.getPlayers()) {
            final int life = p.getLife();
            final Integer lowLife = minLifeSeen.get(p.getId());
            if (lowLife == null || life < lowLife) {
                record |= lowLife != null;
                minLifeSeen.put(p.getId(), life);
            }
            final int library = p.getZone(ZoneType.Library).size();
            final Integer lowLibrary = minLibrarySeen.get(p.getId());
            if (lowLibrary == null || library < lowLibrary) {
                record |= lowLibrary != null;
                minLibrarySeen.put(p.getId(), library);
            }
        }
        progressBaselineSet = true;
        return record;
    }

    /** moxgate fill (b): the empty-stack companion of {@link #clearTriggerRepeats()}. */
    public final void clearLifetimeTriggerRepeats() {
        lifetimeTriggerRepeats.clear();
        lastCountedEpoch.clear();
    }

    /**
     * The spell or ability can't be put on the stack because its targets are not legal (CR 601.2c: an illegal action
     * is reversed). By the time this happens the costs are paid and a spell has already been moved to the stack zone
     * (see {@link #addAndUnfreeze}), so just returning would leave the card in the stack zone but on no stack: it would
     * simply disappear from the game. Instead the mana that paid for it is given back and a spell returns to the zone
     * it was cast from.
     * <p>
     * Costs that can't be reversed without the original payment (sacrifice, discard, life) stay paid.
     */
    private void abortIllegalAddition(final SpellAbility sp, final Card source) {
        final String str = source + " - [Couldn't add to stack, failed to target] - " + sp.getDescription();
        System.err.println(str + sp.getAllTargetChoices());
        game.fireEvent(new GameEventAddLog(GameLogEntryType.STACK_ADD, str));

        illegalAdditions.merge(source.getId(), 1, Integer::sum);

        // the mana is spent already, give it back (lands untap, mana that can't be undone floats again)
        new ManaRefundService(sp).refundManaPaid();

        if (sp.isSpell() && !source.isCopiedSpell() && source.isInZone(ZoneType.Stack)) {
            returnStrandedSpell(source, source.getCastFrom());
        }
    }

    /**
     * Puts a spell that was moved to the stack zone, but never made it onto the stack, back into the zone it was cast
     * from (the hand of its owner when that is not known). For a cast that is abandoned before it is added too.
     *
     * @return the card as it is now in its zone
     */
    public final Card returnStrandedSpell(final Card source, final Zone castFrom) {
        final Card back;
        if (castFrom == null) {
            // not known: the hand of the owner is where it was cast from in nearly every case, and never lost there
            back = game.getAction().moveToHand(source, null);
        } else if (castFrom.is(ZoneType.Library)) {
            // cast from the top of the library
            back = game.getAction().moveToLibrary(source, 0, null);
        } else {
            // keeps the zone of its real owner (a card cast from the graveyard of another player, a commander, flashback)
            back = game.getAction().moveTo(castFrom, source, null);
        }
        if (back != null) {
            back.setCastFrom(null);
            back.setCastSA(null);
        }
        game.fireEvent(new GameEventAddLog(GameLogEntryType.STACK_ADD, source + " - returned to "
                + (castFrom == null ? ZoneType.Hand : castFrom.getZoneType()) + " (could not be put on the stack)"));
        return back == null ? source : back;
    }

    /** How often this card could not be put on the stack this turn because its targets were not legal. */
    public final int getIllegalAdditionCount(final Card c) {
        return c == null ? 0 : illegalAdditions.getOrDefault(c.getId(), 0);
    }

    /**
     * The AI uses this to stop it trying again and again the same cast that can't work: the card is back in its zone
     * after a failed addition, so the same choice would be made at the next priority.
     */
    public final boolean hasRepeatedlyFailedToAdd(final Card c) {
        return getIllegalAdditionCount(c) >= MAX_ILLEGAL_ADDITIONS_PER_TURN;
    }

    private void recordUndoableActions(SpellAbility sa) {
        Player activator = sa.getActivatingPlayer();
        // either push onto or clear undo stack based on whether SA is undoable
        if (sa.isUndoable()) {
            if (!canUndo(activator)) {
                //clear if undo stack owner changes
                clearUndoStack();
                undoStackOwner = activator;
            }
            undoStack.push(sa);
        } else {
            clearUndoStack();
        }
    }

    public int getUndoStackSize() {
        return undoStack.size();
    }

    public final boolean canUndo(Player player) {
        return undoStackOwner == player;
    }
    public final boolean undo() {
        if (undoStack.isEmpty()) {
            return false;
        }

        SpellAbility sa = undoStack.peek();
        if (sa.undo()) {
            clearUndoStack(sa);
            new ManaRefundService(sa).refundManaPaid();
            return true;
        }
        // moxgate: the declined branch used to fall through to `return true` — an undo
        // primitive reporting success it did not perform (SpellAbility.undo() bails when
        // ManaPool.accountFor cannot find the produced mana, and on that branch the source
        // stays tapped and no refund runs). PlayerControllerHuman.tryUndoLastAction took the
        // true and told the seat the take-back worked, leaving a tapped source with nothing
        // to show for it and no disclosure anywhere (br-20260820-cavern-of-souls-cast-stalled).
        // The un-undoable entries are still cleared — a wedged undo ladder would be worse —
        // but the caller is told the truth. Same family as CostTap's fabricated paid result.
        clearUndoStack(sa);
        for (Mana pay : sa.getPayingMana()) {
            clearUndoStack(pay.getManaAbility().getSourceSA());
        }
        return false;
    }
    public final void clearUndoStack(SpellAbility sa) {
        if (sa == null) {
            return;
        }
        clearUndoStack(Lists.newArrayList(sa));
    }
    private void clearUndoStack(List<SpellAbility> sas) {
        for (SpellAbility sa : sas) {
            // reset in case a trigger stopped it on a previous activation
            sa.setUndoable(true);
            int idx = undoStack.lastIndexOf(sa);
            if (idx != -1) {
                undoStack.remove(idx);
            }
        }
        if (undoStack.isEmpty()) {
            undoStackOwner = null;
        }
    }
    public final void clearUndoStack() {
        if (undoStackOwner == null) { return; }
        clearUndoStack(Lists.newArrayList(undoStack));
        undoStackOwner = null;
    }
    public Iterable<SpellAbility> filterUndoStackByHost(final Card c) {
        return IterableUtil.filter(undoStack, CardTraitPredicates.isHostCard(c));
    }

    public final int size() {
        return stack.size();
    }

    public final boolean isEmpty() {
        return stack.isEmpty();
    }

    public final void resolveStack() {
        // moxgate 0030 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        resolutionEpoch++;
        // freeze the stack while we're in the middle of resolving
        freezeStack(null);
        setResolving(true);

        // The SpellAbility isn't removed from the Stack until it finishes resolving
        // temporarily reverted removing SAs after resolution
        final SpellAbility sa = peekAbility();

        // abilities already on stack won't get changed text from host
        if (sa.isSpell()) {
            sa.changeText();
        }

        // ActivePlayer gains priority first after Resolve
        game.getPhaseHandler().resetPriority();

        final Card source = sa.getHostCard();
        curResolving = sa;

        // moxgate: hasFizzled strips every illegal target off the ability, so the fizzle event (built below, after
        // resolution) would always carry an empty list. Take the targets the object had NOW (CR 608.2b), so the
        // fizzle row can say which of them went illegal.
        final List<forge.game.card.CardView> targetsBeforeFizzleCheck = GameEventSpellResolved.targetViews(sa);
        boolean thisHasFizzled = hasFizzled(sa, null);

        if (!thisHasFizzled) {
            game.copyLastState();
        }

        // Change controller of activating player if it was set in SA
        if (sa.getControlledByPlayer() != null) {
            sa.getActivatingPlayer().addController(sa.getControlledByPlayer().getLeft(), sa.getControlledByPlayer().getRight());
        }

        // moxgate 0030: a RuntimeException while resolving ONE stack object (an AI or human decision, an effect) must not end the
        // game. The object's resolution is abandoned at the throw, and the tail below runs as for any resolution (controller
        // restored, resolved event, static abilities, the object leaves the stack), so the stack stays consistent and the next
        // priority is given. Errors, an interrupted thread, a finished game and the host's deliberate release still unwind.
        boolean skippedOnError = false;
        try {
        if (thisHasFizzled) { // Fizzle
            if (sa.isBestow()) {
                // 702.102e: if its target is illegal, the effect making it an Aura spell ends.
                // It continues resolving as a creature spell.
                source.unanimateBestow();
                SpellAbility first = source.getFirstSpellAbility();
                // need to set activating player
                first.setActivatingPlayer(sa.getActivatingPlayer());
                game.fireEvent(new GameEventCardStatsChanged(source));
                AbilityUtils.resolve(first);
            } else if (sa.isMutate()) {
                SpellAbility first = source.getFirstSpellAbility();
                // need to set activating player
                first.setActivatingPlayer(sa.getActivatingPlayer());
                game.fireEvent(new GameEventCardStatsChanged(source));
                AbilityUtils.resolve(first);
            }
        } else if (sa.getApi() != null) {
            AbilityUtils.handleRemembering(sa);
            AbilityUtils.resolve(sa);
            final Map<AbilityKey, Object> runParams = AbilityKey.mapFromCard(source);
            runParams.put(AbilityKey.SpellAbility, sa);
            game.getTriggerHandler().runTrigger(TriggerType.AbilityResolves, runParams, false);
        } else {
            sa.resolve();
            // do creatures ETB from here?
        }
        } catch (final RuntimeException ex) {
            if (!throwRecovery.contain(ex, "resolveStack", source)) {
                throw ex;
            }
            skippedOnError = true;
            try {
                // the one player-visible line of a skipped object (a why row, variant error)
                forge.game.trigger.WrappedAbility.didNothingRow(sa.getActivatingPlayer(), source, "error");
            } catch (final RuntimeException rowFailed) {
                // the row is a courtesy: never let it undo the containment
            }
        }

        // Change controller back if it was changed
        if (sa.getControlledByPlayer() != null) {
            sa.getActivatingPlayer().removeController(sa.getControlledByPlayer().getLeft());
            // Cleanup controlled by player states
            sa.setControlledByPlayer(-1, null);
            sa.setManaCostBeingPaid(null);
        }

        game.fireEvent(thisHasFizzled
                ? new GameEventSpellResolved(SpellAbilityView.get(sa), true, sa.getStackDescription(), targetsBeforeFizzleCheck)
                : new GameEventSpellResolved(sa, false));

        game.getAction().checkStaticAbilities();

        // moxgate 0030: a skipped spell still on the stack zone goes to the graveyard like a fizzled one (nothing resolved it)
        finishResolving(sa, thisHasFizzled || skippedOnError);

        game.copyLastState();
        if (isEmpty() && !hasSimultaneousStackEntries()) {
            // assuming that if the stack is empty, no reason to hold on to old LKI data (everything is a new object)
            game.clearChangeZoneLKIInfo();
        }
    
        } finally {
            epoch_.exit();
        }
    }

    private void finishResolving(final SpellAbility sa, final boolean fizzle) {
        // SpellAbility is removed from the stack here
        // temporarily removed removing SA after resolution
        final SpellAbilityStackInstance si = getInstanceMatchingSpellAbilityID(sa);

        // remove SA and card from the stack
        removeCardFromStack(sa, si, fizzle);

        if (si != null) {
            remove(si);
        }

        // After SA resolves we have to do a handful of things
        setResolving(false);
        unfreezeStack();
        sa.resetOnceResolved();

        if (sa.getApi() != ApiType.EndTurn) {
            game.getPhaseHandler().onStackResolved();
        }

        curResolving = null;
    }

    private void removeCardFromStack(final SpellAbility sa, final SpellAbilityStackInstance si, final boolean fizzle) {
        Card source = sa.getHostCard();

        // need to update active trigger
        game.getTriggerHandler().resetActiveTriggers();

        if (sa.isAbility()) {
            // do nothing
            return;
        }

        if (source.isCopiedSpell() && source.isInZone(ZoneType.Stack)) {
            game.getAction().ceaseToExist(source, true);
            return;
        }

        if ((source.isInstant() || source.isSorcery() || fizzle) && source.isInZone(ZoneType.Stack)) {
            // If Spell and still on the Stack then let it goto the graveyard or replace its own movement
            Map<AbilityKey, Object> params = AbilityKey.newMap();
            params.put(AbilityKey.StackSa, sa);
            params.put(AbilityKey.Fizzle, fizzle);
            game.getAction().moveToGraveyard(source, null, params);
        }
    }

    /**
     * moxgate patch 0030 (br-20261028-r434xd): a HUMAN just made a real decision (a target pick with more than one
     * legal option, an answer to an optional-trigger confirm, remembered or not). CR 104.4b / 732.4 call only a loop of
     * MANDATORY actions that no player can stop a draw; a loop that asks a player to choose every pass is not one, so
     * the choice is progress and the soft repeat count starts over. The lifetime cap is untouched: it stays the
     * backstop for a loop that really never ends.
     */
    public final void noteHumanChoice() {
        triggerRepeats.clear();
        clearProgressBaseline();
    }

    /**
     * moxgate patch 0030: how many more repeats of the busiest mandatory trigger the soft cap tolerates before the
     * game is drawn (MAX_TRIGGER_REPEATS minus the highest live count). A host that offers to repeat a loop N times
     * must not offer more than this, or the guard ends the game in the middle of the player's own request.
     */
    public final int softRepeatHeadroom() {
        int worst = 0;
        for (final int n : triggerRepeats.values()) {
            worst = Math.max(worst, n);
        }
        return Math.max(0, MAX_TRIGGER_REPEATS - worst);
    }

    public final boolean hasLegalTargeting(final SpellAbility sa) {
        if (sa == null) {
            return true;
        }
        if (!sa.isTargetNumberValid()) {
            return false;
        }
        return hasLegalTargeting(sa.getSubAbility());
    }

    private boolean hasFizzled(final SpellAbility sa, Boolean fizzle) {
        List<GameObject> toRemove = Lists.newArrayList();
        if (sa.usesTargeting() && !sa.isZeroTargets()) {
            if (fizzle == null) {
                // don't overwrite previous result
                fizzle = true;
            }
            // Some targets were chosen, fizzling for this subability is now possible
            // With multi-targets, as long as one target is still legal,
            // we'll try to go through as much as possible
            for (final GameObject o : sa.getTargets()) {
                boolean invalidTarget = false;
                if (o instanceof Card) {
                    final Card card = (Card) o;
                    Card current = game.getCardState(card);
                    if (current != null) {
                        invalidTarget = !current.equalsWithGameTimestamp(card);
                    }
                    invalidTarget = invalidTarget || !sa.canTarget(card, true);
                } else if (o instanceof SpellAbility) {
                    SpellAbilityStackInstance si = getInstanceMatchingSpellAbilityID((SpellAbility)o);
                    invalidTarget = si == null ? true : !sa.canTarget(si.getSpellAbility(), true);
                } else {
                    invalidTarget = !sa.canTarget(o, true);
                }

                if (invalidTarget) {
                    toRemove.add(o);
                } else {
                    fizzle = false;
                }

                if (sa.hasParam("CantFizzle")) {
                    // Gilded Drake cannot be countered by rules if the
                    // targeted card is not valid
                    fizzle = false;
                }
            }
        }
        if (sa.getSubAbility() != null) {
            fizzle = hasFizzled(sa.getSubAbility(), fizzle);
        }

        // Remove targets
        if (sa.usesTargeting() && !sa.isZeroTargets()) {
            sa.getTargets().removeAll(toRemove);
        }
        return fizzle != null && fizzle;
    }

    public final SpellAbilityStackInstance peek() {
        return stack.peekFirst();
    }

    public final SpellAbility peekAbility() {
        return stack.peekFirst().getSpellAbility();
    }

    public final void remove(final SpellAbilityStackInstance si) {
        // moxgate 0030 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        stack.remove(si);
        frozenStack.remove(si);
        game.updateStackForView();
        game.fireEvent(new GameEventSpellRemovedFromStack(SpellAbilityView.get(si.getSpellAbility())));
    
        } finally {
            epoch_.exit();
        }
    }

    public final void remove(final Card c) {
        // moxgate 0030 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        for (SpellAbilityStackInstance si : stack) {
            if (c.equals(si.getSourceCard()) && si.isSpell()) {
                remove(si);
            }
        }
    
        } finally {
            epoch_.exit();
        }
    }

    public final void removeInstancesControlledBy(final Player p) {
        for (SpellAbilityStackInstance si : stack) {
            if (si.getActivatingPlayer().equals(p)) {
                remove(si);
            }
        }
        for (SpellAbility sa : Lists.newArrayList(simultaneousStackEntryList)) {
            Player activator = sa.getActivatingPlayer();
            if (activator == null) {
                if (sa.getHostCard().getController().equals(p)) {
                    simultaneousStackEntryList.remove(sa);
                }
            } else if (activator.equals(p)) {
                simultaneousStackEntryList.remove(sa);
            }
        }
    }

    public final SpellAbilityStackInstance getInstanceMatchingSpellAbilityID(final SpellAbility sa) {
        for (final SpellAbilityStackInstance si : stack) {
            if (sa.getId() == si.getSpellAbility().getId()) {
                return si;
            }
        }
        return null;
    }

    public final SpellAbility getSpellMatchingHost(final Card host) {
        for (final SpellAbilityStackInstance si : stack) {
            if (si.isSpell() && host.equals(si.getSpellAbility().getHostCard())) {
                return si.getSpellAbility();
            }
        }
        return null;
    }

    public final boolean hasSimultaneousStackEntries() {
        return !simultaneousStackEntryList.isEmpty();
    }

    /**
     * moxgate patch 0030: the triggers collected this priority pass but not yet put on the stack, read-only and
     * live. {@link #hasSourceOnStack} only matches abilities HOSTED by a card, which misses e.g. an Aura's
     * return trigger hosted elsewhere.
     */
    public final List<SpellAbility> getSimultaneousStackEntries() {
        return Collections.unmodifiableList(simultaneousStackEntryList);
    }

    public final void clearSimultaneousStack() {
        simultaneousStackEntryList.clear();
    }

    public final void addSimultaneousStackEntry(final SpellAbility sa) {
        simultaneousStackEntryList.add(sa);
    }

    public boolean addAllTriggeredAbilitiesToStack() {
        if (!hasSimultaneousStackEntries()) {
            return false;
        }

        Player playerTurn = game.getPhaseHandler().getPlayerTurn();
        if (playerTurn == null) {
            // caused by DevTools before first turn
            return false;
        }
        List<Player> players = game.getPlayersInTurnOrder(playerTurn);

        boolean result = false;
        // CR 603.3b
        for (Player p : players) {
            result |= chooseOrderOfSimultaneousStackEntry(p, false);
        }
        for (Player p : players) {
            result |= chooseOrderOfSimultaneousStackEntry(p, true);
        }

        return result;
    }

    private boolean chooseOrderOfSimultaneousStackEntry(final Player activePlayer, boolean isAbilityTriggered) {
        if (!activePlayer.isInGame()) {
            return false;
        }
        if (!hasSimultaneousStackEntries()) {
            return false;
        }
        activePlayerSAs.clear();
        for (SpellAbility sa : simultaneousStackEntryList) {
            if (isAbilityTriggered != (sa.isTrigger() && sa.getTrigger().getMode() == TriggerType.AbilityTriggered)) {
                continue;
            }

            Player activator = sa.getActivatingPlayer();
            if (activator == null) {
                activator = sa.getHostCard().getController();
            }

            // CR 805.7: a team puts all its triggered abilities on the stack in one order, chosen by its first player
            if (activePlayer.sharesTeamWith(activator)) {
                adjustAuraHost(sa);
                activePlayerSAs.add(sa);
            }
        }
        simultaneousStackEntryList.removeAll(activePlayerSAs);

        if (activePlayerSAs.isEmpty()) {
            return false;
        }

        activePlayer.getController().orderAndPlaySimultaneousSa(activePlayerSAs);
        activePlayerSAs.clear();
        return true;
    }

    // CR 400.7f Abilities of Auras that trigger when the enchanted permanent leaves the battlefield
    // can find the new object that Aura became in its owner’s graveyard
    private void adjustAuraHost(SpellAbility sa) {
        final Card host = sa.getHostCard();
        final Trigger trig = sa.getTrigger();
        final Card newHost = game.getCardState(host);
        if (host.isAura() && newHost.isInZone(ZoneType.Graveyard) && trig.getMode() == TriggerType.ChangesZone && "Battlefield".equals(trig.getParam("Origin"))
                && trig.hasParam("ValidCard") && trig.getParam("ValidCard").startsWith("Card.EnchantedBy")) {
            sa.setHostCard(newHost);
        }
    }

    public final boolean hasStateTrigger(final int triggerID) {
        for (final SpellAbilityStackInstance sasi : stack) {
            if (sasi.isStateTrigger(triggerID)) {
                return true;
            }
        }

        for (final SpellAbilityStackInstance sasi : frozenStack) {
            if (sasi.isStateTrigger(triggerID)) {
                return true;
            }
        }

        for (final SpellAbility sa : simultaneousStackEntryList) {
            if (sa.getSourceTrigger() == triggerID) {
                return true;
            }
        }

        for (final SpellAbility sa : activePlayerSAs) {
            if (sa.getSourceTrigger() == triggerID) {
                return true;
            }
        }
        return false;
    }

    /**
     * moxgate 0030: the record of one cast for {@link #thisTurnCast}. Past the per-card budget it is the card's newest
     * record. A record that is a COPY (not the card's own live cast ability) is stripped of the board snapshots and the mana
     * that paid it: the cast filters read the ability and its host, and a snapshot copies the whole battlefield. The live
     * cast ability of a card that is still in play is never touched (it is the card's own, read by "cast with X mana" and
     * last-state counts), so the first casts of a card keep it as their record exactly as before.
     */
    private SpellAbility castRecord(final SpellAbility sp, final Card source, final Card lki) {
        return castHistory.keep(TurnHistory.key(source.getId(), 0), () -> {
            if (sp.equals(source.getCastSA())) {
                return source.getCastSA();
            }
            final SpellAbility copy = sp.copy(lki, true);
            for (SpellAbility part = copy; part != null; part = part.getSubAbility()) {
                if (part.getHostCard() != lki) {
                    break;   // a part the copy shares with the live ability: never clear the live game's state
                }
                part.clearLastState();
                part.clearManaPaid();
            }
            return copy;
        });
    }

    public final List<SpellAbility> getSpellsCastThisTurn() {
        return thisTurnCast;
    }
    public final List<Card> getSpellCardsCastThisTurn() {
        return thisTurnCast.stream().map(SpellAbility::getHostCard).collect(Collectors.toList());
    }
    public final List<Card> getSpellsCastLastTurn() {
        return lastTurnCast;
    }

    public final void onNextTurn() {
        game.getStackZone().resetCardsAddedThisTurn();
        this.thisTurnActivated.clear();
        this.historyCopies.clear();
        this.castHistory.clear();
        illegalAdditions.clear();
        activationCaps.clear();
        for (final Player active : game.getPhaseHandler().getActivePlayers()) {
            active.resetSpellCastSinceBegOfYourLastTurn();
        }
        if (thisTurnCast.isEmpty()) {
            lastTurnCast = Lists.newArrayList();
            return;
        }
        List<Card> thisTurnCastCards = getSpellCardsCastThisTurn();
        for (Player player : game.getPlayers()) {
            player.addSpellCastSinceBegOfYourLastTurn(thisTurnCastCards);
        }
        lastTurnCast = Lists.newArrayList(thisTurnCastCards);
        this.thisTurnCast.clear();
        game.updateStackForView();
    }

    public void addAbilityActivatedThisTurn(SpellAbility sa) {
        Card source = sa.getHostCard();
        source.addAbilityActivated(sa);
        thisTurnActivated.add(historyCopy(sa, source));
    }

    /**
     * moxgate 0030: the record of one activation. A copy keeps what "abilities activated this turn" filters read (the
     * ability and an LKI copy of its host), never per-payment data: the mana that paid it chains to its sources' LKI copies
     * and a board snapshot copies the whole battlefield. After {@link #HISTORY_COPIES_PER_ABILITY} copies of the same
     * ability this turn the newest copy is reused, so a long loop keeps a bounded number of copies however many passes it
     * makes.
     */
    private SpellAbility historyCopy(final SpellAbility sa, final Card source) {
        final long key = ((long) source.getId() << 32) | (sa.getId() & 0xffffffffL);
        final HistoryCopies entry = historyCopies.computeIfAbsent(key, k -> new HistoryCopies());
        if (entry.made >= HISTORY_COPIES_PER_ABILITY) {
            return entry.newest;
        }
        final Card lki = CardCopyService.getLKICopy(source);
        final SpellAbility copy = sa.copy(lki, true);
        for (SpellAbility part = copy; part != null; part = part.getSubAbility()) {
            if (part.getHostCard() != lki) {
                break;   // a part the copy shares with the live ability: never clear the live game's state
            }
            part.clearLastState();
            part.clearManaPaid();
        }
        entry.made++;
        entry.newest = copy;
        return copy;
    }
    public List<SpellAbility> getAbilityActivatedThisTurn() {
        return thisTurnActivated;
    }

    public final boolean hasSourceOnStack(final Card source, final Predicate<SpellAbility> pred) {
        if (source == null) {
            return false;
        }
        for (SpellAbilityStackInstance si : stack) {
            if (si.isTrigger() && si.getSourceCard().equals(source)) {
                if (pred == null || pred.test(si.getSpellAbility())) {
                    return true;
                }
            }
        }
        for (SpellAbility sa : simultaneousStackEntryList) {
            if (sa.isTrigger() && sa.getHostCard().equals(source)) {
                if (pred == null || pred.test(sa)) {
                    return true;
                }
            }
        }
        return false;
    }

    @Override
    public Iterator<SpellAbilityStackInstance> iterator() {
        return stack.iterator();
    }

    public Iterator<SpellAbilityStackInstance> reverseIterator() {
        return stack.descendingIterator();
    }

    public void clear() {
        // moxgate 0030 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(game);
        epoch_.enter();
        try {
        if (stack.isEmpty()) { return; }
        stack.clear();
        game.updateStackForView();
        game.fireEvent(new GameEventSpellRemovedFromStack(null));
    
        } finally {
            epoch_.exit();
        }
    }

    @Override
    public String toString() {
        return TextUtil.concatNoSpace(simultaneousStackEntryList.toString(),"==", frozenStack.toString(), "==", stack.toString());
    }

    static protected boolean commitCrimeCheck(Player p, Iterable<TargetChoices> chosenTargets) {
        List<ZoneType> zoneList = List.of(ZoneType.Battlefield, ZoneType.Graveyard, ZoneType.Stack);

        for (TargetChoices tc : chosenTargets) {
            if (IterableUtil.any(tc.getTargetPlayers(), PlayerPredicates.isOpponentOf(p))) {
                return true;
            }
            for (SpellAbility sp : tc.getTargetSpells()) {
                if (sp.getActivatingPlayer().isOpponentOf(p)) {
                    return true;
                }
            }

            for (Card c : tc.getTargetCards()) {
                if (c.isInZones(zoneList) && c.getController().isOpponentOf(p)) {
                    return true;
                }
            }
        }
        return false;
    }
}
