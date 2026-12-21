package forge.game;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.ArrayList;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicLongArray;

import forge.game.card.Card;

/**
 * moxgate patch 0114 (perf, epoch; spec docs/superpowers/specs/2026-11-04-game-mutation-epoch-design.md): ONE per-Game mutation
 * epoch, Stage 0 plus the Stage 1 machinery.
 *
 * <p><b>The epoch.</b> A monotone counter plus one counter per {@link #CARD category}. In this conservative stage every bump is
 * {@link #bumpAll}: the engine marks the ACTION BOUNDARIES that can mutate anything the static pass reads, and bumps all categories
 * when a boundary closes. A boundary is {@link #enter}/{@link #exit} around: a zone add/remove/reorder/shuffle, a stack add/remove/
 * resolve, an ability resolution ({@code AbilityUtils.resolve}), a cost payment ({@code CostPayment.payCost*}) and a phase begin /
 * advance. Mutators that run outside all of these are exactly what the shadow check (below) finds; each one found names a boundary to add.
 *
 * <p><b>The consumer (staticPassSkip).</b> A whole-board {@code checkStaticAbilities} pass (empty pre-list) may be skipped iff
 * (1) the previous whole-board pass left a VALID record, (2) no boundary is open now (a pass inside a boundary is a pass after a
 * mutation the epoch has not closed yet, so it never skips), and (3) the epoch has not moved since that pass exited. A pass is recorded
 * valid only when no boundary closed while it ran and its per-static effect record equals the previous pass's (the STATICFX diff rule:
 * a pass that changed the effects is not yet a fixpoint, so one more pass must run). Targeted passes (non-empty pre-list, the alt-cost
 * ones) never consult nor update any of this.
 *
 * <p><b>Skipping is OFF</b> unless {@code -Dmoxgate.perf.epoch.skipPct=N} puts this game in the N percent chosen by game id; the default is
 * 0, so by default the consumer only COUNTS ({@link #WOULD_SKIP}, {@link #RAN}). On a sampled fraction of would-skip decisions
 * ({@code -Dmoxgate.perf.epoch.shadowPct}, default 5) the stock pass runs anyway and the state fingerprint taken when the last pass
 * exited is compared with the one taken now ({@link EpochShadow}); a difference is DRIFT: counted, logged once per signature with
 * category and field, kept (last 20), and it switches skipping off for that game (and for every game once {@link #maxDrift} is reached).
 *
 * <p>Switches, read once: {@code -Dmoxgate.perf.caches=off}, {@code -Dmoxgate.perf.cache.staticPassSkip=off} (everything inert).
 */
public final class GameEpoch {
    public static final int CARD = 0;
    public static final int PLAYER = 1;
    public static final int TURN = 2;
    public static final int STACK = 3;
    public static final int COMBAT = 4;
    public static final int GAMEFLAG = 5;
    public static final int STATICFX = 6;
    public static final int VISIBILITY = 7;
    public static final int CATEGORIES = 8;
    public static final String[] CATEGORY_NAMES = {"CARD", "PLAYER", "TURN", "STACK", "COMBAT", "GAMEFLAG", "STATICFX", "VISIBILITY"};

    // ---- global switches and statistics ------------------------------------------------------------------------------

    private static boolean off(final String prop) {
        return "off".equalsIgnoreCase(System.getProperty(prop));
    }

    /** Everything inert when false (boundaries do nothing, the pass is never judged). */
    public static volatile boolean enabled = !off("moxgate.perf.caches") && !off("moxgate.perf.cache.staticPassSkip");
    /** Percent of would-skip decisions that run the stock pass and compare fingerprints. */
    public static volatile int shadowPct = Integer.getInteger("moxgate.perf.epoch.shadowPct", 5);
    /** Percent of games (by game id) whose passes are really skipped. DEFAULT 0. */
    public static volatile int skipPct = Integer.getInteger("moxgate.perf.epoch.skipPct", 0);
    /** Drifts after which skipping is off for every game, no restart needed. */
    public static volatile int maxDrift = Integer.getInteger("moxgate.perf.epoch.maxDrift", 3);
    /** Tests: fingerprint at every observation point and treat any unexplained change as drift. */
    public static volatile boolean observeAll = Boolean.getBoolean("moxgate.perf.epoch.observeAll");

