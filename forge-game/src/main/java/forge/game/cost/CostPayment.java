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
package forge.game.cost;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import forge.card.MagicColor;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardZoneTable;
import forge.game.mana.*;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import org.apache.commons.lang3.tuple.Pair;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * <p>
 * Cost_Payment class.
 * </p>
 * 
 * @author Forge
 * @version $Id$
 */
public class CostPayment extends ManaConversionMatrix {
    private final Cost cost;
    private Cost adjustedCost;
    private final SpellAbility ability;
    private final List<CostPart> paidCostParts = Lists.newArrayList();

    /**
     * <p>
     * Getter for the field <code>cost</code>.
     * </p>
     * 
     * @return a {@link forge.game.cost.Cost} object.
     */
    public final Cost getCost() {
        return this.cost;
    }

    public final SpellAbility getAbility() {
        return this.ability;
    }

    /**
     * <p>
     * Constructor for Cost_Payment.
     * </p>
     * 
     * @param cost
     *            a {@link forge.game.cost.Cost} object.
     * @param abil
     *            a {@link forge.game.spellability.SpellAbility} object.
     */
    public CostPayment(final Cost cost, final SpellAbility abil) {
        this.cost = cost;
        this.adjustedCost = cost;
        this.ability = abil;
        stampActivationLookback(abil);
        restoreColorReplacements();
    }

    /**
     * moxgate 0096 (activation lookback, br-20261106-sd4272): remember the zone of an ability's host, for an ability
     * activated from outside the battlefield, BEFORE its costs are paid. Paying "Exile CARDNAME from your graveyard"
     * (embalm, eternalize, scavenge, encore ...) or cycling's discard moves the host, and the cast/activate triggers run
     * after that move. Only a real activation is stamped (not a spell, a mana ability or a copy), and a battlefield host
     * clears the stamp. This is a bare Zone reference on purpose: the offer scans construct this class for every hand and
     * graveyard ability on every priority window, so no copy of the card may be made here.
     */
    private static void stampActivationLookback(final SpellAbility abil) {
        if (abil == null || !abil.isActivatedAbility() || abil.isManaAbility() || abil.isCopied()) {
            return;
        }
        final Card host = abil.getHostCard();
        final forge.game.zone.Zone zone = host == null ? null : host.getZone();
        if (zone == null || zone.is(forge.game.zone.ZoneType.Battlefield) || zone.is(forge.game.zone.ZoneType.Stack)) {
            abil.setActivationZone(null);
            return;
        }
        abil.setActivationZone(zone);
    }

    /**
     * <p>
     * canPayAdditionalCosts.
     * </p>
     * 
     * @param cost
     *            a {@link forge.game.cost.Cost} object.
     * @param ability
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @return a boolean.
     */
    public static boolean canPayAdditionalCosts(Cost cost, final SpellAbility ability, final boolean effect) {
        return canPayAdditionalCosts(cost, ability, effect, ability.getActivatingPlayer());
    }
    public static boolean canPayAdditionalCosts(Cost cost, final SpellAbility ability, final boolean effect, final Player payer) {
        if (cost == null) {
            return true;
        }

        cost = CostAdjustment.adjust(cost, ability, effect);
        return cost.canPay(ability, payer, effect);
    }

    /**
     * <p>
     * isAllPaid.
     * </p>
     * 
     * @return a boolean.
     */
    public final boolean isFullyPaid() {
        return paidCostParts.containsAll(adjustedCost.getCostParts());
    }

    /** moxgate 0151: the parts paid so far (TakeBack asks whether every one of them refunds). */
    public final java.util.List<CostPart> getPaidCostParts() {
        return paidCostParts;
    }

    /**
     * <p>
     * cancelPayment.
     * </p>
     */
    public final void refundPayment() {
        // moxgate 0096: nothing deferred was committed and no helper stays tapped (idempotent: the paths that
        // roll back a whole cast already ran it before the host card was swapped back)
        abandonPayment(this.ability, null);
        Card sourceCard = this.ability.getHostCard();
        for (final CostPart part : this.paidCostParts) {
            part.refund(sourceCard);
            // Clear lists to prevent accumulation across multiple cancelled activations
            if (part instanceof CostPartWithList) {
                ((CostPartWithList) part).resetLists();
            }
        }

        new ManaRefundService(this.ability).refundManaPaid();
    }

