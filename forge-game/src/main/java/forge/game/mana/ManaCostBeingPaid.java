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
package forge.game.mana;

import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.IParserManaCost;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.util.IterableUtil;
import org.apache.commons.lang3.StringUtils;

import java.util.*;
import java.util.Map.Entry;
import java.util.function.Predicate;

/**
 * <p>
 * ManaCostBeingPaid class.
 * </p>
 * 
 * @author Forge
 * @version $Id$
 */
public class ManaCostBeingPaid {
    private class ManaCostBeingPaidIterator implements IParserManaCost {
        private Iterator<ManaCostShard> mch;
        private ManaCostShard nextShard = null;
        private int remainingShards = 0;
        private boolean hasSentX = false;

        public ManaCostBeingPaidIterator() {
            mch = unpaidShards.keySet().iterator();
        }

        @Override
        public void remove() {
            throw new UnsupportedOperationException();
        }

        @Override
        public ManaCostShard next() {
            if (remainingShards == 0) {
                throw new UnsupportedOperationException("All shards were depleted, call hasNext()");
            }
            remainingShards--;
            return nextShard;
        }

        @Override
        public boolean hasNext() {
            if (remainingShards > 0) { return true; }
            if (!hasSentX) {
                if (nextShard != ManaCostShard.X && cntX > 0) {
                    nextShard = ManaCostShard.X;
                    remainingShards = cntX;
                    return true;
                }
                else {
                    hasSentX = true;
                }
            }
            if (!mch.hasNext()) { return false; }

            nextShard = mch.next();
            if (nextShard == ManaCostShard.GENERIC) {
                return this.hasNext(); // skip generic
            }
            remainingShards = unpaidShards.get(nextShard).totalCount;
            return true;
        }

        @Override
        public int getTotalGenericCost() {
            ShardCount c = unpaidShards.get(ManaCostShard.GENERIC);
            if (c == null) {
                return unpaidShards.isEmpty() && cntX == 0 ? -1 : 0;
            }
            return c.totalCount;
        }
    }

    private class ShardCount {
        private int xCount;
        private int totalCount;

        private ShardCount() {
        }
        private ShardCount(ShardCount copy) {
            xCount = copy.xCount;
            totalCount = copy.totalCount;
        }

        @Override
        public String toString() {
            return "{x=" + xCount + " total=" + totalCount + "}";
        }
    }

    private final Map<ManaCostShard, ShardCount> unpaidShards = new EnumMap<>(ManaCostShard.class);
    private Map<String, Integer> xManaCostPaidByColor;
    private byte sunburstMap = 0;
    private int cntX = 0;

    /**
     * Copy constructor
     * @param manaCostBeingPaid
     */
    public ManaCostBeingPaid(ManaCostBeingPaid manaCostBeingPaid) {
        for (Entry<ManaCostShard, ShardCount> m : manaCostBeingPaid.unpaidShards.entrySet()) {
            unpaidShards.put(m.getKey(), new ShardCount(m.getValue()));
        }
        if (manaCostBeingPaid.xManaCostPaidByColor != null) {
            xManaCostPaidByColor = Maps.newHashMap(manaCostBeingPaid.xManaCostPaidByColor);
        }
        sunburstMap = manaCostBeingPaid.sunburstMap;
        cntX = manaCostBeingPaid.cntX;
    }

    /**
     * Moxgate (zero-waste pass, patch 0013): put this cost back to the state of {@code o}. A test or failed payment
     * mutates the cost it is handed; the caller that re-solves restores it first.
     */
    public void restoreFrom(ManaCostBeingPaid o) {
        unpaidShards.clear();
        for (Entry<ManaCostShard, ShardCount> m : o.unpaidShards.entrySet()) {
            unpaidShards.put(m.getKey(), new ShardCount(m.getValue()));
        }
        xManaCostPaidByColor = o.xManaCostPaidByColor == null ? null : Maps.newHashMap(o.xManaCostPaidByColor);
        sunburstMap = o.sunburstMap;
        cntX = o.cntX;
    }