    public static final AtomicLong WOULD_SKIP = new AtomicLong();
    public static final AtomicLong RAN = new AtomicLong();
    public static final AtomicLong SKIPPED = new AtomicLong();
    /** moxgate 0264: passes skipped in AI rollout copies (kept apart from {@link #SKIPPED}, which is about real games). */
    public static final AtomicLong ROLLOUT_SKIPPED = new AtomicLong();
    public static final AtomicLong SHADOW_CHECKS = new AtomicLong();
    public static final AtomicLong DRIFT = new AtomicLong();
    public static final AtomicLong GAMES_DISABLED = new AtomicLong();

    private static final Set<String> SEEN_SIGNATURES = new HashSet<>();
    private static final Deque<String> LAST_DRIFTS = new ArrayDeque<>();

    /** The last (at most 20) drifts: category, field, epochs. */
    public static List<String> lastDrifts() {
        synchronized (LAST_DRIFTS) {
            return new ArrayList<>(LAST_DRIFTS);
        }
    }

    public static void resetStatsForTest() {
        WOULD_SKIP.set(0);
        RAN.set(0);
        SKIPPED.set(0);
        ROLLOUT_SKIPPED.set(0);
        SHADOW_CHECKS.set(0);
        DRIFT.set(0);
        GAMES_DISABLED.set(0);
        synchronized (LAST_DRIFTS) {
            LAST_DRIFTS.clear();
            SEEN_SIGNATURES.clear();
        }
    }

    // ---- per game ----------------------------------------------------------------------------------------------------

    private final Game game;
    private final AtomicLong epoch = new AtomicLong();
    private final AtomicLongArray cat = new AtomicLongArray(CATEGORIES);
    private final AtomicInteger depth = new AtomicInteger();

    private volatile boolean lastPassValid;
    private volatile long lastPassExitEpoch = -1;
    private volatile boolean inPass;
    private long passEntryEpoch;
    private long lastEffectHash;
    private boolean haveEffectHash;
    private EpochShadow exitFingerprint;
    private boolean captureExit;
    /** Per-game test override: null = decide by skipPct and the game id. */
    private volatile Boolean skipOverride;
    private volatile boolean driftDisabled;
    /** moxgate 0264: this game is a copy the AI plays a rollout in (thrown away afterwards). */
    private volatile boolean rolloutCopy;

    // observeAll bookkeeping
    private EpochShadow obsFingerprint;
    private long obsEpoch = -1;

    /** Shared inert instance for a card or object that has no game yet. */
    private static final GameEpoch NONE = new GameEpoch(null);

    GameEpoch(final Game game) {
        this.game = game;
    }

    /** The epoch of {@code g}, or an inert one when there is no game (a card not yet in play). */
    public static GameEpoch of(final Game g) {
        return g == null ? NONE : g.epoch();
    }

    public long epoch() {
        return epoch.get();
    }

    public long category(final int c) {
        return cat.get(c);
    }

    public int depth() {
        return depth.get();
    }

    /** Opens an action boundary. Always pair with {@link #exit} in a finally. */
    public void enter() {
        if (!enabled || game == null) {
            return;
        }
        if (observeAll && depth.get() == 0) {
            observe("boundary");
        }
        depth.incrementAndGet();
    }

    /** Closes an action boundary: every category moves. */
    public static final java.util.concurrent.ConcurrentHashMap<String, AtomicLong> SITES = new java.util.concurrent.ConcurrentHashMap<>();
    static final boolean DIAG_SITES = Boolean.getBoolean("moxgate.diag.epochSites");

