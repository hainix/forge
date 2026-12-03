package forge.game.staticability;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

import forge.game.Game;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

/**
 * moxgate 0077: a check-scoped index of "which cards carry a static ability of mode X".
 *
 * <p>The mana solver / offer gate asks the same three questions once per source it prices:
 * {@code CostAdjustment.adjust} (raise / reduce / set cost), {@code StaticAbilityCantBeCast}
 * (can't cast / activate / play) and {@code StaticAbilityCantSacrifice}. Each answers by building
 * {@code game.getCardsIn(zones)} (one hashed collection insert per permanent) and walking every
 * card's static abilities, although a handful of cards at most have a static of that mode. On a
 * 350-permanent board that was about a third of the solver's time.
 *
 * <p>Inside {@link #withScope} the first query for a (zones, modes) {@link Spec} walks the zones
 * once and keeps the cards, in the original iteration order, that have at least one static ability
 * whose mode set intersects the spec. Later queries return that short list. Everything a caller
 * did per card afterwards (conditions, zone checks, valid-card matching) still runs live on the
 * survivors, so only cards that could never contribute (no static of the mode) are skipped. Outside
 * a scope {@link #sources} returns {@code game.getCardsIn(zones)} unchanged.
 *
 * <p>Invalidation: the scope is meant for read-only legality probes, which change no card's static
 * abilities and move no card. As a belt-and-braces guard each query compares the game's timestamp
 * counter (bumped by every zone change, layer effect and trait / keyword grant) and the sizes of the
 * zones the specs read against the values recorded when the cache was built, and drops the cache on
 * any difference. A caller that always adds a probed card itself to the scan (the cast spell's
 * host) keeps doing so; the index never decides about the card under test.
 *
 * <p>The combat modes joined later (AssignCombatDamageAsUnblocked, AssignNoCombatDamage,
 * CombatDamageToughness and, in StaticAbilityCantAttackBlock, CantAttack / CanAttackDefender /
 * CantBlock / CantBlockBy / MinMaxBlocker): the same per-source scan shape, reached once per creature
 * by the host's board dump and once per attacker / blocker pair by the declare-blockers decision.
 *
 * <p>{@link #anyHas} is the public census: "does any static of mode X exist among the engine's
 * static-source cards", mode only, conditions ignored (a superset of what any per-card scan can
 * match), answered from the index inside a scope and by one early-exit walk outside it.
 */
public final class StaticModeIndex {

    /** A fixed (zones, modes) question. Create once, as a static constant; identity is the cache key. */
    public static final class Spec {
        private final Iterable<ZoneType> zones;
        private final EnumSet<StaticAbilityMode> modes;

        public Spec(final Iterable<ZoneType> zones, final StaticAbilityMode first, final StaticAbilityMode... rest) {
            this.zones = zones;
            this.modes = EnumSet.of(first, rest);
        }

        private boolean carries(final Card c) {
            return carries(c.getStaticAbilities());
        }

        private boolean carries(final Iterable<StaticAbility> statics) {
            for (final StaticAbility st : statics) {
                for (final StaticAbilityMode m : modes) {
                    if (st.checkMode(m)) {
                        return true;
                    }
                }
            }
            return false;
        }
    }

    private static final class GameIndex {
        long timestamp;
        long zoneSizes;
        final Map<Iterable<ZoneType>, ZoneWalk> byZones = new IdentityHashMap<>();
        final Map<Spec, Entry> bySpec = new IdentityHashMap<>();
    }

    /**
     * One pass over a zone set: every card (by Card.equals, i.e. id, exactly what a CardCollection of
     * them dedups on) and, for the cards that have any static ability at all, that one defensive copy
     * of the list. Every Spec over the same zones is then answered from this without touching the
     * game again, so adding a mode costs a filter over the statics-bearing cards, not another walk.
     */
    private static final class ZoneWalk {
        final Set<Card> all = new HashSet<>();
        final List<Card> withStatics = new ArrayList<>();
        final List<List<StaticAbility>> staticsOf = new ArrayList<>();
    }

    private static final class Entry {
        ZoneWalk walk;
        final List<Card> carriers = new ArrayList<>();
    }

    private static final ThreadLocal<Map<Game, GameIndex>> SCOPE = new ThreadLocal<>();

    /** {@code -Dforge.staticModeIndex=false} makes every scope a pass-through (A/B and escape hatch). */
    private static final boolean ENABLED = !"false".equalsIgnoreCase(System.getProperty("forge.staticModeIndex"));

    private StaticModeIndex() {
    }

    /** moxgate 0077: set only by {@link #withoutIndex}; makes {@link #open} a pass-through on this thread. */
    private static final ThreadLocal<Boolean> DISABLED = new ThreadLocal<>();

    private static final java.util.concurrent.atomic.AtomicLong UNSCOPED_SCANS = new java.util.concurrent.atomic.AtomicLong();

