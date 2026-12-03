package forge.game;

import com.google.common.collect.Multiset;
import forge.card.MagicColor;
import forge.game.card.Card;
import forge.game.card.CounterType;
import forge.game.phase.PhaseHandler;
import forge.game.player.Player;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.zone.ZoneType;
import java.util.Map;
import java.util.TreeMap;

/**
 * moxgate patch 0030: one deterministic string over everything a state-frozen loop could hide behind:
 * turn/phase/active player; per player life, counters, hand+library sizes, floating mana; per zone
 * (battlefield/graveyard/exile/command) the card ids in zone order, battlefield cards additionally carrying
 * tapped/face-down/damage/counters/attachment; the stack as source-card ids in order.
 *
 * <p>Two identical game states MUST produce equal strings and any mutation of the covered fields MUST change
 * the string. Card ids are per-object, so a loop that churns objects (token growth, blink) never repeats a
 * fingerprint, by design: those loops grow and are bounded by the mandatory-trigger repeat counts and the
 * activation cap, not by this class. Counters iterate a {@link Multiset} whose order is not specified, so they
 * are re-sorted by counter name; everything else follows a fixed iteration order. Read by
 * {@link forge.game.zone.ActivationCapTracker}'s proven-no-op count.
 */
public final class GameStateFingerprint {

    private GameStateFingerprint() {
    }

    public static String of(final Game game) {
        final StringBuilder sb = new StringBuilder(768);
        final PhaseHandler ph = game.getPhaseHandler();
        sb.append('T').append(ph.getTurn()).append('|').append(ph.getPhase());
        final Player active = ph.getPlayerTurn();
        sb.append('|').append(active == null ? -1 : active.getId());
        for (final Player p : game.getPlayers()) {
            sb.append("#P").append(p.getId())
              .append(":L").append(p.getLife())
              .append(":C");
            appendCounters(sb, p.getCounters());
            sb.append(":H").append(p.getCardsIn(ZoneType.Hand).size())
              .append(":D").append(p.getCardsIn(ZoneType.Library).size())
              .append(":M").append(p.getManaPool().totalMana());
            for (final byte color : MagicColor.WUBRGC) {
                sb.append('.').append(p.getManaPool().getAmountOfColor(color));
            }
            appendZone(sb, p, ZoneType.Battlefield);
            appendZone(sb, p, ZoneType.Graveyard);
            appendZone(sb, p, ZoneType.Exile);
            appendZone(sb, p, ZoneType.Command);
        }
        sb.append("#S");
        for (final SpellAbilityStackInstance si : game.getStack()) {
            sb.append(si.getSourceCard().getId()).append('~');
        }
        return sb.toString();
    }

    private static void appendZone(final StringBuilder sb, final Player p, final ZoneType z) {
        sb.append('!').append(z.name().charAt(0));
        for (final Card c : p.getCardsIn(z)) {
            sb.append(c.getId());
            if (z == ZoneType.Battlefield) {
                sb.append(c.isTapped() ? 't' : 'u')
                  .append(c.isFaceDown() ? 'f' : '-')
                  .append('d').append(c.getDamage())
                  .append('a').append(c.getEntityAttachedTo() == null
                          ? -1 : c.getEntityAttachedTo().getId());
                appendCounters(sb, c.getCounters());
            }
            sb.append(',');
        }
    }

    /** Multiset iteration order is unspecified; sort by counter name for determinism. */
    private static void appendCounters(final StringBuilder sb, final Multiset<CounterType> counters) {
        if (counters.isEmpty()) {
            sb.append("[]");
            return;
        }
        final Map<String, Integer> sorted = new TreeMap<>();
        for (final Multiset.Entry<CounterType> e : counters.entrySet()) {
            sorted.put(e.getElement().toString(), e.getCount());
        }
        sb.append(sorted);
    }
}
