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

import forge.card.mana.ManaAtom;
import forge.game.EngineLimits;
import forge.game.card.Card;
import forge.game.mana.Mana;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.List;

/**
 * The Class CostAddMana.
 */
public class CostAddMana extends CostPart {
    /**
     * Serializables need a version ID.
     */
    private static final long serialVersionUID = 1L;

    /**
     * CostCostAddMana.
     * @param amount
     */
    public CostAddMana(final String amount, final String type, final String description) {
        super(amount, type, description);
    }

    public int paymentOrder() { return 5; }

    /*
     * (non-Javadoc)
     * 
     * @see forge.card.cost.CostPart#toString()
     */
    @Override
    public final String toString() {
        final StringBuilder sb = new StringBuilder();
        final Integer i = this.convertAmount();
        sb.append("Add ").append(StringUtils.repeat("{" + this.getType() + "}", forge.game.EngineLimits.costCopies(i)) /* moxgate 0141: at most COST_PIPS_PER_SHARD of text */);
        return sb.toString();
    }

    /*
     * (non-Javadoc)
     * 
     * @see
     * forge.card.cost.CostPart#canPay(forge.card.spellability.SpellAbility,
     * forge.Card, forge.Player, forge.card.cost.Cost)
     */
    @Override
    public final boolean canPay(final SpellAbility ability, final Player payer, final boolean effect) {
        return true;
    }

    @Override
    public boolean payAsDecided(Player ai, PaymentDecision decision, SpellAbility sa, final boolean effect) {
        Card source = sa.getHostCard();

        List<Mana> manaProduced = new ArrayList<>();
        final String type = this.getType();
        // moxgate 0141: one Mana object per unit, so the total is at most MANA_PER_ACTIVATION (the pool holds no more than that)
        final int unitsWanted = decision.c <= 0 ? 0 : StringUtils.isNumeric(type)
                ? EngineLimits.saturatingTimes(decision.c, EngineLimits.parseSaturating(type)) : decision.c;
        if (unitsWanted > EngineLimits.MANA_PER_ACTIVATION) {
            EngineLimits.note(EngineLimits.Kind.MANA, ai.getGame());
        }
        for (int n = 0; n < decision.c && manaProduced.size() < EngineLimits.MANA_PER_ACTIVATION; n++) {
            if (StringUtils.isNumeric(type)) {
                for (int i = Math.min(EngineLimits.parseSaturating(type), EngineLimits.MANA_PER_ACTIVATION);
                        i > 0 && manaProduced.size() < EngineLimits.MANA_PER_ACTIVATION; i--) {
                    manaProduced.add(new Mana((byte)ManaAtom.COLORLESS, source, null, ai));
                }
            } else {
                byte attemptedMana = ManaAtom.fromName(type);
                // Commander rules removed mana generation to avoid colorless abusese
                /*
                if (cid != null) {
                    if (!cid.hasAnyColor(attemptedMana)) {
                        attemptedMana = (byte)ManaAtom.COLORLESS;
                    }
                }*/
                manaProduced.add(new Mana(attemptedMana, source, null, ai));
            }
        }
        ai.getManaPool().addMana(manaProduced);
        return true;
    }

    @Override
    public <T> T accept(ICostVisitor<T> visitor) {
        return visitor.visit(this);
    }
}
