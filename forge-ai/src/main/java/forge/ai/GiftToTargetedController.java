package forge.ai;

import java.util.ArrayList;
import java.util.List;

import forge.ai.ability.TokenAi;
import forge.game.Game;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCopyService;
import forge.game.player.Player;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetChoices;

/**
 * moxgate 0152: a removal spell whose sub-ability GIVES the targeted permanent's controller a creature (Pongify,
 * Beast Within, Generous Gift, Afterlife, Saw in Half, the exile cousins Reduce to Memory, Secure the Scene...).
 * Stock DestroyAi / ChangeZoneAi pick the best removal target and never look at the sub-ability; only the opt-in
 * AILogic$ Pongify (SpecialAiLogic.doPongifyLogic) knows about the token, so every other script handed an opponent
 * a better board (br-20261204-3cvn0p: Saw in Half on a 2/3 mana creature left two 1/2 copies).
 *
 * <p>This is the same test Pongify applies, generalised over the sub-ability chain: the destroyed creature must be
 * worth at least {@link #MARGIN} times the best body it is replaced with, or it is not a target. A token body is
 * what TokenAi.spawnToken builds; a copy body is the target as it will be copied (base power and toughness replaced
 * by SetPower / SetToughness, a token, no counters), both valued by the engine's own creature evaluation.
 * Only creatures an OPPONENT controls are judged: the gift to the AI's own permanent is no gift to an enemy.
 */
public final class GiftToTargetedController {
    /** Pongify's factor (SpecialAiLogic.doPongifyLogic: evaluateCreature(choice) < 1.5 * evaluateCreature(token)). */
    static final float MARGIN = 1.5f;

    private GiftToTargetedController() {
    }

    /** The candidates the AI may still target: those not worth less than {@link #MARGIN} times what they are replaced by. */
    public static CardCollection dropTargetsOutweighedByGift(final Player ai, final SpellAbility sa, final CardCollection list) {
        if (list.isEmpty() || !sa.usesTargeting()) {
            return list;
        }
        final List<AbilitySub> gifts = giftSubAbilities(sa);
        if (gifts.isEmpty()) {
            return list;
        }
        final CardCollection kept = new CardCollection();
        for (final Card candidate : list) {
            if (!candidate.isCreature() || !candidate.getController().isOpponentOf(ai)
                    || !isOutweighedByGift(sa, gifts, candidate)) {
                kept.add(candidate);
            }
        }
        return kept;
    }

    /** The sub-abilities that create a creature for the targeted permanent's controller. */
    private static List<AbilitySub> giftSubAbilities(final SpellAbility sa) {
        final List<AbilitySub> gifts = new ArrayList<>();
        for (AbilitySub sub = sa.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
            if (sub.getApi() == ApiType.Token && sub.hasParam("TokenScript")
                    && "TargetedController".equals(sub.getParam("TokenOwner"))) {
                gifts.add(sub);
            } else if (sub.getApi() == ApiType.CopyPermanent && sub.hasParam("Defined")
                    && "TargetedController".equals(sub.getParam("Controller"))) {
                gifts.add(sub);
            }
        }
        return gifts;
    }

    private static boolean isOutweighedByGift(final SpellAbility sa, final List<AbilitySub> gifts, final Card candidate) {
        final Card host = sa.getHostCard();
        final TargetChoices savedTargets = sa.getTargets();
        final boolean wasRemembered = host.isRemembered(candidate);
        try {
            final TargetChoices tc = new TargetChoices();
            tc.add(candidate);
            sa.setTargets(tc);
            if (!wasRemembered) {
                host.addRemembered(candidate); // RememberedLKI$ reads in SetPower / SetToughness
            }
            final int own = ComputerUtilCard.evaluateCreature(candidate);
            for (final AbilitySub gift : gifts) {
                if (own < MARGIN * bodyValue(host, gift, candidate)) {
                    return true;
                }
            }
            return false;
        } finally {
            sa.setTargets(savedTargets);
            if (!wasRemembered) {
                host.removeRemembered(candidate);
            }
        }
    }

    /** What one gifted creature is worth to its new controller; 0 when the gift is no creature. */
    private static int bodyValue(final Card host, final AbilitySub gift, final Card candidate) {
        if (gift.getApi() == ApiType.Token) {
            final Card token = TokenAi.spawnToken(candidate.getController(), gift);
            return token != null && token.isCreature() ? ComputerUtilCard.evaluateCreature(token) : 0;
        }
        final Game game = host.getGame();
        final Card copy = CardCopyService.getLKICopy(candidate);
        copy.setTokenCard(true);
        final int power = gift.hasParam("SetPower")
                ? Math.max(0, AbilityUtils.calculateAmount(host, gift.getParam("SetPower"), gift)) : copy.getNetPower();
        final int toughness = gift.hasParam("SetToughness")
                ? Math.max(0, AbilityUtils.calculateAmount(host, gift.getParam("SetToughness"), gift)) : copy.getNetToughness();
        // a token copy carries no counters and no pumps: its power and toughness are exactly what the script sets
        copy.addPTBoost(power - copy.getNetPower(), toughness - copy.getNetToughness(), game.getNextTimestamp(), 0);
        return ComputerUtilCard.evaluateCreature(copy);
    }
}
