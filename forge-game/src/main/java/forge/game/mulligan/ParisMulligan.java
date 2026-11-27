package forge.game.mulligan;

import forge.game.player.Player;
import forge.game.zone.ZoneType;

public class ParisMulligan extends AbstractMulligan {
    public ParisMulligan(Player p, boolean firstMullFree) {
        super(p, firstMullFree);
    }

    public boolean canMulligan() {
        return !kept && !player.getZone(ZoneType.Hand).isEmpty();
    }

    // CR 103.5: a mulligan draws a new hand of the STARTING size (seven), not "up to your maximum
    // hand size". Sized from getMaxHandSize() the redraw shrank under any max-hand-size static on
    // the battlefield (Jin-Gitaxias, Core Augur: 7 - 7 = 0), and a Saga places its board BEFORE
    // the opening hand: "mulliganed down to 0 cards". The opening deal in GameAction already uses
    // getStartingHandSize(). (moxgate, br-20261024-a9abq1)
    public int handSizeAfterNextMulligan() {
        int extraCard = firstMulliganFree ? 1 : 0;

        return player.getStartingHandSize() - timesMulliganed + extraCard;
    }
}
