package forge.game;

import java.util.Map;
import java.util.TreeMap;

import forge.game.player.Player;

/**
 * moxgate 0155: Treachery's per-Game state (CR 907, 702.TR02a, 907.12), the one object the core {@code Game} hangs it from
 * ({@code Game.identityFacts}). Per game on purpose: never a JVM-static map keyed by Player or Card (a Player's equality is its id and
 * every game numbers its seats from 0, so a static map collides across concurrent games). Empty in every game that is not Treachery.
 * A snapshot carries it ({@code GameStateDto.identityRevealedNonLeaders / identityLeaderAttackers}, {@code seatedPlayers[i].identityLastRole / Name}).
 */
public final class IdentityFacts {

    /** Non-Leader identities turned face up this game (Undercover, 702.TR02a). */
    private int revealedNonLeaders;
    /** One bit per seat (its index in the registered players) that declared an attacker at a Leader player this game. */
    private long leaderAttackers;
    /** The role (an {@code IdentityRules.Role} name) of the last identity a departed player controlled, by player id (907.12). */
    private final Map<Integer, String> lastRoles = new TreeMap<>();
    /** The name of that identity card, by player id (907.13). */
    private final Map<Integer, String> lastNames = new TreeMap<>();
    /** The id of that identity card, by player id: a card another player took and turned face down is not revealed by its old controller leaving. */
    private final Map<Integer, Integer> lastCards = new TreeMap<>();
    /** The identity cards wearing a mask (a copy of another identity), by card id: the name they copy. */
    private final Map<Integer, String> maskNames = new TreeMap<>();
    /** The timestamp of that copy's clone state, by card id. */
    private final Map<Integer, Long> maskStamps = new TreeMap<>();
    /** The id of the template card that copy was made from, by card id (a restore re-makes it with the same id). */
    private final Map<Integer, Integer> maskTemplates = new TreeMap<>();

    public int revealedNonLeaders() {
        return revealedNonLeaders;
    }

    public void addRevealedNonLeader() {
        revealedNonLeaders++;
    }

    public long leaderAttackers() {
        return leaderAttackers;
    }

    public void addLeaderAttacker(final int seat) {
        leaderAttackers |= 1L << seat;
    }

    /** Puts Undercover's two facts back as they stood (a snapshot restore); nothing else moves. */
    public void restore(final int revealedNonLeaders, final long leaderAttackers) {
        this.revealedNonLeaders = revealedNonLeaders;
        this.leaderAttackers = leaderAttackers;
    }

    public String lastRole(final Player p) {
        return lastRoles.get(p.getId());
    }

    public String lastName(final Player p) {
        return lastNames.get(p.getId());
    }

    public Integer lastCard(final Player p) {
        return lastCards.get(p.getId());
    }

    public void setLastCard(final Player p, final Integer cardId) {
        if (cardId == null) {
            lastCards.remove(p.getId());
        } else {
            lastCards.put(p.getId(), cardId);
        }
    }

    public void setLastRole(final Player p, final String role) {
        put(lastRoles, p, role);
    }

    public void setLastName(final Player p, final String name) {
        put(lastNames, p, name);
    }

    public String maskName(final int cardId) {
        return maskNames.get(cardId);
    }

    public Long maskTimestamp(final int cardId) {
        return maskStamps.get(cardId);
    }

    public Integer maskTemplate(final int cardId) {
        return maskTemplates.get(cardId);
    }

    public void setMask(final int cardId, final String name, final long timestamp, final int templateId) {
        maskNames.put(cardId, name);
        maskStamps.put(cardId, timestamp);
        maskTemplates.put(cardId, templateId);
    }

    public void clearMask(final int cardId) {
        maskNames.remove(cardId);
        maskStamps.remove(cardId);
        maskTemplates.remove(cardId);
    }

    private static void put(final Map<Integer, String> m, final Player p, final String v) {
        if (v == null) {
            m.remove(p.getId());
        } else {
            m.put(p.getId(), v);
        }
    }
}
