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

import forge.game.RefusalReasonSink;
import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.TriggerType;

import java.util.Map;

/**
 * The Class CostTap.
 */
public class CostTap extends CostPart {

    /**
     * Serializables need a version ID.
     */
    private static final long serialVersionUID = 1L;

    /**
     * Instantiates a new cost tap.
     */
    public CostTap() {
    }

    public int paymentOrder() { return -1; }

    @Override
    public boolean isUndoable() { return true; }

    @Override
    public boolean isReusable() { return true; }

    @Override
    public boolean isRenewable() { return true; }

    @Override
    public final String toString() {
        return "{T}";
    }

    @Override
    public final void refund(final Card source) {
        source.setTapped(false);
    }

    @Override
    public final boolean canPay(final SpellAbility ability, final Player payer, final boolean effect) {
        final Card source = ability.getHostCard();
        if (!source.canTap()) {
            return RefusalReasonSink.no("costTap", source, "why", "cantTap");
        }
        if (source.isAbilitySick()) {
            return RefusalReasonSink.no("costTapSick", source);
        }
        return true;
    }

    @Override
    public boolean payAsDecided(Player payer, PaymentDecision decision, SpellAbility ability, final boolean effect) {
        // moxgate patch 0013: Card.tap() returns false (a documented no-op) when the card is
        // ALREADY tapped, but this method used to swallow that signal and return true
        // unconditionally. A single-threaded desktop client never notices, because canPay()
        // (checked immediately before payment) and payAsDecided() are effectively atomic there.
        // Moxgate's networked host is not: a re-dispatched/duplicate manual mana-tap click (a
        // stale weakSelectables re-offer, a race against the per-window pay FIFO's own
        // in-flight tap) can reach a SECOND payAsDecided for the same source before the FIRST
        // tap has been recorded. Under the old unconditional `true`, that second call paid its
        // {T} sub-cost for free, and the ability's own mana effect then added a full extra unit
        // of PHANTOM mana with no physical source behind it — silently covering what should have
        // been a DIFFERENT, still-untapped source's contribution and leaving that other source
        // stranded on the battlefield (untapped, unconsumed), one mana short of nothing:
        // br-20260815-second-treasure-stalls-mid-payment, where a second Treasure token sat
        // unsacrificed while its own sacrifice ability logged as if activated. Propagating tap()'s
        // real result makes a redundant activation attempt fail the cost cleanly (no mana, no
        // state change) instead of fabricating value — CostPayment.payCost/payComputerCosts
        // already treat a false payAsDecided as "this cost part failed," so the surrounding
        // ability simply does not resolve for that (redundant) attempt.
        Card hostCard = ability.getHostCard();
        if (!hostCard.tap(ability, payer)) {
            return false;
        }
        final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
        runParams.put(AbilityKey.Cards, new CardCollection(hostCard));
        payer.getGame().getTriggerHandler().runTrigger(TriggerType.TapAll, runParams, false);
        return true;
    }

    public <T> T accept(ICostVisitor<T> visitor) {
        return visitor.visit(this);
    }
}
