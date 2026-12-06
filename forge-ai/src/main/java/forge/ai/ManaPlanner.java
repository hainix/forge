package forge.ai;

import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.ability.ApiType;
import forge.game.EngineLimits;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardLists;
import forge.game.card.CardPredicates;
import forge.game.cost.Cost;
import forge.game.cost.CostPart;
import forge.game.cost.CostAdjustment;
import forge.game.cost.CostExile;
import forge.game.cost.CostRemoveAnyCounter;
import forge.game.keyword.Keyword;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPayLife;
import forge.game.cost.CostPayment;
import forge.game.cost.CostSacrifice;
import forge.game.cost.CostTap;
import forge.game.cost.CostTapType;
import forge.game.cost.CostUntap;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.mana.ManaRefundService;
import forge.game.player.Player;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.SpellAbility;
import forge.game.zone.ZoneType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;
import java.util.function.Supplier;

/**
 * Moxgate (Forge Truth lane E1): the COMPLETE mana-payment predicate and the plan behind it.
 *
 * <p>Stock {@link ComputerUtilMana} answers "can this player pay this cost?" with a greedy, per-shard
 * solver over the mana abilities {@code getAIPlayableMana} keeps. It drops every mana ability whose own
 * activation costs mana (Signets, hybrid and generic filter lands, Cabal Coffers, costed dorks), and it
 * pays a Phyrexian pip with the last land it sees, so it cannot see that paying the pip with life frees the
 * land the hard pips need (Ajani, Sleeper Agent on three lands). Everything forge-host used to bolt on
 * top of that, as an OR of modelled disjuncts, is a patch for those two holes.</p>
 *
 * <p>Inside {@link #complete} the solver is wrapped by this class: the stock solver is the plain probe
 * ({@link ComputerUtilMana#payManaCostPlain}), and the planner searches what it cannot see.</p>
 * <ol>
 *   <li><b>Life pips.</b> Pre-pay {@code k} Phyrexian pips (and {@code j} pips of a colour the player has
 *       {@code PayLifeInsteadOf:} for) with life, cheapest total first, then probe the rest.</li>
 *   <li><b>Costed mana abilities.</b> A backward search over ordered activations. The requirement is the
 *       spell's remaining cost; choosing a costed source A (a) lets each unit of A's output pay a pip of the
 *       requirement or a pip still owed by a source chosen earlier in the search (those are activated LATER),
 *       then (b) adds A's own activation cost as a new owed amount. A source can never pay for its own
 *       activation, and the order is acyclic by construction. The residual (spell plus everything owed) is
 *       probed against the plain sources with every chosen host hidden.</li>
 * </ol>
 *
 * <p>{@link #plan} exposes the result and {@link ComputerUtilMana}'s payManaCost executes it, so the
 * predicate and the payment cannot disagree: the real payment replays the steps the probe certified.</p>
 *
 * <p><b>Scope.</b> Off outside {@link #complete}, so the AI's own decisions are unchanged unless a caller
 * opts in (forge-host's affordability gate does, for the human seat).</p>
 *
 * <p><b>Repeatable tapXType sources</b> (Urza's "Tap an untapped artifact you control: Add {U}", Heritage Druid) have
 * no mana in their cost, so they are plain sources, not candidates: the plain solver counts one activation per
 * eligible permanent ({@code ComputerUtilMana.moxRepeatableTapTypeSource}, br-20261025-3p8mni), each activation
 * marking the permanents it taps as used.</p>
 *
 * <p><b>Not modelled</b> (a candidate with any of these is skipped, never mis-priced): costed mana abilities
 * whose activation needs other permanents (tapXType, discard, sacrifice-other), sub-abilities, special/reflected
 * mana, instant-speed-only abilities. Helper payments (Improvise, Convoke, waterbend), optional costs and
 * announced-X sacrifice reductions belong to {@code CostAdjustment}, not to this solver.</p>
 */
public final class ManaPlanner {

    private ManaPlanner() { }

    /** True while a PRICING query (a test-mode canPay on a spell, before any helper was chosen) runs. */
    static boolean isPricing() {
        return active() && CostAdjustment.PLANNER_PRICES_HELPERS.get();
    }

    /** Marks {@code body} as a pricing query: CostAdjustment leaves Improvise/Convoke/waterbend to the planner. */
    public static <T> T pricing(final Supplier<T> body) {
        final boolean was = CostAdjustment.PLANNER_PRICES_HELPERS.get();
        CostAdjustment.PLANNER_PRICES_HELPERS.set(Boolean.TRUE);
        try {
            return body.get();
        } finally {
            CostAdjustment.PLANNER_PRICES_HELPERS.set(was);
        }
    }

    /** Costed sources chained in one plan. */
    private static final int MAX_DEPTH = 6;
    /** Plain-solver probes one plan may spend; exhausting it answers "not payable" (an under-offer). */
    private static final int PROBE_BUDGET = 400;
    /**
     * Search nodes ({@code assign} calls) one plan may expand; exhausting it ends the search like the probe budget.
     * Probes alone never bounded the search: a costed source making many units (Baldur's Gate beside a wall of Gates,
     * a Nyxbloom-multiplied source) is enumerated unit by unit, and almost every leaf is a memo hit that spends no
     * probe, so a 684-unit source ran for hours on a disposed worker (2026-11-24, shard r1).
     */
    private static final int NODE_BUDGET = 20_000;

