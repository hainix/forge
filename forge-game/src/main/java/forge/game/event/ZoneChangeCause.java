package forge.game.event;

import forge.game.card.Card;
import forge.game.card.CardView;

/**
 * moxgate (Forge Truth E4): WHY the engine moved a card, stated by the engine code that knows,
 * at the moment it moves it, and carried on {@link GameEventCardChangeZone}. A consumer reads
 * {@link #kind()} off the event instead of walking the call stack or re-deriving the rule from the
 * card afterwards.
 *
 * <p>{@link Kind#OTHER} is every move no site has labelled (a tutor, an explore, a bounce, an
 * ordinary cast): "not one of the named causes", never "unknown".</p>
 *
 * <p>{@link #rule()} is a short machine key for {@link Kind#STATE_BASED}: {@code toughnessZero},
 * {@code legendRule}, {@code loyaltyZero}, {@code auraIllegal} (plus {@code battle},
 * {@code contraption} and {@code worldRule}, which have no player-facing row). {@link #source()} is
 * the card responsible when the engine knows one: the resolving ability's host for a sacrifice, a
 * destroy or a draw/mill; the permanent that stayed for the legend rule.</p>
 */
public record ZoneChangeCause(Kind kind, String rule, CardView source) {

    public enum Kind {
        /** No site named a cause. */
        OTHER,
        /** {@code Player.drawCards}: a CR 121 draw (also what an explore land or a tutor is NOT). */
        DRAW,
        /** {@code GameAction.mill}: a CR 701.13 mill (surveil, dig-the-rest and search are NOT). */
        MILL,
        /** {@code GameAction.checkStateEffects}: a rule put the permanent into the graveyard
         *  (toughness 0, legend rule, 0 loyalty, an Aura with nothing to enchant, ...); lethal damage
         *  and deathtouch are {@link #DESTROY}, a finished saga is a {@link #SACRIFICE_EFFECT}. */
        STATE_BASED,
        /** {@code GameAction.destroy}: an effect, or lethal damage / deathtouch via the SBA. */
        DESTROY,
        /** {@code GameAction.sacrifice} as a COST (the player chose to pay it). */
        SACRIFICE,
        /** {@code GameAction.sacrifice} made by an effect ("each player sacrifices a creature", a
         *  saga's last chapter, Balance); {@link #source()} is that effect's host when it has one. */
        SACRIFICE_EFFECT,
        /** An ability's resolution (or cost) moved it and no more specific kind applies: a bounce, a
         *  reanimation, a tutor or return-from-graveyard. {@link #source()} is that ability's host card,
         *  never the moved card itself; it may be hidden or face down, so a consumer checks before naming it. */
        EFFECT
    }

    public static final ZoneChangeCause NONE = new ZoneChangeCause(Kind.OTHER, null, null);

    public ZoneChangeCause {
        if (kind == null) {
            kind = Kind.OTHER;
        }
    }

    public static ZoneChangeCause of(final Kind kind, final String rule, final Card source) {
        return new ZoneChangeCause(kind, rule, source == null ? null : source.getView());
    }
}
