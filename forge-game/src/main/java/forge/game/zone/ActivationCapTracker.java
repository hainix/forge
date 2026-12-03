package forge.game.zone;

import forge.game.card.Card;
import forge.game.player.Player;

import java.util.HashMap;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Per-turn activation counts behind the AI's run-away cap (moxgate patch 0030, loops lane,
 * 2026-10-17). Forge's own {@code ComputerUtil.preventRunAwayActivations} counts per
 * {@code SpellAbility} OBJECT ({@code Card.getAbilityActivatedThisTurn}), so a loop that activates
 * from a brand-new permanent every cycle (Kiki-Jiki / Conspicuous Snoop copying itself, a token
 * minted per pass) restarts the count each time and never trips; and it is skipped entirely for any
 * ability that carries {@code AILogic$}. This counts per (activating player, host card NAME,
 * ability description) instead -- the identity that survives a token copy -- from what the stack
 * actually saw: {@link MagicStack#add} records every non-copied spell cast, non-mana activated
 * ability and OPTIONAL trigger put on the stack, and the stack clears the table at each turn.
 *
 * <p>Progress-aware: the cap allows {@link #WINDOW} activations, and extends by another window only
 * if, during the window just used up, some live opponent of the activator reached a NEW
 * closest-to-losing record (lowest life, lowest library, most poison, most commander damage taken),
 * up to {@link #HARD_CEILING} per key. A real kill loop (Heliod + Walking Ballista, Goblin Bombardment
 * over a Krenko board) moves an opponent every cycle and finishes; every no-progress loop (equip that
 * fizzles, dice, a token copy of the same creature) moves nobody and is stopped at the window. The
 * records are taken at every activation AND at every check, so a lumpy kill loop keeps extending no
 * matter where its hits fall relative to the window boundary, and a bounded oscillation (gain k, lose
 * k) earns at most one extra window. This is the host's former {@code ProgressAwareCounter} moved
 * into the engine, where the counts live.
 *
 * <p>Proven no-ops (the host's former NoOpRepeatTracker, Guard 1a, moved here): for an AI activation
 * {@link MagicStack#add} also hands over a lazy {@link forge.game.GameStateFingerprint} of the game as the ability
 * goes on the stack. When an activation of a key finds the game in exactly the state the previous
 * activation of that key did, the previous one changed nothing (a zero-cost equip that fizzles, a free
 * ability with no effect). After {@link #NOOP_LIMIT} such repeats in a row the key is refused for the
 * rest of the turn, however far below the {@link #WINDOW} it is: on a loop that costs seconds a cycle
 * the difference between the third repeat and the fortieth is a minute-long stall of the AI's turn.
 * Three rather than one because hidden randomness (a lost coin flip) leaves the state identical and is
 * legitimately worth retrying; the refusal outlives a state change because the fingerprint includes the
 * phase, and forgetting at every phase change would burn three cycles per priority window instead.
 *
 * <p>Deterministic: no random, no wall clock; two runs of the same game agree. Not thread-safe;
 * confined to the game thread like the rest of the stack.
 */
public final class ActivationCapTracker {

    /** Activations of one key allowed per window before the AI is told to stop. */
    public static final int WINDOW = 40;
    /** Absolute per-turn ceiling for one key, progress or not: a loop that "progresses" forever
     *  (an opponent with a bottomless life total) stays finite. */
    public static final int HARD_CEILING = 600;
    /** Consecutive activations of one key that found the game unchanged since the previous one. */
    public static final int NOOP_LIMIT = 3;

    private static final class Entry {
        /** Per opponent id: best-so-far {min life, min library, max poison, max commander damage}. */
        final Map<Integer, int[]> best;
        int total;
        int inWindow;
        boolean recordInWindow;
        /** Fingerprint of the game when this key was last activated (null: never computed). */
        String lastState;
        int noOpRun;
        boolean noOpStopped;

        Entry(final Map<Integer, int[]> first) {
            this.best = first;
        }
    }

    private final Map<String, Entry> entries = new HashMap<>();

    public void clear() {
        entries.clear();
    }

    /** Stable identity of an activation: who, which card (by NAME), which ability (by description). */
    public static String key(final Player activator, final Card host, final String description) {
        return (activator == null ? -1 : activator.getId()) + "|" + (host == null ? "" : host.getName())
                + "|" + normalize(description);
    }

    /** Strips the per-instance noise a description can embed ("[Zone Changer: Token (376)]", "(376)"). */
    static String normalize(final String description) {
        if (description == null) {
            return "";
        }
        return description
                .replaceAll("\\[[^\\]]*\\]", "")
                .replaceAll("\\(\\d+\\)", "")
                .replaceAll("\\s+", " ")
                .trim();
    }

    /** One more activation of {@code key} just went on the stack. */
    public void record(final String key, final Player activator) {
        record(key, activator, null);
    }

    /**
     * Same, with the game state at the moment of the activation ({@code state} null: not measured, e.g. a
     * human's activation, which nothing ever refuses). Equal to the previous activation's state means that
     * activation changed nothing.
     */
    public void record(final String key, final Player activator, final Supplier<String> state) {
        final Map<Integer, int[]> now = lossDistances(activator);
        final String fp = state == null ? null : state.get();
        final Entry e = entries.get(key);
        if (e == null) {
            final Entry fresh = new Entry(now);
            fresh.total = 1;
            fresh.inWindow = 1;
            fresh.lastState = fp;
            entries.put(key, fresh);
            return;
        }
        if (recordNewBests(e.best, now)) {
            e.recordInWindow = true;
        }
        e.total++;
        e.inWindow++;
        if (fp != null) {
            e.noOpRun = fp.equals(e.lastState) ? e.noOpRun + 1 : 0;
            e.lastState = fp;
            if (e.noOpRun >= NOOP_LIMIT) {
                e.noOpStopped = true;
            }
        }
    }

    /** True when {@code key} was refused for changing nothing {@link #NOOP_LIMIT} times running. */
    public boolean noOpStopped(final String key) {
        final Entry e = entries.get(key);
        return e != null && e.noOpStopped;
    }

    /**
     * True when {@code key} has used up its window (or the hard ceiling) this turn and the AI must
     * not pick it again. Mutating on purpose: a used-up window with a new record in it is extended
     * here, exactly once, so the answer to a second ask in the same decision is the same.
     */
    public boolean exceeded(final String key, final Player activator) {
        final Entry e = entries.get(key);
        if (e == null) {
            return false;
        }
        if (e.noOpStopped || e.total >= HARD_CEILING) {
            return true;
        }
        if (e.inWindow < WINDOW) {
            return false; // room left: the (cheap) ask costs nothing; records are folded at each activation
        }
        // the window is used up: fold in the state the AI is deciding from now (the last activation has
        // resolved by here), then decide
        if (recordNewBests(e.best, lossDistances(activator))) {
            e.recordInWindow = true;
        }
        if (!e.recordInWindow) {
            return true;
        }
        e.recordInWindow = false;
        e.inWindow = 0;
        return false;
    }

    /** How many times {@code key} was recorded this turn (diagnostics and tests). */
    public int count(final String key) {
        final Entry e = entries.get(key);
        return e == null ? 0 : e.total;
    }

    /** Per live opponent (by player id): {life, library size, poison, max commander damage taken}. */
    private static Map<Integer, int[]> lossDistances(final Player activator) {
        final Map<Integer, int[]> out = new HashMap<>();
        if (activator == null) {
            return out;
        }
        for (final Player opp : activator.getOpponents()) {
            if (opp.hasLost()) {
                continue;
            }
            int maxCommanderDamage = 0;
            for (final Map.Entry<Card, Integer> dmg : opp.getCommanderDamage()) {
                maxCommanderDamage = Math.max(maxCommanderDamage, dmg.getValue());
            }
            out.put(opp.getId(), new int[] {
                opp.getLife(),
                opp.getCardsIn(forge.game.zone.ZoneType.Library).size(),
                opp.getPoisonCounters(),
                maxCommanderDamage,
            });
        }
        return out;
    }

    /**
     * Folds {@code now} into {@code best} component-wise (closest to losing wins) and returns true
     * when any component of an opponent already tracked strictly beat its record. An opponent not
     * yet tracked is seeded, not counted as a record.
     */
    private static boolean recordNewBests(final Map<Integer, int[]> best, final Map<Integer, int[]> now) {
        boolean record = false;
        for (final Map.Entry<Integer, int[]> e : now.entrySet()) {
            final int[] b = best.get(e.getKey());
            final int[] n = e.getValue();
            if (b == null) {
                best.put(e.getKey(), n.clone());
                continue;
            }
            if (n[0] < b[0]) { b[0] = n[0]; record = true; }
            if (n[1] < b[1]) { b[1] = n[1]; record = true; }
            if (n[2] > b[2]) { b[2] = n[2]; record = true; }
            if (n[3] > b[3]) { b[3] = n[3]; record = true; }
        }
        return record;
    }
}