    private static final ThreadLocal<Integer> SCOPE = ThreadLocal.withInitial(() -> 0);
    private static final ThreadLocal<Boolean> INSIDE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** moxgate 0016 part 18: {@link ComputerUtilMana#withLifeFloor}, reached through the planner like {@link #complete}. */
    public static <T> T withLifeFloor(final int floor, final Supplier<T> body) {
        return ComputerUtilMana.withLifeFloor(floor, body);
    }

    /** Runs {@code body} with the complete predicate switched on for this thread. Re-entrant. */
    public static <T> T complete(final Supplier<T> body) {
        SCOPE.set(SCOPE.get() + 1);
        try {
            return body.get();
        } finally {
            SCOPE.set(SCOPE.get() - 1);
        }
    }

    public static boolean active() {
        return SCOPE.get() > 0;
    }

    /** True when {@link ComputerUtilMana} should hand a payment to {@link #run}. */
    static boolean takesOver() {
        return SCOPE.get() > 0 && !INSIDE.get();
    }

    // ---- plan model -------------------------------------------------------------------------------------------

    /** One activation of a costed mana ability. */
    public static final class Step {
        public final SpellAbility ability;
        final int index;                                     // position in the backward search (time order is the reverse)
        final List<String> tokens = new ArrayList<>();       // colour of each output unit
        final List<Integer> targets = new ArrayList<>();     // -1 = the spell, -2 = unused, j = the activation cost of step j
        int group = 1;                                       // output units per activation unit (a multiplying replacement)
        final ManaCostBeingPaid priced;                      // its activation mana cost, as the engine prices it

        Step(final SpellAbility ability, final int index, final ManaCostBeingPaid priced) {
            this.ability = ability;
            this.index = index;
            this.priced = priced;
        }

        @Override
        public String toString() {
            return ability.getHostCard() + " -> " + tokens;
        }
    }

    /** The chosen payment: life pips, then the activations in TIME order, then the plain solver. */
    public static final class Plan {
        /** Life paid for Phyrexian pips / for PayLifeInsteadOf colour pips. */
        public final int phyrexianLife;
        public final int colourLife;
        /** Pricing only: permanents tapped for Improvise / Convoke / waterbend instead of for mana. */
        public final List<Card> helpers = new ArrayList<>();
        /** Pricing only: the X an announced-X sacrifice reduction was priced at (null when none). */
        public Integer announcedX;
        /** Activations in the order they must be performed (empty for a plain or life-only payment). */
        public final List<Step> steps;
        /** Painful mana abilities (damage / life to the payer) the plan steers the stock solver away from because an
         *  equally good payment without them exists; empty when none. */
        Set<SpellAbility> avoid = Collections.emptySet();
        private final List<SpellAbility> plainResult;
        /** What the plain sources must still pay once every output has been spent: the spell's remainder, and
         *  per step (indexed by {@code Step.index}) what its own activation still owes. */
        final ManaCostBeingPaid spellFinal;
        final List<ManaCostBeingPaid> owedFinal;

        Plan(final int phyrexianLife, final int colourLife, final List<Step> steps, final List<SpellAbility> plainResult,
             final ManaCostBeingPaid spellFinal, final List<ManaCostBeingPaid> owedFinal) {
            this.phyrexianLife = phyrexianLife;
            this.colourLife = colourLife;
            this.steps = steps;
            this.plainResult = plainResult;
            this.spellFinal = spellFinal;
            this.owedFinal = owedFinal;
        }

        public boolean isPlain() {
            return phyrexianLife == 0 && colourLife == 0 && steps.isEmpty() && helpers.isEmpty() && announcedX == null;
        }

        /** Every mana ability the payment activates: the steps in time order, then what the stock solver taps for
         *  the rest. Filled in by {@link #plan}; for a plan from the internal path it is what is known without a
         *  second solve (the steps, or the stock answer of a plain plan). */
        private List<SpellAbility> sourceAbilities;

        private List<SpellAbility> abilities() {
            if (sourceAbilities != null) {
                return sourceAbilities;
            }
            final List<SpellAbility> out = new ArrayList<>();
            for (final Step s : steps) {
                out.add(s.ability);
            }
            if (plainResult != null) {
                out.addAll(plainResult);
            }
            return out;
        }

        /**
         * The permanents this payment taps, each once: the costed sources of the plan in activation order, then the
         * permanents the stock solver taps for what is left. What the pay bar highlights as "will be tapped", read
         * off the same plan the payment replays instead of from a separate solve that cannot see a Signet.
         */
        public CardCollection allSources() {
            final CardCollection out = new CardCollection();
            for (final SpellAbility ma : abilities()) {
                final Card host = ma.getHostCard();
                if (host != null && !out.contains(host)) {
                    out.add(host);
                }
            }
            return out;
        }

        /**
         * True when paying this way would do something the player ought to be asked about first: a source taps for
         * mana at a price beyond {T} / mana / untap (a Treasure or Lotus Petal sacrifice, Ashnod's Altar, a life
         * payment, a counter, a discard, a tap-another-permanent cost). Decided per ability the plan really
         * activates, not per card, so a card that also has a plain {T} ability does not count unless the plan
         * uses the costly one. Life paid for Phyrexian / PayLifeInsteadOf pips is a separate fact
         * ({@link #phyrexianLife}, {@link #colourLife}).
         */
        public boolean needsPlayerChoice() {
            for (final SpellAbility ma : abilities()) {
                final Cost cost = ma.getPayCosts();
                if (cost == null) {
                    continue;
                }
                for (final CostPart part : cost.getCostParts()) {
                    if (!(part instanceof CostPartMana) && !(part instanceof CostTap) && !(part instanceof CostUntap)) {
                        return true;
                    }
                }
            }
            return false;
        }

        @Override
        public String toString() {
            return "Plan{phyLife=" + phyrexianLife + " colourLife=" + colourLife + " steps=" + steps + "}";
        }
    }

    // ---- entry points -----------------------------------------------------------------------------------------

    /**
     * The payment {@link ComputerUtilMana#payManaCost} would make for {@code cost}, or null when there is
     * none. Side-effect free (the probe flags hosts tapped for a moment and restores them).
     */
    public static Plan plan(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai,
                            final boolean checkPlayable, final boolean effect) {
        final boolean was = INSIDE.get();
        INSIDE.set(Boolean.TRUE);
        try {
            final Plan p = preferHarmless(planInner(new ManaCostBeingPaid(cost), sa, ai, checkPlayable, effect),
                    cost, sa, ai, checkPlayable, effect);
            if (p != null) {
                p.sourceAbilities = sourcesOf(p, sa, ai, checkPlayable, effect);
            }
            return p;
        } finally {
            INSIDE.set(was);
        }
    }

    /** The steps, then the stock solver's answer for what is left once every step's output is spent: the same residual
     *  probe the search certified, run once more to read the sources it taps. */
    private static List<SpellAbility> sourcesOf(final Plan p, final SpellAbility sa, final Player ai,
                                                final boolean checkPlayable, final boolean effect) {
        if (p.avoid.isEmpty()) {
            return sourcesOfInner(p, sa, ai, checkPlayable, effect);
        }
        return ComputerUtilMana.avoiding(p.avoid, () -> sourcesOfInner(p, sa, ai, checkPlayable, effect));
    }

    private static List<SpellAbility> sourcesOfInner(final Plan p, final SpellAbility sa, final Player ai,
                                                     final boolean checkPlayable, final boolean effect) {
        final List<SpellAbility> out = new ArrayList<>();
        for (final Step s : p.steps) {
            out.add(s.ability);
        }
        if (p.plainResult != null) {
            out.addAll(p.plainResult);
            return out;
        }
        final ManaCostBeingPaid combined = new ManaCostBeingPaid(p.spellFinal);
        for (final ManaCostBeingPaid owed : p.owedFinal) {
            if (!owed.isPaid()) {
                combined.addManaCost(owed.toManaCost());
            }
        }
        final List<Card> hidden = new ArrayList<>();
        try {
            for (final Step s : p.steps) {
                final Card h = s.ability.getHostCard();
                if (h != null && !h.isTapped()) {
                    h.setTapped(true);
                    hidden.add(h);
                }
            }
            for (final Card h : p.helpers) {
                if (!h.isTapped()) {
                    h.setTapped(true);
                    hidden.add(h);
                }
            }
            final List<SpellAbility> rest = ComputerUtilMana.payManaCostPlain(combined, sa, ai, true, checkPlayable, effect);
            if (rest != null) {
                out.addAll(rest);
            }
        } finally {
            for (final Card c : hidden) {
                c.setTapped(false);
            }
        }
        return out;
    }

    /** Set while {@link #planWithHandCracks} runs: the search may also use mana-cost-free sources. */
    private static final ThreadLocal<Boolean> HAND_CRACKS = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * {@link #plan(ManaCostBeingPaid, SpellAbility, Player, boolean, boolean, Predicate)} for a DISCLOSURE query: "could
     * this be paid if the player cracked the sources nothing cracks for them, and which ones would it take?". Besides
     * the costed sources the search normally knows (a Signet, a filter land, Opal Palace), it may use the mana-cost-free
     * hand-crack sources whose cost is only {T}, a self-sacrifice or life (Blood Pet, Tinder Wall, Lotus Petal, Mana
     * Confluence) wherever {@code mayActivate} allows the ability, so the plan names them. Never executed, and off in
     * every other query: the stock solver's view of what it may tap is unchanged. A source whose root ability makes the
     * mana and whose sub-ability does something else (Chromatic Sphere's draw) counts, since nothing is executed. Still
     * not modelled (the candidate is skipped, never mis-priced): a cost that needs other permanents or cards.
     */
    public static Plan planWithHandCracks(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai,
                                          final boolean checkPlayable, final boolean effect,
                                          final Predicate<SpellAbility> mayActivate) {
        final boolean was = HAND_CRACKS.get();
        HAND_CRACKS.set(Boolean.TRUE);
        try {
            return plan(cost, sa, ai, checkPlayable, effect, mayActivate);
        } finally {
            HAND_CRACKS.set(was);
        }
    }

    /** Policy hook for {@link #plan(ManaCostBeingPaid, SpellAbility, Player, boolean, boolean, Predicate)}. */
    private static final ThreadLocal<Predicate<SpellAbility>> MAY_ACTIVATE = new ThreadLocal<>();

    /**
     * {@link #plan} restricted to costed sources the caller is willing to have activated: {@code mayActivate} is
     * asked about each candidate mana ability and a refused one is never part of the plan. This is how a host keeps
     * its own policy (never sacrifice a card or pay life for mana unasked) without re-deriving the payment.
     */
    public static Plan plan(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai,
                            final boolean checkPlayable, final boolean effect, final Predicate<SpellAbility> mayActivate) {
        final Predicate<SpellAbility> was = MAY_ACTIVATE.get();
        MAY_ACTIVATE.set(mayActivate);
        try {
            return plan(cost, sa, ai, checkPlayable, effect);
        } finally {
            MAY_ACTIVATE.set(was);
        }
    }

    /** The {@link ComputerUtilMana} hook: the List-returning payManaCost, under {@link #complete}. */
    static List<SpellAbility> run(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai,
                                  final boolean test, final boolean checkPlayable, final boolean effect) {
        INSIDE.set(Boolean.TRUE);
        // moxgate 0151: this is the non-manual Auto arm, run inside the spell's own frame. A surplus colour asked while a plan (or the plain
        // sources) pays cannot take back only the last tap, so the whole run is sealed and the prompt keeps its named answer.
        final forge.game.spellability.TakeBack.Frame seal = forge.game.spellability.TakeBack.open(ai, sa);
        seal.commit();
        try {
            if (test) {
                // Stock mutates the cost it is handed in test mode (getConvergeCount reads it afterwards),
                // so a plain-payable cost goes through the stock solver on the caller's own object.
                final ManaCostBeingPaid pristine = new ManaCostBeingPaid(cost);
                final List<SpellAbility> stock = ComputerUtilMana.payManaCostPlain(cost, sa, ai, true, checkPlayable, effect);
                if (stock != null) {
                    return stock;
                }
                return stepsOf(planInner(pristine, sa, ai, checkPlayable, effect));
            }
            final Plan p = preferHarmless(planInner(new ManaCostBeingPaid(cost), sa, ai, checkPlayable, effect),
                    cost, sa, ai, checkPlayable, effect);
            if (canDieByOwnPayment(ai)) {
                // moxgate 0016 part 12: a payment that would take a HUMAN (the Auto button runs this under a temporary AI
                // controller) to 0 or less life while they can lose is not made: pay nothing, the window stays open for a
                // manual tap. With no plan the stock solver pays below, so ITS choice is vetoed the same way.
                final List<SpellAbility> sources = p != null ? sourcesOf(p, sa, ai, checkPlayable, effect)
                        : ComputerUtilMana.payManaCostPlain(new ManaCostBeingPaid(cost), sa, ai, true, checkPlayable, effect);
                if (sources != null && killsHuman(ai, lifeLoss(p, sources))) {
                    return null;
                }
            }
            if (p == null || p.isPlain()) {
                if (p == null || p.avoid.isEmpty()) {
                    return ComputerUtilMana.payManaCostPlain(cost, sa, ai, false, checkPlayable, effect);
                }
                return ComputerUtilMana.avoiding(p.avoid,
                        () -> ComputerUtilMana.payManaCostPlain(cost, sa, ai, false, checkPlayable, effect));
            }
            if (p.avoid.isEmpty()) {
                return execute(p, cost, sa, ai, checkPlayable, effect);
            }
            return ComputerUtilMana.avoiding(p.avoid, () -> execute(p, cost, sa, ai, checkPlayable, effect));
        } finally {
            INSIDE.set(Boolean.FALSE);
            forge.game.spellability.TakeBack.close(seal);
        }
    }

    // ---- pain ---------------------------------------------------------------------------------------------------

    /**
     * What activating {@code ma} costs the payer besides mana: life paid in its cost, and damage or life loss its
     * sub-abilities deal to "You" (a painland: "{T}: Add {W} or {B}. CARDNAME deals 1 damage to you", Mana Confluence,
     * Ancient Tomb). Trigger-based pain (City of Brass) is not read here.
     */
    static int selfHarm(final SpellAbility ma) {
        int harm = lifeHarm(ma);
        final Cost cost = ma.getPayCosts();
        if (cost != null) {
            for (final CostPart part : cost.getCostParts()) {
                if (part instanceof CostSacrifice
                        || (part instanceof CostExile && ((CostExile) part).getFrom().contains(ZoneType.Battlefield))) {
                    // r6 R4: using up a permanent (a Treasure, a Lotus Petal, Ashnod's Altar) always outweighs any amount of
                    // avoidable damage: never trade a permanent for 1 life
                    harm += PERMANENT_LOSS;
                }
            }
        }
        return harm;
    }

    /**
     * moxgate 0016 part 12: the LIFE activating {@code ma} costs its payer (a life payment in the cost, damage or life loss its
     * sub-abilities deal to "You"), nothing else. For a HUMAN controller only, also the damage a tap trigger of the host deals
     * (City of Brass): an AI seat's own accounting is unchanged.
     */
    static int lifeHarm(final SpellAbility ma) {
        int harm = 0;
        final Cost cost = ma.getPayCosts();
        if (cost != null) {
            for (final CostPart part : cost.getCostParts()) {
                if (part instanceof CostPayLife) {
                    harm += Math.max(1, ((CostPayLife) part).getAbilityAmount(ma));
                }
            }
        }
        for (SpellAbility sub = ma.getSubAbility(); sub != null; sub = sub.getSubAbility()) {
            final ApiType api = sub.getApi();
            if ((api == ApiType.DealDamage || api == ApiType.LoseLife) && "You".equals(sub.getParamOrDefault("Defined", ""))) {
                final String amount = sub.getParamOrDefault(api == ApiType.DealDamage ? "NumDmg" : "LifeAmount", "1");
                harm += Math.max(1, forge.game.ability.AbilityUtils.calculateAmount(ma.getHostCard(), amount, sub));
            }
        }
        final Card host = ma.getHostCard();
        if (cost != null && cost.hasTapCost() && host != null && host.getController() != null
                && ComputerUtilMana.isHumanPayer(host.getController())) {
            harm += tapTriggerDamage(host);
        }
        return harm;
    }

    /**
     * The damage tapping {@code host} for mana deals its controller through a Taps / TapsForMana trigger that applies to
     * it: the host's own ("Whenever CARDNAME becomes tapped, it deals 1 damage to you") or another permanent's (Manabarbs:
     * "Whenever a player taps a land for mana, CARDNAME deals 1 damage to that player"). A trigger counts only when its
     * ValidCard names the host and its zone holds (an intervening condition is not read: counting too much only makes Auto more careful), and it damages "You" (its own controller, when that is the
     * payer) or the tapper (TriggeredActivator / TriggeredCardController). Prevention and replacement are not modelled:
     * counting too much only makes Auto more careful. Known gap: a trigger that damages a player chosen some other way.
     */
    private static int tapTriggerDamage(final Card host) {
        int harm = 0;
        final Player payer = host.getController();
        final Game game = host.getGame();
        if (game == null) {
            return 0;
        }
        for (final Card owner : game.getCardsIn(ZoneType.Battlefield)) {
            for (final forge.game.trigger.Trigger t : owner.getTriggers()) {
                if (t.getMode() != forge.game.trigger.TriggerType.Taps && t.getMode() != forge.game.trigger.TriggerType.TapsForMana) {
                    continue;
                }
                if (!t.zonesCheck(owner.getZone()) || !t.matchesValidParam("ValidCard", host)) {
                    continue;
                }
                final SpellAbility trig = t.getOverridingAbility();
                if (trig == null || trig.getApi() != ApiType.DealDamage || !trig.hasParam("NumDmg")) {
                    continue;
                }
                final String defined = trig.getParamOrDefault("Defined", "");
                final boolean hitsPayer = "You".equals(defined) ? owner.getController() == payer
                        : "TriggeredActivator".equals(defined) || "TriggeredCardController".equals(defined);
                if (hitsPayer) {
                    harm += Math.max(1, forge.game.ability.AbilityUtils.calculateAmount(owner, trig.getParam("NumDmg"), trig));
                }
            }
        }
        return harm;
    }

    /** Weight of a payment that ends a human's game: above any permanent a plan could save. */
    static final int LETHAL = 1_000_000;

    /** The life a payment costs: the plan's own Phyrexian / life-instead pips (none without a plan) plus every source's {@link #lifeHarm}. */
    private static int lifeLoss(final Plan p, final List<SpellAbility> sources) {
        int loss = p == null ? 0 : p.phyrexianLife + p.colourLife;
        if (sources != null) {
            for (final SpellAbility ma : sources) {
                loss += lifeHarm(ma);
            }
        }
        return loss;
    }

    /** A human who can lose the game from a life total of 0 or less (not under a Platinum Angel, CR 104.3b) and can lose life. */
    private static boolean canDieByOwnPayment(final Player ai) {
        return ai != null && ComputerUtilMana.isHumanPayer(ai) && ai.canLoseLife() && !ai.cantLoseForZeroOrLessLife();
    }

    /**
     * moxgate 0016 part 12: would the AUTO payment {@code p} end a human's game (the payer can lose, and the payment costs at least
     * their whole life total, CR 704.5a)? Consulted only by the Auto paths (the Auto run, an Auto preview); {@link #plan} itself
     * stays pure, so a manual click's "can the rest still be paid" guard and a mana-output float probe keep reading null as
     * "unpayable" and nothing else.
     */
    public static boolean autoWouldKill(final Plan p, final Player ai) {
        return p != null && killsHuman(ai, lifeLoss(p, p.sourceAbilities));
    }

    /** True when {@code loss} life would put a human who can die at 0 or less (CR 704.5a). */
    private static boolean killsHuman(final Player ai, final int loss) {
        return loss > 0 && canDieByOwnPayment(ai) && loss >= ai.getLife();
    }

    /** Weight of a sacrificed or exiled permanent in {@link #selfHarm}: above any life total a plan could save. */
    static final int PERMANENT_LOSS = 1000;

    /** r6 R5: per seat, the key of the last search that found no harmless alternative (a pay window refreshes with the
     *  same cost and board again and again; each refresh would otherwise redo the subset search). */
    private static final Map<Player, String> NO_HARMLESS_ALTERNATIVE = Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private static String harmSearchKey(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai,
                                        final boolean checkPlayable, final boolean effect) {
        final StringBuilder sb = new StringBuilder(160);
        sb.append(cost).append('|').append(System.identityHashCode(sa)).append(checkPlayable ? 'p' : '-')
                .append(effect ? 'e' : '-').append('|').append(ai.getLife());
        for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            if (!c.getManaAbilities().isEmpty()) {
                sb.append(',').append(c.getId()).append(c.isTapped() ? 't' : 'u');
            }
        }
        for (final Mana m : ai.getManaPool()) {
            sb.append(';').append(m.getColor()).append(m.getSourceCard() == null ? 0 : m.getSourceCard().getId());
        }
        return sb.toString();
    }

    private static boolean anyPainfulSource(final Player ai) {
        for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            for (final SpellAbility ma : c.getManaAbilities()) {
                if (selfHarm(ma) > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    /** moxgate 0079: weight of tapping the permanent the spell or ability being paid for TARGETS: above nothing, so a
     *  plan that leaves it untapped wins whenever it costs the payer no more life (one point = one life). */
    static final int OWN_TARGET_TAP = 1;

    /** The cards {@code sa} (and its sub-abilities) target: what a payment should not tap when another source can pay. */
    private static List<Card> ownTargets(final SpellAbility sa) {
        final List<Card> out = new ArrayList<>();
        for (SpellAbility s = sa; s != null; s = s.getSubAbility()) {
            if (s.usesTargeting() && s.getTargets() != null) {
                out.addAll(s.getTargets().getTargetCards());
            }
        }
        return out;
    }

    /** {@link #OWN_TARGET_TAP} when activating {@code ma} would tap one of {@code sa}'s own targets. */
    private static int ownTargetHarm(final SpellAbility ma, final List<Card> targets) {
        final Card host = ma.getHostCard();
        if (host == null || targets.isEmpty() || ma.getPayCosts() == null || !ma.getPayCosts().hasTapCost()) {
            return 0;
        }
        for (final Card t : targets) {
            if (t.getId() == host.getId()) {
                return OWN_TARGET_TAP;
            }
        }
        return 0;
    }

    private static boolean anyOwnTargetSource(final SpellAbility sa, final Player ai) {
        final List<Card> targets = ownTargets(sa);
        if (targets.isEmpty()) {
            return false;
        }
        for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            for (final SpellAbility ma : c.getManaAbilities()) {
                if (ownTargetHarm(ma, targets) > 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static int harmOf(final Plan p, final List<SpellAbility> sources, final Player ai, final SpellAbility sa) {
        int harm = p.phyrexianLife + p.colourLife;
        final List<Card> targets = ownTargets(sa);
        for (final SpellAbility ma : sources) {
            harm += selfHarm(ma) + ownTargetHarm(ma, targets);
        }
        if (killsHuman(ai, lifeLoss(p, sources))) {
            harm += LETHAL; // a payment that ends a human's game is the worst one, whatever it saves
        }
        return harm;
    }

    /** Whether {@code ma} can make a colour that pays part of {@code cost} and that one of {@code used} makes too: the only
     *  abilities a hide can swap to (Talisman of Conviction's {R} or {W} and Shivan Reef share red, but red pays no part of {W}). */
    private static boolean twinFor(final SpellAbility ma, final List<SpellAbility> used, final ManaCostBeingPaid cost, final Player ai) {
        final AbilityManaPart mine = ma.getManaPart();
        if (mine == null) {
            return false;
        }
        final String[] colours = {"W", "U", "B", "R", "G", "C"};
        final byte[] masks = {MagicColor.WHITE, MagicColor.BLUE, MagicColor.BLACK, MagicColor.RED, MagicColor.GREEN, MagicColor.COLORLESS};
        for (int i = 0; i < colours.length; i++) {
            try {
                if (!mine.canProduce(colours[i], ma) || !cost.isAnyPartPayableWith(masks[i], ai.getManaPool())) {
                    continue;
                }
                for (final SpellAbility u : used) {
                    final AbilityManaPart theirs = u.getManaPart();
                    if (theirs != null && theirs.canProduce(colours[i], u)) {
                        return true;
                    }
                }
            } catch (final RuntimeException ignored) {
                // an unreadable ability is no twin
            }
        }
        return false;
    }

    /**
     * A payment that hurts the payer (a painland's damage, a life-paying source) is worse than an equally good payment
     * that does not. The first plan found may tap a painland the stock solver liked while a filter land and a Swamp pay
     * the same for free (Caves of Koilos + Fetid Heath + Swamp for {1}{W}): look for a plan with those painful
     * ABILITIES hidden from the solver (every subset, the lightest plan wins), keep it when it hurts less, repeat for what the
     * new plan still uses.
     * Phyrexian / K'rrik life is counted in the same score (the search already minimises it first). Not run for a
     * pricing query (a probe never pays) or a board with no painful mana ability.
     */
    private static Plan preferHarmless(final Plan first, final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai,
                                       final boolean checkPlayable, final boolean effect) {
        if (first == null || isPricing() || !(anyPainfulSource(ai) || anyOwnTargetSource(sa, ai))) {
            return first;
        }
        final String searchKey = harmSearchKey(cost, sa, ai, checkPlayable, effect);
        if (searchKey.equals(NO_HARMLESS_ALTERNATIVE.get(ai))) {
            return first;
        }
        Plan best = first;
        List<SpellAbility> bestSources = sourcesOf(best, sa, ai, checkPlayable, effect);
        final List<Card> ownTargets = ownTargets(sa);
        int bestHarm = harmOf(best, bestSources, ai, sa);
        for (int round = 0; round < 3 && bestHarm > 0; round++) {
            // the painful abilities the best plan still uses; some may be unavoidable (the only red source), so every
            // subset to hide is tried and the lightest plan wins: hiding the first one found can strand the payment on
            // a worse ability (Phyrexian Tower's creature sacrifice pays {2} alone, so hiding Horizon of Progress's
            // life payment first "improves" 1001 to 1000 and leaves the sacrifice no way out)
            final List<SpellAbility> bad = new ArrayList<>();
            for (final SpellAbility ma : bestSources) {
                if ((selfHarm(ma) > 0 || ownTargetHarm(ma, ownTargets) > 0) && !best.avoid.contains(ma) && !bad.contains(ma) && bad.size() < 4) {
                    bad.add(ma);
                }
            }
            if (bad.isEmpty()) {
                break;
            }
            // Twin painful abilities the plan does not use are hidden too: hiding only the one it uses swaps to its twin
            // (Battlefield Forge's {W} for Talisman's), which never scores lower, so only hiding both finds the Signet line.
            // A twin makes a colour of this cost that a hidden painful ability makes (an off-colour painland is no alternative), and life-harm
            // twins take the cap before permanent-loss ones (a Lotus Petal), so neither crowd keeps the real twin visible.
            final List<SpellAbility> twins = new ArrayList<>();
            for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
                if (c.isTapped()) {
                    continue;
                }
                for (final SpellAbility ma : c.getManaAbilities()) {
                    if (selfHarm(ma) > 0 && !best.avoid.contains(ma) && !bad.contains(ma) && twinFor(ma, bad, cost, ai)) {
                        twins.add(ma);
                    }
                }
            }
            twins.sort(java.util.Comparator.comparingInt(ManaPlanner::selfHarm));
            for (final SpellAbility ma : twins) {
                if (bad.size() >= 4) {
                    break;
                }
                bad.add(ma);
            }
            Plan roundBest = null;
            List<SpellAbility> roundSources = null;
            int roundHarm = bestHarm;
            for (int mask = 1; mask < (1 << bad.size()); mask++) {
                final Set<SpellAbility> trial = Collections.newSetFromMap(new java.util.IdentityHashMap<>());
                trial.addAll(best.avoid);
                for (int i = 0; i < bad.size(); i++) {
                    if ((mask & (1 << i)) != 0) {
                        trial.add(bad.get(i));
                    }
                }
                final Plan q = ComputerUtilMana.avoiding(trial,
                        () -> planInner(new ManaCostBeingPaid(cost), sa, ai, checkPlayable, effect));
                if (q == null) {
                    continue;
                }
                q.avoid = trial;
                final List<SpellAbility> sources = sourcesOf(q, sa, ai, checkPlayable, effect);
                final int harm = harmOf(q, sources, ai, sa);
                if (harm < roundHarm) {
                    roundBest = q;
                    roundSources = sources;
                    roundHarm = harm;
                    if (roundHarm == 0) {
                        return roundBest;
                    }
                }
            }
            if (roundBest == null) {
                break;
            }
            best = roundBest;
            bestSources = roundSources;
            bestHarm = roundHarm;
        }
        if (best == first) {
            NO_HARMLESS_ALTERNATIVE.put(ai, searchKey);   // r6 R5: the same cost on the same board need not search again
        }
        return best;
    }

    private static List<SpellAbility> stepsOf(final Plan p) {
        if (p == null) {
            return null;
        }
        final List<SpellAbility> out = new ArrayList<>();
        for (final Step s : p.steps) {
            out.add(s.ability);
        }
        return out;
    }

    // ---- shortfall --------------------------------------------------------------------------------------------

    /**
     * What a cost that cannot be paid is still short of (Forge Truth: the host reads it instead of re-deriving
     * which sources can make which colour).
     */
    public static final class Shortfall {
        /** The cost the sources still have to cover once the floating pool has paid what it may. */
        public final ManaCost afterPool;
        /** The pips no payment can cover, one entry per pip, in cost order (hard pips first). */
        public final List<ManaCostShard> unmet;
        /** The generic mana no payment can cover. */
        public final int generic;

        Shortfall(final ManaCost afterPool, final List<ManaCostShard> unmet, final int generic) {
            this.afterPool = afterPool;
            this.unmet = unmet;
            this.generic = generic;
        }

        public boolean payable() {
            return unmet.isEmpty() && generic == 0;
        }

        @Override
        public String toString() {
            return "Shortfall{unmet=" + unmet + " generic=" + generic + " afterPool=" + afterPool + "}";
        }
    }

    /**
     * {@code cost} with every pip the floating mana can already pay taken off: the part the sources still have to
     * cover. Restrictions are the engine's own ({@link Mana#meetsManaRestrictions}, {@code allowsPayingWithShard},
     * the per-pip {@code isNeeded} that applies CantPayGenericCosts), restricted units are spent first as
     * {@code CostPayment.getMana} prefers, and the pool is only READ. Run it inside the cast context the caller
     * predicts (a play still in hand): zone-restricted mana reads as it will at the real cast.
     */
    public static ManaCost afterPool(final ManaCost cost, final SpellAbility sa, final Player ai) {
        if (cost == null || sa == null || ai == null) {
            return cost;
        }
        final ManaPool pool = ai.getManaPool();
        final List<Mana> floating = new ArrayList<>();
        synchronized (pool) { // Iterable over a live multimap
            for (final Mana m : pool) {
                floating.add(m);
            }
        }
        if (floating.isEmpty()) {
            return cost;
        }
        floating.sort((a, b) -> Boolean.compare(b.isRestricted(), a.isRestricted()));
        final ManaCostBeingPaid residual = new ManaCostBeingPaid(cost);
        for (final Mana mana : floating) {
            if (residual.isPaid()) {
                break;
            }
            if (mana.meetsManaRestrictions(sa)
                    && sa.allowsPayingWithShard(mana.getSourceCard(), mana.getColor())
                    && residual.isNeeded(mana, pool)) {
                residual.payMana(mana, pool);
            }
        }
        return residual.toManaCost();
    }

    /**
     * The pips of {@code cost} the player cannot pay: a maximal payable subset is kept, the others are the answer.
     * Every probe is the complete predicate ({@link #complete}), so floating mana, costed sources, life and
     * restrictions all count exactly as they do for the real payment. Pips with a non-mana escape (Phyrexian,
     * {2/W}) are tried last, so a colour the player has no source for is reported before an escape that merely
     * costs life or generic. An empty answer means the cost is payable. Side-effect free.
     */
    public static Shortfall shortfall(final ManaCost cost, final SpellAbility sa, final Player ai, final boolean effect) {
        final ManaCost after = afterPool(cost, sa, ai);
        if (cost == null || sa == null || ai == null) {
            return new Shortfall(after, new ArrayList<ManaCostShard>(), 0);
        }
        return complete(() -> {
            if (ComputerUtilMana.canPayManaCost(new ManaCostBeingPaid(cost), sa, ai, effect)) {
                return new Shortfall(after, new ArrayList<ManaCostShard>(), 0);
            }
            final List<ManaCostShard> pips = new ArrayList<>();
            int generic = 0;
            for (final ManaCostShard s : new ManaCostBeingPaid(cost).getUnpaidShards()) {
                if (s == ManaCostShard.GENERIC) {
                    generic++;
                } else if (s != ManaCostShard.X) {
                    pips.add(s);
                }
            }
            pips.sort((a, b) -> Integer.compare(escapeRank(a), escapeRank(b)));
            final List<ManaCostShard> kept = new ArrayList<>();
            final List<ManaCostShard> unmet = new ArrayList<>();
            for (final ManaCostShard s : pips) {
                kept.add(s);
                if (!ComputerUtilMana.canPayManaCost(costOf(kept, 0), sa, ai, effect)) {
                    kept.remove(kept.size() - 1);
                    unmet.add(s);
                }
            }
            int lo = 0;
            int hi = generic;
            while (lo < hi) { // the largest generic amount that still pays on top of what is kept
                final int mid = (lo + hi + 1) / 2;
                if (ComputerUtilMana.canPayManaCost(costOf(kept, mid), sa, ai, effect)) {
                    lo = mid;
                } else {
                    hi = mid - 1;
                }
            }
            return new Shortfall(after, unmet, generic - lo);
        });
    }

    private static int escapeRank(final ManaCostShard s) {
        if (s.isPhyrexian()) {
            return 2;
        }
        if (s.isOr2Generic()) {
            return 3;
        }
        return s.isMultiColor() ? 1 : 0;
    }

    private static ManaCostBeingPaid costOf(final List<ManaCostShard> pips, final int generic) {
        final ManaCostBeingPaid c = new ManaCostBeingPaid(ManaCost.ZERO);
        for (final ManaCostShard s : pips) {
            c.increaseShard(s, 1);
        }
        c.increaseGenericMana(generic);
        return c;
    }

    // ---- search -----------------------------------------------------------------------------------------------

    private static final class Ctx {
        SpellAbility sa;
        Player ai;
        boolean effect;
        boolean checkPlayable;
        List<Cand> cands;
        final Map<String, Boolean> memo = new HashMap<>();
        /** Permanents tapped for the Improvise / Convoke / waterbend reduction: hidden from every probe. */
        final List<Card> helperHosts = new ArrayList<>();
        int budget = PROBE_BUDGET;
        /** {@link #NODE_BUDGET} left; reaching zero also zeroes {@link #budget} so every caller unwinds. */
        int nodes = NODE_BUDGET;
        /** Life the plan under search already pays for its Phyrexian / life-instead pips (moxgate 0016 part 11). */
        int reservedLife;
        /** moxgate 0079 (engine limits 0141): the mana this search can still owe at most (the helper-adjusted cost), bounding what a source's
         *  units can be used for; see {@link #trimUnits}. */
        int needBound;
    }

    /** A costed mana ability that may be activated as part of a plan. */
    private static final class Cand {
        SpellAbility ma;
        Card host;
        String key;                                   // interchangeable abilities share a key
        final List<List<String>> unitOptions = new ArrayList<>();
        /** Output units per activation unit: a produce-mana replacement repeats each chosen unit, so the units come
         *  in runs of {@code group} that are all the SAME colour (see {@link #replacementMultiplier}). */
        int group = 1;
        ManaCostBeingPaid priced;
    }

    /** A search node: the spell's remaining cost, what each chosen step still owes, the steps chosen. */
    private static final class Node {
        ManaCostBeingPaid spell;
        final List<ManaCostBeingPaid> owed = new ArrayList<>();
        final List<Step> steps = new ArrayList<>();          // Steps are immutable once built, so copies share them
        final Set<Cand> used = new HashSet<>();
        final List<String> pendingTokens = new ArrayList<>();
        final List<Integer> pendingTargets = new ArrayList<>();

        Node copy() {
            final Node n = new Node();
            n.spell = new ManaCostBeingPaid(spell);
            for (final ManaCostBeingPaid o : owed) {
                n.owed.add(new ManaCostBeingPaid(o));
            }
            n.steps.addAll(steps);
            n.used.addAll(used);
            n.pendingTokens.addAll(pendingTokens);
            n.pendingTargets.addAll(pendingTargets);
            return n;
        }

        boolean usesHost(final Card host) {
            for (final Cand c : used) {
                if (c.host == host) {
                    return true;
                }
            }
            return false;
        }

        ManaCostBeingPaid combined() {
            final ManaCostBeingPaid c = new ManaCostBeingPaid(spell);
            for (final ManaCostBeingPaid o : owed) {
                if (!o.isPaid()) {
                    c.addManaCost(o.toManaCost());
                }
            }
            return c;
        }
    }

    private static Plan planInner(final ManaCostBeingPaid pristine, final SpellAbility sa, final Player ai,
                                  final boolean checkPlayable, final boolean effect) {
        final Plan p = planHelpers(pristine, sa, ai, checkPlayable, effect);
        if (p != null || !isPricing()) {
            return p;
        }
        return planAnnouncedX(sa, ai, checkPlayable, effect);
    }

    // ---- helpers (Improvise, Convoke, waterbend) and the announced-X sacrifice reduction -------------------------

    /** One way to tap helpers: the cost left to pay and the permanents tapped for it. */
    private static final class HelperOption {
        final ManaCostBeingPaid cost;
        final List<Card> tapped;

        HelperOption(final ManaCostBeingPaid cost, final List<Card> tapped) {
            this.cost = cost;
            this.tapped = tapped;
        }
    }

    /** Options evaluated for one pricing query, and the cap on the mana-helper subsets enumerated. */
    private static final int MAX_HELPER_OPTIONS = 80;

    private static Plan planHelpers(final ManaCostBeingPaid pristine, final SpellAbility sa, final Player ai,
                                    final boolean checkPlayable, final boolean effect) {
        // 1. The stock answer, exactly as before. It mutates its argument, so it gets a copy.
        final List<SpellAbility> plain = ComputerUtilMana.payManaCostPlain(new ManaCostBeingPaid(pristine), sa, ai, true, checkPlayable, effect);
        if (plain != null) {
            return new Plan(0, 0, new ArrayList<>(), plain, pristine, new ArrayList<>());
        }
        if (sa.getHostCard() != null && sa.getHostCard().hasConverge()) {
            return null; // sunburst counting is the stock solver's own business
        }
        final List<HelperOption> options = isPricing()
                ? helperOptions(sa, ai, pristine)
                : Collections.singletonList(new HelperOption(pristine, new ArrayList<Card>()));
        int budget = PROBE_BUDGET;
        for (final HelperOption opt : options) {
            final Ctx ctx = new Ctx();
            ctx.sa = sa;
            ctx.ai = ai;
            ctx.effect = effect;
            ctx.checkPlayable = checkPlayable;
            ctx.budget = budget;
            ctx.needBound = opt.cost.getConvertedManaCost();
            ctx.helperHosts.addAll(opt.tapped);
            if (opt.tapped.isEmpty()) {
                ctx.memo.put(key(opt.cost, new ArrayList<Cand>()), Boolean.FALSE); // the stock probe above already said no
            }
            final Plan p = planLife(ctx, opt.cost);
            budget = ctx.budget;
            if (p != null) {
                p.helpers.addAll(opt.tapped);
                return p;
            }
            if (budget <= 0) {
                return null;
            }
        }
        return null;
    }

    /** The reduction {@code chosen} buys, applied the way CostAdjustment applies it; null when some chosen
     *  permanent would not be used (a wasted tap is never part of a plan). */
    private static HelperOption applyHelpers(final ManaCostBeingPaid cost, final List<Card> chosen, final boolean improvise,
                                             final boolean convoke, final boolean waterbend, final boolean requireAll) {
        final ManaCostBeingPaid c = new ManaCostBeingPaid(cost);
        final List<Card> used = new ArrayList<>();
        final List<List<Object>> passes = new ArrayList<>();
        if (waterbend) {
            passes.add(Arrays.asList(Boolean.TRUE, Boolean.TRUE));
        } else {
            if (convoke) {
                passes.add(Arrays.asList(Boolean.FALSE, Boolean.TRUE));
            }
            if (improvise) {
                passes.add(Arrays.asList(Boolean.TRUE, Boolean.FALSE));
            }
        }
        for (final List<Object> pass : passes) {
            final boolean artifacts = (Boolean) pass.get(0);
            final boolean creatures = (Boolean) pass.get(1);
            final List<Card> pool = new ArrayList<>();
            for (final Card h : chosen) {
                if (used.contains(h)) {
                    continue;
                }
                final boolean fits = artifacts && creatures ? (h.isArtifact() || h.isCreature())
                        : artifacts ? h.isArtifact() : h.isCreature();
                if (fits) {
                    pool.add(h);
                }
            }
            if (pool.isEmpty()) {
                continue;
            }
            final Map<Card, ManaCostShard> assigned = ComputerUtilMana.getConvokeOrImproviseFromList(c.toManaCost(), new ArrayList<>(pool), artifacts, creatures);
            for (final Map.Entry<Card, ManaCostShard> e : assigned.entrySet()) {
                c.decreaseShard(e.getValue(), 1);
                used.add(e.getKey());
            }
        }
        if (requireAll && used.size() < chosen.size()) {
            return null;
        }
        return new HelperOption(c, used);
    }

    private static int helperWeight(final Card c) {
        int best = 0;
        for (final SpellAbility ma : c.getManaAbilities()) {
            final AbilityManaPart mp = ma.getManaPart();
            int amount = 1;
            try {
                amount = Math.max(1, ma.amountOfManaGenerated(false));
            } catch (final RuntimeException ignored) {
                // an unreadable amount weighs as one
            }
            final boolean flexible = mp != null && (mp.isAnyMana() || mp.isComboMana());
            best = Math.max(best, amount * 10 + (flexible ? 2 : 1));
        }
        return best;
    }

    /**
     * Every way to pay part of {@code pristine} by tapping helpers, cheapest in mana first: first all the helpers
     * that make no mana (always free), then growing sets of helpers that DO make mana (a Springleaf Drum, a
     * Treasure, a mana creature for convoke). A helper tapped for the reduction is hidden from the mana solver,
     * so the split between "tap for mana" and "tap for the reduction" is searched, never assumed.
     */
    private static List<HelperOption> helperOptions(final SpellAbility sa, final Player ai, final ManaCostBeingPaid pristine) {
        final List<HelperOption> out = new ArrayList<>();
        final Card host = sa.getHostCard();
        final boolean spell = sa.isSpell();
        final boolean improvise = spell && host != null && host.hasKeyword(Keyword.IMPROVISE);
        final boolean convoke = (spell && host != null && host.hasKeyword(Keyword.CONVOKE)) || sa.hasParam("TapCreaturesForMana");
        final Integer mw = sa.getMaxWaterbend();
        final boolean waterbend = mw != null && mw > 0;
        out.add(new HelperOption(pristine, new ArrayList<Card>()));
        if (!improvise && !convoke && !waterbend) {
            return out;
        }
        final List<Card> free = new ArrayList<>();
        final List<Card> withMana = new ArrayList<>();
        for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            if ((c == host && !waterbend) || !c.canTap()) { // waterbend may tap the ability's own source (no {T} in its cost)
                continue;
            }
            final boolean eligible = waterbend ? (c.isArtifact() || c.isCreature())
                    : ((convoke && c.isCreature()) || (improvise && c.isArtifact()));
            if (!eligible) {
                continue;
            }
            (c.getManaAbilities().isEmpty() ? free : withMana).add(c);
        }
        final int cap = waterbend ? mw : Integer.MAX_VALUE;
        final List<Card> freeTaken = new ArrayList<>(free.subList(0, Math.min(free.size(), cap)));
        HelperOption base = new HelperOption(pristine, new ArrayList<Card>());
        if (!freeTaken.isEmpty()) {
            // the engine takes only what the cost absorbs: keep what it used
            base = applyHelpers(pristine, freeTaken, improvise, convoke, waterbend, false);
            out.clear();
            out.add(base);
        }
        final int remainingCap = cap == Integer.MAX_VALUE ? Integer.MAX_VALUE : cap - base.tapped.size();
        if (withMana.isEmpty() || remainingCap <= 0 || base.cost.isPaid()) {
            return out;
        }
        // group interchangeable mana helpers, lightest mana first
        final Map<String, List<Card>> groups = new java.util.LinkedHashMap<>();
        withMana.sort((a, b) -> Integer.compare(helperWeight(a), helperWeight(b)));
        for (final Card c : withMana) {
            final StringBuilder k = new StringBuilder(c.getName()).append('|').append(c.getColor().getColor());
            for (final SpellAbility ma : c.getManaAbilities()) {
                k.append('|').append(ma);
            }
            groups.computeIfAbsent(k.toString(), x -> new ArrayList<>()).add(c);
        }
        final List<List<Card>> gl = new ArrayList<>(groups.values());
        final int maxK = Math.min(Math.min(withMana.size(), remainingCap), base.cost.getConvertedManaCost());
        for (int k = 1; k <= maxK && out.size() < MAX_HELPER_OPTIONS; k++) {
            enumerate(gl, 0, k, new ArrayList<Card>(), base, pristine, improvise, convoke, waterbend, out);
        }
        return out;
    }

    private static void enumerate(final List<List<Card>> gl, final int gi, final int left, final List<Card> chosen,
                                  final HelperOption base, final ManaCostBeingPaid pristine, final boolean improvise,
                                  final boolean convoke, final boolean waterbend, final List<HelperOption> out) {
        if (out.size() >= MAX_HELPER_OPTIONS) {
            return;
        }
        if (left == 0) {
            final List<Card> all = new ArrayList<>(base.tapped);
            all.addAll(chosen);
            final HelperOption o = applyHelpers(pristine, all, improvise, convoke, waterbend, true);
            if (o != null) {
                out.add(o);
            }
            return;
        }
        if (gi >= gl.size()) {
            return;
        }
        final List<Card> g = gl.get(gi);
        for (int n = Math.min(left, g.size()); n >= 0; n--) {
            final List<Card> next = new ArrayList<>(chosen);
            next.addAll(g.subList(0, n));
            enumerate(gl, gi + 1, left - n, next, base, pristine, improvise, convoke, waterbend, out);
        }
    }

    /**
     * Rottenmouth Viper and its kin: an ANNOUNCED-X sacrifice (or counter removal, or graveyard exile) cost whose X
     * also cuts the mana cost. At offer time X is unannounced, so the reduction folds to nothing. Search X jointly:
     * borrow X (largest first - the reduction only grows with it), let the engine fold whatever reduction chain the
     * card carries exactly as the real cast will, and plan the rest, helpers included.
     */
    private static Plan planAnnouncedX(final SpellAbility sa, final Player ai, final boolean checkPlayable, final boolean effect) {
        final Cost cost = sa.getPayCosts();
        if (!sa.isSpell() || cost == null || cost.getTotalMana().countX() > 0) {
            return null;
        }
        final Integer announced = sa.getXManaCostPaid();
        if (announced != null && announced > 0) {
            return null; // already announced: the cost handed in is final
        }
        CostPart xPart = null;
        for (final CostPart part : cost.getCostParts()) {
            if ("X".equals(part.getAmount())
                    && (part instanceof CostSacrifice || part instanceof CostRemoveAnyCounter || part instanceof CostExile)) {
                xPart = part;
                break;
            }
        }
        if (xPart == null) {
            return null;
        }
        final Integer ceiling = xPart.getMaxAmountX(sa, ai, effect);
        if (ceiling == null || ceiling <= 0) {
            return null;
        }
        try {
            for (int x = ceiling, tries = 0; x >= 1 && tries < 4; x--, tries++) {
                sa.setXManaCostPaid(x);
                final ManaCostBeingPaid priced = ComputerUtilMana.calculateManaCost(cost, sa, ai, true, 0, effect);
                final Plan p = planHelpers(priced, sa, ai, checkPlayable, effect);
                if (p != null) {
                    p.announcedX = x;
                    return p;
                }
            }
            return null;
        } finally {
            sa.setXManaCostPaid(announced);
        }
    }

    /** The life and costed-source search for one already helper-adjusted cost. */
    private static Plan planLife(final Ctx ctx, final ManaCostBeingPaid pristine) {
        final SpellAbility sa = ctx.sa;
        final Player ai = ctx.ai;

        // 2. Life options, cheapest first. Each is the pristine cost with k Phyrexian / j colour pips already paid.
        final int phyN = countPhyrexian(pristine);
        final List<ManaCostShard> lifeShards = lifeInsteadShards(ai, pristine);
        final int colourN = lifeShards.size();
        // (The AI-only hint AIPhyrexianPayment$ Never is deliberately NOT honoured: this is a rules predicate.)
        for (int total = 0; total <= (NO_LIFE.get() ? 0 : phyN + colourN); total++) {
            for (int k = Math.min(total, phyN); k >= 0; k--) {
                final int j = total - k;
                if (j > colourN) {
                    continue;
                }
                if (total > 0 && !canSpendLife(ai, sa, 2 * total)) {
                    continue;
                }
                final ManaCostBeingPaid base = new ManaCostBeingPaid(pristine);
                for (int i = 0; i < k; i++) {
                    base.payPhyrexian();
                }
                for (int i = 0; i < j; i++) {
                    base.decreaseShard(lifeShards.get(i), 1);
                }
                final Plan p = searchCosted(ctx, base, k * 2, j * 2);
                if (p != null) {
                    return p;
                }
                if (ctx.budget <= 0) {
                    return null;
                }
            }
        }
        return null;
    }

    /** Iterative deepening over costed sources for one already-life-adjusted base cost. */
    private static Plan searchCosted(final Ctx ctx, final ManaCostBeingPaid base, final int phyLife, final int colourLife) {
        final Node root = new Node();
        root.spell = base;
        ctx.reservedLife = phyLife + colourLife;
        if (probe(ctx, root)) {
            return new Plan(phyLife, colourLife, new ArrayList<>(), null, base, new ArrayList<>());
        }
        if (ctx.cands == null) {
            ctx.cands = candidates(ctx);
        }
        if (ctx.cands.isEmpty()) {
            return null;
        }
        for (int depth = 1; depth <= MAX_DEPTH; depth++) {
            final Node hit = expand(ctx, root, depth);
            if (hit != null) {
                // Search order is the REVERSE of time order: a step's activation cost is paid by steps chosen after it.
                final List<Step> time = new ArrayList<>(hit.steps);
                Collections.reverse(time);
                return new Plan(phyLife, colourLife, time, null, hit.spell, hit.owed);
            }
            if (ctx.budget <= 0) {
                return null;
            }
        }
        return null;
    }

    private static boolean probe(final Ctx ctx, final Node node) {
        final ManaCostBeingPaid combined = node.combined();
        final String k = key(combined, node.used) + (ComputerUtilMana.isHumanPayer(ctx.ai) ? "|L" + ctx.reservedLife : "");
        final Boolean known = ctx.memo.get(k);
        if (known != null) {
            return known;
        }
        if (ctx.budget-- <= 0) {
            return false;
        }
        final List<Card> hidden = new ArrayList<>();
        final boolean ok;
        try {
            for (final Cand c : node.used) {
                if (c.host != null && !c.host.isTapped()) {
                    c.host.setTapped(true); // its own free ability must not pay its activation
                    hidden.add(c.host);
                }
            }
            for (final Card h : ctx.helperHosts) {
                if (!h.isTapped()) {
                    h.setTapped(true); // tapped for the reduction: it cannot also make mana
                    hidden.add(h);
                }
            }
            ok = ComputerUtilMana.withReservedLife(ctx.reservedLife,
                    () -> ComputerUtilMana.payManaCostPlain(combined, ctx.sa, ctx.ai, true, ctx.checkPlayable, ctx.effect) != null);
        } finally {
            for (final Card c : hidden) {
                c.setTapped(false);
            }
        }
        ctx.memo.put(k, ok);
        return ok;
    }

    private static String key(final ManaCostBeingPaid cost, final Collection<Cand> used) {
        final List<String> ids = new ArrayList<>();
        for (final Cand c : used) {
            ids.add(String.valueOf(c.host == null ? 0 : c.host.getId()));
        }
        Collections.sort(ids);
        return cost + "|" + ids;
    }

    /** Depth-limited expansion; returns the node holding a successful plan, or null. */
    private static Node expand(final Ctx ctx, final Node node, final int depthLeft) {
        if (depthLeft == 0 || ctx.budget <= 0) {
            return null;
        }
        final Set<String> triedKeys = new HashSet<>();
        for (final Cand c : ctx.cands) {
            // interchangeable copies: only the first unused one of each key is a distinct choice
            if (node.usesHost(c.host) || !triedKeys.add(c.key)) {
                continue; // a permanent taps once: a second ability of an already-used host is not a choice
            }
            final Node hit = assign(ctx, c, 0, 0, 0, node.copy(), depthLeft);
            if (hit != null) {
                return hit;
            }
            if (ctx.budget <= 0) {
                return null;
            }
        }
        return null;
    }

    /**
     * Assigns the output units of {@code c} one at a time (colour option, then target), keeping option/target
     * non-decreasing across interchangeable units, and probes each complete assignment.
     */
    private static Node assign(final Ctx ctx, final Cand c, final int unit, final int prevOpt, final int prevTarget,
                               final Node cur, final int depthLeft) {
        if (Thread.currentThread().isInterrupted()) {
            // moxgate patch 0004 chokepoint: this search touches no CardLists filter, so a disposed worker dies here
            throw new forge.game.InterruptedGameLoopError();
        }
        if (--ctx.nodes < 0) {
            ctx.budget = 0;
            return null;
        }
        if (unit == c.unitOptions.size()) {
            return finish(ctx, c, cur, depthLeft);
        }
        // a unit past the first of its run repeats the colour of the unit before it (a multiplying replacement)
        final boolean repeat = c.group > 1 && unit % c.group != 0;
        final List<String> options = repeat ? Collections.singletonList(cur.pendingTokens.get(cur.pendingTokens.size() - 1))
                : c.unitOptions.get(unit);
        final boolean sameAsPrev = repeat || (c.group == 1 && unit > 0 && c.unitOptions.get(unit - 1).equals(options));
        final ManaPool pool = ctx.ai.getManaPool();
        for (int o = sameAsPrev && !repeat ? prevOpt : 0; o < options.size(); o++) {
            final String tok = options.get(o);
            final byte mask = ManaAtom.fromName(tok);
            // targets that still need this colour: the spell first, then what earlier steps owe
            final List<Integer> targets = new ArrayList<>();
            if (!cur.spell.isPaid() && cur.spell.isAnyPartPayableWith(mask, pool)) {
                targets.add(-1);
            }
            for (int j = 0; j < cur.owed.size(); j++) {
                if (!cur.owed.get(j).isPaid() && cur.owed.get(j).isAnyPartPayableWith(mask, pool)) {
                    targets.add(j);
                }
            }
            if (targets.isEmpty()) {
                targets.add(-2); // a unit nothing needs
            }
            for (final int t : targets) {
                // (a unit nothing needs, -2, sorts LAST: it is only offered once the cost is paid, i.e. after the others)
                if (sameAsPrev && (repeat || o == prevOpt) && targetRank(t) < targetRank(prevTarget)) {
                    continue;
                }
                final Node next = cur.copy();
                if (t == -1) {
                    next.spell.ai_payMana(tok, pool);
                } else if (t >= 0) {
                    next.owed.get(t).ai_payMana(tok, pool);
                }
                next.pendingTokens.add(tok);
                next.pendingTargets.add(t);
                final Node hit = assign(ctx, c, unit + 1, o, t, next, depthLeft);
                if (hit != null) {
                    return hit;
                }
                if (ctx.budget <= 0) {
                    return null;
                }
            }
        }
        return null;
    }

    /** Order of unit targets for the interchangeable-unit symmetry break: the spell, then earlier steps, then unused (-2). */
    private static int targetRank(final int target) {
        return target == -2 ? Integer.MAX_VALUE : target;
    }

    private static Node finish(final Ctx ctx, final Cand c, final Node cur, final int depthLeft) {
        boolean useful = false;
        for (final int t : cur.pendingTargets) {
            if (t != -2) {
                useful = true;
            }
        }
        if (!useful) {
            return null;
        }
        final Step step = new Step(c.ma, cur.steps.size(), c.priced);
        // units are interchangeable: put the ones nothing needs LAST, so a human payer's express list can simply end
        // where the owed units end (the rest is the controller's choice, see activateSteps)
        // (a run of c.group units is one activation unit repeated: runs stay together, the needed ones first)
        step.group = c.group;
        final int units = cur.pendingTargets.size();
        for (int pass = 0; pass < 2; pass++) {
            for (int r = 0; r < units; r += c.group) {
                boolean needed = false;
                for (int u = r; u < r + c.group; u++) {
                    needed |= cur.pendingTargets.get(u) != -2;
                }
                if (needed != (pass == 0)) {
                    continue;
                }
                for (int inner = 0; inner < 2; inner++) {
                    for (int u = r; u < r + c.group; u++) {
                        if ((cur.pendingTargets.get(u) == -2) == (inner == 1)) {
                            step.tokens.add(cur.pendingTokens.get(u));
                            step.targets.add(cur.pendingTargets.get(u));
                        }
                    }
                }
            }
        }
        cur.pendingTokens.clear();
        cur.pendingTargets.clear();
        cur.steps.add(step);
        cur.owed.add(new ManaCostBeingPaid(c.priced)); // owed AFTER its own output was applied: it cannot pay itself
        cur.used.add(c);
        if (probe(ctx, cur)) {
            return cur;
        }
        return depthLeft > 1 ? expand(ctx, cur, depthLeft - 1) : null;
    }

    // ---- candidates -------------------------------------------------------------------------------------------

    private static List<Cand> candidates(final Ctx ctx) {
        final List<Cand> out = new ArrayList<>();
        for (final Card card : ctx.ai.getCardsIn(ZoneType.Battlefield)) {
            if (card == null || card == ctx.sa.getHostCard() || ctx.helperHosts.contains(card)) {
                continue;
            }
            for (final SpellAbility ma : card.getManaAbilities()) {
                final Cand c = candidate(ctx, card, ma);
                if (c != null) {
                    out.add(c);
                }
            }
        }
        // moxgate 0079 (engine limits 0141): a source above PLAN_UNITS_MIN units keeps only the units a plan can use
        int bound = ctx.needBound;
        for (final Cand c : out) {
            bound = EngineLimits.saturatingPlus(bound, c.priced.getConvertedManaCost());
        }
        for (final Cand c : out) {
            trimUnits(c, bound);
        }
        return out;
    }

    /** moxgate 0079 (engine limits 0141): a source this small is searched whole, exactly as before the limits. */
    private static final int PLAN_UNITS_MIN = 64;

    /**
     * moxgate 0079 (engine limits 0141) (mana limits): the search assigns the units of a source ONE AT A TIME (one recursion frame and one node copy
     * per unit), so a source making thousands would recurse thousands deep, and every unit past what the spell and the
     * activations the plan can contain still owe ({@code bound}: the mana cost plus every candidate's own cost, an upper bound
     * on what any plan can need) is a unit nothing consumes. Such a source is searched with, PER DISTINCT UNIT OPTION, at most
     * max({@link #PLAN_UNITS_MIN}, bound) of its units (runs of {@code group} units stay whole), in the order it makes them:
     * a prefix would lose what comes late (a trigger's unit is appended at the end of a prediction: C x200 then G) or sparsely
     * (C C C R keeps a quarter of its red), and any one option can only ever be used {@code bound} times. The rest of what the
     * source makes is the activation's surplus, which the effect itself decides at resolution (ManaEffect's surplus path),
     * exactly as for a plan that leaves units unused. A source whose every option is at most PLAN_UNITS_MIN units is untouched.
     */
    private static void trimUnits(final Cand c, final int bound) {
        final int group = Math.max(1, c.group);
        final int keepRuns = (int) Math.min(Integer.MAX_VALUE, (Math.max(PLAN_UNITS_MIN, bound) + group - 1L) / group);
        if (c.unitOptions.size() % group != 0 || c.unitOptions.size() / group <= keepRuns) {
            return;
        }
        final Map<List<String>, Integer> seen = new HashMap<>();
        final List<List<String>> kept = new ArrayList<>();
        for (int run = 0; run * group < c.unitOptions.size(); run++) {
            if (seen.merge(c.unitOptions.get(run * group), 1, Integer::sum) <= keepRuns) {
                kept.addAll(c.unitOptions.subList(run * group, (run + 1) * group));
            }
        }
        c.unitOptions.clear();
        c.unitOptions.addAll(kept);
    }

    private static Cand candidate(final Ctx ctx, final Card card, final SpellAbility ma) {
        final Cost cost = ma.getPayCosts();
        if (cost == null || ma.getApi() != ApiType.Mana || (ma.getSubAbility() != null && !HAND_CRACKS.get())) {
            return null;
        }
        // A source with no mana in its activation cost is the stock solver's business (a land, a Treasure),
        // unless the caller asked for the hand-crack search (planWithHandCracks): then a bare sacrifice
        // (Blood Pet, Tinder Wall) or a life payment is a candidate too, where the caller's predicate allows it.
        if (!cost.hasManaCost() && !HAND_CRACKS.get()) {
            return null;
        }
        if (ma.getRestrictions() != null && ma.getRestrictions().isInstantSpeed()) {
            return null;
        }
        final Predicate<SpellAbility> allowed = MAY_ACTIVATE.get();
        if (allowed != null && !allowed.test(ma)) {
            return null;
        }
        boolean tapsOrSacsSelf = false;
        for (final CostPart part : cost.getCostParts()) {
            if (part instanceof CostPartMana || part instanceof CostPayLife) {
                continue;
            }
            if (part instanceof CostTap || (part instanceof CostSacrifice && part.payCostFromSource())) {
                tapsOrSacsSelf = true;
                continue;
            }
            return null; // other permanents / cards in the cost: not modelled here
        }
        if (!tapsOrSacsSelf) {
            return null; // a host we cannot hide would be counted twice
        }
        final AbilityManaPart mp = ma.getManaPart();
        if (mp == null || mp.isSpecialMana()) {
            return null;
        }
        ma.setActivatingPlayer(ctx.ai);
        if (!ma.canPlay() || !ma.checkRestrictions(ctx.ai)) {
            return null;
        }
        if (!mp.meetsManaRestrictions(ctx.sa)) {
            return null;
        }
        final int amount = ma.amountOfManaGenerated(false);
        if (amount <= 0) {
            return null;
        }
        final Cand c = new Cand();
        c.ma = ma;
        c.host = card;
        c.key = card.getName() + "|" + ma;
        if (mp.isComboMana()) {
            final List<String> opts = new ArrayList<>();
            for (final String t : mp.getComboColors(ma).trim().split("\\s+")) {
                if (!t.isEmpty()) {
                    opts.add(t);
                }
            }
            if (opts.isEmpty()) {
                return null;
            }
            c.group = Math.min(replacementMultiplier(ctx, ma, opts, amount), Math.max(1, EngineLimits.MANA_PER_ACTIVATION / amount));
            for (int i = 0; i < amount * c.group; i++) {
                c.unitOptions.add(opts);
            }
        } else if (mp.isAnyMana()) {
            final List<String> opts = Arrays.asList("W", "U", "B", "R", "G");
            c.group = Math.min(replacementMultiplier(ctx, ma, opts, amount), Math.max(1, EngineLimits.MANA_PER_ACTIVATION / amount));
            for (int i = 0; i < amount * c.group; i++) {
                c.unitOptions.add(opts);
            }
        } else {
            final String predicted = ComputerUtilMana.predictMana(ma, ctx.ai, ManaCostShard.GENERIC);
            for (final String t : predicted.trim().split("\\s+")) {
                if (t.isEmpty() || "0".equals(t)) {
                    continue;
                }
                if (t.chars().allMatch(Character::isDigit)) {
                    // moxgate 0079 (engine limits 0141): a saturating read, and never more units than one activation can make
                    final List<String> colourless = Collections.singletonList("C");
                    for (int i = Math.min(EngineLimits.parseSaturating(t), EngineLimits.MANA_PER_ACTIVATION - c.unitOptions.size()); i > 0; i--) {
                        c.unitOptions.add(colourless);
                    }
                } else if (ManaAtom.fromName(t) == 0) {
                    return null; // a token the cost model cannot spend
                } else {
                    c.unitOptions.add(Collections.singletonList(t));
                }
            }
            if (c.unitOptions.isEmpty()) {
                return null;
            }
        }
        c.priced = ComputerUtilMana.calculateManaCost(cost, ma, ctx.ai, true, 0, ctx.effect);
        if (c.priced == null) {
            return null;
        }
        return c;
    }

    /**
     * How many times over the engine repeats what one activation of the combo / any-colour ability {@code ma} makes
     * ({@code amount} units): Nyxbloom Ancient's "three times as much" is 3, Mana Reflection 2, a TapsForMana trigger
     * that adds one more mana of the type produced (Zendikar Resurgent) 2. {@code amountOfManaGenerated} reads only the
     * Amount param, so a source sized from it alone is short by exactly this factor. Asked per colour option through
     * the engine's own forecast and the SMALLEST answer kept, so a trigger that fires for one colour only (Caged Sun)
     * never promises units a different colour would not get; a forecast that is not a plain repetition of what was
     * made (Contamination recolours it) reads 1, the old sizing. The copies are the SAME colour as the unit they
     * repeat: the controller chooses once per unit and the replacement multiplies the result.
     */
    private static int replacementMultiplier(final Ctx ctx, final SpellAbility ma, final List<String> options,
                                             final int amount) {
        int best = Integer.MAX_VALUE;
        // moxgate 0079 (engine limits 0141): asked about at most MOX_EXACT_ASK units and read as counts, so the probe allocates the same whatever
        // the source makes (a plain repetition, Mana Reflection / Nyxbloom Ancient, scales with what it repeats)
        final int ask = Math.min(amount, ComputerUtilMana.MOX_EXACT_ASK);
        for (final String t : options) {
            final Map<String, Integer> predicted = ComputerUtilMana.predictedUnitCounts(ma, ctx.ai, String.join(" ", Collections.nCopies(ask, t)));
            final int got = predicted.getOrDefault(t, 0);
            int times = 1;
            if (got > ask && got % ask == 0 && predicted.size() == 1) {
                times = got / ask;
            }
            best = Math.min(best, times);
            if (best == 1) {
                break;
            }
        }
        return best == Integer.MAX_VALUE ? 1 : best;
    }

    // ---- life -------------------------------------------------------------------------------------------------

    private static int countPhyrexian(final ManaCostBeingPaid cost) {
        int n = 0;
        for (final ManaCostShard s : cost.getUnpaidShards()) {
            if (s.isPhyrexian()) {
                n++;
            }
        }
        return n;
    }

    /**
     * One entry per unpaid pip a colour the player may pay 2 life instead of can pay: a mono pip, and a hybrid or
     * {2/X} pip that contains the colour (K'rrik ruling 2019-08-23: choose {B} for {W/B}, {B/R}, {2/B}, then life pays
     * it). Phyrexian pips are the other count. The entry is the mono shard, which {@code decreaseShard} spends on a
     * mono pip first and then on a hybrid one.
     */
    private static List<ManaCostShard> lifeInsteadShards(final Player ai, final ManaCostBeingPaid cost) {
        byte lifeColors = 0;
        for (final byte color : MagicColor.WUBRG) {
            if (ai.hasKeyword("PayLifeInsteadOf:" + MagicColor.toShortString(color))) {
                lifeColors |= color;
            }
        }
        final List<ManaCostShard> out = new ArrayList<>();
        for (final ManaCostShard shard : cost.getDistinctShards()) {
            final int hit = shard.getColorMask() & lifeColors;
            if (hit == 0 || shard.isPhyrexian()) {
                continue;
            }
            final ManaCostShard mono = ManaCostShard.valueOf(hit & -hit);
            for (int i = cost.getUnpaidShards(shard); i > 0; i--) {
                out.add(mono);
            }
        }
        return out;
    }

    private static boolean canSpendLife(final Player ai, final SpellAbility sa, final int life) {
        // moxgate 0016 part 11: a HUMAN may pay life equal to their life total (CR 119.4, canPayLife); only the AI keeps its
        // own "stay above 0 life" appetite.
        return ai.canPayLife(life, false, sa)
                && (ComputerUtilMana.isHumanPayer(ai) ? ai.getLife() - life >= ComputerUtilMana.humanLifeFloor(ai)
                        : ai.getLife() > life || ai.cantLoseForZeroOrLessLife());
    }

    // ---- execution --------------------------------------------------------------------------------------------

    /**
     * Hosts to hide from the stock solver while it pays {@code step}'s activation {@code m}, so that what is left
     * still pays the rest of the plan; null when no choice does. The probe certified the WHOLE plan, but the
     * solver pays {@code m} first and may take the land the spell needed.
     */
    private static List<Card> chooseActivationExclusions(final Plan plan, final ManaCostBeingPaid m,
                                                         final Step step, final List<Step> later, final List<Mana> planned,
                                                         final SpellAbility sa, final Player ai,
                                                         final boolean checkPlayable, final boolean effect) {
        // What the plain sources must pay AFTER this activation: the spell's remainder plus what the later
        // steps' activations still owe (every output is already netted off, exactly as the probe saw it).
        final ManaCostBeingPaid base = new ManaCostBeingPaid(plan.spellFinal);
        for (final Step l : later) {
            final ManaCostBeingPaid owed = plan.owedFinal.get(l.index);
            if (!owed.isPaid()) {
                base.addManaCost(owed.toManaCost());
            }
        }
        return exclusionSearch(base, m, step, later, planned, sa, ai, checkPlayable, effect,
                new ArrayList<>(), new HashSet<>(), 0, new int[] { 60 });
    }

    private static List<Card> exclusionSearch(final ManaCostBeingPaid base, final ManaCostBeingPaid m, final Step step,
                                              final List<Step> later, final List<Mana> planned, final SpellAbility sa,
                                              final Player ai, final boolean checkPlayable, final boolean effect,
                                              final List<Card> exclude, final Set<String> seen, final int depth,
                                              final int[] budget) {
        final List<String> ids = new ArrayList<>();
        for (final Card c : exclude) {
            ids.add(String.valueOf(c.getId()));
        }
        Collections.sort(ids);
        if (!seen.add(ids.toString()) || budget[0]-- <= 0) {
            return null;
        }
        final ManaPool pool = ai.getManaPool();
        final List<Card> flagged = new ArrayList<>();
        final List<SpellAbility> used;
        for (final Mana p : planned) {
            pool.removeManaNoEvent(p);
        }
        try {
            hide(exclude, flagged);
            used = ComputerUtilMana.payManaCostPlain(new ManaCostBeingPaid(m), step.ability, ai, true, checkPlayable, effect);
        } finally {
            unhide(flagged);
            for (final Mana p : planned) {
                pool.addManaNoEvent(p);
            }
        }
        if (used == null) {
            return null;
        }
        // Does everything else still pay once this activation has taken those sources? A used source that makes more
        // mana than the activation needs (Sol Ring, a bounce land: {C}{C} / {B}{R} for a Signet's {1}) leaves the rest
        // floating in the pool, so it is not simply lost to the rest of the payment.
        final List<Card> toHide = new ArrayList<>();   // the excluded hosts are NOT hidden here: they stay available to the rest
        toHide.add(step.ability.getHostCard());
        for (final SpellAbility s : used) {
            toHide.add(s.getHostCard());
        }
        for (final Step l : later) {
            toHide.add(l.ability.getHostCard());
        }
        boolean viable = true;
        for (final Mana p : planned) {
            pool.removeManaNoEvent(p); // already netted off in base
        }
        try {
            hide(toHide, flagged);
            for (final List<String> surplus : surplusAfter(m, used, ai)) {
                final ManaCostBeingPaid rest = new ManaCostBeingPaid(base);
                for (final String tok : surplus) {
                    rest.ai_payMana(tok, pool);
                }
                if (!rest.isPaid() && ComputerUtilMana.payManaCostPlain(rest, sa, ai, true, checkPlayable, effect) == null) {
                    viable = false;
                    break;
                }
            }
        } finally {
            unhide(flagged);
            for (final Mana p : planned) {
                pool.addManaNoEvent(p);
            }
        }
        if (viable) {
            return exclude;
        }
        if (depth >= 3) {
            return null;
        }
        for (final SpellAbility s : used) {
            final Card h = s.getHostCard();
            if (h == null || exclude.contains(h)) {
                continue;
            }
            final List<Card> next = new ArrayList<>(exclude);
            next.add(h);
            final List<Card> r = exclusionSearch(base, m, step, later, planned, sa, ai, checkPlayable, effect, next, seen, depth + 1, budget);
            if (r != null) {
                return r;
            }
        }
        return null;
    }

    /** Past this many output units a used set is not enumerated: the old reading (nothing is left over) stands. */
    private static final int MAX_SURPLUS_UNITS = 8;

    /**
     * What the sources the stock solver taps for {@code m} leave floating once {@code m} is paid: every way the units
     * they make can be split into the ones that pay {@code m} and the rest. The stock solver's pick among the units is
     * its own, so a caller must hold for EVERY split to be sure; an unreadable producer (a colour choice, special
     * mana) or an oversized set answers the single "nothing is left over" split, the reading that was here before a
     * two-mana land could feed a Signet.
     */
    private static List<List<String>> surplusAfter(final ManaCostBeingPaid m, final List<SpellAbility> used, final Player ai) {
        final List<List<String>> none = Collections.singletonList(Collections.<String>emptyList());
        final List<String> made = new ArrayList<>();
        for (final SpellAbility ma : used) {
            final AbilityManaPart mp = ma.getManaPart();
            if (mp == null || mp.isAnyMana() || mp.isComboMana() || mp.isSpecialMana()) {
                return none;
            }
            // moxgate 0079 (engine limits 0141): the total is checked BEFORE a unit is listed, so a source making thousands is never expanded
            for (final Map.Entry<String, Integer> e : ComputerUtilMana.predictedUnitCounts(ma, ai, null).entrySet()) {
                if (ManaAtom.fromName(e.getKey()) == 0 || e.getValue() > MAX_SURPLUS_UNITS - made.size()) {
                    return none;
                }
                for (int i = 0; i < e.getValue(); i++) {
                    made.add(e.getKey());
                }
            }
        }
        final int pay = m.getConvertedManaCost();
        if (made.size() <= pay || made.size() > MAX_SURPLUS_UNITS || pay <= 0) {
            return none;
        }
        final ManaPool pool = ai.getManaPool();
        final Set<String> seen = new HashSet<>();
        final List<List<String>> out = new ArrayList<>();
        final int n = made.size();
        for (int mask = 0; mask < (1 << n); mask++) {
            if (Integer.bitCount(mask) != pay) {
                continue;
            }
            final ManaCostBeingPaid owed = new ManaCostBeingPaid(m);
            final List<String> left = new ArrayList<>();
            for (int i = 0; i < n; i++) {
                if ((mask & (1 << i)) != 0) {
                    owed.ai_payMana(made.get(i), pool);
                } else {
                    left.add(made.get(i));
                }
            }
            if (!owed.isPaid()) {
                continue; // these units cannot pay m (a coloured pip they do not make): not a split the solver can pick
            }
            Collections.sort(left);
            if (seen.add(left.toString())) {
                out.add(left);
            }
        }
        return out.isEmpty() ? none : out;
    }

    private static void hide(final Collection<Card> hosts, final List<Card> flagged) {
        for (final Card c : hosts) {
            if (c != null && !c.isTapped()) {
                c.setTapped(true);
                flagged.add(c);
            }
        }
    }

    private static void unhide(final List<Card> flagged) {
        for (final Card c : flagged) {
            c.setTapped(false);
        }
        flagged.clear();
    }

    /**
     * Mana already floating in the pool: the stock solver pays an activation's {generic} with whichever unit it
     * finds first, which can be the very colour the spell needs for a pure coloured pip (a floating {B} spent on a
     * Signet while the spare {R} is left to the {B} pip). Settle those pips from the matching floating units first,
     * but only when the first activation is still payable without them (a floating {G} that is the ONLY way to pay
     * the Signet must go to the Signet, whose output then pays the pip).
     */
    private static void reserveFloatingPips(final Plan plan, final ManaCostBeingPaid cost, final SpellAbility sa,
                                            final Player ai, final boolean checkPlayable, final boolean effect,
                                            final List<Mana> hold) {
        final ManaPool pool = ai.getManaPool();
        final List<ManaCostShard> pips = new ArrayList<>();
        final List<Mana> units = new ArrayList<>();
        for (final ManaCostShard shard : cost.getUnpaidShards()) {
            if (!shard.isMonoColor() || shard.isPhyrexian() || shard.isOr2Generic()
                    || Integer.bitCount(shard.getColorMask()) != 1) {
                continue;
            }
            for (final Mana unit : pool) {
                if (!units.contains(unit) && unit.getColor() == (byte) shard.getColorMask()
                        && unit.meetsManaRestrictions(sa) && sa.allowsPayingWithShard(unit.getSourceCard(), unit.getColor())) {
                    units.add(unit);
                    pips.add(shard);
                    break;
                }
            }
        }
        if (units.isEmpty()) {
            return;
        }
        final Step first = plan.steps.get(0);
        for (final Mana u : units) {
            pool.removeManaNoEvent(u);
        }
        final boolean activationStillPayable;
        try {
            activationStillPayable = new ManaCostBeingPaid(first.priced).isPaid()
                    || ComputerUtilMana.payManaCostPlain(new ManaCostBeingPaid(first.priced), first.ability, ai, true, checkPlayable, effect) != null;
        } finally {
            for (final Mana u : units) {
                pool.addManaNoEvent(u);
            }
        }
        if (!activationStillPayable) {
            return;
        }
        if (hold != null) {
            // A human window pays the spell itself: set those units aside for the activations (the caller puts
            // them back), and tell the plan the pips are settled so the exclusion search does not owe them.
            for (int i = 0; i < units.size(); i++) {
                if (pool.removeManaNoEvent(units.get(i))) {
                    hold.add(units.get(i));
                    if (plan.spellFinal != null && plan.spellFinal.getUnpaidShards(pips.get(i)) > 0) {
                        plan.spellFinal.decreaseShard(pips.get(i), 1);
                    }
                }
            }
            return;
        }
        for (final ManaCostShard shard : pips) {
            if (pool.tryPayCostWithColor((byte) shard.getColorMask(), sa, cost, new ArrayList<>())
                    && plan.spellFinal != null && plan.spellFinal.getUnpaidShards(shard) > 0) {
                plan.spellFinal.decreaseShard(shard, 1);   // the plan's remainder no longer owes this pip
            }
        }
    }

    /**
     * Activates the plan's costed sources in time order into the pool: each activation is paid out of the units
     * earlier steps designated for it, then plain sources chosen so the rest of the plan stays payable, then the
     * source's own tap / sacrifice / life is paid and it resolves inline. {@code done} receives the steps that
     * ran. False when a step could not be paid or activated (what ran stays in {@code done}).
     */
    private static boolean activateSteps(final Plan plan, final SpellAbility sa, final Player ai,
                                         final boolean checkPlayable, final boolean effect, final List<Step> done) {
        final ManaPool pool = ai.getManaPool();
        final List<Mana> planned = new ArrayList<>();            // outputs of earlier steps, still unspent
        final Map<Step, List<Mana>> producedBy = new HashMap<>();
        for (final Step step : plan.steps) {
            // 1. pay this step's activation cost: the units earlier steps designated for it, then plain sources
            final ManaCostBeingPaid m = new ManaCostBeingPaid(step.priced);
            for (final Step earlier : done) {
                final List<Mana> units = producedBy.get(earlier);
                for (int u = 0; u < earlier.targets.size(); u++) {
                    if (earlier.targets.get(u) != step.index || units == null || u >= units.size()) {
                        continue;
                    }
                    final Mana unit = units.get(u);
                    if (planned.contains(unit)) {
                        final List<Mana> spent = new ArrayList<>();
                        if (pool.tryPayCostWithColor(unit.getColor(), step.ability, m, spent)) {
                            planned.removeAll(spent);
                        }
                    }
                }
            }
            if (!m.isPaid()) {
                // The stock solver would pay this {generic} with whichever land it likes, which can be the one
                // the rest of the plan needs. Find the sources it may use without stranding the rest, hide the
                // others from it, and only then pay for real.
                final List<Step> later = plan.steps.subList(plan.steps.indexOf(step) + 1, plan.steps.size());
                final List<Card> exclude = chooseActivationExclusions(plan, m, step, later, planned, sa, ai, checkPlayable, effect);
                if (exclude == null) {
                    System.out.println("ManaPlanner: no payment of " + step.ability.getHostCard() + "'s activation leaves " + sa + " payable");
                    return false;
                }
                final List<Card> flagged = new ArrayList<>();
                // keep the units still designated for later steps and the spell out of this solver run
                for (final Mana p : planned) {
                    pool.removeManaNoEvent(p);
                }
                final boolean paid;
                try {
                    for (final Card c : exclude) {
                        if (!c.isTapped()) {
                            c.setTapped(true);
                            flagged.add(c);
                        }
                    }
                    paid = ComputerUtilMana.payManaCostPlain(m, step.ability, ai, false, checkPlayable, effect) != null;
                } finally {
                    for (final Card c : flagged) {
                        c.setTapped(false);
                    }
                    for (final Mana p : planned) {
                        pool.addManaNoEvent(p);
                    }
                }
                if (!paid) {
                    System.out.println("ManaPlanner: could not pay the activation of " + step.ability.getHostCard() + " for " + sa);
                    return false;
                }
            }
            // 2. the rest of its cost (tap, self-sacrifice, life), then activate it
            step.ability.setActivatingPlayer(ai);
            final AbilityManaPart mp = step.ability.getManaPart();
            if (mp.isComboMana() || mp.isAnyMana()) {
                // ManaEffect chooses once per ACTIVATION unit and a multiplying replacement repeats the result, so the
                // list holds the colour of each run of step.group output units once
                final List<String> express = new ArrayList<>();
                for (int r = 0; r < step.tokens.size(); r += step.group) {
                    express.add(step.tokens.get(r));
                }
                int keep = express.size();
                if (mp.isComboMana() && !ai.getDecidingController().isAI()) {
                    // A SURPLUS unit (nothing in the plan consumes it, so it floats, CR 106.4) is the human
                    // controller's choice (CR 605.3b, 106.1a): leave it off the list and ManaEffect asks. The AI
                    // keeps choosing for itself.
                    while (keep > 0 && unusedRun(step, keep - 1)) {
                        keep--;
                    }
                }
                mp.setExpressChoice(String.join(" ", express.subList(0, keep)));
            }
            final Cost rest = step.ability.getPayCosts().copyWithNoMana();
            final CostPayment pay = new CostPayment(rest, step.ability);
            // What paid this activation's own {N} (floating units, or the lands tapped for it) is the take-back's refund list, but
            // paying the rest of the cost appends a zero mana part (Cost.getCostPartsWithZeroMana) whose payAsDecided clears the
            // ledger; a floating unit has no paying ability to rebuild it from (br-20261206-ysn8zv). Put it back.
            final List<Mana> activationPaid = new ArrayList<>(step.ability.getPayingMana());
            final boolean costPaid;
            try {
                costPaid = pay.payComputerCosts(new AiCostDecision(ai, step.ability, effect, true));
            } catch (final RuntimeException | Error e) {
                if (mp.isComboMana() || mp.isAnyMana()) {
                    mp.clearExpressChoice();   // a pin must never outlive the activation that set it
                }
                throw e;
            } finally {
                step.ability.getPayingMana().clear();
                step.ability.getPayingMana().addAll(activationPaid);
            }
            if (!costPaid) {
                if (mp.isComboMana() || mp.isAnyMana()) {
                    mp.clearExpressChoice();
                }
                System.out.println("ManaPlanner: could not pay the cost of " + step.ability.getHostCard() + " for " + sa);
                return false;
            }
            try {
                ai.getGame().getStack().addAndUnfreeze(step.ability);
            } finally {
                if (mp.isComboMana() || mp.isAnyMana()) {
                    mp.clearExpressChoice();   // ManaEffect clears it once the mana is made; this covers every other exit
                }
            }
            final List<Mana> made = new ArrayList<>(mp.getLastManaProduced());
            producedBy.put(step, made);
            planned.addAll(made);
            done.add(step);
        }
        return true;
    }

    /** True when nothing in the plan consumes any output unit of run {@code run} (units {@code run * group ..}) of {@code step}. */
    private static boolean unusedRun(final Step step, final int run) {
        for (int u = run * step.group; u < (run + 1) * step.group; u++) {
            if (step.targets.get(u) != -2) {
                return false;
            }
        }
        return true;
    }

    private static List<SpellAbility> execute(final Plan plan, final ManaCostBeingPaid cost, final SpellAbility sa,
                                              final Player ai, final boolean checkPlayable, final boolean effect) {
        final List<Step> done = new ArrayList<>();
        if (!plan.steps.isEmpty() && plan.phyrexianLife == 0 && plan.colourLife == 0) {
            reserveFloatingPips(plan, cost, sa, ai, checkPlayable, effect, null);
        }
        if (!activateSteps(plan, sa, ai, checkPlayable, effect, done)) {
            return null;
        }
        // 3. the spell itself from the pool and the plain sources; the life is spent only once that settled, so a
        //    rare probe/real mismatch never wastes life
        final List<ManaCostShard> lifeShards = lifeInsteadShards(ai, cost);
        final int phyPips = plan.phyrexianLife / 2;
        for (int i = 0; i < phyPips; i++) {
            cost.payPhyrexian();
        }
        for (int i = 0; i < plan.colourLife / 2 && i < lifeShards.size(); i++) {
            cost.decreaseShard(lifeShards.get(i), 1);
        }
        final List<SpellAbility> rest = ComputerUtilMana.payManaCostPlain(cost, sa, ai, false, checkPlayable, effect);
        if (rest == null) {
            return null;
        }
        for (int i = 0; i < phyPips; i++) {
            sa.setSpendPhyrexianMana(true); // Compleated reads the life-paid tally
        }
        for (int i = 0; i < (plan.phyrexianLife + plan.colourLife) / 2; i++) {
            ai.payLife(2, sa, false);
        }
        final List<SpellAbility> all = new ArrayList<>();
        for (final Step st : done) {
            all.add(st.ability);
        }
        all.addAll(rest);
        return all;
    }

    // ---- human-seat execution --------------------------------------------------------------------------------------

    /**
     * Forge Truth E1b: float a certified plan's costed sources for a HUMAN pay window. The activations run exactly as
     * {@link #execute} runs them (same order, same colour choices, the stock solver steered off the lands the rest of
     * the plan needs), but the spell itself is left to the window: its output stays in the pool, and the floating
     * units the spell's coloured pips still need are set aside while the activations are paid, then put back.
     *
     * <p>All or nothing: when a step cannot be paid or activated, everything already activated is undone
     * ({@link #undoSteps}) and null comes back. Otherwise the result is the abilities activated in time order (empty
     * for a plan with no steps), which is also the take-back token: hand it to {@link #undoSteps} when the window is
     * cancelled. Any-colour / combo sources are pinned to the plan's colour for the activation only; the pin is
     * cleared on every exit.</p>
     *
     * @param cost the cost the window is paying (the engine-adjusted mana cost the pay window holds)
     */
    public static List<SpellAbility> executeSteps(final Plan plan, final ManaCost cost, final SpellAbility sa,
                                                  final Player ai, final boolean effect) {
        final List<SpellAbility> out = new ArrayList<>();
        if (plan == null || plan.steps.isEmpty()) {
            return out;
        }
        final boolean was = INSIDE.get();
        INSIDE.set(Boolean.TRUE);
        final List<Mana> held = new ArrayList<>();
        final List<Step> done = new ArrayList<>();
        final boolean ok;
        // moxgate 0151: a surplus colour asked while the plan floats its sources cannot take back only the last tap: the run is
        // sealed (the prompt keeps its named answer), so a take-back never leaves part of a plan tapped
        final forge.game.spellability.TakeBack.Frame seal = forge.game.spellability.TakeBack.open(ai, sa);
        seal.commit();
        try {
            if (plan.phyrexianLife == 0 && plan.colourLife == 0) {
                reserveFloatingPips(plan, new ManaCostBeingPaid(cost), sa, ai, true, effect, held);
            }
            ok = activateSteps(plan, sa, ai, true, effect, done);
        } finally {
            for (final Mana u : held) {
                ai.getManaPool().addManaNoEvent(u);
            }
            INSIDE.set(was);
            forge.game.spellability.TakeBack.close(seal);
        }
        for (final Step s : done) {
            out.add(s.ability);
        }
        if (!ok) {
            undoSteps(out);
            return null;
        }
        return out;
    }

    /**
     * Takes back what {@link #executeSteps} floated, newest first (each step's refund puts the earlier step's mana
     * back in the pool, where that step's own undo finds it): the produced mana leaves the pool, the source untaps,
     * and whatever paid the source's own activation comes back. All-or-nothing per step by the engine's own gate
     * ({@code SpellAbility.undo} walks {@code ManaPool.accountFor}, which removes nothing once one unit has been
     * spent), so this can never claw back mana the player already applied: it stops at the first step that will not
     * undo and returns false. True only when every step was undone; true for an empty list.
     */
    public static boolean undoSteps(final List<SpellAbility> floated) {
        if (floated == null) {
            return true;
        }
        for (int i = floated.size() - 1; i >= 0; i--) {
            final SpellAbility ma = floated.get(i);
            final Card host = ma.getHostCard();
            final Game game = host == null ? null : host.getGame();
            if (!ma.undo()) {
                return false;
            }
            new ManaRefundService(ma).refundManaPaid();
            if (game != null) {
                game.getStack().clearUndoStack(ma);
            }
        }
        return true;
    }

    // ---- questions the host used to answer by hand -----------------------------------------------------------

    /** Set while {@link #manaOnlyPayable} probes: the life options of {@link #planLife} are off. */
    private static final ThreadLocal<Boolean> NO_LIFE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /**
     * Could mana ALONE pay {@code cost}: every Phyrexian pip read as the plain colour it stands for ({R/P} as {R},
     * {G/W/P} as {G/W}) and no life paid for any pip, but the complete predicate otherwise (a Signet, a filter land,
     * floating mana, restrictions all count). This is the question behind "pause on the Pay 2 life button": life is a
     * real CHOICE only when mana could pay. The raw probe cannot answer it, because the solver pays a Phyrexian pip
     * with life when no source reaches it and reports the cost payable.
     */
    public static boolean manaOnlyPayable(final ManaCost cost, final SpellAbility sa, final Player ai, final boolean effect) {
        if (cost == null || sa == null || ai == null) {
            return false;
        }
        final ManaCostBeingPaid stripped = new ManaCostBeingPaid(manaOnlyEquivalent(cost));
        final boolean was = NO_LIFE.get();
        NO_LIFE.set(Boolean.TRUE);
        try {
            return complete(() -> ComputerUtilMana.canPayManaCost(stripped, sa, ai, effect));
        } finally {
            NO_LIFE.set(was);
        }
    }

    /**
     * {@code cost} with every Phyrexian shard replaced by its plain-mana equivalent: same colour(s), no life option.
     * {@link ManaCostShard#getColorMask()} has no life bit and every Phyrexian shard's colours already have an exact
     * non-Phyrexian shard. Built by shard, not by string: {@code ManaCost(String)} splits on spaces and parses each
     * token as a card script's cost line, and a bracketed or unseparated rendering silently parses as {0}.
     */
    private static ManaCost manaOnlyEquivalent(final ManaCost cost) {
        final StringBuilder sb = new StringBuilder();
        final int generic = cost.getGenericCost();
        if (generic > 0) {
            sb.append(generic);
        }
        for (final ManaCostShard shard : cost) {
            final ManaCostShard plain = shard.isPhyrexian() ? ManaCostShard.valueOf(shard.getColorMask()) : shard;
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append((plain != null ? plain : shard).toShortString());
        }
        return sb.length() == 0 ? ManaCost.ZERO : new ManaCost(sb.toString());
    }

    /**
     * The link of {@code ma}'s chain that makes the mana of one activation: the root's own mana part, or, when the root makes
     * none (a ChoosePlayer root, or a conditional root whose condition fails), the chained SubAbility's. Null when the
     * activation makes no mana now. The one answer for the solver and for the display ({@link ComputerUtilMana#moxProducer}).
     */
    public static SpellAbility producer(final SpellAbility ma) {
        return ComputerUtilMana.moxProducer(ma);
    }

    /**
     * The mana ONE activation of {@code ma} really adds for {@code seat} when it makes {@code produced} (mana-string
     * form, e.g. "U", "W W", "B G"; null = what the ability itself generates): replaced by a produce-mana
     * replacement (Contamination, Mana Reflection) and joined by the mana a TapsForMana or ManaAdded trigger adds
     * (Nissa, Mirari's Wake, Caged Sun). The string is the engine's own forecast ({@link ComputerUtilMana#predictMana}),
     * empty when the ability makes nothing. Ask per colour for an any-colour or combo source: Caged Sun adds a mana
     * only when the land was tapped for the chosen colour.
     */
    public static String forecast(final SpellAbility ma, final Player seat, final String produced) {
        if (ma == null || seat == null) {
            return "";
        }
        final String out = ComputerUtilMana.predictMana(ma, seat, ManaCostShard.GENERIC, produced);
        return out == null ? "" : out;
    }

    /**
     * How many times the mana ability {@code ma} can be activated in a row right now, for an ability that is
     * REPEATABLE: its cost taps other permanents ({@code tapXType<N/...>}) and not the source itself. Urza, Lord High
     * Artificer ({@code tapXType<1/Artifact>}) is one mana per untapped artifact; Heritage Druid
     * ({@code tapXType<3/Elf>}) is three green per three elves. A {T}-costed ability (Springleaf Drum's
     * {@code T tapXType<1/Creature>}) taps its source, so it is once per turn however much it could tap, and every
     * other cost shape reads 1.
     *
     * <p>The count is {@code floor(eligible / N)}, the eligible set read the way {@code CostTapType.canPay} does
     * (this seat's untapped battlefield permanents matching the part's type for this ability's host). It is a
     * DELIBERATE LOWER BOUND: a permanent that is itself a usable mana source, the host included, is left out,
     * because tapping it for this cost would trade its own mana away rather than add to it. Urza with four
     * mana-less artifacts reads 4, Urza with only a Sol Ring reads 1, never 0. Never throws on an odd cost: 1.</p>
     */
    public static int activationsAvailable(final SpellAbility ma, final Player seat) {
        try {
            final Cost cost = ma.getPayCosts();
            if (cost == null || cost.hasTapCost()) {
                return 1;
            }
            final int counterUses = ComputerUtilMana.moxCounterCostActivations(ma);
            if (counterUses > 1) {
                return counterUses; // Pentad Prism: one activation per counter removed (br-20261202-wr8ubc)
            }
            CostTapType tapType = null;
            for (final CostPart part : cost.getCostParts()) {
                if (!part.isReusable()) {
                    return 1; // a life / sacrifice / counter cost is spent for good: not a repeat
                }
                if (part instanceof CostTapType) {
                    if (tapType != null) {
                        return 1; // two tap-type parts: the split between them is not modelable
                    }
                    tapType = (CostTapType) part;
                }
            }
            if (tapType == null) {
                return 1;
            }
            final Integer n = tapType.convertAmount();
            if (n == null || n < 1) {
                return 1; // tapXType<X/...>: no fixed price per activation
            }
            final String type = tapType.getType();
            if (type.contains("sharesCreatureTypeWith") || type.contains("withTotalPowerGE")) {
                return 1; // the eligible set depends on the choice, not on a count
            }
            final CardCollection pool = CardLists.getValidCards(seat.getCardsIn(ZoneType.Battlefield),
                    type.split(";"), seat, ma.getHostCard(), ma);
            int eligible = 0;
            for (final Card c : pool) {
                if (CardPredicates.CAN_TAP.test(c) && !hasUsableManaAbility(c, seat)) {
                    eligible++;
                }
            }
            return Math.max(1, eligible / n);
        } catch (final RuntimeException e) {
            return 1;
        }
    }

    /** Whether {@code c} has a mana ability {@code seat} could activate right now (its mana is already counted). */
    private static boolean hasUsableManaAbility(final Card c, final Player seat) {
        for (final SpellAbility ma : c.getManaAbilities()) {
            final Player before = ma.getActivatingPlayer();
            try {
                ma.setActivatingPlayer(seat); // the activator is stamped, never trusted: the AI scan leaves the opponent on it
                if (ma.canPlay()) {
                    return true;
                }
            } finally {
                ma.setActivatingPlayer(before);
            }
        }
        return false;
    }
}
