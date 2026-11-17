package forge.game.card;

import forge.card.MagicColor;
import forge.game.ability.AbilityUtils;
import forge.game.cost.Cost;
import forge.game.mana.ManaConversionMatrix;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.staticability.StaticAbility;
import forge.util.Lang;
import org.apache.commons.lang3.StringUtils;

public final class CardPlayOption {
    public enum PayManaCost {
        /** Indicates the mana cost must be paid. */
        YES,
        /** Indicates the mana cost may not be paid. */
        NO
    }

    private final PlayerCollection players;
    private final StaticAbility sta;
    private final PayManaCost payManaCost;
    private final boolean withFlash;
    private final boolean grantsZonePermissions;
    private final Cost altManaCost;
    // moxgate 0135 (br-20261117-schzv8): for a cost-only option (MayPlayDontGrantZonePermissions) on a card that sits in a zone
    // it needs a permission to be cast from, the grant that permission came from. Set only on the per-cast copy
    // GameActionUtil.getMayPlaySpellOptions builds; StaticAbility.getMayPlayTurn counts the cast against that grant's limit.
    private final StaticAbility zoneGrantor;

    public CardPlayOption(final PlayerCollection players, final StaticAbility sta, final boolean withoutManaCost, final Cost altManaCost, final boolean withFlash, final boolean grantZonePermissions) {
        this(players, sta, withoutManaCost ? PayManaCost.NO : PayManaCost.YES, altManaCost, withFlash, grantZonePermissions, null);
    }
    private CardPlayOption(final PlayerCollection players, final StaticAbility sta, final PayManaCost payManaCost, final Cost altManaCost, final boolean withFlash,
                           final boolean grantZonePermissions, final StaticAbility zoneGrantor) {
        this.players = players;
        this.sta = sta;
        this.payManaCost = payManaCost;
        this.withFlash = withFlash;
        this.grantsZonePermissions = grantZonePermissions;
        this.altManaCost = altManaCost;
        this.zoneGrantor = zoneGrantor;
    }

    /** This option as used together with {@code grantor}, the static that lets the card be cast from its zone. */
    public CardPlayOption withZoneGrantor(final StaticAbility grantor) {
        return new CardPlayOption(players, sta, payManaCost, altManaCost, withFlash, grantsZonePermissions, grantor);
    }

    /** The grant whose permission this cast uses (a cost-only option's partner), or null. */
    public StaticAbility getZoneGrantor() {
        return zoneGrantor;
    }


    public PlayerCollection getPlayers() {
        return players;
    }

    public boolean appliesTo(final Player player) {
        return players.contains(player);
    }

    public Card getHost() {
        return sta.getHostCard();
    }

    public StaticAbility getAbility() {
        return sta;
    }

    public PayManaCost getPayManaCost() {
        return payManaCost;
    }

    public boolean isIgnoreManaCostColor() {
        return sta.hasParam("MayPlayIgnoreColor");
    }

    public boolean isIgnoreManaCostType() {
        return sta.hasParam("MayPlayIgnoreType");
    }

    public boolean isIgnoreSnowSourceManaCostColor() {
        return sta.hasParam("MayPlaySnowIgnoreColor");
    }

    public boolean applyManaConvert(ManaConversionMatrix matrix) {
        if (isIgnoreManaCostType()) {
            AbilityUtils.applyManaColorConversion(matrix, MagicColor.Constant.ANY_TYPE_CONVERSION);
            return true;
        } else if (isIgnoreManaCostColor()) {
            AbilityUtils.applyManaColorConversion(matrix, MagicColor.Constant.ANY_COLOR_CONVERSION);
            return true;
        }
        return false;
    }

    public boolean isWithFlash() {
    	return withFlash;
    }

    public boolean grantsZonePermissions() { return grantsZonePermissions; }

    public Cost getAltManaCost() { return altManaCost; }

    private String getFormattedAltManaCost() {
        return altManaCost.toSimpleString();
    }

    @Override
    public String toString() {
        return toString(true);
    }

    public String toString(final boolean withPlayer) {
        StringBuilder sb = new StringBuilder(withPlayer ? Lang.joinHomogenous(players) : StringUtils.EMPTY);

        switch (getPayManaCost()) {
            case YES:
                if (altManaCost != null) {
                    String insteadCost = getFormattedAltManaCost();
                    insteadCost = insteadCost.replace("Pay ","");
                    sb.append(" (by paying ").append(insteadCost).append(" instead of paying its mana cost");
                    if (isWithFlash()) {
                        sb.append(" and as though it has flash");
                    }
                    sb.append(")");
                }
                if (isIgnoreManaCostType()) {
                    sb.append(" (may spend mana as though it were mana of any type to cast it)");
                } else if (isIgnoreManaCostColor()) {
                    sb.append(" (may spend mana as though it were mana of any color to cast it)");
                }
                if (sta.hasParam("RaiseCost")) {
                    String desc = sta.getParam("Description");
                    sb.append(" (").append(desc, desc.indexOf("by ") + desc.indexOf("pay "), desc.indexOf(".")).append(")");
                }
                break;
            case NO:
                sb.append(" (without paying its mana cost");
                if (isWithFlash()) {
                    sb.append(" and as though it has flash");
                }
                sb.append(")");
        }

        return sb.toString();
    }

}