    public ManaCostBeingPaid(ManaCost manaCost) {
        if (manaCost == null) { return; }
        for (ManaCostShard shard : manaCost) {
            if (shard == ManaCostShard.X) {
                cntX = Math.min(cntX + 1, forge.game.EngineLimits.COST_PIPS_PER_SHARD); // moxgate 0141
            } else {
                increaseShard(shard, 1, false);
            }
        }
        increaseGenericMana(manaCost.getGenericCost());
    }

    public Map<String, Integer> getXManaCostPaidByColor() {
        return xManaCostPaidByColor;
    }

    public final int getSunburst() {
        return ColorSet.fromMask(sunburstMap).countColors();
    }

    public final byte getColorsPaid() {
        return sunburstMap;
    }

    public final boolean containsPhyrexianMana() {
        for (ManaCostShard shard : unpaidShards.keySet()) {
            if (shard.isPhyrexian()) {
                return true;
            }
        }
        return false;
    }

    public final boolean containsOnlyPhyrexianMana() {
        for (ManaCostShard shard : unpaidShards.keySet()) {
            if (!shard.isPhyrexian()) {
                return false;
            }
        }
        return true;
    }

    public final boolean payPhyrexian() {
        ManaCostShard phy = null;
        for (ManaCostShard mcs : unpaidShards.keySet()) {
            if (mcs.isPhyrexian()) {
                phy = mcs;
                break;
            }
        }

        if (phy == null) {
            return false;
        }

        decreaseShard(phy, 1);
        return true;
    }

    // takes a Short Color and returns true if it exists in the mana cost.
    // Easier for split costs
    public final boolean needsColor(final byte colorMask, final ManaPool pool) {
        for (ManaCostShard shard : unpaidShards.keySet()) {
            if (shard == ManaCostShard.GENERIC) {
                continue;
            }
            if (shard.isOr2Generic()) {
                if ((shard.getColorMask() & colorMask) != 0) {
                    return true;
                }
            }
            else if (pool.canPayForShardWithColor(shard, colorMask)) {
                return true;
            }
        }
        return false;
    }

    // isNeeded(String) still used by the Computer, might have problems activating Snow abilities
    public final boolean isAnyPartPayableWith(byte colorMask, final ManaPool pool) {
        for (ManaCostShard shard : unpaidShards.keySet()) {
            if (pool.canPayForShardWithColor(shard, colorMask)) {
                return true;
            }
        }
        return false;
    }

    public final boolean isNeeded(final Mana paid, final ManaPool pool) {
        for (ManaCostShard shard : unpaidShards.keySet()) {
            if (canBePaidWith(shard, paid, pool, xManaCostPaidByColor)) {
                return true;
            }
        }
        return false;
    }

    public final boolean isPaid() {
        return unpaidShards.isEmpty();
    }

    public final void setXManaCostPaid(final int xPaid, final String xColor) {
        int xCost = forge.game.EngineLimits.saturatingTimes(xPaid, cntX); // moxgate 0141: saturating; increaseShard caps the count
        cntX = 0;

        ManaCostShard shard;
        if (StringUtils.isEmpty(xColor)) {
            shard = ManaCostShard.GENERIC;
        } else {
            shard = ManaCostShard.parseNonGeneric(xColor);
        }
        increaseShard(shard, xCost, true);
    }

    public final void increaseGenericMana(final int toAdd) {
        increaseShard(ManaCostShard.GENERIC, toAdd, false);
    }
    public final void increaseShard(final ManaCostShard shard, final int toAdd) {
        increaseShard(shard, toAdd, false);
    }
    private void increaseShard(final ManaCostShard shard, final int toAdd, final boolean forX) {
        if (toAdd <= 0) { return; }

        ShardCount sc = unpaidShards.computeIfAbsent(shard, k -> new ShardCount());
        // moxgate 0141: a shard holds at most COST_PIPS_PER_SHARD pips, summed saturating. Every per-unit expansion of a cost (the
        // shard list, toString, the iterator behind toManaCost, the AI and the pay window) is bounded by this one stored count; a
        // cumulative upkeep of 2^31 - 1 age counters was a 4 GB list (r3 OOM 2026-11-27).
        if (forX) {
            sc.xCount = Math.min(forge.game.EngineLimits.saturatingPlus(sc.xCount, toAdd), forge.game.EngineLimits.COST_PIPS_PER_SHARD);
        }
        sc.totalCount = Math.min(forge.game.EngineLimits.saturatingPlus(sc.totalCount, toAdd), forge.game.EngineLimits.COST_PIPS_PER_SHARD);
    }

