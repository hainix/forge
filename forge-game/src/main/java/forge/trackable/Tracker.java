package forge.trackable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

import com.google.common.collect.HashBasedTable;
import com.google.common.collect.Lists;
import com.google.common.collect.Table;

import forge.trackable.TrackableTypes.TrackableType;

/**
 * Per-game lookup + change-coalescing ledger for {@link TrackableObject}s. Owned by the
 * game thread; every TrackableObject in an active game's view holds a reference to one
 * instance.
 *
 * <p><b>Object lookup.</b> Stores ({@link TrackableTypes.TrackableType}, id) -> instance.
 * Used by deserialization to resolve {@code IdRef} stand-ins back to canonical objects.
 *
 * <p><b>Freeze model.</b> {@link #freeze()}/{@link #unfreeze()} bracket a region during
 * which {@link TrackableObject#set} queues changes rather than applying them. When the
 * freeze counter reaches zero, queued changes replay through {@code set} and may cascade
 * into consumer dirty-bit updates. Used to bundle the state changes of a multi-step
 * engine effect into a single coherent post-effect snapshot. {@link #flush()} drains the
 * queue without leaving the frozen state.
 *
 * <p><b>Thread safety (moxgate patch 0112, br-20261103-81o7ij).</b> Upstream documents this class as game
 * thread only, and an online four-player Commander game died with
 * {@code NullPointerException: Cannot read field "object" because "change" is null @ Tracker.unfreeze:68}:
 * a null element in an {@code ArrayList} that only the game thread should ever touch, i.e. another thread
 * queued into it ({@code ArrayList.add} publishes the size before the element) while the game thread's
 * freeze bracket replayed it. The host runs engine code on threads other than the worker on purpose (the
 * per-game GUI thread's click lane, the pay-window drainer, an AI eval that outlived its bounded join), so
 * the unguarded list is a latent crash, not a rule that was merely broken once. The counter and the queue
 * are now guarded by one lock, the replay walks a snapshot taken under it (so a re-entrant bracket inside a
 * replayed {@code set} queues for the NEXT unfreeze instead of corrupting this one), and a change that
 * arrives after the last unfreeze won the race is applied at once instead of being stranded in a queue
 * nothing will drain. The lock is never held across a callback into {@code set}.
 *
 * <p>This makes the structure safe, not the bracket: two threads inside one freeze still share one
 * logical counter, so a second thread's mutation lands in the first thread's bracket. That is a host
 * bug to FIND, and the first such access in each game is reported (thread name, the bracket owner's
 * name and stack, the offender's stack) through {@link #contentionSink} and stderr, once per game.
 */
public class Tracker {
    /** Guards {@link #freezeCounter}'s writes, {@link #delayedPropChanges}, {@link #freezeOwner} and {@link #contentionReported}. */
    private final Object lock = new Object();
    /** Written only under {@link #lock}; volatile so the hot {@link #isFrozen()} read (every {@code TrackableObject.set}) takes no lock. */
    private volatile int freezeCounter = 0;
    private final List<DelayedPropChange> delayedPropChanges = Lists.newArrayList();
    /** The thread that took the counter from 0 to 1: the bracket's owner. Null while unfrozen. */
    private Thread freezeOwner;
    private boolean contentionReported;

    /**
     * Receives one report per game (per Tracker) the first time a thread other than the open bracket's
     * owner freezes, unfreezes, queues into or clears the tracker. Set once by the host at startup; null
     * (the default) leaves only the stderr line. Must not block: it runs on the offending thread.
     */
    public static volatile Consumer<String> contentionSink;

    private final Table<TrackableType<?>, Integer, Object> objLookups = HashBasedTable.create();

    public final boolean isFrozen() {
        return freezeCounter > 0;
    }

    public void freeze() {
        final String report;
        synchronized (lock) {
            report = noteAccess("freeze");
            if (freezeCounter == 0) {
                freezeOwner = Thread.currentThread();
            }
            freezeCounter = freezeCounter + 1;
        }
        publish(report);
    }

    // Note: objLookups exist on the tracker and not on the TrackableType because
    // TrackableType is global and Tracker is per game.
    @SuppressWarnings("unchecked")
    public <T> T getObj(TrackableType<T> type, Integer id) {
        return (T)objLookups.get(type, id);
    }

    public boolean hasObj(TrackableType<?> type, Integer id) {
        return objLookups.contains(type, id);
    }

    public <T> void putObj(TrackableType<T> type, Integer id, T val) {
        objLookups.put(type, id, val);
    }

