package forge.ai.ability;

import forge.ai.AiAbilityDecision;
import forge.ai.AiPlayDecision;
import forge.ai.SpellAbilityAi;
import forge.game.GameEntity;
import forge.game.player.Player;
import forge.game.player.PlayerActionConfirmMode;
import forge.game.spellability.SpellAbility;

import java.util.List;
import java.util.Map;

public class AlwaysPlayAi extends SpellAbilityAi {
    /* (non-Javadoc)
     * @see forge.card.abilityfactory.SpellAiLogic#canPlayAI(forge.game.player.Player, java.util.Map, forge.card.spellability.SpellAbility)
     */
    @Override
    protected AiAbilityDecision canPlay(Player aiPlayer, SpellAbility sa) {
        // Most APIs mapped to this class (Abandon, Ascend, BecomeMonarch, Cleanup, ...) never
        // target. A few (e.g. UnlockDoor's `ValidTgts$ Room.YouCtrl`) DO, and this class has no
        // per-API logic to choose one. Left unhandled, canPlaySa's caller (playChosenSpellAbility
        // -> ComputerUtil.handlePlayingSpellAbility -> MagicStack.add) pushes the ability with an
        // empty target list, which fails hasLegalTargeting and gets silently dropped from the
        // stack ("Couldn't add to stack, failed to target") every time this ability is offered,
        // even when a legal target genuinely exists on the battlefield (br fix, 2026-08-03: Marina
        // Vendrell's UnlockDoor looping this every one of the AI's turns). Pick the first legal
        // candidate so the mandatory target is actually filled; decline (CantPlayAi) when none
        // exists, matching how every other target-aware AiAbilityDecision-returning canPlay does.
        if (sa.usesTargeting()) {
            sa.resetTargets();
            List<GameEntity> candidates = sa.getTargetRestrictions().getAllCandidates(sa);
            if (candidates.isEmpty()) {
                return new AiAbilityDecision(0, AiPlayDecision.TargetingFailed);
            }
            sa.getTargets().add(candidates.get(0));
        }
        return new AiAbilityDecision(100, AiPlayDecision.WillPlay);
    }

    @Override
    public boolean confirmAction(Player player, SpellAbility sa, PlayerActionConfirmMode mode, String message, Map<String, Object> params) {
        return true;
    }
}