    public final void decreaseGenericMana(final int manaToSubtract) {
        decreaseShard(ManaCostShard.GENERIC, manaToSubtract);
    }

    public final void decreaseShard(final ManaCostShard shard, final int manaToSubtract) {
        if (manaToSubtract <= 0) {
            return;
        }

        ShardCount sc = unpaidShards.get(shard);
        if (sc == null) {
            // only special rules for Mono Color Shards and for Generic
            if (!shard.isMonoColor() && shard != ManaCostShard.GENERIC) {
                return;
            }
            int otherSubtract = manaToSubtract;
            List<ManaCostShard> toRemove = Lists.newArrayList();

            //TODO move that for parts into extra function if able

            // try to remove multicolored hybrid shards
            // for that, this shard need to be mono colored
            if (shard.isMonoColor()) {
                for (Entry<ManaCostShard, ShardCount> e : unpaidShards.entrySet()) {
                    final ManaCostShard eShard = e.getKey();
                    sc = e.getValue();
                    if (eShard != ManaCostShard.COLORED_X && eShard.isOfKind(shard.getShard()) && eShard.isMultiColor()) {
                        if (otherSubtract >= sc.totalCount) {
                            otherSubtract -= sc.totalCount;
                            sc.xCount = sc.totalCount = 0;
                            toRemove.add(eShard);
                        } else {
                            sc.totalCount -= otherSubtract;
                            if (sc.xCount > sc.totalCount) {
                                sc.xCount = sc.totalCount;
                            }
                            // nothing more left in otherSubtract: spend it, so the next
                            // hybrid-family loop below cannot consume the same pip again
                            otherSubtract = 0;
                            break;
                        }
                    }
                }

                // try to remove 2 generic hybrid shards with colored shard
                for (Entry<ManaCostShard, ShardCount> e : unpaidShards.entrySet()) {
                    final ManaCostShard eShard = e.getKey();
                    sc = e.getValue();
                    if (eShard.isOfKind(shard.getShard()) && eShard.isOr2Generic()) {
                        if (otherSubtract >= sc.totalCount) {
                            otherSubtract -= sc.totalCount;
                            sc.xCount = sc.totalCount = 0;
                            toRemove.add(eShard);
                        } else {
                            sc.totalCount -= otherSubtract;
                            if (sc.xCount > sc.totalCount) {
                                sc.xCount = sc.totalCount;
                            }
                            // nothing more left in otherSubtract: spend it, so the next
                            // hybrid-family loop below cannot consume the same pip again
                            otherSubtract = 0;
                            break;
                        }
                    }
                }

                // try to remove colorless hybrid shards with colored shard
                for (Entry<ManaCostShard, ShardCount> e : unpaidShards.entrySet()) {
                    final ManaCostShard eShard = e.getKey();
                    sc = e.getValue();
                    if (eShard.isOfKind(shard.getShard()) && eShard.isColorless()) {
                        if (otherSubtract >= sc.totalCount) {
                            otherSubtract -= sc.totalCount;
                            sc.xCount = sc.totalCount = 0;
                            toRemove.add(eShard);
                        } else {
                            sc.totalCount -= otherSubtract;
                            if (sc.xCount > sc.totalCount) {
                                sc.xCount = sc.totalCount;
                            }
                            // nothing more left in otherSubtract: spend it, so the next
                            // hybrid-family loop below cannot consume the same pip again
                            otherSubtract = 0;
                            break;
                        }
                    }
                }

                // try to remove phyrexian shards with colored shard
                for (Entry<ManaCostShard, ShardCount> e : unpaidShards.entrySet()) {
                    final ManaCostShard eShard = e.getKey();
                    sc = e.getValue();
                    if (eShard.isOfKind(shard.getShard()) && eShard.isPhyrexian()) {
                        if (otherSubtract >= sc.totalCount) {
                            otherSubtract -= sc.totalCount;
                            sc.xCount = sc.totalCount = 0;
                            toRemove.add(eShard);
                        } else {
                            sc.totalCount -= otherSubtract;
                            if (sc.xCount > sc.totalCount) {
                                sc.xCount = sc.totalCount;
                            }
                            // nothing more left in otherSubtract: spend it, so the next
                            // hybrid-family loop below cannot consume the same pip again
                            otherSubtract = 0;
                            break;
                        }
                    }
                }
            } else if (shard == ManaCostShard.GENERIC) {
                // try to remove 2 generic hybrid shards WITH generic shard
                int shardAmount = otherSubtract / 2;
                for (Entry<ManaCostShard, ShardCount> e : unpaidShards.entrySet()) {
                    final ManaCostShard eShard = e.getKey();
                    sc = e.getValue();
                    if (eShard.isOr2Generic()) {
                        if (shardAmount >= sc.totalCount) {
                            shardAmount -= sc.totalCount;
                            otherSubtract -= sc.totalCount * 2;
                            sc.xCount = sc.totalCount = 0;
                            toRemove.add(eShard);
                        } else {
                            sc.totalCount -= shardAmount;
                            if (sc.xCount > sc.totalCount) {
                                sc.xCount = sc.totalCount;
                            }
                            // nothing more left in otherSubtract
                            break;
                        }
                    } else if (sc.xCount > 0) { // X part that can only be paid by specific color
                        if (otherSubtract >= sc.xCount) {
                            otherSubtract -= sc.xCount;
                            sc.totalCount -= sc.xCount;
                            sc.xCount = 0;
                            if (sc.totalCount == 0) {
                                toRemove.add(eShard);
                            }
                        } else {
                            sc.totalCount -= otherSubtract;
                            sc.xCount -= otherSubtract;
                            // nothing more left in otherSubtract
                            break;
                        }
                    }
                }
            }

            unpaidShards.keySet().removeAll(toRemove);
            //System.out.println("Tried to subtract a " + shard.toString() + " shard that is not present in this ManaCostBeingPaid");
            return;
        }

        int difference = manaToSubtract - sc.totalCount;

        if (manaToSubtract >= sc.totalCount) {
            sc.xCount = 0;
            sc.totalCount = 0;
            unpaidShards.remove(shard);
            // try to remove difference from the rest
            this.decreaseShard(shard, difference);
            return;
        }

        sc.totalCount -= manaToSubtract;
        if (sc.xCount > sc.totalCount) {
            sc.xCount = sc.totalCount; //only decrease xCount if it would otherwise be greater than totalCount
        }
    }

