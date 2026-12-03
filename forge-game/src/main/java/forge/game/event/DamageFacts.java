package forge.game.event;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.keyword.Keyword;
import forge.game.phase.PhaseType;

/**
 * moxgate (Forge Truth E4): what the code that dealt a hit knew about the source at that moment and a
 * damage event's {@code CardView}s cannot say. Read at the one place the hit lands
 * ({@code Card}/{@code Player.addDamageAfterPrevention}), on the engine thread, so a listener never has
 * to re-read the live game from inside the event bus.
 *
 * @param firstStrike     combat damage dealt in the first-strike damage step (CR 510.4)
 * @param lifelink        the source had lifelink when it dealt this damage (CR 702.15), the same LKI copy
 *                        {@code GameAction.dealDamage} tests for CR 702.15e
 * @param blockedAttacker the source is an attacker that was blocked (CR 509.1h: it stays blocked after its
 *                        blockers leave), so a combat hit on a PLAYER is the punch-through past its blockers
 * @param attackerId      combat damage: the id of the creature that is attacking (the source, or, when a
 *                        blocker hits back, the damaged creature); {@code 0} for none
 * @param counters        the damage landed as -1/-1 counters (wither/infect, CR 120.3d). Card damage then says
 *                        {@code Deathtouch} instead of {@code M1M1Counters} when the source also has deathtouch
 */
public record DamageFacts(boolean firstStrike, boolean lifelink, boolean blockedAttacker, int attackerId, boolean counters) {

    /** Nothing known: the value an event built without a live engine behind it carries. */
    public static final DamageFacts NONE = new DamageFacts(false, false, false, 0, false);

    /**
     * @param target  the damaged creature/planeswalker/battle, or {@code null} when a player was hit
     * @param counters the damage landed as -1/-1 counters
     */
    public static DamageFacts of(final Game game, final Card source, final Card target, final boolean isCombat,
                                 final boolean counters) {
        if (game == null || source == null) {
            return NONE;
        }
        final boolean firstStrike = isCombat && game.getPhaseHandler().getPhase() == PhaseType.COMBAT_FIRST_STRIKE_DAMAGE;
        final boolean lifelink = source.hasKeyword(Keyword.LIFELINK);
        boolean blocked = false;
        int attacker = 0;
        final Combat combat = isCombat ? game.getCombat() : null;
        if (combat != null) {
            // By id, never by reference: the damage source can be an LKI copy of the attacker.
            final Card src = attackerWithId(combat, source.getId());
            if (src != null) {
                attacker = src.getId();
                blocked = combat.isBlocked(src);
            } else if (target != null && attackerWithId(combat, target.getId()) != null) {
                attacker = target.getId();
            }
        }
        return new DamageFacts(firstStrike, lifelink, blocked, attacker, counters);
    }

    private static Card attackerWithId(final Combat combat, final int id) {
        for (final Card c : combat.getAttackers()) {
            if (c.getId() == id) {
                return c;
            }
        }
        return null;
    }
}
