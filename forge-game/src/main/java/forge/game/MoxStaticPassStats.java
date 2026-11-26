package forge.game;

import java.util.concurrent.atomic.AtomicInteger;

/**
 * moxgate patch 0114 (perf; br-20261103-runaway-draws-on-late-ai-boards): counters, off switches and verify mode for the
 * alternative-cost static-recompute skip in {@link GameActionUtil#getAlternativeCosts} / {@link AltCostStaticFilter}.
 *
 * <p>{@link #TARGETED_PASSES} / {@link #FULL_PASSES} count every {@code GameAction.checkStaticAbilities} that got past
 * the on-hold / game-over early returns, split by whether it carried a pre-list (the targeted pass on a throwaway
 * copy of a card) or not (a whole-board pass). {@link #SKIPPED_SPELLS} / {@link #RECHECK_REQUIRED} are the skip's hits and
 * misses ({@code /health.perfCaches.altCostStaticSkip}).
 *
 * <p>Switches, read once at class load (a flip needs a restart; tests set the volatile fields): {@code -Dmoxgate.perf.caches=off}
 * (every perf cache), {@code -Dmoxgate.perf.cache.altCostStaticSkip=off} (this one), or the older
 * {@code -Dforge.altCostStaticSkip=off}. Off restores the stock double pass verbatim.
 * {@code -Dmoxgate.perf.verify=true} (tests): every call that would skip is also run the stock way and the two results are
 * compared ({@link GameActionUtil#getAlternativeCosts}); a difference throws.
 */
public final class MoxStaticPassStats {
    private MoxStaticPassStats() {
    }

    public static final AtomicInteger TARGETED_PASSES = new AtomicInteger();
    public static final AtomicInteger FULL_PASSES = new AtomicInteger();
    /** Hits: spell abilities whose targeted pass AND reset the filter proved unnecessary. */
    public static final AtomicInteger SKIPPED_SPELLS = new AtomicInteger();
    /** Misses: spell abilities the filter could not clear, so the stock pass ran. */
    public static final AtomicInteger RECHECK_REQUIRED = new AtomicInteger();
    /** Static-ability condition evaluations made by {@code GameAction.hasStaticAbilityAffectingZone} (the stack gate). */
    public static final AtomicInteger GATE_CONDITION_EVALS = new AtomicInteger();
    /** Verify-mode disagreements (the call also throws). */
    public static final AtomicInteger VERIFY_MISMATCHES = new AtomicInteger();

    private static boolean off(final String prop) {
        return "off".equalsIgnoreCase(System.getProperty(prop));
    }

    public static volatile boolean skipEnabled = !off("moxgate.perf.caches") && !off("moxgate.perf.cache.altCostStaticSkip")
            && !off("forge.altCostStaticSkip");

    /** Cheap-first test order in {@code GameAction.hasStaticAbilityAffectingZone} (cache name staticGateOrder). */
    public static volatile boolean gateReorder = !off("moxgate.perf.caches") && !off("moxgate.perf.cache.staticGateOrder");

    public static volatile boolean verify = Boolean.getBoolean("moxgate.perf.verify");

    /** Set while a verify-mode call re-runs the stock path on this thread. */
    static final ThreadLocal<Boolean> FORCE_STOCK = ThreadLocal.withInitial(() -> Boolean.FALSE);
}
