package forge.ai.simulation;

import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * moxgate 0266 (flatmc-win-loop): keeps the search from taking the same play twice from the same position in one turn. If the game is
 * back exactly where the play was taken before, the play led nowhere (an Equip {0} moved to another creature and back), however good
 * the rollouts after it look; anything that makes progress (damage, a paid cost, a card moved) makes a new position and frees it.
 */
public final class SearchRepeatGuard {
    private int turn = -1;
    private String position;
    private final Map<String, Set<String>> takenFrom = new HashMap<>();

    /** The plays not yet taken from the position the game is in now; also makes it the position {@link #taken} refers to. */
    public List<SpellAbility> fresh(final Game game, final List<SpellAbility> plays) {
        final int now = game.getPhaseHandler().getTurn();
        if (now != turn) {
            turn = now;
            takenFrom.clear();
        }
        position = position(game);
        final Set<String> used = takenFrom.getOrDefault(position, Set.of());
        final List<SpellAbility> out = new ArrayList<>(plays.size());
        for (final SpellAbility sa : plays) {
            if (used.isEmpty() || !used.contains(key(sa))) {
                out.add(sa);
            }
        }
        return out;
    }

    /** The search took this play from the position last seen by {@link #fresh}. */
    public void taken(final SpellAbility sa) {
        if (sa != null && position != null) {
            takenFrom.computeIfAbsent(position, p -> new HashSet<>()).add(key(sa));
        }
    }

    public static String key(final SpellAbility sa) {
        return (sa.getHostCard() == null ? "-" : String.valueOf(sa.getHostCard().getId())) + "|" + sa.getPayCosts() + "|" + sa;
    }

    /** Everything a play could have changed that later plays this turn depend on. */
    static String position(final Game game) {
        final StringBuilder sb = new StringBuilder(1024);
        sb.append(game.getPhaseHandler().getPhase()).append('/').append(game.getStack().size());
        for (final Player p : game.getPlayers()) {
            sb.append("\nP").append(p.getId()).append(' ').append(p.getLife()).append(' ').append(p.getPoisonCounters()).append(' ')
                    .append(p.getCounters()).append(' ').append(p.getManaPool().totalMana()).append(' ').append(p.getCardsIn(ZoneType.Library).size());
            for (final ZoneType z : new ZoneType[] {ZoneType.Hand, ZoneType.Graveyard, ZoneType.Exile, ZoneType.Command}) {
                sb.append(' ').append(z).append(':');
                for (final Card c : p.getCardsIn(z)) {
                    sb.append(c.getId()).append(',');
                }
            }
            sb.append(" BF:");
            for (final Card c : p.getCardsIn(ZoneType.Battlefield)) {
                final GameEntity on = c.getEntityAttachedTo();
                sb.append(c.getId()).append(c.isTapped() ? "T" : "").append(c.isFaceDown() ? "F" : "").append(':').append(c.getCurrentStateName())
                        .append(':').append(c.isCreature() ? c.getNetPower() + "/" + c.getNetToughness() : "").append(':').append(c.getDamage())
                        .append(':').append(c.getCounters()).append(':').append(on == null ? "" : on.getClass().getSimpleName() + on.getId())
                        .append(':').append(c.getKeywords().size()).append(',');
            }
        }
        return sb.toString();
    }
}
