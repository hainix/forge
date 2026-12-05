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
package forge.game.combat;

import com.google.common.collect.Lists;
import forge.card.mana.ManaCost;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.RefusalReasonSink;
import forge.game.ability.AbilityKey;
import forge.game.card.*;
import forge.game.cost.Cost;
import forge.game.cost.CostPart;
import forge.game.keyword.KeywordInterface;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityBlockRestrict;
import forge.game.staticability.StaticAbilityCantAttackBlock;
import forge.game.staticability.StaticAbilityMustBlock;
import forge.game.trigger.TriggerType;
import forge.game.zone.ZoneType;
import forge.util.TextUtil;
import forge.util.collect.FCollection;
import forge.util.collect.FCollectionView;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * <p>
 * Static class containing utility methods related to combat.
 * </p>
 *
 * @author Forge
 * @version $Id$
 */
public class CombatUtil {

    public static FCollectionView<GameEntity> getAllPossibleDefenders(final Player playerWhoAttacks) {
        // Opponents, opposing planeswalkers, and any battle you don't protect
        final FCollection<GameEntity> defenders = new FCollection<>();
        for (final Player defender : playerWhoAttacks.getOpponents()) {
            defenders.add(defender);
            defenders.addAll(defender.getPlaneswalkersInPlay());
        }

        // Relevant battles (protected by the attacking player's opponents)
        final Game game = playerWhoAttacks.getGame();
        final CardCollection battles = CardLists.filter(game.getCardsIn(ZoneType.Battlefield), CardPredicates.BATTLES);
        for (Card battle : battles) {
            // moxgate: getProtectingPlayer() is null-by-design until something actually protects
            // the battle (e.g. a restored snapshot that has not yet re-linked it). A battle with
            // no protecting player is simply not a possible defender for anyone yet -- skip it
            // rather than throwing, matching the null tolerance this method already has for
            // getDefenderPlayerByAttacker below.
            final Player protectingPlayer = battle.getProtectingPlayer();
            if (protectingPlayer != null && protectingPlayer.isOpponentOf(playerWhoAttacks)) {
                defenders.add(battle);
            }
        }

        return defenders;
    }

    // ////////////////////////////////////
    // ////////// ATTACK METHODS //////////
    // ////////////////////////////////////

    public static boolean validateAttackers(final Combat combat) {
        final AttackConstraints constraints = combat.getAttackConstraints();
        final int myViolations = constraints.countViolations(combat.getAttackersAndDefenders());
        if (myViolations == -1) {
            return recordAttackRefusal(constraints, "restriction", combat.getAttackersAndDefenders());
        }
        final Pair<Map<Card, GameEntity>, Integer> bestAttack = constraints.getLegalAttackers();
        return myViolations <= bestAttack.getRight() || recordAttackRefusal(constraints, "requirement", combat.getAttackersAndDefenders());
    }

    /**
     * Moxgate (RefusalReasonSink): why a declared attack failed {@link #validateAttackers}. The
     * primary reason is {@code attackInvalid} (kind restriction = the declaration breaks a limit,
     * requirement = it leaves a requirement unmet); the statics the constraints were built from
     * follow: {@code attackRestrict} (an AttackRestrict static that limits how many may attack) and
     * {@code attackRequirement} (an AttackRequirement static coupling creatures), and per-creature
     * {@code attackerRestricted}. Always false; records nothing without an open sink.
     */
    private static boolean recordAttackRefusal(final AttackConstraints constraints, final String kind,
            final Map<Card, GameEntity> declared) {
        if (!RefusalReasonSink.active()) {
            return false;
        }
        RefusalReasonSink.note("attackInvalid", null, null, "kind", kind);
        final Integer max = constraints.getGlobalRestrictions().getMax();
        for (final StaticAbility st : constraints.getGlobalRestrictions().getRestrictingStatics()) {
            RefusalReasonSink.note("attackRestrict", st.getHostCard(), st, "max", String.valueOf(max));
        }
        if ("requirement".equals(kind)) {
            // moxgate 0085: the requirements this declaration leaves unmet and what puts them there: goad (via=goad, the
            // creature), a MustAttack static (via=mustAttack), a PlayerMustAttack static (via=player); one note per static
            final java.util.Set<Integer> named = new java.util.HashSet<>();
            for (final Card c : constraints.getUnmetRequirers(declared)) {
                if (c.isGoaded()) {
                    RefusalReasonSink.note("attackRequirement", c, null, "via", "goad");
                }
                for (final StaticAbility st : constraints.getRequirements().get(c).getMustAttackStatics()) {
                    if (named.add(st.getId())) {
                        RefusalReasonSink.note("attackRequirement", st.getHostCard(), st, "via", "mustAttack", "attacker",
                                String.valueOf(c.getId()));
                    }
                }
            }
            for (final StaticAbility st : constraints.getUnmetPlayerRequirements(declared)) {
                RefusalReasonSink.note("attackRequirement", st.getHostCard(), st, "via", "player");
            }
        }
        final java.util.Set<Integer> seen = new java.util.HashSet<>();
        for (final Map.Entry<Card, AttackRequirement> en : constraints.getRequirements().entrySet()) {
            for (final StaticAbility st : en.getValue().getCausesToAttack().values()) {
                if (seen.add(st.getId())) {
                    RefusalReasonSink.note("attackRequirement", st.getHostCard(), st, "attacker",
                            String.valueOf(en.getKey().getId()));
                }
            }
        }
        for (final Map.Entry<Card, AttackRestriction> en : constraints.getRestrictions().entrySet()) {
            for (final AttackRestrictionType t : en.getValue().getTypes()) {
                RefusalReasonSink.note("attackerRestricted", en.getKey(), null, "type", t.name());
            }
        }
        return false;
    }

    /**
     * Check if attacker could attack without violating any constraints.
     */
    public static boolean couldAttackButNotAttacking(Combat combat, final Card attacker) {
        // If the player didn't declare attackers, combat here will be null
        if (combat == null) {
            combat = new Combat(attacker.getController());
        } else if (combat.isAttacking(attacker)) {
            return false;
        }

        final AttackConstraints constraints = combat.getAttackConstraints();
        final Pair<Map<Card, GameEntity>, Integer> bestAttack = constraints.getLegalAttackers();
        final Map<Card, GameEntity> attackers = new HashMap<>(combat.getAttackersAndDefenders());
        final Game game = attacker.getGame();

        return getAllPossibleDefenders(attacker.getController()).anyMatch(defender -> {
            if (!canAttack(attacker, defender) || getAttackCost(game, attacker, defender) != null) {
                return false;
            }
            attackers.put(attacker, defender);
            final int myViolations = constraints.countViolations(attackers);
            if (myViolations == -1) {
                return false;
            }
            return myViolations <= bestAttack.getRight();
        });
    }