    public final int getGenericManaAmount() {
        ShardCount sc = unpaidShards.get(ManaCostShard.GENERIC);
        if (sc != null) {
            return sc.totalCount;
        }
        return 0;
    }

    /**
     * <p>
     * addMana.
     * </p>
     * 
     * @param mana
     *            a {@link java.lang.String} object.
     * @return a boolean.
     */
    public final boolean ai_payMana(final String mana, final ManaPool pool) {
        final byte colorMask = ManaAtom.fromName(mana);
        if (!this.isAnyPartPayableWith(colorMask, pool)) {
            //System.out.println("ManaCost : addMana() error, mana not needed - " + mana);
            return false;
            //throw new RuntimeException("ManaCost : addMana() error, mana not needed - " + mana);
        }

        Predicate<ManaCostShard> predCanBePaid = ms -> {
            // Check Colored X and see if the color is already used
            if (ms == ManaCostShard.COLORED_X && !canColoredXShardBePaidByColor(MagicColor.toShortString(colorMask), xManaCostPaidByColor)) {
                return false;
            }
            return pool.canPayForShardWithColor(ms, colorMask);
        };

        return tryPayMana(colorMask, IterableUtil.filter(unpaidShards.keySet(), predCanBePaid), pool.getPossibleColorUses(colorMask)) != null;
    }

    /**
     * <p>
     * addMana.
     * </p>
     * 
     * @param mana
     *            a {@link forge.game.mana.Mana} object.
     * @return a boolean.
     */
    public final boolean payMana(final Mana mana, final ManaPool pool) {
        if (!this.isNeeded(mana, pool)) {
            throw new RuntimeException("ManaCost : addMana() error, mana not needed - " + mana);
        }

        Predicate<ManaCostShard> predCanBePaid = ms -> canBePaidWith(ms, mana, pool, xManaCostPaidByColor);

        byte inColor = mana.getColor();
        byte outColor = pool.getPossibleColorUses(inColor);
        Iterable<ManaCostShard> payable = IterableUtil.filter(unpaidShards.keySet(), predCanBePaid);
        if (moxPhyrexianGuard != null) {
            payable = moxSparePhyrexianPips(payable, mana, outColor);
        }
        return tryPayMana(inColor, payable, outColor, pool) != null;
    }

