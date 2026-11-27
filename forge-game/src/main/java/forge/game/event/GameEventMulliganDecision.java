package forge.game.event;

import java.util.List;

import forge.game.card.CardView;
import forge.game.player.PlayerView;

/**
 * Moxgate carried patch (hookfacts): a player's opening-hand decision, stated by the engine at the moment it is made
 * by {@code MulliganService.runPlayerMulligans}. {@code handSize} is the hand being judged (before any bottoming);
 * {@code kept} is true for a keep and false for a mulligan; {@code bottomed} is what a keep put on the bottom of the
 * library (London / Houston), in the order the engine moved it, empty otherwise. Without it a listener can only
 * reconstruct keeps from the Hand/Library moves before the first turn, since {@link GameEventMulligan} says only
 * "mulligan again".
 */
public record GameEventMulliganDecision(PlayerView player, int handSize, boolean kept, List<CardView> bottomed) implements GameEvent {

    @Override
    public <T> T visit(IGameEventVisitor<T> visitor) {
        return visitor.visit(this);
    }

    @Override
    public String toString() {
        return "" + player + (kept ? " keeps " : " mulligans ") + handSize + " cards";
    }
}