    public void exit() {
        if (!enabled || game == null) {
            return;
        }
        if (DIAG_SITES) {
            final StackTraceElement[] st = new Throwable().getStackTrace();
            final String site = st[1].getClassName() + "." + st[1].getMethodName() + " <- " + st[2].getClassName() + "." + st[2].getMethodName();
            SITES.computeIfAbsent(site, k -> new AtomicLong()).incrementAndGet();
        }
        bumpAll();
        if (depth.decrementAndGet() == 0 && observeAll) {
            observe("boundary exit"); // records the post-boundary state under the new epoch
        }
    }

    /** Closes a boundary in which nothing changed: no bump (a quiet check must not invalidate the static-pass record). */
    public void exitQuiet() {
        if (!enabled || game == null) {
            return;
        }
        if (depth.decrementAndGet() == 0 && observeAll) {
            observe("quiet boundary exit");
        }
    }

    /** Every category moves (Stage 0: no fine-grained categories yet). */
    public void bumpAll() {
        final long e = epoch.incrementAndGet();
        for (int i = 0; i < CATEGORIES; i++) {
            cat.set(i, e);
        }
    }

    /** One category moves (Stage 2 will use this; the card mutators also stamp {@code card.mutEpoch}). */
    public void bump(final int category) {
        final long e = epoch.incrementAndGet();
        cat.set(category, e);
    }

    /**
     * moxgate 0264 (cheap search): marks this game as an AI rollout copy. A copy never takes shadow fingerprints (they measure the
     * epoch for the real game, and cost about a fifth of the static-pass time); with {@code skip} it also skips the whole-board passes
     * the epoch proves redundant, whatever skipPct says. A rollout is an estimate thrown away afterwards, so an undetected drift there
     * can only blur one sample, never change the real game.
     */
    public void markRolloutCopy(final boolean skip) {
        rolloutCopy = true;
        exitFingerprint = null;
        if (skip) {
            skipOverride = Boolean.TRUE;
        }
    }

    public boolean isRolloutCopy() {
        return rolloutCopy;
    }

    /** Whether this game's redundant whole-board passes are really skipped (not only counted). */
    public boolean skipsRedundantPasses() {
        return enabled && game != null && skippingEnabledForGame();
    }

    /** Test seam: force skipping on or off for THIS game regardless of skipPct. */
    public void setSkipOverrideForTest(final Boolean on) {
        skipOverride = on;
    }

    public boolean disabledByDrift() {
        return driftDisabled;
    }

    private boolean skippingEnabledForGame() {
        if (driftDisabled || DRIFT.get() >= maxDrift) {
            return false;
        }
        final Boolean o = skipOverride;
        if (o != null) {
            return o;
        }
        final int pct = skipPct;
        if (pct <= 0) {
            return false;
        }
        if (pct >= 100) {
            return true;
        }
        return Math.floorMod(game.getId() * 0x9E3779B1, 100) < pct;
    }

    /** True when the previous whole-board pass left a valid record and nothing has happened since. */
    public boolean passMaySkip() {
        return lastPassValid && depth.get() == 0 && epoch.get() == lastPassExitEpoch;
    }

    // ---- the static-pass consumer --------------------------------------------------------------------------------------

    /**
     * Called at the entry of a whole-board pass (after the on-hold and game-over early returns).
     *
     * @return true when the pass is to be SKIPPED
     */
    public boolean onPassEntry() {
        if (!enabled) {
            return false;
        }
        if (observeAll && depth.get() == 0) {
            observe("pass");
        }
        if (inPass) {
            lastPassValid = false; // a pass inside a pass: nothing can be said about the state either leaves
        }
        passEntryEpoch = epoch.get();
        final boolean may = passMaySkip();
        if (!may) {
            RAN.incrementAndGet();
            beginPass(shouldCaptureExit());
            return false;
        }
        WOULD_SKIP.incrementAndGet();
        final int pct = shadowPct;
        final boolean shadow = !rolloutCopy && (pct >= 100 || (pct > 0 && ThreadLocalRandom.current().nextInt(100) < pct));
        if (shadow && exitFingerprint != null) {
            SHADOW_CHECKS.incrementAndGet();
            final EpochShadow now = EpochShadow.take(game);
            final EpochShadow.Diff diff = exitFingerprint.diff(now);
            if (diff != null) {
                recordDrift(diff, "would-skip pass entry");
            }
            // the stock pass runs: a sampled would-skip is never skipped
            beginPass(true);
            return false;
        }
        if (skippingEnabledForGame() && !shadow) {
            (rolloutCopy ? ROLLOUT_SKIPPED : SKIPPED).incrementAndGet();
            return true;
        }
        // not skipped (skipping off for this game, or a sampled decision with no fingerprint yet: this pass's exit takes one)
        beginPass(shadow || shouldCaptureExit());
        return false;
    }