    // Moxgate (br-20261030-to3kzq, br-20261031-0ej00r): a hand click may spend a floating mana on a Phyrexian pip
    // only while the rest can still pay everything that is not a Phyrexian pip. The rank below puts a Phyrexian pip
    // (8) above generic (2), so BBBB clicked before the life click paid three {B/P} and one {1} of K'rrik's
    // {4}{B/P}{B/P}{B/P}, left {1} for the two {C} and no pip for life: stranded. The player chooses how a cost is
    // paid (CR 601.2h, 107.4f), and 2 life is theirs to spend, so the mana goes on the generic part whenever
    // finishing by life needs it there. Armed by InputPayMana around ONE human click only (null = the stock rank for
    // the AI payer, Auto, ManaPlanner and every other caller); the predicate is asked "may this mana pay a pip?".
    private Predicate<Mana> moxPhyrexianGuard = null;

    public void setMoxPhyrexianGuard(final Predicate<Mana> guard) {
        this.moxPhyrexianGuard = guard;
    }

    private Iterable<ManaCostShard> moxSparePhyrexianPips(final Iterable<ManaCostShard> payable, final Mana mana,
                                                          final byte outColor) {
        int phyRank = Integer.MIN_VALUE;
        int otherRank = Integer.MIN_VALUE;
        for (final ManaCostShard s : payable) {
            final int rank = getPayPriority(s, outColor);
            if (s.isPhyrexian()) {
                phyRank = Math.max(phyRank, rank);
            } else {
                otherRank = Math.max(otherRank, rank);
            }
        }
        // only a click that would really take a pip over something else is a question
        if (phyRank == Integer.MIN_VALUE || otherRank == Integer.MIN_VALUE || otherRank >= phyRank
                || moxPhyrexianGuard.test(mana)) {
            return payable;
        }
        final List<ManaCostShard> spared = Lists.newArrayList();
        for (final ManaCostShard s : payable) {
            if (!s.isPhyrexian()) {
                spared.add(s);
            }
        }
        return spared;
    }

    public final ManaCostShard payManaViaConvoke(final byte color) {
        Predicate<ManaCostShard> predCanBePaid = ms -> !ms.isSnow() && !ms.isColorless() && ms.canBePaidWithManaOfColor(color);
        return tryPayMana(color, IterableUtil.filter(unpaidShards.keySet(), predCanBePaid), (byte)0xFF);
    }

    // Moxgate: which of several equal-priority shards one unit of mana pays. Without it the tie goes
    // to declaration order, so colorless mana paying Ulalek's {C/W}{C/U}{C/B}{C/R}{C/G} filled {C/B}
    // before the only {B} source was reached, leaving {C/R} or {C/G} unpayable
    // (br-20260906-ulalek-eldrazi-temple-restricted-mana). The AI mana solver sets this around one
    // source's payment only: the shard it chose that source for, then the rest by fewest remaining
    // sources. Null (every other caller, the manual pay window included) keeps the stock behaviour.
    private List<ManaCostShard> moxShardTieBreak = null;

    public void setMoxShardTieBreak(final List<ManaCostShard> order) {
        this.moxShardTieBreak = order;
    }

    public ManaCostShard getShardToPayByPriority(Iterable<ManaCostShard> payableShards, byte possibleUses) {
        return getShardToPayByPriority(payableShards, possibleUses, null);
    }

