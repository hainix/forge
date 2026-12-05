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
package forge.game.spellability;

import java.util.Map;
import java.util.function.Predicate;

import com.google.common.collect.Sets;

import forge.game.Game;
import forge.game.GameObject;
import forge.game.RefusalReasonSink;
import forge.game.GameObjectPredicates;
import forge.game.GameType;
import forge.game.ability.AbilityUtils;
import forge.game.card.*;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.staticability.StaticAbilityAdditionalActivations;
import forge.game.staticability.StaticAbilityCastWithFlash;
import forge.game.staticability.StaticAbilityNumLoyaltyAct;
import forge.game.zone.CostPaymentStack;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.util.Expressions;
import forge.util.collect.FCollection;

/**
 * <p>
 * SpellAbilityRestriction class.
 * </p>
 *
 * @author Forge
 * @version $Id$
 */
public class SpellAbilityRestriction extends SpellAbilityVariables {
    // A class for handling SpellAbility Restrictions. These restrictions include:
    // Zone, Phase, OwnTurn, Speed (instant/sorcery), Amount per Turn, Player,
    // Threshold, Metalcraft, LevelRange, etc
    // Each value will have a default, that can be overridden (mostly by AbilityFactory)
    // The canPlay function will use these values to determine if the current
    // game state is ok with these restrictions

    /**
     * <p>
     * Constructor for SpellAbilityRestriction.
     * </p>
     */
    public SpellAbilityRestriction() {
    }

    /**
     * <p>
     * setRestrictions.
     * </p>
     *
     * @param params
     *            a {@link java.util.HashMap} object.
     * @since 1.0.15
     */
    public final void setRestrictions(final Map<String, String> params) {
        if (params.containsKey("Activation")) {
            final String value = params.get("Activation");
            if (value.equals("Threshold")) {
                this.setThreshold(true);
            }
            if (value.equals("Metalcraft")) {
                this.setMetalcraft(true);
            }
            if (value.equals("Delirium")) {
                this.setDelirium(true);
            }
            if (value.equals("Hellbent")) {
                this.setHellbent(true);
            }
            if (value.equals("Blessing")) {
                this.setBlessing(true);
            }
            if (value.equals("Solved")) {
                this.setSolved(true);
            }
        }

        if (params.containsKey("ActivationZone")) {
            this.setZone(ZoneType.smartValueOf(params.get("ActivationZone")));
        }

        if (params.containsKey("SorcerySpeed")) {
            this.setSorcerySpeed(true);
        }

        if (params.containsKey("InstantSpeed")) {
            this.setInstantSpeed(true);
        }

        if (params.containsKey("PlayerTurn")) {
            this.setPlayerTurn(true);
        }

        if (params.containsKey("OpponentTurn")) {
            this.setOpponentTurn(true);
        }

        if (params.containsKey("Activator")) {
            this.setActivator(params.get("Activator"));
        }

        if (params.containsKey("ActivationLimit")) {
            this.setLimitToCheck(params.get("ActivationLimit"));
        }

        if (params.containsKey("GameActivationLimit")) {
            this.setGameLimitToCheck(params.get("GameActivationLimit"));
        }

        if (params.containsKey("ActivationPhases")) {
            this.setPhases(PhaseType.parseRange(params.get("ActivationPhases")));
        }

        if (params.containsKey("ActivationFirstCombat")) {
            this.setFirstCombatOnly(true);
        }

        if (params.containsKey("ActivationAfterBlockers")) {
            this.setAfterBlockersOnly(true);
        }

        if (params.containsKey("ActivationGameTypes")) {
            this.setGameTypes(GameType.listValueOf(params.get("ActivationGameTypes")));
        }

        if (params.containsKey("IsPresent")) {
            this.setIsPresent(params.get("IsPresent"));
            if (params.containsKey("PresentCompare")) {
                this.setPresentCompare(params.get("PresentCompare"));
            }
            if (params.containsKey("PresentZone")) {
                this.setPresentZones(ZoneType.listValueOf(params.get("PresentZone")));
            }
        }

        if (params.containsKey("PresentDefined")) {
            this.setPresentDefined(params.get("PresentDefined"));
        }

        // basically PresentCompare for life totals:
        if (params.containsKey("ActivationLifeTotal")) {
            this.setLifeTotal(params.get("ActivationLifeTotal"));
            if (params.containsKey("ActivationLifeAmount")) {
                this.setLifeAmount(params.get("ActivationLifeAmount"));
            }
        }

        if (params.containsKey("CheckSVar")) {
            this.setSvarToCheck(params.get("CheckSVar"));
        }
        if (params.containsKey("SVarCompare")) {
            this.setSvarOperator(params.get("SVarCompare").substring(0, 2));
            this.setSvarOperand(params.get("SVarCompare").substring(2));
        }

        if (params.containsKey("ClassLevel")) {
            this.setClassLevelOperator(params.get("ClassLevel").substring(0, 2));
            this.setClassLevel(params.get("ClassLevel").substring(2));
        }
    }

