package forge.ai;

import com.google.common.collect.ArrayListMultimap;
import com.google.common.collect.ListMultimap;
import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import com.google.common.collect.Multimap;
import com.google.common.collect.MultimapBuilder;
import com.google.common.collect.SetMultimap;
import forge.ai.AiCardMemory.MemorySet;
import forge.ai.ability.AnimateAi;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.CardTraitPredicates;
import forge.game.EngineLimits;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.ability.AbilityKey;
import forge.game.ability.AbilityUtils;
import forge.game.ability.ApiType;
import forge.game.card.*;
import forge.game.combat.Combat;
import forge.game.combat.CombatUtil;
import forge.game.cost.*;
import forge.game.keyword.Keyword;
import forge.game.mana.Mana;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.mana.ManaPool;
import forge.game.phase.PhaseType;
import forge.game.player.Player;
import forge.game.player.PlayerPredicates;
import forge.game.replacement.ReplacementEffect;
import forge.game.replacement.ReplacementLayer;
import forge.game.replacement.ReplacementType;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbilityManaConvert;
import forge.game.trigger.Trigger;
import forge.game.trigger.TriggerType;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;
import forge.util.TextUtil;
import org.apache.commons.lang3.StringUtils;

import java.util.*;
import java.util.function.ToIntFunction;
import java.util.stream.Collectors;

public class ComputerUtilMana {
    private final static boolean DEBUG_MANA_PAYMENT = false;

    // Moxgate: set only while payManaCost's first, preferring pass runs. See the two-pass block at
    // the top of the List-returning payManaCost and the filter at the end of getSourcesForShards.
    private static final ThreadLocal<Boolean> MOX_AVOID_SELF_SAC_MANA = ThreadLocal.withInitial(() -> Boolean.FALSE);

    // Moxgate (br-20261108-fd1w6z, patch 0118): the spell or ability whose mana cost the AI is paying right now, so a
    // sacrifice inside one of its MANA abilities (Phyrexian Tower, Ashnod's Altar) can spare what that spell targets.
    private static final ThreadLocal<SpellAbility> MOX_PAYING_FOR = new ThreadLocal<>();

    /** The spell or ability whose mana cost this thread is paying, or null outside a mana payment. */
    public static SpellAbility payingFor() {
        return MOX_PAYING_FOR.get();
    }

    // Moxgate (br-20261103-uheti2): set while the zero-waste pass below runs, so its own solves (and the solves nested
    // inside the stock body) are not pruned again.
    private static final ThreadLocal<Boolean> MOX_ZERO_WASTE = ThreadLocal.withInitial(() -> Boolean.FALSE);

    /** Solves the zero-waste layer issued (every payManaCostPlainCore call it made, base, trial and final). A test hook:
     *  a payment that needs no pruning must cost one solve (the test path) or one (a real pass on plain lands). */
    public static final java.util.concurrent.atomic.AtomicInteger MOX_PASS_SOLVES = new java.util.concurrent.atomic.AtomicInteger();

    /** Test hook: how many sources the next REAL solves refuse (as a payer that refuses a source's own costs would). */
    public static final java.util.concurrent.atomic.AtomicInteger MOX_TEST_REFUSALS = new java.util.concurrent.atomic.AtomicInteger();

    private static boolean moxRefuseForTest(final boolean test) {
        return !test && MOX_TEST_REFUSALS.get() > 0 && MOX_TEST_REFUSALS.getAndDecrement() > 0;
    }

    private static List<SpellAbility> moxSolve(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean test, final boolean checkPlayable, final boolean effect) {
        MOX_PASS_SOLVES.incrementAndGet();
        return payManaCostPlainCore(cost, sa, ai, test, checkPlayable, effect);
    }

    public static boolean canPayManaCost(ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean effect) {
        //check copy of cost so it doesn't modify the exist cost being paid
        cost = new ManaCostBeingPaid(cost);
        return payManaCost(cost, sa, ai, true, true, effect) != null;
    }
    public static boolean canPayManaCost(final SpellAbility sa, final Player ai, final int extraMana, final boolean effect) {
        return canPayManaCost(sa.getPayCosts(), sa, ai, extraMana, effect);
    }
    public static boolean canPayManaCost(final Cost cost, final SpellAbility sa, final Player ai, final int extraMana, final boolean effect) {
        return payManaCost(cost, sa, ai, true, extraMana, true, effect);
    }

    public static boolean payManaCost(ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean effect) {
        return payManaCost(cost, sa, ai, false, true, effect) != null;
    }
    public static boolean payManaCost(final Cost cost, final Player ai, final SpellAbility sa, final boolean effect) {
        return payManaCost(cost, sa, ai, false, 0, true, effect);
    }
    // moxgate 0016 part 8: the per-source static / replacement scans (CostAdjustment, CantBeCast, CantSacrifice,
    // Tap / ProduceMana replacements) ran once per mana source per solve. A TEST solve moves nothing, so it
    // shares the read-only sweep scope (replacement candidates + static-mode index); a REAL payment shares only
    // the static-mode index, whose guard rebuilds when a source's cost moves a card or grants a trait.
    // Re-entrant, so the Cost-taking and ManaCostBeingPaid-taking entry points may both wrap.
    private static <T> T withSolveScope(final boolean test, final java.util.function.Supplier<T> solve) {
        if (test) {
            return forge.game.replacement.ReplacementHandler.withManaScanCache(solve);
        }
        try (forge.game.staticability.StaticModeIndex.Scope ignored = forge.game.staticability.StaticModeIndex.open()) {
            return solve.get();
        }
    }

    private static boolean payManaCost(final Cost cost, final SpellAbility sa, final Player ai, final boolean test, final int extraMana, boolean checkPlayable, final boolean effect) {
        return withSolveScope(test, () -> payManaCostFromCost(cost, sa, ai, test, extraMana, checkPlayable, effect));
    }

    private static boolean payManaCostFromCost(final Cost cost, final SpellAbility sa, final Player ai, final boolean test, final int extraMana, boolean checkPlayable, final boolean effect) {
        if (test && ManaPlanner.active()) {
            // Moxgate (Forge Truth E1c): a PRICING query inside the planner scope. The planner, not the chooser
            // callbacks, prices Improvise / Convoke / waterbend helpers and the announced-X sacrifice reduction.
            return ManaPlanner.pricing(() -> {
                ManaCostBeingPaid priced = calculateManaCost(cost, sa, ai, true, extraMana, effect);
                return payManaCost(priced, sa, ai, true, checkPlayable, effect) != null;
            });
        }
        ManaCostBeingPaid manaCost = calculateManaCost(cost, sa, ai, test, extraMana, effect);
        return payManaCost(manaCost, sa, ai, test, checkPlayable, effect) != null;
    }

    /**
     * Return the number of colors used for payment for Converge
     */
    public static int getConvergeCount(final SpellAbility sa, final Player ai) {
        ManaCostBeingPaid cost = calculateManaCost(sa.getPayCosts(), sa, ai, true, 0, false);
        if (payManaCost(cost, sa, ai, true, true, false) != null) {
            return cost.getSunburst();
        }
        // TODO return -1 so API can bail out since it's unpayable
        return 0;
    }

    // Does not check if mana sources can be used right now, just checks for potential chance.
    public static boolean hasEnoughManaSourcesToCast(final SpellAbility sa, final Player ai) {
        if (ai == null || sa == null)
            return false;
        sa.setActivatingPlayer(ai);
        return payManaCost(sa.getPayCosts(), sa, ai, true, 0, false, false);
    }

    public static CardCollection getManaSourcesToPayCost(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean effect) {
        final List<SpellAbility> payment = payManaCost(cost, sa, ai, true, true, effect);
        if (payment == null) {
            return null;
        }
        return new CardCollection(payment.stream().map(s -> s.getHostCard()));
    }

    private static Integer scoreManaProducingCard(final Card card) {
        int score = 0;

        for (SpellAbility ability : card.getSpellAbilities()) {
            ability.setActivatingPlayer(card.getController());
            if (ability.isManaAbility()) {
                score += ability.calculateScoreForManaAbility();
                // TODO check TriggersWhenSpent: decrease score depending on context
            }
            else if (!ability.isTrigger() && ability.isPossible()) {
                score += 13; //add 13 for any non-mana activated abilities
            }
        }

        if (card.isCreature()) {
            // treat attacking and blocking as though they're non-mana abilities
            if (CombatUtil.canAttack(card)) {
                score += 13;
            }
            if (CombatUtil.canBlock(card)) {
                score += 13;
            }
        }

        return score;
    }

    // Moxgate 0016 part 7 (br-20261102-12rpet): a GENERIC shard is paid by a source that can only make {C} before one that
    // makes a colour. The stock order scores a whole card by every ability it carries (+13 for each other activated
    // ability that is possible), so The Mycosynth Gardens ({T}: Add {C}, plus a Clone ability whenever an artifact is
    // out) sorted behind Mortuary Mire and an Arcane Signet, and {2} was paid with {B} and a Signet while two
    // colourless lands stayed up. Stable, so the order inside each group is unchanged. A plain {T} ability only: a
    // drawback (Ancient Tomb's damage), a sacrifice or any other cost part keeps its stock place, and so does a source that is not a land (Mind Stone stays up behind a Forest).
    // Not when another mode of the SAME card makes more mana (br-20261102-j2b): paying the first generic with Phyrexian
    // Tower's {C} spends the Tower, so {T}, Sacrifice a creature: Add {B}{B} can no longer pay the second one and {2}
    // on a Tower-only board became unpayable. Such a card keeps its stock place, the whole-cost planner picks its mode.
    private static Collection<SpellAbility> moxColourlessFirst(final Collection<SpellAbility> saList, final ManaCostShard toPay) {
        if (toPay != ManaCostShard.GENERIC || saList.size() < 2) {
            return saList;
        }
        final List<SpellAbility> head = Lists.newArrayList();
        final List<SpellAbility> tail = Lists.newArrayList();
        for (final SpellAbility ability : saList) {
            (ability.getHostCard().isLand() && moxMakesOnlyColourless(ability) && !moxHasRicherSibling(ability, saList) ? head : tail).add(ability);
        }
        if (head.isEmpty() || tail.isEmpty()) {
            return saList;
        }
        head.addAll(tail);
        return head;
    }

    // True when another mana ability of the same card, among the candidates, makes more mana than {@code ma} does and
    // can be activated right now (Phyrexian Tower with no creature to sacrifice has no {B}{B} mode to protect).
    private static boolean moxHasRicherSibling(final SpellAbility ma, final Collection<SpellAbility> saList) {
        final int own = moxManaUnits(ma);
        for (final SpellAbility other : saList) {
            // usable now: the engine's own activation check (a sacrifice cost needs a valid sacrifice), the one the solver
            // applies to every source when it only lists playable abilities
            if (other != ma && other.getHostCard() == ma.getHostCard() && moxManaUnits(other) > own && other.canPlay()) {
                return true;
            }
        }
        return false;
    }

    // Units of mana one activation makes (moxgate 0016 part 17, br-20261119-j5z1z1): the params' reading (Amount times the produced
    // symbols, an any-colour / combo / Special ability being one symbol), and for a Special source (Bloom Tender's
    // EachColorAmong) or a variable Amount (Gaea's Cradle) the engine's own forecast, which knows what the params cannot. An empty
    // forecast (a Special kind that needs a chooser at resolve time, Amount 0) keeps the params' reading.
    private static int moxManaUnits(final SpellAbility root) {
        final SpellAbility ma = moxProducer(root);
        final AbilityManaPart mp = ma == null ? null : ma.getManaPart();
        if (mp == null) {
            return 0;
        }
        final int params = moxParamUnits(ma, mp);
        if (!mp.isSpecialMana() && !(ma.hasParam("Amount") && !StringUtils.isNumeric(ma.getParam("Amount")))) {
            return params;
        }
        final int forecast = moxForecastUnits(ma, mp);
        return forecast > 0 ? forecast : params;
    }

    private static int moxParamUnits(final SpellAbility ma, final AbilityManaPart mp) {
        final int amount = ma.hasParam("Amount") ? AbilityUtils.calculateAmount(ma.getHostCard(), ma.getParam("Amount"), ma) : 1;
        final int symbols = mp.isAnyMana() || mp.isComboMana() || mp.isSpecialMana() ? 1 : mp.getOrigProduced().trim().split("\\s+").length;
        // moxgate 0145: an int product of two game values wraps, and the result is a unit count; one activation makes at most the limit
        return EngineLimits.mana(EngineLimits.saturatingTimes(Math.max(amount, 0), symbols));
    }

    /**
     * moxgate 0016 part 17: the units {@link #predictMana} says one activation of {@code ma} adds (0 when it cannot say). An
     * any-colour or combo source is forecast as {@code Amount} "Any" units; a Special source is asked through the engine's own
     * handleSpecialMana(resolve=false) with the controller as the activator it resolves "You" against. The ability is left as
     * found: its activating player and its express choice (that choice belongs to whoever pinned it, an in-flight payment or the
     * planner) are put back.
     */
    private static int moxForecastUnits(final SpellAbility ma, final AbilityManaPart mp) {
        final Card host = ma.getHostCard();
        final Player seat = host == null ? null : host.getController();
        if (seat == null) {
            return 0;
        }
        final Player before = ma.getActivatingPlayer();
        final String choiceBefore = mp.getExpressChoice();
        try {
            if (before != seat) {
                ma.setActivatingPlayer(seat);
            }
            if (mp.isAnyMana() || mp.isComboMana()) {
                final int amount = ma.amountOfManaGenerated(false);
                return amount <= 0 ? 0 : moxForecastAny(ma, seat, amount);
            }
            if (mp.isSpecialMana()) {
                mp.setExpressChoice("");
            }
            return predictedUnits(ma, seat, null).size();
        } catch (final RuntimeException e) {
            return 0;
        } finally {
            mp.setExpressChoice(choiceBefore);
            if (before != seat) {
                ma.setActivatingPlayer(before);
            }
        }
    }

    /** moxgate 0016 (engine limits 0141): how many units one activation of an any-colour / combo source making {@code amount} "Any" units adds. Up to
     *  MOX_EXACT_ASK units the engine is asked about all of them, exactly as before; past it, about MOX_EXACT_ASK of them, and
     *  a plain multiple of that (Mana Reflection, Nyxbloom Ancient: the answer scales with the activation) is scaled to the
     *  amount and held at the limit, anything else (a threshold, a trigger's constant) is asked whole (at most the limit). */
    static final int MOX_EXACT_ASK = 64;

    private static int moxForecastAny(final SpellAbility ma, final Player seat, final int amount) {
        if (amount > MOX_EXACT_ASK) {
            final int probe = predictedUnitTotal(ma, seat, StringUtils.repeat("Any", " ", MOX_EXACT_ASK));
            if (probe > 0 && probe % MOX_EXACT_ASK == 0) {
                return (int) Math.min(EngineLimits.MANA_PER_ACTIVATION, (long) (probe / MOX_EXACT_ASK) * amount);
            }
        }
        return predictedUnitTotal(ma, seat, StringUtils.repeat("Any", " ", amount));
    }

    private static boolean moxMakesOnlyColourless(final SpellAbility ma) {
        final AbilityManaPart mp = ma.getManaPart();
        if (mp == null || ma.getApi() != ApiType.Mana || ma.getSubAbility() != null || mp.isAnyMana() || mp.isComboMana()
                || mp.isSpecialMana()) {
            return false;
        }
        for (final CostPart part : ma.getPayCosts().getCostParts()) {
            if (!(part instanceof CostTap)) {
                return false;
            }
        }
        final String made = mp.mana(ma).trim();
        if (made.isEmpty()) {
            return false;
        }
        for (final String t : made.split("\\s+")) {
            if (!"C".equals(t)) {
                return false;
            }
        }
        return true;
    }

    // moxgate 0016 part 17 (br-20261118-ijr444): a {2/X} pip is paid by ONE mana of X or by two generic (CR 107.4e), so a source
    // that can make X pays the whole pip and an off-colour one pays half of it. The stock candidate list for the pip holds the X
    // sources and then every other source, and sparingSourcesFirst re-sorts the whole list by what a source would drain, which
    // let an off-colour land go first: Karn's {2/U}{2/B}{2/R}{2/G} with Forest, Forest, Swamp, Hallowed Fountain, Ancient Den and
    // Twitching Doll tapped all six (the Den and a Forest paying one pip between them) where four pay it. Try the sources that
    // make X first, the ones that could also make a colour another unpaid pip wants last (Doll is the only {R}), then the rest;
    // stable, so the existing order holds inside each group. Only for a {2/X} shard that has an X source: with none, two
    // generic pay it exactly as before.
    private static Collection<SpellAbility> moxOnColourFirst(final Collection<SpellAbility> saList, final ManaCostShard toPay,
            final ManaCostBeingPaid cost) {
        if (!toPay.isOr2Generic() || saList.size() < 2) {
            return saList;
        }
        final int want = toPay.getColorMask();
        int wantedByOthers = 0;
        for (final ManaCostShard shard : cost.getDistinctShards()) {
            if (shard != toPay) {
                wantedByOthers |= shard.getColorMask();
            }
        }
        final int others = wantedByOthers;
        final List<SpellAbility> on = Lists.newArrayList();
        final List<SpellAbility> off = Lists.newArrayList();
        for (final SpellAbility ma : saList) {
            ((producedColors(ma) & want) != 0 ? on : off).add(ma);
        }
        if (on.isEmpty()) {
            return saList;
        }
        on.sort(Comparator.comparingInt(ma -> Integer.bitCount(producedColors(ma) & others)));
        on.addAll(off);
        return on;
    }

    // Moxgate: among the sources that can pay the shard being paid, try first the ones that could also
    // pay the fewest OTHER still-unpaid colored shards, so a flexible source is saved for the pips only
    // it can reach (br-20260903-autotap-spends-narrow-source). Garna's {1}{B}{R}{R}: {B} is paid first
    // (fewest sources) and went to Badlands, one of the red sources, instead of Scrubland; the Triome
    // then had to make red and Battlefield Forge's free {C} was left over. Stable, so equal counts
    // keep the existing order, and abilities of one card stay together.
    private static Collection<SpellAbility> moxNarrowFirst(final Collection<SpellAbility> saList, final ManaCostShard toPay,
            final ManaCostBeingPaid cost, final Multimap<ManaCostShard, SpellAbility> sourcesForShards) {
        if (saList.size() < 2 || sourcesForShards == null) {
            return saList;
        }
        final List<ManaCostShard> others = Lists.newArrayList();
        for (final ManaCostShard shard : cost.getDistinctShards()) {
            if (shard != toPay && shard != ManaCostShard.GENERIC && shard != ManaCostShard.X) {
                others.add(shard);
            }
        }
        if (others.isEmpty()) {
            return saList;
        }
        final Map<Card, Integer> reach = Maps.newHashMap();
        for (final SpellAbility ability : saList) {
            final Card host = ability.getHostCard();
            if (host == null || reach.containsKey(host)) {
                continue;
            }
            int n = 0;
            for (final ManaCostShard shard : others) {
                for (final SpellAbility other : sourcesForShards.get(shard)) {
                    if (host.equals(other.getHostCard())) {
                        n++;
                        break;
                    }
                }
            }
            reach.put(host, n);
        }
        final List<SpellAbility> ordered = Lists.newArrayList(saList);
        ordered.sort(Comparator.comparingInt(ability -> ability.getHostCard() == null ? 0 : reach.get(ability.getHostCard())));
        return ordered;
    }

    // Moxgate: a test payment never taps anything, so a mana ability whose own cost taps OTHER permanents
    // (Heritage Druid's tapXType<3/Elf>) could take Elves this same simulated payment had already used for
    // their own {T}: Add {G}, or leave the Elves it took free to be counted again. Six Elvish Mystic and a
    // Druid read as nine mana, the X picker offered more than the board could pay, and Walking Ballista
    // bounced (br-20260906-walking-ballista-x-cost-floor-conquest). Count only permanents this payment has
    // not used yet, and mark the ones the cost takes as used, dropping their own mana abilities. This can
    // under-count when spending the Druid first would have been better; it never over-counts.
    private static boolean moxTapTypeStillPayable(final SpellAbility saPayment, final Player ai, final Set<Card> spent,
            final Multimap<ManaCostShard, SpellAbility> sourcesForShards) {
        final Card source = saPayment.getHostCard();
        for (final CostPart part : saPayment.getPayCosts().getCostParts()) {
            if (!(part instanceof CostTapType)) {
                continue;
            }
            final CostTapType tapType = (CostTapType) part;
            final String type = tapType.getType();
            if (type.equals("OriginalHost") || type.contains("sharesCreatureTypeWith") || type.contains("withTotalPowerGE")) {
                continue; // shapes this does not model stay with the engine's own canPay
            }
            CardCollection valid = CardLists.getValidCards(ai.getCardsIn(ZoneType.Battlefield), type.split(";"), ai, source, saPayment);
            if (!tapType.canTapSource) {
                valid.remove(source);
            }
            valid = CardLists.filter(valid, CardPredicates.CAN_TAP);
            valid.removeAll(spent);
            final int amount = tapType.getAbilityAmount(saPayment);
            if (valid.size() < amount) {
                return false;
            }
            // Take permanents with no mana ability of their own first, so fewer sources are lost.
            final List<Card> ordered = Lists.newArrayList(valid);
            ordered.sort(Comparator.comparingInt(c -> c.getManaAbilities().isEmpty() ? 0 : 1));
            for (int i = 0; i < amount; i++) {
                final Card taken = ordered.get(i);
                spent.add(taken);
                sourcesForShards.values().removeIf(CardTraitPredicates.isHostCard(taken));
            }
        }
        return true;
    }

