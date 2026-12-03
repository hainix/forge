package forge.game.event;

import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.zone.Zone;
import forge.game.zone.ZoneView;
import forge.util.TextUtil;

// moxgate (Forge Truth E4): {@code cause} is why the engine made the move (draw, mill, state-based
// action, destroy, sacrifice), stated at the site that knows; ZoneChangeCause.NONE when none did.
public record GameEventCardChangeZone(CardView card, ZoneView from, ZoneView to, ZoneChangeCause cause) implements GameEvent {

    public GameEventCardChangeZone {
        if (cause == null) {
            cause = ZoneChangeCause.NONE;
        }
    }

    public GameEventCardChangeZone(CardView card, ZoneView from, ZoneView to) {
        this(card, from, to, ZoneChangeCause.NONE);
    }

    public GameEventCardChangeZone(Card card, Zone zoneFrom, Zone zoneTo) {
        this(card, zoneFrom, zoneTo, ZoneChangeCause.NONE);
    }

    public GameEventCardChangeZone(Card card, Zone zoneFrom, Zone zoneTo, ZoneChangeCause cause) {
        this(CardView.get(card),
             zoneFrom == null ? null : zoneFrom.getView(),
             zoneTo == null ? null : zoneTo.getView(),
             cause);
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
        final String fromStr = from != null ? "" + from.zoneType() : "null";
        final String toStr = to != null ? "" + to.zoneType() : "null";
        return TextUtil.concatWithSpace("" + card, ":", TextUtil.enclosedBracket(fromStr), "->", TextUtil.enclosedBracket(toStr));
    }
}