    public boolean payCost(final CostDecisionMakerBase decisionMaker) {
        // moxgate 0096 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(ability.getHostCard().getGame());
        epoch_.enter();
        try {
        // moxgate 0096: ONE commit point. The cost parts pay in turn and any of them can still be declined; the
        // delve exile and the emerge / offering sacrifice are chosen with the mana but only happen once every part
        // is paid, so a cast that falls through leaves the graveyard and the battlefield exactly as they were.
        final CardCollection helpersBefore = new CardCollection(ability.getTappedForConvoke());
        boolean done = false;
        try {
            if (payCostParts(decisionMaker)) {
                commitDeferredCosts(ability);
                done = true;                // r6 R6: paid means paid AND committed; a throw inside the commit abandons what is left
            }
        } finally {
            if (!done) {
                // also on a throw: a leaked usedToPay mark would block the card's abilities for the rest of the game.
                // Only the taps THIS payment made come back (a resolution-time payment of an already cast spell
                // must not untap the creatures that convoked it).
                abandonPayment(ability, helpersBefore);
            }
        }
        return done;
    
        } finally {
            epoch_.exit();
        }
    }

    private boolean payCostParts(final CostDecisionMakerBase decisionMaker) {
        adjustedCost = CostAdjustment.adjust(cost, ability, decisionMaker.isEffect());
        List<CostPart> costParts = adjustedCost.getCostPartsWithZeroMana();

        if (adjustedCost.getCostParts().size() > 1) {
            // if mana part is shown here it wouldn't include reductions, but that's just a minor inconvenience
            costParts = decisionMaker.getPlayer().getController().orderCosts(costParts);
        }

        final Game game = decisionMaker.getPlayer().getGame();

        for (final CostPart part : costParts) {
            // Wrap the cost and push onto the cost stack
            try {
                game.costPaymentStack.push(part, this);

                PaymentDecision pd = part.accept(decisionMaker);

                // Right before we start paying as decided, we need to transfer the CostPayments matrix over?
                if (pd != null) {
                    pd.matrix = this;
                }

                if (pd == null || !part.payAsDecided(decisionMaker.getPlayer(), pd, ability, decisionMaker.isEffect())) {
                    return false;
                }
                this.paidCostParts.add(part);
            } finally {
                game.costPaymentStack.pop(); // cost is resolved
            }
        }

        // clear lists used for undo
        for (final CostPart part : this.paidCostParts) {
            if (part instanceof CostPartWithList listCost) {
                listCost.resetLists();
            }
        }

        return true;
    }

    public final boolean payComputerCosts(final CostDecisionMakerBase decisionMaker) {
        // moxgate 0096 (perf, epoch; class GameEpoch in 0114): action boundary
        final forge.game.GameEpoch epoch_ = forge.game.GameEpoch.of(ability.getHostCard().getGame());
        epoch_.enter();
        try {
        // moxgate 0096: same single commit point as payCost.
        final CardCollection helpersBefore = new CardCollection(ability.getTappedForConvoke());
        boolean done = false;
        try {
            if (payComputerCostParts(decisionMaker)) {
                commitDeferredCosts(ability);
                done = true;                // r6 R6: see payCost
            }
        } finally {
            if (!done) {
                abandonPayment(ability, helpersBefore);
            }
        }
        return done;
    
        } finally {
            epoch_.exit();
        }
    }

    private boolean payComputerCostParts(final CostDecisionMakerBase decisionMaker) {
        // Just in case it wasn't set, but honestly it shouldn't have gotten
        // here without being set
        if (this.ability.getActivatingPlayer() == null) {
            this.ability.setActivatingPlayer(decisionMaker.getPlayer());
        }

        Map<CostPart, PaymentDecision> decisions = Maps.newHashMap();
        // for Trinisphere make sure to include Zero
        List<CostPart> parts = CostAdjustment.adjust(cost, ability, decisionMaker.isEffect()).getCostPartsWithZeroMana();

        // Set all of the decisions before attempting to pay anything

        final Game game = decisionMaker.getPlayer().getGame();

        for (final CostPart part : parts) {
            PaymentDecision decision = part.accept(decisionMaker);
            if (null == decision) return false;

            try {
                // wrap the payment and push onto the cost stack
                game.costPaymentStack.push(part, this);
                if (decisionMaker.paysRightAfterDecision() && !part.payAsDecided(decisionMaker.getPlayer(), decision, ability, decisionMaker.isEffect())) {
                    return false;
                }
            } finally {
                game.costPaymentStack.pop(); // cost is either paid or deferred
            }
            decisions.put(part, decision);
        }

        for (final CostPart part : parts) {
            // wrap the payment and push onto the cost stack
            try {
                game.costPaymentStack.push(part, this);

                if (!part.payAsDecided(decisionMaker.getPlayer(), decisions.get(part), this.ability, decisionMaker.isEffect())) {
                    return false;
                }
                // abilities care what was used to pay for them
                if (part instanceof CostPartWithList) {
                    ((CostPartWithList) part).resetLists();
                }
            } finally {
                game.costPaymentStack.pop(); // cost is resolved
            }
        }
        return true;
    }

