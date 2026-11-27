package forge.game.mulligan;

import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

public class HoustonMulligan extends AbstractMulligan {

    private static final int TUCK_COUNT = 3;

    // CR 103.5: a mulligan draws a new hand of the STARTING size (seven), not "up to your maximum
    // hand size". Sized from getMaxHandSize() the redraw shrank under any max-hand-size static on
    // the battlefield (Jin-Gitaxias, Core Augur: 7 - 7 = 0), and a Saga places its board BEFORE
    // the opening hand: "mulliganed down to 0 cards". The opening deal in GameAction already uses
    // getStartingHandSize(). (moxgate, br-20261024-a9abq1)
    @Override
    public int handSizeAfterNextMulligan() {
        return player.getStartingHandSize();
    }

    public HoustonMulligan(Player p, boolean firstMullFree) {
        super(p, firstMullFree);
    }

    public int tuckCardsDuringMulligan() {
        return TUCK_COUNT;
    }

    public void beforeFirstMulligan() {
        player.drawCards(TUCK_COUNT);
    }

    @Override
    public void keep() {
        super.keep();
        CardCollection hand = new CardCollection(player.getCardsIn(ZoneType.Hand));
        for (final Card c : player.getController().tuckCardsViaMulligan(hand, tuckCardsDuringMulligan())) {
            player.getGame().getAction().moveToLibrary(c, -1, null);
        }
    }

    @Override
    public boolean canMulligan() {
        return false;
    }
}