    /**
     * <p>
     * Check whether a player should be given the chance to attack this combat.
     * </p>
     *
     * @param p
     *            a {@link Player}.
     * @return {@code true} if and only if the player controls any creatures and
     *         has any opponents or planeswalkers controlled by opponents to
     *         attack.
     */
    public static boolean canAttack(final Player p) {
        final CardCollection possibleAttackers = getPossibleAttackers(p);
        if (!possibleAttackers.isEmpty()) {
            return true;
        }
        // moxgate 2HG stage 2 (CR 805.10a): the active team attacks as one group, so any head with a creature to send
        // gives the team a combat to declare
        if (p.getGame().getRules().isSharedTeamTurns() && p.getTeam() >= 0) {
            for (final Player mate : p.getTeamMates(false)) {
                if (!getPossibleAttackers(mate).isEmpty()) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Obtain a {@link CardCollection} of all creatures a {@link Player}
     * controls that could attack any possible defending {@link GameEntity}.
     * Note that this only performs primitive checks (see
     * {@link #canAttack(Card)}).
     *
     * @param p
     *            the attacking {@link Player}.
     * @return a {@link CardCollection}.
     */
    public static CardCollection getPossibleAttackers(final Player p) {
        return CardLists.filter(p.getCreaturesInPlay(), CombatUtil::canAttack);
    }

    /**
     * Check whether a {@link Card} can attack any {@link GameEntity} that's legal for its controller to attack.
     * @param attacker
     *            the attacking {@link Card}.
     * @return a boolean.
     * @see #canAttack(Card, GameEntity)
     */
    public static boolean canAttack(final Card attacker) {
        return getAllPossibleDefenders(attacker.getController()).anyMatch(defender -> canAttack(attacker, defender));
    }

    /**
     * <p>
     * Check whether a {@link Card} is affected by any <i>attacking
     * restrictions</i>. This is <b>not</b> the case if all of the following are
     * true:
     * <ul>
     * <li>It's a creature.</li>
     * <li>It's untapped.</li>
     * <li>It's not phased out.</li>
     * <li>It's not summoning sick.</li>
     * <li>It has no abilities or keywords that prevent it from attacking.</li>
     * <li>It is not affected by any static abilities that prevent it from
     * attacking.</li>
     * </ul>
     * </p>
     * <p>
     * This method doesn't check effects related to other creatures attacking
     * </p>
     * <p>
     * Note that a creature affected by any attacking restrictions may never be
     * declared as an attacker.
     * </p>
     *
     * @param attacker
     *            the attacking {@link Card}.
     * @param defender
     *            the defending {@link GameEntity}.
     * @return a boolean.
     */
    public static boolean canAttack(final Card attacker, final GameEntity defender) {
        return canAttack(attacker, defender, false);
    }
    public static boolean canAttackNextTurn(final Card attacker, final GameEntity defender) {
        return canAttack(attacker, defender, true);
    }

    private static boolean canAttack(final Card attacker, final GameEntity defender, final boolean forNextTurn) {
        final Game game = attacker.getGame();

        if (attacker.isBattle()) {
            return RefusalReasonSink.no("cantAttack", attacker, "why", "battle");
        }

        // Basic checks (unless is for next turn)
        if (!forNextTurn) {
            if (!attacker.isCreature()) {
                return RefusalReasonSink.no("cantAttack", attacker, "why", "notCreature");
            }
            if (attacker.isTapped()) {
                return RefusalReasonSink.no("cantAttack", attacker, "why", "tapped");
            }
            if (attacker.isPhasedOut()) {
                return RefusalReasonSink.no("cantAttack", attacker, "why", "phasedOut");
            }
            if (isAttackerSick(attacker, defender)) {
                return RefusalReasonSink.no("cantAttack", attacker, "why", "summoningSick");
            }
            if (game.getPhaseHandler().getPhase().isAfter(PhaseType.COMBAT_DECLARE_ATTACKERS)) {
                return RefusalReasonSink.no("cantAttack", attacker, "why", "phase");
            }
        }

        // Goad logic
        // a goaded creature does need to attack a player which does not goaded her
        // or if not possible a planeswalker or a player which does goaded her
        if (attacker.isGoaded()) {
            final boolean goadedByDefender = defender instanceof Player && attacker.isGoadedBy((Player) defender);
            if (goadedByDefender || !(defender instanceof Player)) {
                for (GameEntity ge : getAllPossibleDefenders(attacker.getController())) {
                    if (!ge.equals(defender) && ge instanceof Player && !attacker.isGoadedBy((Player) ge) && canAttack(attacker, ge) && getAttackCost(game, attacker, ge) == null) {
                        // found a player which does not goad that creature
                        // without a cost, which nobody is required to pay (CR 508.1d)
                        return RefusalReasonSink.no("cantAttack", attacker, "why", "goaded");
                    }
                }
            }
        }

        // CantAttack static abilities
        if (StaticAbilityCantAttackBlock.cantAttack(attacker, defender)) {
            return false;
        }

        return true;
    }

    public static boolean isAttackerSick(final Card attacker, final GameEntity defender) {
        return !StaticAbilityCantAttackBlock.canAttackHaste(attacker, defender);
    }

    /**
     * <p>
     * checkPropagandaEffects.
     * </p>
     *
     * @param attacker
     *            a {@link forge.game.card.Card} object.
     */
    public static boolean checkPropagandaEffects(final Game game, final Card attacker, final Combat combat, final List<Card> attackersWithOptionalCost) {
        final Cost attackCost = getAttackCost(game, attacker,  combat.getDefenderByAttacker(attacker), attackersWithOptionalCost);
        if (attackCost == null) {
            return true;
        }

        // Not a great solution, but prevents a crash by passing a fake SA for Propaganda payments
        // If there's a better way of handling this somewhere deeper in the code, feel free to remove
        final SpellAbility fakeSA = new SpellAbility.EmptySa(attacker, attacker.getController());
        fakeSA.setCardState(attacker.getCurrentState());
        // need to set this for "CostContainsX" restriction
        fakeSA.setPayCosts(attackCost);
        // prevent recalculating X
        fakeSA.setSVar("X", "0");
        return attacker.getController().getController().payCombatCost(attacker, attackCost, fakeSA,
                "Pay additional cost to declare " + attacker + " an attacker");
    }

    public static Cost getAttackCost(final Game game, final Card attacker, final GameEntity defender) {
        return getAttackCost(game, attacker, defender, List.of());
    }
    /**
     * Get the cost that has to be paid for a creature to attack a certain
     * defender.
     *
     * @param game
     *            the {@link Game}.
     * @param attacker
     *            the attacking creature.
     * @param defender
     *            the defending {@link GameEntity}.
     * @return the {@link Cost} of attacking, or {@code null} if there is no
     *         cost.
     */
    public static Cost getAttackCost(final Game game, final Card attacker, final GameEntity defender, final List<Card> attackersWithOptionalCost) {
        final Cost attackCost = new Cost(ManaCost.ZERO, true);
        boolean hasCost = false;
        // Sort abilities to apply them in proper order
        for (final Card card : game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (final StaticAbility stAb : card.getStaticAbilities()) {
                final Cost additionalCost = stAb.getAttackCost(attacker, defender, attackersWithOptionalCost);
                if (null != additionalCost) {
                    attackCost.add(additionalCost);
                    hasCost = true;
                }
            }
        }

        if (!hasCost) {
            return null;
        }
        return attackCost;
    }

    public static CardCollection getOptionalAttackCostCreatures(final CardCollection attackers, Class<? extends CostPart> costType) {
        final CardCollection attackersWithCost = new CardCollection();
        for (final Card card : attackers) {
            for (final StaticAbility stAb : card.getStaticAbilities()) {
                if (stAb.hasAttackCost(card, costType)) {
                    attackersWithCost.add(card);
                }
            }
        }

        return attackersWithCost;
    }

    public static boolean payRequiredBlockCosts(Game game, Card blocker, Card attacker) {
        Cost blockCost = getBlockCost(game, blocker, attacker);
        if (blockCost == null) {
            return true;
        }

        SpellAbility fakeSA = new SpellAbility.EmptySa(blocker, blocker.getController());
        fakeSA.setCardState(blocker.getCurrentState());
        fakeSA.setPayCosts(blockCost);
        fakeSA.setSVar("X", "0");
        return blocker.getController().getController().payCombatCost(blocker, blockCost, fakeSA, "Pay cost to declare " + blocker + " a blocker. ");
    }

    public static Cost getBlockCost(Game game, Card blocker, Card attacker) {
        Cost blockCost = new Cost(ManaCost.ZERO, true);
        // Sort abilities to apply them in proper order
        boolean noCost = true;
        for (Card card : game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (final StaticAbility stAb : card.getStaticAbilities()) {
                Cost c1 = stAb.getBlockCost(blocker, attacker);
                if (c1 != null) {
                    blockCost.add(c1);
                    noCost = false;
                }
            }
        }

        if (noCost) {
            return null;
        }
        return blockCost;
    }

    /**
     * <p>
     * This method checks triggered effects of attacking creatures, right before
     * defending player declares blockers.
     * </p>
     * @param game
     *
     * @param c
     *            a {@link forge.game.card.Card} object.
     */
    public static void checkDeclaredAttacker(final Game game, final Card c, final Combat combat, boolean triggers) {
        final GameEntity defender = combat.getDefenderByAttacker(c);
        final List<Card> otherAttackers = combat.getAttackers();

        if (triggers) {
            final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
            runParams.put(AbilityKey.Attacker, c);
            otherAttackers.remove(c);
            runParams.put(AbilityKey.OtherAttackers, otherAttackers);
            runParams.put(AbilityKey.Attacked, defender);
            runParams.put(AbilityKey.DefendingPlayer, combat.getDefenderPlayerByAttacker(c));
            // only add defenders that were attacked
            final FCollection<GameEntity> defenders = new FCollection<>();
            for (GameEntity e : combat.getDefenders()) {
                if (!combat.getAttackersOf(e).isEmpty()) {
                    defenders.add(e);
                }
            }
            runParams.put(AbilityKey.Defenders, defenders);
            game.getTriggerHandler().runTrigger(TriggerType.Attacks, runParams, false);
        }

        c.getDamageHistory().setCreatureAttackedThisCombat(defender, otherAttackers.size());
        c.getDamageHistory().clearNotAttackedSinceLastUpkeepOf();
        c.getController().addCreaturesAttackedThisTurn(CardCopyService.getLKICopy(c), defender);
    }

    /**
     * Create a {@link AttackConstraints} mapping each {@link GameEntity}, for which an attack requirement
     * exists, to the number of requirements on attacking that entity. Absent
     * entries, including an empty map, indicate no requirements exist.
     *
     * @param combat
     *            a {@link Combat}.
     * @return a {@link AttackConstraints}.
     */
    public static AttackConstraints getAllRequirements(final Combat combat) {
        return new AttackConstraints(combat);
    }

    // ///////////////////////////////////
    // ////////// BLOCK METHODS //////////
    // ///////////////////////////////////

    // can the creature block given the combat state?
    /**
     * <p>
     * canBlock.
     * </p>
     *
     * @param blocker
     *            a {@link forge.game.card.Card} object.
     * @param combat
     *            a {@link forge.game.combat.Combat} object.
     * @return a boolean.
     */
    public static boolean canBlock(final Card blocker, final Combat combat) {
        if (blocker == null) {
            return false;
        }
        if (combat == null) {
            return canBlock(blocker);
        }

        if (!canBlockMoreCreatures(blocker, combat.getAttackersBlockedBy(blocker))) {
            return RefusalReasonSink.no("blockedMax", blocker);
        }

        CardCollection allOtherBlockers = combat.getAllBlockers();
        allOtherBlockers.remove(blocker);
        final int blockersFromOnePlayer = CardLists.count(allOtherBlockers, CardPredicates.isController(blocker.getController()));
        if (blockersFromOnePlayer >= StaticAbilityBlockRestrict.blockRestrictNum(blocker.getController())) {
            if (RefusalReasonSink.active()) {
                final StaticAbility binding = StaticAbilityBlockRestrict.bindingRestrict(blocker.getController());
                RefusalReasonSink.note("blockLimit", binding == null ? blocker : binding.getHostCard(), binding,
                        "blockers", String.valueOf(blockersFromOnePlayer));
            }
            return false;
        }

        return canBlock(blocker);
    }

    // can the creature block at all?
    /**
     * <p>
     * canBlock.
     * </p>
     *
     * @param blocker
     *            a {@link forge.game.card.Card} object.
     * @return a boolean.
     */
    public static boolean canBlock(final Card blocker) {
        return canBlock(blocker, false);
    }

    // can the creature block at all?
    /**
     * <p>
     * canBlock.
     * </p>
     *
     * @param blocker
     *            a {@link forge.game.card.Card} object.
     * @return a boolean.
     */
    public static boolean canBlock(final Card blocker, final boolean nextTurn) {
        if (blocker == null || !blocker.isCreature()) {
            return blocker != null && RefusalReasonSink.no("cantBlock", blocker, "why", "notCreature");
        }

        if (blocker.isBattle()) {
            return RefusalReasonSink.no("cantBlock", blocker, "why", "battle");
        }

        if (!nextTurn && blocker.isPhasedOut()) {
            return RefusalReasonSink.no("phasedOut", blocker);
        }

        if (!nextTurn && blocker.isTapped() && !StaticAbilityCantAttackBlock.canBlockTapped(blocker)) {
            return RefusalReasonSink.no("tapped", blocker);
        }

        if (blocker.hasKeyword("CARDNAME can't block.") || blocker.hasKeyword("CARDNAME can't attack or block.")) {
            return RefusalReasonSink.no("cantBlock", blocker, "why", "keyword");
        }
        if (StaticAbilityCantAttackBlock.cantBlock(blocker)) {
            return false;
        }

        boolean cantBlockAlone = blocker.hasKeyword("CARDNAME can't attack or block alone.") || blocker.hasKeyword("CARDNAME can't block alone.");
        if (!cantBlockAlone) {
            return true; // moxgate: don't build the controller's creature list for a card that can block alone
        }

        final Player ctrl = blocker.getController();
        final List<Card> list = new ArrayList<>(ctrl.getCreaturesInPlay());
        if (list.size() < 2 && blocker.getGame().getRules().isSharedTeamTurns() && ctrl.getTeam() >= 0) {
            // moxgate 2HG stage 3 (CR 805.10d): the defending team has one combined block, so another creature of the team counts
            for (final Player mate : ctrl.getTeamMates(false)) {
                list.addAll(mate.getCreaturesInPlay());
            }
        }
        return list.size() >= 2 || RefusalReasonSink.no("cantBlockAlone", blocker);
    }

    public static boolean canBlockMoreCreatures(final Card blocker, final CardCollectionView blockedBy) {
        if (blockedBy.isEmpty() || blocker.canBlockAny()) {
            return true;
        }
        int canBlockMore = blocker.canBlockAdditional();
        return canBlockMore >= blockedBy.size();
    }

    // can the attacker be blocked at all?
    /**
     * <p>
     * canBeBlocked.
     * </p>
     *
     * @param attacker
     *            a {@link forge.game.card.Card} object.
     * @param combat
     *            a {@link forge.game.combat.Combat} object.
     * @return a boolean.
     */
    public static boolean canBeBlocked(final Card attacker, final Combat combat, Player defendingPlayer) {
        if (attacker == null) {
            return true;
        }

        if (combat != null) {
            if (StaticAbilityCantAttackBlock.getMinMaxBlocker(attacker, defendingPlayer).getRight() == combat.getBlockers(attacker).size()) {
                return RefusalReasonSink.no("attackerFull", attacker);
            }

            // Rule 802.4a: A player can block only creatures attacking him/her or a planeswalker he/she controls
            // CR 805.10d: under shared team turns, creatures attacking any player of their team
            Player attacked = combat.getDefendingPlayerRelatedTo(attacker);
            if (attacked != null && !attacked.sharesTeamWith(defendingPlayer)) {
                return RefusalReasonSink.no("attacksOther", attacker);
            }
        }

        // Unblockable check
        if (StaticAbilityCantAttackBlock.cantBlockBy(attacker, null)) {
            return false;
        }

        return true;
    }

    /**
     * canBlockAtLeastOne.
     *
     * @param blocker
     *            the blocker
     * @param attackers
     *            the attackers
     * @return true, if one can be blocked
     */
    public static boolean canBlockAtLeastOne(final Card blocker, final Iterable<Card> attackers) {
        for (Card attacker : attackers) {
            if (canBlock(attacker, blocker)) {
                return true;
            }
        }
        return false;
    }

    /**
     * Can be blocked.
     *
     * @param attacker
     *            the attacker
     * @param blockers
     *            the blockers
     * @return true, if successful
     */
    public static boolean canBeBlocked(final Card attacker, final List<Card> blockers, final Combat combat) {
        int blocks = 0;
        for (final Card blocker : blockers) {
            if (canBlock(attacker, blocker)) {
                blocks++;
            }
        }

        return canAttackerBeBlockedWithAmount(attacker, blocks, combat);
    }

    public static List<Card> getPotentialBestBlockers(final Card attacker, final List<Card> blockers, final Combat combat) {
        List<Card> potentialBlockers = Lists.newArrayList();
        if (blockers.isEmpty() || attacker == null) {
            return potentialBlockers;
        }

        for (final Card blocker : blockers) {
            if (canBlock(attacker, blocker)) {
                potentialBlockers.add(blocker);
            }
        }

        int minBlockers = getMinNumBlockersForAttacker(attacker, blockers.get(0).getController());

        CardLists.sortByPowerDesc(potentialBlockers);

        List<Card> minBlockerList = Lists.newArrayList();
        for (int i = 0; i < minBlockers && i < potentialBlockers.size(); i++) {
            minBlockerList.add(potentialBlockers.get(i));
        }

        return minBlockerList;
    }

    // return all creatures that could help satisfy a blocking requirement without breaking another
    // TODO according to 509.1c, this should really check if the maximum possible is already fulfilled
    public static List<Card> findFreeBlockers(List<Card> defendersArmy, Combat combat) {
        final CardCollection freeBlockers = new CardCollection();
        for (Card blocker : defendersArmy) {
            if (canBlock(blocker) && !mustBlockAnAttacker(blocker, combat, null)) {
                CardCollection blockedAttackers = combat.getAttackersBlockedBy(blocker);
                boolean blockChange = blockedAttackers.isEmpty();
                for (Card attacker : blockedAttackers) {
                    // check if we could unblock something
                    List<Card> blockersReduced = combat.getBlockers(attacker);
                    blockersReduced.remove(blocker);
                    if (canBlockMoreCreatures(blocker, blockedAttackers) || canBeBlocked(attacker, blockersReduced, combat)) {
                        blockChange = true;
                        break;
                    }
                }
                if (blockChange) {
                    freeBlockers.add(blocker);
                }
            }
        }
        return freeBlockers;
    }

    // Has the human player chosen all mandatory blocks?
    /**
     * <p>
     * finishedMandatotyBlocks.
     * </p>
     *
     * @param combat
     *            a {@link forge.game.combat.Combat} object.
     * @return a boolean.
     */
    public static String validateBlocks(final Combat combat, final Player defending) {
        // moxgate: the many canBlock sub-questions below are not refusals of the declaration itself
        RefusalReasonSink.mute();
        try {
            return validateBlocksUnmuted(combat, defending);
        } finally {
            RefusalReasonSink.unmute();
        }
    }

    private static String validateBlocksUnmuted(final Combat combat, final Player defending) {
        final List<Card> defendersArmy = defending.getCreaturesInPlay();
        final List<Card> attackers = combat.getAttackers();
        final List<Card> blockers = CardLists.filterControlledBy(combat.getAllBlockers(), defending);
        final List<Card> freeBlockers = findFreeBlockers(defendersArmy, combat);

        // if a creature does not block but should, return false
        for (final Card blocker : defendersArmy) {
            if (!blocker.getMustBlockCards().isEmpty()) {
                final CardCollectionView blockedSoFar = combat.getAttackersBlockedBy(blocker);
                for (Card cardToBeBlocked : blocker.getMustBlockCards()) {
                    // If a creature can't block unless a player pays a cost, that player is not required to pay that cost
                    if (getBlockCost(blocker.getGame(), blocker, cardToBeBlocked) != null) {
                        continue;
                    }

                    int additionalBlockers = getMinNumBlockersForAttacker(cardToBeBlocked, defending) -1;
                    int potentialBlockers = 0;
                    // if the attacker can only be blocked with multiple creatures check if that's possible
                    for (int i = 0; i < additionalBlockers; i++) {
                        for (Card freeBlocker: new CardCollection(freeBlockers)) {
                            if (freeBlocker != blocker && canBlock(cardToBeBlocked, freeBlocker)) {
                                freeBlockers.remove(freeBlocker);
                                potentialBlockers++;
                            }
                        }
                    }
                    if (potentialBlockers >= additionalBlockers && !blockedSoFar.contains(cardToBeBlocked)
                            && (canBlockMoreCreatures(blocker, blockedSoFar) || freeBlockers.contains(blocker))
                            && combat.isAttacking(cardToBeBlocked) && canBlock(cardToBeBlocked, blocker)) {
                        RefusalReasonSink.forceNo("mustStillBlock", blocker, "attacker", String.valueOf(cardToBeBlocked.getId()));
                        return TextUtil.concatWithSpace(blocker.toString(), "must still block", TextUtil.addSuffix(cardToBeBlocked.toString(),"."));
                    }
                }
            }
            // lure effects
            if (mustBlockAnAttacker(blocker, combat, freeBlockers)) {
                RefusalReasonSink.forceNo("mustBlockAnAttacker", blocker);
                return TextUtil.concatWithSpace(blocker.toString(), "must block an attacker, but has not been assigned to block", blockers.contains(blocker) ? "the right ones." : "any.");
            }

            // "CARDNAME blocks each turn/combat if able."
            if (!blockers.contains(blocker) && StaticAbilityMustBlock.blocksEachCombatIfAble(blocker)) {
                for (final Card attacker : attackers) {
                    if (getBlockCost(blocker.getGame(), blocker, attacker) != null) {
                        continue;
                    }

                    if (canBlock(attacker, blocker, combat)) {
                        boolean must = true;
                        if (getMinNumBlockersForAttacker(attacker, defending) > 1) {
                            final List<Card> possibleBlockers = Lists.newArrayList(freeBlockers);
                            possibleBlockers.addAll(combat.getBlockers(attacker));
                            if (!canBeBlocked(attacker, possibleBlockers, combat)) {
                                must = false;
                            }
                        }
                        if (must) {
                            RefusalReasonSink.forceNo("mustBlockEachCombat", blocker);
                            return TextUtil.concatWithSpace(blocker.toString(), "must block each combat but was not assigned to block any attacker now.");
                        }
                    }
                }
            }
        }

        // CR 805.10d: a team declares one combined block, which the game checks once all its players have declared
        if (defending.getGame().getRules().hasSharedTeamTurns()) {
            return null;
        }
        return validateBlockRestrictions(combat, defending, blockers);
    }

    /** Checks the combined block of the defender's team, which must be legal as a whole once all its players have declared (CR 805.10d). */
    public static String validateTeamBlock(final Combat combat, final Player defender) {
        return validateBlockRestrictions(combat, defender, CardLists.filterControlledBy(combat.getAllBlockers(), defender.getSharedTeam()));
    }

    /** Checks the restrictions that depend on the other blockers and on the number of blockers per attacker. */
    public static String validateBlockRestrictions(final Combat combat, final Player defending, final List<Card> blockers) {
        // Creatures that aren't allowed to block unless certain restrictions are met.
        // moxgate 2HG stage 3 (CR 805.10d): our flag-driven path (GameRules.sharedTeamTurns). A defending team has ONE combined block
        // and its heads declare one after the other, so one head's declaration cannot be judged against the group; PhaseHandler
        // judges the team's whole block afterwards. (Upstream's variant-keyed path returns early in validateBlocks and judges via
        // validateTeamBlock; the variant is never applied here, so isSharedTeamTurns() is false on that path.)
        final boolean teamBlock = defending.getGame().getRules().isSharedTeamTurns() && defending.getTeam() >= 0;
        for (final Card blocker : (teamBlock ? new ArrayList<Card>() : blockers)) {
            boolean cantBlockAlone = blocker.hasKeyword("CARDNAME can't attack or block alone.") || blocker.hasKeyword("CARDNAME can't block alone.");
            if (blockers.size() < 2 && cantBlockAlone) {
                RefusalReasonSink.forceNo("cantBlockAlone", blocker);
                return TextUtil.concatWithSpace(blocker.toString(), "can't block alone.");
            } else if (blockers.size() < 3 && blocker.hasKeyword("CARDNAME can't block unless at least two other creatures block.")) {
                RefusalReasonSink.forceNo("cantBlockUnlessTwoOthers", blocker);
                return TextUtil.concatWithSpace(blocker.toString(), "can't block unless at least two other creatures block.");
            } else if (blocker.hasKeyword("CARDNAME can't block unless a creature with greater power also blocks.")) {
                boolean found = false;
                int power = blocker.getNetPower();
                // Note: This is O(n^2), but there shouldn't generally be many creatures with the above keyword.
                for (Card blocker2 : blockers) {
                    if (blocker2.getNetPower() > power) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    RefusalReasonSink.forceNo("cantBlockUnlessGreaterPower", blocker);
                    return TextUtil.concatWithSpace(blocker.toString(), "can't block unless a creature with greater power also blocks.");
                }
            }
        }

        final int maxBlockers = StaticAbilityBlockRestrict.blockRestrictNum(defending);
        if (blockers.size() > maxBlockers) {
            return TextUtil.concatWithSpace("No more than", String.valueOf(maxBlockers), "creatures can block each combat.");
        }

        for (final Card attacker : combat.getAttackers()) {
            int cntBlockers = combat.getBlockers(attacker).size();
            // don't accept blocker amount for attackers with keyword defining valid blockers amount
            if (cntBlockers > 0 && !canAttackerBeBlockedWithAmount(attacker, cntBlockers, combat))
                return TextUtil.concatWithSpace(attacker.toString(), "cannot be blocked with", String.valueOf(cntBlockers), "creatures you've assigned");
        }

        return null;
    }

    // moxgate: the lure test asks canBlock/canBeBlocked of other attackers; their "false" is not a
    // refusal of the pair being probed, so a RefusalReasonSink hears nothing from it.
    private static boolean mustBlockAnAttackerQuiet(final Card blocker, final Combat combat) {
        RefusalReasonSink.mute();
        try {
            return mustBlockAnAttacker(blocker, combat, null);
        } finally {
            RefusalReasonSink.unmute();
        }
    }

    // can the blocker block an attacker with a lure effect?
    /**
     * <p>
     * mustBlockAnAttacker.
     * </p>
     *
     * @param blocker
     *            a {@link forge.game.card.Card} object.
     * @param combat
     *            a {@link forge.game.combat.Combat} object.
     * @return a boolean.
     */
    public static boolean mustBlockAnAttacker(final Card blocker, final Combat combat, final List<Card> freeBlockers) {
        if (blocker == null || combat == null) {
            return false;
        }

        final CardCollectionView attackers = combat.getAttackers();

        final CardCollection requirementCards = new CardCollection();
        final Player defender = blocker.getController();
        for (final Card attacker : attackers) {
            // the lure check reads the attacker's own keywords; getBlockCost walks every card in the game
            if (attackerLureSatisfied(attacker, blocker, combat.getBlockers(attacker))) {
                continue;
            }

            if (getBlockCost(blocker.getGame(), blocker, attacker) != null) {
                continue;
            }

            if (canBeBlocked(attacker, combat, defender) && canBlock(attacker, blocker)) {
                boolean canBe = true;
                Player defendingPlayer = combat.getDefenderPlayerByAttacker(attacker);

                // moxgate: getDefenderPlayerByAttacker is null when the attacker's band resolves
                // through the combat LKI cache (a band absent from attackedByBands), which the AI's
                // predicted combats reach routinely. Without a defending player there is no creature
                // pool to test against, so the requirement simply cannot be established.
                if (defendingPlayer != null && getMinNumBlockersForAttacker(attacker, defendingPlayer) > 1) {
                    final List<Card> blockers = defendingPlayer.getCreaturesInPlay();
                    canBe = canBeBlocked(attacker, blockers, combat);
                }
                if (canBe) {
                    requirementCards.add(attacker);
                }
            }
        }

        for (final Card attacker : blocker.getMustBlockCards()) {
            if (getBlockCost(blocker.getGame(), blocker, attacker) != null) {
                continue;
            }

            if (canBeBlocked(attacker, combat, defender) && canBlock(attacker, blocker)
                    && combat.isAttacking(attacker)) {
                boolean canBe = true;
                Player defendingPlayer = combat.getDefenderPlayerByAttacker(attacker);

                // moxgate: same null defending player as the mustBlock loop above.
                if (defendingPlayer != null && getMinNumBlockersForAttacker(attacker, defendingPlayer) > 1) {
                    final List<Card> blockers = freeBlockers != null ? new CardCollection(freeBlockers) : defendingPlayer.getCreaturesInPlay();
                    // moxgate 0023: the creature told to block is itself one of the group the minimum asks for
                    // (stock took it OUT, so "must block" never reached a menace attacker with two creatures)
                    if (!blockers.contains(blocker)) {
                        blockers.add(blocker);
                    }
                    canBe = canBeBlocked(attacker, blockers, combat);
                }
                if (canBe) {
                    requirementCards.add(attacker);
                }
            }
        }

        if (requirementCards.isEmpty() || combat.getAttackersBlockedBy(blocker).containsAll(requirementCards)) {
            return false;
        }

        // a creature that can't block alone is not required to block if no other creature can block with it
        if ((blocker.hasKeyword("CARDNAME can't attack or block alone.") || blocker.hasKeyword("CARDNAME can't block alone."))
                && blocker.getController().getCreaturesInPlay().stream().noneMatch(c -> c != blocker && canBlockAtLeastOne(c, attackers))) {
            return false;
        }

        if (!canBlock(blocker, combat)) {
            // the maximum number of blockers is already reached by others
            if (combat.getAttackersBlockedBy(blocker).isEmpty()) {
                return false;
            }
            // the blocker can't block more but is he even part of another requirement?
            for (final Card attacker : attackers) {
                final boolean requirementSatisfied = attackerLureSatisfied(attacker, blocker, combat.getBlockers(attacker));
                final CardCollection reducedBlockers = combat.getBlockers(attacker);
                if (requirementSatisfied && reducedBlockers.contains(blocker)) {
                    reducedBlockers.remove(blocker);
                    if (!attackerLureSatisfied(attacker, blocker, reducedBlockers)) {
                        return false;
                    }
                }
            }
        }

        return Collections.disjoint(combat.getAttackersBlockedBy(blocker), requirementCards);
    }

    private static boolean attackerLureSatisfied(final Card attacker, final Card blocker, final CardCollection blockers) {
        if (attacker.hasStartOfKeyword("All creatures able to block CARDNAME do so.")
                || (attacker.hasStartOfKeyword("CARDNAME must be blocked if able.")
                        && blockers.isEmpty())
                || (attacker.hasStartOfKeyword("CARDNAME must be blocked by exactly one creature if able.")
                        && blockers.size() != 1)
                || (attacker.hasStartOfKeyword("CARDNAME must be blocked by two or more creatures if able.")
                        && blockers.size() < 2)) {
            return false;
        }

        // TODO replace with Hidden Keyword or Static Ability
        for (KeywordInterface inst : attacker.getKeywords()) {
            String keyword = inst.getOriginal();
            // MustBeBlockedBy <valid>
            if (keyword.startsWith("MustBeBlockedBy ")) {
                final String valid = keyword.substring("MustBeBlockedBy ".length());
                if (blocker.isValid(valid, null, null, null) &&
                        CardLists.getValidCardCount(blockers, valid, null, null, null) == 0) {
                    return false;
                }
            }
            // MustBeBlockedByAll:<valid>
            if (keyword.startsWith("MustBeBlockedByAll")) {
                final String valid = keyword.split(":")[1];
                if (blocker.isValid(valid, null, null, null)) {
                    return false;
                }
            }
        }

        return true;
    }

    // can a player block with one or more creatures at the moment?
    /**
     * <p>
     * canAttack.
     * </p>
     *
     * @param p
     *            a {@link forge.game.player} object.
     * @param combat
     *            a {@link forge.game.combat.Combat} object.
     * @return a boolean.
     */
    public static boolean canBlock(Player p, Combat combat) {
        List<Card> creatures = p.getCreaturesInPlay();
        if (creatures.isEmpty()) { return false; }

        List<Card> attackers = combat.getAttackers();
        if (attackers.isEmpty()) { return false; }

        for (Card c : creatures) {
            for (Card a : attackers) {
                if (canBlock(a, c, combat)) {
                    return true;
                }
            }
        }
        return false;
    }

    // can the blocker block the attacker given the combat state?
    /**
     * <p>
     * canBlock.
     * </p>
     *
     * @param attacker
     *            a {@link forge.game.card.Card} object.
     * @param blocker
     *            a {@link forge.game.card.Card} object.
     * @param combat
     *            a {@link forge.game.combat.Combat} object.
     * @return a boolean.
     */
    public static boolean canBlock(final Card attacker, final Card blocker, final Combat combat) {
        if (attacker == null || blocker == null) {
            return false;
        }

        if (!canBlock(blocker, combat)) {
            return false;
        }
        // moxgate: the already-blocking test runs BEFORE canBeBlocked (both are pure and both end in false)
        // so a creature that already blocks a full attacker is told "already blocking", the actionable truth.
        if (combat != null && combat.isBlocking(blocker, attacker)) { // Can't block if already blocking the attacker
            return RefusalReasonSink.no("alreadyBlocking", blocker);
        }
        if (!canBeBlocked(attacker, combat, blocker.getController())) {
            return false;
        }

        // TODO remove with HiddenKeyword or Static Ability
        boolean mustBeBlockedBy = false;
        for (KeywordInterface inst : attacker.getKeywords()) {
            String keyword = inst.getOriginal();
            // MustBeBlockedBy <valid>
            if (keyword.startsWith("MustBeBlockedBy ")) {
                final String valid = keyword.substring("MustBeBlockedBy ".length());
                if (blocker.isValid(valid, null, null, null) &&
                        CardLists.getValidCardCount(combat.getBlockers(attacker), valid, null, null, null) == 0) {
                    mustBeBlockedBy = true;
                    break;
                }
            }
            // MustBeBlockedByAll:<valid>
            if (keyword.startsWith("MustBeBlockedByAll")) {
                final String valid = keyword.split(":")[1];
                if (blocker.isValid(valid, null, null, null)) {
                    mustBeBlockedBy = true;
                    break;
                }
            }
        }

        // if the attacker has no lure effect, but the blocker can block another
        // attacker with lure, the blocker can't block the former
        if (!attacker.hasKeyword("All creatures able to block CARDNAME do so.")
                && !(attacker.hasKeyword("CARDNAME must be blocked if able.") && combat.getBlockers(attacker).isEmpty())
                && !(attacker.hasKeyword("CARDNAME must be blocked by exactly one creature if able.") && combat.getBlockers(attacker).size() != 1)
                && !(attacker.hasKeyword("CARDNAME must be blocked by two or more creatures if able.") && combat.getBlockers(attacker).size() < 2)
                && !blocker.getMustBlockCards().contains(attacker)
                && !mustBeBlockedBy
                && mustBlockAnAttackerQuiet(blocker, combat)) {
            return RefusalReasonSink.no("mustBlockOther", blocker);
        }

        return canBlock(attacker, blocker);
    }

    // can the blocker block the attacker?
    /**
     * <p>
     * canBlock.
     * </p>
     *
     * @param attacker
     *            a {@link forge.game.card.Card} object.
     * @param blocker
     *            a {@link forge.game.card.Card} object.
     * @return a boolean.
     */
    public static boolean canBlock(final Card attacker, final Card blocker) {
        return canBlock(attacker, blocker, false);
    }

    // can the blocker block the attacker?
    /**
     * <p>
     * canBlock.
     * </p>
     *
     * @param attacker
     *            a {@link forge.game.card.Card} object.
     * @param blocker
     *            a {@link forge.game.card.Card} object.
     * @return a boolean.
     */
    public static boolean canBlock(final Card attacker, final Card blocker, final boolean nextTurn) {
        if (attacker == null || blocker == null || !blocker.isCreature()) {
            return false;
        }

        if (!canBlock(blocker, nextTurn)) {
            return false;
        }

        if (StaticAbilityCantAttackBlock.cantBlockBy(attacker, blocker)) {
            return false;
        }

        return true;
    }

    public static boolean canAttackerBeBlockedWithAmount(Card attacker, int amount, Combat combat) {
        return canAttackerBeBlockedWithAmount(attacker, amount, combat != null ? combat.getDefenderPlayerByAttacker(attacker) : null);
    }
    public static boolean canAttackerBeBlockedWithAmount(Card attacker, int amount, Player defender) {
        if (amount == 0)
            return false; // no block

        Pair<Integer, Integer> minMaxBlock = StaticAbilityCantAttackBlock.getMinMaxBlocker(attacker, defender);

        if (minMaxBlock.getLeft() > amount || minMaxBlock.getRight() < amount) {
            return RefusalReasonSink.no("blockCount", attacker, "amount", String.valueOf(amount));
        }

        return true;
    }

    public static int getMinNumBlockersForAttacker(Card attacker, Player defender) {
        return StaticAbilityCantAttackBlock.getMinMaxBlocker(attacker, defender).getLeft();
    }

    // ////////////////////////////////////////////////////////////////////////
    // moxgate: block declaration (CR 509) the way a one-shot web seat needs it
    // ////////////////////////////////////////////////////////////////////////
    //
    // Stock Forge enforces block REQUIREMENTS (CR 509.1c) and the block-COUNT bounds (CR 509.1b) only in
    // validateBlocks, which the stock GUI's InputBlock loops on: the human is re-asked until the declaration
    // is legal. A seat that answers once (a web seat can be timed out or gone, so re-asking would hang)
    // gets the same rules from the entry points below: canBlockForDeclaration (what to OFFER and what to
    // APPLY), repairBlocks (what the rules make of a declaration that is not legal) and BlockRepair, which
    // names every fix, the requirement behind it and the card it came from. All of it is engine fact; the
    // host only words it.

    /** Keyword texts of the single-satisfaction requirements (CR 509.1c): one blocker meets them. */
    private static final String KW_MUST_BE_BLOCKED = "CARDNAME must be blocked if able.";
    private static final String KW_MUST_BE_BLOCKED_EXACTLY_ONE = "CARDNAME must be blocked by exactly one creature if able.";
    private static final String KW_MUST_BE_BLOCKED_TWO_OR_MORE = "CARDNAME must be blocked by two or more creatures if able.";
    private static final String KW_LURE = "All creatures able to block CARDNAME do so.";

    /**
     * How many blockers an attacker's single-satisfaction requirement needs before it is met: 0 for an
     * attacker with none, 1 for "must be blocked if able" and "...by exactly one", 2 for "...by two or
     * more". {@link #attackerLureSatisfied} is the same test, private.
     */
    public static int singleBlockerRequirementMin(final Card atk) {
        if (atk.hasKeyword(KW_MUST_BE_BLOCKED_TWO_OR_MORE)) {
            return 2;
        }
        if (atk.hasKeyword(KW_MUST_BE_BLOCKED) || atk.hasKeyword(KW_MUST_BE_BLOCKED_EXACTLY_ONE)) {
            return 1;
        }
        return 0;
    }

    /**
     * Block legality for a DECLARATION, the one predicate both the offers and the apply loop use.
     *
     * <p>The 3-arg {@link #canBlock(Card, Card, Combat)} folds a requirement into a restriction: while an
     * attacker with "must be blocked if able" has no blocker, every creature that could block it is
     * forbidden from blocking any OTHER attacker ({@link #mustBlockAnAttacker} reads it as "this creature
     * must block that one"). That is right for a true lure ("all creatures able to block it do so") and
     * wrong for a requirement ONE blocker satisfies (CR 509.1c: the maximum number of requirements is
     * obeyed, and a single blocker on Neyith's target meets it). The stock GUI hides the over-reach
     * because it is incremental (block the required attacker first and the others unlock); a one-shot
     * declaration is not.</p>
     *
     * <p>So: when the 3-arg check says no, say yes anyway if the blocker passes every requirement-free
     * check (able, attacker blockable, not already on it, 2-arg legal), is not claimed by a true lure, a
     * "must be blocked by all" valid, or its own "must block that creature" effect, and an unmet
     * single-satisfaction requirement is on the table (so that requirement is what said no). The
     * requirement itself is met afterwards by {@link #repairBlocks}, whatever order the picks arrived in.
     * Over-claiming is deliberate: a doubtful claim keeps the engine's "no".</p>
     */
    public static boolean canBlockForDeclaration(final Card atk, final Card blk, final Combat combat) {
        if (canBlock(atk, blk, combat)) {
            return true;
        }
        if (!canBlock(blk, combat)
                || !canBeBlocked(atk, combat, blk.getController())
                || combat.isBlocking(blk, atk)
                || !canBlock(atk, blk)) {
            return false;
        }
        for (final Card other : combat.getAttackers()) {
            if (other == atk) {
                continue;
            }
            final boolean trueLure = other.hasKeyword(KW_LURE) || other.hasStartOfKeyword("MustBeBlockedByAll");
            if (trueLure && canBeBlocked(other, combat, blk.getController()) && canBlock(other, blk)) {
                return false;
            }
        }
        for (final Card mustBlock : blk.getMustBlockCards()) {
            if (mustBlock != atk && combat.isAttacking(mustBlock) && !combat.isBlocking(blk, mustBlock)
                    && canBlock(mustBlock, blk)) {
                return false;
            }
        }
        for (final Card other : combat.getAttackers()) {
            if (other != atk && singleBlockerRequirementMin(other) > 0
                    && combat.getBlockers(other).size() < singleBlockerRequirementMin(other)) {
                return true;
            }
        }
        return false;
    }

    /**
     * One thing the rules did to a block declaration: a group of blockers backed out
     * ({@code forced == false}: the group size broke a block-count bound, CR 509.1b) or a creature made to
     * block ({@code forced == true}: a requirement the declaration left unmet, CR 509.1c).
     *
     * <p>{@code code} is the stable name of the rule: {@code blockCountMin}, {@code blockCountMax}
     * (backed out); {@code lure}, {@code mustBeBlocked}, {@code mustBeBlockedByExactlyOne},
     * {@code mustBeBlockedByTwoOrMore}, {@code mustBeBlockedBy}, {@code mustBeBlockedByAll},
     * {@code mustBlockCard}, {@code blocksEachCombat}, {@code mustBlock} (forced). {@code source} is the
     * card whose rule it is when the engine knows it (the lure attacker, the card with the block-count
     * static or Menace, the creature a "must block" effect points at, the host of "blocks each combat if
     * able"); null when it does not. For a back-out {@code amount} is the offending block count and
     * {@code bound} the minimum or maximum it broke; both are -1 for a forced block.</p>
     */
    public static final class BlockFix {
        public final boolean forced;
        public final String code;
        public final Card attacker;
        public final List<Card> blockers;
        public final Card source;
        public final int amount;
        public final int bound;

        BlockFix(final boolean forced, final String code, final Card attacker, final List<Card> blockers,
                 final Card source, final int amount, final int bound) {
            this.forced = forced;
            this.code = code;
            this.attacker = attacker;
            this.blockers = blockers;
            this.source = source;
            this.amount = amount;
            this.bound = bound;
        }

        @Override
        public String toString() {
            return (forced ? "forced " : "backedOut ") + code + " " + attacker + " <- " + blockers
                    + (source == null ? "" : " (" + source + ")");
        }
    }

    /** Everything {@link #repairBlocks} did, in the order it did it. */
    public static final class BlockRepair {
        private final List<BlockFix> fixes = new java.util.ArrayList<>();
        private final List<String> skipped = new java.util.ArrayList<>();

        public List<BlockFix> fixes() {
            return Collections.unmodifiableList(fixes);
        }

        /** The groups backed out, in combat order. */
        public List<BlockFix> backedOut() {
            final List<BlockFix> out = new java.util.ArrayList<>();
            for (final BlockFix f : fixes) {
                if (!f.forced) {
                    out.add(f);
                }
            }
            return out;
        }

        /** The blocks made for the defender, in the order they were made. */
        public List<BlockFix> forced() {
            final List<BlockFix> out = new java.util.ArrayList<>();
            for (final BlockFix f : fixes) {
                if (f.forced) {
                    out.add(f);
                }
            }
            return out;
        }

        /** Per-creature failures the repair skipped (a requirement it could not compute is not enforced). */
        public List<String> skipped() {
            return Collections.unmodifiableList(skipped);
        }

        public boolean isEmpty() {
            return fixes.isEmpty();
        }
    }

    /**
     * The rules' answer to a one-shot block declaration: back out every group whose size breaks a
     * block-count bound, then make the blocks the declaration left required. See
     * {@link #backOutIllegalBlockGroups} and {@link #forceRequiredBlocks}; the combat is modified in place.
     */
    public static BlockRepair repairBlocks(final Combat combat, final Player defender) {
        final BlockRepair out = new BlockRepair();
        backOutIllegalBlockGroups(combat, out);
        forceRequiredBlocks(combat, defender, out);
        return out;
    }

    /** Convenience: only the count half, as a fresh result. */
    public static BlockRepair backOutIllegalBlockGroups(final Combat combat) {
        final BlockRepair out = new BlockRepair();
        backOutIllegalBlockGroups(combat, out);
        return out;
    }

    /**
     * CR 509.1b + the {@code MinMaxBlocker} statics. The pairwise {@code canBlock} is blind to the size of
     * the group, so a defender could put exactly one creature in front of a menace attacker. Backs the
     * WHOLE group out for any attacker whose declared blocker count is illegal (unblocked is always a legal
     * outcome; peeling one blocker at a time can land on another illegal count and has no principled pick).
     * An attacker with ZERO blockers is not a group and never visited.
     */
    public static void backOutIllegalBlockGroups(final Combat combat, final BlockRepair out) {
        if (combat == null) {
            return;
        }
        for (final Card atk : new java.util.ArrayList<>(combat.getAttackers())) {
            final List<Card> group = new java.util.ArrayList<>(combat.getBlockers(atk));
            if (group.isEmpty()) {
                continue;
            }
            try (RefusalReasonSink.Sink sink = RefusalReasonSink.open()) {
                if (canAttackerBeBlockedWithAmount(atk, group.size(), combat)) {
                    continue;
                }
                final boolean tooFew = group.size() < getMinNumBlockersForAttacker(atk, combat.getDefenderPlayerByAttacker(atk));
                Card source = atk;
                int bound = -1;
                // The effective bound is the last rule that set it (Menace first, then each static in order).
                for (final RefusalReasonSink.Reason r : sink.all()) {
                    if (!r.info) {
                        continue;
                    }
                    final boolean menace = "menace".equals(r.code);
                    if (tooFew ? (menace || "minBlockers".equals(r.code)) : "maxBlockers".equals(r.code)) {
                        final Card c = r.sourceCardId < 0 ? null : atk.getGame().findById(r.sourceCardId);
                        source = c == null ? atk : c;
                        final String v = r.param(tooFew ? "min" : "max");
                        bound = menace ? 2 : v == null ? -1 : Integer.parseInt(v);
                    }
                }
                for (final Card blk : group) {
                    combat.removeBlockAssignment(atk, blk);
                }
                out.fixes.add(new BlockFix(false, tooFew ? "blockCountMin" : "blockCountMax", atk, group, source,
                        group.size(), bound));
            } catch (final RuntimeException e) {
                out.skipped.add("backOut " + atk + ": " + e);
            }
        }
    }

    /**
     * Force-assign the blocks the RULES REQUIRE but the seat did not declare (CR 509.1c): a lure's "all
     * creatures able to block it do so", a creature's "blocks each combat if able", a "must block that
     * creature" effect. Mirrors {@code AiBlockController.makeRequiredBlocks} (same predicate pair, same "first
     * attacker this creature can legally block"), then tops up every single-satisfaction requirement the
     * declaration still leaves unmet ({@link #singleBlockerRequirementMin}). Never creates an illegal block
     * COUNT: each candidate is pre-checked against {@link #canAttackerBeBlockedWithAmount}; where a
     * requirement and a count rule cannot both hold the count rule wins and the requirement goes unmet
     * ("if able").
     *
     * <p>Forced rather than rejected because the seat cannot be re-asked; forcing is what the AI already
     * does and what the rules require, and it terminates.</p>
     */
    public static void forceRequiredBlocks(final Combat combat, final Player defender, final BlockRepair out) {
        if (combat == null || defender == null) {
            return;
        }
        final List<Card> candidates = new java.util.ArrayList<>(defender.getCreaturesInPlay());
        for (final Card blocker : candidates) {
            try {
                // Already blocking something: the restriction half of a lure is enforced by the 3-arg
                // canBlock, so it cannot be blocking the wrong attacker.
                if (!combat.getAttackersBlockedBy(blocker).isEmpty()) {
                    continue;
                }
                if (!isRequiredToBlock(blocker, combat)) {
                    continue;
                }
                for (final Card atk : new java.util.ArrayList<>(combat.getAttackers())) {
                    if (!canBlock(atk, blocker, combat)) {
                        continue;
                    }
                    final List<Card> group = requiredGroup(atk, blocker, combat, candidates);
                    if (group.isEmpty()) {
                        continue;
                    }
                    // moxgate 0023: below the group minimum (menace, "three or more") every creature is
                    // added until it is met, past it only the ones still required once the others joined
                    final int min = getMinNumBlockersForAttacker(atk, combat.getDefenderPlayerByAttacker(atk));
                    for (final Card member : group) {
                        if (combat.getBlockers(atk).size() >= min && !isRequiredToBlock(member, combat)) {
                            continue;
                        }
                        final BlockFix why = requirementBehind(atk, member, combat);
                        combat.addBlocker(atk, member);
                        out.fixes.add(why);
                    }
                    break;
                }
            } catch (final RuntimeException e) {
                out.skipped.add("force " + blocker + ": " + e);
            }
        }
        topUpSingleBlockerRequirements(combat, candidates, out);
    }

    /** A requirement is on {@code blocker} now: a lure or "must block that creature", or "blocks each combat if able". */
    private static boolean isRequiredToBlock(final Card blocker, final Combat combat) {
        return mustBlockAnAttacker(blocker, combat, null) || StaticAbilityMustBlock.blocksEachCombatSource(blocker) != null;
    }

    /**
     * moxgate 0023: who goes onto {@code atk} with {@code blocker} (first in the list), or nobody. The count
     * bounds judge the GROUP the requirement makes, never its first creature: stock asked "is a group of one
     * legal?", which a menace / "three or more" attacker refuses, so a lure on it forced nothing. Empty when
     * the attacker is already at its maximum, or when the creatures required to block it cannot reach its
     * minimum (the count rule wins, "if able").
     */
    private static List<Card> requiredGroup(final Card atk, final Card blocker, final Combat combat,
                                            final List<Card> candidates) {
        final Pair<Integer, Integer> bounds =
                StaticAbilityCantAttackBlock.getMinMaxBlocker(atk, combat.getDefenderPlayerByAttacker(atk));
        final int have = combat.getBlockers(atk).size();
        final List<Card> group = new java.util.ArrayList<>();
        final int cap = blockCap(atk, bounds);
        if (have >= cap || bounds.getLeft() > cap) {
            return group;
        }
        group.add(blocker);
        if (bounds.getLeft() > 1) {
            for (final Card c : candidates) {
                if (c != blocker && combat.getAttackersBlockedBy(c).isEmpty() && canBlock(atk, c, combat)
                        && isRequiredToBlock(c, combat)) {
                    group.add(c);
                }
            }
            if (have + group.size() < bounds.getLeft()) {
                group.clear();
            }
        }
        return group;
    }

    /** The most blockers {@code atk} may be given: its printed maximum, or one for "must be blocked by exactly one creature". */
    private static int blockCap(final Card atk, final Pair<Integer, Integer> bounds) {
        return atk.hasKeyword(KW_MUST_BE_BLOCKED_EXACTLY_ONE) ? Math.min(1, bounds.getRight()) : bounds.getRight();
    }

    /** Convenience: only the requirement half, as a fresh result. */
    public static BlockRepair forceRequiredBlocks(final Combat combat, final Player defender) {
        final BlockRepair out = new BlockRepair();
        forceRequiredBlocks(combat, defender, out);
        return out;
    }

    /** The "forced" fix for {@code blocker} onto {@code atk}, naming the requirement that makes it (read before the block is made). */
    private static BlockFix requirementBehind(final Card atk, final Card blocker, final Combat combat) {
        String code = lureCode(atk, blocker, combat.getBlockers(atk));
        Card source = atk;
        if (code == null) {
            final StaticAbility each = StaticAbilityMustBlock.blocksEachCombatSource(blocker);
            if (blocker.getMustBlockCards().contains(atk)) {
                code = "mustBlockCard";
            } else if (each != null) {
                code = "blocksEachCombat";
                source = each.getHostCard();
            } else {
                code = "mustBlock";
                source = null;
            }
        }
        return new BlockFix(true, code, atk, Collections.singletonList(blocker), source, -1, -1);
    }

    /** The stable code of the lure-type requirement {@code attacker} puts on {@code blocker} now, or null. Mirrors {@link #attackerLureSatisfied}. */
    private static String lureCode(final Card attacker, final Card blocker, final CardCollection blockers) {
        if (attacker.hasStartOfKeyword(KW_LURE)) {
            return "lure";
        }
        if (attacker.hasStartOfKeyword(KW_MUST_BE_BLOCKED) && blockers.isEmpty()) {
            return "mustBeBlocked";
        }
        if (attacker.hasStartOfKeyword(KW_MUST_BE_BLOCKED_EXACTLY_ONE) && blockers.size() != 1) {
            return "mustBeBlockedByExactlyOne";
        }
        if (attacker.hasStartOfKeyword(KW_MUST_BE_BLOCKED_TWO_OR_MORE) && blockers.size() < 2) {
            return "mustBeBlockedByTwoOrMore";
        }
        for (final KeywordInterface inst : attacker.getKeywords()) {
            final String keyword = inst.getOriginal();
            if (keyword.startsWith("MustBeBlockedBy ")) {
                final String valid = keyword.substring("MustBeBlockedBy ".length());
                if (blocker.isValid(valid, null, null, null)
                        && CardLists.getValidCardCount(blockers, valid, null, null, null) == 0) {
                    return "mustBeBlockedBy";
                }
            }
            if (keyword.startsWith("MustBeBlockedByAll")) {
                final String valid = keyword.split(":")[1];
                if (blocker.isValid(valid, null, null, null)) {
                    return "mustBeBlockedByAll";
                }
            }
        }
        return null;
    }

    /**
     * Meet every single-satisfaction requirement the declaration still leaves unmet, after the idle-creature
     * pass: the case where EVERY creature able to block the required attacker was committed to another one.
     * One committed creature is MOVED (or, with spare block capacity, ADDED) to the required attacker: CR
     * 509.1c obeys the maximum number of requirements, and the move breaks none (a creature is only taken off
     * an attacker that keeps its own requirement and a legal group size). Deterministic: attackers and
     * creatures in combat order. "Exactly one" is only ever topped up to one, never trimmed.
     */
    private static void topUpSingleBlockerRequirements(final Combat combat, final List<Card> creatures,
                                                       final BlockRepair out) {
        for (final Card atk : new java.util.ArrayList<>(combat.getAttackers())) {
            try {
                // moxgate 0023: the smallest group that meets the requirement AND the block-count bounds
                // (a menace / "three or more" attacker needs its minimum, not one blocker); when the two
                // cannot both hold, or the creatures to make the group are not there, the count rule wins
                final int need = singleBlockerRequirementMin(atk);
                if (need == 0) {
                    continue;
                }
                final Pair<Integer, Integer> bounds =
                        StaticAbilityCantAttackBlock.getMinMaxBlocker(atk, combat.getDefenderPlayerByAttacker(atk));
                final int target = Math.max(need, bounds.getLeft());
                if (combat.getBlockers(atk).size() >= target) {
                    continue;
                }
                int supply = combat.getBlockers(atk).size();
                for (final Card c : creatures) {
                    if (canMoveOnto(c, atk, combat)) {
                        supply++;
                    }
                }
                if (target > blockCap(atk, bounds) || supply < target) {
                    continue;
                }
                final String code = atk.hasKeyword(KW_MUST_BE_BLOCKED_TWO_OR_MORE) ? "mustBeBlockedByTwoOrMore"
                        : atk.hasKeyword(KW_MUST_BE_BLOCKED_EXACTLY_ONE) ? "mustBeBlockedByExactlyOne" : "mustBeBlocked";
                while (combat.getBlockers(atk).size() < target) {
                    final Card mover = pickBlockerToMove(atk, combat, creatures);
                    if (mover == null) {
                        break; // nobody left who can: the requirement is "if able"
                    }
                    final CardCollectionView from = combat.getAttackersBlockedBy(mover);
                    if (!from.isEmpty() && !canBlockMoreCreatures(mover, from)) {
                        combat.removeBlockAssignment(from.getFirst(), mover);
                    }
                    combat.addBlocker(atk, mover);
                    out.fixes.add(new BlockFix(true, code, atk, Collections.singletonList(mover), atk, -1, -1));
                }
            } catch (final RuntimeException e) {
                out.skipped.add("topUp " + atk + ": " + e);
            }
        }
    }

    /** A creature that can legally block {@code atk} and can be taken from where it stands without breaking another requirement, or null. */
    private static Card pickBlockerToMove(final Card atk, final Combat combat, final List<Card> creatures) {
        for (final Card c : creatures) {
            if (canMoveOnto(c, atk, combat)) {
                return c;
            }
        }
        return null;
    }

    /** Can {@code c} be put on {@code atk} now, taken from where it stands without breaking another requirement? */
    private static boolean canMoveOnto(final Card c, final Card atk, final Combat combat) {
        if (combat.isBlocking(c, atk) || !canBlock(atk, c)
                || !canBeBlocked(atk, combat, c.getController())) {
            return false;
        }
        final CardCollectionView from = combat.getAttackersBlockedBy(c);
        if (from.isEmpty()) {
            return canBlock(c, combat);
        }
        if (canBlockMoreCreatures(c, from)) {
            return true; // spare capacity: it can take the extra assignment as well
        }
        if (from.size() != 1) {
            return false;
        }
        final Card y = from.getFirst();
        final int left = combat.getBlockers(y).size() - 1;
        // would leave Y short of its own requirement, or at an illegal size
        return left >= singleBlockerRequirementMin(y)
                && (left <= 0 || canAttackerBeBlockedWithAmount(y, left, combat));
    }
}
