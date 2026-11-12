package forge.gamemodes.match.input;

import forge.util.IHasForgeLog;
import forge.gamemodes.match.Selection;
import forge.gui.FThreads;
import forge.player.PlayerControllerHuman;

import java.util.concurrent.CountDownLatch;

public abstract class InputSyncronizedBase extends InputBase implements InputSynchronized, IHasForgeLog {

    private static final long serialVersionUID = 8756177361251703052L;
    private final CountDownLatch cdlDone;

    public InputSyncronizedBase(final PlayerControllerHuman controller) {
        super(controller);
        cdlDone = new CountDownLatch(1);
    }

    @Override
    public void awaitLatchRelease() {
        FThreads.assertExecutedByEdt(false);
        netLog.trace("awaitLatchRelease() starting on {}, thread = {}", this.getClass().getSimpleName(), Thread.currentThread().getName());
        final WorkerHandoff h = handoff;
        if (h != null) {
            h.parking();
        }
        awaiter = Thread.currentThread();
        awaiting = true;
        try {
            getController().getGui().awaitInput(cdlDone);
        } catch (final InterruptedException e) {
            // moxgate patch 0009: an interrupt at a parked input latch means this thread's
            // game session is DEAD (host dispose(), a WorkerWatchdog sweep, or process
            // shutdown) — die here, exactly like the patch-0004 chokepoints. Upstream
            // swallowed the exception (report + return), which (a) let the worker march on
            // and answer the input with garbage, and (b) CLEARED the interrupt flag as a
            // side effect of the throw, so the freed worker passed every patch-0004
            // chokepoint clean and re-parked on the NEXT input. The watchdog re-interrupted
            // it every sweep; every sweep repeated the same swallow — the 2026-07-21
            // "zombie worker" WEDGE-RESTART crashloop that killed live networked matches
            // every ~10 minutes. The desktop GUI never interrupts an input-parked thread
            // (the EDT drives inputs via button events), so upstream behavior is unchanged.
            // Locked by InputLatchInterruptKillTest.
            Thread.currentThread().interrupt();
            throw new forge.game.InterruptedGameLoopError();
        } finally {
            awaiting = false;
        }
        netLog.trace("awaitLatchRelease() UNBLOCKED on {}, thread = {}", this.getClass().getSimpleName(), Thread.currentThread().getName());
        // moxgate patch 0009 (part 2): the worker is awake and about to run engine code. The host marks it
        // "running" and holds it only until the ONE GUI task that was executing when it was released (the
        // click handler's tail) has finished. See WorkerHandoff.
        if (h != null) {
            h.resumed();
        }
    }

    /**
     * moxgate patch 0009 (part 2, br-20261019-z9sodl): the host's view of the game worker's person-waits.
     * A window is answered ON the host's GUI thread; stop() releases the worker's latch from the MIDDLE of that
     * handler, and the handler keeps running (returns up through the input, flushes frames, dumps the live game)
     * while the released worker pushes the spell and runs checkStaticAbilities: two threads in StaticEffects,
     * ConcurrentModificationException. The host implements this so its GUI thread never STARTS an engine read
     * once the worker has been released, and the worker waits only for the one GUI task already running.
     * Null on desktop Forge (no host): every call site is a no-op there.
     */
    public interface WorkerHandoff {
        /** On the releasing thread, BEFORE the latch is counted down: the worker is about to run again. */
        void beforeRelease(forge.game.Game game);
        /**
         * Same, told WHICH thread waits on the latch being released (br-20261019-gui-thread-race-static-effects-cme):
         * the game worker, or a pay window's serial drainer parked on a NESTED window. A host that tells them apart
         * must not mark the (still parked) worker running because a drainer was let go. Defaults to the one-arg call.
         */
        default void beforeRelease(forge.game.Game game, Thread awaiter) {
            beforeRelease(game);
        }
        /** On the worker, as it is about to park on a latch. */
        void parking();
        /** On the worker, right after its latch released and before it touches the engine. */
        void resumed();
    }

    public static volatile WorkerHandoff handoff;

    /** True while the worker thread is blocked on (or entering) this latch. */
    private volatile boolean awaiting;
    /** The thread that is (or last was) blocked on this latch; read by stop() for the hand-off. */
    private volatile Thread awaiter;

    @Override
    public final void relaseLatchWhenGameIsOver() {
        cdlDone.countDown();
    }

    public void showAndWait() {
        getController().getInputQueue().setInput(this);
        awaitLatchRelease();
    }

    @Override
    public final void stop() {
        onStop();
        getController().getGui().setSelection(Selection.ofChosen(getController().getKeptMarks()));

        // ensure input won't accept any user actions.
        FThreads.invokeInEdtNowOrLater(this::setFinished);

        // thread irrelevant
        if (getController().getInputQueue().getInput() != null) {
            getController().getInputQueue().removeInput(InputSyncronizedBase.this);
        }
        // moxgate patch 0009 (part 2): flip the host's "worker running" state BEFORE the release signal, and
        // only when the worker is actually parked on THIS latch (a stale input's stop() frees nobody).
        final WorkerHandoff h = handoff;
        if (h != null && awaiting) {
            h.beforeRelease(getController().getGame(), awaiter);
        }
        cdlDone.countDown();
    }

    protected void onStop() { }
}
