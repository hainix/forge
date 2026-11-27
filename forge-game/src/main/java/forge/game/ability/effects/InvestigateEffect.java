package forge.game.ability.effects;

import forge.util.Localizer;
import org.apache.commons.lang3.mutable.MutableBoolean;

import forge.game.Game;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CardZoneTable;
import forge.game.event.GameEventCombatChanged;
import forge.game.event.GameEventTokenCreated;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.util.Lang;

public class InvestigateEffect extends TokenEffectBase {

    @Override
    protected String getStackDescription(SpellAbility sa) {
        final Card card = sa.getHostCard();
        final int amount = AbilityUtils.calculateAmount(card, sa.getParamOrDefault("Num", "1"), sa);

        StringBuilder sb = new StringBuilder("Investigate");
        if (amount > 1) {
            sb.append(" ").append(Lang.getNumeral(amount)).append(" times");
        }
        sb.append(". (Create a colorless Clue artifact token with \"{2}, Sacrifice this artifact: Draw a card.\")");

        return sb.toString();
    }

    @Override
    public void resolve(SpellAbility sa) {
        final Card card = sa.getHostCard();
        final Game game = card.getGame();

        // moxgate 0141: one effect investigates at most EngineLimits.REPEATS_PER_EFFECT times; the row is written only
        // where a player really investigates (not for no player, a player out of the game or a declined Optional)
        final int requested = AbilityUtils.calculateAmount(card, sa.getParamOrDefault("Num", "1"), sa);
        final int amount = forge.game.EngineLimits.repeats(requested);

        // Investigate in Sequence
        for (int i = 0; i < amount; i++) {
            CardZoneTable triggerList = new CardZoneTable();
            MutableBoolean combatChanged = new MutableBoolean(false);

            for (final Player p : getTargetPlayers(sa)) {
                if (!p.isInGame()) {
                    continue;
                }
                if (sa.hasParam("Optional") && !p.getController().confirmAction(sa, null,
                        Localizer.getInstance().getMessage("lblWouldYouLikeInvestigate"), null)) {
                    continue;
                }

                forge.game.EngineLimits.repeats(game, requested); // moxgate 0141: the row, once a pass really investigates
                makeTokenTable(makeTokenTableInternal(p, "c_a_clue_draw", 1, sa), false, triggerList, combatChanged, sa);

                p.addInvestigatedThisTurn();

                if (sa.hasParam("RememberInvestigatingPlayers")) {
                    card.addRemembered(p);
                }

                game.fireEvent(new GameEventTokenCreated());
            }

            triggerList.triggerChangesZoneAll(game, sa);
            if (combatChanged.isTrue()) {
                game.updateCombatForView();
                game.fireEvent(new GameEventCombatChanged());
            }
        }
    }

}
