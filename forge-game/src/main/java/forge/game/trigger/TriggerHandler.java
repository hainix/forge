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
package forge.game.trigger;

import java.util.*;

import com.google.common.collect.*;

import forge.game.CardTraitBase;
import forge.game.CardTraitPredicates;
import forge.game.EventFacts;
import forge.game.Game;
import forge.game.GameEndReason;
import forge.game.IHasSVars;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityKey;
import forge.game.ability.AbilityUtils;
import forge.game.card.*;
import forge.game.event.GameEventAddLog;
import forge.game.GameLogEntryType;
import forge.game.player.Player;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityDisableTriggers;
import forge.game.staticability.StaticAbilityMode;
import forge.game.staticability.StaticAbilityPanharmonicon;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.util.FileSection;
import io.sentry.Breadcrumb;
import io.sentry.Sentry;

public class TriggerHandler {
    private final Set<TriggerType> suppressedModes = EnumSet.noneOf(TriggerType.class);
    private boolean allSuppressed = false;
    private final List<Trigger> activeTriggers = new ArrayList<>();

    private final List<Trigger> delayedTriggers = new ArrayList<>();
    private final List<Trigger> thisTurnDelayedTriggers = new ArrayList<>();
    /**
     * moxgate 0025: most delayed triggers one game keeps. A loop that makes a delayed trigger every pass (a copy that is
     * sacrificed at the next end step, ...) registered one per pass, and the end-of-turn sweep scanned the list once per
     * thisTurn trigger. Past this the oldest delayed trigger is dropped (it never fires); a normal game holds a handful.
     */
    public static final int MAX_DELAYED_TRIGGERS = 2000;
    private final ListMultimap<Player, Trigger> playerDefinedDelayedTriggers = ArrayListMultimap.create();
    private final List<TriggerWaiting> waitingTriggers = new ArrayList<>();
    // moxgate 0025 (part 4): how many extra times each active trigger triggers, read when the event HAPPENED.
    // See captureDoublerCounts.
    private final Map<TriggerWaiting, Map<Trigger, Integer>> waitingDoublerCounts = new IdentityHashMap<>();
    private final Game game;

    // moxgate 0025 (part 3): re-entrancy depth for the two trigger modes that BYPASS the
    // waiting queue below (TapsForMana / ManaAdded). A self-satisfying static mana trigger
    // (Caged Sun's ManaAdded firing off the mana its own trigger adds, with a mana doubler in
    // the loop) recurses runTrigger -> runWaitingTrigger -> mana production -> runTrigger with
    // no stack use and no state change, so neither the engine's 9999 waiting-cap nor the
    // moxgate StackRepeatGuard (which correctly skips mana abilities) can see it - the game
    // thread dies as a raw StackOverflowError. Legitimate doubler chains are depth ~3; 200 is
    // two orders of magnitude of headroom.
    private int directManaTriggerDepth = 0;
    private static final int DIRECT_MANA_TRIGGER_DEPTH_CAP = 200;

    public TriggerHandler(final Game gameState) {
        game = gameState;
    }

    public final void registerDelayedTrigger(final Trigger trig) {
        delayedTriggers.add(trig);
        capDelayedTriggers();
    }

    /** moxgate 0025: drops the oldest delayed triggers past {@link #MAX_DELAYED_TRIGGERS}, from this-turn list too. */
    private void capDelayedTriggers() {
        final int over = delayedTriggers.size() - MAX_DELAYED_TRIGGERS;
        if (over <= 0) {
            return;
        }
        final List<Trigger> dropped = new ArrayList<>(delayedTriggers.subList(0, over));
        delayedTriggers.subList(0, over).clear();
        if (!thisTurnDelayedTriggers.isEmpty()) {
            final Set<Trigger> gone = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
            gone.addAll(dropped);
            thisTurnDelayedTriggers.removeIf(gone::contains);
        }
    }

    /** moxgate patch 0025: every registered delayed trigger (read-only, live), for snapshotting. */
    public final List<Trigger> getDelayedTriggers() {
        return Collections.unmodifiableList(delayedTriggers);
    }

    /** moxgate patch 0025: the delayed triggers that expire with this turn (read-only, live). */
    public final List<Trigger> getThisTurnDelayedTriggers() {
        return Collections.unmodifiableList(thisTurnDelayedTriggers);
    }

    public final void clearDelayedTrigger() {
        delayedTriggers.clear();
    }

    public final void registerThisTurnDelayedTrigger(final Trigger trig) {
        thisTurnDelayedTriggers.add(trig);
        delayedTriggers.add(trig);
        capDelayedTriggers();
    }