    /**
     * <p>
     * checkZoneRestrictions.
     * </p>
     * @param c
     *            a {@link forge.game.card.Card} object.
     * @param sa
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @return a boolean.
     */
    public final boolean checkZoneRestrictions(final Card c, final SpellAbility sa) {
        final Player activator = sa.getActivatingPlayer();
        final Zone cardZone = c.getLastKnownZone();

        if (cardZone == null || this.getZone() == null || !cardZone.is(this.getZone())) {
            // If Card is not in the default activating zone, do some additional checks
            if (sa.hasParam("AdditionalActivationZone")) {
                if (cardZone != null && cardZone.is(ZoneType.valueOf(sa.getParam("AdditionalActivationZone")))) {
                    return true;
                }
            }
            // Not a Spell, or on Battlefield, return false
            if (!sa.isSpell() || (cardZone != null && ZoneType.Battlefield.equals(cardZone.getZoneType()))
                    || (this.getZone() != null && !this.getZone().equals(ZoneType.Hand))) {
                return RefusalReasonSink.no("zone", c, "why", "wrongZone");
            }
            // Prevent AI from casting spells with "May be played" from the Stack
            if (cardZone != null && cardZone.is(ZoneType.Stack)) {
                return RefusalReasonSink.no("zone", c, "why", "onStack");
            }
            if (sa.isSpell()) {
                final CardPlayOption o = sa.getMayPlayOption();
                if (o == null || sa.isCastFromPlayEffect()) {
                    return this.getZone() == null || (cardZone != null && cardZone.is(this.getZone()))
                            || RefusalReasonSink.no("zone", c, "why", "wrongZone");
                } else if (o.appliesTo(activator)) {
                    // NOTE: this assumes that it's always possible to cast cards from hand and you don't
                    // need special permissions for that. If WotC ever prints a card that forbids casting
                    // cards from hand, this may become relevant.
                    if (!o.grantsZonePermissions() && cardZone != null && (!cardZone.is(ZoneType.Hand) || activator != c.getOwner())
                            && !sa.getHostCard().mayPlay(activator).stream().anyMatch(opt -> opt.grantsZonePermissions())) {
                        return RefusalReasonSink.no("zone", c, "why", "mayPlayZone");
                    }

                    Map<String,String> params = sa.getMayPlay().getMapParams();
                    if (params.containsKey("Affected")) {
                        if (!c.isValid(params.get("Affected").split(","), activator, o.getHost(), o.getAbility())) {
                            return RefusalReasonSink.no("zone", c, "why", "mayPlayAffected");
                        }
                    }
                    if (params.containsKey("ValidSA")) {
                        if (!sa.isValid(params.get("ValidSA").split(","), activator, o.getHost(), o.getAbility())) {
                            return RefusalReasonSink.no("zone", c, "why", "mayPlayValidSA");
                        }
                    }
                    return true;
                }
            }
            return RefusalReasonSink.no("zone", c, "why", "wrongZone");
        }

        // Reaching here means the card is in a zone of the restricted type, and that has to be
        // the activator's own. CR 109.5: a card outside the battlefield has no controller, so the
        // "you" in "your graveyard" is its owner. Shaman's Trance makes every graveyard theirs.
        if (sa.isSpell() && activator != c.getOwner()
                && !(this.getZone() == ZoneType.Graveyard && activator.hasKeyword("Shaman's Trance"))) {
            return RefusalReasonSink.no("zone", c, "why", "notOwner");
        }

        return true;
    }

    /** Records a timing refusal with the phases this restriction names (so a reader can tell "your upkeep"
     *  from "your turn"); a sink-less call costs nothing. Always false. */
    private boolean timingNo(final String code, final Card c) {
        if (RefusalReasonSink.active()) {
            RefusalReasonSink.no(code, c, "phases",
                    this.getPhases().stream().map(Enum::name).collect(java.util.stream.Collectors.joining(",")));
        }
        return false;
    }

