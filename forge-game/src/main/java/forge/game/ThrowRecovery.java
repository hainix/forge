package forge.game;

import forge.game.card.Card;

import java.util.function.BooleanSupplier;

/**
 * moxgate 0030 (owner 2026-11-11: "don't want one exception or throw to completely end the game"): the one place that decides
 * whether a RuntimeException thrown by a single game action may be CONTAINED instead of climbing out of the engine loop and
 * ending the whole game.
 *
 * <p>Held by {@link forge.game.zone.MagicStack} (one per game). Off until a host calls {@link #enable}; the engine's chokepoints
 * ({@code MagicStack.resolveStack}, {@code PhaseHandler} AI priority / declare attackers / declare blockers, {@code Combat}
 * damage assignment and the damage step, {@code GameAction.checkStateEffects} per card and per check) ask
 * {@link #contain} from a {@code catch (RuntimeException)} and rethrow when it says no. It says NO for everything that is a
 * deliberate unwind and not a fault:
 * <ul>
 *   <li>an {@link Error} anywhere in the cause chain (the cooperative kill {@link InterruptedGameLoopError}, the runaway
 *       guard's throwables, OutOfMemoryError, AssertionError), or an {@link InterruptedException};</li>
 *   <li>any throw while the thread is interrupted (the kill / dispose / runaway path interrupts the worker first);</li>
 *   <li>any throw once the game is over;</li>
 *   <li>any throw the host's gate refuses (the session is being torn down, a concede is pending or the host released a
 *       parked prompt, the runaway guard fired): the host's own release of a prompt makes the engine choke on a null and that
 *       throw must still end the game the way the host expects ({@code MatchSession.decidedBeforeTheThrow});</li>
 *   <li>the game's {@link #MAX_PER_GAME} budget being spent: a game that keeps throwing is broken, not unlucky, and ends as it
 *       always did, so a repeating fault can never spin.</li>
 * </ul>
 * Everything else is recorded (count, last card and throw site, the host's observer logs the full stack) and contained.
 */
public final class ThrowRecovery {

    /** Contained throws a single game may absorb before the next one ends it (a loop guard, not a tuning knob). */
    public static final int MAX_PER_GAME = 1000;

    /** One contained throw. */
    public static final class Recovered {
        public final String site;
        public final String card;
        public final Throwable error;
        public final int ordinal;

        Recovered(final String site, final String card, final Throwable error, final int ordinal) {
            this.site = site;
            this.card = card;
            this.error = error;
            this.ordinal = ordinal;
        }

        /** {@code "forge.game.Foo.bar(Foo.java:12)"} of the first frame, or empty. */
        public String throwSite() {
            final StackTraceElement[] st = error == null ? null : error.getStackTrace();
            return st == null || st.length == 0 ? "" : st[0].toString();
        }

        @Override
        public String toString() {
            return site + (card == null ? "" : " [" + card + "]") + ": " + error + " at " + throwSite();
        }
    }

    /** The host's hook: told of every contained throw (log the full stack, bump a metric). Never throws into the engine. */
    public interface Observer {
        void recovered(Game game, Recovered r);
    }

    private static volatile Observer observer;

    public static void setObserver(final Observer o) {
        observer = o;
    }

    private final Game game;
    private volatile boolean enabled;
    private volatile String label;
    private volatile BooleanSupplier gate;
    private volatile int count;
    private volatile Recovered last;

    public ThrowRecovery(final Game game) {
        this.game = game;
    }

    /**
     * Turn containment on for this game. {@code label} names the game in the host's log (a session id); {@code gate} (null =
     * always) is asked per throw, and false means "let this one unwind".
     */
    public void enable(final String label, final BooleanSupplier gate) {
        this.label = label;
        this.gate = gate;
        this.enabled = true;
    }

    public String label() {
        return label;
    }

    public boolean isEnabled() {
        return enabled;
    }

    /** How many throws this game has contained. */
    public int count() {
        return count;
    }

    /** The most recent contained throw, or null. */
    public Recovered last() {
        return last;
    }

    /**
     * May {@code ex}, thrown by one game action at {@code site} (about {@code card}, nullable), be contained? True = recorded and
     * the caller carries on; false = the caller must rethrow {@code ex} untouched.
     */
    public boolean contain(final RuntimeException ex, final String site, final Card card) {
        if (!enabled || ex == null) {
            return false;
        }
        if (Thread.currentThread().isInterrupted() || game == null || game.isGameOver()) {
            return false;
        }
        int depth = 0;
        for (Throwable c = ex; c != null && depth < 24; c = c.getCause(), depth++) {
            if (c instanceof Error || c instanceof InterruptedException) {
                return false;
            }
        }
        if (count >= MAX_PER_GAME) {
            return false;
        }
        final BooleanSupplier g = gate;
        if (g != null) {
            boolean ok;
            try {
                ok = g.getAsBoolean();
            } catch (final RuntimeException t) {
                ok = false;
            }
            if (!ok) {
                return false;
            }
        }
        final Recovered r = new Recovered(site, card == null ? null : card.getName(), ex, ++count);
        last = r;
        final Observer o = observer;
        if (o != null) {
            try {
                o.recovered(game, r);
            } catch (final RuntimeException ignored) {
                // a failing observer must never turn a contained throw back into a dead game
            }
        }
        return true;
    }
}
