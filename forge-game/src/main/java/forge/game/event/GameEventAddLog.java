package forge.game.event;

import forge.game.EventFacts;
import forge.game.GameLogEntryType;
import forge.game.card.Card;
import forge.game.card.CardView;

// moxgate (Forge Truth E4): the optional {@code facts} are what the code that wrote the row knew
// when it wrote it (EventFacts); null for every stock row.
public record GameEventAddLog(GameLogEntryType type, String message, CardView sourceCard, EventFacts facts) implements GameEvent {

    public GameEventAddLog(GameLogEntryType type, String message) {
        this(type, message, (CardView) null, null);
    }

    public GameEventAddLog(GameLogEntryType type, String message, CardView sourceCard) {
        this(type, message, sourceCard, null);
    }

    public GameEventAddLog(GameLogEntryType type, String message, Card card) {
        this(type, message, card != null ? CardView.get(card) : null, null);
    }

    public GameEventAddLog(GameLogEntryType type, String message, EventFacts facts) {
        this(type, message, (CardView) null, facts);
    }

    @Override
    public <T> T visit(IGameEventVisitor<T> visitor) {
        return visitor.visit(this);
    }
}