    /**
     * Diagnostic counter: how many {@link #sources} / {@link #sourcesPlus} / {@link #sourcesFirst} /
     * {@link #anyHas} / {@link #carriers} calls ran with NO scope open, i.e. each one walked every static-source
     * card. A hot path that is meant to be indexed holds this flat (operation-count gates read it).
     */
    public static long unscopedScans() {
        return UNSCOPED_SCANS.get();
    }

    /**
     * TEST-ONLY: run {@code probe} with the index off on this thread (every scope opened inside is a
     * pass-through), i.e. exactly the stock unindexed scans. The reference side of the scoped == unscoped
     * equivalence tests; call it outside any open scope.
     */
    public static <T> T withoutIndex(final Supplier<T> probe) {
        final Boolean prev = DISABLED.get();
        DISABLED.set(Boolean.TRUE);
        try {
            return probe.get();
        } finally {
            if (prev == null) {
                DISABLED.remove();
            } else {
                DISABLED.set(prev);
            }
        }
    }

    /** Re-entrant: only the outermost call opens (and closes) the scope. */
    public static <T> T withScope(final Supplier<T> probe) {
        try (Scope ignored = open()) {
            return probe.get();
        }
    }

    /** A scope handle for try-with-resources; closing an inner (re-entrant) or pass-through handle is a no-op. */
    public static final class Scope implements AutoCloseable {
        private final boolean owner;

        private Scope(final boolean owner) {
            this.owner = owner;
        }

        @Override
        public void close() {
            if (owner) {
                SCOPE.remove();
            }
        }
    }

    /**
     * Opens a scope for a read-only legality probe: {@code try (StaticModeIndex.Scope s = StaticModeIndex.open())}.
     * Re-entrant like {@link #withScope}: only the outermost handle owns (and removes) the scope, so
     * the handle must be closed on every path (always use try-with-resources). Never hold one across
     * anything that mutates the game or waits on a player.
     */
    public static Scope open() {
        if (!ENABLED || DISABLED.get() != null || SCOPE.get() != null) {
            return new Scope(false);
        }
        SCOPE.set(new IdentityHashMap<>());
        return new Scope(true);
    }

    private static final java.util.concurrent.atomic.AtomicLong ZONE_WALKS = new java.util.concurrent.atomic.AtomicLong();

    /** Diagnostic counter: how many times a scope walked a zone set (one per zones per index build). For tests. */
    public static long zoneWalks() {
        return ZONE_WALKS.get();
    }

    /**
     * The cards of {@code game.getCardsIn(spec.zones)} (same order) that carry a static ability of
     * one of the spec's modes; the full collection when no scope is open.
     */
    public static Iterable<Card> sources(final Game game, final Spec spec) {
        final Map<Game, GameIndex> scope = SCOPE.get();
        if (scope == null) {
            UNSCOPED_SCANS.incrementAndGet();
            return game.getCardsIn(spec.zones);
        }
        return entry(scope, game, spec).carriers;
    }

    /**
     * {@link #sources} followed by {@code extra} unless a card equal to it (same id) is already in the
     * zones, i.e. exactly {@code new CardCollection(game.getCardsIn(zones))} plus {@code add(extra)}.
     */
    public static Iterable<Card> sourcesPlus(final Game game, final Spec spec, final Card extra) {
        final Map<Game, GameIndex> scope = SCOPE.get();
        if (scope == null) {
            UNSCOPED_SCANS.incrementAndGet();
            final CardCollection all = new CardCollection(game.getCardsIn(spec.zones));
            all.add(extra);
            return all;
        }
        final Entry e = entry(scope, game, spec);
        if (e.walk.all.contains(extra)) {
            return e.carriers;
        }
        final List<Card> withExtra = new ArrayList<>(e.carriers.size() + 1);
        withExtra.addAll(e.carriers);
        withExtra.add(extra);
        return withExtra;
    }

    /**
     * {@code firsts} first (null entries skipped, equal ones kept once), then the carriers that are not
     * equal to any of them: exactly {@code new CardCollection(first)}, {@code add(second)} ... followed
     * by {@code addAll(game.getCardsIn(zones))}, minus the non-carriers.
     */
    public static Iterable<Card> sourcesFirst(final Game game, final Spec spec, final Card... firsts) {
        final Map<Game, GameIndex> scope = SCOPE.get();
        if (scope == null) {
            UNSCOPED_SCANS.incrementAndGet();
            final CardCollection all = new CardCollection();
            for (final Card f : firsts) {
                if (f != null) {
                    all.add(f);
                }
            }
            all.addAll(game.getCardsIn(spec.zones));
            return all;
        }
        final List<Card> carriers = entry(scope, game, spec).carriers;
        final List<Card> out = new ArrayList<>(carriers.size() + firsts.length);
        for (final Card f : firsts) {
            if (f != null && !out.contains(f)) {
                out.add(f);
            }
        }
        final int nFirst = out.size();
        for (final Card c : carriers) {
            boolean dup = false;
            for (int i = 0; i < nFirst && !dup; i++) {
                dup = c.equals(out.get(i));
            }
            if (!dup) {
                out.add(c);
            }
        }
        return out;
    }

