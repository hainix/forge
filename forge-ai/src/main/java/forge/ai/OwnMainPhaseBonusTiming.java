package forge.ai;

import java.util.Map;
import java.util.regex.Pattern;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;

/**
 * Moxgate (br-20261205-l5sl1g): a spell that is better in its caster's own main phase waits for it.
 * "If you cast this spell during your main phase, ..." is {@code Count$IfCastInOwnMainPhase.<main>.<elsewhere>}: Return to Dust
 * exiles two permanents instead of one, Might of Old Krosa is +4/+4 instead of +2/+2, Sulfurous Blast deals 3 instead of 2.
 * The AI used to cast such a spell in its own upkeep, where nothing is lost by waiting and only the smaller size is on offer.
 * The other scripting of the same clause (Sphinx's Insight, Arrester's Admonition, Tail Swipe, ...) is a condition on the spell or one of
 * its sub-abilities: {@code ConditionPresent$ Card.wasCast} together with {@code ConditionPhases$ Main1,Main2}.
 */
public final class OwnMainPhaseBonusTiming {
    private static final String COUNT = "IfCastInOwnMainPhase";
    private static final Pattern PHASES_MAIN = Pattern.compile("ConditionPhases\\$\\s*[^|]*Main1");
    private static final Pattern PRESENT_WAS_CAST = Pattern.compile("ConditionPresent\\$\\s*[^|]*wasCast");

    private OwnMainPhaseBonusTiming() {
    }

    /**
     * True when {@code sa}, which {@code caster} would cast, is a spell whose card sizes anything by the own-main-phase count and the AI would cast it now
     * (its own turn, before its first main phase, empty stack) when its first main phase is moments away. A non-empty stack
     * (responding), the opponents' turns and every phase from the first main phase on are not held.
     */
    public static boolean shouldWaitForMainPhase(final Player caster, final SpellAbility sa) {
        if (sa == null || !sa.isSpell() || caster == null) {
            return false;
        }
        final Game game = caster.getGame();
        if (!game.getPhaseHandler().isPlayerTurn(caster)
                || !game.getPhaseHandler().getPhase().isBefore(PhaseType.MAIN1)
                || !game.getStack().isEmpty()) {
            return false;
        }
        return readsOwnMainPhaseCount(sa.getHostCard());
    }

    private static boolean readsOwnMainPhaseCount(final Card card) {
        if (card == null) {
            return false;
        }
        for (final SpellAbility face : card.getSpellAbilities()) {
            for (SpellAbility part = face; part != null; part = part.getSubAbility()) {
                for (final String value : part.getMapParams().values()) {
                    if (value != null && value.contains(COUNT)) {
                        return true;
                    }
                }
                if (isMainPhaseCondition(part.getParamOrDefault("ConditionPhases", ""), part.getParamOrDefault("ConditionPresent", ""))) {
                    return true;
                }
            }
        }
        for (final Map.Entry<String, String> svar : card.getSVars().entrySet()) {
            final String v = svar.getValue();
            if (v != null && (v.contains(COUNT) || PHASES_MAIN.matcher(v).find() && PRESENT_WAS_CAST.matcher(v).find())) {
                return true;
            }
        }
        return false;
    }

    /** "Addendum": a condition that holds only when the spell was cast during its caster's main phase. */
    private static boolean isMainPhaseCondition(final String phases, final String present) {
        return phases.contains("Main1") && present.contains("wasCast");
    }
}