    /**
     * Moxgate (br-20261202-wr8ubc): how many times in a row a mana ability whose ONLY cost is removing counters from its
     * own source can run (CR 605.3a, 602.2): floor(counters / N), at most what its ActivationLimit still allows. Pentad
     * Prism and Gemstone Array are one mana per counter, Runaway Steam-kin three per three. 0 for every other cost shape
     * (a {T}, a mana or other part, a loyalty ability, X counters), which stays one activation per payment. The one
     * count the solver and {@link ManaPlanner#activationsAvailable} share.
     */
    public static int moxCounterCostActivations(final SpellAbility ma) {
        final Cost cost = ma.getPayCosts();
        if (cost == null || ma.isPwAbility() || cost.getCostParts().size() != 1
                || !(cost.getCostParts().get(0) instanceof CostRemoveCounter) || ma.getHostCard() == null) {
            return 0;
        }
        final CostRemoveCounter rc = (CostRemoveCounter) cost.getCostParts().get(0);
        final Integer n = rc.convertAmount();
        if (rc.counter == null || !rc.payCostFromSource() || n == null || n < 1) {
            return 0;
        }
        final Card host = ma.getHostCard();
        int uses = host.getCounters(rc.counter) / n;
        final String turnLimit = ma.getRestrictions().getLimitToCheck();
        if (turnLimit != null) {
            uses = Math.min(uses, AbilityUtils.calculateAmount(host, turnLimit, ma) - ma.getActivationsThisTurn());
        }
        final String gameLimit = ma.getRestrictions().getGameLimitToCheck();
        if (gameLimit != null) {
            uses = Math.min(uses, AbilityUtils.calculateAmount(host, gameLimit, ma) - ma.getActivationsThisGame());
        }
        return Math.max(0, uses);
    }

    /**
     * Moxgate: a mana ability that is REPEATABLE within one payment: its cost taps OTHER permanents
     * ({@code tapXType<N/...>}) and never its own source, so the source is not used up by an activation. Urza, Lord
     * High Artificer ({@code tapXType<1/Artifact>}: one {U} per untapped artifact), Heritage Druid
     * ({@code tapXType<3/Elf>}). A cost with a {T} (Springleaf Drum) taps the source and is once per payment; any
     * non-reusable part (sacrifice, life, counters) is spent for good. Shapes {@link #moxTapTypeStillPayable} does not
     * model (a choice-dependent eligible set) are not repeatable here either: they stay once per payment.
     */
    static boolean moxRepeatableTapTypeSource(final SpellAbility ma) {
        final Cost cost = ma.getPayCosts();
        if (cost == null || cost.hasTapCost()) {
            return false;
        }
        boolean tapType = false;
        for (final CostPart part : cost.getCostParts()) {
            if (!part.isReusable()) {
                return false;
            }
            if (part instanceof CostTapType) {
                if (tapType) {
                    return false; // two tap-type parts: the split between them is not modelled
                }
                tapType = true;
                final CostTapType tt = (CostTapType) part;
                final String type = tt.getType();
                if (tt.convertAmount() == null || type.equals("OriginalHost")
                        || type.contains("sharesCreatureTypeWith") || type.contains("withTotalPowerGE")) {
                    return false;
                }
            }
        }
        return tapType;
    }

    /** The mana text the producing link of {@code ma} makes, "" when it makes none (see {@link #moxProducer}). */
    private static String moxMade(final SpellAbility ma) {
        final SpellAbility prod = moxProducer(ma);
        return prod == null ? "" : prod.getManaPart().mana(prod);
    }

    /** Moxgate: every mana ability of {@code card} makes mana that can't be spent on generic costs (CantPayGenericCosts). */
    private static boolean moxMakesNoGenericMana(final Card card) {
        boolean any = false;
        for (final SpellAbility root : card.getManaAbilities()) {
            final SpellAbility ability = moxProducer(root);
            final AbilityManaPart mp = ability == null ? null : ability.getManaPart();
            if (mp == null || mp.meetsManaShardRestrictions(ManaCostShard.GENERIC, (byte) 0)) {
                return false;
            }
            any = true;
        }
        return any;
    }

    private static int moxProducibleColorCount(final Card card) {
        byte mask = 0;
        for (final SpellAbility root : card.getManaAbilities()) {
            final SpellAbility ability = moxProducer(root);
            final AbilityManaPart mp = ability == null ? null : ability.getManaPart();
            if (mp == null) {
                continue;
            }
            for (final byte color : MagicColor.WUBRG) {
                if (mp.canProduce(MagicColor.toShortString(color), ability)) {
                    mask |= color;
                }
            }
        }
        return Integer.bitCount(mask & 0xFF);
    }

    private static void sortManaAbilities(final Multimap<ManaCostShard, SpellAbility> sourcesForShards, final ListMultimap<Integer, SpellAbility> manaAbilityMap, final SpellAbility sa, final ManaCostBeingPaid cost) {
        final Map<Card, Integer> manaCardMap = Maps.newHashMap();
        final List<Card> orderedCards = Lists.newArrayList();

        for (final ManaCostShard shard : sourcesForShards.keySet()) {
            for (SpellAbility ability : sourcesForShards.get(shard)) {
                final Card hostCard = ability.getHostCard();
                if (!manaCardMap.containsKey(hostCard)) {
                    // TODO +1 when reserved
                    manaCardMap.put(hostCard, scoreManaProducingCard(hostCard));
                    orderedCards.add(hostCard);
                }
            }
        }

        // lower value means better choice
        // Moxgate: an exact tie spends the card that makes fewer colors first, so a narrow source
        // goes before a flexible one (br-20260903-autotap-spends-narrow-source). Savai Triome (three
        // clean abilities) and Battlefield Forge ({C} plus a painful {R}/{W}) both score 9, and the
        // stable sort then kept Forge, gathered last, while the Triome was spent.
        // moxgate 0016 (br-20261122-ygpr7h): a source whose mana can't pay generic (Jegantha) is spent on the coloured
        // pips FIRST. It can do nothing else, and lands that took those pips were the generic payers the cost needed.
        final Set<Card> noGenericMana = orderedCards.stream().filter(ComputerUtilMana::moxMakesNoGenericMana).collect(Collectors.toSet());
        orderedCards.sort(Comparator.comparingInt((Card c) -> noGenericMana.contains(c) ? 0 : 1)
                .thenComparingInt((Card c) -> manaCardMap.get(c))
                .thenComparingInt(ComputerUtilMana::moxProducibleColorCount));

        if (DEBUG_MANA_PAYMENT) {
            System.out.print("Ordered Cards: " + orderedCards.size());
            for (Card card : orderedCards) {
                System.out.print(card.getName() + ", ");
            }
            System.out.println();
        }

        List<Integer> colorsMostCommon;
        if (sourcesForShards.keySet().stream().anyMatch(ManaCostShard::isGeneric)) {
            // early tempo is more important so we only look at hand here
            CardCollection hand = new CardCollection(sa.getActivatingPlayer().getCardsIn(ZoneType.Hand));
            hand.remove(sa.getHostCard());
            AiDeckStatistics stats = AiDeckStatistics.fromCards(hand);
            Integer[] orderedColorsIdx = {0, 1, 2, 3, 4};
            // order common colors to the front, increases chance AI can play a second spell after
            colorsMostCommon = Arrays.stream(orderedColorsIdx).sorted(Comparator.comparingInt(o -> stats.maxPips[(int) o]).reversed())
                    .filter(idx -> stats.maxPips[idx] > 0)
                    .map(idx -> (int) MagicColor.WUBRG[idx])
                    .collect(Collectors.toList());
        } else {
            colorsMostCommon = null;
        }

        // Filter abilities need another source to pay for them, so they're the worse pick
        // while ordinary sources can cover the cost on their own. Once they can't, the filters have to be
        // activated first, while there are still sources left to pay for them. A filter land's own colorless
        // mana doesn't count, since tapping the land for it uses up the filter.
        final int freeMana = orderedCards.stream().map(ComputerUtilMana::getAIPlayableMana)
                .filter(abilities -> abilities.stream().noneMatch(m -> getManaToActivate(m) > 0))
                .mapToInt(abilities -> abilities.stream().mapToInt(m -> m.amountOfManaGenerated(true)).max().orElse(0)).sum();
        final boolean filtersFirst = freeMana < cost.getConvertedManaCost();

        for (final ManaCostShard shard : sourcesForShards.keySet()) {
            final Collection<SpellAbility> abilities = sourcesForShards.get(shard);
            final List<SpellAbility> newAbilities = new ArrayList<>(abilities);

            if (DEBUG_MANA_PAYMENT) {
                System.out.println("Unsorted Abilities: " + newAbilities);
            }

            newAbilities.sort((ability1, ability2) -> {
                int preOrder = orderedCards.indexOf(ability1.getHostCard()) - orderedCards.indexOf(ability2.getHostCard());
                boolean checkFurther = false;

                if (preOrder != 0) {
                    // on identical score (most likely basics) try keep access to more colors longer
                    if (shard.isGeneric() && manaCardMap.get(ability1.getHostCard()).equals(manaCardMap.get(ability2.getHostCard()))) {
                        for (Integer col : colorsMostCommon) {
                            boolean fromCommonColorSource1 = manaAbilityMap.get(col).stream().anyMatch(ma -> ma.getHostCard().equals(ability1.getHostCard()));
                            boolean fromCommonColorSource2 = manaAbilityMap.get(col).stream().anyMatch(ma -> ma.getHostCard().equals(ability2.getHostCard()));
                            if (fromCommonColorSource1 && !fromCommonColorSource2) {
                                return 1;
                            }
                            if (!fromCommonColorSource1 && fromCommonColorSource2) {
                                return -1;
                            }
                        }
                        // prefer to spend color
                        checkFurther = shard.isOr2Generic();
                    }
                    if (!checkFurther) {
                        // sources were previously sorted, so add their index to connect those values to some degree
                        // This has been disabled because it makes the AI more likely to sacrifice lands than use creatures for mana
                        // preOrder += abilities.indexOf(ability1) - abilities.indexOf(ability2);
                        return preOrder;
                    }
                }

                // Mana abilities on the same card
                //
                // Moxgate: was `ability.getManaPart().mana(ability).contains(shardMana)` on both
                // lines. `mana()` returns the literal string "Any" for an any-color producer, and
                // "Any" contains no color letter, so an ability that can make EVERY color was
                // scored as unable to pay ANY colored shard -- the exact inversion of the truth.
                //
                // Takes the SHARD, not its short string, because the short string cannot express
                // "generic": ManaCostShard.GENERIC's is literally "1". See moxCanProduceShard.
                boolean payWithAb1 = moxCanProduceShard(ability1, shard);
                boolean payWithAb2 = moxCanProduceShard(ability2, shard);

                if (payWithAb1 && !payWithAb2) {
                    return -1;
                } else if (payWithAb2 && !payWithAb1) {
                    return 1;
                } else if (checkFurther) {
                    return preOrder;
                }

                // Moxgate: these two abilities are on the SAME card and each one taps it, so at
                // most one of them will ever be used. Choosing between them is choosing how much
                // mana this permanent yields, and the larger is never worse: the surplus floats
                // and pays other pips. Ordering them by anything else (the old
                // `compareTo` fallthrough) silently threw that mana away.
                //
                // Reached only when the color test above could not separate them, so this cannot
                // trade a payable color for a bigger pile.
                //
                // Safe against restricted mana ("spend this only on instants and sorceries"), but
                // NOT for the reason this comment used to give. It claimed
                // canPayShardWithSpellAbility rejects such an ability "before it can reach this
                // comparator"; the call order is the other way round. This comparator runs inside
                // getSourcesForShards (payManaCost:679); the filter runs at chooseManaAbility:439,
                // reached later at :737, over the list this sort produced. So membership of the
                // sorted list never implies payability -- do not build a future tiebreak on that
                // belief. What makes it safe is that the list is only ever CONSUMED through that
                // filter, so a restricted ability sorted first is simply skipped.
                int moxAmt1 = moxAmountOfMana(ability1);
                int moxAmt2 = moxAmountOfMana(ability2);
                if (moxAmt1 != moxAmt2) {
                    return Integer.compare(moxAmt2, moxAmt1); // more mana first
                }

                // Moxgate: DO NOT add an explicit "prefer the mode without a drawback" tiebreak
                // here keyed on `getSubAbility() != null`. It was tried on 2026-08-27 while fixing
                // br-20260827-auto-pay-pays-life-for-generic and reverted in review, because the
                // field is not a drawback test and Glittering Stockpile inverts it:
                //
                //     A:AB$ Mana | Cost$ T | Produced$ R | SubAbility$ DBPutCounter   <- BENEFIT
                //     A:AB$ Mana | Cost$ T Sac<1/CARDNAME> | Produced$ Any | Amount$ X
                //
                // The sub-carrying ability is the harmless tap; the one WITHOUT a sub sacrifices
                // the card. At exactly one stash counter the amounts tie, so such a tiebreak fires
                // and auto-pay eats the Stockpile to make a mana it could have had by tapping.
                // Upstream knows the field is not the test -- see the `// TODO: check for good
                // drawbacks (gainLife)` beside chkDrawbackWithSubs below.
                //
                // The painland case that motivated it does not need one: compareTo's
                // calculateScoreForManaAbility already scores the painful mode far higher (+7 vs
                // +2 on Caves of Koilos) and scores Stockpile's sacrifice mode higher still. If a
                // future report does need pain ranked explicitly, key it off
                // SpellApiToAi.Converter.get(sub).chkDrawbackWithSubs(...).willingToPlay(), the
                // oracle this file already uses twice, never off the field's presence.
                return ability1.compareTo(ability2);
            });

            // stable partition: filter abilities to the back (or the front when they're needed)
            final List<SpellAbility> filters = new ArrayList<>();
            newAbilities.removeIf(m -> getManaToActivate(m) > 0 && filters.add(m));
            newAbilities.addAll(filtersFirst ? 0 : newAbilities.size(), filters);

            if (DEBUG_MANA_PAYMENT) {
                System.out.println("Sorted Abilities: " + newAbilities);
            }

            sourcesForShards.replaceValues(shard, newAbilities);

            // Sort the first N abilities so that the preferred shard is selected, e.g. Adamant
            String manaPref = sa.getParamOrDefault("AIManaPref", "");
            if (manaPref.isEmpty() && sa.getHostCard() != null && sa.getHostCard().hasSVar("AIManaPref")) {
                manaPref = sa.getHostCard().getSVar("AIManaPref");
            }

            if (!manaPref.isEmpty()) {
                final String[] prefShardInfo = manaPref.split(":");
                final String preferredShard = prefShardInfo[0];
                final int preferredShardAmount = prefShardInfo.length > 1 ? Integer.parseInt(prefShardInfo[1]) : 3;

                if (!preferredShard.isEmpty()) {
                    final List<SpellAbility> prefSortedAbilities = new ArrayList<>(newAbilities);
                    final List<SpellAbility> otherSortedAbilities = new ArrayList<>(newAbilities);

                    prefSortedAbilities.sort((ability1, ability2) -> {
                        if (moxMade(ability1).contains(preferredShard))
                            return -1;
                        else if (moxMade(ability2).contains(preferredShard))
                            return 1;

                        return 0;
                    });
                    otherSortedAbilities.sort((ability1, ability2) -> {
                        if (moxMade(ability1).contains(preferredShard))
                            return 1;
                        else if (moxMade(ability2).contains(preferredShard))
                            return -1;

                        return 0;
                    });

                    final List<SpellAbility> finalAbilities = new ArrayList<>();
                    for (int i = 0; i < preferredShardAmount && i < prefSortedAbilities.size(); i++) {
                        finalAbilities.add(prefSortedAbilities.get(i));
                    }
                    for (SpellAbility ab : otherSortedAbilities) {
                        if (!finalAbilities.contains(ab))
                            finalAbilities.add(ab);
                    }

                    sourcesForShards.replaceValues(shard, finalAbilities);
                }
            }
        }
    }

    public static SpellAbility chooseManaAbility(ManaCostBeingPaid cost, SpellAbility sa, Player ai, ManaCostShard toPay,
            Collection<SpellAbility> maList, boolean checkCosts) {
        Card saHost = sa.getHostCard();

        // CastTotalManaSpent (AIPreference:ManaFrom$Type or AIManaPref$ Type)
        String manaSourceType = "";
        if (saHost.hasSVar("AIPreference")) {
            String condition = saHost.getSVar("AIPreference");
            if (condition.startsWith("ManaFrom")) {
                manaSourceType = TextUtil.split(condition, '$')[1];
            }
        } else if (sa.hasParam("AIManaPref")) {
            manaSourceType = sa.getParam("AIManaPref");
        }
        if (manaSourceType != "") {
            List<SpellAbility> filteredList = Lists.newArrayList(maList);
            switch (manaSourceType) {
                case "Snow":
                    filteredList.sort((ab1, ab2) -> ab1.getHostCard() != null && ab1.getHostCard().isSnow()
                            && ab2.getHostCard() != null && !ab2.getHostCard().isSnow() ? -1 : 1);
                    maList = filteredList;
                    break;
                case "Treasure":
                    // Try to spend only one Treasure if possible
                    filteredList.sort((ab1, ab2) -> ab1.getHostCard() != null && ab1.getHostCard().getType().hasSubtype("Treasure")
                            && ab2.getHostCard() != null && !ab2.getHostCard().getType().hasSubtype("Treasure") ? -1 : 1);
                    SpellAbility first = filteredList.get(0);
                    if (first.getHostCard() != null && first.getHostCard().getType().hasSubtype("Treasure")) {
                        maList.remove(first);
                        List<SpellAbility> updatedList = Lists.newArrayList();
                        updatedList.add(first);
                        updatedList.addAll(maList);
                        maList = updatedList;
                    }
                    break;
                case "TreasureMax":
                    // Ok to spend as many Treasures as possible
                    filteredList.sort((ab1, ab2) -> ab1.getHostCard() != null && ab1.getHostCard().getType().hasSubtype("Treasure")
                            && ab2.getHostCard() != null && !ab2.getHostCard().getType().hasSubtype("Treasure") ? -1 : 1);
                    maList = filteredList;
                    break;
                case "NotSameCard":
                    String hostName = sa.getHostCard().getName();
                    maList = filteredList.stream()
                            .filter(saPay -> !saPay.getHostCard().getName().equals(hostName))
                            .collect(Collectors.toList());
                    break;
                default:
                    break;
            }
        }

        for (final SpellAbility ma : maList) {
            // moxgate 0016 part 7 (br-20261101-hkn71p): an X-priced source (Bottomless Vault) reads as "wrong gamestate for
            // variable amount" below, and its counter cost as removing zero counters, until X is the most it can pay.
            final SpellAbility xRoot0 = ma.getRootAbility();
            final Integer priorX0 = xRoot0.getXManaCostPaid();
            final Integer maxX0 = moxMaxXOfCost(ma, ai);
            if (maxX0 != null) {
                xRoot0.setXManaCostPaid(maxX0);
            }
            try {
            // this rarely seems like a good idea
            // Moxgate: ...except for a repeatable tapXType source (Urza paying his own {5}): it does not tap itself,
            // so it is not spent by paying for its own ability, and the rules let it.
            if (ma.getHostCard() == saHost && !moxRepeatableTapTypeSource(ma)) {
                continue;
            }

            if (ma.getPayCosts().hasTapCost() && AiCardMemory.isRememberedCard(ai, ma.getHostCard(), MemorySet.PAYS_TAP_COST)) {
                continue;
            }

            final SpellAbility producerLink = moxProducer(ma);
            final SpellAbility amountLink = producerLink == null ? ma : producerLink;
            int amount = amountLink.hasParam("Amount") ? AbilityUtils.calculateAmount(ma.getHostCard(), amountLink.getParam("Amount"), amountLink) : 1;
            if (amount <= 0) {
                // wrong gamestate for variable amount
                continue;
            }

            if (sa.getApi() == ApiType.Animate) {
                // For abilities like Genju of the Cedars, make sure that we're not activating the aura ability by tapping the enchanted card for mana
                if (saHost.isAura() && "Enchanted".equals(sa.getParam("Defined"))
                        && ma.getHostCard() == saHost.getEnchantingCard()
                        && ma.getPayCosts().hasTapCost()) {
                    continue;
                }

                // If a manland was previously animated this turn, do not tap it to animate another manland
                if (saHost.isLand() && ma.getHostCard().isLand()
                        && ai.getController().isAI()
                        && AnimateAi.isAnimatedThisTurn(ai, ma.getHostCard())) {
                    continue;
                }
            } else if (sa.getApi() == ApiType.Pump) {
                if ((saHost.isInstant() || saHost.isSorcery())
                        && ma.getHostCard().isCreature()
                        && ai.getController().isAI()
                        && ma.getPayCosts().hasTapCost()
                        && sa.getTargets().getTargetCards().contains(ma.getHostCard())) {
                    // do not activate pump instants/sorceries targeting creatures by tapping targeted
                    // creatures for mana (for example, Servant of the Conduit)
                    continue;
                }
            } else if (sa.getApi() == ApiType.Attach
                    && "AvoidPayingWithAttachTarget".equals(saHost.getSVar("AIPaymentPreference"))) {
                // For cards like Genju of the Cedars, make sure we're not attaching to the same land that will
                // be tapped to pay its own cost if there's another untapped land like that available
                if (ma.getHostCard().equals(sa.getTargetCard())) {
                    if (CardLists.count(ai.getCardsIn(ZoneType.Battlefield), CardPredicates.nameEquals(ma.getHostCard().getName()).and(CardPredicates.UNTAPPED)) > 1) {
                        continue;
                    }
                }
            }

            SpellAbility paymentChoice = ma;

            // Exception: when paying generic mana with Cavern of Souls, prefer the colored mana producing ability
            // to attempt to make the spell uncounterable when possible.
            if (ComputerUtilAbility.getAbilitySourceName(ma).equals("Cavern of Souls")
                    && saHost.getType().hasCreatureType(ma.getHostCard().getChosenType())) {
                if (toPay == ManaCostShard.COLORLESS && cost.getUnpaidShards().contains(ManaCostShard.GENERIC)) {
                    // Deprioritize Cavern of Souls, try to pay generic mana with it instead to use the NoCounter ability
                    continue;
                } else if (toPay == ManaCostShard.GENERIC || toPay == ManaCostShard.X) {
                    for (SpellAbility ab : maList) {
                        if (ab.isManaAbility() && ab.getManaPart() != null && ab.getManaPart().isAnyMana() && ab.hasParam("AddsNoCounter")) {
                            if (!ab.getHostCard().isTapped()) {
                                paymentChoice = ab;
                                break;
                            }
                        }
                    }
                }
            }

            if (!canPayShardWithSpellAbility(toPay, ai, paymentChoice, sa, cost, checkCosts, cost.getXManaCostPaidByColor())) {
                continue;
            }

            // a mana ability that sacrifices something (Phyrexian Tower, Ashnod's Altar) is only worth it for a spell
            // that is worth more than what it costs; this check reserves nothing, so it comes before the next ones
            if (!ManaSacrifice.worthIt(ai, ma, sa)) {
                continue;
            }

            // these should come last since they reserve the paying cards
            // (this means if a mana ability has both parts it doesn't currently undo reservations if the second part fails)
            if (!ComputerUtilCost.checkForManaSacrificeCost(ai, ma.getPayCosts(), ma, ma.isTrigger())) {
                continue;
            }
            if (!ComputerUtilCost.checkTapTypeCost(ai, ma.getPayCosts(), ma.getHostCard(), sa, AiCardMemory.getMemorySet(ai, MemorySet.PAYS_TAP_COST))) {
                continue;
            }

            return paymentChoice;
            } finally {
                if (maxX0 != null) {
                    xRoot0.setXManaCostPaid(priorX0);
                }
            }
        }
        return null;
    }