    // Moxgate (br-20260930-xlsofq): when nobody installed a tie-break, a mana paid out of a player's POOL goes to the
    // tied shard that the FEWEST of the colours the player can still get can pay. Leyline of the Guildpact costs
    // {G/W}{G/U}{B/G}{R/G}; with U, B, R, G floating, a G spent first would land on {B/G} (declared before {G/W}) and strand
    // {G/W}, which only G can pay. Scarcest-first spends the mana nothing else can pay where it is needed. Equally scarce
    // shards keep the stock (declaration) order, so every cost without such a tie behaves exactly as upstream.
    private ManaCostShard getShardToPayByPriority(Iterable<ManaCostShard> payableShards, byte possibleUses, ManaPool pool) {
        List<ManaCostShard> choice = Lists.newArrayList();
        int priority = Integer.MIN_VALUE;
        for (ManaCostShard toPay : payableShards) {
            // if m is a better to pay than choice
            int toPayPriority = getPayPriority(toPay, possibleUses);
            if (toPayPriority > priority) {
                priority = toPayPriority;
                choice.clear();
            }
            if (toPayPriority == priority) {
                choice.add(toPay);
            }
        }
        if (choice.isEmpty()) {
            return null;
        }
        if (choice.size() > 1 && moxShardTieBreak != null) {
            for (ManaCostShard preferred : moxShardTieBreak) {
                if (choice.contains(preferred)) {
                    return preferred;
                }
            }
        } else if (choice.size() > 1 && pool != null) {
            final byte available = pool.availableColors();
            ManaCostShard scarcest = null;
            int fewest = Integer.MAX_VALUE;
            for (ManaCostShard candidate : choice) {
                if (candidate == ManaCostShard.GENERIC || candidate == ManaCostShard.X) {
                    continue;
                }
                int payers = 0;
                for (byte color : MagicColor.WUBRGC) {
                    if ((available & color) != 0 && candidate.canBePaidWithManaOfColor(color)) {
                        payers++;
                    }
                }
                if (payers < fewest) {
                    fewest = payers;
                    scarcest = candidate;
                }
            }
            if (scarcest != null) {
                return scarcest;
            }
        }

        return Iterables.getFirst(choice, null);
    }

    private ManaCostShard tryPayMana(final byte colorMask, Iterable<ManaCostShard> payableShards, byte possibleUses) {
        return tryPayMana(colorMask, payableShards, possibleUses, null);
    }

    private ManaCostShard tryPayMana(final byte colorMask, Iterable<ManaCostShard> payableShards, byte possibleUses, ManaPool pool) {
        ManaCostShard chosenShard = getShardToPayByPriority(payableShards, possibleUses, pool);
        if (chosenShard == null) {
            return null;
        }
        ShardCount sc = unpaidShards.get(chosenShard);
        if (sc != null && sc.xCount > 0) {
            //if there's any X part of the cost for the chosen shard, pay it off first and track what color was spent to pay X
            sc.xCount--;
            String color = MagicColor.toShortString(colorMask);
            if (xManaCostPaidByColor == null) {
                xManaCostPaidByColor = Maps.newHashMap();
            }
            xManaCostPaidByColor.merge(color, 1, Integer::sum);
        }

        decreaseShard(chosenShard, 1);
        if (chosenShard.isOr2Generic() && ( 0 == (chosenShard.getColorMask() & possibleUses) )) {
            this.increaseGenericMana(1);
        }

        this.sunburstMap |= colorMask;
        return chosenShard;
    }

    private static int getPayPriority(final ManaCostShard bill, final byte paymentColor) {
        if (bill == ManaCostShard.GENERIC) {
            return 2;
        }

        if (bill.isMonoColor()) {
            if (bill.isOr2Generic()) {
                // The generic portion of a 2/Colored mana, should be lower priority than generic mana
                return !ColorSet.fromMask(bill.getColorMask() & paymentColor).isColorless() ? 9 : 1;
            }
            if (bill.isPhyrexian()) {
                return 8;
            }
            return 10;
        }
        return 5;
    }

    public static boolean canColoredXShardBePaidByColor(String color, Map<String, Integer> xManaCostPaidByColor) {
        if (xManaCostPaidByColor != null && xManaCostPaidByColor.get(color) != null) {
            return false;
        }
        return true;
    }

