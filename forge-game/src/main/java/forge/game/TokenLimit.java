package forge.game;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;

import forge.game.card.Card;
import forge.game.event.GameEventAddLog;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * moxgate patch 0070: per-player cap on TOKENS CONTROLLED on the battlefield (the MTG Arena
 * rule, since Dec 2020: 250). See the patch header for the precedent and the retirement
 * condition.
 *
 * <p>The cap is a static that defaults to 250; no host sets it ({@link #setMaxPerPlayer} is a test
 * seam the harness uses to lower it); the engine itself never reads the environment. {@link #tokensOnBattlefield} counts phased-out tokens too: they are live Cards in
 * the zone (the heap and the wire both carry them) and they phase back in.</p>
 */
public final class TokenLimit {
    /** The Arena figure. */
    public static final int DEFAULT_MAX_PER_PLAYER = 250;

    private static volatile int maxPerPlayer = DEFAULT_MAX_PER_PLAYER;

    private TokenLimit() {
    }

    public static int getMaxPerPlayer() {
        return maxPerPlayer;
    }

    /** Host hook. Floored at 1 so a bad value can never make every token impossible. */
    public static void setMaxPerPlayer(final int max) {
        maxPerPlayer = Math.max(1, max);
    }

    /** Tokens {@code p} controls on the battlefield, phased-out included. */
    public static int tokensOnBattlefield(final Player p) {
        int n = 0;
        for (final Card c : p.getCardsIn(ZoneType.Battlefield, false)) {
            if (c.isToken()) {
                n++;
            }
        }
        return n;
    }

    /** How many more tokens {@code p} may put onto the battlefield right now. */
    public static int roomFor(final Player p) {
        return Math.max(0, maxPerPlayer - tokensOnBattlefield(p));
    }

    /** Room left for {@code p} within one resolution; measured once, then tracked by {@link #consume}. */
    public static int roomLeft(final Map<Player, Integer> room, final Player p) {
        return room.computeIfAbsent(p, TokenLimit::roomFor);
    }

    /** One token of {@code p}'s entered the battlefield. */
    public static void consume(final Map<Player, Integer> room, final Player p) {
        room.merge(p, -1, Integer::sum);
    }

    /** Record {@code count} tokens named {@code name} that {@code p} did not get. Returns the (lazily created) ledger. */
    public static Map<Player, Map<String, Integer>> noteSkipped(Map<Player, Map<String, Integer>> skipped,
            final Player p, final String name, final int count) {
        if (skipped == null) {
            skipped = new HashMap<>();
        }
        // Token scripts are named "Goblin Token"; the row appends "token(s)" itself.
        final String shown = name.endsWith(" Token") ? name.substring(0, name.length() - 6) : name;
        skipped.computeIfAbsent(p, k -> new LinkedHashMap<>()).merge(shown, count, Integer::sum);
        return skipped;
    }

    /** One game-log entry per player that hit the cap in this resolution. */
    public static void logSkipped(final Game game, final Map<Player, Map<String, Integer>> skipped) {
        if (skipped == null) {
            return;
        }
        for (final Map.Entry<Player, Map<String, Integer>> e : skipped.entrySet()) {
            final StringBuilder parts = new StringBuilder();
            long total = 0;
            String lastName = null;
            for (final Map.Entry<String, Integer> n : e.getValue().entrySet()) {
                lastName = n.getKey();
                if (parts.length() > 0) {
                    parts.append(", ");
                }
                parts.append(n.getValue()).append(' ').append(n.getKey())
                        .append(n.getValue() == 1 ? " token" : " tokens");
                total += n.getValue();
            }
            // Forge Truth E4: the row is an event that carries its facts (who, which token, how many,
            // the cap, and the item that tried: the stack's top, the resolving one), so a consumer
            // never reads the sentence back.
            final forge.game.spellability.SpellAbilityStackInstance top = game.getStack().peek();
            final Card cause = top == null || top.getSpellAbility() == null ? null : top.getSpellAbility().getHostCard();
            final EventFacts facts = EventFacts.of("capped")
                    .cause(cause == null ? null : cause.getView())
                    .player(e.getKey().getView())
                    .rule("tokenLimit")
                    .objectName(e.getValue().size() == 1 ? lastName : null)
                    .amount((int) total)
                    .limit(maxPerPlayer);
            game.fireEvent(new GameEventAddLog(GameLogEntryType.INFORMATION, "Token limit reached (" + maxPerPlayer + "): "
                    + parts + (total == 1 ? " wasn't" : " weren't") + " created for " + e.getKey().getName() + ".", facts));
        }
    }
}