    public static String predictMana(SpellAbility saPayment, Player ai, ManaCostShard toPay) {
        return predictMana(saPayment, ai, toPay, null);
    }

    /**
     * moxgate 0016 (Forge Truth, br-20261017-available-mana-caged-sun): {@link #predictMana(SpellAbility, Player,
     * ManaCostShard)} for a caller that already knows what one activation makes. {@code madeMana} (mana-string
     * form: "U", "W W", "B G"; null = what the ability itself generates) is what the engine's produce-mana
     * replacements and the mana TRIGGERS then act on, so an any-colour or combo source can be asked per colour
     * ("what do I really get if this land is tapped for U?"). The answer is the mana string the engine would add:
     * replaced by Contamination / Mana Reflection-style effects, plus the mana a TapsForMana or ManaAdded
     * trigger adds (Nissa, Caged Sun, Mirari's Wake).
     */
    public static String predictMana(SpellAbility saPayment, Player ai, ManaCostShard toPay, String madeMana) {
        return predictMana(saPayment, ai, toPay, madeMana, null);
    }

    /**
     * moxgate 0016 part 7 (br-20261102-f2wodw Utopia Sprawl, br-20261101-hkn71p Bottomless Vault):
     * {@link #predictMana(SpellAbility, Player, ManaCostShard, String)} for a solver that knows the cost it is paying.
     * Two things stock never predicted:
     * <ul>
     * <li>a trigger that adds mana of a CHOICE (Fertile Ground "Any", Dawn's Reflection "Combo Any", Utopia Sprawl
     * "Chosen"): each added unit becomes ONE concrete colour, the first its option list offers that the unpaid
     * {@code cost} still needs (units already chosen are paid into a copy of {@code cost}, so a two-unit
     * "any combination" covers {W}{U}, not {W}{W}), else one {@code toPay} accepts, else the first option. With a
     * null {@code cost} the units are chosen against {@code toPay} alone.</li>
     * <li>an X-priced source ({@code Cost$ T SubCounter<X/STORAGE>}, {@code Amount$ X}, Count$xPaid): X is the most the
     * cost can pay, so Bottomless Vault with four counters predicts {B}{B}{B}{B}. A caller that names what the
     * ability makes ({@code madeMana}) keeps its own answer.</li>
     * </ul>
     */
    public static String predictMana(SpellAbility saPayment, Player ai, ManaCostShard toPay, String madeMana,
                                     ManaCostBeingPaid cost) {
        final SpellAbility root = saPayment.getRootAbility();
        final Integer maxX = madeMana == null ? moxMaxXOfCost(saPayment, ai) : null;
        final Integer priorX = root.getXManaCostPaid();
        if (maxX != null) {
            root.setXManaCostPaid(maxX);
        }
        try {
            return predictManaImpl(saPayment, ai, toPay, madeMana, cost);
        } finally {
            if (maxX != null) {
                root.setXManaCostPaid(priorX);
            }
        }
    }

    /**
     * moxgate 0016: what {@link #predictMana} says one activation of {@code ma} makes, one entry per unit: a number token n is n
     * "C" units, a colour token itself ("Any" stays unresolved). {@code produced} is what the activation makes for an any-colour or
     * combo source asked per colour (the 4-argument predictMana), null for the 3-argument form. The one place the token grammar is read:
     * the zero-waste pass's unit count, ManaPlanner.replacementMultiplier and ManaPlanner.surplusAfter.
     */
    public static List<String> predictedUnits(final SpellAbility ma, final Player seat, final String produced) {
        final String predicted = produced == null ? predictMana(ma, seat, ManaCostShard.GENERIC)
                : predictMana(ma, seat, ManaCostShard.GENERIC, produced);
        final List<String> units = new ArrayList<>();
        for (final String t : predicted.trim().split("\\s+")) {
            if (units.size() >= EngineLimits.MANA_PER_ACTIVATION) {
                break; // moxgate 0016 (engine limits 0141): one activation is at most the limit
            }
            if (StringUtils.isNumeric(t)) {
                units.addAll(Collections.nCopies(Math.min(EngineLimits.parseSaturating(t),
                        EngineLimits.MANA_PER_ACTIVATION - units.size()), "C"));
            } else if (!t.isEmpty()) {
                units.add(t);
            }
        }
        return units;
    }

    /**
     * moxgate 0016 (engine limits 0141): {@link #predictedUnits} as COUNTS, one entry per distinct token in first-seen order and the units it
     * stands for ({@code "5"} is five "C"), so a reader that does not need the units one by one (ManaPlanner's
     * multiplier probe) allocates the same whatever the activation makes. Totals saturate.
     */
    public static Map<String, Integer> predictedUnitCounts(final SpellAbility ma, final Player seat, final String produced) {
        final String predicted = produced == null ? predictMana(ma, seat, ManaCostShard.GENERIC)
                : predictMana(ma, seat, ManaCostShard.GENERIC, produced);
        final Map<String, Integer> counts = new LinkedHashMap<>();
        EngineLimits.forEachRun(predicted, (t, run) -> {
            if (StringUtils.isNumeric(t)) {
                counts.merge("C", EngineLimits.saturatingTimes(EngineLimits.parseSaturating(t), run), EngineLimits::saturatingPlus);
            } else {
                counts.merge(t, run, EngineLimits::saturatingPlus);
            }
        });
        return counts;
    }

    /** The units {@link #predictedUnits} would list, counted. */
    public static int predictedUnitTotal(final SpellAbility ma, final Player seat, final String produced) {
        int total = 0;
        for (final int n : predictedUnitCounts(ma, seat, produced).values()) {
            total = EngineLimits.saturatingPlus(total, n);
        }
        return total;
    }

    private static String predictManaImpl(SpellAbility saPayment, Player ai, ManaCostShard toPay, String madeMana,
                                          ManaCostBeingPaid cost) {
        StringBuilder manaProduced = new StringBuilder(predictManaReplacement(saPayment, ai, toPay, madeMana));
        String originalProduced = manaProduced.toString();

        if (originalProduced.isEmpty()) {
            return originalProduced;
        }

        // Run triggers like Nissa
        ManaCostBeingPaid sim = null; // a copy of the cost the trigger units are chosen against, made on first need
        for (SpellAbility trSA : moxManaTriggerAbilities(saPayment, ai, originalProduced)) {
            if (ApiType.Mana.equals(trSA.getApi())) {
                for (final List<String> options : moxTriggerUnits(trSA)) {
                    String unit = options.get(0);
                    if (options.size() > 1) {
                        if (cost == null) {
                            // No cost to choose against (a forecast for a display or the planner): the unit stays the
                            // unresolved "Any" stock appended, which every such reader already treats as unknown.
                            manaProduced.append(" Any");
                            continue;
                        }
                        if (sim == null) {
                            sim = new ManaCostBeingPaid(cost);
                            payMultipleMana(sim, originalProduced, ai);
                        }
                        unit = moxPickTriggerUnit(options, toPay, sim, ai);
                    }
                    manaProduced.append(" ").append(unit);
                }
            } else if (ApiType.ManaReflected.equals(trSA.getApi())) {
                final String colorOrType = trSA.getParamOrDefault("ColorOrType", "Color");
                // currently Color or Type, Type is colors + colorless
                final String reflectProperty = trSA.getParam("ReflectProperty");

                if (reflectProperty.equals("Produced") && !originalProduced.isEmpty()) {
                    // check if a colorless shard can be paid from the trigger
                    if (toPay.equals(ManaCostShard.COLORLESS) && colorOrType.equals("Type") && originalProduced.contains("C")) {
                        manaProduced.append(" " + "C");
                    } else if (originalProduced.length() == 1) {
                        // if length is only one, and it either is equal C == Type
                        if (colorOrType.equals("Type") || !originalProduced.equals("C")) {
                            manaProduced.append(" ").append(originalProduced);
                        }
                    } else {
                        // should it look for other shards too?
                        boolean found = false;
                        for (String s : originalProduced.split(" ")) {
                            if (colorOrType.equals("Type") || !s.equals("C") && toPay.canBePaidWithManaOfColor(MagicColor.fromName(s))) {
                                found = true;
                                manaProduced.append(" ").append(s);
                                break;
                            }
                        }
                        // no good mana found? just add the first generated color
                        if (!found) {
                            for (String s : originalProduced.split(" ")) {
                                if (colorOrType.equals("Type") || !s.equals("C")) {
                                    manaProduced.append(" ").append(s);
                                    break;
                                }
                            }
                        }
                    }
                }
            }
        }
        // moxgate 0016 (engine limits 0141): the triggers add up on top of the replacement's own result; the whole forecast is one activation
        return EngineLimits.mana(manaProduced.toString());
    }

    // no color is chosen yet for combination mana, so "Combo W U" would count as three mana for ManaAmount
    private static String manaForReplacementCheck(String produced, SpellAbility ma) {
        return produced.startsWith("Combo ") ? StringUtils.repeat("C", " ", ma.amountOfManaGenerated(false)) : produced;
    }

    /**
     * moxgate 0016 part 7: the abilities of the active TapsForMana and ManaAdded triggers that would run when
     * {@code saPayment} makes {@code produced} (Nissa, Caged Sun, Mirari's Wake, Utopia Sprawl, Wild Growth).
     * One lookup for the amount prediction and for the colour map, so the two can never disagree.
     */
    private static List<SpellAbility> moxManaTriggerAbilities(final SpellAbility saPayment, final Player ai,
                                                              final String produced) {
        final Map<AbilityKey, Object> runParams = AbilityKey.mapFromCard(saPayment.getHostCard());
        runParams.put(AbilityKey.Activator, ai); // assuming AI would only ever gives itself mana
        runParams.put(AbilityKey.Player, ai);    // moxgate 0016: ManaAdded triggers ("Player$ You") read it
        runParams.put(AbilityKey.AbilityMana, saPayment);
        runParams.put(AbilityKey.Produced, produced);
        final List<Trigger> manaTriggers = new ArrayList<>(ai.getGame().getTriggerHandler().getActiveTrigger(TriggerType.TapsForMana, runParams));
        // moxgate 0016: Caged Sun's "whenever a land's ability causes you to add mana of the chosen colour" is a
        // ManaAdded trigger, which stock never predicted (the AI under-counted it, and the readout showed 2 for 2 lands).
        manaTriggers.addAll(ai.getGame().getTriggerHandler().getActiveTrigger(TriggerType.ManaAdded, runParams));
        final List<SpellAbility> out = new ArrayList<>(manaTriggers.size());
        for (final Trigger tr : manaTriggers) {
            final SpellAbility trSA = tr.ensureAbility();
            if (trSA != null) {
                out.add(trSA);
            }
        }
        return out;
    }

    /**
     * moxgate 0016 part 7: the units of mana one run of a trigger's {@code DB$ Mana} adds, each as the list of colours
     * it can be (a single entry for a fixed colour or {@code Chosen}; several for {@code Any} and {@code Combo ...}).
     * Empty when the trigger adds nothing the cost model can spend (no chosen colour yet, a Special producer).
     */
    private static List<List<String>> moxTriggerUnits(final SpellAbility trSA) {
        final List<List<String>> units = new ArrayList<>();
        final AbilityManaPart mp = trSA.getManaPart();
        if (mp == null || mp.isSpecialMana()) {
            return units;
        }
        final int amount = EngineLimits.mana(
                AbilityUtils.calculateAmount(trSA.getHostCard(), trSA.getParamOrDefault("Amount", "1"), trSA));
        if (amount <= 0) {
            return units;
        }
        final List<String> options = new ArrayList<>();
        if (mp.isComboMana() || mp.isAnyMana()) {
            for (final String t : (mp.isAnyMana() ? "W U B R G" : mp.getComboColors(trSA)).trim().split("\\s+")) {
                if (!t.isEmpty() && ManaAtom.fromName(t) != 0) {
                    options.add(t);
                }
            }
            if (!options.isEmpty()) {
                for (int i = 0; i < amount; i++) {
                    units.add(options);
                }
            }
            return units;
        }
        for (int i = 0; i < amount; i++) {
            for (final String t : mp.mana(trSA).trim().split("\\s+")) {
                if (!t.isEmpty() && ManaAtom.fromName(t) != 0) {
                    units.add(Collections.singletonList(t));
                }
            }
        }
        return units;
    }

    /** moxgate 0016 part 7: the colour one choice unit (Fertile Ground, Dawn's Reflection) is predicted as; see
     *  {@link #predictMana(SpellAbility, Player, ManaCostShard, String, ManaCostBeingPaid)}. */
    private static String moxPickTriggerUnit(final List<String> options, final ManaCostShard toPay,
                                             final ManaCostBeingPaid sim, final Player ai) {
        if (sim != null) {
            for (final String o : options) {
                if (sim.needsColor(ManaAtom.fromName(o), ai.getManaPool())) {
                    payMultipleMana(sim, o, ai);
                    return o;
                }
            }
        }
        for (final String o : options) {
            if (toPay != null && toPay.canBePaidWithManaOfColor(ManaAtom.fromName(o))) {
                return o;
            }
        }
        return options.get(0);
    }

    /** moxgate 0016 part 7: the colours the active mana triggers add on top of what {@code ma} itself makes, as
     *  colour masks. Utopia Sprawl makes a Forest a black source, Fertile Ground an any-colour one. */
    private static List<Byte> moxTriggerAddedColors(final SpellAbility root, final Player ai) {
        final SpellAbility ma = moxProducer(root);
        final AbilityManaPart mp = ma == null ? null : ma.getManaPart();
        if (mp == null || mp.isSpecialMana()) {
            return Collections.emptyList();
        }
        final List<Byte> out = new ArrayList<>(2);
        for (final SpellAbility trSA : moxManaTriggerAbilities(ma, ai, mp.getOrigProduced())) {
            if (!ApiType.Mana.equals(trSA.getApi())) {
                continue;
            }
            for (final List<String> options : moxTriggerUnits(trSA)) {
                for (final String o : options) {
                    final byte c = ManaAtom.fromName(o);
                    if (c != 0 && !out.contains(c)) {
                        out.add(c);
                    }
                }
            }
        }
        return out;
    }

    /**
     * moxgate 0016 part 7: the most X a mana ability's own cost can pay, for an X-priced source
     * ({@code Cost$ T SubCounter<X/STORAGE>}: Bottomless Vault, the Mana Batteries, Haruspex), else null. The solver's
     * test pass never announces X, so stock read X = 0 and such a source made nothing.
     */
    private static Integer moxMaxXOfCost(final SpellAbility ma, final Player ai) {
        final Cost cost = ma.getPayCosts();
        if (cost == null) {
            return null;
        }
        Integer max = null;
        for (final CostPart part : cost.getCostParts()) {
            if (!"X".equals(part.getAmount())) {
                continue;
            }
            final Integer m = part.getMaxAmountX(ma, ai, false);
            if (m != null) {
                max = max == null ? m : Math.min(max, m);
            }
        }
        return max;
    }

    /**
     * moxgate 0016 part 7: the X a REAL payment announces for an X-priced mana ability: the smallest X whose
     * prediction covers the unpaid cost, else the most the cost can pay. The AI cost decision removes exactly
     * {@code Count$xPaid} counters, so an X left unset removed none and made nothing.
     */
    private static int moxXToAnnounce(final SpellAbility ma, final Player ai, final ManaCostShard toPay,
                                      final ManaCostBeingPaid cost, final int maxX) {
        final SpellAbility root = ma.getRootAbility();
        final Integer priorX = root.getXManaCostPaid();
        try {
            // Only units the unpaid cost can use count: a {B}-only source on {B}{B}{G} is worth two, not three, and a
            // storage counter removed for mana nothing needs is gone for good. X is the smallest one that reaches the
            // most this source can usefully make.
            final int best = moxUsableUnits(ma, ai, toPay, cost, maxX);
            if (best <= 0) {
                return 0;
            }
            for (int x = 0; x < maxX; x++) { // 0 counts: Kyren Toy makes X + 1
                if (moxUsableUnits(ma, ai, toPay, cost, x) >= best) {
                    return x;
                }
            }
            return maxX;
        } finally {
            root.setXManaCostPaid(priorX);
        }
    }

    // How many of the units {@code ma} makes at X = {@code x} the unpaid {@code cost} can take (its colour shards of that
    // colour, then its generic): paid into a copy of the cost the way payMultipleMana reads a prediction.
    private static int moxUsableUnits(final SpellAbility ma, final Player ai, final ManaCostShard toPay,
                                      final ManaCostBeingPaid cost, final int x) {
        ma.getRootAbility().setXManaCostPaid(x);
        final String made = predictManaImpl(ma, ai, toPay, null, cost).trim();
        if (made.isEmpty()) {
            return 0;
        }
        final String unused = payMultipleMana(new ManaCostBeingPaid(cost), made, ai);
        return EngineLimits.tokenCount(made) - (unused == null ? 0 : EngineLimits.tokenCount(unused));
    }

    private static String predictManaReplacement(SpellAbility saPayment, Player ai, ManaCostShard toPay, String produced) {
        Card hostCard = saPayment.getHostCard();
        Game game = hostCard.getGame();
        String manaProduced = produced != null ? produced
                : toPay.isSnow() && hostCard.isSnow() ? "S" : GameActionUtil.generatedTotalMana(saPayment);

        final Map<AbilityKey, Object> repParams = AbilityKey.mapFromAffected(hostCard);
        repParams.put(AbilityKey.Mana, manaForReplacementCheck(manaProduced, saPayment));
        repParams.put(AbilityKey.Activator, ai);
        repParams.put(AbilityKey.AbilityMana, saPayment); // RootAbility

        // TODO Damping Sphere might replace later?

        // add flags to replacementEffects to filter better?
        List<ReplacementEffect> reList = game.getReplacementHandler().getReplacementList(ReplacementType.ProduceMana, repParams, ReplacementLayer.Other);

        List<SpellAbility> replaceMana = Lists.newArrayList();
        List<SpellAbility> replaceType = Lists.newArrayList();
        List<SpellAbility> replaceAmount = Lists.newArrayList(); // currently only multi

        // try to guess the color the mana gets replaced to
        for (ReplacementEffect re : reList) {
            SpellAbility o = re.getOverridingAbility();

            if (o == null || o.getApi() != ApiType.ReplaceMana) {
                continue;
            }

            // this one does replace the amount too
            if (o.hasParam("ReplaceMana")) {
                replaceMana.add(o);
            } else if (o.hasParam("ReplaceType") || o.hasParam("ReplaceColor")) {
                // this one replaces the color/type
                // check if this one can be replaced into wanted mana shard
                replaceType.add(o);
            } else if (o.hasParam("ReplaceAmount")) {
                replaceAmount.add(o);
            }
        }

        // it is better to apply these ones first
        if (!replaceMana.isEmpty()) {
            for (SpellAbility saMana : replaceMana) {
                // one of then has to Any
                // one of then has to C
                // one of then has to B
                String m = saMana.getParam("ReplaceMana");
                if ("Any".equals(m)) {
                    byte rs = MagicColor.GREEN;
                    for (byte c : MagicColor.WUBRGC) {
                        if (toPay.canBePaidWithManaOfColor(c)) {
                            rs = c;
                            break;
                        }
                    }
                    manaProduced = MagicColor.toShortString(rs);
                } else {
                    manaProduced = m;
                }
            }
        }

        // then apply this one
        if (!replaceType.isEmpty()) {
            // iterate the TYPE/COLOR replacements the guard above checked -- this loop
            // iterated `replaceAmount` (typo), so ReplaceType/ReplaceColor predictions
            // never applied at all (br-20260830-hall-of-gemstone-chosen-color).
            for (SpellAbility saMana : replaceType) {
                Card card = saMana.getHostCard();
                if (saMana.hasParam("ReplaceType")) {
                    // replace color and colorless
                    String color = saMana.getParam("ReplaceType");
                    if ("Any".equals(color)) {
                        byte rs = MagicColor.GREEN;
                        for (byte c : MagicColor.WUBRGC) {
                            if (toPay.canBePaidWithManaOfColor(c)) {
                                rs = c;
                                break;
                            }
                        }
                        color = MagicColor.toShortString(rs);
                    }
                    for (byte c : MagicColor.WUBRGC) {
                        String s = MagicColor.toShortString(c);
                        manaProduced = manaProduced.replace(s, color);
                    }
                } else if (saMana.hasParam("ReplaceColor")) {
                    String color = saMana.getParam("ReplaceColor");
                    if ("Chosen".equals(color)) {
                        if (card.hasChosenColor()) {
                            color = MagicColor.toShortString(card.getChosenColor());
                        }
                    }
                    if (saMana.hasParam("ReplaceOnly")) {
                        manaProduced = manaProduced.replace(saMana.getParam("ReplaceOnly"), color);
                    } else {
                        for (byte c : MagicColor.WUBRG) {
                            String s = MagicColor.toShortString(c);
                            manaProduced = manaProduced.replace(s, color);
                        }
                    }
                }
            }
        }

        // then multiply if able
        if (!replaceAmount.isEmpty()) {
            int totalAmount = 1;
            for (SpellAbility saMana : replaceAmount) {
                // moxgate 0016 (engine limits 0141): saturating (thirty-three doublers are 2^33, which wraps an int to 0)
                totalAmount = EngineLimits.saturatingTimes(totalAmount, EngineLimits.parseSaturating(saMana.getParam("ReplaceAmount")));
            }
            manaProduced = EngineLimits.repeatMana(manaProduced, totalAmount);
        }

        return manaProduced;
    }

