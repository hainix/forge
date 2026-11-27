package forge.game.mulligan;

import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

public class LondonMulligan extends AbstractMulligan {
    public LondonMulligan(Player p, boolean firstMullFree) {
        super(p, firstMullFree);
    }

    @Override
    public boolean canMulligan() {
        return !kept && tuckCardsDuringMulligan() <= player.getStartingHandSize();
    }

    // CR 103.5: a mulligan draws a new hand of the STARTING size (seven), not "up to your maximum
    // hand size". Sized from getMaxHandSize() the redraw shrank under any max-hand-size static on
    // the battlefield (Jin-Gitaxias, Core Augur: 7 - 7 = 0), and a Saga places its board BEFORE
    // the opening hand: "mulliganed down to 0 cards". The opening deal in GameAction already uses
    // getStartingHandSize(). (moxgate, br-20261024-a9abq1)
    @Override
    public int handSizeAfterNextMulligan() {
        return player.getStartingHandSize();
    }

    // London mulligan (CR 103.4c): a mulligan is "shuffle and draw a full hand", and the
    // bottoming happens WHEN YOU KEEP, not when you draw. Tucking here instead cost two
    // things: the player was asked to bottom cards from a hand they were about to throw
    // away (every extra mulligan re-asked), and the keep-or-mulligan decision was then made
    // on a SHORT hand, when the whole point of London is that you judge a full seven and
    // pay for it afterwards. Moved to keep() below. (moxgate, br-20260806-lyzc5n)
    @Override
    public void mulliganDraw() {
        player.drawCards(handSizeAfterNextMulligan());
    }

    // The tuck, at the only moment it is real. MulliganService calls keep() exactly once,
    // immediately after the player confirms, and it already passes this same count into the
    // keep prompt (`mulliganKeepHand(firstPlayer, tuckCardsDuringMulligan())`) — so the
    // prompt was already promising a bottoming that had in fact happened turns earlier.
    // Overriding keep() is the hierarchy's own idiom; HoustonMulligan does it already.
    @Override
    public void keep() {
        super.keep();
        final int tuckingCards = tuckCardsDuringMulligan();
        if (tuckingCards <= 0) {
            return;
        }
        final CardCollection hand = new CardCollection(player.getCardsIn(ZoneType.Hand));
        for (final Card c : player.getController().tuckCardsViaMulligan(hand, tuckingCards)) {
            player.getGame().getAction().moveToLibrary(c, -1, null);
        }
    }

    @Override
    public int tuckCardsDuringMulligan() {
        if (timesMulliganed == 0) {
            return 0;
        }

        int extraCard = firstMulliganFree ? 1 : 0;
        return timesMulliganed - extraCard;
    }
}
