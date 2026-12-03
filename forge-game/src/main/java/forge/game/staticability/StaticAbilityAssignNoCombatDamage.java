package forge.game.staticability;

import forge.game.card.Card;
import forge.game.zone.ZoneType;

public class StaticAbilityAssignNoCombatDamage {

    // moxgate 0077: see StaticModeIndex.
    private static final StaticModeIndex.Spec SOURCES = new StaticModeIndex.Spec(
            ZoneType.STATIC_ABILITIES_SOURCE_ZONES, StaticAbilityMode.AssignNoCombatDamage);

    public static boolean assignNoCombatDamage(final Card card) {
        // the zone cards, then the card itself (a phased-out permanent is not in the zones)
        for (final Card ca : StaticModeIndex.sourcesPlus(card.getGame(), SOURCES, card)) {
            for (final StaticAbility stAb : ca.getStaticAbilities()) {
                if (!stAb.checkConditions(StaticAbilityMode.AssignNoCombatDamage)) {
                    continue;
                }
                if (applyAssignNoCombatDamage(stAb, card)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean applyAssignNoCombatDamage(final StaticAbility stAb, final Card card) {
        if (!stAb.matchesValidParam("ValidCard", card)) {
            return false;
        }
        return true;
    }

}