    private boolean shouldCaptureExit() {
        if (rolloutCopy && !observeAll) {
            return false; // moxgate 0264: a rollout copy is never shadow-checked, so its fingerprints would go unused
        }
        final int pct = shadowPct;
        return observeAll || pct >= 100 || (pct > 0 && ThreadLocalRandom.current().nextInt(100) < pct);
    }

    private void beginPass(final boolean capture) {
        inPass = true;
        captureExit = capture;
    }

    /**
     * Called when a pass that was not skipped has finished (also on an exception: {@code ok} false).
     */
    public void onPassExit(final boolean ok) {
        if (!enabled || !inPass) {
            return;
        }
        inPass = false;
        final boolean quiet = epoch.get() == passEntryEpoch;
        final long h = effectHash();
        final boolean fxSame = haveEffectHash && h == lastEffectHash;
        lastEffectHash = h;
        haveEffectHash = true;
        if (!fxSame) {
            bump(STATICFX);
        }
        lastPassValid = ok && quiet && fxSame;
        lastPassExitEpoch = epoch.get();
        exitFingerprint = captureExit && lastPassValid ? EpochShadow.take(game) : null;
    }

    /** Order-independent hash of every static effect currently applied (source, ability, affected ids, params). */
    private long effectHash() {
        long sum = 0;
        for (final StaticEffect se : game.getStaticEffects().getEffects()) {
            long h = se.getSource() == null ? 0 : se.getSource().getId();
            h = h * 31 + se.getTimestamp();
            h = h * 31 + (se.getParams() == null ? 0 : se.getParams().hashCode());
            long a = 0;
            for (final Card c : se.getAffectedCards()) {
                a += mix(c.getId());
            }
            h = h * 31 + a;
            long p = 0;
            for (final forge.game.player.Player pl : se.getAffectedPlayers()) {
                p += mix(pl.getId());
            }
            h = h * 31 + p;
            sum += mix(h);
        }
        return sum;
    }

    private static long mix(long x) {
        x ^= x >>> 33;
        x *= 0xff51afd7ed558ccdL;
        x ^= x >>> 33;
        x *= 0xc4ceb9fe1a85ec53L;
        x ^= x >>> 33;
        return x;
    }

    // ---- shadow / drift ------------------------------------------------------------------------------------------------

    private void observe(final String where) {
        final EpochShadow now = EpochShadow.take(game);
        final long e = epoch.get();
        if (obsFingerprint != null && e == obsEpoch) {
            final EpochShadow.Diff diff = obsFingerprint.diff(now);
            if (diff != null) {
                recordDrift(diff, "observed at " + where);
            }
        }
        obsFingerprint = now;
        obsEpoch = e;
    }

    private void recordDrift(final EpochShadow.Diff diff, final String where) {
        DRIFT.incrementAndGet();
        if (!driftDisabled) {
            driftDisabled = true;
            GAMES_DISABLED.incrementAndGet();
        }
        lastPassValid = false;
        final String line = "epoch=" + epoch.get() + " " + diff + " (" + where + ")";
        synchronized (LAST_DRIFTS) {
            if (LAST_DRIFTS.size() >= 20) {
                LAST_DRIFTS.removeFirst();
            }
            LAST_DRIFTS.addLast(line);
            if (SEEN_SIGNATURES.add(diff.signature() + "@" + where)) {
                System.err.println("EPOCH-DRIFT first occurrence of " + diff.signature() + ": " + line);
            }
        }
    }
}