    public final void clearThisTurnDelayedTrigger() {
        // moxgate 0025: one pass over the delayed list (removeAll scanned the this-turn list for every delayed trigger)
        if (!thisTurnDelayedTriggers.isEmpty()) {
            final Set<Trigger> gone = new HashSet<>(thisTurnDelayedTriggers);   // Trigger.equals is by id, as removeAll's was
            delayedTriggers.removeIf(gone::contains);
        }
        thisTurnDelayedTriggers.clear();
    }

    public final void clearDelayedTrigger(final Card card) {
        final List<Trigger> deltrigs = new ArrayList<>(delayedTriggers);

        for (final Trigger trigger : deltrigs) {
            if (trigger.getHostCard().equals(card)) {
                delayedTriggers.remove(trigger);
            }
        }
    }

    public final void registerPlayerDefinedDelayedTrigger(final Player player, final Trigger trig) {
        playerDefinedDelayedTriggers.put(player, trig);
    }

    public final void clearPlayerDefinedDelayedTrigger() {
        playerDefinedDelayedTriggers.clear();
    }

    public final void handlePlayerDefinedDelTriggers(final Player player) {
        final List<Trigger> playerTriggers = playerDefinedDelayedTriggers.removeAll(player);
        playerTriggers.stream().filter(CardTraitPredicates.hasParam("ThisTurn")).forEach(thisTurnDelayedTriggers::add);
        delayedTriggers.addAll(playerTriggers);
        capDelayedTriggers();
    }

    public final void suppressMode(final TriggerType mode) {
        suppressedModes.add(mode);
    }

    public final void setSuppressAllTriggers(final boolean suppress) {
        allSuppressed = suppress;
    }

    public final void clearSuppression(final TriggerType mode) {
        suppressedModes.remove(mode);
    }
    public boolean isTriggerSuppressed(final TriggerType mode) {
        return allSuppressed || suppressedModes.contains(mode);
    }

    public static Trigger parseTrigger(final String trigParse, final Card host, final boolean intrinsic) {
        return parseTrigger(trigParse, host, intrinsic, host.getCurrentState());
    }

    public static Trigger parseTrigger(final String trigParse, final Card host, final boolean intrinsic, final IHasSVars sVarHolder) {
        try {
            final Map<String, String> mapParams = TriggerHandler.parseParams(trigParse);
            return TriggerHandler.parseTrigger(mapParams, host, intrinsic, sVarHolder);
        } catch (Exception e) {
            String msg = "TriggerHandler:parseTrigger failed to parse";

            Breadcrumb bread = new Breadcrumb(msg);
            bread.setData("Card", host.getName());
            bread.setData("Trigger", trigParse);
            Sentry.addBreadcrumb(bread);

            //rethrow
            throw new RuntimeException("Error in Trigger for Card: " + host.getName(), e);
        }
    }

    public static Trigger parseTrigger(final Map<String, String> mapParams, final Card host, final boolean intrinsic, final IHasSVars sVarHolder) {
        Trigger result;

        try {
            final TriggerType type = TriggerType.smartValueOf(mapParams.get("Mode"));
            result = type.createTrigger(mapParams, host, intrinsic);
            if (sVarHolder != null) {
                result.ensureAbility(sVarHolder);

                if (sVarHolder instanceof CardState) {
                    result.setCardState((CardState)sVarHolder);
                } else if (sVarHolder instanceof CardTraitBase) {
                    result.setCardState(((CardTraitBase)sVarHolder).getCardState());
                }
            }
        } catch (Exception e) {
            String msg = "TriggerHandler:parseTrigger failed to parse";

            Breadcrumb bread = new Breadcrumb(msg);
            bread.setData("Card", host.getName());
            bread.setData("Params", mapParams.toString());
            Sentry.addBreadcrumb(bread);

            //rethrow
            throw new RuntimeException("Error in Trigger for Card: " + host.getName(), e);
        }

        return result;
    }

    private static Map<String, String> parseParams(final String trigParse) {
        if (trigParse.length() == 0) {
            throw new RuntimeException("TriggerFactory : registerTrigger -- trigParse too short");
        }

        return FileSection.parseToMap(trigParse, FileSection.DOLLAR_SIGN_KV_SEPARATOR);
    }

    public void collectTriggerForWaiting() {
        collectTriggerForWaiting(false);
    }
    public void collectTriggerForWaiting(final boolean exceptEntering) {
        for (final TriggerWaiting wt : waitingTriggers) {
            if (wt.getTriggers() != null)
                continue;

            // CR 603.6a what sees a permanent enter is decided once everything entering with it has
            if (exceptEntering && wt.getMode() == TriggerType.ChangesZone
                    && ZoneType.Battlefield.name().equals(wt.getParams().get(AbilityKey.Destination))) {
                continue;
            }

            // TODO we don't seem to handle Static ones from this,
            // so they shouldn't be checked for performance in the first place
            wt.setTriggers(getActiveTrigger(wt));

            // what they see and how often they trigger has to be determined now as well, not only when they are put on the stack
            for (final Trigger t : wt.getTriggers()) {
                wt.getTriggeringObjects(t);
                if (!t.isStatic()) {
                    wt.setAdditionalTriggers(t, StaticAbilityPanharmonicon.countPanharmonicon(game, t, wt.getParams()));
                }
            }
        }
    }

