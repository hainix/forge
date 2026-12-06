package forge.game;

/**
 * moxgate patch 0004: thrown from hot engine chokepoints ({@code GameAction.checkStateEffects},
 * {@code CardLists.filter}) when the current thread has been interrupted — i.e. its game session
 * was disposed or its AI evaluation cancelled.
 *
 * <p>Deliberately extends {@link Error}, not {@code RuntimeException}: Forge's code base is full
 * of broad {@code catch (Exception)} blocks that would swallow a runtime exception and let the
 * loop spin on. An {@code Error} unwinds the whole stack and kills the thread, reclaiming a
 * CPU-bound worker that ignores {@code Thread.interrupt} (which cannot be {@code Thread.stop}ped
 * on modern Java). The forge-host wrappers catch {@code Throwable} at the top of every game
 * worker / AI eval future and tear the session down cleanly.</p>
 */
public final class InterruptedGameLoopError extends Error {
    private static final long serialVersionUID = 1L;

    public InterruptedGameLoopError() {
        super("engine loop interrupted (cooperative kill of a cancelled game thread)");
    }
}
