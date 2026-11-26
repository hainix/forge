package forge.game;

import java.util.HashMap;
import java.util.Map;

import forge.game.card.Card;
import forge.game.combat.Combat;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * moxgate patch 0114 (perf, epoch): a field-level fingerprint of everything a whole-board static pass can read, split by epoch
 * category, with a diff that names the category, the object and the field. Taken only on sampled decisions (and at every observation
 * point in the tests' 100% mode), so its O(cards) cost never sits on the common path.
 */
final class EpochShadow {
    /** One difference between two fingerprints. */
    static final class Diff {
        final String category;
        final String field;
        final String detail;

        Diff(final String category, final String field, final String detail) {
            this.category = category;
            this.field = field;
            this.detail = detail;
        }

        String signature() {
            return category + "." + field;
        }

        @Override
        public String toString() {
            return category + " " + detail + " field=" + field;
        }
    }

    static final String[] CARD_FIELDS = {"zone", "tapped", "controller", "power", "toughness", "type", "colors", "keywords",
        "counters", "attachedTo", "damage", "faceDown", "phasedOut", "sick", "staticCount", "svars", "stateName"};
    static final String[] PLAYER_FIELDS = {"life", "hand", "library", "graveyard", "exile", "poison", "monarch"};

    private final Map<Integer, long[]> cards = new HashMap<>();
    private final Map<Integer, String> names = new HashMap<>();
    private final Map<Integer, long[]> players = new HashMap<>();
    private final long[] turn = new long[4];
    private final long[] combat = new long[3];
    private final long[] flags = new long[1];

    static EpochShadow take(final Game g) {
        final EpochShadow s = new EpochShadow();
        for (final Player p : g.getPlayers()) {
            s.players.put(p.getId(), new long[] {p.getLife(), p.getCardsIn(ZoneType.Hand).size(), p.getCardsIn(ZoneType.Library).size(),
                p.getCardsIn(ZoneType.Graveyard).size(), p.getCardsIn(ZoneType.Exile).size(), p.getPoisonCounters(),
                p.isMonarch() ? 1 : 0});
        }
        s.turn[0] = g.getPhaseHandler().getTurn();
        s.turn[1] = g.getPhaseHandler().getPhase() == null ? -1 : g.getPhaseHandler().getPhase().ordinal();
        s.turn[2] = g.getPhaseHandler().getPlayerTurn() == null ? -1 : g.getPhaseHandler().getPlayerTurn().getId();
        s.turn[3] = g.getStack().size();
        final Combat c = g.getCombat();
        if (c != null) {
            s.combat[0] = c.getAttackers().size();
            s.combat[1] = c.getAllBlockers().size();
            long ids = 0;
            for (final Card a : c.getAttackers()) {
                ids += a.getId();
            }
            s.combat[2] = ids;
        }
        s.flags[0] = g.isNight() ? 1 : 0;
        g.forEachCardInGame(card -> {
            s.cards.put(card.getId(), cardValues(card));
            s.names.put(card.getId(), card.getName());
            return true;
        }, true);
        return s;
    }

    private static long[] cardValues(final Card c) {
        return new long[] {
            c.getZone() == null ? -1 : c.getZone().getZoneType().ordinal(),
            c.isTapped() ? 1 : 0,
            c.getController() == null ? 0 : c.getController().getId(),
            c.getNetPower(),
            c.getNetToughness(),
            c.getCurrentState().getType().toString().hashCode(),
            c.getColor().getColor(),
            c.getUnhiddenKeywords().size(),
            c.getCounters().hashCode(),
            c.getAttachedTo() == null ? 0 : c.getAttachedTo().getId(),
            c.getDamage(),
            c.isFaceDown() ? 1 : 0,
            c.isPhasedOut() ? 1 : 0,
            c.isSick() ? 1 : 0,
            c.getStaticAbilities().size(),
            c.getSVars().hashCode(),
            c.getCurrentStateName().ordinal(),
        };
    }

    /** The first difference from this fingerprint to {@code now}, or null when equal. */
    Diff diff(final EpochShadow now) {
        for (final Map.Entry<Integer, long[]> e : players.entrySet()) {
            final long[] b = now.players.get(e.getKey());
            if (b == null) {
                return new Diff("PLAYER", "gone", "player " + e.getKey() + " disappeared");
            }
            for (int i = 0; i < PLAYER_FIELDS.length; i++) {
                if (e.getValue()[i] != b[i]) {
                    return new Diff("PLAYER", PLAYER_FIELDS[i], "player " + e.getKey() + " " + e.getValue()[i] + " -> " + b[i]);
                }
            }
        }
        final String[] turnFields = {"turn", "phase", "activePlayer", "stackSize"};
        for (int i = 0; i < turn.length; i++) {
            if (turn[i] != now.turn[i]) {
                return new Diff(i == 3 ? "STACK" : "TURN", turnFields[i], turnFields[i] + " " + turn[i] + " -> " + now.turn[i]);
            }
        }
        final String[] combatFields = {"attackers", "blockers", "attackerIds"};
        for (int i = 0; i < combat.length; i++) {
            if (combat[i] != now.combat[i]) {
                return new Diff("COMBAT", combatFields[i], combatFields[i] + " " + combat[i] + " -> " + now.combat[i]);
            }
        }
        if (flags[0] != now.flags[0]) {
            return new Diff("GAMEFLAG", "night", "day/night changed");
        }
        for (final Map.Entry<Integer, long[]> e : cards.entrySet()) {
            final long[] b = now.cards.get(e.getKey());
            final String name = names.get(e.getKey()) + "#" + e.getKey();
            if (b == null) {
                return new Diff("CARD", "left", "card " + name + " left the game");
            }
            for (int i = 0; i < CARD_FIELDS.length; i++) {
                if (e.getValue()[i] != b[i]) {
                    return new Diff("CARD", CARD_FIELDS[i], "card " + name + " " + e.getValue()[i] + " -> " + b[i]);
                }
            }
        }
        for (final Integer id : now.cards.keySet()) {
            if (!cards.containsKey(id)) {
                return new Diff("CARD", "appeared", "card " + now.names.get(id) + "#" + id + " appeared");
            }
        }
        return null;
    }
}