    /**
     * <p>
     * checkTimingRestrictions.
     * </p>
     * @param c
     *            a {@link forge.game.card.Card} object.
     * @param sa
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @return a boolean.
     */
    public final boolean checkTimingRestrictions(final Card c, final SpellAbility sa) {
        Player activator = sa.getActivatingPlayer();
        final Game game = activator.getGame();

        if (this.isPlayerTurn() && !game.getPhaseHandler().isPlayerTurn(activator)) {
            return timingNo("timingYourTurn", c);
        }

        if (this.isOpponentTurn() && !game.getPhaseHandler().getPlayerTurn().isOpponentOf(activator)) {
            return timingNo("timingOpponentTurn", c);
        }

        if (this.getPhases().size() > 0) {
            if (!this.getPhases().contains(game.getPhaseHandler().getPhase())) {
                return timingNo("timingPhase", c);
            }
        }

        if (this.getFirstCombatOnly()) {
            if (game.getPhaseHandler().getNumCombat() > (game.getPhaseHandler().inCombat() ? 1 : 0)) {
                return timingNo("timingFirstCombat", c);
            }
        }

        // CR 506.7f
        if (this.getAfterBlockersOnly()) {
            if (game.getPhaseHandler().skippedDeclareBlockers()) {
                return timingNo("timingAfterBlockers", c);
            }
        }
        if (sa.isSneak()) {
            if (!game.getPhaseHandler().is(PhaseType.COMBAT_DECLARE_BLOCKERS)) {
                return timingNo("timingSneak", c);
            }
        }
        return true;
    }

    /**
     * <p>
     * checkActivatorRestrictions.
     * </p>
     * @param c
     *            a {@link forge.game.card.Card} object.
     * @param sa
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @return a boolean.
     */
    public final boolean checkActivatorRestrictions(final Card c, final SpellAbility sa) {
        Player activator = sa.getActivatingPlayer();

        if (sa.isCastFromPlayEffect()) {
            return true;
        }

        if (sa.isSpell()) {
            // Spells should always default to "controller" but use mayPlay check.
            // moxgate 0080 (br-20261117-ey871e): read the option the SA was BUILT from, not c.mayPlay(sta). c is the
            // alternate-host LKI copy when the card is face down in exile (Spell.getAlternateHost turns it face up on a
            // copy), and a copy holds no MayPlay map, so the lookup was null and the check fell through to "Activator$ You"
            // against the OWNER (performance mode skips the copy that would make the activator the controller). The grant
            // holder of an opponent's card (Thief of Sanity, Gonti, Siphon Insight) was refused. checkZoneRestrictions above
            // already reads sa.getMayPlayOption(); the two now agree.
            final CardPlayOption o = sa.getMayPlayOption();
            if (o != null && o.appliesTo(activator)) {
                return true;
            }
        }

        String validPlayer = this.getActivator();
        return activator.isValid(validPlayer, c.getController(), c, sa)
                || RefusalReasonSink.no("activator", c, "valid", String.valueOf(validPlayer));
    }