    public final void resetActiveTriggers() {
        resetActiveTriggers(true, null);
    }
    public final void resetActiveTriggers(boolean collect, CardCollectionView lastStateBattlefield) {
        if (collect) {
            collectTriggerForWaiting();
        }
        activeTriggers.clear();
        game.forEachCardInGame(c -> {
            for (final Trigger t : c.getTriggers()) {
                if (c.isInPlay() && lastStateBattlefield != null && !lastStateBattlefield.contains(c) && t.looksBackInTime()) {
                    continue;
                }
                if (isTriggerActive(t)) {
                    activeTriggers.add(t);
                }
            }
            return true;
        });
    }

    public final void clearActiveTriggers(final Card c, Zone zoneFrom) {
        final List<Trigger> toBeRemoved = Lists.newArrayList();

        for (Trigger t : activeTriggers) {
            // Clear if no ZoneFrom, or not coming from the TriggerZone
            if (c.getId() == t.getHostCard().getId() && (!c.getTriggers().contains(t) || !t.zonesCheck(zoneFrom))) {
                toBeRemoved.add(t);
            }
        }

        activeTriggers.removeAll(toBeRemoved);
    }

    public final void registerActiveTrigger(final Card c, final boolean onlyExtrinsic) {
        for (final Trigger t : c.getTriggers()) {
            if (!onlyExtrinsic || c.isCloned() || !t.isIntrinsic() || TriggerType.Always.equals(t.getMode())) {
                registerOneTrigger(t);
            }
        }
    }

    public final void registerActiveLTBTrigger(final Card c) {
        for (final Trigger t : c.getTriggers()) {
            if (t.looksBackInTime()) {
                registerOneTrigger(t);
            }
        }
    }

    public final boolean registerOneTrigger(final Trigger t) {
        if (isTriggerActive(t)) {
            activeTriggers.add(t);
            return true;
        }
        return false;
    }

    public final void runTrigger(final TriggerType mode, final Map<AbilityKey, Object> runParams, boolean holdTrigger) {
        if (isTriggerSuppressed(mode)) {
            return;
        }

        // too many waiting triggers might cause OutOfMemory exception
        // such high amount usually happens from looping on one type:
        // e.g. Heroes' Bane counters ability
        // we can just run further triggers directly, side effects are highly unlikely
        // (could also make this depend on Runtime.getRuntime().freeMemory()
        // - but probably overkill)
        boolean canWait = waitingTriggers.size() < 9999;
        if (mode == TriggerType.Always) {
            runStateTrigger(runParams);
        } else if (canWait && (game.getStack().isFrozen() || holdTrigger) && mode != TriggerType.TapsForMana && mode != TriggerType.ManaAdded) {
            final TriggerWaiting wt = new TriggerWaiting(mode, runParams);
            captureDoublerCounts(wt);
            waitingTriggers.add(wt);
        } else if (mode == TriggerType.TapsForMana || mode == TriggerType.ManaAdded) {
            // moxgate 0025 (part 3): bounded direct run for the queue-bypassing mana modes —
            // see directManaTriggerDepth above. Past the cap, end the game the way the two
            // existing loop guards do and for the same reason (CR 104.4b, the game cannot
            // meaningfully continue): an intentional draw, never a hang or a thread death.
            if (directManaTriggerDepth >= DIRECT_MANA_TRIGGER_DEPTH_CAP) {
                for (final Player p : game.getPlayers()) {
                    p.intentionalDraw("Game drawn: mana triggers kept triggering each other (loop guard)");
                }
                game.setGameOver(GameEndReason.Draw);
                return;
            }
            directManaTriggerDepth++;
            try {
                runWaitingTrigger(new TriggerWaiting(mode, runParams));
            } finally {
                directManaTriggerDepth--;
            }
        } else {
            runWaitingTrigger(new TriggerWaiting(mode, runParams));
        }
    }

    private void runStateTrigger(final Map<AbilityKey, Object> runParams) {
        final TriggerWaiting wt = new TriggerWaiting(TriggerType.Always, runParams);
        for (final Trigger t: Lists.newArrayList(activeTriggers)) {
            if (canRunTrigger(t, wt)) {
                runSingleTrigger(t, wt, null);
            }
        }
    }