    /**
     * <p>
     * getManaFrom.
     * </p>
     *
     * @param saBeingPaidFor
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @return a {@link forge.game.mana.Mana} object.
     */
    public static Mana getMana(final Player player, final ManaCostShard shard, final SpellAbility saBeingPaidFor,
            final byte colorsPaid, Map<String, Integer> xManaCostPaidByColor) {
        final List<Pair<Mana, Integer>> weightedOptions = selectManaToPayFor(player.getManaPool(), shard,
            saBeingPaidFor, colorsPaid, xManaCostPaidByColor);

        // Exclude border case
        if (weightedOptions.isEmpty()) {
            return null; // There is no matching mana in the pool
        }

        // select equal weight possibilities
        List<Mana> manaChoices = new ArrayList<>();
        int bestWeight = Integer.MIN_VALUE;
        for (Pair<Mana, Integer> option : weightedOptions) {
            int thisWeight = option.getRight();
            Mana thisMana = option.getLeft();

            if (thisWeight > bestWeight) {
                manaChoices.clear();
                bestWeight = thisWeight;
            }

            if (thisWeight == bestWeight) {
                // add only distinct Mana-s
                boolean haveDuplicate = false;
                for (Mana m : manaChoices) {
                    if (m.equals(thisMana)) {
                        haveDuplicate = true;
                        break;
                    }
                }
                if (!haveDuplicate) {
                    manaChoices.add(thisMana);
                }
            }
        }

        // got an only one best option?
        if (manaChoices.size() == 1) {
            return manaChoices.get(0);
        }

        // Let them choose then
        return player.getController().chooseManaFromPool(manaChoices);
    }

    private static List<Pair<Mana, Integer>> selectManaToPayFor(final ManaPool manapool, final ManaCostShard shard,
            final SpellAbility saBeingPaidFor, final byte colorsPaid, Map<String, Integer> xManaCostPaidByColor) {
        final List<Pair<Mana, Integer>> weightedOptions = new ArrayList<>();
        for (final Mana thisMana : Lists.newArrayList(manapool)) {
            if (shard == ManaCostShard.COLORED_X && !ManaCostBeingPaid.canColoredXShardBePaidByColor(MagicColor.toShortString(thisMana.getColor()), xManaCostPaidByColor)) {
                continue;
            }

            if (!manapool.canPayForShardWithColor(shard, thisMana.getColor())) {
                continue;
            }

            if (shard.isSnow() && !thisMana.isSnow()) {
                continue;
            }

            if (thisMana.getManaAbility() != null && !thisMana.getManaAbility().meetsSpellAndShardRestrictions(saBeingPaidFor, shard, thisMana.getColor())) {
                continue;
            }

            if (!saBeingPaidFor.allowsPayingWithShard(thisMana.getSourceCard(), thisMana.getColor())) {
                continue;
            }

            int weight = 0;
            if (colorsPaid == -1) {
                // prefer colorless mana to spend
                weight += thisMana.isColorless() ? 5 : 0;
            } else {
                // get more colors for converge
                weight += (thisMana.getColor() | colorsPaid) != colorsPaid ? 5 : 0;
            }

            // prefer restricted mana to spend
            if (thisMana.isRestricted()) {
                weight += 2;
            }

            // Spend non-snow mana first
            if (!thisMana.isSnow()) {
                weight += 1;
            }

            weightedOptions.add(Pair.of(thisMana, weight));
        }
        return weightedOptions;
    }

    /**
     * The tail of a mana payment for an Offering / Emerge spell. moxgate 0096: a TEST pass does nothing (it chose
     * and marked nothing); a REAL pass whose mana is paid leaves the chosen creature pending (the sacrifice happens
     * at {@link #commitDeferredCosts}); a REAL pass whose mana is not paid drops the choice completely.
     */
    public static boolean handleOfferings(final SpellAbility sa, boolean test, boolean costIsPaid) {
        if (test) {
            return true;
        }
        if (!costIsPaid) {
            // The owner of the payment abandons it (PlaySpellAbility.payManaCost, CostPayment.payCost): this solver
            // run is not the last word. A host fallback (life recovery, the cast-fallback pay window) pays the
            // REDUCED residual after it, and forgetting the picks here made the reduction free.
            return false;
        }
        return !((sa.isOffering() && sa.getSacrificedAsOffering() == null)
                || (sa.isEmerge() && sa.getSacrificedAsEmerge() == null));
    }