    private static final Map<StaticAbilityMode, Spec> MODE_SPECS = new ConcurrentHashMap<>();

    private static Spec specFor(final StaticAbilityMode mode) {
        return MODE_SPECS.computeIfAbsent(mode, m -> new Spec(ZoneType.STATIC_ABILITIES_SOURCE_ZONES, m));
    }

    /**
     * Does any card in the engine's static-source zones ({@code ZoneType.STATIC_ABILITIES_SOURCE_ZONES}) carry
     * a static ability of one of {@code modes}? Mode only: conditions, zones and parameters are NOT
     * checked, so a {@code false} is exact ("no per-card scan of this mode can match") and a
     * {@code true} only means "worth running the live per-card checks". A phased-out permanent is not in
     * those zones, as for every scan that uses {@code game.getCardsIn}; a scan that adds the card under
     * test itself (CantBlock, AssignNoCombatDamage, ...) still does so.
     *
     * <p>Valid inside and outside {@link #withScope}: inside it reads the index (the same one the
     * per-card scans use), outside it is one early-exit walk of the zones.
     */
    public static boolean anyHas(final Game game, final StaticAbilityMode first, final StaticAbilityMode... rest) {
        final Map<Game, GameIndex> scope = SCOPE.get();
        if (scope != null) {
            if (!entry(scope, game, specFor(first)).carriers.isEmpty()) {
                return true;
            }
            for (final StaticAbilityMode m : rest) {
                if (!entry(scope, game, specFor(m)).carriers.isEmpty()) {
                    return true;
                }
            }
            return false;
        }
        UNSCOPED_SCANS.incrementAndGet();
        final EnumSet<StaticAbilityMode> modes = EnumSet.of(first, rest);
        for (final Card c : game.getCardsIn(ZoneType.STATIC_ABILITIES_SOURCE_ZONES)) {
            for (final StaticAbility st : c.getStaticAbilities()) {
                for (final StaticAbilityMode m : modes) {
                    if (st.checkMode(m)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    /**
     * The cards of the static-source zones that carry a static ability of {@code mode}, in zone
     * order (mode only, conditions NOT checked). Inside a scope this is the index list; outside it a
     * filtered walk. For callers that name the card responsible after a live scan said yes.
     */
    public static Iterable<Card> carriers(final Game game, final StaticAbilityMode mode) {
        final Spec spec = specFor(mode);
        final Map<Game, GameIndex> scope = SCOPE.get();
        if (scope != null) {
            return entry(scope, game, spec).carriers;
        }
        UNSCOPED_SCANS.incrementAndGet();
        final List<Card> out = new ArrayList<>();
        for (final Card c : game.getCardsIn(spec.zones)) {
            if (spec.carries(c)) {
                out.add(c);
            }
        }
        return out;
    }

    private static Entry entry(final Map<Game, GameIndex> scope, final Game game, final Spec spec) {
        GameIndex gi = scope.get(game);
        final long ts = game.getTimestamp();
        final long sizes = zoneSizes(game);
        if (gi == null || gi.timestamp != ts || gi.zoneSizes != sizes) {
            gi = new GameIndex();
            gi.timestamp = ts;
            gi.zoneSizes = sizes;
            scope.put(game, gi);
        }
        Entry e = gi.bySpec.get(spec);
        if (e == null) {
            ZoneWalk w = gi.byZones.get(spec.zones);
            if (w == null) {
                w = new ZoneWalk();
                ZONE_WALKS.incrementAndGet();
                final CardCollectionView all = game.getCardsIn(spec.zones);
                for (final Card c : all) {
                    w.all.add(c);
                    final List<StaticAbility> sts = new ArrayList<>();
                    for (final StaticAbility st : c.getStaticAbilities()) {
                        sts.add(st);
                    }
                    if (!sts.isEmpty()) {
                        w.withStatics.add(c);
                        w.staticsOf.add(sts);
                    }
                }
                gi.byZones.put(spec.zones, w);
            }
            e = new Entry();
            e.walk = w;
            for (int i = 0; i < w.withStatics.size(); i++) {
                if (spec.carries(w.staticsOf.get(i))) {
                    e.carriers.add(w.withStatics.get(i));
                }
            }
            gi.bySpec.put(spec, e);
        }
        return e;
    }

    private static long zoneSizes(final Game game) {
        long n = game.getStackZone().size();
        for (final Player p : game.getPlayers()) {
            n = n * 31 + p.getZone(ZoneType.Battlefield).size();
            n = n * 31 + p.getZone(ZoneType.Graveyard).size();
            n = n * 31 + p.getZone(ZoneType.Exile).size();
            n = n * 31 + p.getZone(ZoneType.Command).size();
        }
        return n;
    }
}
