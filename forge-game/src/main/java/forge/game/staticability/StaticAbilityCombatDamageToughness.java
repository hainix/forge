package forge.game.staticability;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.zone.ZoneType;

public class StaticAbilityCombatDamageToughness {

    // moxgate 0077: see StaticModeIndex.
    private static final StaticModeIndex.Spec SOURCES = new StaticModeIndex.Spec(
            ZoneType.STATIC_ABILITIES_SOURCE_ZONES, StaticAbilityMode.CombatDamageToughness);

    public static boolean combatDamageToughness(final Card card)  {
        final Game game = card.getGame();
        for (final Card ca : StaticModeIndex.sources(game, SOURCES)) {
            for (final StaticAbility stAb : ca.getStaticAbilities()) {
                if (!stAb.checkConditions(StaticAbilityMode.CombatDamageToughness)) {
                    continue;
                }

                if (applyCombatDamageToughnessAbility(stAb, card)) {
                    return true;
                }
            }
        }
        return false;
    }

    public static boolean applyCombatDamageToughnessAbility(final StaticAbility stAb, final Card card) {
        if (!stAb.matchesValidParam("ValidCard", card)) {
            return false;
        }
        return true;
    }
}