    public final boolean runWaitingTriggers() {
        if (waitingTriggers.isEmpty()) {
            return false;
        }
        final List<TriggerWaiting> waiting = new ArrayList<>(waitingTriggers);
        waitingTriggers.clear();

        boolean haveWaiting = false;
        for (final TriggerWaiting wt : waiting) {
            haveWaiting |= runWaitingTrigger(wt);
        }

        return haveWaiting;
    }

    /**
     * moxgate 0025 (part 4, br-20261021-pre-war-formalwear-cloud-double-trigger). CR 603.2 / 603.2d: a trigger
     * "triggers" when its event happens, and "an additional time" from a doubler (Panharmonicon, Cloud, Yarok,
     * Drivnod, Teysa, Isshin, Roaming Throne) is decided by the game as it stands THEN. Upstream parks the event in
     * waitingTriggers while the stack is frozen (an effect is resolving) and asked the doublers only when the
     * queue ran, i.e. AFTER the rest of the resolution: Pre-War Formalwear returns Cloud and then attaches to it,
     * so Cloud's enters trigger (Cloud was not equipped when it entered) was doubled by Cloud's own "as long as
     * Cloud is equipped" static. The count is therefore taken here, at event time, for every active trigger of the
     * mode, and read back by runWaitingTrigger. A doubler that left before the queue ran still doubles; one that
     * arrived after the event does not. Costs nothing unless a doubler is on the battlefield (or in the last-known
     * battlefield an event looks back at): the map then only holds zeroes.
     */
    private void captureDoublerCounts(final TriggerWaiting wt) {
        final TriggerType mode = wt.getMode();
        final Map<AbilityKey, Object> runParams = wt.getParams();
        final boolean any = hasDoubler(game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES))
                || (runParams.get(AbilityKey.LastStateBattlefield) instanceof CardCollectionView lki && hasDoubler(lki))
                || hasDoubler(game.getLastStateBattlefield());
        final Map<Trigger, Integer> counts = new HashMap<>();
        for (final Trigger t : activeTriggers) {
            if (t.getMode() == mode) {
                if (!any) {
                    counts.put(t, 0);
                    continue;
                }
                // The check runs for triggers canRunTrigger may still reject; Panharmonicon dereferences the host's
                // zone, so a zoneless host or any engine error means "no stored count" (the live answer is used).
                if (t.getHostCard() == null || t.getHostCard().getZone() == null) {
                    continue;
                }
                try {
                    counts.put(t, StaticAbilityPanharmonicon.handlePanharmonicon(game, t, runParams));
                } catch (final RuntimeException e) {
                    // leave it out of the map
                }
            }
        }
        waitingDoublerCounts.put(wt, counts);
    }

    private static boolean hasDoubler(final CardCollectionView cards) {
        if (cards == null) {
            return false;
        }
        for (final Card c : cards) {
            for (final StaticAbility stAb : c.getStaticAbilities()) {
                if (stAb.checkMode(StaticAbilityMode.Panharmonicon)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** The event-time count for {@code t}, or null (a direct run, a trigger not active at the event, or an activation
     *  limit that depends on the activations so far) when the caller has to take the live answer. */
    private static Integer eventTimeDoublerCount(final Map<Trigger, Integer> atEvent, final Trigger t) {
        if (atEvent != null && !t.hasParam("ActivationLimit") && !t.hasParam("GameActivationLimit")) {
            return atEvent.get(t);
        }
        return null;
    }

    private int doublerCount(final Map<Trigger, Integer> atEvent, final Trigger t, final Map<AbilityKey, Object> runParams) {
        final Integer n = eventTimeDoublerCount(atEvent, t);
        return n != null ? n : StaticAbilityPanharmonicon.handlePanharmonicon(game, t, runParams);
    }

    private boolean runWaitingTrigger(final TriggerWaiting wt) {
        final Map<Trigger, Integer> doublersAtEvent = waitingDoublerCounts.remove(wt);
        final Player playerAP = game.getPhaseHandler().getPlayerTurn();
        if (playerAP == null) {
            // This should only happen outside of games, so it's safe to abort.
            return false;
        }

        final Map<AbilityKey, Object> runParams = wt.getParams();
        // Copy triggers here, so things can be modified just in case
        final List<Trigger> delayedTriggersWorkingCopy = new ArrayList<>(delayedTriggers);
        boolean checkStatics = false;

        // moxgate 0025 (part 5, br-20261121-faerie-artisans-exiled-token-from-previous-life): a Static trigger of an event that
        // was COLLECTED (held while the stack was frozen, then collectTriggerForWaiting at the next resetActiveTriggers) runs from
        // that collection, like the non-static ones below. Upstream looked only at the live activeTriggers, and the reset that
        // follows a resolution drops every leaves-the-battlefield trigger whose host is no longer where its TriggerZones say
        // (the dying card is in the graveyard), so a Static "Origin$ Battlefield" cleanup (ClearRemembered / ClearImprinted)
        // never ran for a permanent that left during any effect's resolution (destroy, exile, sacrifice, bounce). The new
        // object (CR 400.7) then inherited the old one's remembered / imprinted list through CardCopyService.copyCard and a
        // reanimated Faerie Artisans exiled the token its previous life made. The collection already passed canRunTrigger.
        final boolean wasCollected = wt.getTriggers() != null;
        for (final Trigger t : Lists.newArrayList(wasCollected ? wt.getTriggers() : activeTriggers)) {
            if (t.isStatic() && (wasCollected || canRunTrigger(t, wt))) {
                int trigAmt = 1 + doublerCount(doublersAtEvent, t, runParams);
                for (int i = 0; i < trigAmt; ++i) {
                    runSingleTrigger(t, wt, null);
                }
                checkStatics = true;
            }
        }

        if (runParams.containsKey(AbilityKey.Destination)) {
            // Check static abilities when a card enters the battlefield
            if (runParams.get(AbilityKey.Destination) instanceof String) {
                final String type = (String) runParams.get(AbilityKey.Destination);
                checkStatics |= type.equals("Battlefield");
            } else {
                final ZoneType zone = (ZoneType) runParams.get(AbilityKey.Destination);
                if (zone != null) {
                    checkStatics |= zone.equals(ZoneType.Battlefield);
                }
            }
        }

        final Iterable<Trigger> triggers = wasCollected ? wt.getTriggers() : activeTriggers;

        // the trigger will be ordered later in MagicStack
        for (final Trigger t : triggers) {
            if (!t.isStatic() && (wasCollected || canRunTrigger(t, wt))) {
                // moxgate 0025 (part 4): the count taken when the event HAPPENED (captureDoublerCounts) wins over the one
                // taken at collection or now, which a later effect of the same resolution can have changed (Pre-War
                // Formalwear equipping Cloud after Cloud entered). Without one (a direct run, an activation-limited
                // trigger): collected ones already know how often they trigger, it can't change until they are put on the stack
                final Integer atEvent = eventTimeDoublerCount(doublersAtEvent, t);
                int additional = atEvent != null ? atEvent
                        : wasCollected ? wt.getAdditionalTriggers(t) : StaticAbilityPanharmonicon.countPanharmonicon(game, t, runParams);
                int trigAmt = t.limitByActivations(1 + additional);
                for (int i = 0; i < trigAmt; ++i) {
                    runSingleTrigger(t, wt, wt.getController(t));
                }
                checkStatics = true;
            }
        }

        for (final Trigger deltrig : delayedTriggersWorkingCopy) {
            if (isTriggerActive(deltrig) && canRunTrigger(deltrig, wt)) {
                delayedTriggers.remove(deltrig);
                runSingleTrigger(deltrig, wt, null);
            }
        }

        return checkStatics;
    }

    public void clearWaitingTriggers() {
        waitingTriggers.clear();
        waitingDoublerCounts.clear();
    }

    private boolean isTriggerActive(final Trigger regtrig) {
        if (!regtrig.phasesCheck(game)) {
            return false; // It's not the right phase to go off.
        }

        if (regtrig.isSuppressed()) {
            return false; // Trigger removed by effect
        }

        if (TriggerType.Always.equals(regtrig.getMode()) && game.getStack().hasStateTrigger(regtrig.getId())) {
            return false; // State triggers that are already on the stack
            // don't trigger again.
        }

        // do not check delayed
        if (regtrig.getSpawningAbility() == null && !regtrig.zonesCheck(game.getZoneOf(regtrig.getHostCard()))) {
            return false; // Host card isn't where it needs to be.
        }

        for (Trigger t : this.activeTriggers) {
            // If an ID that matches this ID is already active, don't add it
            if (regtrig.getId() == t.getId()) {
                // Moxgate: the drop itself is CORRECT (a genuine double-register must not stack
                // twice) but it used to be entirely silent, and that silence is what made this
                // expensive to find. Ids were minted off a process-global counter that
                // Match.prepareAllZones rewound on every match start, so a game starting in
                // another thread could hand a LIVE game a duplicate id; the trigger vanished on
                // this line with no log row, no error and no telemetry, and stayed dead for the
                // rest of that game while its siblings on the same card kept firing.
                // The counter is monotonic and atomic now (see Trigger.maxId), so reaching this
                // line at all means either a real double-register or that the counter has
                // regressed. Say so: the next occurrence should cost one log search rather than
                // an investigation. System.err matches this file's own precedent for engine-level
                // warnings (see the missing-SVar warning in runSingleTriggerInternal).
                // moxgate 0025: stay quiet when the holder is the SAME trigger. CardZoneTable
                // re-registers the LKI copy of every permanent in lastStateBattlefield, survivors
                // included, and an LKI copy keeps its id, so a surviving Blood Artist/Failed
                // Conversion meets its own live registration on every zone-change batch. That
                // drop is inert (the live one keeps firing) and was hundreds of false rows a game.
                if (!isSameTrigger(regtrig, t)) {
                    System.err.println("Warning: trigger id collision, dropping " + regtrig
                            + " on " + regtrig.getHostCard()
                            + " because active trigger " + t + " on " + t.getHostCard()
                            + " already holds id " + regtrig.getId()
                            + ". It will not fire again this game.");
                }
                return false;
            }
        }

        return true;
    }

    // moxgate 0025: the same ability on the same permanent (itself, or an LKI copy of it). A
    // sibling trigger or another copy of the card holding the id is a real collision.
    private static boolean isSameTrigger(final Trigger a, final Trigger b) {
        if (a == b) {
            return true;
        }
        final Card ha = a.getHostCard();
        final Card hb = b.getHostCard();
        return ha != null && hb != null && ha.getId() == hb.getId()
                && a.getOriginalMapParams().equals(b.getOriginalMapParams());
    }

    private boolean canRunTrigger(final Trigger regtrig, final TriggerWaiting wt) {
        if (regtrig.getMode() != wt.getMode()) {
            return false; // Not the right mode.
        }
        final Map<AbilityKey, Object> runParams = wt.getParams();

        if (regtrig.isSuppressed()) {
            return false; // Trigger removed by effect
        }

        /* this trigger can only be activated once per turn, verify it hasn't already run */
        if (regtrig.limitByActivations(1) == 0) {
            return false;
        }

        if (!regtrig.checkWith(wt, () -> regtrig.requirementsCheck(game)
                && regtrig.meetsRequirementsOnTriggeredObjects(game, runParams) && regtrig.performTest(runParams))) {
            return false;
        }

        if (TriggerType.Always.equals(regtrig.getMode()) && game.getStack().hasStateTrigger(regtrig.getId())) {
            return false; // State triggers that are already on the stack
            // don't trigger again.
        }

        // check if any static abilities are disabling the trigger (Torpor Orb and the like)
        if (!regtrig.isStatic()) {
            final Card disabler = StaticAbilityDisableTriggers.disabledBy(game, regtrig, runParams);
            if (disabler != null) {
                noteSuppressed(regtrig, disabler, wt.getMode(), runParams);
                return false;
            }
        }

        return true;
    }

    /** The run whose suppressions {@link #suppressionNoted} lists (identity of its params). */
    private Map<AbilityKey, Object> suppressionRun;
    private final Set<Long> suppressionNoted = new HashSet<>();

    /**
     * moxgate patch 0025 (Forge Truth E4): a trigger a static ability switched off (Hushbringer,
     * Torpor Orb, Elesh Norn) used to leave no trace, so the card read as broken. Say so, as an
     * event whose facts name the trigger's source and the suppressing card. At most one row per
     * (source, suppressor) per run; never for state triggers ({@code Always} is re-evaluated at
     * every state check) and never for a face-down card on either side (the sentence would name it).
     */
    private void noteSuppressed(final Trigger regtrig, final Card disabler, final TriggerType mode,
            final Map<AbilityKey, Object> runParams) {
        final Card host = regtrig.getHostCard();
        if (host == null || mode == TriggerType.Always || host.isFaceDown() || disabler.isFaceDown()
                || host.getName() == null || host.getName().isEmpty()
                || disabler.getName() == null || disabler.getName().isEmpty()) {
            return;
        }
        if (suppressionRun != runParams) {
            suppressionRun = runParams;
            suppressionNoted.clear();
        }
        if (!suppressionNoted.add(((long) host.getId() << 32) | (disabler.getId() & 0xffffffffL))) {
            return;
        }
        final EventFacts facts = EventFacts.of("suppressed").object(host.getView()).cause(disabler.getView())
                .player(host.getController() == null ? null : host.getController().getView())
                .mode(mode.name());
        game.fireEvent(new GameEventAddLog(GameLogEntryType.INFORMATION,
                host.getName() + "'s trigger didn't happen (" + disabler.getName() + ")", facts));
    }

    private void runSingleTrigger(final Trigger regtrig, final TriggerWaiting wt, Player controller) {
        if (controller == null) {
            controller = regtrig.getHostCard().getController();
        }
        final Map<AbilityKey, Object> runParams = wt.getParams();
        // If the runParams contains MergedCards, it is called from GameAction.changeZone()
        if (runParams.get(AbilityKey.MergedCards) != null) {
            // Check if the trigger cares the origin is from battlefield
            Card original = (Card) runParams.get(AbilityKey.Card);
            CardCollection mergedCards = (CardCollection) runParams.get(AbilityKey.MergedCards);
            mergedCards.set(mergedCards.indexOf(original), original);
            Map<AbilityKey, Object> newParams = AbilityKey.newMap(runParams);
            if ("Battlefield".equals(regtrig.getParam("Origin"))) {
                // If yes, only trigger once
                newParams.put(AbilityKey.Card, mergedCards);
                runSingleTriggerInternal(regtrig, newParams, regtrig.buildTriggeringObjects(newParams), controller);
            } else {
                // Else, trigger for each merged components
                for (final Card c : mergedCards) {
                    newParams.put(AbilityKey.Card, c);
                    runSingleTriggerInternal(regtrig, newParams, regtrig.buildTriggeringObjects(newParams), controller);
                }
            }
        } else {
            runSingleTriggerInternal(regtrig, runParams, wt.getTriggeringObjects(regtrig), controller);
        }
    }

    // Checks if the conditions are right for a single trigger to go off, and
    // runs it if so.
    // Return true if the trigger went off, false otherwise.
    private void runSingleTriggerInternal(final Trigger regtrig, final Map<AbilityKey, Object> runParams, final Map<AbilityKey, Object> triggeringObjects, Player controller) {
        // All tests passed, execute ability.

        adjustUndoStack(regtrig, runParams);

        Card host = regtrig.getHostCard();
        SpellAbility sa = regtrig.getOverridingAbility();
        if (sa == null) {
            if (!regtrig.hasParam("Execute")) {
                sa = new SpellAbility.EmptySa(host);
            } else {
                String name = regtrig.getParam("Execute");
                if (!host.getCurrentState().hasSVar(name)) {
                    System.err.println("Warning: tried to run a trigger for card " + host + " referencing a SVar " + name + " not present on the current state " + host.getCurrentState() + ". Aborting trigger execution to prevent a crash.");
                    return;
                }

                sa = AbilityFactory.getAbility(host, name);
                // need to set as Overriding Ability so it can be copied better
                regtrig.setOverridingAbility(sa);
            }
            sa.setActivatingPlayer(controller);

            if (regtrig.isIntrinsic()) {
                sa.setIntrinsic(true);
                sa.changeText();
            }
        } else {
            if (regtrig.getSpawningAbility() != null) {
                controller = regtrig.getSpawningAbility().getActivatingPlayer();
            }
            // need to copy the SA because of TriggeringObjects
            sa = sa.copy(host, controller, false, true);
        }

        sa.setTrigger(regtrig);
        sa.setTriggeringObjects(triggeringObjects);

        if (regtrig.hasParam("TriggerController")) {
            Player p = AbilityUtils.getDefinedPlayers(host, regtrig.getParam("TriggerController"), sa).get(0);
            sa.setActivatingPlayer(p);
        }

        // moxgate 0025 (part 6, br-20261128-8s9ogj): a Command-zone Effect outlives its owner's loss (Game.onPlayerLost
        // hands it to the next player), but "TriggerController$ TriggeredCardController" on its leave trigger names the
        // card that left, whose controller is the player who just lost; the check below then dropped the trigger and
        // "until Oubliette leaves the battlefield" never ended (CR 800.4a). The heir runs it instead.
        if (!sa.getActivatingPlayer().isInGame() && host.getEffectSource() != null && !host.isEmblem()
                && host.isInZone(ZoneType.Command)) {
            final Player heir = game.getNextPlayerStillInGame(sa.getActivatingPlayer());
            if (heir != null && heir.isInGame()) {
                sa.setActivatingPlayer(heir);
            }
        }

        if (!sa.getActivatingPlayer().isInGame()) {
            return;
        }

        sa.setStackDescription(sa.toString());

        Player decider = null;
        boolean isMandatory = false;
        if (regtrig.hasParam("OptionalDecider")) {
            sa.setOptionalTrigger(true);
            decider = AbilityUtils.getDefinedPlayers(host, regtrig.getParam("OptionalDecider"), sa).get(0);
        }
        else if (sa instanceof AbilitySub || !sa.hasParam("Cost") || (sa.getPayCosts() != null && sa.getPayCosts().isMandatory()) || sa.getParam("Cost").equals("0")) {
            isMandatory = true;
        } else { // triggers with a cost can't be mandatory
            sa.setOptionalTrigger(true);
            decider = sa.getActivatingPlayer();
        }

        final WrappedAbility wrapperAbility = new WrappedAbility(regtrig, sa, decider);
        //wrapperAbility.setDescription(wrapperAbility.getStackDescription());
        //wrapperAbility.setDescription(wrapperAbility.toUnsuppressedString());

        if (regtrig.isStatic()) {
            if (wrapperAbility.getActivatingPlayer().getController().playTrigger(host, wrapperAbility, isMandatory)) {
                final Map<AbilityKey, Object> staticParams = AbilityKey.mapFromCard(host);
                staticParams.put(AbilityKey.SpellAbility, sa);
                game.getTriggerHandler().runTrigger(TriggerType.AbilityResolves, staticParams, false);
            }
        } else {
            game.getStack().addSimultaneousStackEntry(wrapperAbility);
            game.getTriggerHandler().runTrigger(TriggerType.AbilityTriggered, TriggerAbilityTriggered.getRunParams(regtrig, wrapperAbility, runParams), false);
        }

        regtrig.triggerRun();

        boolean removeBoon = host.isBoon();
        if (regtrig.hasParam("BoonAmount")) {
            int x = AbilityUtils.calculateAmount(host, regtrig.getParam("BoonAmount"), wrapperAbility);
            int y = host.getAbilityActivatedThisGame(regtrig.getOverridingAbility());
            if (y < x) removeBoon = false;
        }
        if (regtrig.hasParam("OneOff") && host.isImmutable() || removeBoon) {
            host.getController().getZone(ZoneType.Command).remove(host);
        }
    }

    private void adjustUndoStack(Trigger regtrig, Map<AbilityKey, Object> runParams) {
        if (regtrig.getMode() == TriggerType.TapsForMana || regtrig.getMode() == TriggerType.ManaAdded) {
            final SpellAbility abMana = (SpellAbility) runParams.get(AbilityKey.AbilityMana);
            if (null != abMana && null != abMana.getManaPart()) {
                abMana.setUndoable(false);
            }
        }
        else if (regtrig.getMode() == TriggerType.AbilityCast || regtrig instanceof TriggerAbilityResolves) {
            final SpellAbility abMana = (SpellAbility) runParams.get(AbilityKey.SpellAbility);
            if (null != abMana && null != abMana.getManaPart()) {
                abMana.setUndoable(false);
            }
        }
        else if (regtrig.getMode() == TriggerType.Taps || regtrig.getMode() == TriggerType.Untaps) {
            final Card c = (Card) runParams.get(AbilityKey.Card);
            for (SpellAbility sa : game.getStack().filterUndoStackByHost(c)) {
                sa.setUndoable(false);
            }
        }  
        else if (regtrig.getMode() == TriggerType.TapAll) {
            final Iterable<Card> cards = (Iterable<Card>) runParams.get(AbilityKey.Cards);
            for (Card c : cards) {
                for (SpellAbility sa : game.getStack().filterUndoStackByHost(c)) {
                    sa.setUndoable(false);
                }
            }
        }
        else if (regtrig.getMode() == TriggerType.UntapAll) {
            final Map<Player, CardCollection> map = (Map<Player, CardCollection>) runParams.get(AbilityKey.Map);
            for (Card c : Iterables.concat(map.values())) {
                for (SpellAbility sa : game.getStack().filterUndoStackByHost(c)) {
                    sa.setUndoable(false);
                }
            }
        } 
    }

    public List<Trigger> getActiveTrigger(final TriggerType mode, final Map<AbilityKey, Object> runParams) {
        return getActiveTrigger(new TriggerWaiting(mode, runParams));
    }
    private List<Trigger> getActiveTrigger(final TriggerWaiting wt) {
        List<Trigger> trigger = Lists.newArrayList();
        for (final Trigger t : activeTriggers) {
            if (canRunTrigger(t, wt)) {
                trigger.add(t);
            }
        }
        return trigger;
    }

    public void onPlayerLost(Player p) {
        // CR 800.4d trigger controller lost game
        // getSpawningAbility() is nullable, and this codebase knows it: EVERY other read of the
        // field is null-guarded (isTriggerActive:370, runSingleTriggerInternal:484,
        // CardTraitBase:216, StaticAbilityPanharmonicon:35, StaticAbilityDisableTriggers:50,
        // AbilityUtils:1648/3921), and AbilityManaPart.addTriggersWhenSpent registers a delayed
        // trigger while setting the field only "if (getSourceSA() != null)". This one read was
        // not, so a single null-spawning delayed trigger killed the game thread out of
        // GameAction.checkGameOverCondition -- at the exact moment the game ended.
        // A trigger with no spawning ability names no controller, so CR 800.4d cannot apply to it
        // and it is KEPT. Dropping it instead would trade a crash for a silently changed rules
        // answer.
        delayedTriggers.removeIf(t -> t.getSpawningAbility() != null
                && p.equals(t.getSpawningAbility().getActivatingPlayer()));
        // run all ChangesZone
        runWaitingTriggers();
    }
}
