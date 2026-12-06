package forge.game.ability.effects;

import forge.game.IdentityActions;
import forge.game.ability.SpellAbilityEffect;
import forge.game.spellability.SpellAbility;

/**
 * moxgate 0155 (Treachery): the {@code IdentityAction} effect API. Every rule lives in {@link IdentityActions}; this class only gives the
 * engine's effect table a class to instantiate.
 */
public class IdentityActionEffect extends SpellAbilityEffect {

    @Override
    public void resolve(final SpellAbility sa) {
        IdentityActions.resolve(sa);
    }
}
