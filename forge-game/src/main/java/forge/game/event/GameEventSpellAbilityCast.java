package forge.game.event;

import java.util.ArrayList;
import java.util.List;

import forge.game.EventFacts;
import forge.game.GameObject;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.SpellAbilityView;
import forge.game.spellability.StackItemView;
import forge.game.spellability.TargetChoices;
import forge.game.zone.ZoneType;

// moxgate (Forge Truth E4): the event states what the live ability chose at the moment it went on
// the stack, as data. {@code modes} are the chosen modes of a modal spell or ability (rules text,
// chosen order); {@code targets} the chosen targets (a spell or ability on the stack is its host
// card's id); {@code targetDescription} names a targeted stack object by its card instead of its
// whole rules text, which is what a SpellAbility's toString() is.
// {@code castFrom} is the zone a SPELL was cast from (Card.getCastFrom, set when it moved to the stack), null for an
// ability, a trigger and a copy that was never cast.
public record GameEventSpellAbilityCast(SpellAbilityView sa, StackItemView si, int stackIndex, String targetDescription,
        List<String> modes, List<EventFacts.Target> targets, ZoneType castFrom) implements GameEvent {

    public GameEventSpellAbilityCast(SpellAbilityView sa, StackItemView si, int stackIndex, String targetDescription,
            List<String> modes, List<EventFacts.Target> targets) {
        this(sa, si, stackIndex, targetDescription, modes, targets, null);
    }

    public GameEventSpellAbilityCast(SpellAbilityView sa, StackItemView si, int stackIndex, String targetDescription) {
        this(sa, si, stackIndex, targetDescription, List.of(), List.of(), null);
    }

    public GameEventSpellAbilityCast(SpellAbility sa, SpellAbilityStackInstance si, int stackIndex) {
        this(SpellAbilityView.get(sa), StackItemView.get(si), stackIndex, computeTargetDescription(sa),
                chosenModes(sa), chosenTargets(sa), castFromOf(sa));
    }

    private static ZoneType castFromOf(SpellAbility sa) {
        final Card host = sa == null || !sa.isSpell() ? null : sa.getHostCard();
        return host == null || host.isCopiedSpell() || host.getCastFrom() == null ? null : host.getCastFrom().getZoneType();
    }

    // moxgate (br-20261107-45j8ow): no gate on the ROOT's target restrictions in the three readers below.
    // getAllTargetChoices() walks the whole sub-ability chain (a node counts only when it usesTargeting()), and an
    // ability whose root is untargeted while a later link targets (a gain-life root with a put-counters link that
    // targets, a charm's chosen mode) chose its targets all the same (CR 601.2c).
    private static String computeTargetDescription(SpellAbility sa) {
        StringBuilder sb = new StringBuilder();
        for (TargetChoices ch : sa.getAllTargetChoices()) {
            // An empty choice names nothing, the root's too: "targeting []" is not a fact the player needs.
            if (ch == null || ch.isEmpty()) continue;
            if (sb.length() > 0) sb.append(" ");
            sb.append('[');
            boolean first = true;
            for (GameObject t : ch) {
                if (!first) sb.append(", ");
                first = false;
                final String onStack = t instanceof SpellAbility ts ? stackItemName(ts) : null;
                sb.append(onStack != null ? onStack : String.valueOf(t));
            }
            sb.append(']');
        }
        return sb.length() == 0 ? null : sb.toString();
    }

    /** "Lightning Bolt" for a spell, "Restless Reef's ability" for an ability or trigger, named as
     *  the cast row names its own object (the host card's view name, so a face-down spell keeps
     *  whatever it shows publicly). Null when there is no name to give. */
    private static String stackItemName(SpellAbility onStack) {
        final Card host = onStack.getHostCard();
        final CardView view = host == null ? null : host.getView();
        final String name = view == null ? null : view.getName();
        if (name == null || name.isBlank()) {
            return null;
        }
        return onStack.isSpell() ? name : name + "'s ability";
    }

    /** The chosen modes of a modal spell or ability (Charm / Command): CharmEffect.chainAbilities
     *  appends each CHOSEN mode as an AbilitySub onto the root's sub-ability chain, so the chain is
     *  the chosen modes; each is its SpellDescription with CARDNAME replaced by the host's name.
     *  Empty for any other ability. */
    public static List<String> chosenModes(SpellAbility sa) {
        final List<String> modes = new ArrayList<>();
        if (sa == null || sa.getApi() != ApiType.Charm) {
            return modes;
        }
        final String hostName = sa.getHostCard() == null ? null : sa.getHostCard().getName();
        for (SpellAbility node = sa.getSubAbility(); node != null; node = node.getSubAbility()) {
            String desc = node.getDescription();
            if (desc == null) {
                continue;
            }
            desc = desc.trim();
            if (hostName != null) {
                desc = desc.replace("CARDNAME", hostName);
            }
            if (!desc.isEmpty()) {
                modes.add(desc);
            }
        }
        return modes;
    }

    private static List<EventFacts.Target> chosenTargets(SpellAbility sa) {
        final List<EventFacts.Target> out = new ArrayList<>();
        if (sa == null) {
            return out;
        }
        for (TargetChoices ch : sa.getAllTargetChoices()) {
            if (ch == null) continue;
            for (GameObject t : ch) {
                if (t instanceof Card c) {
                    out.add(new EventFacts.Target("card", c.getId(), c.getView() == null ? null : c.getView().getName()));
                } else if (t instanceof Player p) {
                    out.add(new EventFacts.Target("player", p.getId(), p.getName()));
                } else if (t instanceof SpellAbility ts && ts.getHostCard() != null) {
                    out.add(new EventFacts.Target(ts.isSpell() ? "spell" : "ability", ts.getHostCard().getId(), stackItemName(ts)));
                }
            }
        }
        return out;
    }

    /* (non-Javadoc)
     * @see forge.game.event.GameEvent#visit(forge.game.event.IGameEventVisitor)
     */
    @Override
    public <T> T visit(IGameEventVisitor<T> visitor) {
        return visitor.visit(this);
    }

    /* (non-Javadoc)
     * @see java.lang.Object#toString()
     */
    @Override
    public String toString() {
        return "" + si.getActivatingPlayer() + (sa.isSpell() ? " cast " : si.isTrigger() ? " triggered " : " activated ") + sa;
    }
}