    // returns null if unpayable
    private static List<SpellAbility> payManaCost(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean test, boolean checkPlayable, boolean effect) {
        final SpellAbility priorPayingFor = MOX_PAYING_FOR.get();
        MOX_PAYING_FOR.set(sa);
        try {
            return withSolveScope(test, () -> payManaCostRouted(cost, sa, ai, test, checkPlayable, effect));
        } finally {
            MOX_PAYING_FOR.set(priorPayingFor);
        }
    }

    private static List<SpellAbility> payManaCostRouted(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean test, boolean checkPlayable, boolean effect) {
        // Moxgate (Forge Truth E1): inside ManaPlanner.complete the planner owns the payment and probes the
        // stock solver below through payManaCostPlain; everywhere else this is the unchanged stock method.
        if (ManaPlanner.takesOver()) {
            return ManaPlanner.run(cost, sa, ai, test, checkPlayable, effect);
        }
        return payManaCostPlain(cost, sa, ai, test, checkPlayable, effect);
    }

    // The stock solver behind the zero-waste pass. Package-private: ManaPlanner probes it.
    static List<SpellAbility> payManaCostPlain(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean test, boolean checkPlayable, boolean effect) {
        // Converge / Sunburst pay off the COLOURS spent, so a coloured source the cost "could do without" is the point of the
        // payment; the pass leaves those spells to the stock solver.
        // moxgate 0016 part 17: a HUMAN payer's pass only. The waste is the human's to see; an AI seat's own payment is not worth
        // the extra solves (isHumanPayer reads true inside the host's Auto, which swaps in a temporary AI controller).
        if (MOX_ZERO_WASTE.get() || !isHumanPayer(ai) || sa.isOffering() || sa.isEmerge() || sa.getHostCard().hasConverge()) {
            return payManaCostPlainCore(cost, sa, ai, test, checkPlayable, effect);
        }
        // Moxgate (br-20261103-uheti2): never tap a source the payment does not need. The stock solver pays the
        // coloured pips first, then each generic pip with the next-ranked source, so {2}{W}{W} with three Plains and a
        // Hedron Archive ({T}: Add {C}{C}) took Plains, Plains, Plains for W, W, {1} and then the Archive for the last
        // {1}, leaving {C} floating with every source tapped; Plains, Plains, Archive was exact. Only a source that
        // makes more than one mana can overpay, so the pass costs nothing on a board of plain lands: solve once, and
        // when that payment holds such a source, re-solve with each source whose mana the payment can do without
        // (the cost is still paid, with less mana made and no more harm to the payer) hidden from the solver.
        MOX_ZERO_WASTE.set(Boolean.TRUE);
        try {
            if (test) {
                final ManaCostBeingPaid pristine = new ManaCostBeingPaid(cost);
                final List<SpellAbility> base = moxSolve(cost, sa, ai, true, checkPlayable, effect);
                final List<SpellAbility> redundant = moxRedundantSources(pristine, base, sa, ai, checkPlayable, effect);
                if (redundant.isEmpty()) {
                    return base;
                }
                // The caller reads `cost` afterwards (ManaPlanner, getConvergeCount), so the pruned payment is solved
                // on the caller's own object, put back to where it started; the base solve's state returns with it
                // if the pruned solve unexpectedly fails.
                final ManaCostBeingPaid afterBase = new ManaCostBeingPaid(cost);
                cost.restoreFrom(pristine);
                final List<SpellAbility> pruned = avoiding(redundant,
                        () -> moxSolve(cost, sa, ai, true, checkPlayable, effect));
                if (pruned != null) {
                    return pruned;
                }
                cost.restoreFrom(afterBase);
                return base;
            }
            // A real payment pre-solves (a test pass) only when mana can be wasted: some untapped source makes more than one
            // mana, or the cost holds a {2/X} pip (one X source pays it whole, two off-colour ones pay it twice over). On a
            // board of plain lands and a cost without such a pip nothing can be wasted, so it is the single real solve.
            if (!moxMayWaste(ai, cost)) {
                return moxSolve(cost, sa, ai, false, checkPlayable, effect);
            }
            final ManaCostBeingPaid pristine = new ManaCostBeingPaid(cost);
            final List<SpellAbility> base = moxSolve(new ManaCostBeingPaid(pristine), sa, ai, true, checkPlayable, effect);
            final List<SpellAbility> redundant = moxRedundantSources(pristine, base, sa, ai, checkPlayable, effect);
            if (redundant.isEmpty()) {
                return moxSolve(cost, sa, ai, false, checkPlayable, effect);
            }
            // A hidden real solve can fail where the test one passed (a costed source the payer refuses): the pass must
            // never make a payable cost unpayable. The failed solve refunded its mana to the pool, which the retry
            // pays from first; the cost and the skip flag it touched go back to where they were.
            final boolean wasSkip = sa.isSkip();
            final ManaCostBeingPaid beforeReal = new ManaCostBeingPaid(cost);
            final List<SpellAbility> hiddenResult = avoiding(redundant, () -> moxSolve(cost, sa, ai, false, checkPlayable, effect));
            if (hiddenResult != null) {
                return hiddenResult;
            }
            cost.restoreFrom(beforeReal);
            sa.setSkip(wasSkip);
            return moxSolve(cost, sa, ai, false, checkPlayable, effect);
        } finally {
            MOX_ZERO_WASTE.set(Boolean.FALSE);
        }
    }

    /** moxgate 0016 part 17: the necessary condition for a payment to make more mana than the cost needs. */
    private static boolean moxMayWaste(final Player ai, final ManaCostBeingPaid cost) {
        return cost.hasAnyKind(ManaAtom.OR_2_GENERIC) || moxHasMultiUnitSource(ai);
    }

