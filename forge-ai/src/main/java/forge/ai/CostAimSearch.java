package forge.ai;

import forge.game.Game;
import forge.game.GameObject;
import forge.game.InterruptedGameLoopError;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.ability.effects.CharmEffect;
import forge.game.card.Card;
import forge.game.keyword.Keyword;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetRestrictions;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityMode;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Moxgate: the cheapest LEGAL assignment of modes, X and targets for a spell or ability, priced by the engine
 * (br-20261025-wdycg4 / 69li09 / n2lcu3: Hinata, Heliod's Intervention, Sublime Epiphany). Ported from forge-host's
 * PredictedTargets (AGENTS.md rule 17: an engine decision belongs in the engine); the host keeps no search of its own.
 *
 * <p>CR 601.2b-f: modes, X and targets are all chosen BEFORE the total cost is determined (601.2f), and a modifier
 * may scale with any of them (Hinata: per target; Escalate: per mode; Strive: per target beyond the first). A
 * prediction (the offer gate, the X-announce ceiling) asks its question earlier than that, so it must price "the
 * best legal assignment" of the three, never the empty one. This class finds that assignment WITHOUT recognizing
 * any reducer shape: it fills each empty targeting slot, and for an unchosen modal root each mode, with the
 * candidates whose aiming the engine's own {@link ComputerUtilMana#calculateManaCost} (the call
 * {@code canPayManaCost} opens with) prices cheapest.</p>
 *
 * <p><b>Contract.</b> {@link #bestAim} is read-only: it adds picks to targeting slots that were EMPTY on entry and
 * removes them in a {@code finally}. {@link Aim#run} puts the aiming in place on the root for the duration of a
 * probe (chaining the chosen modes, adding the picks) and undoes it exactly afterwards. Every pick is a target the
 * player could click: legality is the engine's own {@code canTarget} / {@code canTargetSpellAbility}.</p>
 *
 * <p><b>Optimism, by design.</b> The question is "is there SOME aiming under which this is payable", so the cheapest
 * aiming is the right one to price; a play that later fails to pay is cancellable and reverts, a hidden legal play
 * is not recoverable. When a target-reading RAISE is reachable (Hinata's opponent half, Boreal Elemental) the empty
 * state is not a legal one, so the cheapest LEGAL aiming is the price ({@link Aim#exact()}).</p>
 *
 * <p><b>Bounded.</b> {@link #priceMayDependOnAim} is a structural no-op guard read off {@code CostAdjustment.adjust}
 * itself: with no {@code ReduceCost}/{@code SetCost}/target-reading {@code RaiseCost} static anywhere that method
 * scans and no {@code ReduceCost$} param in the chain, no aiming can change the price and the search never starts.
 * Inside, at most {@link #MAX_CANDIDATES} candidates per pick, {@link #MAX_PRICINGS} engine pricings per search
 * ({@link #MAX_MODE_PRICINGS} for a modal one). Left alone (priced as the plain, unaimed state): Random /
 * opponent-chosen ({@code Chooser}) / {@code Pawprint} / {@code CanRepeatModes} modes, entwine and copies, and
 * Spree / Tiered, whose modes carry their own cost.</p>
 */
public final class CostAimSearch {

    private CostAimSearch() { }

    /** Legal candidates considered per pick. */
    public static final int MAX_CANDIDATES = 16;

    /** Engine pricings one aiming search may spend, all slots together. */
    public static final int MAX_PRICINGS = 64;

    /** The same budget for a modal (Charm) search, which prices every remaining mode with its own targets each round. */
    public static final int MAX_MODE_PRICINGS = 256;

    /** Most targets one slot is filled to, and most legal candidates listed per slot. An X announce is at most 99,
     *  and the fill must be able to reach X targets or an X-scaled discount is under-counted. */
    public static final int MAX_FILL = 100;

    /** Engine pricings run by aiming searches (a bound test reads it). */
    private static final LongAdder PRICINGS = new LongAdder();

    public static long pricingsRun() {
        return PRICINGS.sum();
    }

    // ---- sweep memo -------------------------------------------------------------------------------------------

    /** Per-sweep memo; null outside {@link #withSweepCache}, so a lone probe never caches. */
    private static final ThreadLocal<SweepCache> SWEEP = new ThreadLocal<>();

    private static final class SweepCache {
        final Map<SpellAbility, Aim> aims = new IdentityHashMap<>();
        final Map<SpellAbility, List<GameObject>> cheaperRoots = new IdentityHashMap<>();
        final Map<Game, Boolean> boardReducers = new IdentityHashMap<>();
        final Map<Game, Boolean> boardRaisers = new IdentityHashMap<>();
    }

    /**
     * Runs {@code sweep} with a fresh aiming memo (the chosen aiming per ability, and the board-wide reducer and
     * raise scans). Re-entrant: an inner sweep shares the outer scope. The sweep must not change game state.
     */
    public static <T> T withSweepCache(final Supplier<T> sweep) {
        if (SWEEP.get() != null) {
            return sweep.get();
        }
        SWEEP.set(new SweepCache());
        try {
            return sweep.get();
        } finally {
            SWEEP.remove();
        }
    }

    // ---- the result -------------------------------------------------------------------------------------------

    /**
     * An aiming: per chain slot the picks to add, and, for a modal spell with nothing chosen, the modes to chain with
     * each mode's picks (per mode, one pick list for each targeting ability of the mode's own chain, see
     * {@link #modeSlots}). {@link #NONE} when the unaimed state is best.
     *
     * <p>{@code exact}: the aiming is the ONLY legal state to price (a mandatory target or mode whose engine price
     * is HIGHER than the empty state, a target-reading raise), so a caller must not first try the cheaper, illegal,
     * unaimed price.</p>
     */
    public record Aim(List<SpellAbility> slots, List<List<GameObject>> picks,
                      List<AbilitySub> modes, List<List<List<GameObject>>> modePicks, boolean exact) {
        public static final Aim NONE = new Aim(List.of(), List.of(), List.of(), List.of(), false);

        public boolean isNone() {
            return this == NONE;
        }

        /** Runs {@code probe} with this aiming in place on {@code root}, then puts the prior state back. */
        public <T> T run(final SpellAbility root, final Supplier<T> probe) {
            if (this == NONE) {
                return probe.get();
            }
            final boolean chained = chainChosenModes(root);
            final List<List<GameObject>> added = new ArrayList<>(slots.size());
            try {
                for (int i = 0; i < slots.size(); i++) {
                    final SpellAbility slot = slots.get(i);
                    final List<GameObject> done = new ArrayList<>();
                    added.add(done);
                    if (slot.getTargets() != null && slot.getTargets().isEmpty()) {
                        for (final GameObject pick : picks.get(i)) {
                            slot.getTargets().add(pick);
                            done.add(pick);
                        }
                    }
                }
                return probe.get();
            } finally {
                for (int i = 0; i < added.size(); i++) {
                    slots.get(i).getTargets().removeAll(added.get(i));
                }
                if (chained) {
                    root.setSubAbility(null);
                }
            }
        }

        /** {@link #run} for a boolean probe. */
        public boolean test(final SpellAbility root, final BooleanSupplier probe) {
            return run(root, probe::getAsBoolean);
        }

        /** Chains the chosen modes onto {@code root} (only when nothing is chained yet) and aims every targeting
         *  ability of every mode; {@link #run} drops the chained clones, and the picks with them. */
        private boolean chainChosenModes(final SpellAbility root) {
            if (modes.isEmpty() || root.getSubAbility() != null || root.getActivatingPlayer() == null) {
                return false;
            }
            final List<AbilitySub> clones = CharmEffect.chainAbilitiesWithClones(root, new ArrayList<>(modes));
            for (int i = 0; i < clones.size() && i < modePicks.size(); i++) {
                addPicks(clones.get(i), nextClone(clones, i), modePicks.get(i));
            }
            return true;
        }
    }

    /** The mode clone chained right after {@code clones.get(i)}, null for the last. */
    private static SpellAbility nextClone(final List<AbilitySub> clones, final int i) {
        return i + 1 < clones.size() ? clones.get(i + 1) : null;
    }

    /** {@code mode} and every sub-ability chained under it that targets, in chain order, up to (not including)
     *  {@code stopAt}, the next mode clone: the slots one mode aims. */
    private static List<SpellAbility> modeSlots(final SpellAbility mode, final SpellAbility stopAt) {
        final List<SpellAbility> slots = new ArrayList<>();
        // moxgate 0101: CharmEffect appends every clone at the TAIL, so a mode's chain runs on into the modes after it
        for (SpellAbility cur = mode; cur != null && cur != stopAt; cur = cur.getSubAbility()) {
            if (cur.usesTargeting() && cur.getTargets() != null) {
                slots.add(cur);
            }
        }
        return slots;
    }

    /** Adds each of {@code picksPerSlot} to the matching targeting slot of {@code mode}'s chain ({@link #modeSlots}). */
    private static void addPicks(final SpellAbility mode, final SpellAbility stopAt,
                                 final List<List<GameObject>> picksPerSlot) {
        final List<SpellAbility> slots = modeSlots(mode, stopAt);
        for (int i = 0; i < slots.size() && i < picksPerSlot.size(); i++) {
            for (final GameObject pick : picksPerSlot.get(i)) {
                slots.get(i).getTargets().add(pick);
            }
        }
    }

    /** Immutable deep copy of per-mode, per-slot pick lists. */
    private static List<List<List<GameObject>>> freezeModes(final List<List<List<GameObject>>> picksPer) {
        final List<List<List<GameObject>>> frozen = new ArrayList<>(picksPer.size());
        for (final List<List<GameObject>> mode : picksPer) {
            frozen.add(freeze(mode));
        }
        return List.copyOf(frozen);
    }

    /** Immutable deep copy of per-slot pick lists. */
    private static List<List<GameObject>> freeze(final List<List<GameObject>> picksPer) {
        final List<List<GameObject>> frozen = new ArrayList<>(picksPer.size());
        for (final List<GameObject> p : picksPer) {
            frozen.add(List.copyOf(p));
        }
        return List.copyOf(frozen);
    }

    /** Rethrows what must never be contained by a probe's fail-open catch: the cooperative kill (patch 0004) and
     *  VM errors. Everything else is an ordinary fault the caller treats as "cannot price". */
    private static void rethrowIfKill(final Throwable t) {
        if (t instanceof InterruptedGameLoopError) {
            throw (InterruptedGameLoopError) t;
        }
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
    }

    // ---- public entry points ----------------------------------------------------------------------------------

    /**
     * The engine-cheapest aiming of {@code sa}'s modes and empty targeting slots, or {@link Aim#NONE} when nothing
     * beats the unaimed price (or nothing can, see {@link #priceMayDependOnAim}). Memoized per sweep when no X is
     * published ({@code x == null}); an X-probe is priced per candidate X and never cached.
     *
     * @param activator who would cast it; null reads {@code sa}'s activating player, else its host's controller
     * @param x         the candidate X ({@code extraMana}) to price at, or null for a spell with no X
     */
    public static Aim bestAim(final SpellAbility sa, final Player activator, final Integer x) {
        if (!priceMayDependOnAim(sa)) {
            return Aim.NONE;
        }
        final Player who = activator != null ? activator : activatorOf(sa);
        if (who == null) {
            return Aim.NONE;
        }
        final boolean modal = modalUnchosen(sa);
        final List<SpellAbility> slots = modal ? List.of() : emptySlots(sa);
        if (slots.isEmpty() && !modal) {
            return Aim.NONE;
        }
        final SweepCache cache = x == null ? SWEEP.get() : null;
        if (cache != null) {
            final Aim known = cache.aims.get(sa);
            if (known != null) {
                return known;
            }
        }
        final Aim aim = search(sa, slots, modal, who, x);
        if (cache != null) {
            cache.aims.put(sa, aim);
        }
        return aim;
    }

    /** Runs {@code probe} with {@code sa} aimed at its engine-cheapest legal assignment, when aiming changes the
     *  engine's price; otherwise unaimed. Read-only by contract. */
    public static <T> T evaluate(final SpellAbility sa, final Supplier<T> probe) {
        return bestAim(sa, null, null).run(sa, probe);
    }

    /** {@link #evaluate(SpellAbility, Supplier)} for a boolean probe. */
    public static boolean test(final SpellAbility sa, final BooleanSupplier probe) {
        return evaluate(sa, probe::getAsBoolean);
    }

    /**
     * {@link #evaluate} for an X candidate (CR 601.2b: X is announced before the total cost exists, and a modifier
     * may scale with X-many targets). Publishes {@code x} on the ability for the search and the probe, so a target
     * count written in X ({@code TargetMin$ X}) reads {@code x}, and prices every candidate at {@code x}. The X
     * announce ceiling calls this once per candidate X.
     */
    public static <T> T evaluateAtX(final SpellAbility sa, final int x, final Supplier<T> probe) {
        if (!priceMayDependOnAim(sa)) {
            return probe.get();
        }
        return withPublishedX(sa, x, () -> bestAim(sa, null, x).run(sa, probe));
    }

    /** Borrows X on the ability, its root and the host's cast SA (the same three places
     *  {@code ComputerUtilMana.calculateManaCost} publishes it) and puts all three back exactly. */
    public static <T> T withPublishedX(final SpellAbility sa, final int x, final Supplier<T> body) {
        final SpellAbility root = sa.getRootAbility();
        final Card host = sa.getHostCard();
        final SpellAbility castSA = host == null ? null : host.getCastSA();
        final Integer savedSa = sa.getXManaCostPaid();
        final Integer savedRoot = root.getXManaCostPaid();
        final Integer savedCast = castSA == null ? null : castSA.getXManaCostPaid();
        sa.setXManaCostPaid(x);
        root.setXManaCostPaid(x);
        if (castSA != null) {
            castSA.setXManaCostPaid(x);
        }
        try {
            return body.get();
        } finally {
            if (castSA != null) {
                castSA.setXManaCostPaid(savedCast);
            }
            root.setXManaCostPaid(savedRoot);
            sa.setXManaCostPaid(savedSa);
        }
    }

    /**
     * "Is there SOME aiming under which {@code probe} holds?" - the offer gate's question. When a target-reading
     * RAISE is reachable the empty state is not a legal one, so the cheapest legal aiming is priced first and, if
     * it costs more than the empty state, is the only state asked about. Otherwise tries the unaimed state first
     * (the common case and the only one on a board with no reducer), then the engine-cheapest aiming, then each
     * single root target the engine prices below the unaimed cost on its own (exactness for a one-target ability
     * whose cheapest aiming differs from its payable one only in which pip it removes). Each stage runs only when
     * the previous one failed.
     */
    public static boolean testAny(final SpellAbility sa, final BooleanSupplier probe) {
        Aim early = null;
        final Card host = sa == null ? null : sa.getHostCard();
        if (host != null && host.getGame() != null && targetRaiseReachable(host)) {
            early = bestAim(sa, null, null);
            if (early.exact()) {
                return early.run(sa, probe::getAsBoolean);
            }
        }
        if (probe.getAsBoolean()) {
            return true;
        }
        final Aim aim = early != null ? early : bestAim(sa, null, null);
        if (aim == Aim.NONE) {
            return false;
        }
        if (aim.run(sa, probe::getAsBoolean)) {
            return true;
        }
        return anyCheaperSingleRootAim(sa, aim, probe);
    }

    /** The third stage of {@link #testAny}. The engine pricing (one per legal candidate, bounded by
     *  {@link #MAX_CANDIDATES}) is done once per ability per sweep by {@link #cheaperSingleRoots}; every later
     *  disjunct only re-runs its own probe over the few candidates that price lower. */
    private static boolean anyCheaperSingleRootAim(final SpellAbility sa, final Aim tried,
                                                   final BooleanSupplier probe) {
        for (final GameObject candidate : cheaperSingleRoots(sa, tried)) {
            sa.getTargets().add(candidate);
            try {
                if (probe.getAsBoolean()) {
                    return true;
                }
            } finally {
                sa.getTargets().remove(candidate);
            }
        }
        return false;
    }

    /** Single root targets (other than the already-tried aiming) the engine prices below the unaimed
     *  cost. Memoized per sweep, so the pricing runs once. */
    public static List<GameObject> cheaperSingleRoots(final SpellAbility sa, final Aim tried) {
        if (tried.slots().isEmpty() || tried.slots().get(0) != sa || sa.getMaxTargets() != 1) {
            return List.of();
        }
        final SweepCache cache = SWEEP.get();
        if (cache != null) {
            final List<GameObject> known = cache.cheaperRoots.get(sa);
            if (known != null) {
                return known;
            }
        }
        final Player activator = activatorOf(sa);
        final List<GameObject> cheaper = new ArrayList<>();
        final int baseline = price(sa, activator, 0);
        if (baseline > 0) {
            final List<GameObject> triedPicks = tried.picks().get(0);
            for (final GameObject candidate : legalTargetCandidates(sa, activator, MAX_CANDIDATES)) {
                if (triedPicks.contains(candidate)) {
                    continue;
                }
                sa.getTargets().add(candidate);
                try {
                    final int p = price(sa, activator, 0);
                    if (p >= 0 && p < baseline) {
                        cheaper.add(candidate);
                    }
                } finally {
                    sa.getTargets().remove(candidate);
                }
            }
        }
        final List<GameObject> result = List.copyOf(cheaper);
        if (cache != null) {
            cache.cheaperRoots.put(sa, result);
        }
        return result;
    }

    // ---- slots and modes --------------------------------------------------------------------------------------

    /** The chain's targeting slots with nothing chosen yet, root first. */
    private static List<SpellAbility> emptySlots(final SpellAbility sa) {
        final List<SpellAbility> slots = new ArrayList<>();
        for (SpellAbility cur = sa; cur != null; cur = cur.getSubAbility()) {
            if (cur.usesTargeting() && cur.getTargets() != null && cur.getTargets().isEmpty()) {
                slots.add(cur);
            }
        }
        return slots;
    }

    /**
     * A modal spell whose modes are not chosen yet and whose choice this search can model: a plain
     * {@code Charm} root with no sub-ability. Left alone (priced as today): entwine and copies (all or no modes
     * are not a choice), Random / opponent-chosen / repeatable / Pawprint modes, and Spree / Tiered, whose modes
     * carry their own cost that the offer gate prices another way.
     */
    private static boolean modalUnchosen(final SpellAbility sa) {
        if (sa.getApi() != ApiType.Charm || sa.getSubAbility() != null || sa.isCopied() || sa.isEntwine()
                || sa.getActivatingPlayer() == null) {
            return false;
        }
        for (final String p : new String[] {"Random", "Chooser", "Pawprint", "CanRepeatModes"}) {
            if (sa.hasParam(p)) {
                return false;
            }
        }
        final Card host = sa.getHostCard();
        return host != null && !host.hasKeyword(Keyword.SPREE) && !host.hasKeyword(Keyword.TIERED);
    }

    private static Player activatorOf(final SpellAbility sa) {
        final Card host = sa.getHostCard();
        return sa.getActivatingPlayer() != null ? sa.getActivatingPlayer()
                : host == null ? null : host.getController();
    }

    /** True when the engine's price for {@code sa} could depend on how it is aimed: a reducer, a SetCost floor or a
     *  target-reading raise is reachable. The structural no-op guard that keeps a plain board search-free. */
    public static boolean priceMayDependOnAim(final SpellAbility sa) {
        if (sa == null || sa.getPayCosts() == null) {
            return false;
        }
        final Card host = sa.getHostCard();
        if (host == null || host.getGame() == null) {
            return false;
        }
        return costReducerReachable(sa, host) || targetRaiseReachable(host);
    }

    // ---- the search -------------------------------------------------------------------------------------------

    /** One search's state: the pricing budget, the running engine price, and whether a candidate went unpriced. */
    private static final class Ctx {
        final SpellAbility sa;
        final Player activator;
        final Integer x;
        int budget;
        int current;
        /** Some legal candidate was never priced although the priced ones differed, so "cheapest" is not proven. */
        boolean truncated;

        Ctx(final SpellAbility sa, final Player activator, final Integer x, final int budget) {
            this.sa = sa;
            this.activator = activator;
            this.x = x;
            this.budget = budget;
        }

        int price() {
            budget--;
            return CostAimSearch.price(sa, activator, x == null ? 0 : x);
        }
    }

    private static Aim search(final SpellAbility sa, final List<SpellAbility> slots, final boolean modal,
                              final Player activator, final Integer x) {
        final Ctx c = new Ctx(sa, activator, x, modal ? MAX_MODE_PRICINGS : MAX_PRICINGS);
        final int baseline = c.price();
        // Unpriceable stays with the plain probe. Free has nothing to GAIN from a reducer, but a target-reading raise
        // still taxes a free ability once it has its mandatory target (Equip {0} under an opponent's Hinata).
        if (baseline < 0 || (baseline == 0 && !targetRaiseReachable(sa.getHostCard()))) {
            return Aim.NONE;
        }
        c.current = baseline;
        return modal ? searchModes(c, baseline) : searchChain(c, slots, baseline);
    }

    /** Fills every empty slot of the already-chosen chain. */
    private static Aim searchChain(final Ctx c, final List<SpellAbility> slots, final int baseline) {
        final List<List<GameObject>> picksPer = new ArrayList<>();
        boolean mandatory = false;
        boolean feasible = true;
        try {
            for (final SpellAbility slot : slots) {
                final List<GameObject> picks = new ArrayList<>();
                picksPer.add(picks);
                c.current = fill(c, slot, picks, c.current);
                final int min = slot.getMinTargets();
                mandatory |= min > 0;
                feasible &= picks.size() >= min;
            }
        } finally {
            for (int i = 0; i < picksPer.size(); i++) {
                slots.get(i).getTargets().removeAll(picksPer.get(i));
            }
        }
        if (!feasible) {
            return Aim.NONE; // fewer legal targets than the spell needs: nothing here is a real cast
        }
        c.truncated |= c.budget <= 0; // a spent budget means the cheapest aiming is not proven
        final boolean cheaper = c.current < baseline;
        final boolean raised = c.current > baseline && mandatory && !c.truncated;
        if (!cheaper && !raised) {
            return Aim.NONE;
        }
        return new Aim(List.copyOf(slots), freeze(picksPer), List.of(), List.of(), raised);
    }

    /**
     * The modal half (CR 601.2b: modes are chosen before targets and before the total cost). Adds, one round at a
     * time, the legal mode whose engine price - with that mode's own engine-cheapest targets - is lowest, up to
     * the spell's mode count; below the minimum a mode is taken regardless, beyond it only while strictly cheaper
     * (an Escalate surcharge is therefore never taken for nothing). A mode that needs more targets than there are
     * legal candidates (Destroy X target artifacts at an X the board cannot supply) is not a legal choice and is
     * skipped. The unchosen chain is restored after every trial.
     */
    private static Aim searchModes(final Ctx c, final int baseline) {
        final SpellAbility sa = c.sa;
        final List<AbilitySub> options;
        final int num;
        final int min;
        try {
            options = CharmEffect.makePossibleOptions(sa);
            final int n = AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParamOrDefault("CharmNum", "1"), sa);
            min = sa.hasParam("MinCharmNum")
                    ? AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("MinCharmNum"), sa) : n;
            num = Math.min(n, options.size());
        } catch (final RuntimeException e) {
            return Aim.NONE;
        }
        if (min > options.size()) {
            return Aim.NONE;
        }
        final List<AbilitySub> chosen = new ArrayList<>();
        final List<List<List<GameObject>>> chosenPicks = new ArrayList<>();
        while (chosen.size() < num && c.budget > 0) {
            AbilitySub bestMode = null;
            List<List<GameObject>> bestPicks = null;
            int bestPrice = Integer.MAX_VALUE;
            int bestAt = 0;
            for (final AbilitySub opt : options) {
                if (chosen.contains(opt) || c.budget <= 0) {
                    continue;
                }
                int at = 0;
                while (at < chosen.size() && options.indexOf(chosen.get(at)) < options.indexOf(opt)) {
                    at++;
                }
                final List<List<GameObject>> picks = new ArrayList<>();
                final int p = priceWithMode(c, chosen, chosenPicks, opt, at, picks);
                if (p >= 0 && p < bestPrice) {
                    bestPrice = p;
                    bestMode = opt;
                    bestPicks = picks;
                    bestAt = at;
                }
            }
            if (bestMode == null || (chosen.size() >= min && bestPrice >= c.current)) {
                break;
            }
            chosen.add(bestAt, bestMode);
            chosenPicks.add(bestAt, bestPicks);
            c.current = bestPrice;
        }
        if (chosen.size() < min) {
            return Aim.NONE;
        }
        c.truncated |= c.budget <= 0;
        final boolean cheaper = c.current < baseline;
        final boolean raised = c.current > baseline && min > 0 && !c.truncated;
        if (!cheaper && !raised) {
            return Aim.NONE;
        }
        return new Aim(List.of(), List.of(), List.copyOf(chosen), freezeModes(chosenPicks), raised);
    }

    /** The engine price of the chain {@code chosen} + {@code opt} (at index {@code at}) with each mode aimed, every
     *  targeting ability of a mode (the mode and what it chains) at its own cheapest targets, {@code optPicks}
     *  getting one pick list per such slot; -1 when {@code opt} is not a legal choice at this X or the engine cannot
     *  price it. Leaves the chain empty. */
    private static int priceWithMode(final Ctx c, final List<AbilitySub> chosen,
                                     final List<List<List<GameObject>>> chosenPicks, final AbilitySub opt,
                                     final int at, final List<List<GameObject>> optPicks) {
        final List<AbilitySub> all = new ArrayList<>(chosen);
        all.add(at, opt);
        try {
            final List<AbilitySub> clones = CharmEffect.chainAbilitiesWithClones(c.sa, all);
            for (int i = 0; i < clones.size(); i++) {
                if (i == at) {
                    continue;
                }
                addPicks(clones.get(i), nextClone(clones, i), chosenPicks.get(i < at ? i : i - 1));
            }
            final List<SpellAbility> mine = modeSlots(clones.get(at), nextClone(clones, at));
            if (mine.isEmpty()) {
                return c.price();
            }
            int price = c.price();
            if (price < 0) {
                return -1;
            }
            for (final SpellAbility slot : mine) {
                final List<GameObject> picks = new ArrayList<>();
                optPicks.add(picks);
                price = fill(c, slot, picks, price);
                if (picks.size() < slot.getMinTargets()) {
                    return -1;
                }
            }
            return price;
        } finally {
            c.sa.setSubAbility(null);
        }
    }

    /**
     * Greedy engine-priced fill of one empty slot. Per pick the legal candidate whose aiming the engine prices
     * lowest is added: up to the slot's minimum regardless (a joint discount only appears once every required
     * target exists), beyond it only while it is strictly cheaper (a count-scaled discount such as Hinata's).
     * After a pick that lowered the price the next untried legal candidate is tried first, and kept when it lowers
     * it again, so a count-scaled discount costs one pricing per target instead of a scan, and an X-sized fill
     * stays inside the budget. Picks stay ADDED to the slot and in {@code picks}; the caller removes them.
     *
     * @return the engine price with the picks in place
     */
    private static int fill(final Ctx c, final SpellAbility slot, final List<GameObject> picks, final int start) {
        if (slot != c.sa && slot.getActivatingPlayer() == null) {
            slot.setActivatingPlayer(c.activator);
        }
        final int cap = Math.min(slot.getMaxTargets(), MAX_FILL);
        final int min = slot.getMinTargets();
        final List<GameObject> pool = legalTargetCandidates(slot, c.activator, MAX_FILL);
        int current = start;
        int lastGain = 0;
        while (picks.size() < cap && c.budget > 0) {
            GameObject best = null;
            int bestPrice = Integer.MAX_VALUE;
            GameObject shortcut = null;
            if (lastGain > 0) {
                for (final GameObject candidate : pool) {
                    if (picks.contains(candidate) || !legalNow(slot, candidate)) {
                        continue;
                    }
                    shortcut = candidate;
                    slot.getTargets().add(candidate);
                    try {
                        final int p = c.price();
                        if (p >= 0 && p < current) {
                            best = candidate;
                            bestPrice = p;
                        }
                    } finally {
                        slot.getTargets().remove(candidate);
                    }
                    break;
                }
            }
            if (best == null) {
                int scanned = 0;
                int first = -2;
                boolean differ = false;
                for (final GameObject candidate : pool) {
                    if (c.budget <= 0 || scanned >= MAX_CANDIDATES) {
                        break;
                    }
                    if (picks.contains(candidate) || !legalNow(slot, candidate)
                            || (candidate == shortcut && picks.size() >= min)) {
                        continue; // already priced by the shortcut and not cheaper: no need to pay for it twice
                    }
                    scanned++;
                    slot.getTargets().add(candidate);
                    try {
                        final int p = c.price();
                        if (p >= 0) {
                            if (first == -2) {
                                first = p;
                            } else if (p != first) {
                                differ = true;
                            }
                            if (p < bestPrice) {
                                bestPrice = p;
                                best = candidate;
                            }
                        }
                    } finally {
                        slot.getTargets().remove(candidate);
                    }
                }
                if (differ && pool.size() > MAX_CANDIDATES) {
                    c.truncated = true;
                }
            }
            if (best == null || (picks.size() >= min && bestPrice >= current)) {
                break;
            }
            slot.getTargets().add(best);
            picks.add(best);
            lastGain = current - bestPrice;
            current = bestPrice;
        }
        return current;
    }

    /** {@code candidate} is a legal next pick for {@code slot} given what it already targets. */
    private static boolean legalNow(final SpellAbility slot, final GameObject candidate) {
        try {
            return candidate instanceof SpellAbility stackSa
                    ? slot.canTargetSpellAbility(stackSa) : slot.canTarget(candidate);
        } catch (final Throwable t) {
            rethrowIfKill(t);
            return false;
        }
    }

    /**
     * The engine's own price for {@code sa} as currently aimed: the converted cost of
     * {@code ComputerUtilMana.calculateManaCost(test=true)}, which runs both {@code CostAdjustment}
     * passes (raises, then reductions/SetCost, commander tax, Delve/Convoke/Improvise) exactly as
     * {@code canPayManaCost} does before it looks at a single mana source. {@code x} is the candidate X
     * ({@code extraMana}), 0 for a spell with no X. -1 when the engine cannot price it (any throw), which the
     * callers treat as "no better than unaimed".
     */
    private static int price(final SpellAbility sa, final Player activator, final int x) {
        PRICINGS.increment();
        try {
            final ManaCostBeingPaid cost =
                    ComputerUtilMana.calculateManaCost(sa.getPayCosts(), sa, activator, true, x, false);
            return cost == null ? -1 : cost.getConvertedManaCost();
        } catch (final Throwable t) {
            rethrowIfKill(t);
            return -1;
        }
    }

    // ---- structural guards ------------------------------------------------------------------------------------

    /**
     * Can ANY aiming change the engine's price downward? Read off {@code CostAdjustment.adjust}'s own
     * structure, not off any card: the only target-reading reductions it applies are a
     * {@code ReduceCost}/{@code SetCost} static on a card it scans (Battlefield, Stack, Command, plus
     * the host itself) and the chain's own {@code ReduceCost$} param. With neither present no aiming
     * can lower the price, so the search is provably useless and skipped. The board half is memoized
     * per sweep.
     */
    public static boolean costReducerReachable(final SpellAbility sa, final Card host) {
        for (SpellAbility cur = sa; cur != null; cur = cur.getSubAbility()) {
            if (cur.hasParam("ReduceCost")) {
                return true;
            }
        }
        return boardHas(host, CostAimSearch::hasCostReducerStatic, true);
    }

    /** Can a RAISE depend on the aiming? A {@code RaiseCost} static that reads targets (Hinata's opponent half,
     *  "spells that target this cost {2} more"). Structural, like {@link #costReducerReachable}. */
    public static boolean targetRaiseReachable(final Card host) {
        return boardHas(host, CostAimSearch::hasTargetRaiseStatic, false);
    }

    private static boolean boardHas(final Card host, final Predicate<Card> test, final boolean reducers) {
        if (test.test(host)) {
            return true;
        }
        final Game game = host.getGame();
        final SweepCache cache = SWEEP.get();
        if (cache != null) {
            final Boolean known = (reducers ? cache.boardReducers : cache.boardRaisers).get(game);
            if (known != null) {
                return known;
            }
        }
        boolean any = false;
        for (final Card src : game.getCardsIn(List.of(ZoneType.Battlefield, ZoneType.Command, ZoneType.Stack))) {
            if (test.test(src)) {
                any = true;
                break;
            }
        }
        if (cache != null) {
            (reducers ? cache.boardReducers : cache.boardRaisers).put(game, any);
        }
        return any;
    }

    private static boolean hasCostReducerStatic(final Card src) {
        for (final StaticAbility st : src.getStaticAbilities()) {
            if (!st.isSuppressed()
                    && (st.checkMode(StaticAbilityMode.ReduceCost) || st.checkMode(StaticAbilityMode.SetCost))) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasTargetRaiseStatic(final Card src) {
        for (final StaticAbility st : src.getStaticAbilities()) {
            if (!st.isSuppressed() && st.checkMode(StaticAbilityMode.RaiseCost) && readsTargets(st, src)) {
                return true;
            }
        }
        return false;
    }

    /** A RaiseCost static whose gate or amount names a target ({@code ValidTarget$}, an {@code Amount$} SVar that
     *  counts {@code TargetedObjects}). Descriptions are prose and never count. A false negative only leaves the
     *  raise priced the old, optimistic way; a false positive only costs one search. */
    private static boolean readsTargets(final StaticAbility st, final Card src) {
        for (final Map.Entry<String, String> e : st.getMapParams().entrySet()) {
            if (!"Description".equals(e.getKey()) && e.getValue() != null && e.getValue().contains("Target")) {
                return true;
            }
        }
        final String amount = st.getParam("Amount");
        final String svar = amount == null ? null : src.getSVar(amount);
        return svar != null && svar.contains("Target");
    }

    /**
     * Every candidate {@code activator} could legally choose for {@code sa}, using the engine's own
     * legality predicate so an invented target is always one the player could really pick, capped at
     * {@code limit} so a probe on a crowded board never enumerates without bound.
     *
     * <p><b>Stack-zoned targeting is a DIFFERENT candidate shape, not just an extra zone</b>
     * (br-20260925-mystical-dispute-reduced-cost - Mystical Dispute / Brush Off / Out of Air).
     * {@code CounterEffect.buildSpellAbility} hard-sets a Counter ability's target zone to
     * {@code [Stack]}, and the REAL interactive path for that shape
     * ({@code TargetSelection.chooseCardFromStack}) adds the stack item's own {@code SpellAbility}
     * as the target object, validated via {@link SpellAbility#canTargetSpellAbility}, never a
     * {@code Card} validated via the generic {@link SpellAbility#canTarget}. Mirrors the special case
     * {@code TargetRestrictions.getNumCandidates} carries for the same reason.</p>
     */
    private static List<GameObject> legalTargetCandidates(final SpellAbility sa, final Player activator,
                                                          final int limit) {
        final TargetRestrictions tgt = sa.getTargetRestrictions();
        if (tgt == null) {
            return List.of();
        }
        final List<GameObject> pool = new ArrayList<>();
        if (tgt.canTgtPlayer()) {
            pool.addAll(activator.getGame().getPlayers());
        }
        pool.addAll(activator.getGame().getCardsIn(ZoneType.Battlefield));
        final List<GameObject> legal = new ArrayList<>();
        for (final GameObject ge : pool) {
            if (legal.size() >= limit) {
                return legal;
            }
            try {
                if (sa.canTarget(ge)) {
                    legal.add(ge);
                }
            } catch (final Throwable ignored) {
                rethrowIfKill(ignored);
                // A malformed candidate is simply not a candidate; never let a probe kill a window.
            }
        }
        if (tgt.getZone().contains(ZoneType.Stack)) {
            for (final SpellAbilityStackInstance si : activator.getGame().getStack()) {
                if (legal.size() >= limit) {
                    break;
                }
                final SpellAbility stackSa = si.getSpellAbility();
                if (stackSa == null) {
                    continue;
                }
                try {
                    if (sa.canTargetSpellAbility(stackSa)) {
                        legal.add(stackSa);
                    }
                } catch (final Throwable ignored) {
                    rethrowIfKill(ignored);
                }
            }
        }
        return legal;
    }
}