    public final boolean checkOtherRestrictions(final Card c, final SpellAbility sa, final Player activator) {
        final Game game = activator.getGame();

        // 205.4e. Any instant or sorcery spell with the supertype "legendary" is subject to a casting restriction
        if ((c.isSorcery() || c.isInstant()) && c.getType().isLegendary() && CardLists.getValidCardCount(
                activator.getCardsIn(ZoneType.Battlefield),
                "Creature.Legendary,Planeswalker.Legendary", c.getController(), c, sa) <= 0) {
            return RefusalReasonSink.no("legendarySorcery", c);
        }

        // Explicit Aftermath check there
        if ((sa.isAftermath() || sa.isDisturb() || sa.isVengeance()) && !c.isInZone(ZoneType.Graveyard)) {
            return RefusalReasonSink.no("aftermathZone", c);
        }

        if (sa.isKeyword(Keyword.FUSE) && !c.isInZone(ZoneType.Hand)) {
            return RefusalReasonSink.no("fuseZone", c);
        }

        if (isHellbent()) {
            if (!activator.hasHellbent()) {
                return RefusalReasonSink.no("hellbent", c);
            }
        }
        if (isThreshold()) {
            if (!activator.hasThreshold()) {
                return RefusalReasonSink.no("threshold", c);
            }
        }
        if (isMetalcraft()) {
            if (!activator.hasMetalcraft()) {
                return RefusalReasonSink.no("metalcraft", c);
            }
        }
        if (isDelirium()) {
            if (!activator.hasDelirium()) {
                return RefusalReasonSink.no("delirium", c);
            }
        }
        if (sa.isSurged()) {
            if (!activator.hasSurge()) {
                return RefusalReasonSink.no("surge", c);
            }
        }
        if (sa.isSpectacle()) {
            if (activator.getOpponentLostLifeThisTurn() <= 0) {
                return RefusalReasonSink.no("spectacle", c);
            }
        }
        if (isBlessing()) {
            if (!activator.hasBlessing()) {
                return RefusalReasonSink.no("blessing", c);
            }
        }
        if (isSolved()) {
            if (!c.isSolved()) {
                return RefusalReasonSink.no("solved", c);
            }
        }
        if (sa.isProwl()) {
            if (!activator.hasProwl(sa)) {
                return RefusalReasonSink.no("prowl", c);
            }
        }
        if (sa.isFreerunning()) {
            if (!activator.hasFreerunning()) {
                return RefusalReasonSink.no("freerunning", c);
            }
        }
        if (getIsPresent() != null) {
            FCollection<GameObject> list;
            if (getPresentDefined() != null) {
                list = AbilityUtils.getDefinedObjects(sa.getHostCard(), getPresentDefined(), sa);
            } else {
                list = new FCollection<>(game.getCardsIn(getPresentZones()));
            }

            Predicate<GameObject> restriction = GameObjectPredicates.restriction(getIsPresent().split(","), activator, c, sa);
            final int left = (int) list.stream().filter(restriction).count();

            final String rightString = this.getPresentCompare().substring(2);
            int right = AbilityUtils.calculateAmount(c, rightString, sa);

            if (!Expressions.compare(left, this.getPresentCompare(), right)) {
                return RefusalReasonSink.no("presentCount", c);
            }
        }

        if (this.getLifeTotal() != null) {
            int life = 1;
            if (this.getLifeTotal().equals("You")) {
                life = activator.getLife();
            }

            int right = AbilityUtils.calculateAmount(sa.getHostCard(), this.getLifeAmount().substring(2), sa);

            if (!Expressions.compare(life, this.getLifeAmount(), right)) {
                return RefusalReasonSink.no("lifeTotal", c);
            }
        }

        if (sa.isPwAbility()) {
            int numActivates = c.getPlaneswalkerAbilityActivated();
            int limit = StaticAbilityNumLoyaltyAct.limitIncrease(c) ? 2 : 1;

            if (numActivates >= limit) {
                // increased limit only counts if it's been used already
                limit += StaticAbilityNumLoyaltyAct.additionalActivations(c, sa) - (limit == 1 || c.planeswalkerActivationLimitUsed() ? 0 : 1);
                if (numActivates >= limit) {
                    return RefusalReasonSink.no("loyaltyLimit", c);
                }
            }
        } else if (sa.isBoast()) {
            if (sa.getActivationsThisTurn() >= StaticAbilityAdditionalActivations.getLimit(c, sa, activator)) {
                return RefusalReasonSink.no("boastLimit", c);
            }
        } else if (sa.isExhaust() || sa.isPowerUp()) {
            if (sa.getActivationsThisGame() >= StaticAbilityAdditionalActivations.getLimit(c, sa, activator)) {
                return RefusalReasonSink.no("gameLimitAdditional", c);
            }
        }

        // CR 702.37e / 702.168b
        // If the permanent wouldn't have a morph / disguise cost if it were face up, it can't be turned face up this way.
        if ((sa.isMorphUp() || sa.isDisguiseUp()) && c.isInPlay()) {
            Card cp = c;
            if (!c.isLKI()) {
                cp = CardCopyService.getLKICopy(c);
            }
            cp.forceTurnFaceUp();

            // check static abilities
            game.getTracker().freeze();
            boolean found;
            try { // moxgate 0080: exception-safe freeze bracket (a leaked freeze blanks every new card view)
                cp.clearStaticChangedCardKeywords(false);
                CardCollection preList = new CardCollection(cp);
                game.getAction().checkStaticAbilities(false, Sets.newHashSet(cp), preList);

                found = cp.hasSpellAbility(sa);

                game.getAction().checkStaticAbilities(false);
                // clear delayed changes, this check should not have updated the view
                game.getTracker().clearDelayed();
            } finally {
                // need to unfreeze tracker
                game.getTracker().unfreeze();
            }

            if (!found) {
                return RefusalReasonSink.no("morphUp", c);
            }
        }

        // Rule 605.3c about Mana Abilities
        if (sa.isManaAbility()) {
            for (CostPaymentStack.Entry i : game.costPaymentStack) {
                if (i.payment().getAbility().equals(sa)) {
                    return RefusalReasonSink.no("manaAbilityWhilePaying", c);
                }
            }
        }

        if (this.getsVarToCheck() != null) {
            final int svarValue = AbilityUtils.calculateAmount(c, this.getsVarToCheck(), sa);
            final int operandValue = AbilityUtils.calculateAmount(c, this.getsVarOperand(), sa);

            if (!Expressions.compare(svarValue, this.getsVarOperator(), operandValue)) {
                return RefusalReasonSink.no("svarCheck", c);
            }
        }

        if (this.getClassLevel() != null) {
            final int level = c.getClassLevel();
            final int levelOperand = AbilityUtils.calculateAmount(c, this.getClassLevel(), sa);

            if (!Expressions.compare(level, this.getClassLevelOperator(), levelOperand)) {
                return RefusalReasonSink.no("classLevel", c);
            }
        }

        if (this.getGameTypes().size() > 0) {
            Predicate<GameType> pgt = type -> game.getRules().hasAppliedVariant(type);
            if (getGameTypes().stream().noneMatch(pgt)) {
                return RefusalReasonSink.no("gameType", c);
            }
        }

    	return true;
    }

