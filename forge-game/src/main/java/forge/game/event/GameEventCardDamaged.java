package forge.game.event;

import forge.game.card.CardView;

// moxgate (Forge Truth E4): {@code combat} is Card.addDamageAfterPrevention's own isCombat (CR 510
// combat damage as opposed to an effect's damage), the way GameEventPlayerDamaged has always said it.
// {@code facts} is what the dealing code knew about the source (first-strike step, lifelink, the attacker,
// whether it landed as counters): see DamageFacts.
public record GameEventCardDamaged(CardView card, CardView source, int amount, DamageType type, boolean combat,
                                   DamageFacts facts) implements GameEvent {

    public GameEventCardDamaged(CardView card, CardView source, int amount, DamageType type, boolean combat) {
        this(card, source, amount, type, combat, DamageFacts.NONE);
    }

    public GameEventCardDamaged(CardView card, CardView source, int amount, DamageType type) {
        this(card, source, amount, type, false, DamageFacts.NONE);
    }

    public enum DamageType {
        Normal, 
        M1M1Counters, 
        Deathtouch, 
        LoyaltyLoss
    }

    @Override
    public <T> T visit(IGameEventVisitor<T> visitor) {
        return visitor.visit(this);
    }

    /* (non-Javadoc)
     * @see java.lang.Object#toString()
     */
    @Override
    public String toString() {
        return "" + source + " dealt " + amount + " " + type + " damage to " + card;
    }
}
