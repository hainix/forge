package forge.game.event;

import java.util.ArrayList;
import java.util.List;

import forge.game.EventFacts;
import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.TargetChoices;

// moxgate (Forge Truth E4): {@code targets} are the cards the item had targeted, filled only when it
// fizzled (CR 608.2b: every target illegal, so it does nothing) -- the ones that went illegal.
// moxgate: {@code animated} is what an Animate effect set when it resolved (the effect records it on
// its ability, patch 0084); null for any other item.
public record GameEventSpellResolved(SpellAbilityView spell, boolean hasFizzled, String stackDescription, List<CardView> targets,
        EventFacts.Animated animated) implements GameEvent {

    public GameEventSpellResolved(SpellAbilityView spell, boolean hasFizzled, String stackDescription, List<CardView> targets) {
        this(spell, hasFizzled, stackDescription, targets, null);
    }

    public GameEventSpellResolved(SpellAbilityView spell, boolean hasFizzled, String stackDescription) {
        this(spell, hasFizzled, stackDescription, List.of(), null);
    }

    public GameEventSpellResolved(SpellAbility spell, boolean hasFizzled) {
        this(SpellAbilityView.get(spell), hasFizzled, spell.getStackDescription(), hasFizzled ? targetViews(spell) : List.of(),
                hasFizzled ? null : spell.getAnimated());
    }

    // moxgate: public so MagicStack can take the list BEFORE hasFizzled strips the illegal targets off the ability.
    public static List<CardView> targetViews(SpellAbility sa) {
        final List<CardView> views = new ArrayList<>();
        // moxgate (br-20261107-45j8ow): the whole chain, not the root's restrictions (see GameEventSpellAbilityCast).
        if (sa == null) {
            return views;
        }
        for (final TargetChoices ch : sa.getAllTargetChoices()) {
            if (ch == null) {
                continue;
            }
            for (final GameObject t : ch) {
                if (t instanceof Card c && c.getView() != null) {
                    views.add(c.getView());
                }
            }
        }
        return views;
    }

    @Override
    public <T> T visit(IGameEventVisitor<T> visitor) {
        return visitor.visit(this);
    }

    /* (non-Javadoc)
     * @see java.lang.Object#toString()
     */
    @Override
    public String toString() {
        return "Stack resolved " + spell + (hasFizzled ? " (fizzled)" : "");
    }
}