    /** moxgate 0096: the cards a real {@code CostAdjustment} pass chose to delve, exile still pending. */
    private static CardCollection pendingDelved(final Card host) {
        final CardCollection pending = new CardCollection();
        for (final Card c : host.getDelved()) {
            if (c.isUsedToPay()) {
                pending.add(c);
            }
        }
        return pending;
    }

    /** moxgate 0096: forget the delve picks of a previous real pass of this cast (stock cleared the record). */
    public static void releaseDeferredDelve(final Card host) {
        for (final Card c : host.getDelved()) {
            c.setUsedToPay(false);
        }
        host.clearDelved();
    }

    /** moxgate 0096: forget a pending offering / emerge choice (the creature is free again; nothing was sacrificed). */
    public static void releaseDeferredSacrifice(final SpellAbility sa) {
        final Card offering = sa.getSacrificedAsOffering();
        if (offering != null && offering.isUsedToPay()) {
            offering.setUsedToPay(false);
            sa.resetSacrificedAsOffering();
        }
        final Card emerge = sa.getSacrificedAsEmerge();
        if (emerge != null && emerge.isUsedToPay()) {
            emerge.setUsedToPay(false);
            sa.resetSacrificedAsEmerge();
        }
    }

    /** moxgate 0096: drop every pending delve / offering / emerge choice of {@code sa} without committing it. */
    public static void discardDeferredCosts(final SpellAbility sa) {
        final Card host = sa.getHostCard();
        if (host != null && !pendingDelved(host).isEmpty()) {
            releaseDeferredDelve(host);
        }
        releaseDeferredSacrifice(sa);
    }

    /**
     * moxgate 0096: untap the permanents this payment tapped as helpers (convoke, improvise, waterbend,
     * TapCreaturesForMana) except those in {@code keep} (taps an earlier, already completed payment of the same
     * ability made), and forget them. Quiet untap, the same primitive the rollback always used.
     */
    public static void untapHelpers(final SpellAbility sa, final CardCollectionView keep) {
        final CardCollection taps = sa.getTappedForConvoke();
        for (final Card c : new CardCollection(taps)) {
            if (keep != null && keep.contains(c)) {
                continue;
            }
            c.setTapped(false);
            taps.remove(c);
        }
    }

    /** moxgate 0096: everything a payment that did not complete must undo besides the mana and the cost parts. */
    public static void abandonPayment(final SpellAbility sa, final CardCollectionView keepTapped) {
        discardDeferredCosts(sa);
        untapHelpers(sa, keepTapped);
    }

    /**
     * moxgate 0096 (CR 601.2h pays every cost part, CR 733 rewinds an incomplete cast): the irreversible halves of
     * Delve, Offering and Emerge, run once after the LAST cost part is paid. Exiles the delved cards and sacrifices
     * the offering / emerge creature, then fires the zone-change triggers together.
     */
    public static void commitDeferredCosts(final SpellAbility sa) {
        final Card hostCard = sa.getHostCard();
        if (hostCard == null) {
            return;
        }
        final Game game = hostCard.getGame();
        final CardZoneTable table = new CardZoneTable(game.getLastStateBattlefield(), game.getLastStateGraveyard());
        final Map<AbilityKey, Object> params = AbilityKey.newMap();
        AbilityKey.addCardZoneTableParams(params, table);

        for (final Card c : pendingDelved(hostCard)) {
            c.setUsedToPay(false);
            final Card d = game.getAction().exile(c, null, params);
            hostCard.addExiledCard(d);
            d.setExiledWith(hostCard);
            d.setExiledBy(hostCard.getController());
            d.setExiledSA(sa);
        }
        final Card offering = sa.getSacrificedAsOffering();
        if (offering != null && offering.isUsedToPay()) {
            offering.setUsedToPay(false);
            game.getAction().sacrifice(new CardCollection(offering), sa, false, params);
            sa.resetSacrificedAsOffering();
        }
        final Card emerge = sa.getSacrificedAsEmerge();
        if (emerge != null && emerge.isUsedToPay()) {
            emerge.setUsedToPay(false);
            game.getAction().sacrifice(new CardCollection(emerge), sa, false, params);
            sa.setSacrificedAsEmerge(game.getChangeZoneLKIInfo(emerge));
        }
        if (!table.isEmpty()) {
            table.triggerChangesZoneAll(game, sa);
        }
    }
}
