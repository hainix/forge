package forge.game.event;

import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.util.Lang;
import forge.util.TextUtil;

/**
 * Moxgate carried patch: fired by {@code Player.payLife} right AFTER the life loss it caused
 * (so right after that loss's {@link GameEventPlayerLivesChanged}). {@code payLife} reaches
 * {@code loseLife} with a cause the bus never carries, so a cost payment (shockland, Bolas's
 * Citadel, Phyrexian mana) is otherwise indistinguishable from any other life loss.
 */
public record GameEventPlayerPaidLife(PlayerView player, int amount, CardView source) implements GameEvent {

    public GameEventPlayerPaidLife(Player player, int amount, Card source) {
        this(PlayerView.get(player), amount, source == null ? null : CardView.get(source));
    }

    @Override
    public <T> T visit(IGameEventVisitor<T> visitor) {
        return visitor.visit(this);
    }

    @Override
    public String toString() {
        return TextUtil.concatWithSpace(Lang.getInstance().getPossesive(player.getName()), "paid life:", String.valueOf(amount));
    }
}
