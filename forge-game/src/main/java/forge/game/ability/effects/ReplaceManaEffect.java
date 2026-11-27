package forge.game.ability.effects;

import java.util.Map;

import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.game.ability.AbilityKey;
import forge.game.ability.SpellAbilityEffect;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.replacement.ReplacementResult;
import forge.game.spellability.SpellAbility;

public class ReplaceManaEffect extends SpellAbilityEffect {

    @Override
    public void resolve(SpellAbility sa) {
        final Card card = sa.getHostCard();
        final Player player = sa.getActivatingPlayer();

        // outside of Replacement Effect, unwanted result
        if (!sa.isReplacementAbility()) {
            return;
        }

        @SuppressWarnings("unchecked")
        Map<AbilityKey, Object> params = (Map<AbilityKey, Object>) sa.getReplacingObject(AbilityKey.OriginalParams);

        String replaced = (String)sa.getReplacingObject(AbilityKey.Mana);
        if (sa.hasParam("ReplaceMana")) {
            // replace type and amount
            replaced = sa.getParam("ReplaceMana");
            if ("Any".equals(replaced)) {
                byte rs = player.getController().chooseColor("Choose a color", sa, ColorSet.WUBRG);
                replaced = MagicColor.toShortString(rs);
            }
        } else if (sa.hasParam("ReplaceType")) {
            // replace color and colorless
            String color = sa.getParam("ReplaceType");
            if ("Any".equals(color)) {
                byte rs = player.getController().chooseColor("Choose a color", sa, ColorSet.WUBRG);
                color = MagicColor.toShortString(rs);
            } else {
                // convert in case Color Word used
                color = MagicColor.toShortString(color);
            }
            for (byte c : MagicColor.WUBRGC) {
                String s = MagicColor.toShortString(c);
                replaced = replaced.replace(s, color);
            }
        } else if (sa.hasParam("ReplaceColor")) {
            // replace color
            String color = sa.getParam("ReplaceColor");
            if ("Chosen".equals(color)) {
                if (card.hasChosenColor()) {
                    color = MagicColor.toShortString(card.getChosenColor());
                }
            } else {
                // convert in case Color Word used
                color = MagicColor.toShortString(color);
            }
            if (sa.hasParam("ReplaceOnly")) {
                replaced = replaced.replace(sa.getParam("ReplaceOnly"), color);
            } else {
                for (byte c : MagicColor.WUBRG) {
                    String s = MagicColor.toShortString(c);
                    replaced = replaced.replace(s, color);
                }
            }
        } else if (sa.hasParam("ReplaceAmount")) {
            // replace amount = multiples
            // moxgate 0141: a multiplier past the int range reads as the ceiling instead of throwing, and the result is
            // never more than EngineLimits.MANA_PER_ACTIVATION units however many doublers have already run
            final int times = forge.game.EngineLimits.parseSaturating(sa.getParam("ReplaceAmount"));
            if ((long) forge.game.EngineLimits.manaUnits(replaced) * times > forge.game.EngineLimits.MANA_PER_ACTIVATION) {
                forge.game.EngineLimits.note(forge.game.EngineLimits.Kind.MANA, card.getGame()); // a real replacement: the row
            }
            replaced = forge.game.EngineLimits.repeatMana(replaced, times);
        }
        params.put(AbilityKey.Mana, forge.game.EngineLimits.mana(replaced)); // moxgate 0141
        // effect was updated
        params.put(AbilityKey.ReplacementResult, ReplacementResult.Updated);
    }

}
