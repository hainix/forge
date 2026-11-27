package forge.game.mulligan;

import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

public class OriginalMulligan extends AbstractMulligan {
    public OriginalMulligan(Player p, boolean firstMullFree) {
        super(p, firstMullFree);
    }

    public boolean canMulligan() {
        if (timesMulliganed > 0) {
            return false;
        }

        int totalCards = 0;
        int lands = 0;
        for(Card c : player.getCardsIn(ZoneType.Hand)) {
            if (c.isLand()) {
                lands++;
            }
            totalCards++;
        }

        return lands == 0 || lands == totalCards;
    }
    
    @Override
    public void revealPreMulligan(CardCollection toMulligan) {
        //for(Card card : toMulligan) {
            // TODO Reveal the cards. 
        //}
    }

    public void mulliganDraw() {
        player.drawCards(handSizeAfterNextMulligan());
    }

    // CR 103.5: a mulligan draws a new hand of the STARTING size (seven), not "up to your maximum
    // hand size". Sized from getMaxHandSize() the redraw shrank under any max-hand-size static on
    // the battlefield (Jin-Gitaxias, Core Augur: 7 - 7 = 0), and a Saga places its board BEFORE
    // the opening hand: "mulliganed down to 0 cards". The opening deal in GameAction already uses
    // getStartingHandSize(). (moxgate, br-20261024-a9abq1)
    public int handSizeAfterNextMulligan() {
        return player.getStartingHandSize();
    }
}