    /**
     * <p>
     * canPlay.
     * </p>
     *
     * @param c
     *            a {@link forge.game.card.Card} object.
     * @param sa
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @return a boolean.
     */
    public final boolean canPlay(final Card c, final SpellAbility sa) {
        if (c.isPhasedOut()) {
            return RefusalReasonSink.no("phasedOut", c);
        }
        // moxgate 0096: a creature chosen for emerge / offering (or a card chosen for delve) is marked usedToPay until
        // the cast's cost is committed. Its MANA abilities stay usable: the creature may tap for mana before it is
        // sacrificed (Elder Deep-Fiend ruling, 2025-01-24; CR 601.2g-h). Card.canBeSacrificedBy still refuses a
        // self-sacrificing mana ability, so it can not be sacrificed twice.
        if (c.isUsedToPay() && !sa.isManaAbility()) {
            return RefusalReasonSink.no("usedToPay", c);
        }

        Player activator = sa.getActivatingPlayer();
        if (activator == null) {
            activator = c.getController();
            sa.setActivatingPlayer(activator);
            System.out.println(c.getName() + " Did not have activator set in SpellAbilityRestriction.canPlay()");
        }

        if (!sa.canCastTiming(c, activator) && !StaticAbilityCastWithFlash.anyWithFlashNeedsInfo(sa, c, activator)) {
            return RefusalReasonSink.no("sorcerySpeed", c);
        }

        // Special check for Lion's Eye Diamond
        if (sa.isManaAbility() && c.getGame().costPaymentStack.peek() != null && isInstantSpeed()) {
            return RefusalReasonSink.no("manaAbilityWhilePaying", c);
        }

        if (!checkActivatorRestrictions(c, sa)) {
            return false;
        }

        if (!checkTimingRestrictions(c, sa)) {
            return false;
        }

        if (!checkZoneRestrictions(c, sa)) {
            return false;
        }

        if (!checkOtherRestrictions(c, sa, activator)) {
            return false;
        }

        // moxgate 0080 treachery (702.TR02a): an Undercover identity cannot be unveiled until its condition is met
        if (c.getGame().getRules().isTreachery() && sa.isKeyword(forge.game.keyword.Keyword.UNVEIL) && !forge.game.IdentityRules.mayUnveil(c, activator)) {
            return RefusalReasonSink.no("undercover", c);
        }

        if (this.getLimitToCheck() != null) {
            int limit = AbilityUtils.calculateAmount(c, getLimitToCheck(), sa);

            if (sa.getActivationsThisTurn() >= limit) {
                return RefusalReasonSink.no("activationLimit", c, "limit", String.valueOf(limit));
            }
        }

        if (this.getGameLimitToCheck() != null) {
            int limit = AbilityUtils.calculateAmount(c, getGameLimitToCheck(), sa);

            if (sa.getActivationsThisGame() >= limit) {
                return RefusalReasonSink.no("gameLimit", c, "limit", String.valueOf(limit));
            }
        }

        return true;
    }

}
