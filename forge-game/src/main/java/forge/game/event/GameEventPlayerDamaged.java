package forge.game.event;

import forge.game.card.CardView;
import forge.game.player.PlayerView;

// moxgate (Forge Truth E4): {@code commander} is the real commander card whose commander-damage
// tally this hit raised by {@code amount} (null when it raised none: not combat damage from a
// commander, or a variant that ignores commander damage). Player.addDamageAfterPrevention knows
// it where the tally is written; nothing downstream has to diff the tally. {@code facts} is what the dealing
// code knew about the source (first-strike step, lifelink, blocked attacker): see DamageFacts.
public record GameEventPlayerDamaged(PlayerView target, CardView source, int amount, boolean combat, boolean infect, CardView commander,
                                     DamageFacts facts) implements GameEvent {

    public GameEventPlayerDamaged(PlayerView target, CardView source, int amount, boolean combat, boolean infect, CardView commander) {
        this(target, source, amount, combat, infect, commander, DamageFacts.NONE);
    }

    public GameEventPlayerDamaged(PlayerView target, CardView source, int amount, boolean combat, boolean infect) {
        this(target, source, amount, combat, infect, null, DamageFacts.NONE);
    }

    /* (non-Javadoc)
     * @see forge.game.event.GameEvent#visit(forge.game.event.IGameEventVisitor)
     */
    @Override
    public <T> T visit(IGameEventVisitor<T> visitor) {
        return visitor.visit(this);
    }

    /* (non-Javadoc)
     * @see java.lang.Object#toString()
     */
    @Override
    public String toString() {
        return "" + target + " took " + amount + (infect ? " infect" : combat ? " combat" : "") + " damage from " + source;
    }
}
