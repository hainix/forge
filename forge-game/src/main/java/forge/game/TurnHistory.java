package forge.game;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * moxgate 0030: a per-turn history copy budget. Forge keeps a "this turn" list of last-known-information copies for many
 * things (cards added to a zone, spells cast, damage events, cards that left the battlefield or graveyard, counters added
 * and removed, cards sacrificed, discarded, lands played), one fresh copy per event, for the rest of the turn (some for
 * the next turn too). A loop run makes thousands of events of the same card in one turn: 2026-11-26 r1, one game held
 * 515,440 Card objects (~10 GB of the box's 16 GB heap) and the heap gate refused every new game for three hours.
 *
 * <p>Every list keeps ONE ENTRY PER EVENT, so every count and "this turn" filter reads exactly as before; only the copy
 * behind an entry is shared. Per list and per turn:</p>
 * <ul>
 *   <li>the first {@link #COPIES_PER_KEY} events of one key (a card id) each get a copy of their own;</li>
 *   <li>every later event of that key reuses that key's newest copy (one reference per entry, no new object);</li>
 *   <li>and once a list has made {@link #COPIES_PER_TURN} copies in the turn, every later event, of any key, reuses the
 *       newest copy of the list (a token flood: each token is a different card id, so the per-key budget never trips).</li>
 * </ul>
 * A normal game never reaches either bound (a card changes zones a handful of times a turn, a board holds a few hundred
 * cards). What a bound costs when it trips: an entry past it reads the properties of an earlier copy of the same card
 * (or, past the list bound, of another card), so a filter on a property that changed between those events can read the
 * older value. Loops only; a bug report beats the box going down.
 *
 * <p>One instance per list, cleared where the list is cleared. Single-threaded: the game thread owns the lists.</p>
 *
 * @param <T> the copy type (Card, SpellAbility)
 */
public final class TurnHistory<T> {
    /** Copies of one key (card id) one list keeps per turn. */
    public static final int COPIES_PER_KEY = 8;
    /** Copies one list keeps per turn whatever the keys. */
    public static final int COPIES_PER_TURN = 2000;

    private static final class Slot<T> {
        int made;
        T newest;
    }

    private Map<Long, Slot<T>> slots;
    private int made;
    private T newest;

    /** The key of one card in one kind of event: kinds keep one list's different sources (damage source vs target) apart. */
    public static long key(final int cardId, final int kind) {
        return ((long) kind << 32) | (cardId & 0xffffffffL);
    }

    /**
     * The copy to record for an event of {@code key}: {@code fresh}'s result while the key and the list are under budget,
     * else the key's (or the list's) newest copy. {@code fresh} is only called when a new copy is wanted.
     */
    public T keep(final long key, final Supplier<? extends T> fresh) {
        if (made >= COPIES_PER_TURN && newest != null) {
            return newest;
        }
        if (slots == null) {
            slots = new HashMap<>();
        }
        Slot<T> slot = slots.get(key);
        if (slot == null) {
            slot = new Slot<>();
            slots.put(key, slot);
        } else if (slot.made >= COPIES_PER_KEY) {
            return slot.newest;
        }
        final T copy = fresh.get();
        slot.made++;
        slot.newest = copy;
        made++;
        newest = copy;
        return copy;
    }

    /** {@link #keep(long, Supplier)} for a copy the caller has already made (it is dropped when the budget says to share). */
    public T keep(final long key, final T ready) {
        return keep(key, () -> ready);
    }

    /**
     * The replacement for an entry whose copy is being refreshed (a newer last-known state of the same card): a fresh
     * copy only while the key is under budget and {@code old} is the key's newest; past the budget the key's newest copy
     * is returned and nothing new is made, so a refresh can never grow the list's copies.
     */
    public T refresh(final long key, final T old, final Supplier<? extends T> fresh) {
        final Slot<T> slot = slots == null ? null : slots.get(key);
        if (slot == null) {
            return fresh.get();
        }
        if (slot.made >= COPIES_PER_KEY) {
            return slot.newest;
        }
        final T copy = fresh.get();
        if (slot.newest == old) {
            slot.newest = copy;
            if (newest == old) {
                newest = copy;
            }
        }
        return copy;
    }

    /** A new turn: every key and the list start again. */
    public void clear() {
        slots = null;
        made = 0;
        newest = null;
    }
}