    public void unfreeze() {
        final List<DelayedPropChange> replay;
        final String report;
        synchronized (lock) {
            if (freezeCounter <= 0) {
                return;
            }
            report = noteAccess("unfreeze");
            freezeCounter = freezeCounter - 1;
            if (freezeCounter > 0) {
                replay = null;
            } else {
                freezeOwner = null;
                if (delayedPropChanges.isEmpty()) {
                    replay = null;
                } else {
                    replay = new ArrayList<>(delayedPropChanges);
                    delayedPropChanges.clear();
                }
            }
        }
        publish(report);
        if (replay == null) {
            return;
        }
        //after being unfrozen, ensure all changes delayed during freeze are now applied
        for (final DelayedPropChange change : replay) {
            change.object.set(change.prop, change.value);
        }
    }

    public void flush() {
        // unfreeze and refreeze the tracker in order to flush current pending properties
        if (!isFrozen()) {
            return;
        }
        unfreeze();
        freeze();
    }

    public void addDelayedPropChange(final TrackableObject object, final TrackableProperty prop, final Object value) {
        final boolean queued;
        String report = null;
        synchronized (lock) {
            queued = freezeCounter > 0;
            if (queued) {
                report = noteAccess("queue");
                delayedPropChanges.add(new DelayedPropChange(object, prop, value));
            }
        }
        publish(report);
        if (!queued) {
            // The freeze this change was queued for was released between TrackableObject.set's isFrozen() read
            // and here. Nothing will ever replay a queue entry now, so apply it (set re-queues if a new freeze
            // opened in the meantime).
            object.set(prop, value);
        }
    }

    public void clearDelayed() {
        final String report;
        synchronized (lock) {
            report = delayedPropChanges.isEmpty() ? null : noteAccess("clear");
            delayedPropChanges.clear();
        }
        publish(report);
    }

    /**
     * Read-only peek at delayed property changes queued for a specific object.
     */
    public Map<TrackableProperty, Object> getDelayedPropsFor(TrackableObject obj) {
        synchronized (lock) {
            if (delayedPropChanges.isEmpty()) {
                return Collections.emptyMap();
            }
            Map<TrackableProperty, Object> result = new EnumMap<>(TrackableProperty.class);
            for (DelayedPropChange change : delayedPropChanges) {
                if (change.object == obj) {
                    result.put(change.prop, change.value);
                }
            }
            return result;
        }
    }

    /** True once a non-owner thread touched an open bracket on this tracker (reported once per Tracker). */
    public boolean wasContended() {
        synchronized (lock) {
            return contentionReported;
        }
    }

    /**
     * Caller holds {@link #lock}; returns the report to {@link #publish} after releasing it, or null. A second thread inside another thread's open bracket is the precondition of
     * the 81o7ij crash; the first one per game is reported with both stacks so the next report names the caller.
     * A dead or parked owner (a leaked freeze healed later by the game thread, or a worker waiting on a person) is not contention.
     */
    private String noteAccess(final String op) {
        if (contentionReported || freezeCounter <= 0) {
            return null;
        }
        final Thread owner = freezeOwner;
        final Thread me = Thread.currentThread();
        if (owner == null || owner == me || !owner.isAlive()) {
            return null;
        }
        // An owner parked on a person (the stock input latch, a decision) or waiting on an AI eval is not
        // running, so a handoff to the GUI thread's click lane is the designed single-writer exchange, not a
        // race. Only an owner that is actually executing (RUNNABLE) or blocked on a monitor can interleave.
        final Thread.State ownerState = owner.getState();
        if (ownerState == Thread.State.WAITING || ownerState == Thread.State.TIMED_WAITING) {
            return null;
        }
        contentionReported = true;
        final StringBuilder sb = new StringBuilder();
        sb.append("TRACKER-CONTENTION op=").append(op)
                .append(" thread=").append(me.getName())
                .append(" bracketOwner=").append(owner.getName())
                .append(" depth=").append(freezeCounter)
                .append(" queued=").append(delayedPropChanges.size())
                .append("\nOffender stack:");
        for (final StackTraceElement f : me.getStackTrace()) {
            sb.append("\n\tat ").append(f);
        }
        sb.append("\nBracket owner stack:");
        for (final StackTraceElement f : owner.getStackTrace()) {
            sb.append("\n\tat ").append(f);
        }
        return sb.toString();
    }

    /** Prints and sinks a report {@link #noteAccess} built. Called with NO lock held: the sink is host code. */
    private static void publish(final String report) {
        if (report == null) {
            return;
        }
        System.err.println(report);
        final Consumer<String> sink = contentionSink;
        if (sink != null) {
            try {
                sink.accept(report);
            } catch (final RuntimeException ignored) {
                // a diagnostic must never cost the game its tracker
            }
        }
    }

    private class DelayedPropChange {
        private final TrackableObject object;
        private final TrackableProperty prop;
        private final Object value;
        private DelayedPropChange(final TrackableObject object0, final TrackableProperty prop0, final Object value0) {
            object = object0;
            prop = prop0;
            value = value0;
        }
        @Override public String toString() {
            return "Set " + prop + " of " + object + " to " + value;
        }
    }
}
