package forge.ai.ability;

import com.google.common.collect.Iterables;
import forge.ai.AiAbilityDecision;
import forge.ai.AiPlayDecision;
import forge.ai.SpellAbilityAi;
import forge.card.ICardFace;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.spellability.SpellAbility;

import java.util.List;
import java.util.Map;

/**
 * moxgate 0155 (Treachery): the AI of {@code DB$ IdentityAction} (The Metamorph, The Puppet Master, The Wearer of Masks). These effects
 * only ever run as an unveiled trigger or a replacement, never as something the AI picks to play, so the logic is the choices they ask:
 * <ul>
 *   <li>{@code Take} / {@code Remove} (the Metamorph's optional "remove it from the game, gain control of that identity"): yes,
 *       a dying opponent's identity is worth the Metamorph.</li>
 *   <li>{@code Redistribute} (the Puppet Master): the AI moves no identity (picks none), which leaves every team as dealt; a wrong
 *       swap costs more than the unveil gains.</li>
 *   <li>{@code Mask} (the Wearer of Masks): yes to becoming a copy, and the first revealed identity.</li>
 * </ul>
 * Nothing here reads another player's hidden role.
 */
public class IdentityActionAi extends SpellAbilityAi {

    @Override
    protected AiAbilityDecision checkApiLogic(final Player ai, final SpellAbility sa) {
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    @Override
    public AiAbilityDecision chkDrawback(final Player aiPlayer, final SpellAbility sa) {
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    @Override
    public boolean confirmAction(final Player player, final SpellAbility sa, final PlayerActionConfirmMode mode, final String message,
            final Map<String, Object> params) {
        return true;
    }

    /** Redistribute: an optional pick takes nobody; a forced one takes the first. */
    @Override
    protected Card chooseSingleCard(final Player ai, final SpellAbility sa, final Iterable<Card> options, final boolean isOptional,
            final Player targetedPlayer, final Map<String, Object> params) {
        return isOptional ? null : Iterables.getFirst(options, null);
    }

    /** Redistribute: which of the players who give up a card takes the next one: the first (the order is the rules' own). */
    @Override
    protected Player chooseSinglePlayer(final Player ai, final SpellAbility sa, final Iterable<Player> options, final Map<String, Object> params) {
        return Iterables.getFirst(options, null);
    }

    /** Mask: the first of the revealed identity cards. */
    @Override
    public String chooseCardName(final Player ai, final SpellAbility sa, final List<ICardFace> faces) {
        final ICardFace face = Iterables.getFirst(faces, null);
        return face == null ? "" : face.getName();
    }
}
