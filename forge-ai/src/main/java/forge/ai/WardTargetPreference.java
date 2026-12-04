package forge.ai;

import forge.game.GameObject;
import forge.game.card.Card;
import forge.game.cost.Cost;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.card.mana.ManaCost;

import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Moxgate patch 0017 (br-20261105-uint32, Meteor Golem): the AI prefers a target whose ward it can PAY.
 *
 * <p>Ward (CR 702.21a) counters a spell or ability that targets the permanent unless its controller pays the ward cost,
 * so aiming at a warded permanent with nothing left to pay with is the same as not targeting anything. Stock Forge
 * knows this for SPELLS and abilities the AI casts ({@code ComputerUtilCost.canPayCost}: "Account for possible Ward after the spell is
 * fully targeted", with the upstream TODO "this should be done while targeting, so that a different target can be
 * preferred if the best one is warded and can't be paid for") but not for triggers: that block is skipped for triggers
 * ({@code !sa.isTrigger()}), so an enters-the-battlefield removal trigger put its best-scoring target on the stack
 * even with every land tapped, and was countered while an unwarded target sat there.</p>
 *
 * <p>Done once, at the chokepoint every AI triggered ability goes through ({@link SpellAbilityAi#doTriggerNoCostWithSubs},
 * reached by {@code doTrigger}, {@code AiController.doTrigger} and the optional-trigger confirm): decide as stock does;
 * if a chosen target is an opposing warded permanent whose ward cost the AI cannot pay, exclude it (the set lives on the
 * root ability and is read by {@code SpellAbility.canTarget}, so every per-API target picker honours it without being
 * edited) and decide again. If nothing else is acceptable the stock decision stands: a mandatory trigger must still
 * target (CR 603.3d) and the stock cost check still refuses an unpayable cast. The exclusion never outlives the call.</p>
 */
final class WardTargetPreference {

    /** Each round excludes at least one more permanent, so this only bounds a pathological board. */
    private static final int MAX_ROUNDS = 8;

    private WardTargetPreference() { }

    static AiAbilityDecision prefer(final Player ai, final SpellAbility sa, final Supplier<AiAbilityDecision> decide) {
        final AiAbilityDecision first = decide.get();
        if (!first.willingToPlay()) {
            return first;
        }
        Set<Card> unpayable;
        try {
            unpayable = unpayableWardTargets(ai, sa);
        } catch (final RuntimeException e) {
            return first; // never let a ward estimate break an AI decision
        }
        if (unpayable.isEmpty()) {
            return first;
        }

        final SpellAbility root = sa.getRootAbility();
        final Set<GameObject> prior = root.getAiExcludedTargets();
        final Set<GameObject> excluded = new HashSet<>();
        if (prior != null) {
            excluded.addAll(prior);
        }
        try {
            for (int round = 0; round < MAX_ROUNDS; round++) {
                excluded.addAll(unpayable);
                root.setAiExcludedTargets(excluded);
                resetChainTargets(sa);
                final AiAbilityDecision next = decide.get();
                if (!next.willingToPlay()) {
                    break;
                }
                unpayable = unpayableWardTargets(ai, sa);
                if (unpayable.isEmpty()) {
                    return next;
                }
            }
        } catch (final RuntimeException e) {
            // fall through to the stock decision
        } finally {
            root.setAiExcludedTargets(prior);
        }
        // No acceptable target without a ward the AI cannot pay: the stock answer stands.
        resetChainTargets(sa);
        return decide.get();
    }

    private static void resetChainTargets(final SpellAbility sa) {
        for (SpellAbility n = sa; n != null; n = n.getSubAbility()) {
            if (n.usesTargeting()) {
                n.resetTargets();
            }
        }
    }

    /**
     * The opposing in-play warded permanents currently targeted along {@code sa}'s chain whose ward the AI cannot
     * pay, costed the way stock costs a cast: each distinct target adds its ward cost, the mana part is checked on top
     * of the ability's own cost, and the non-mana part by the stock willingness check. Empty when nothing is warded
     * (the common case, which costs one pass over the targets).
     */
    static Set<Card> unpayableWardTargets(final Player payer, final SpellAbility sa) {
        final Set<Card> out = new LinkedHashSet<>();
        final Card host = sa.getHostCard();
        if (host == null) {
            return out;
        }
        final Set<Card> warded = new LinkedHashSet<>();
        for (SpellAbility n = sa; n != null; n = n.getSubAbility()) {
            if (!n.usesTargeting()) {
                continue;
            }
            for (final Card tgt : n.getTargets().getTargetCards()) {
                if (tgt.hasKeyword(Keyword.WARD) && tgt.isInPlay() && tgt.getController().isOpponentOf(host.getController())) {
                    warded.add(tgt);
                }
            }
        }
        if (warded.isEmpty()) {
            return out;
        }
        final SpellAbilityAi willingness = new SpellAbilityAi() { };
        final Cost own = sa.getPayCosts() != null ? sa.getPayCosts() : new Cost(ManaCost.NO_COST, false);
        int extraMana = 0;
        for (final Card tgt : warded) {
            final Cost ward = ComputerUtilCard.getTotalWardCost(tgt);
            boolean payable = willingness.willPayCosts(payer, sa, ward, host);
            if (payable && ward.hasManaCost()) {
                final int next = extraMana + ward.getTotalMana().getCMC();
                payable = ComputerUtilMana.canPayManaCost(own, sa, payer, next, true);
                if (payable) {
                    extraMana = next;
                }
            }
            if (!payable) {
                out.add(tgt);
            }
        }
        return out;
    }
}