    /** Cheap scan: does {@code ai} control an untapped permanent with a mana ability that makes more than one mana? */
    private static boolean moxHasMultiUnitSource(final Player ai) {
        for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            if (c.isTapped()) {
                continue;
            }
            for (final SpellAbility ma : getAIPlayableMana(c)) {
                if (moxMultiUnit(ma)) {
                    return true;
                }
            }
        }
        return false;
    }

    /** True when {@code ma} can make more than one mana in one activation (Hedron Archive, Sol Ring, a filter land). */
    private static boolean moxMultiUnit(final SpellAbility ma) {
        if (ma == null) {
            return false;
        }
        return moxManaUnits(ma) > 1;
    }

    private static int moxUnits(final List<SpellAbility> payment) {
        int sum = 0;
        for (final SpellAbility ma : payment) {
            sum += moxManaUnits(ma);
        }
        return sum;
    }

    private static int moxHarm(final List<SpellAbility> payment) {
        int sum = 0;
        for (final SpellAbility ma : payment) {
            sum += ManaPlanner.selfHarm(ma);
        }
        return sum;
    }

    /**
     * The abilities of {@code base} (a payment found for {@code pristine}) whose mana the payment does not need: each
     * is hidden in turn, last chosen first, and kept hidden when the cost can still be paid with less mana made and no
     * more harm to the payer (a painland's damage, a sacrifice). A Phyrexian pip skips the pass (a re-solve could pay
     * it with life instead of a source).
     */
    private static List<SpellAbility> moxRedundantSources(final ManaCostBeingPaid pristine, final List<SpellAbility> base,
            final SpellAbility sa, final Player ai, final boolean checkPlayable, final boolean effect) {
        final List<SpellAbility> redundant = new ArrayList<>();
        if (base == null || base.isEmpty()) {
            return redundant;
        }
        final List<ManaCostShard> shards = pristine.getUnpaidShards();
        for (final ManaCostShard shard : shards) {
            if (shard.isPhyrexian()) {
                return redundant;
            }
        }
        // Exact fit: a payment that makes no more mana than the cost needs wasted nothing, so there is nothing to prune (and no
        // extra solve). moxgate 0016 part 17: the fewest units a cost needs is one per pip (a {2/X} pip one, as one X source pays
        // it whole, CR 107.4e); contention between colours is ignored, so the floor can only read LOW, which costs a futile trial
        // and never hides a source wrongly.
        final int floor = shards.size();
        List<SpellAbility> current = base;
        int heldUnits = moxUnits(base);
        // Hide the biggest source (the whole card: a dual land has two abilities) whose loss still pays with strictly fewer
        // units and no more harm to the payer (last chosen first among equals), then look again at the new payment: one source's
        // absence can hand the solver another multi-unit source (Gaea's Cradle hidden, Gruul Turf takes its place), which the
        // next round hides too.
        boolean changed = true;
        while (changed && heldUnits > floor) {
            changed = false;
            final int heldHarm = moxHarm(current);
            final List<SpellAbility> order = new ArrayList<>(current);
            Collections.reverse(order);
            order.sort(Comparator.comparingInt((SpellAbility ma) -> -moxManaUnits(ma)));
            for (final SpellAbility drop : order) {
                final List<SpellAbility> hidden = new ArrayList<>(redundant);
                hidden.addAll(drop.getHostCard().getManaAbilities()); // the whole source: a dual land has two abilities
                final List<SpellAbility> trial = avoiding(hidden,
                        () -> moxSolve(new ManaCostBeingPaid(pristine), sa, ai, true, checkPlayable, effect));
                if (trial == null || trial.contains(drop) || moxHarm(trial) > heldHarm || moxUnits(trial) >= heldUnits) {
                    continue;
                }
                redundant.addAll(drop.getHostCard().getManaAbilities());
                current = trial;
                heldUnits = moxUnits(trial);
                changed = true;
                break;
            }
        }
        return redundant;
    }

    // The stock solver (unchanged body).
    private static List<SpellAbility> payManaCostPlainCore(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai, final boolean test, boolean checkPlayable, boolean effect) {
        if (CostAdjustment.lacksSacrifice(sa, test)) {
            // nothing was chosen (a test pass stores no choice, so it asks whether one could be made)
            return null;
        }
        // Moxgate: pay WITHOUT destroying a mana source whenever the whole cost can be paid that way.
        // Ruins of Trokair has {T}: Add {W} and {T}, Sacrifice: Add {W}{W}. The per-shard solver
        // ranks two abilities on the same card by yield ("more mana first"), so a {1} spell reached
        // for the sacrifice and auto-pay destroyed the land a plain tap already covered
        // (br-20260911-ruins-of-trokair-autopay-sacrifice). Changing that sort was tried and is
        // WRONG: preferring the tap per shard strands a {1}{W} cost that only the sacrifice can pay.
        // So decide on the WHOLE cost instead: test-pay with self-sacrificing mana abilities withheld
        // (only where their card also offers a non-sacrificing one), and if that fully pays, pay for
        // real the same way; otherwise fall through to the unchanged behaviour below. Colors come out
        // right by construction because the real solver makes every decision. Real payments only:
        // a test/affordability call must still say "castable" when only the sacrifice pays.
        // Never for Emerge/Offering: the choice belongs to the one real pass (moxgate 0096: a trial pass
        // no longer resets it, but the second real payment would re-run the reduction for nothing).
        if (!test && !MOX_AVOID_SELF_SAC_MANA.get() && !sa.isOffering() && !sa.isEmerge()) {
            MOX_AVOID_SELF_SAC_MANA.set(Boolean.TRUE);
            try {
                if (payManaCost(new ManaCostBeingPaid(cost), sa, ai, true, checkPlayable, effect) != null) {
                    return payManaCost(cost, sa, ai, false, checkPlayable, effect);
                }
            } finally {
                MOX_AVOID_SELF_SAC_MANA.set(Boolean.FALSE);
            }
        }

        // A filter's own cost is paid in the middle of another payment, which still needs what it has set aside.
        // The filter is among that; if it isn't, the ability is being activated on its own and starts afresh like any other.
        if (test || !sa.isManaAbility() || !AiCardMemory.isRememberedCard(ai, sa.getHostCard(), MemorySet.PAYS_TAP_COST)) {
            AiCardMemory.clearMemorySet(ai, MemorySet.PAYS_TAP_COST);
            AiCardMemory.clearMemorySet(ai, MemorySet.PAYS_SAC_COST);
            ManaSacrifice.restartRecording(); // moxgate 0150: the record mirrors the final attempt, as the reservations do
        }
        adjustManaCostToAvoidNegEffects(cost, sa.getHostCard(), ai);

        List<Mana> manaSpentToPay = test ? new ArrayList<>() : sa.getPayingMana();
        List<SpellAbility> paymentList = Lists.newArrayList();
        final Set<Card> moxSpentHosts = new HashSet<>();
        final Map<SpellAbility, Integer> moxCounterUses = new IdentityHashMap<>();
        final ManaPool manapool = ai.getManaPool();

        // Apply color/type conversion matrix if necessary (already done via autopay)
        // moxgate 0016 part 14 (br-20261108-f3mlrw): a TEMPORARY controller swap (Player.runWithController: the stock no-actions
        // scan, the host's auto-pay) makes the controlling player the player ITSELF, which is not a mind-controller. Only a seat
        // controlled by ANOTHER player skips the conversion block, so a ManaConvert static / ManaConversion$ grant still applies.
        if (!ai.isControlled()) {
            manapool.restoreColorReplacements();
            CardPlayOption mayPlay = sa.getMayPlayOption();
            if (!effect) {
                if (sa.isSpell() && mayPlay != null) {
                    mayPlay.applyManaConvert(manapool);
                } else if (sa.isActivatedAbility() && sa.getGrantorStatic() != null && sa.getGrantorStatic().hasParam("ManaConversion")) {
                    AbilityUtils.applyManaColorConversion(manapool, sa.getGrantorStatic().getParam("ManaConversion"));
                }
            }
            if (sa.hasParam("ManaConversion")) {
                AbilityUtils.applyManaColorConversion(manapool, sa.getParam("ManaConversion"));
            }
            StaticAbilityManaConvert.manaConvert(manapool, ai, sa.getHostCard(), effect && !sa.isCastFromPlayEffect() ? null : sa);
        }

        // not worth checking if it makes sense to not spend floating first
        if (manapool.payManaCostFromPool(cost, sa, test, manaSpentToPay)) {
            CostPayment.handleOfferings(sa, test, cost.isPaid());
            // paid all from floating mana
            return paymentList;
        }

        // moxgate 0016 part 11: life the ManaPlanner has already set aside for pips of this cost (a TEST probe of the rest, for a
        // HUMAN payer): without it the probe pays the remaining pips as if the whole life total were free, so two pips at 3 life
        // read as payable (2 reserved + 2 here = 4 > 3).
        int phyLifeToPay = 2 + (test && isHumanPayer(ai) ? RESERVED_LIFE.get() : 0);
        boolean purePhyrexian = cost.containsOnlyPhyrexianMana();
        boolean hasConverge = sa.getHostCard().hasConverge();
        Multimap<ManaCostShard, SpellAbility> sourcesForShards = getSourcesForShards(cost, sa, ai, test, checkPlayable, hasConverge);

        int testEnergyPool = ai.getCounters(CounterEnumType.ENERGY);
        int testLifeSpent = 0;
        ManaCostShard toPay = null;
        List<SpellAbility> saExcludeList = new ArrayList<>();

        // Loop over mana needed
        while (!cost.isPaid()) {
            while (!cost.isPaid() && !manapool.isEmpty()) {
                // would we ever not want to use pool mana?
                boolean found = false;
                for (byte color : ManaAtom.MANATYPES) {
                    if (manapool.tryPayCostWithColor(color, sa, cost, manaSpentToPay)) {
                        found = true;
                        break;
                    }
                }
                if (!found) {
                    break;
                }
            }
            if (cost.isPaid()) {
                break;
            }

            if (sourcesForShards == null && !purePhyrexian) {
                // no mana abilities to use for paying
                break;
            }

            toPay = getNextShardToPay(cost, sourcesForShards);

            Collection<SpellAbility> saList = null;
            if (hasConverge &&
                    (toPay == ManaCostShard.GENERIC || toPay == ManaCostShard.X)) {
                final int unpaidColors = cost.getUnpaidColors() + cost.getColorsPaid() ^ ManaCostShard.COLORS_SUPERPOSITION;
                for (final MagicColor.Color b : ColorSet.fromMask(unpaidColors)) {
                    // try and pay other colors for converge
                    final ManaCostShard shard = ManaCostShard.valueOf(b.getColorMask());
                    saList = sourcesForShards.get(shard);
                    if (saList != null && !saList.isEmpty()) {
                        toPay = shard;
                        break;
                    }
                }
                if (saList == null || saList.isEmpty()) {
                    // failed to converge, revert to paying generic
                    saList = sourcesForShards.get(toPay);
                    hasConverge = false;
                }
            } else if (sourcesForShards == null && purePhyrexian) {
                // Phyrexian mana only: no valid mana sources, but can still pay life
                saList = Lists.newArrayList();
            } else {
                saList = sourcesForShards.get(toPay);
            }

            saList.removeAll(saExcludeList);

            if (!hasConverge && !sa.hasParam("AIManaPref") && !sa.getHostCard().hasSVar("AIManaPref")) {
                saList = sparingSourcesFirst(saList, sourcesForShards, sa, ai);
                if (toPay == ManaCostShard.GENERIC) {
                    saList = requiredSourcesFirst(saList, cost, sa);
                }
            }

            SpellAbility saPayment = saList.isEmpty() ? null : chooseManaAbility(cost, sa, ai, toPay,
                    moxOnColourFirst(moxColourlessFirst(moxNarrowFirst(saList, toPay, cost, sourcesForShards), toPay), toPay, cost),
                    checkPlayable || !test);

            if (saPayment != null && ComputerUtilCost.isSacrificeSelfCost(saPayment.getPayCosts()) && sa.isTargeting(saPayment.getHostCard())) {
                // not a good idea to sac a card that you're targeting with the SA you're paying for
                saExcludeList.add(saPayment);
                continue;
            }

            if (saPayment != null && "BlackLotus".equals(saPayment.getParam("AILogic")) && !SpecialCardAi.BlackLotus.consider(ai, sa, cost)) {
                // since we checked this already, do not loop indefinitely checking again
                saExcludeList.add(saPayment);
                continue;
            }

            if (saPayment == null) {
                boolean lifeInsteadOfBlack = toPay.isBlack() && ai.hasKeyword("PayLifeInsteadOf:B");
                // moxgate 0016 part 11 (br-20261106-8jnrdt): the "never pay your last life" guard is the AI's own appetite. A HUMAN
                // may pay life equal to their life total (CR 119.4), which canPayLife already enforces, "can't pay life" included.
                if ((!toPay.isPhyrexian() && !lifeInsteadOfBlack) || !ai.canPayLife(phyLifeToPay, false, sa)
                        || (!isHumanPayer(ai) && ai.getLife() <= phyLifeToPay && !ai.cantLoseForZeroOrLessLife())
                        || (isHumanPayer(ai) && ai.getLife() - phyLifeToPay < humanLifeFloor(ai))) {
                    // cannot pay
                    break;
                }
                if (test) {
                    phyLifeToPay += 2;
                }

                if (sa.hasParam("AIPhyrexianPayment")) {
                    if ("Never".equals(sa.getParam("AIPhyrexianPayment"))) {
                        break; // unwise to pay
                    } else if (sa.getParam("AIPhyrexianPayment").startsWith("OnFatalDamage.")) {
                        int dmg = Integer.parseInt(sa.getParam("AIPhyrexianPayment").substring(14));
                        if (ai.getOpponents().stream().noneMatch(PlayerPredicates.lifeLessOrEqualTo(dmg))) {
                            break; // no one to finish with the gut shot
                        }
                    }
                }

                if (toPay.isPhyrexian()) {
                    cost.payPhyrexian();
                    if (!test) {
                        sa.setSpendPhyrexianMana(true);
                    }
                } else if (lifeInsteadOfBlack) {
                    cost.decreaseShard(ManaCostShard.BLACK, 1);
                }

                if (!test) {
                    ai.payLife(2, sa, false);
                }
                continue;
            }

            if (test && saPayment != null && !canPayTestLifeCost(ai, saPayment, testLifeSpent)) {
                saExcludeList.add(saPayment);
                continue;
            }

            final int manaCostToActivate = getManaToActivate(saPayment);
            if (manaCostToActivate > 0) {
                if (test && !paymentList.isEmpty() && getManaToActivate(paymentList.get(paymentList.size() - 1)) > 0) {
                    // chaining filters risks misplay
                    saExcludeList.add(saPayment);
                    continue;
                }
                // A Signet-like source is about to be activated: float the mana for its own cost first,
                // from a source the remaining cost can spare, so that its cost payment doesn't grab a
                // land that's needed for a colored shard.
                if (!test && !prepayFilterManaAbility(cost, sa, ai, saPayment, toPay, sourcesForShards, paymentList, effect)) {
                    saPayment.getManaPart().clearExpressChoice();
                    saExcludeList.add(saPayment);
                    continue;
                }
            }

            if (test && !moxTapTypeStillPayable(saPayment, ai, moxSpentHosts, sourcesForShards)) {
                saExcludeList.add(saPayment);
                continue;
            }

            paymentList.add(saPayment);
            if (saPayment.getPayCosts().hasTapCost()) {
                AiCardMemory.rememberCard(ai, saPayment.getHostCard(), MemorySet.PAYS_TAP_COST);
            }

            if (test) {
                // Check energy when testing
                CostPayEnergy energyCost = saPayment.getPayCosts().getCostEnergy();
                if (energyCost != null) {
                    testEnergyPool -= Integer.parseInt(energyCost.getAmount());
                    if (testEnergyPool < 0) {
                        // Can't pay energy cost
                        break;
                    }
                }

                // (2026-09-23 rebase) upstream renamed predictManafromSpellAbility -> predictMana
                // (and split out predictManaReplacement as its own helper); same signature, call
                // site updated to the new name, moxgate's tie-break wrapper kept as-is.
                String manaProduced = predictMana(saPayment, ai, toPay, null, cost);
                // Moxgate: "can't be spent to pay generic costs" (Jegantha) is a property of each Mana, but
                // this prediction credits bare colour letters, so the restricted source's other colours
                // would fill generic shards. Credit only the colours some non-generic shard accepts.
                manaProduced = moxDropGenericOnlyMana(saPayment, cost, manaProduced);
                cost.setMoxShardTieBreak(moxShardTieBreak(cost, toPay, sourcesForShards));
                try {
                    payMultipleMana(cost, manaProduced, ai);
                } finally {
                    cost.setMoxShardTieBreak(null);
                }
                testLifeSpent += getLifeCost(saPayment);
                // the mana to activate the ability has to come from the remaining sources
                if (manaCostToActivate > 0) {
                    cost.addManaCost(getManaCostToActivate(saPayment));
                }

                // remove to prevent re-usage since resources don't get consumed
                if (moxRepeatableTapTypeSource(saPayment)) {
                    // Moxgate (br-20261025-3p8mni): Urza's "Tap an untapped artifact you control: Add {U}" does not
                    // tap its source, so it is not spent by one activation; it can run once per eligible permanent.
                    // Keep it in the pool: moxTapTypeStillPayable above marks the permanents each activation takes
                    // as used and stops offering it once none are left, so it never over-counts.
                } else if (moxCounterCostActivations(saPayment) > moxCounterUses.merge(saPayment, 1, Integer::sum)) {
                    // Moxgate (br-20261202-wr8ubc): a counter-cost source (Pentad Prism) runs once per N counters.
                } else if (!ManaSacrifice.canUseAgainInTest(ai, saPayment)) {
                    // (upstream: unless a sacrifice source has fodder left)
                    sourcesForShards.values().removeIf(CardTraitPredicates.isHostCard(saPayment.getHostCard()));
                    moxSpentHosts.add(saPayment.getHostCard());
                }
            } else {
                // AiCostDecision unconditionally casts saPayment's controller to PlayerControllerAi
                // (getAi()) at several CostDecisionMakerBase#visit(...) sites (CostDiscard,
                // CostForage, CostSacrifice, CostReveal). That cast is safe for a real AI payer, but
                // this branch is also reached when a HUMAN seat (WebPlayerController) auto-pays a
                // mana ability that itself carries a non-mana sub-cost (filter-land discard,
                // Signet-style sac, a costed dork's sacrifice) via the "safe costed source float"
                // path, which deliberately walks around getAIPlayableMana's filter that would
                // otherwise keep costed sources out of human auto-pay. Guard construction the same
                // way isManaSourceReserved (above) already gates AI-only logic on this player
                // controller, and fail this source cleanly instead of throwing a
                // ClassCastException: part.accept(...) returning null is the decision-maker
                // framework's own "no decision" signal, so payComputerCosts already returns false
                // for it, matching what happens below when a genuine AI decision-maker can't decide.
                // Check `ai` itself (not saPayment.getActivatingPlayer()): AiCostDecision's `player`
                // field is set directly from this constructor argument, and that is exactly the
                // reference the crashing getController() cast dereferences.
                //
                // IMPORTANT: this guard must stay narrow. The `else` branch below is the normal
                // path for paying ANY mana source (a plain land, a mana rock with no sub-cost,
                // everything) - not just costed sources with a crash-prone non-mana sub-cost.
                // Rejecting a source before even checking whether it needs an AI-only decision
                // silently refuses ALL mana payment for a human seat (regressed the entire engine
                // once already - see forge-patch-stack.md 0016). Only trip the guard when the
                // source's OWN pay-cost actually contains one of the four CostPart types whose
                // visit() overload is unguarded; a plain tap/mana-only source never reaches those
                // overloads (payComputerCosts's parts list would be empty/trivial for it) so it must
                // fall through to the exact pre-0016 behavior.
                //
                // A cost-TYPE scan is still too broad: it also trips on a self-sacrificing mana
                // source (a Treasure token's `Sac<1/CARDNAME>`), which real AiCostDecision handles
                // safely. visit(CostDiscard)/visit(CostSacrifice)/visit(CostReveal) each early-return
                // (the source card, or null) the instant CostPart#payCostFromSource() is true -
                // BEFORE ever touching player.getController() - so a self-sac/self-discard/
                // self-reveal source never reaches the unguarded cast and must not trip this guard
                // either. visit(CostForage) has no such escape; it risks the cast unconditionally, so
                // CostForage stays unconditional here too. Walk parts instead of scanning types so
                // each part can be judged against its own payCostFromSource() answer.
                final Cost subCost = saPayment.getPayCosts();
                boolean subCostNeedsAiOnlyDecision = false;
                for (final CostPart part : subCost.getCostParts()) {
                    if (part instanceof CostForage) {
                        subCostNeedsAiOnlyDecision = true;
                        break;
                    }
                    if (part.payCostFromSource()) {
                        continue;
                    }
                    if (part instanceof CostDiscard || part instanceof CostSacrifice || part instanceof CostReveal) {
                        subCostNeedsAiOnlyDecision = true;
                        break;
                    }
                }
                if (subCostNeedsAiOnlyDecision && !(ai.getController() instanceof PlayerControllerAi)) {
                    // saList can be a reordered copy, so exclude through the list that is applied on every pass
                    saExcludeList.add(saPayment);
                    continue;
                }
                // moxgate 0016 part 7 (br-20261101-hkn71p): an X-priced source (Bottomless Vault) removes exactly
                // Count$xPaid counters and makes that much mana; the AI decision reads X off the ability, so announce it.
                final SpellAbility xRoot = saPayment.getRootAbility();
                final Integer priorX = xRoot.getXManaCostPaid();
                final Integer maxX = moxMaxXOfCost(saPayment, ai);
                if (maxX != null) {
                    xRoot.setXManaCostPaid(moxXToAnnounce(saPayment, ai, toPay, cost, maxX));
                }
                try {
                    final CostPayment pay = new CostPayment(saPayment.getPayCosts(), saPayment);
                    if (moxRefuseForTest(test) || !pay.payComputerCosts(new AiCostDecision(ai, saPayment, effect, true))) {
                        // saList can be a reordered copy, so exclude through the list that is applied on every pass
                        saExcludeList.add(saPayment);
                        continue;
                    }

                    ai.getGame().getStack().addAndUnfreeze(saPayment);
                } finally {
                    if (maxX != null) {
                        xRoot.setXManaCostPaid(priorX);
                    }
                }
                // subtract mana from mana pool
                cost.setMoxShardTieBreak(moxShardTieBreak(cost, toPay, sourcesForShards));
                try {
                    manapool.payManaFromAbility(sa, cost, saPayment);
                } finally {
                    cost.setMoxShardTieBreak(null);
                }

                if (hasConverge && !(moxCounterCostActivations(saPayment) > 0 && saPayment.canPlay())) {
                    // hack to prevent converge re-using sources (a counter-cost source with counters left is not used up)
                    sourcesForShards.values().removeIf(CardTraitPredicates.isHostCard(saPayment.getHostCard()));
                } else if (!cost.isPaid() && saPayment.isActivatedAbility() && !saPayment.canPlay()) {
                    // need to consider if another use is now prevented
                    sourcesForShards.values().removeIf(s -> s == saPayment ||
                            (s.getHostCard().equals(saPayment.getHostCard()) && !s.canPlay()));
                }
            }
        }

        CostPayment.handleOfferings(sa, test, cost.isPaid());

//        if (DEBUG_MANA_PAYMENT) {
//            System.err.printf("%s > [%s] payment has %s (%s +%d) for (%s) %s:%n\t%s%n%n",
//                    FThreads.debugGetCurrThreadId(), test ? "test" : "PROD", cost.isPaid() ? "*PAID*" : "failed", originalCost,
//                    extraMana, sa.getHostCard(), sa.toUnsuppressedString(), StringUtils.join(paymentPlan, "\n\t"));
//        }

        // The cost is still unpaid, so refund the mana and report
        if (!cost.isPaid()) {
            manapool.refundMana(manaSpentToPay);
            if (test) {
                resetPayment(paymentList);
                // TODO should probably only record when canPlayAndPayFor
                // TODO doesn't count multiple copies filtered by dedupeCards
                Set<ManaCostBeingPaid> unpaid = AiCardMemory.getMemorySet(ai, AiCardMemory.MemorySetMana.UNPAID_COSTS);
                if (unpaid != null) {
                    unpaid.add(cost);
                }
            } else {
                System.out.println("ComputerUtilMana: payManaCost() cost was not paid for " + sa + " (" +  sa.getHostCard().getName() + "). Didn't find what to pay for " + toPay);
                sa.setSkip(true);
            }
            return null;
        }

        if (test) {
            manapool.refundMana(manaSpentToPay);
            resetPayment(paymentList);
        }

        return paymentList;
    }

    // a source adding several mana that is needed either way goes first, so nothing else is tapped beside it for no reason
    private static Collection<SpellAbility> requiredSourcesFirst(final Collection<SpellAbility> shardProducers, final ManaCostBeingPaid cost, final SpellAbility sa) {
        final int generic = cost.getGenericManaAmount();
        if (generic < 2) {
            return shardProducers;
        }

        Map<Card, Integer> manaPerCard = null;
        int manaTotal = 0;
        List<SpellAbility> required = null;
        for (final SpellAbility ma : shardProducers) {
            final int amount = manaPerCard != null ? manaPerCard.get(ma.getHostCard()) : ma.totalAmountOfManaGenerated(sa, true);
            if (amount < 2) {
                continue;
            }
            if (manaPerCard == null) {
                manaPerCard = Maps.newHashMap();
                for (final SpellAbility source : shardProducers) {
                    manaPerCard.merge(source.getHostCard(), source.totalAmountOfManaGenerated(sa, true), Math::max);
                }
                for (final int mana : manaPerCard.values()) {
                    manaTotal += mana;
                }
            }
            if (manaTotal - manaPerCard.get(ma.getHostCard()) < cost.getConvertedManaCost()) {
                if (required == null) {
                    required = Lists.newArrayList();
                }
                required.add(ma);
            }
        }
        if (required == null) {
            return shardProducers;
        }

        for (final SpellAbility ma : shardProducers) {
            if (!required.contains(ma)) {
                required.add(ma);
            }
        }
        return required;
    }

    /**
     * Among the sources for a shard, prefer those whose use leaves every colour with an untapped source.
     * This never changes how many sources get tapped, only which.
     * A colour that a card in hand needs outranks the source scores, so a held spell stays castable;
     * leaving a colour untapped just to hide information only reorders equally scored sources.
     */
    private static Collection<SpellAbility> sparingSourcesFirst(final Collection<SpellAbility> candidates,
            final Multimap<ManaCostShard, SpellAbility> sourcesForShards, final SpellAbility sa, final Player ai) {
        if (candidates.size() < 2) {
            return candidates;
        }

        // untapped sources per colour; a card counts once for every colour it can make
        final Map<Card, Integer> colorsOf = new HashMap<>();
        for (final SpellAbility ma : sourcesForShards.values()) {
            colorsOf.merge(ma.getHostCard(), producedColors(ma), (a, b) -> a | b);
        }
        final int[] perColor = new int[MagicColor.WUBRG.length];
        for (final int mask : colorsOf.values()) {
            for (int i = 0; i < perColor.length; i++) {
                if ((mask & MagicColor.WUBRG[i]) != 0) {
                    perColor[i]++;
                }
            }
        }

        // the colours that would have no untapped source left after using this one
        final ToIntFunction<SpellAbility> drained = ma -> {
            final int mask = colorsOf.getOrDefault(ma.getHostCard(), 0);
            int res = 0;
            for (int i = 0; i < perColor.length; i++) {
                if ((mask & MagicColor.WUBRG[i]) != 0 && perColor[i] <= 1) {
                    res |= MagicColor.WUBRG[i];
                }
            }
            return res;
        };

        final List<SpellAbility> list = new ArrayList<>(candidates);
        final int firstDrained = drained.applyAsInt(list.get(0));
        if (list.stream().allMatch(ma -> drained.applyAsInt(ma) == firstDrained)) {
            return candidates;
        }

        int handColors = 0;
        for (final Card c : ai.getCardsIn(ZoneType.Hand)) {
            if (c != sa.getHostCard()) {
                handColors |= c.getColor().getColor();
            }
        }
        final int held = handColors;
        final Comparator<SpellAbility> byHeld = Comparator.comparingInt(ma -> Integer.bitCount(drained.applyAsInt(ma) & held));
        final Comparator<SpellAbility> byAny = Comparator.comparingInt(ma -> Integer.bitCount(drained.applyAsInt(ma)));

        // stable sorts: ties keep the existing order, including the hand colour tie-break
        list.sort(byHeld);

        final int lead = scoreManaProducingCard(list.get(0).getHostCard());
        int end = 1;
        while (end < list.size() && scoreManaProducingCard(list.get(end).getHostCard()) == lead) {
            end++;
        }
        if (end > 1) {
            list.subList(0, end).sort(byHeld.thenComparing(byAny));
        }
        return list;
    }

    private static int producedColors(final SpellAbility ma) {
        final AbilityManaPart mp = ma.getManaPart();
        if (mp == null) {
            return 0;
        }
        final Set<String> reflected = CardUtil.getReflectableManaColors(ma);
        int mask = 0;
        for (final byte c : MagicColor.WUBRG) {
            if (mp.canProduce(MagicColor.toShortString(c), ma) || reflected.contains(MagicColor.toLongString(c))) {
                mask |= c;
            }
        }
        return mask;
    }

    private static void resetPayment(List<SpellAbility> payments) {
        for (SpellAbility sa : payments) {
            for (SpellAbility link = sa; link != null; link = link.getSubAbility()) {
                if (link.getManaPart() != null) {
                    link.getManaPart().clearExpressChoice();
                }
            }
        }
    }

    /**
     * Before a filter mana ability (e.g. Azorius Signet) is activated for real, tap ordinary sources
     * for the mana it costs so that mana is floating when the ability's own cost gets paid.
     * Sources that the rest of the cost still needs for a colored shard are left alone.
     *
     * @return false if no suitable source could be found for (the rest of) that mana.
     */
    private static boolean prepayFilterManaAbility(final ManaCostBeingPaid cost, final SpellAbility sa, final Player ai,
            final SpellAbility filter, final ManaCostShard toPay, final Multimap<ManaCostShard, SpellAbility> sourcesForShards,
            final List<SpellAbility> paymentList, final boolean effect) {
        final Card filterHost = filter.getHostCard();
        final ManaPool manapool = ai.getManaPool();

        // what the cost will look like once the filter has produced its mana
        final ManaCostBeingPaid remaining = new ManaCostBeingPaid(cost);
        payMultipleMana(remaining, predictMana(filter, ai, toPay), ai);

        final ManaCost toActivate = getManaCostToActivate(filter);
        final Set<SpellAbility> tried = new HashSet<>();
        while (true) {
            // what the floating mana leaves of the filter's cost; it stays in the pool to pay that cost
            final ManaCostBeingPaid toFloat = new ManaCostBeingPaid(toActivate);
            payMultipleMana(toFloat, floatingMana(manapool, filter), ai);
            if (toFloat.isPaid()) {
                return true;
            }
            final ManaCostShard shard = getNextShardToPay(toFloat, sourcesForShards);
            SpellAbility chosen = null;
            for (final SpellAbility m : sourcesForShards.get(shard)) {
                final Card host = m.getHostCard();
                if (host.equals(filterHost) || getManaToActivate(m) > 0 || tried.contains(m)) {
                    continue;
                }
                m.setActivatingPlayer(ai);
                if (!m.canPlay()) {
                    continue;
                }
                // don't take the last source of a color the rest of the cost still needs
                boolean needed = false;
                for (final ManaCostShard other : remaining.getDistinctShards()) {
                    if (other.isGeneric() || other == ManaCostShard.X) {
                        continue;
                    }
                    final long others = sourcesForShards.get(other).stream().map(SpellAbility::getHostCard)
                            .filter(c -> !c.equals(host) && !c.equals(filterHost)).distinct().count();
                    if (others < remaining.getUnpaidShards(other)) {
                        needed = true;
                        break;
                    }
                }
                if (!needed && canPayShardWithSpellAbility(shard, ai, m, filter, toFloat, true, toFloat.getXManaCostPaidByColor())) {
                    chosen = m;
                    break;
                }
            }
            if (chosen == null) {
                return false;
            }
            tried.add(chosen);

            if (chosen.getPayCosts().hasTapCost()) {
                AiCardMemory.rememberCard(ai, chosen.getHostCard(), MemorySet.PAYS_TAP_COST);
            }
            if (!new CostPayment(chosen.getPayCosts(), chosen).
                    payComputerCosts(new AiCostDecision(ai, chosen, effect, true))) {
                if (chosen.getPayCosts().hasTapCost()) {
                    AiCardMemory.forgetCard(ai, chosen.getHostCard(), MemorySet.PAYS_TAP_COST);
                }
                continue;
            }
            ai.getGame().getStack().addAndUnfreeze(chosen);
            paymentList.add(chosen);
            final SpellAbility used = chosen;
            if (!used.canPlay()) {
                sourcesForShards.values().removeIf(s -> s == used || (s.getHostCard().equals(used.getHostCard()) && !s.canPlay()));
            }
        }
    }

    /**
     * Creates a mapping between the required mana shards and the available spell abilities to pay for them
     */
    private static Multimap<ManaCostShard, SpellAbility> getSourcesForShards(final ManaCostBeingPaid cost,
            final SpellAbility sa, final Player ai, final boolean test, final boolean checkPlayable,
            final boolean hasConverge) {
        // arrange all mana abilities by color produced.
        final ListMultimap<Integer, SpellAbility> manaAbilityMap = groupSourcesByManaColor(ai, checkPlayable);
        if (manaAbilityMap.isEmpty()) {
            // no mana abilities, bailing out
            return null;
        }
        if (DEBUG_MANA_PAYMENT) {
            System.out.println("DEBUG_MANA_PAYMENT: manaAbilityMap = " + manaAbilityMap);
        }

        // select which abilities may be used for each shard
        Multimap<ManaCostShard, SpellAbility> sourcesForShards = groupAndOrderToPayShards(ai, manaAbilityMap, cost);
        if (hasConverge) {
            // add extra colors for paying converge
            final int unpaidColors = cost.getUnpaidColors() + cost.getColorsPaid() ^ ManaCostShard.COLORS_SUPERPOSITION;
            for (final MagicColor.Color color : ColorSet.fromMask(unpaidColors)) {
                final byte b = color.getColorMask();
                final ManaCostShard shard = ManaCostShard.valueOf(b);
                if (!sourcesForShards.containsKey(shard)) {
                    if (ai.getManaPool().canPayForShardWithColor(shard, b)) {
                        for (SpellAbility saMana : manaAbilityMap.get((int)b)) {
                            sourcesForShards.get(shard).add(saMana);
                        }
                    }
                }
            }
        }

        sortManaAbilities(sourcesForShards, manaAbilityMap, sa, cost);
        if (MOX_AVOID_SELF_SAC_MANA.get()) {
            // Withhold a self-sacrificing mana ability whose card also has a non-sacrificing one. A
            // lone Treasure or Lotus Petal has no such sibling and is left alone, so this cannot starve
            // a payment of its only source for that card.
            for (final ManaCostShard shard : new ArrayList<>(sourcesForShards.keySet())) {
                sourcesForShards.get(shard).removeIf(ab -> ComputerUtilCost.isSacrificeSelfCost(ab.getPayCosts())
                        && moxHasNonSacrificeManaSibling(ab, manaAbilityMap));
            }
        }
        if (DEBUG_MANA_PAYMENT) {
            System.out.println("DEBUG_MANA_PAYMENT: sourcesForShards = " + sourcesForShards);
        }
        return sourcesForShards;
    }

    private static boolean moxHasNonSacrificeManaSibling(final SpellAbility ab, final ListMultimap<Integer, SpellAbility> manaAbilityMap) {
        final Card host = ab.getHostCard();
        for (final SpellAbility other : manaAbilityMap.values()) {
            if (other != ab && other.getHostCard() == host && !ComputerUtilCost.isSacrificeSelfCost(other.getPayCosts())) {
                return true;
            }
        }
        return false;
    }

    private static void setComboManaChoice(final Player ai, final SpellAbility manaAb, final ManaCostBeingPaid cost) {
        final StringBuilder choiceString = new StringBuilder();
        final AbilityManaPart comboMana = manaAb.getManaPart();

        // moxgate 0145: the Amount is a game number (up to 2^31) and each unit below appends to the choice string and re-reads the
        // hand, so the work and the string scaled with it. One activation never makes more than EngineLimits.MANA_PER_ACTIVATION.
        int amount = EngineLimits.mana(manaAb.hasParam("Amount") ? AbilityUtils.calculateAmount(manaAb.getHostCard(), manaAb.getParam("Amount"), manaAb) : 1);
        final ManaCostBeingPaid testCost = new ManaCostBeingPaid(cost);
        final String[] comboColors = comboMana.getComboColors(manaAb).split(" ");
        for (int nMana = 1; nMana <= amount; nMana++) {
            String choice = "";
            // Use expressChoice first
            if (!comboMana.getExpressChoice().isEmpty()) {
                choice = comboMana.getExpressChoice();
                comboMana.clearExpressChoice();
                byte colorMask = ManaAtom.fromName(choice);
                if (manaAb.canProduce(choice) && satisfiesColorChoice(comboMana, choiceString, choice) && testCost.isAnyPartPayableWith(colorMask, ai.getManaPool())) {
                    choiceString.append(choice);
                    payMultipleMana(testCost, choice, ai);
                    continue;
                }
            }
            // moxgate 0083: the cost is settled and this unit is SURPLUS (it floats). For a HUMAN payer the colour of
            // a floating mana is the controller's choice (CR 605.3b, 106.1a): leave it off the express list so
            // ManaEffect asks. The AI keeps picking for itself below.
            if (testCost.isPaid() && choiceString.length() > 0 && !ai.getDecidingController().isAI()) {
                break;
            }
            // check colors needed for cost
            if (!testCost.isPaid()) {
                // Loop over combo colors
                for (String color : comboColors) {
                    if (satisfiesColorChoice(comboMana, choiceString, choice) && testCost.needsColor(ManaAtom.fromName(color), ai.getManaPool())) {
                        payMultipleMana(testCost, color, ai);
                        if (nMana != 1) {
                            choiceString.append(" ");
                        }
                        choiceString.append(color);
                        choice = color;
                        break;
                    }
                }
                if (!choice.isEmpty()) {
                    continue;
                }
            }
            // check if combo mana can produce most common color in hand
            String commonColor = ComputerUtilCard.getMostProminentColor(ai.getCardsIn(ZoneType.Hand));
            if (!commonColor.isEmpty() && satisfiesColorChoice(comboMana, choiceString, MagicColor.toShortString(commonColor)) && comboMana.getComboColors(manaAb).contains(MagicColor.toShortString(commonColor))) {
                choice = MagicColor.toShortString(commonColor);
            } else {
                // default to first available color
                for (String c : comboColors) {
                    if (satisfiesColorChoice(comboMana, choiceString, c)) {
                        choice = c;
                        break;
                    }
                }
            }
            if (nMana != 1) {
                choiceString.append(" ");
            }
            choiceString.append(choice);
        }
        if (choiceString.toString().isEmpty()) {
            choiceString.append("0");
        }

        comboMana.setExpressChoice(choiceString.toString());
    }

    private static boolean satisfiesColorChoice(AbilityManaPart abMana, StringBuilder choices, String choice) {
        return !abMana.getOrigProduced().contains("Different") || !choices.toString().contains(choice);
    }

    /**
     * Moxgate: can {@code ma} produce mana that pays {@code shard}?
     *
     * <p>Replaces a bare {@code mana(ma).contains(shardMana)}, which is wrong for an
     * any-color producer: {@code mana()} returns the literal "Any", which contains no color
     * letter, so the most flexible ability in the game scored as unable to pay anything.
     * Combo and "special" producers have the same shape and the same problem.</p>
     *
     * <p><b>GENERIC is answered first, and that ordering is the whole point.</b> A generic pip
     * is paid by ANY mana, so the honest answer for every producer is true, and the colour test
     * in the caller simply cannot separate two abilities on a generic shard. Taking the shard
     * as a STRING could not express this: {@code ManaCostShard.GENERIC.toShortString()} is
     * literally {@code "1"}, so {@code "C".contains("1")} was false for a painless
     * {@code Produced$ C} mode while {@code isComboMana()} was unconditionally true for the
     * painful {@code Combo W B} mode beside it. The painful mode therefore "won" the colour
     * test and short-circuited the two tiebreaks below the caller's return, which are the only
     * things that notice a drawback at all.</p>
     *
     * <p>What that cost, on every painland with this shape (Caves of Koilos, Adarkar Wastes,
     * Underground River, Brushland, Karplusan Forest, Yavimaya Coast, Sulfurous Springs,
     * Battlefield Forge): auto-pay tapped for the coloured-plus-1-life mode to pay a purely
     * GENERIC pip, so a player casting Arcane Signet off a painland lost a life it never owed.
     * Reported as br-20260827-auto-pay-pays-life-for-generic. Nothing else in the ranking
     * penalises pain -- {@code canDieToTapDamage} fires only at lethal and only sees
     * Trigger-based pain, never a {@code SubAbility} like this one.</p>
     *
     * <p>Known remaining imprecision, deliberately left: a combo/special producer also answers
     * true for a COLORLESS {@code C} shard it cannot actually make. That is ordering noise
     * rather than a payment bug, because {@code canPayShardWithSpellAbility} re-checks
     * eligibility downstream, and on the painland shape the tiebreaks pick the painless mode
     * anyway. Narrow it only with a test that pins the shape it changes.</p>
     */
    private static boolean moxCanProduceShard(SpellAbility root, ManaCostShard shard) {
        final SpellAbility ma = moxProducer(root);
        AbilityManaPart mp = ma == null ? null : ma.getManaPart();
        if (mp == null) {
            return false;
        }
        if (shard == ManaCostShard.GENERIC) {
            return true;
        }
        if (mp.isAnyMana() || mp.isComboMana() || mp.isSpecialMana()) {
            return true;
        }
        // either direction: a hybrid shard ("W/U") is paid by a source making just "W" (upstream 2.0.16 swapped the
        // contains() of the stock comparator for this reason; a plain "contains" on the shard text missed it)
        final String made = mp.mana(ma);
        return made.contains(shard.toShortString()) || (!made.isEmpty() && shard.toShortString().contains(made));
    }

    /** Moxgate: how much mana {@code ma} yields, 0 when unreadable. Sort key only. */
    private static int moxAmountOfMana(SpellAbility ma) {
        try {
            final SpellAbility prod = moxProducer(ma);
            return prod == null ? 0 : prod.amountOfManaGenerated(true);
        } catch (RuntimeException e) {
            return 0;
        }
    }

    /** Moxgate: {@code AbilityManaPart.meetsManaShardRestrictions} for the shard about to be paid. It reads
     *  the colour only for {2/C} hybrid shards, where a mana of the pip's own colour pays it; those are
     *  left as they were (allowed here, checked when the mana lands in the pool). Every other generic shard
     *  fails for every colour, so a colourless probe is the whole question. */
    private static boolean moxShardRestrictionsAllow(final AbilityManaPart m, final ManaCostShard shard) {
        if (shard == null || !shard.isGeneric() || shard.isOr2Generic()) {
            return true;
        }
        return m.meetsManaShardRestrictions(shard, (byte) 0);
    }

    /** Moxgate: for a source whose mana may not pay generic costs, keep only the colours of {@code produced}
     *  that a non-generic shard still owed in {@code cost} accepts (one per shard, so a lone {U} is not
     *  credited twice). Other sources are returned unchanged. */
    private static String moxDropGenericOnlyMana(final SpellAbility ability, final ManaCostBeingPaid cost, final String produced) {
        final SpellAbility prod = moxProducer(ability);
        final AbilityManaPart part = prod == null ? null : prod.getManaPart();
        if (produced == null || part == null || part.meetsManaShardRestrictions(ManaCostShard.GENERIC, (byte) 0)) {
            return produced;
        }
        final List<ManaCostShard> owed = Lists.newArrayList();
        for (final ManaCostShard shard : cost.getDistinctShards()) {
            if (!shard.isGeneric()) {
                for (int i = cost.getUnpaidShards(shard); i > 0; i--) {
                    owed.add(shard);
                }
            }
        }
        final List<String> kept = Lists.newArrayList();
        for (final String token : TextUtil.split(produced, ' ')) {
            final byte color = MagicColor.fromName(token);
            for (final ManaCostShard shard : owed) {
                if (color != 0 && shard.canBePaidWithManaOfColor(color)) {
                    owed.remove(shard);
                    kept.add(token);
                    break;
                }
            }
        }
        return kept.isEmpty() ? "" : StringUtils.join(kept, ' ');
    }

    private static boolean canPayShardWithSpellAbility(ManaCostShard toPay, Player ai, SpellAbility root, SpellAbility sa, ManaCostBeingPaid cost, boolean checkCosts, Map<String, Integer> xManaCostPaidByColor) {
        final Card sourceCard = root.getHostCard();
        // moxgate (br-20261107-kes5e2, br-20261107-odk8cg): the cost, restriction and reservation checks below are the ROOT's;
        // what it makes (colours, express choice, restrictions) is the producing link's, which can be a chained SubAbility.
        SpellAbility ma = root;

        // A Command-zone mana effect that is a piece of a known win combo is reserved for that combo's payoff.
        // Other Command-zone mana abilities (including unrelated commanders) keep their normal payment behavior.
        if (ai.isAI() && sourceCard.isInZone(ZoneType.Command)
                && forge.ai.simulation.ComboCatalog.isWinComboPiece(sourceCard)
                && !forge.ai.simulation.ComboCatalog.canUseCommandManaSourceFor(ai, sourceCard, sa)) {
            return false;
        }

        if (isManaSourceReserved(ai, sourceCard)) {
            return false;
        }

        // a mana ability that discards the hand (Lion's Eye Diamond) is not for paying a spell while the hand holds the
        // finisher or the engine of a storm deck: it was cracked with Tendrils of Agony in hand and the kill was gone
        if (ma != sa && ma.getPayCosts() != null && ma.getPayCosts().hasSpecificCostType(forge.game.cost.CostDiscard.class)
                && ai.getController() instanceof PlayerControllerAi
                && forge.ai.simulation.ComboPlan.holdsKillPiece(ai)) {
            return false;
        }

        if (toPay.isSnow() && !sourceCard.isSnow()) {
            return false;
        }

        final SpellAbility producer = moxProducer(root);
        if (producer == null) {
            return false;
        }
        AbilityManaPart m = producer.getManaPart();
        if (!m.meetsManaRestrictions(sa)) {
            return false;
        }

        // Moxgate: a SHARD-level restriction ("can't be spent to pay generic mana costs", Jegantha, the
        // Wellspring) was only enforced once the mana reached the pool (ManaCostBeingPaid.isNeeded), so
        // this solver counted such a source toward a generic shard, canPayManaCost answered yes, and the
        // real payment then failed after tapping the lands and bounced the cast (br-20261011-3wwgtr).
        // Ask the question the pool asks, here, before the source is chosen.
        if (!moxShardRestrictionsAllow(m, toPay)) {
            return false;
        }

        if (checkCosts) {
            // Check if AI can still play this mana ability
            ma.setActivatingPlayer(ai);
            if (!CostPayment.canPayAdditionalCosts(ma.getPayCosts(), ma, false)) {
                return false;
            }
            if (ma.getRestrictions() != null && ma.getRestrictions().isInstantSpeed()) {
                return false;
            }
        }
        ma = producer;

        if (m.isComboMana()) {
            for (String s : m.getComboColors(ma).split(" ")) {
                if (toPay == ManaCostShard.COLORED_X && !ManaCostBeingPaid.canColoredXShardBePaidByColor(s, xManaCostPaidByColor)) {
                    continue;
                }

                if (!sa.allowsPayingWithShard(sourceCard, ManaAtom.fromName(s))) {
                    continue;
                }

                if (ai.getManaPool().canPayForShardWithColor(toPay, ManaAtom.fromName(s))) {
                    // usually we'll want to produce color that matches the shard
                    ColorSet shared = ColorSet.fromMask(toPay.getColorMask()).getSharedColors(ColorSet.fromNames(m.getComboColors(ma).split(" ")));
                    // but other effects might still lead to a more permissive payment
                    if (!shared.isColorless()) {
                        m.setExpressChoice(shared.iterator().next().getShortName());
                    }
                    setComboManaChoice(ai, ma, cost);
                    return true;
                }
            }
            return false;
        }

        if (ma.getApi() == ApiType.ManaReflected) {
            Set<String> reflected = CardUtil.getReflectableManaColors(ma);

            for (byte c : MagicColor.WUBRGC) {
                if (toPay == ManaCostShard.COLORED_X && !ManaCostBeingPaid.canColoredXShardBePaidByColor(MagicColor.toShortString(c), xManaCostPaidByColor)) {
                    continue;
                }

                if (!sa.allowsPayingWithShard(sourceCard, c)) {
                    continue;
                }

                if (ai.getManaPool().canPayForShardWithColor(toPay, c) && reflected.contains(MagicColor.toLongString(c))) {
                    m.setExpressChoice(MagicColor.toShortString(c));
                    return true;
                }
            }
            return false;
        }

        if (!sa.allowsPayingWithShard(sourceCard, MagicColor.fromName(m.getOrigProduced()))) {
            return false;
        }

        if (toPay == ManaCostShard.COLORED_X) {
            for (String s : m.mana(ma).split(" ")) {
                if (ManaCostBeingPaid.canColoredXShardBePaidByColor(s, xManaCostPaidByColor)) {
                    return true;
                }
            }
            return false;
        }

        if (m.isAnyMana()) {
            byte colorChoice = 0;
            if (toPay.isOr2Generic()) {
                colorChoice = toPay.getColorMask();
            } else {
                // Generic/hybrid: prefer hand+battlefield identity over the W-first WUBRG scan.
                final byte prominent = toPay.isGeneric() || toPay.isMultiColor() ? CardFactoryUtil.getMostProminentColors(
                        ai.getCardsIn(ZoneType.Hand, ZoneType.Battlefield)) : 0;
                for (byte c : MagicColor.WUBRG) {
                    if ((prominent == 0 || (prominent & c) != 0) && ai.getManaPool().canPayForShardWithColor(toPay, c)) {
                        colorChoice = c;
                        break;
                    }
                }
                // moxgate 0016 part 17 (br-20261118-ijr444): the prominent colours only ORDER the choice. A hybrid pip none of
                // them can pay ({W/U} on a green board) left the choice empty and an any-colour source was refused a pip it
                // pays, so the payment tapped two single-colour sources where one any-colour source covered it.
                if (colorChoice == 0 && prominent != 0) {
                    for (byte c : MagicColor.WUBRG) {
                        if (ai.getManaPool().canPayForShardWithColor(toPay, c)) {
                            colorChoice = c;
                            break;
                        }
                    }
                }
            }
            m.setExpressChoice(MagicColor.toShortString(colorChoice));
        }

        return true;
    }

    // returns true if sourceCard is reserved as a mana source for payment
    // for the future spell to be cast in another phase. However, if the spell ability that is
    // being considered for casting is high priority, then mana source reservation will be ignored.
    private static boolean isManaSourceReserved(Player ai, Card sourceCard) {
        if (!(ai.getController() instanceof PlayerControllerAi)) {
            return false;
        }

        // reserved for spell synchronization
        if (AiCardMemory.isRememberedCard(ai, sourceCard, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_NEXT_SPELL)) {
            return true;
        }

        PhaseType curPhase = ai.getGame().getPhaseHandler().getPhase();
        AiController aic = ((PlayerControllerAi)ai.getController()).getAi();

        // For combat tricks, always obey mana reservation
        if (curPhase == PhaseType.COMBAT_DECLARE_BLOCKERS || curPhase == PhaseType.CLEANUP) {
            if (ai.getGame().getPhaseHandler().isPlayerTurn(ai)) {
                AiCardMemory.clearMemorySet(ai, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_DECLBLK);
            } else {
                AiCardMemory.clearMemorySet(ai, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_ENEMY_DECLBLK);
                AiCardMemory.clearMemorySet(ai, AiCardMemory.MemorySet.CHOSEN_FOG_EFFECT);
            }
        } else if (AiCardMemory.isRememberedCard(ai, sourceCard, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_DECLBLK) ||
                AiCardMemory.isRememberedCard(ai, sourceCard, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_ENEMY_DECLBLK)) {
            // This mana source is held elsewhere for a combat trick.
            return true;
        }

        int chanceToReserve = aic.getIntProperty(AiProps.RESERVE_MANA_FOR_MAIN2_CHANCE);
        // TODO use Math.min(100 - AiAbilityDecision.rating(), chanceToReserve)
        if (chanceToReserve == 0 || !MyRandom.percentTrue(chanceToReserve)) {
            // using a reserved source might make rest of reservation pointless, but that's tricky to conclude
            return false;
        }

        if (curPhase == PhaseType.MAIN2 || curPhase == PhaseType.CLEANUP) {
            AiCardMemory.clearMemorySet(ai, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_MAIN2);
        } else if (AiCardMemory.isRememberedCard(ai, sourceCard, AiCardMemory.MemorySet.HELD_MANA_SOURCES_FOR_MAIN2)) {
            // mana source is held elsewhere for a Main 2 spell
            return true;
        }

        return false;
    }

    private static ManaCostShard getNextShardToPay(ManaCostBeingPaid cost, Multimap<ManaCostShard, SpellAbility> sourcesForShards) {
        List<ManaCostShard> shardsToPay = Lists.newArrayList(cost.getDistinctShards());
        // optimize order so that the shards with less available sources are considered first
        shardsToPay.sort(Comparator.comparingInt(shard -> sourcesForShards.get(shard).size()));
        // mind the priorities
        // * Pay mono-colored first
        // * Pay 2/C with matching colors
        // * pay hybrids
        // * pay phyrexian, keep mana for colorless
        // * pay generic
        return cost.getShardToPayByPriority(shardsToPay, ColorSet.WUBRG.getColor());
    }

    // Moxgate: the order ManaCostBeingPaid breaks equal-priority ties in while one source's mana is
    // credited. The shard this source was chosen for comes first; the rest follow the same
    // fewest-remaining-sources order getNextShardToPay picks shards in, so mana that several shards
    // accept lands where the fewest alternatives exist. A two-mana source (Sol Ring, Eldrazi Temple)
    // needs the second half: its second {C} would otherwise fill {C/B} ahead of {C/R}.
    private static List<ManaCostShard> moxShardTieBreak(ManaCostBeingPaid cost, ManaCostShard toPay,
            Multimap<ManaCostShard, SpellAbility> sourcesForShards) {
        final List<ManaCostShard> order = Lists.newArrayList(cost.getDistinctShards());
        if (sourcesForShards != null) {
            order.sort(Comparator.comparingInt(shard -> sourcesForShards.get(shard).size()));
        }
        order.remove(toPay);
        order.add(0, toPay);
        return order;
    }

    private static void adjustManaCostToAvoidNegEffects(ManaCostBeingPaid cost, final Card card, Player ai) {
        // Make mana needed to avoid negative effect a mandatory cost for the AI
        for (String manaPart : card.getSVar("ManaNeededToAvoidNegativeEffect").split(",")) {
            // convert long color strings to short color strings
            if (manaPart.isEmpty()) {
                continue;
            }

            byte mask = ManaAtom.fromName(manaPart);

            // make mana mandatory for AI
            if (!cost.needsColor(mask, ai.getManaPool()) && cost.getGenericManaAmount() > 0) {
                ManaCostShard shard = ManaCostShard.valueOf(mask);
                cost.increaseShard(shard, 1);
                cost.decreaseGenericMana(1);
            }
        }
    }

    /**
     * <p>
     * payMultipleMana.
     * </p>
     * @param mana
     *            a {@link java.lang.String} object.
     * @return a boolean.
     */
    private static String payMultipleMana(ManaCostBeingPaid testCost, String mana, final Player p) {
        List<String> unused = new ArrayList<>(4);
        // moxgate 0016 (engine limits 0141): by runs of equal tokens, so a source making thousands allocates a string per run, not per unit
        EngineLimits.forEachRun(mana, (manaPart, run) -> {
            if (StringUtils.isNumeric(manaPart)) {
                for (int r = 0; r < run; r++) {
                    for (int i = EngineLimits.parseSaturating(manaPart); i > 0; i--) {
                        boolean wasNeeded = testCost.ai_payMana("1", p.getManaPool());
                        if (!wasNeeded) {
                            unused.add(Integer.toString(i));
                            break;
                        }
                    }
                }
            } else {
                String color = MagicColor.toShortString(manaPart);
                for (int r = 0; r < run; r++) {
                    boolean wasNeeded = testCost.ai_payMana(color, p.getManaPool());
                    if (!wasNeeded) {
                        unused.add(color);
                    }
                }
            }
        });
        return unused.isEmpty() ? null : StringUtils.join(unused, ' ');
    }

    /**
     * Find all mana sources.
     * @param manaAbilityMap The map of SpellAbilities that produce mana.
     * @return Were all mana sources found?
     */
    private static Multimap<ManaCostShard, SpellAbility> groupAndOrderToPayShards(final Player ai, final ListMultimap<Integer, SpellAbility> manaAbilityMap,
            final ManaCostBeingPaid cost) {
        // EnumMap-backed so keySet()/entries() iterate in ManaCostShard declaration order rather
        // than the enum's identity-hash order (which varies per JVM run). sortManaAbilities and
        // getNextShardToPay walk this keySet, so a nondeterministic order there made the AI's
        // choice of which source to tap - and thus its whole line of play - nondeterministic.
        SetMultimap<ManaCostShard, SpellAbility> res =
                MultimapBuilder.enumKeys(ManaCostShard.class).linkedHashSetValues().build();

        // filter abilities add their own cost to the cost when used, so keep sources at hand for it
        final List<ManaCostShard> shards = Lists.newArrayList(cost.getDistinctShards());
        boolean hasGenericFilters = false;
        for (final SpellAbility m : manaAbilityMap.get(ManaAtom.GENERIC)) {
            final ManaCost toActivate = getManaCostToActivate(m);
            if (toActivate == null) {
                continue;
            }
            hasGenericFilters |= toActivate.getGenericCost() > 0;
            for (final ManaCostShard shard : toActivate) {
                if (!shards.contains(shard)) {
                    shards.add(shard);
                }
            }
        }
        if ((cost.getGenericManaAmount() > 0 || cost.hasAnyKind(ManaAtom.OR_2_GENERIC) || hasGenericFilters) && manaAbilityMap.containsKey(ManaAtom.GENERIC)) {
            res.putAll(ManaCostShard.GENERIC, manaAbilityMap.get(ManaAtom.GENERIC));
        }

        // loop over cost parts
        for (ManaCostShard shard : shards) {
            if (DEBUG_MANA_PAYMENT) {
                System.out.println("DEBUG_MANA_PAYMENT: shard = " + shard);
            }
            if (shard == ManaCostShard.S) {
                res.putAll(shard, manaAbilityMap.get(ManaAtom.IS_SNOW));
                continue;
            }

            if (shard.isOr2Generic()) {
                Integer colorKey = (int) shard.getColorMask();
                if (manaAbilityMap.containsKey(colorKey)) {
                    res.putAll(shard, manaAbilityMap.get(colorKey));
                }
                if (manaAbilityMap.containsKey(ManaAtom.GENERIC)) {
                    res.putAll(shard, manaAbilityMap.get(ManaAtom.GENERIC));
                }
                continue;
            }

            if (shard == ManaCostShard.GENERIC) {
                continue;
            }

            for (Integer colorint : manaAbilityMap.keySet()) {
                // apply mana color change matrix here
                if (ai.getManaPool().canPayForShardWithColor(shard, colorint.byteValue())) {
                    for (SpellAbility sa : manaAbilityMap.get(colorint)) {
                        if (!res.get(shard).contains(sa)) {
                            res.put(shard, sa);
                        }
                    }
                }
            }
        }

        return res;
    }

    /**
     * Calculate the ManaCost for the given SpellAbility.
     * @param sa The SpellAbility to calculate for.
     * @param test test
     * @param extraMana extraMana
     * @return ManaCost
     */
    public static ManaCostBeingPaid calculateManaCost(final Cost cost, final SpellAbility sa, final Player payer, final boolean test, final int extraMana, final boolean effect) {
        // Moxgate 0016 part 3 (br-20261014-cr2510): in TEST mode X arrives only as extraMana, never on the SA,
        // so a cost adjustment that reads the host's mana value (Card.getCMC counts X from the cast SA's
        // xManaCostPaid) priced every probe as if X were 0: Reidane's 'MV >= 4 costs {2} more' was invisible
        // and X=13 was certified on 15 mana when the real cast (PlaySpellAbility sets X before adjusting)
        // needed 17. Publish the candidate X on the SA for the duration of the probe and restore it exactly.
        // Retire when upstream sets X on the SA in test mode.
        if (!test || extraMana <= 0 || cost == null || cost.getTotalMana().countX() <= 0) {
            return calculateManaCostImpl(cost, sa, payer, test, extraMana, effect);
        }
        final SpellAbility xRoot = sa.getRootAbility();
        final Card xHost = sa.getHostCard();
        final SpellAbility castSA = xHost == null ? null : xHost.getCastSA();
        final Integer savedSa = sa.getXManaCostPaid();
        final Integer savedRoot = xRoot.getXManaCostPaid();
        final Integer savedCast = castSA == null ? null : castSA.getXManaCostPaid();
        sa.setXManaCostPaid(extraMana);
        xRoot.setXManaCostPaid(extraMana);
        if (castSA != null) {
            castSA.setXManaCostPaid(extraMana);
        }
        try {
            return calculateManaCostImpl(cost, sa, payer, test, extraMana, effect);
        } finally {
            if (castSA != null) {
                castSA.setXManaCostPaid(savedCast);
            }
            xRoot.setXManaCostPaid(savedRoot);
            sa.setXManaCostPaid(savedSa);
        }
    }

    private static ManaCostBeingPaid calculateManaCostImpl(final Cost cost, final SpellAbility sa, final Player payer, final boolean test, final int extraMana, final boolean effect) {
        Card host = sa.getHostCard();
        Zone castFromBackup = null;
        if (test && sa.isSpell() && !host.isInZone(ZoneType.Stack)) {
            castFromBackup = host.getCastFrom();
            host.setCastFrom(host.getLastKnownZone());
        }

        Cost payCosts;
        if (test) {
            payCosts = CostAdjustment.adjust(cost, sa, effect);
            // NOTE: this used to null sa.maxWaterbend here "to prevent asking Human when
            // only predicting" -- a destructive wipe of live SpellAbility state that
            // outlived the prediction and killed the real payment's tap-creatures window
            // (br-20260830-spirit-water-revival-waterbend-cost). The suppression now
            // lives, scoped and side-effect free, in CostAdjustment.adjustCostByWaterbend
            // (test && human payer skips the chooser).
        } else {
            // when not testing CostPayment already handled raise
            payCosts = cost;
        }
        CostPartMana manapart = payCosts != null ? payCosts.getCostMana() : null;
        final ManaCost mana = payCosts != null ? ( manapart == null ? ManaCost.ZERO : manapart.getManaCostFor(sa) ) : ManaCost.NO_COST;

        ManaCostBeingPaid manaCost = new ManaCostBeingPaid(mana);

        // Tack xMana Payments into mana here if X is a set value
        if (manaCost.getXcounter() > 0 || extraMana > 0) {
            int manaToAdd = 0;
            int xCounter = manaCost.getXcounter();
            if (test && extraMana > 0) {
                final int multiplicator = Math.max(xCounter, 1);
                manaToAdd = extraMana * multiplicator;
            } else {
                manaToAdd = AbilityUtils.calculateAmount(host, sa.getParamOrDefault("XAlternative", "X"), sa) * xCounter;
            }

            if (manaToAdd < 1 && payCosts != null && payCosts.getCostMana().getXMin() > 0) {
                // AI cannot really handle X costs properly but this keeps AI from violating rules
                manaToAdd = 1;
            }

            String xColor = sa.getXColor();
            if (xColor == null) {
                xColor = "1";
            }
            if (host.hasKeyword("Spend only colored mana on X. No more than one mana of each color may be spent this way.")) {
                xColor = "WUBRGX";
            }
            if (xCounter > 0) {
                manaCost.setXManaCostPaid(manaToAdd / xCounter, xColor);
            } else {
                manaCost.increaseShard(ManaCostShard.parseNonGeneric(xColor), manaToAdd);
            }

            if (!test) {
                sa.setXManaCostPaid(manaToAdd / xCounter);
            }
        }

        CostAdjustment.adjust(manaCost, sa, payer, null, test, effect);

        if ("NumTimes".equals(sa.getParam("Announce"))) { // e.g. the Adversary cycle
            ManaCost mkCost = sa.getPayCosts().getTotalMana();
            ManaCost mCost = ManaCost.ZERO;
            for (int i = 0; i < 10; i++) {
                mCost = ManaCost.combine(mCost, mkCost);
                ManaCostBeingPaid mcbp = new ManaCostBeingPaid(mCost);
                if (!canPayManaCost(mcbp, sa, sa.getActivatingPlayer(), true)) {
                    host.setSVar("NumTimes", "Number$" + i);
                    break;
                }
            }
        }

        if (test && sa.isSpell() && !host.isInZone(ZoneType.Stack)) {
            host.setCastFrom(castFromBackup);
        }

        return manaCost;
    }

    // This method can be used to estimate the total amount of mana available to the player,
    // including the mana available in that player's mana pool
    public static int getAvailableManaEstimate(final Player p) {
        return getAvailableManaEstimate(p, true);
    }
    public static int getAvailableManaEstimate(final Player p, final boolean checkPlayable) {
        int availableMana = 0;

        final CardCollectionView manaZones = CardCollection.combine(p.getCardsIn(ZoneType.Battlefield), p.getCardsIn(ZoneType.Command));
        final List<Card> srcs = CardLists.filter(manaZones, c -> !c.getManaAbilities().isEmpty());

        int maxProduced = 0;
        int producedWithCost = 0;
        int lifeSpent = 0;
        boolean hasSourcesWithNoManaCost = false;

        for (Card src : srcs) {
            maxProduced = 0;
            int lifeSpentByBest = 0;

            for (SpellAbility ma : src.getManaAbilities()) {
                ma.setActivatingPlayer(p);
                // mana that needs a sacrifice only counts when something that costs next to nothing can be given up
                if (!checkPlayable || ma.canPlay()) {
                    if (ManaSacrifice.isSacrificeMana(ma) && !ManaSacrifice.hasExpendableFodder(p, ma)) {
                        continue;
                    }
                    int costsToActivate = getManaToActivate(ma);
                    int producedTotal = -costsToActivate;
                    // a sub-ability can make the mana instead, when the first part's condition isn't met
                    for (SpellAbility part = ma; part != null; part = part.getSubAbility()) {
                        producedTotal += part.amountOfManaGenerated(true);
                    }
                    int lifeSpentByAbility = 0;
                    final int lifeCost = getLifeCost(ma);
                    if (lifeCost > 0) {
                        final int uses = maxLifeManaUses(p, ma, lifeSpent);
                        if (uses == 0) {
                            continue;
                        }
                        producedTotal *= uses;
                        lifeSpentByAbility = lifeCost * uses;
                    }

                    if (costsToActivate > 0) {
                        producedWithCost += producedTotal;
                    } else if (!hasSourcesWithNoManaCost) {
                        hasSourcesWithNoManaCost = true;
                    }

                    if (producedTotal > maxProduced || producedTotal == maxProduced && lifeSpentByAbility < lifeSpentByBest) {
                        maxProduced = producedTotal;
                        lifeSpentByBest = lifeSpentByAbility;
                    }
                }
            }

            availableMana += maxProduced;
            lifeSpent += lifeSpentByBest;
        }

        availableMana += p.getManaPool().totalMana();

        if (producedWithCost > 0 && !hasSourcesWithNoManaCost) {
            availableMana -= producedWithCost; // probably can't activate them, no other mana available
        }

        return availableMana;
    }

    /**
     * Renewable mana sources expected to remain available on the AI's next turn. Only battlefield permanents with
     * reusable mana abilities count: Command-zone effects such as Channel are temporary, cards in hand are not yet
     * sources, and one-shot sacrifice sources cannot be assumed to survive until the next turn.
     */
    public static CardCollection getManaSourcesForNextTurn(final Player ai) {
        final CardCollection sources = new CardCollection();
        if (ai == null) {
            return sources;
        }
        for (final Card c : ai.getCardsIn(ZoneType.Battlefield)) {
            for (final SpellAbility ability : getAIPlayableMana(c)) {
                final Cost cost = ability.getPayCosts();
                if (cost != null && cost.isReusuableResource()) {
                    sources.add(c);
                    break;
                }
            }
        }
        return sources;
    }

    public static CardCollection getAvailableManaSources(final Player ai, final boolean checkPlayable) {
        final CardCollectionView list = CardCollection.combine(ai.getCardsIn(ZoneType.Battlefield), ai.getCardsIn(ZoneType.Hand),
                ai.getCardsIn(ZoneType.Command));
        final List<Card> manaSources = CardLists.filter(list, c -> {
            for (final SpellAbility am : getAIPlayableMana(c)) {
                am.setActivatingPlayer(ai);
                if (!checkPlayable || (am.canPlay() && am.checkRestrictions(ai))) {
                    return true;
                }
            }
            return false;
        });

        final CardCollection sortedManaSources = new CardCollection();
        if (manaSources.isEmpty()) {
            return sortedManaSources;
        }

        final CardCollection otherManaSources = new CardCollection();
        final CardCollection useLastManaSources = new CardCollection();
        final CardCollection colorlessManaSources = new CardCollection();
        final CardCollection oneManaSources = new CardCollection();
        final CardCollection twoManaSources = new CardCollection();
        final CardCollection threeManaSources = new CardCollection();
        final CardCollection fourManaSources = new CardCollection();
        final CardCollection fiveManaSources = new CardCollection();
        final CardCollection anyColorManaSources = new CardCollection();

        // Sort mana sources
        // 1. Use lands that can only produce colorless mana without
        // drawback/cost first
        // 2. Search for mana sources that have a certain number of abilities
        // 3. Use lands that produce any color many
        // 4. all other sources (creature, costs, drawback, etc.)

        final boolean canDieToTapDamage = ai.canLoseLife() && !ai.cantLoseForZeroOrLessLife();
        final boolean humanPayer = isHumanPayer(ai);
        for (Card card : manaSources) {
            // exclude creature sources that will tap as a part of an attack declaration
            if (card.isCreature()) {
                if (card.getGame().getPhaseHandler().is(PhaseType.COMBAT_DECLARE_ATTACKERS, ai)) {
                    Combat combat = card.getGame().getCombat();
                    if (combat.getAttackers().indexOf(card) != -1 && !card.hasKeyword(Keyword.VIGILANCE)) {
                        continue;
                    }
                }
            }
            // exclude cards that will deal lethal damage when tapped
            if (canDieToTapDamage) {
                boolean dealsLethalOnTap = false;
                for (Trigger t : card.getTriggers()) {
                    if (t.getMode() == TriggerType.Taps || t.getMode() == TriggerType.TapsForMana) {
                        SpellAbility trigSa = t.getOverridingAbility();
                        if (trigSa.getApi() == ApiType.DealDamage && trigSa.getParamOrDefault("Defined", "").equals("You")) {
                            int numDamage = AbilityUtils.calculateAmount(card, trigSa.getParam("NumDmg"), null);
                            numDamage = ai.staticReplaceDamage(numDamage, card, false);
                            if (ai.getLife() <= numDamage) {
                                dealsLethalOnTap = true;
                                break;
                            }
                        }
                    }
                }
                if (dealsLethalOnTap) {
                    if (!humanPayer) {
                        continue;
                    }
                    // moxgate 0016 part 10 (br-20261106-8jnrdt): tapping a land that hurts you is legal at any life total (the loss is
                    // the state-based action, CR 704.5a); a HUMAN decides for themselves, so the source stays in the pool, tapped last.
                    useLastManaSources.add(card);
                    continue;
                }
            }

            if (card.isCreature() || card.isEnchanted()) {
                otherManaSources.add(card);
                continue; // don't use creatures before other permanents
            }

            int usableManaAbilities = 0;
            boolean needsLimitedResources = false;
            boolean unpreferredCost = false;
            boolean producesAnyColor = false;
            boolean dislikedDrawback = false;
            final List<SpellAbility> manaAbilities = getAIPlayableMana(card);

            for (final SpellAbility m : manaAbilities) {
                final SpellAbility made = moxProducer(m);
                if (made != null && made.getManaPart().isAnyMana()) {
                    producesAnyColor = true;
                }

                final Cost cost = m.getPayCosts();

                if (cost != null) {
                    // if the AI can't pay the additional costs skip the mana ability
                    m.setActivatingPlayer(ai);
                    if (!CostPayment.canPayAdditionalCosts(m.getPayCosts(), m, false)) {
                        continue;
                    }

                    if (!cost.isReusuableResource()) {
                        for (CostPart part : cost.getCostParts()) {
                            if (part instanceof CostSacrifice && !part.payCostFromSource()) {
                                unpreferredCost = true;
                            }
                        }
                        needsLimitedResources = !unpreferredCost;
                    }
                }

                AbilitySub sub = m.getSubAbility();
                // We really shouldn't be hardcoding names here. ChkDrawback should just return true for them
                if (sub != null && !card.getName().equals("Pristine Talisman") && !card.getName().equals("Zhur-Taa Druid")) {
                    if (!SpellApiToAi.Converter.get(sub).chkDrawbackWithSubs(ai, sub).willingToPlay()) {
                        if (!humanPayer) {
                            continue;
                        }
                        // moxgate 0016 part 10: the AI's dislike of a drawback only ORDERS a human's sources (tapped last); it never
                        // removes one (Forge Truth: no AI guess in a human's affordability).
                        dislikedDrawback = true;
                    }
                    needsLimitedResources = true; // TODO: check for good drawbacks (gainLife)
                }
                usableManaAbilities++;
            }

            if (unpreferredCost || dislikedDrawback) {
                useLastManaSources.add(card);
            } else if (needsLimitedResources) {
                otherManaSources.add(card);
            } else if (producesAnyColor) {
                anyColorManaSources.add(card);
            } else if (usableManaAbilities == 1) {
                if (moxMade(manaAbilities.get(0)).equals("C")) {
                    colorlessManaSources.add(card);
                } else {
                    oneManaSources.add(card);
                }
            } else if (usableManaAbilities == 2) {
                twoManaSources.add(card);
            } else if (usableManaAbilities == 3) {
                threeManaSources.add(card);
            } else if (usableManaAbilities == 4) {
                fourManaSources.add(card);
            } else {
                fiveManaSources.add(card);
            }
        }
        sortedManaSources.addAll(sortedManaSources.size(), colorlessManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), oneManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), twoManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), threeManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), fourManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), fiveManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), anyColorManaSources);
        //use better creatures later
        ComputerUtilCard.sortByEvaluateCreature(otherManaSources);
        Collections.reverse(otherManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), otherManaSources);
        // This should be things like sacrifice other stuff.
        ComputerUtilCard.sortByEvaluateCreature(useLastManaSources);
        Collections.reverse(useLastManaSources);
        sortedManaSources.addAll(sortedManaSources.size(), useLastManaSources);

        if (DEBUG_MANA_PAYMENT) {
            System.out.println("DEBUG_MANA_PAYMENT: sortedManaSources = " + sortedManaSources);
        }
        return sortedManaSources;
    }

    /**
     * moxgate 0016 part 10 (br-20261106-8jnrdt): true when a HUMAN decides for {@code payer}. {@link Player#getDecidingController()}
     * ignores the temporary AI controller the host's Auto button swaps in to run this solver (patch 0041), so the Auto
     * payment and the affordability probe agree about who is paying. The AI-appetite filters in this class (a drawback it
     * dislikes, life it will not spend) belong to an AI seat's own choices only.
     */
    static boolean isHumanPayer(final Player payer) {
        return payer != null && !payer.getDecidingController().isAI();
    }

    /** moxgate 0016 part 10: every life-payment part of {@code cost} is payable by {@code payer} under the game's own rule
     *  ({@link Player#canPayLife}: life at least the amount, CR 119.4, and no "can't pay life" effect). */
    private static boolean humanCanPayLifeParts(final Player payer, final Cost cost, final SpellAbility ability) {
        if (cost == null) {
            return true;
        }
        for (final CostPart part : cost.getCostParts()) {
            if (part instanceof CostPayLife && (!part.canPay(ability, payer, false)
                    || payer.getLife() - ((CostPayLife) part).getAbilityAmount(ability) < humanLifeFloor(payer))) {
                return false;
            }
        }
        return true;
    }

    private static final ThreadLocal<Integer> RESERVED_LIFE = ThreadLocal.withInitial(() -> 0);

    /** moxgate 0016 part 11: runs {@code body} (a TEST solve of the rest of a cost) with {@code life} already spoken for by Phyrexian /
     *  life-instead pips the planner pays itself. */
    static <T> T withReservedLife(final int life, final java.util.function.Supplier<T> body) {
        final int was = RESERVED_LIFE.get();
        RESERVED_LIFE.set(life);
        try {
            return body.get();
        } finally {
            RESERVED_LIFE.set(was);
        }
    }

    private static final ThreadLocal<Integer> LIFE_FLOOR = ThreadLocal.withInitial(() -> 0);

    /**
     * moxgate 0016 part 18 (br-20261202-channel-fireball-x-capped): runs {@code body} with a HUMAN payer's life payments (a
     * life cost such as Channel's, Phyrexian and "pay 2 life instead" pips) counted only down to {@code floor} life left.
     * The default is 0: paying your last life is LEGAL (CR 119.4), and every offer and payment gate keeps counting it. The
     * host raises the floor to 1 while it computes the largest X it SUGGESTS, so the offered maximum never walks the player
     * into losing; an effect that stops the loss (Platinum Angel, CR 104.3b) lifts it again ({@link #humanLifeFloor}).
     */
    public static <T> T withLifeFloor(final int floor, final java.util.function.Supplier<T> body) {
        final int was = LIFE_FLOOR.get();
        LIFE_FLOOR.set(floor);
        try {
            return body.get();
        } finally {
            LIFE_FLOOR.set(was);
        }
    }

    /** The life a HUMAN payer must keep after the life payments counted so far: the ambient floor, or 0 when they cannot
     *  lose for it ({@link Player#cantLoseForZeroOrLessLife}). */
    static int humanLifeFloor(final Player payer) {
        return payer.cantLoseForZeroOrLessLife() ? 0 : LIFE_FLOOR.get();
    }

    /** moxgate 0016 part 6: mana abilities the stock solver must not use inside {@link #avoiding}. */
    private static final ThreadLocal<java.util.Set<SpellAbility>> AVOIDED = new ThreadLocal<>();

    /**
     * Runs {@code body} with the given mana abilities (by identity) invisible to the stock solver, so a caller that
     * knows a better payment (ManaPlanner: no painland damage when a filter land pays the same) can steer it ability
     * by ability. A card's OTHER mana abilities stay available (Caves of Koilos still taps for {C}).
     */
    public static <T> T avoiding(final java.util.Collection<SpellAbility> abilities, final java.util.function.Supplier<T> body) {
        final java.util.Set<SpellAbility> was = AVOIDED.get();
        final java.util.Set<SpellAbility> now = java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
        if (was != null) {
            now.addAll(was);
        }
        now.addAll(abilities);
        AVOIDED.set(now);
        try {
            return body.get();
        } finally {
            if (was == null) {
                AVOIDED.remove();
            } else {
                AVOIDED.set(was);
            }
        }
    }

    private static ListMultimap<Integer, SpellAbility> groupSourcesByManaColor(final Player ai, boolean checkPlayable) {
        final ListMultimap<Integer, SpellAbility> manaMap = ArrayListMultimap.create();
        final Game game = ai.getGame();

        for (final Card sourceCard : getAvailableManaSources(ai, checkPlayable)) {
            if (DEBUG_MANA_PAYMENT) {
                System.out.println("DEBUG_MANA_PAYMENT: groupSourcesByManaColor sourceCard = " + sourceCard);
            }
            for (final SpellAbility m : getAIPlayableMana(sourceCard)) {
                if (DEBUG_MANA_PAYMENT) {
                    System.out.println("DEBUG_MANA_PAYMENT: groupSourcesByManaColor m = " + m);
                }
                m.setActivatingPlayer(ai);
                if (AVOIDED.get() != null && AVOIDED.get().contains(m)) {
                    continue;
                }
                if (checkPlayable && !m.canPlay()) {
                    continue;
                }

                // don't kill yourself
                // moxgate 0016 part 10 (br-20261106-8jnrdt): both "dangerous" judgements below are the AI's own risk appetite. For a
                // HUMAN payer they are deleted (Forge Truth: affordability is the engine's rule, not an AI guess): a life
                // payment needs only life >= the amount (CR 119.4, the cost's own canPay), a damaging rider is not a cost
                // (CR 605.3b), and a player at 0 or less life loses only by the state-based action (CR 704.5a).
                final Cost abCost = m.getPayCosts();
                final boolean humanPayer = isHumanPayer(ai);
                if (humanPayer ? !humanCanPayLifeParts(ai, abCost, m) : !ComputerUtilCost.checkLifeCost(ai, abCost, sourceCard, 1, m)) {
                    continue;
                }

                // don't use abilities with dangerous drawbacks
                // TODO this has already been checked earlier
                AbilitySub sub = m.getSubAbility();
                if (!humanPayer && sub != null && !SpellApiToAi.Converter.get(sub).chkDrawbackWithSubs(ai, sub).willingToPlay()) {
                    continue;
                }

                manaMap.put(ManaAtom.GENERIC, m);

                // moxgate 0016 part 7 (br-20261102-f2wodw): a TapsForMana trigger adds mana of ITS colour when this
                // ability is used (Utopia Sprawl's chosen colour, Fertile Ground's any colour), so the source can pay
                // that colour's shards. Stock read only what the ability itself makes: an enchanted Forest was never
                // offered for {B}, and a hand that only the Sprawl's black could cast read as nothing castable.
                for (final byte added : moxTriggerAddedColors(m, ai)) {
                    if (!manaMap.get((int) added).contains(m)) {
                        manaMap.put((int) added, m);
                    }
                }

                SpellAbility tail = m;
                while (tail != null) {
                    AbilityManaPart mp = tail.getManaPart();
                    if (mp != null && tail.metConditions()) {
                        // TODO Replacement Check currently doesn't work for reflected colors

                        // setup produce mana replacement effects
                        String origin = mp.getOrigProduced();
                        // moxgate (br-20261031-m7j21z): the colours read below are letters. A combo source's own text is
                        // not ("Combo ColorIdentity" holds none, "Combo Any" only the C of "Combo"), so under ANY
                        // produce-mana replacement (Nyxbloom Ancient, Mana Reflection) Arcane Signet was mapped to
                        // colourless alone and {G}{G} read unpayable beside a board that makes {G}{G}{G}.
                        final String madeColours = mp.isComboMana() ? mp.getComboColors(tail) : origin;
                        final Map<AbilityKey, Object> repParams = AbilityKey.mapFromAffected(sourceCard);
                        repParams.put(AbilityKey.Mana, manaForReplacementCheck(origin, tail));
                        repParams.put(AbilityKey.Activator, ai);
                        repParams.put(AbilityKey.AbilityMana, m); // RootAbility

                        List<ReplacementEffect> reList = game.getReplacementHandler().getReplacementList(ReplacementType.ProduceMana, repParams, ReplacementLayer.Other);

                        if (reList.isEmpty()) {
                            Set<String> reflectedColors = CardUtil.getReflectableManaColors(m);
                            // find possible colors
                            for (MagicColor.Color color : MagicColor.Color.values()) {
                                if (mp.canProduce(color.getShortName(), tail) || reflectedColors.contains(color.getName())) {
                                    manaMap.put((int) ManaAtom.fromName(color.getName()), m);
                                }
                            }
                        } else {
                            // try to guess the color the mana gets replaced to
                            for (ReplacementEffect re : reList) {
                                SpellAbility o = re.getOverridingAbility();
                                String replaced = madeColours;
                                if (o == null || o.getApi() != ApiType.ReplaceMana) {
                                    continue;
                                }
                                if (o.hasParam("ReplaceMana")) {
                                    replaced = o.getParam("ReplaceMana");
                                } else if (o.hasParam("ReplaceType")) {
                                    String color = o.getParam("ReplaceType");
                                    for (byte c : MagicColor.WUBRGC) {
                                        String s = MagicColor.toShortString(c);
                                        replaced = replaced.replace(s, color);
                                    }
                                } else if (o.hasParam("ReplaceColor")) {
                                    String color = o.getParam("ReplaceColor");
                                    // "Chosen" is a placeholder for the replacement host's chosen
                                    // color (Hall of Gemstone). Left unresolved it poisons the map:
                                    // "G".replace("G", "Chosen") contains no WUBRG letter but DOES
                                    // contain "C", so every land classified here read as
                                    // colorless-only and nothing colored was ever castable while
                                    // the effect was active (br-20260830-hall-of-gemstone-chosen-color).
                                    // Resolve it exactly the way ReplaceManaEffect does at
                                    // production time; an unknowable pick maps NOTHING, which is
                                    // faithful (production would replace to an unparseable literal).
                                    if ("Chosen".equals(color)) {
                                        Card reHost = o.getHostCard();
                                        if (reHost == null || !reHost.hasChosenColor()) {
                                            continue;
                                        }
                                        color = MagicColor.toShortString(reHost.getChosenColor());
                                    } else {
                                        color = MagicColor.toShortString(color);
                                    }
                                    if (o.hasParam("ReplaceOnly")) {
                                        replaced = replaced.replace(o.getParam("ReplaceOnly"), color);
                                    } else {
                                        for (byte c : MagicColor.WUBRG) {
                                            String s = MagicColor.toShortString(c);
                                            replaced = replaced.replace(s, color);
                                        }
                                    }
                                }

                                for (byte color : MagicColor.WUBRG) {
                                    if ("Any".equals(replaced) || replaced.contains(MagicColor.toShortString(color))) {
                                        manaMap.put((int)color, m);
                                    }
                                }

                                if (replaced.contains("C")) {
                                    manaMap.put(ManaAtom.COLORLESS, m);
                                }
                            }
                        }
                    }
                    tail = tail.getSubAbility();
                }

                if (m.getHostCard().isSnow()) {
                    manaMap.put(ManaAtom.IS_SNOW, m);
                }
                if (DEBUG_MANA_PAYMENT) {
                    System.out.println("DEBUG_MANA_PAYMENT: groupSourcesByManaColor manaMap  = " + manaMap);
                }
            } // end of mana abilities loop
        } // end of mana sources loop

        return manaMap;
    }

    /**
     * <p>
     * determineLeftoverMana.
     * </p>
     *
     * @param sa
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @param player
     *            a {@link forge.game.player.Player} object.
     * @return a int.
     * @since 1.0.15
     */
    public static int determineLeftoverMana(final SpellAbility sa, final Player player, final boolean effect) {
        int max = 99;
        if (sa.hasParam("XMax")) {
            max = Math.min(max, AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("XMax"), sa));
        }
        if (sa.hasParam("AIXMax")) {
            // when maximum depends on X calculate once before to avoid running more expensive checks for higher limit
            sa.setXManaCostPaid(max);
            max = Math.min(max, AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("AIXMax"), sa));
        }
        for (int i = 1; i <= max; i++) {
            if (!canPayManaCost(sa.getRootAbility(), player, i, effect)) {
                return i - 1;
            }
        }
        return max;
    }

    /**
     * <p>
     * determineLeftoverMana.
     * </p>
     *
     * @param sa
     *            a {@link forge.game.spellability.SpellAbility} object.
     * @param player
     *            a {@link forge.game.player.Player} object.
     * @param shardColor
     *            a mana shard to specifically test for.
     * @return a int.
     * @since 1.5.59
     */
    public static int determineLeftoverMana(final SpellAbility sa, final Player player, final String shardColor, final boolean effect) {
        ManaCost origCost = sa.getRootAbility().getPayCosts().getTotalMana();

        String shardSurplus = shardColor;
        for (int i = 1; i < 100; i++) {
            ManaCost extra = new ManaCost(shardSurplus);
            if (!canPayManaCost(new ManaCostBeingPaid(ManaCost.combine(origCost, extra)), sa, player, effect)) {
                return i - 1;
            }
            shardSurplus += " " + shardColor;
        }
        return 99;
    }

    /** Life paid by a mana ability (Channel and effects like it). */
    private static int getLifeCost(final SpellAbility sa) {
        if (sa == null || sa.getPayCosts() == null) {
            return 0;
        }
        int amount = 0;
        for (final CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof CostPayLife payLife) {
                amount += payLife.getAbilityAmount(sa);
            }
        }
        return amount;
    }

    /** Whether a mana ability with a life cost can be activated repeatedly without tapping or consuming another resource. */
    private static boolean isRepeatableLifeManaAbility(final SpellAbility sa) {
        if (sa == null || sa.getPayCosts() == null || sa.getPayCosts().hasTapCost()) {
            return false;
        }
        boolean paysLife = false;
        for (final CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof CostPayLife) {
                paysLife = true;
            } else if (!part.isReusable()) {
                return false;
            }
        }
        return paysLife;
    }

    /** Number of life-paid activations that can be counted without spending the player's last life. */
    private static int maxLifeManaUses(final Player player, final SpellAbility sa, final int lifeAlreadySpent) {
        final int lifeCost = getLifeCost(sa);
        if (lifeCost <= 0) {
            return 1;
        }
        // moxgate 0016 part 16: upstream 79f6fc2ec9 keeps the AI from paying its last life; a HUMAN payer may pay life
        // down to 0 (CR 119.4), so the floor applies to AI payers only (br: HumanSelfHarmManaAffordabilityTest).
        int minimumLife = isHumanPayer(player) ? humanLifeFloor(player)
                : sa.hasParam("AILifeThreshold") ? Integer.parseInt(sa.getParam("AILifeThreshold")) : 1;
        if (player.cantLoseForZeroOrLessLife()) {
            minimumLife = 0;
        }
        final int spendable = player.getLife() - lifeAlreadySpent - minimumLife;
        if (spendable < lifeCost) {
            return 0;
        }
        final int once = spendable / lifeCost;
        return isRepeatableLifeManaAbility(sa) ? once : 1;
    }

    /**
     * Test payments do not actually change life totals, so account for life committed to earlier activations here.
     * Otherwise a repeatable source such as Channel either gets used only once or appears to have unlimited life.
     */
    private static boolean canPayTestLifeCost(final Player player, final SpellAbility sa, final int lifeAlreadySpent) {
        final int lifeCost = getLifeCost(sa);
        if (lifeCost <= 0) {
            return true;
        }
        for (final CostPart part : sa.getPayCosts().getCostParts()) {
            if (part instanceof CostPayLife payLife && !payLife.canPay(sa, player, false)) {
                return false;
            }
        }
        // moxgate 0016 part 16: upstream 79f6fc2ec9 keeps the AI from paying its last life; a HUMAN payer may pay life
        // down to 0 (CR 119.4), so the floor applies to AI payers only (br: HumanSelfHarmManaAffordabilityTest).
        int minimumLife = isHumanPayer(player) ? humanLifeFloor(player)
                : sa.hasParam("AILifeThreshold") ? Integer.parseInt(sa.getParam("AILifeThreshold")) : 1;
        if (player.cantLoseForZeroOrLessLife()) {
            minimumLife = 0;
        }
        return player.getLife() - lifeAlreadySpent - lifeCost >= minimumLife;
    }

    /**
     * Moxgate (br-20261107-kes5e2, br-20261107-odk8cg): the link of {@code ma}'s chain that makes the mana of ONE activation: the
     * first link, root first, that has a mana part whose conditions are met, or null when the activation makes none this
     * time. Stock read the ROOT only, so a mana ability whose producing part is a chained SubAbility (CR 605.1a: "choose a
     * player, that player adds {C}") was dropped, and one whose root condition fails ("add {C}; with a luck counter, instead
     * add one mana of any colour": a conditional root plus a conditional sub) was priced at the root's nothing and its
     * any-colour part never got a colour chosen.
     *
     * <p>A link before the producer is transparent only when it makes a CHOICE of recipient the payer can settle in advance
     * (ChoosePlayer, and only while the payer is among its choices and the producing link adds for the chosen player or for
     * "You"). Anything else in front of the mana (Reveal, a die roll, a coin flip, Draw) decides the amount or the colour at
     * resolution, so the ability is not one the solver can price: null, as before.</p>
     */
    public static SpellAbility moxProducer(final SpellAbility ma) {
        if (ma == null) {
            return null;
        }
        final Card host = ma.getHostCard();
        final Player owner = host == null ? null : host.getController();
        final Player before = ma.getActivatingPlayer();
        if (owner == null || before == owner) {
            return moxProducerOf(ma, owner);
        }
        ma.setActivatingPlayer(owner); // conditions read "You": the controller, never a stale opponent from a mana scan
        try {
            return moxProducerOf(ma, owner);
        } finally {
            ma.setActivatingPlayer(before); // a read leaves the ability as it found it
        }
    }

    private static SpellAbility moxProducerOf(final SpellAbility ma, final Player owner) {
        final Card host = ma.getHostCard();
        boolean chose = false; // a ChoosePlayer link was crossed
        boolean chosenPlayerIsPayer = false;
        for (SpellAbility link = ma; link != null; link = link.getSubAbility()) {
            if (link.getManaPart() != null) {
                if (!link.metConditions()) {
                    continue;
                }
                if (!chose) {
                    return link;
                }
                final String defined = link.getParamOrDefault("Defined", "You");
                // the mana goes to someone the payer does not control the choice of: not the payer's mana
                return "You".equals(defined) || ("ChosenPlayer".equals(defined) && chosenPlayerIsPayer) ? link : null;
            }
            if (link.getApi() == ApiType.ChoosePlayer && owner != null && !link.hasParam("Random") && !link.hasParam("Secretly")
                    && !link.hasParam("Protect")) {
                chose = true;
                chosenPlayerIsPayer = !link.hasParam("Choices")
                        || AbilityUtils.getDefinedPlayers(host, link.getParam("Choices"), link).contains(owner);
                continue;
            }
            return null;
        }
        return null;
    }

    // Returns basic mana abilities plus "reflected mana" abilities
    /**
     * <p>
     * getAIPlayableMana.
     * </p>
     *
     * @return a {@link java.util.List} object.
     */
    public static List<SpellAbility> getAIPlayableMana(Card c) {
        final List<SpellAbility> res = new ArrayList<>();
        for (final SpellAbility a : c.getManaAbilities()) {
            // moxgate 0016 part 12: the mana of a chained ability is made by a SubAbility, so the producing link is read
            // (moxProducer), not the root's api: a ChoosePlayer / conditional root (Victory Chimes, Gemstone Caverns) is usable
            if (moxProducer(a) == null) {
                continue;
            }
            // a mana ability that itself costs mana is only usable if it's a simple net-positive
            // moxgate 0016 part 15: costed sources (Signets, filter lands) stay OUT of this list for a HUMAN payer and inside
            // ManaPlanner (0079), which adds them itself. An AI seat runs the stock solver alone, so it gets upstream 2.0.16's
            // isFilterManaAbility admission (br-20261203-soeb8t: Signets and filter lands were invisible to every AI seat).
            final Cost cost = a.getPayCosts();
            if (cost.hasManaCost() && !(isFilterManaAbility(a) && !ManaPlanner.active() && !isHumanPayer(c.getController()))) {
                continue;
            }

            if (a.getRestrictions() != null && a.getRestrictions().isInstantSpeed()) {
                continue;
            }

            if (!res.contains(a)) {
                if (cost.isReusuableResource() && !cost.hasManaCost()) {
                    res.add(0, a);
                } else {
                    res.add(res.size(), a);
                }
            }
        }
        return res;
    }

    /** The pool's mana that may be spent on the ability. */
    private static String floatingMana(final ManaPool pool, final SpellAbility sa) {
        final List<String> mana = new ArrayList<>();
        for (final Mana m : pool) {
            if (m.meetsManaRestrictions(sa)) {
                mana.add(MagicColor.toShortString(m.getColor()));
            }
        }
        return StringUtils.join(mana, ' ');
    }

    /**
     * Amount of mana that has to be paid to activate a mana ability.
     */
    private static int getManaToActivate(final SpellAbility ma) {
        final ManaCost manaCost = getManaCostToActivate(ma);
        return manaCost == null ? 0 : manaCost.getCMC();
    }

    private static ManaCost getManaCostToActivate(final SpellAbility ma) {
        //TODO(correctness) this ignores cost modifiers, but might be too rare for the performance price
        final Cost cost = ma.getPayCosts();
        return cost == null || !cost.hasManaCost() ? null : cost.getCostMana().getMana();
    }

    /**
     * A "filter" mana ability is a plain "{cost}, {T}: Add ..." that produces more mana than it costs,
     * such as the Signets and the Odyssey and Shadowmoor filter lands. Those are the only mana abilities
     * with a mana cost that the AI knows how to pay for.
     */
    private static boolean isFilterManaAbility(final SpellAbility ma) {
        if (ma.getApi() != ApiType.Mana || ma.getSubAbility() != null) {
            return false;
        }
        final Cost cost = ma.getPayCosts();
        final ManaCost manaCost = cost.getCostMana().getMana();
        if (manaCost.countX() > 0 || manaCost.getCMC() <= 0) {
            return false;
        }
        for (final CostPart part : cost.getCostParts()) {
            if (!(part instanceof CostPartMana) && !(part instanceof CostTap)) {
                return false;
            }
        }
        final AbilityManaPart mp = ma.getManaPart();
        if (mp == null || mp.isAnyMana() || mp.isSpecialMana() || mp.getOrigProduced().contains("Chosen")) {
            return false;
        }
        final int amount = AbilityUtils.calculateAmount(ma.getHostCard(), ma.getParamOrDefault("Amount", "1"), ma);
        // moxgate 0016 (engine limits 0141): saturating (two colours x an Amount past 2^30 wraps an int negative)
        final int produced = mp.isComboMana() ? amount : EngineLimits.saturatingTimes(mp.getOrigProduced().split(" ").length, amount);
        return produced > manaCost.getCMC();
    }

    /**
     * Matches list of creatures to shards in mana cost for convoking.
     *
     * @param cost      cost of convoked ability
     * @param list      creatures to be evaluated
     * @param artifacts
     * @param creatures
     * @return map between creatures and shards to convoke
     */
    public static Map<Card, ManaCostShard> getConvokeOrImproviseFromList(final ManaCost cost, List<Card> list, boolean artifacts, boolean creatures) {
        return getConvokeOrImproviseFromList(cost, list, artifacts, creatures, null);
    }

    /** moxgate 0016 (r6 M4/M5): the optimal pip-to-helper assignment of {@link CostAdjustment#assignConvokeOrImprovise},
     *  at most {@code max} helpers (the waterbend cap, CR 701.67) when given. */
    public static Map<Card, ManaCostShard> getConvokeOrImproviseFromList(final ManaCost cost, List<Card> list, boolean artifacts, boolean creatures, Integer max) {
        return CostAdjustment.assignConvokeOrImprovise(cost, list, artifacts, creatures, max);
    }
}