    private static boolean canBePaidWith(final ManaCostShard shard, final Mana mana, final ManaPool pool, Map<String, Integer> xManaCostPaidByColor) {
        if (shard.isSnow() && !mana.isSnow()) {
            return false;
        }
        if (mana.isRestricted() && !mana.getManaAbility().meetsManaShardRestrictions(shard, mana.getColor())) {
        	return false;
        }

        // snow can be paid for any color
        if (shard.getColorMask() != 0 && mana.isSnow() && pool.isSnowForColor()) {
            return true;
        }

        // Check Colored X and see if the color is already used
        if (shard == ManaCostShard.COLORED_X && !canColoredXShardBePaidByColor(MagicColor.toShortString(mana.getColor()), xManaCostPaidByColor)) {
            return false;
        }

        byte color = mana.getColor();
        return pool.canPayForShardWithColor(shard, color);
    }

    public final void addManaCost(final ManaCost extra) {
        for (ManaCostShard shard : extra) {
            if (shard == ManaCostShard.X) {
                cntX = Math.min(cntX + 1, forge.game.EngineLimits.COST_PIPS_PER_SHARD); // moxgate 0141
            } else {
                increaseShard(shard, 1, false);
            }
        }
        increaseGenericMana(extra.getGenericCost());
    }

    /**
     * True when a mono-coloured {@code shard} that is NOT itself unpaid can still take a pip off
     * an unpaid hybrid-family shard of that colour: a multicolour hybrid ({U/B}), a 2-generic hybrid
     * ({2/W}), a colourless hybrid ({C/W}) or a Phyrexian pip ({U/P}). CR 601.2f lets a
     * {U} reduction reduce a {U/B} pip; without this {@link #subtractManaCost} spent the pip on
     * generic instead (or on nothing), so Aang's {W}{U}{B}{R}{G} reduction never freed
     * Waterlogged Teachings. {@link #decreaseShard} already knows how to remove these.
     */
    private boolean canReduceNonGenericShard(final ManaCostShard shard) {
        if (!shard.isMonoColor()) {
            return false;
        }
        for (final ManaCostShard e : unpaidShards.keySet()) {
            if (e != ManaCostShard.COLORED_X && e.isOfKind(shard.getShard())
                    && (e.isMultiColor() || e.isOr2Generic() || e.isColorless() || e.isPhyrexian())) {
                return true;
            }
        }
        return false;
    }

    public final void subtractManaCost(final ManaCost subThisManaCost) {
        for (ManaCostShard shard : subThisManaCost) {
            if (shard == ManaCostShard.X) {
                cntX--;
            }
            else if (unpaidShards.containsKey(shard) || canReduceNonGenericShard(shard)) {
                decreaseShard(shard, 1);
            }
            else {
                decreaseGenericMana(shard.getCmc());
            }
        }
        decreaseGenericMana(subThisManaCost.getGenericCost());
    }

    /**
     * Defensive copy of the unpaid shard keys, for DISPLAY ONLY.
     *
     * <p>Rendering a cost is a pure read that must ALWAYS produce a string. It is reached from
     * {@code InputPayMana.updateMessage} -> {@code InputPayManaOfCostPayment.getMessage} while a
     * payment can be landing on this same object from another thread (the moxgate host dispatches
     * a player's pay-window click on its own per-controller lane, and its headless
     * {@code invokeInEdtLater} runs the GUI callback INLINE on the game thread). {@code
     * unpaidShards} is a plain {@link java.util.HashMap}, so that read-during-mutation is
     * unsynchronized: it can hand back a null element or throw
     * {@link ConcurrentModificationException}. The old body was
     * {@code Lists.newArrayList(unpaidShards.keySet())} followed by {@code Collections.sort},
     * and a single null made the sort's {@code compareTo} throw NPE.
     *
     * <p>That NPE was not contained. It unwound out of {@code updateMessage} through
     * {@code InputSyncronizedBase.showAndWait} and {@code Match.startGame}, killing the game
     * thread mid-cast: the player's game ended with an error and the in-flight spell was lost.
     * Same shape as patches 0011/0012 (a trace-log call aborting the input lifecycle), so it gets
     * the same invariant: a DISPLAY path may never abort engine control flow.
     *
     * <p>Growing the list element-by-element also avoids {@code ArrayList(Collection)}'s
     * size()-then-fill, which can leave trailing nulls when the source shrinks underneath it.
     * Retried a couple of times so an ordinary interleaving still renders the true cost; the
     * empty fallback only ever costs one stale frame, which the next state change replaces.
     */
    private List<ManaCostShard> snapshotShardsForDisplay() {
        for (int attempt = 0; attempt < 3; attempt++) {
            final List<ManaCostShard> out = Lists.newArrayList();
            try {
                for (ManaCostShard shard : unpaidShards.keySet()) {
                    if (shard != null) {
                        out.add(shard);
                    }
                }
                return out;
            } catch (ConcurrentModificationException mutatedWhileRendering) {
                // A payment landed mid-copy. Retry: the cost is still perfectly renderable.
            }
        }
        return Lists.newArrayList();
    }

    /**
     * To string.
     *
     * @param addX
     *            the add x
     * @return the string
     */
    public final String toString(final boolean addX, final ManaPool pool) {
        // Boolean addX used to add Xs into the returned value
        final StringBuilder sb = new StringBuilder();

        // TODO Prepend a line about paying with any type/color if available
        if (addX) {
            for (int i = 0; i < this.getXcounter(); i++) {
                sb.append("{X}");
            }
        }

        int nGeneric = getGenericManaAmount();
        List<ManaCostShard> shards = snapshotShardsForDisplay();

        if (nGeneric > 0) {
            if (nGeneric <= 20) {
                sb.append("{").append(nGeneric).append("}");
            }
            else { //if no mana symbol exists for generic amount, use combination of symbols for each digit
                String genericStr = String.valueOf(nGeneric);
                for (int i = 0; i < genericStr.length(); i++) {
                    sb.append("{").append(genericStr.charAt(i)).append("}");
                }
            }
        }

        // Sort the keys to get a deterministic ordering.
        Collections.sort(shards);
        for (ManaCostShard shard : shards) {
            if (shard == ManaCostShard.GENERIC) {
                continue;
            }
            
            final String str = shard.toString();
            // Re-read defensively: the shard came from a snapshot, so a payment landing in
            // between can have retired it already and get() would hand back null. Skipping a
            // just-paid shard renders the cost the player is actually still on the hook for;
            // dereferencing it would throw and take the game thread down (see
            // snapshotShardsForDisplay).
            final ShardCount sc = unpaidShards.get(shard);
            final int count = sc == null ? 0 : sc.totalCount;
            for (int i = 0; i < count; i++) {
                sb.append(str);
            }
        }

        return sb.length() == 0 ? "0" : sb.toString();
    }

    /** {@inheritDoc} */
    @Override
    public final String toString() {
        return this.toString(true, null);
    }

    /**
     * <p>
     * getConvertedManaCost.
     * </p>
     * 
     * @return a int.
     */
    public final int getConvertedManaCost() {
        int cmc = 0;

        for (final Entry<ManaCostShard, ShardCount> s : this.unpaidShards.entrySet()) {
            cmc += s.getKey().getCmc() * s.getValue().totalCount;
        }
        return cmc;
    }

    public ManaCost toManaCost() {
        return new ManaCost(new ManaCostBeingPaidIterator());
    }

    public final int getXcounter() {
        return cntX;
    }

    public final List<ManaCostShard> getUnpaidShards() {
        List<ManaCostShard> result = new ArrayList<>();
        for (Entry<ManaCostShard, ShardCount> kv : unpaidShards.entrySet()) {
           for (int i = kv.getValue().totalCount; i > 0; i--) {
               result.add(kv.getKey());
           }
        }
        for (int i = cntX; i > 0; i--) {
            result.add(ManaCostShard.X);
        }
        return result;
    }

    public final void removeGenericMana() {
        unpaidShards.remove(ManaCostShard.GENERIC);
    }

    public Iterable<ManaCostShard> getDistinctShards() {
        return unpaidShards.keySet();
    }

    public int getUnpaidShards(ManaCostShard key) {
        ShardCount sc = unpaidShards.get(key);
        if (sc != null) {
            return sc.totalCount;
        }
        return 0;
    }

    public final byte getUnpaidColors() {
        byte result = 0;
        for (ManaCostShard s : unpaidShards.keySet()) {
            result |= s.getColorMask();
        }
        return result;
    }

    public boolean hasAnyKind(int kind) {
        for (Map.Entry<ManaCostShard, ShardCount> e : unpaidShards.entrySet()) {
            if (e.getKey().isOfKind(kind) && e.getValue().totalCount > e.getValue().xCount) {
                return true;
            }
        }
        return false;
    }
}
