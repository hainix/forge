package forge.game.cost;

import com.google.common.base.Strings;
import com.google.common.collect.Lists;
import forge.card.CardStateName;
import forge.card.mana.ManaAtom;
import forge.card.mana.ManaCost;
import forge.card.mana.ManaCostShard;
import forge.game.Game;
import forge.game.GameObject;
import forge.game.ability.AbilityKey;
import forge.game.ability.AbilityUtils;
import forge.game.card.*;
import forge.game.keyword.Emerge;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.player.PlayerController.FullControlFlag;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityPredicates;
import forge.game.spellability.TargetChoices;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityMode;
import forge.game.staticability.StaticModeIndex;
import forge.game.trigger.TriggerType;
import forge.game.zone.Zone;
import forge.game.zone.ZoneType;
import org.apache.commons.lang3.StringUtils;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.function.Predicate;

public class CostAdjustment {

    // moxgate 0077: see StaticModeIndex.
    private static final List<ZoneType> COST_STATIC_ZONES = List.of(ZoneType.Battlefield, ZoneType.Stack, ZoneType.Command);
    private static final StaticModeIndex.Spec RAISE_COST_SOURCES =
            new StaticModeIndex.Spec(COST_STATIC_ZONES, StaticAbilityMode.RaiseCost);
    private static final StaticModeIndex.Spec REDUCE_SET_COST_SOURCES =
            new StaticModeIndex.Spec(COST_STATIC_ZONES, StaticAbilityMode.ReduceCost, StaticAbilityMode.SetCost);

    /** moxgate (Forge Truth E1c): set (per thread) by forge-ai's ManaPlanner while it prices a cast; see
     *  {@link #adjustCostByConvokeOrImprovise}. Off everywhere else, so stock behaviour is unchanged. */
    public static final ThreadLocal<Boolean> PLANNER_PRICES_HELPERS = ThreadLocal.withInitial(() -> Boolean.FALSE);

    public static Cost adjust(final Cost cost, final SpellAbility sa, boolean effect) {
        if (sa.isTrigger() || cost == null || effect) {
            sa.setMaxWaterbend(cost);
            return cost;
        }

        final Player activator = sa.getActivatingPlayer();
        final Card host = sa.getHostCard();
        final Game game = activator.getGame();
        Cost result = cost.copy();
        boolean isStateChangeToFaceDown = false;

        if (sa.isSpell()) {
            if (sa.isCastFaceDown() && !host.isFaceDown()) {
                // Turn face down to apply cost modifiers correctly
                host.turnFaceDownNoUpdate();
                isStateChangeToFaceDown = true;
            }

            // Commander Tax there
            if (host.isCommander() && host.getCastFrom() != null && ZoneType.Command.equals(host.getCastFrom().getZoneType())) {
                int n = activator.getCommanderCast(host) * 2;
                if (n > 0) {
                    result.add(new Cost(ManaCost.get(n), false));
                }
            }
        }

        // moxgate 0045: an IDENTITY test into a plain List. Card.equals compares by id and CardCollection
        // dedups by it, so the face-swapped LKI host of a card already in one of these zones (Extus's
        // back face cast from the command zone) counted as "contained" and was never iterated, hiding
        // the other face's own cost statics. A real cast is unaffected: there host IS the zone's card.
        // moxgate 0077: only the cards that carry a static of the mode (StaticModeIndex), in the same order.
        final List<Card> staticSources = new ArrayList<>();
        for (final Card c : StaticModeIndex.sources(game, RAISE_COST_SOURCES)) {
            staticSources.add(c);
        }
        if (staticSources.stream().noneMatch(c -> c == host)) {
            staticSources.add(host);
        }
        final List<StaticAbility> raiseAbilities = Lists.newArrayList();

        // Sort abilities to apply them in proper order
        for (Card c : staticSources) {
            for (final StaticAbility stAb : c.getStaticAbilities()) {
                if (stAb.checkMode(StaticAbilityMode.RaiseCost)) {
                    raiseAbilities.add(stAb);
                }
            }
        }

        if (sa.hasParam("RaiseCost")) {
            String raise = sa.getParam("RaiseCost");
            Cost inc;
            if (sa.hasSVar(raise)) {
                inc = new Cost(ManaCost.get(AbilityUtils.calculateAmount(host, raise, sa)), false);
            } else {
                inc = new Cost(raise, false);
            }
            result.add(inc);
        }

        for (final StaticAbility stAb : raiseAbilities) {
            applyRaiseCostAbility(result, sa, stAb);
        }

        // Reset card state (if changed)
        if (isStateChangeToFaceDown) {
            host.setState(CardStateName.Original, false);
            host.setFaceDown(false);
        }

        sa.setMaxWaterbend(result);

        return result;
    }

    /** moxgate 0045: what {@link #priceForDisplay} returns. */
    public static final class DisplayPrice {
        /** The play's pay-cost as it can be quoted before the player chooses anything: static and SA raises,
         *  commander tax, the SA's own reduction and every deterministic ReduceCost / SetCost static folded
         *  into the (single) mana part. Never the SA's own cost object when anything was folded. */
        public final Cost cost;
        /** False when something the player decides later can still change the price (Convoke, Improvise,
         *  Delve, Assist, Offering, Emerge, waterbend, Spree/Tiered/Escalate/Strive surcharges, or full control asking for a
         *  reducer order / an "up to N less" amount);
         *  {@link #cost} is then the choice-free part only. */
        public final boolean deterministic;
        /** The cost statics that changed this price, each once, in the order they applied: every RaiseCost static that
         *  added to the cost, every ReduceCost static that took something off, and a SetCost static that raised the
         *  floor. {@code getHostCard()} names the permanent responsible. Empty when the price is the printed one; an
         *  SA's own {@code RaiseCost$} / {@code ReduceCost$} param and the commander tax are not statics and are not
         *  listed. What a "this costs {1} more (Thalia)" disclosure names, so no host re-derives which statics apply. */
        public final List<StaticAbility> applied;
        /** The permanents that moved this price and by how much, in the order they applied (see {@link Source}). */
        public final List<Source> sources;

        DisplayPrice(final Cost cost, final boolean deterministic) {
            this(cost, deterministic, Collections.emptyList(), Collections.emptyList());
        }

        DisplayPrice(final Cost cost, final boolean deterministic, final List<StaticAbility> applied,
                final List<Source> sources) {
            this.cost = cost;
            this.deterministic = deterministic;
            this.applied = applied;
            this.sources = sources;
        }

        /** The mana part of {@link #cost} for {@code sa}, or null when the cost has none. */
        public ManaCost mana(final SpellAbility sa) {
            final CostPartMana part = cost == null ? null : cost.getCostMana();
            return part == null ? null : part.getManaCostFor(sa);
        }
    }

    /**
     * moxgate 0045: one permanent that moved a display price, with the mana value it really moved it by (a raise adds it; a
     * reduction takes off what was left to take under the mana floor, CR 118.7). One entry per (permanent, direction),
     * amounts summed. A cost keyword GRANTED to the spell (Witherbloom's affinity for creatures) names the permanent that
     * granted it; one printed on the spell names nothing. What a "costs {1} less (Name)" row quotes, so no host re-derives
     * who changed a price or by how much.
     */
    public static final class Source {
        public final Card card;
        public final boolean raise;
        public final int amount;

        Source(final Card card, final boolean raise, final int amount) {
            this.card = card;
            this.raise = raise;
            this.amount = amount;
        }
    }

    /** moxgate 0045: where the passes record the cost statics that changed the price; set by {@link #priceForDisplay}
     *  only, null everywhere else (a real cast records nothing). */
    private static final ThreadLocal<List<StaticAbility>> APPLIED = new ThreadLocal<>();

    private static void recordApplied(final StaticAbility st) {
        final List<StaticAbility> sink = APPLIED.get();
        if (sink != null && !sink.contains(st)) {
            sink.add(st);
        }
    }

    /** moxgate 0045: per-static mana moved, set by {@link #priceForDisplay} only (see {@link DisplayPrice#amounts}). */
    private static final ThreadLocal<Map<StaticAbility, Integer>> AMOUNTS = new ThreadLocal<>();

    private static void recordAmount(final StaticAbility st, final int amount) {
        final Map<StaticAbility, Integer> sink = AMOUNTS.get();
        if (sink != null && amount > 0) {
            sink.merge(st, amount, Integer::sum);
        }
    }

    private static List<Source> sourcesOf(final List<StaticAbility> applied, final Map<StaticAbility, Integer> amounts,
            final Card spell) {
        final List<Source> out = new ArrayList<>();
        for (final StaticAbility st : applied) {
            final int amount = amounts.getOrDefault(st, 0);
            final Card card = causeOf(st, spell);
            if (amount <= 0 || card == null) {
                continue;
            }
            final boolean raise = st.checkMode(StaticAbilityMode.RaiseCost) || st.checkMode(StaticAbilityMode.SetCost);
            boolean merged = false;
            for (int i = 0; i < out.size() && !merged; i++) {
                final Source s = out.get(i);
                if (s.card.getId() == card.getId() && s.raise == raise) {
                    out.set(i, new Source(card, raise, s.amount + amount));
                    merged = true;
                }
            }
            if (!merged) {
                out.add(new Source(card, raise, amount));
            }
        }
        return out;
    }

    /** The permanent responsible for {@code st}; for a static the spell hosts itself (a cost keyword) the permanent that
     *  granted that keyword, or null when it is printed on the spell. */
    private static Card causeOf(final StaticAbility st, final Card spell) {
        final Card c = st.getHostCard();
        if (c == null || spell == null || c.getId() != spell.getId()) {
            return c;
        }
        for (final KeywordInterface ki : spell.getKeywords()) {
            if (ki.getStatic() != null && ki.getStaticAbilities().contains(st)) {
                return ki.getStatic().getHostCard();
            }
        }
        return null;
    }

    /** moxgate 0045: the keywords whose only job is to change what a spell costs or how it is paid. */
    public static final java.util.Set<String> COST_KEYWORDS =
            java.util.Set.of("Improvise", "Convoke", "Delve", "Affinity", "Undaunted", "Assist");

    /** moxgate 0045: does any permanent or command object hand a cost keyword to a spell on the stack (Witherbloom, Inspiring
     *  Statuary)? Such a grant is invisible on a hand card, so a display guard must not read "no cost static on the board" as
     *  "nothing can change the price". */
    public static boolean boardGrantsCostKeywords(final Game game) {
        for (final Card src : game.getCardsIn(List.of(ZoneType.Battlefield, ZoneType.Command))) {
            for (final StaticAbility st : src.getStaticAbilities()) {
                if (st.hasParam("AddKeyword") && st.hasParam("AffectedZone") && st.checkMode(StaticAbilityMode.Continuous)
                        && ZoneType.listValueOf(st.getParam("AffectedZone")).contains(ZoneType.Stack)) {
                    for (final String kw : st.getParam("AddKeyword").split(" & ")) {
                        if (COST_KEYWORDS.contains(kw.trim().split(":")[0])) {
                            return true;
                        }
                    }
                }
            }
        }
        return false;
    }

    private static int manaValueOf(final Cost cost) {
        final CostPartMana part = cost == null ? null : cost.getCostMana();
        return part == null || part.getMana() == null ? 0 : part.getMana().getCMC();
    }

    /** moxgate 0045: mutable flag handed to the private reduction pass. */
    private static final class DisplayProbe {
        boolean deterministic = true;
    }

    /**
     * moxgate 0045 (Forge Truth): the price to QUOTE for {@code sa} before the player has chosen anything,
     * computed by the engine's own adjustment code so no host re-implements it. Side-effect-free (a
     * read-only pass; see {@link StaticModeIndex#open}); the caller supplies the activating player on the
     * SA and, for a face-swapped play, the SA already re-hosted on the face it will be cast as.
     *
     * <p>What it applies, in the engine's order: {@link #adjust(Cost, SpellAbility, boolean)} (SA
     * {@code RaiseCost}, every {@code RaiseCost} static, commander tax when {@code castFrom} is already
     * the command zone), commander tax for a commander still waiting in the command zone (castFrom is
     * only set on the stack copy during the cast, so {@code adjust} cannot see it at offer time), then the
     * mana-part pass of {@code adjust(ManaCostBeingPaid, ...)}: the SA's own reduction, PowerUp, every
     * {@code ReduceCost} static (the card's own Affinity / Undaunted / EffectZone$ All included, wherever
     * the card is) and the {@code SetCost} floor (Trinisphere). The untargeted price on purpose: nothing
     * the player aims is assumed.</p>
     *
     * <p>Never applied, {@code deterministic=false}: choices the player makes during the cast. The
     * helper / delve / assist / offering / emerge / waterbend reductions are skipped, and a spell carrying
     * a {@code ModeCost} (Spree/Tiered: the raise would count every mode) is quoted at its base cost plus
     * the commander tax. The two choices the engine answers itself without full control (which of several
     * reducers goes first: the first; an {@code UpTo} reducer: its maximum) are answered the same way here
     * and only flag the price as not final when the activator's full-control settings would ask.</p>
     *
     * @return null when the SA has no pay-cost
     */
    public static DisplayPrice priceForDisplay(final SpellAbility sa) {
        final Cost base = sa.getPayCosts();
        final Player activator = sa.getActivatingPlayer();
        if (base == null || activator == null) {
            return base == null ? null : new DisplayPrice(base, true);
        }
        final Card host = sa.getHostCard();
        final Game game = activator.getGame();
        final DisplayProbe probe = new DisplayProbe();
        final List<StaticAbility> applied = new ArrayList<>();
        final List<StaticAbility> outer = APPLIED.get();
        final Map<StaticAbility, Integer> amounts = new java.util.HashMap<>();
        final Map<StaticAbility, Integer> outerAmounts = AMOUNTS.get();
        APPLIED.set(applied);
        AMOUNTS.set(amounts);
        try (StaticModeIndex.Scope ignored = StaticModeIndex.open()) {
            Cost display;
            if (hasModeCost(sa)) {
                display = base;
                probe.deterministic = false;
            } else {
                final Cost adjusted = adjust(base, sa, false);
                display = adjusted != null ? adjusted : base;
                if (hasChoiceDrivenCost(sa, host)) {
                    probe.deterministic = false;
                }
                display = foldDeterministicReductions(display, sa, activator, game, host, probe);
            }
            return new DisplayPrice(addOfferTimeCommanderTax(display, base, sa, activator, game), probe.deterministic, applied, sourcesOf(applied, amounts, host));
        } finally {
            APPLIED.set(outer);
            AMOUNTS.set(outerAmounts);
        }
    }

    /** A Spree / Tiered spell: some sub-ability down the chain has a ModeCost. */
    private static boolean hasModeCost(final SpellAbility sa) {
        for (SpellAbility sub = sa; sub != null; sub = sub.getSubAbility()) {
            if (sub.hasParam("ModeCost")) {
                return true;
            }
        }
        return false;
    }

    /** The cost mechanics whose final amount the player decides at cast time. */
    private static boolean hasChoiceDrivenCost(final SpellAbility sa, final Card host) {
        if (sa.hasParam("TapCreaturesForMana") || (sa.getMaxWaterbend() != null && sa.getMaxWaterbend() > 0)) {
            return true;
        }
        if (!sa.isSpell() || host == null) {
            return false;
        }
        return sa.isOffering() || sa.isEmerge() || host.hasKeyword(Keyword.ASSIST) || host.hasKeyword(Keyword.DELVE)
                || host.hasKeyword(Keyword.CONVOKE) || host.hasKeyword(Keyword.IMPROVISE)
                // modal surcharges: the modes / targets are chosen after the play is offered
                || host.hasKeyword(Keyword.SPREE) || host.hasKeyword(Keyword.TIERED)
                || host.hasKeyword(Keyword.ESCALATE) || host.hasKeyword(Keyword.STRIVE);
    }

    /** Cheap guard: false = no reduction or floor can apply, so the mana pass is not built at all. */
    private static boolean reductionMayApply(final SpellAbility sa, final Card host, final Game game) {
        if (sa.hasParam("ReduceCost") || (sa.isPowerUp() && host.enteredThisTurn())) {
            return true;
        }
        for (final StaticAbility st : host.getStaticAbilities()) {
            if (st.checkMode(StaticAbilityMode.ReduceCost) || st.checkMode(StaticAbilityMode.SetCost)) {
                return true;
            }
        }
        return StaticModeIndex.sources(game, REDUCE_SET_COST_SOURCES).iterator().hasNext();
    }

    private static Cost foldDeterministicReductions(final Cost adjusted, final SpellAbility sa, final Player activator,
            final Game game, final Card host, final DisplayProbe probe) {
        if (!adjusted.hasManaCost() || !reductionMayApply(sa, host, game)) {
            return adjusted;
        }
        final CostPartMana manaPart = adjusted.getCostMana();
        final ManaCost printed = manaPart == null ? null : manaPart.getManaCostFor(sa);
        if (printed == null) {
            return adjusted;
        }
        final ManaCostBeingPaid toPay = new ManaCostBeingPaid(printed);
        adjust(toPay, sa, activator, null, true, false, probe);
        final ManaCost reduced = toPay.toManaCost();
        if (reduced == null || sameCost(reduced, printed)) {
            return adjusted;
        }
        // Not Cost.copyWithDefinedMana: copyWithNoMana() seeds a stray {0} CostPartMana that the defined
        // part is appended AFTER, and getCostMana() returns the first one. Strip it and add exactly one.
        final Cost result = adjusted.copyWithNoMana();
        result.getCostParts().removeIf(cp -> cp instanceof CostPartMana);
        result.getCostParts().add(new CostPartMana(reduced, null));
        return result;
    }

    /** Same generic amount and the same shards, whatever order the shards print in. */
    private static boolean sameCost(final ManaCost a, final ManaCost b) {
        if (a.getGenericCost() != b.getGenericCost()) {
            return false;
        }
        final List<String> left = new ArrayList<>();
        final List<String> right = new ArrayList<>();
        for (final ManaCostShard sh : a) {
            left.add(sh.toString());
        }
        for (final ManaCostShard sh : b) {
            right.add(sh.toString());
        }
        left.sort(null);
        right.sort(null);
        return left.equals(right);
    }

    private static Cost addOfferTimeCommanderTax(final Cost display, final Cost base, final SpellAbility sa,
            final Player activator, final Game game) {
        final Card seen = sa.getHostCard();
        if (seen == null || !sa.isSpell()) {
            return display;
        }
        // The physical card: a face-swapped play is hosted on an LKI copy.
        final Card found = game.findById(seen.getId());
        final Card card = found != null ? found : seen;
        if (!card.isCommander() || !card.isInZone(ZoneType.Command) || card.getCastFrom() != null) {
            return display;
        }
        final int tax = activator.getCommanderCast(card) * 2;
        if (tax <= 0) {
            return display;
        }
        final Cost target = display == base ? base.copy() : display;
        target.add(new Cost(ManaCost.get(tax), sa.isAbility()));
        return target;
    }

    private static void applyRaiseCostAbility(final Cost cost, final SpellAbility sa, final StaticAbility st) {
        final Card hostCard = st.getHostCard();

        if (!checkRequirement(sa, st)) {
            return;
        }

        final String scost = st.getParamOrDefault("Cost", "1");
        int count = 0;

        if (st.hasParam("ForEachShard")) {
            ManaCost mc = ManaCost.ZERO;
            if (sa.isSpell()) {
                mc = sa.getHostCard().getManaCost();
            } else if (sa.isAbility() && sa.getPayCosts().hasManaCost()) {
                // TODO check for AlternateCost$, it should always be part of the activation cost too
                mc = sa.getPayCosts().getCostMana().getMana();
            }
            byte atom = ManaAtom.fromName(st.getParam("ForEachShard").toLowerCase());
            for (ManaCostShard shard : mc) {
                if ((shard.getColorMask() & atom) != 0) {
                    ++count;
                }
            }
        } else if (st.hasParam("Amount")) {
            String amount = st.getParam("Amount");
            if ("Escalate".equals(amount)) {
                SpellAbility tail = sa.getTailAbility();
                if (tail.hasSVar("CharmOrder")) {
                    count = tail.getSVarInt("CharmOrder") - 1;
                }
            } else if ("Strive".equals(amount)) {
                for (TargetChoices tc : sa.getAllTargetChoices()) {
                    count += tc.size();
                }
                --count;
            } else if ("Spree".equals(amount) || "Tiered".equals(amount)) {
                SpellAbility sub = sa;
                while (sub != null) {
                    if (sub.hasParam("ModeCost")) {
                        Cost part = new Cost(sub.getParam("ModeCost"), sa.isAbility(), sa.getHostCard().equals(hostCard));
                        cost.mergeTo(part, count, sa);
                    }
                    sub = sub.getSubAbility();
                }
            } else if (StringUtils.isNumeric(amount)) {
                count = Integer.parseInt(amount);
            } else if (st.hasParam("Relative")) {
                // grab SVar here already to avoid potential collision when SA has one with same name
                count = AbilityUtils.calculateAmount(hostCard, st.hasSVar(amount) ? st.getSVar(amount) : amount, sa);
            } else {
                count = AbilityUtils.calculateAmount(hostCard, amount, st);
            }
        } else {
            // Amount 1 as default
            count = 1;
        }
        count = forge.game.EngineLimits.mana(count); // moxgate 0045 (0141): a raise is at most MANA_PER_ACTIVATION copies of its cost (mergeTo loops once per copy)
        if (count > 0) {
            Cost part = new Cost(scost, sa.isAbility(), sa.getHostCard().equals(hostCard));
            final int before = AMOUNTS.get() == null ? 0 : manaValueOf(cost);
            cost.mergeTo(part, count, sa);
            if (AMOUNTS.get() != null) {
                recordAmount(st, manaValueOf(cost) - before);
            }
            recordApplied(st);
        }
    }

    // If cardsToDelveOut is null, the delved cards are remembered on the host card (and marked usedToPay) and exiled
    // by CostPayment.commitDeferredCosts once the whole cost is paid (moxgate 0096; stock exiled them right here).
    // Otherwise, will return them in cardsToDelveOut and the caller is responsible for that.
    public static boolean adjust(ManaCostBeingPaid cost, final SpellAbility sa, final Player payer, CardCollection cardsToDelveOut, boolean test, boolean effect) {
        return adjust(cost, sa, payer, cardsToDelveOut, test, effect, null);
    }

    /** moxgate 0045 (priceForDisplay): {@code display} non-null = the display-price pass, which makes no
     *  choice for the player: the reducer-order and "up to" choosers are not consulted and the choice-driven
     *  reductions (offering, emerge, assist, delve, convoke, improvise, waterbend) are skipped. */
    private static boolean adjust(ManaCostBeingPaid cost, final SpellAbility sa, final Player payer, CardCollection cardsToDelveOut, boolean test, boolean effect, final DisplayProbe display) {
        if (effect) {
            adjustCostByWaterbend(cost, sa, payer, test);
        }
        if (effect || sa.isTrigger() || sa.isReplacementAbility()) {
            return true;
        }

        final Player activator = sa.getActivatingPlayer();
        final Game game = activator.getGame();
        final Card host = sa.getHostCard();

        boolean isStateChangeToFaceDown = false;
        if (sa.isSpell() && sa.isCastFaceDown() && !host.isFaceDown()) {
            // Turn face down to apply cost modifiers correctly
            host.turnFaceDownNoUpdate();
            isStateChangeToFaceDown = true;
        }

        // moxgate 0045: an IDENTITY test into a plain List. Card.equals compares by id and CardCollection
        // dedups by it, so the face-swapped LKI host of a card already in one of these zones (Extus's
        // back face cast from the command zone) counted as "contained" and was never iterated, hiding
        // the other face's own cost statics. A real cast is unaffected: there host IS the zone's card.
        // moxgate 0077: only the cards that carry a static of the mode (StaticModeIndex), in the same order.
        final List<Card> staticSources = new ArrayList<>();
        for (final Card c : StaticModeIndex.sources(game, REDUCE_SET_COST_SOURCES)) {
            staticSources.add(c);
        }
        if (staticSources.stream().noneMatch(c -> c == host)) {
            staticSources.add(host);
        }
        final List<StaticAbility> reduceAbilities = Lists.newArrayList();
        final List<StaticAbility> setAbilities = Lists.newArrayList();

        // Sort abilities to apply them in proper order
        for (Card c : staticSources) {
            for (final StaticAbility stAb : c.getStaticAbilities()) {
                if (stAb.checkMode(StaticAbilityMode.ReduceCost) && checkRequirement(sa, stAb)) {
                    reduceAbilities.add(stAb);
                }
                else if (stAb.checkMode(StaticAbilityMode.SetCost)) {
                    setAbilities.add(stAb);
                }
            }
        }

        int sumGeneric = 0;
        if (sa.hasParam("ReduceCost")) {
            String cst = sa.getParam("ReduceCost");
            String amt = sa.getParamOrDefault("ReduceAmount", cst);
            int num = AbilityUtils.calculateAmount(host, amt, sa);

            if (sa.hasParam("ReduceAmount") && num > 0) {
                // moxgate 0045 (engine limits 0141): a reduction past the cost's own size is the whole cost, so no more
                // pips than the cost holds are spelled out (and a raise is bounded by MANA_PER_ACTIVATION, so the cost is too)
                cost.subtractManaCost(new ManaCost(Strings.repeat(cst + " ", Math.min(num, Math.max(0, cost.getConvertedManaCost())))));
            } else {
                sumGeneric = forge.game.EngineLimits.saturatingPlus(sumGeneric, num); // moxgate 0045 (0141): saturating
            }
        }
        if (sa.isPowerUp() && host.enteredThisTurn()) {
            // TODO handle hybrid ManaCost
            cost.subtractManaCost(host.getManaCost());
        }

        while (!reduceAbilities.isEmpty()) {
            // moxgate 0045: the display pass takes the engine's own no-prompt answers (first static, "up to" = max,
            // as PlayerControllerHuman gives them without full control) and only flags the price as not final when
            // the player's full-control settings would have asked.
            if (display != null && reduceAbilities.size() > 1
                    && activator.getController().isFullControl(FullControlFlag.ChooseCostOrder)) {
                display.deterministic = false;
            }
            StaticAbility choice = display != null ? reduceAbilities.get(0)
                    : activator.getController().chooseSingleStaticAbility(reduceAbilities);
            reduceAbilities.remove(choice);
            final boolean track = display != null && AMOUNTS.get() != null;
            final int before = track ? cost.getConvertedManaCost() : 0;
            final int generic = applyReduceCostAbility(choice, sa, cost, sumGeneric, display);
            if (track) {
                // a coloured part took its pips right here; the generic part is applied once after the loop and can
                // only take the generic mana still unreduced (the mana floor, CR 118.7), so quote what it really took
                final int room = Math.max(0, cost.getUnpaidShards(ManaCostShard.GENERIC) - sumGeneric);
                recordAmount(choice, (before - cost.getConvertedManaCost()) + Math.min(generic, room));
            }
            sumGeneric = forge.game.EngineLimits.saturatingPlus(sumGeneric, generic); // moxgate 0045 (0141): saturating
        }
        // need to reduce generic extra because of 2 hybrid mana
        cost.decreaseGenericMana(sumGeneric);

        if (sa.isSpell()) {
            for (String pip : sa.getPipsToReduce()) {
                cost.decreaseShard(ManaCostShard.parseNonGeneric(pip), 1);
            }
        }

        if (display == null && sa.isSpell() && sa.isOffering()) {
            adjustCostByOffering(cost, sa, test);
        }
        if (display == null && sa.isSpell() && sa.isEmerge() && sa.getKeyword() instanceof Emerge emerge) {
            adjustCostByEmerge(cost, sa, emerge, test);
        }

        // Set cost (only used by Trinisphere) is applied last
        for (final StaticAbility stAb : setAbilities) {
            applySetCostAbility(stAb, sa, cost);
        }

        if (display == null && sa.isSpell()) {
            if (host.hasKeyword(Keyword.ASSIST) && !adjustCostByAssist(cost, sa, test)) {
                return false;
            }

            if (host.hasKeyword(Keyword.DELVE)) {
                // moxgate 0096: a TEST pass writes nothing (stock cleared the host's delve record even then), and a
                // real pass only RECORDS its picks (host.addDelved + the cards' usedToPay mark): the exile happens at
                // CostPayment.commitDeferredCosts, after every cost part is paid (CR 601.2h / 733).
                if (!test) {
                    CostPayment.releaseDeferredDelve(host);
                }
                final CardCollection mutableGrave = new CardCollection(activator.getCardsIn(ZoneType.Graveyard));
                // moxgate: a test pass for a human payer takes the largest delve (no chooser; nothing is exiled
                // in a test), exactly the greedy answer the affordability probe wanted.
                final CardCollectionView toExile = answersItself(test, activator)
                        ? firstCards(mutableGrave, cost.getUnpaidShards(ManaCostShard.GENERIC))
                        : activator.getController().chooseCardsToDelve(cost.getUnpaidShards(ManaCostShard.GENERIC), mutableGrave);
                for (final Card c : toExile) {
                    cost.decreaseGenericMana(1);
                    if (cardsToDelveOut != null) {
                        cardsToDelveOut.add(c);
                    } else if (!test) {
                        host.addDelved(c);
                        c.setUsedToPay(true); // chosen, not yet exiled: no other cost part may pick it too
                    }
                }
            }
            if (host.hasKeyword(Keyword.CONVOKE)) {
                adjustCostByConvokeOrImprovise(cost, sa, activator, false, true, test);
            }
            if (host.hasKeyword(Keyword.IMPROVISE)) {
                adjustCostByConvokeOrImprovise(cost, sa, activator, true, false, test);
            }
        }

        if (display != null) {
            // Reset card state (if changed) and stop: no helper, assist, delve or waterbend choice is made.
            if (isStateChangeToFaceDown) {
                host.setFaceDown(false);
                host.setState(CardStateName.Original, false);
            }
            return true;
        }

        if (sa.hasParam("TapCreaturesForMana")) {
            adjustCostByConvokeOrImprovise(cost, sa, activator, false, true, test);
        }

        adjustCostByWaterbend(cost, sa, payer, test);

        // Reset card state (if changed)
        if (isStateChangeToFaceDown) {
            host.setFaceDown(false);
            host.setState(CardStateName.Original, false);
        }

        return true;
    }
    // GetSpellCostChange

    private static boolean adjustCostByAssist(ManaCostBeingPaid cost, final SpellAbility sa, boolean test) {
        // 702.132a Assist is a static ability that modifies the rules of paying for the spell with assist (see rules 601.2g-h).
        // If the total cost to cast a spell with assist includes a generic mana component, before you activate mana abilities while casting it, you may choose another player.
        // That player has a chance to activate mana abilities. Once that player chooses not to activate any more mana abilities, you have a chance to activate mana abilities.
        // Before you begin to pay the total cost of the spell, the player you chose may pay for any amount of the generic mana in the spell’s total cost.
        int genericLeft = cost.getUnpaidShards(ManaCostShard.GENERIC);
        if (genericLeft == 0) {
            return true;
        }
        if (test) {
            return true; // moxgate 0045: a probe answers "no assist": it asks nobody and writes nothing
        }

        Player activator = sa.getActivatingPlayer();
        PlayerCollection otherPlayers = activator.getAllOtherPlayers();

        Player assistant = activator.getController().choosePlayerToAssistPayment(otherPlayers, sa, "Choose a player to assist paying this spell", genericLeft);
        if (assistant == null) {
            return true;
        }
        int requestedAmount = genericLeft;
        // TODO: Nice to have. Ask the player how much mana you are hoping someone will pay.
        return assistant.getController().helpPayForAssistSpell(cost, sa, genericLeft, requestedAmount);
    }

    private static void adjustCostByWaterbend(ManaCostBeingPaid cost, SpellAbility sa, Player payer, boolean test) {
        Integer maxWaterbend = sa.getMaxWaterbend();
        if (maxWaterbend != null && maxWaterbend > 0) {
            // A TEST (affordability probe / canPay pre-check) on a HUMAN payer must never
            // reach the interactive tap-creatures chooser -- but suppressing that by
            // wiping sa.maxWaterbend (ComputerUtilMana.calculateManaCost used to null it
            // "to prevent asking Human when only predicting") destroyed the live cast's
            // selection: the wipe survived the probe, so the REAL payment right after read
            // max=0, never opened the picker, and the cast silently bounced back to hand
            // (br-20260830-spirit-water-revival-waterbend-cost). Scope the suppression to
            // the probe itself instead: skip the chooser here, mutate nothing.
            if (test && !payer.getController().isAI()) {
                return;
            }
            adjustCostByConvokeOrImprovise(cost, sa, payer, true, true, test);
        }
    }

    private static void adjustCostByConvokeOrImprovise(ManaCostBeingPaid cost, final SpellAbility sa, final Player payer, boolean artifacts, boolean creatures, boolean test) {
        // moxgate: only a REAL pass touches the list of permanents tapped for rollback. A test pass taps nothing, and
        // clearing (or re-filling) the list from a probe that runs while the pay window is open wiped the taps the
        // rollback was waiting to give back. Improvise and waterbend taps are recorded like convoke's (stock
        // recorded convoke only, so a cast that improvised and then failed left its artifacts tapped). A new real
        // pass forgets only the entries a rollback already untapped: a second pass of the SAME cast (the host asks
        // again when the first could not pay) must not lose the first pass's still-tapped picks.
        if (!test) {
            final CardCollection untapped = new CardCollection();
            for (final Card c : sa.getTappedForConvoke()) {
                if (!c.isTapped()) {
                    untapped.add(c);
                }
            }
            sa.getTappedForConvoke().removeAll(untapped);
        }
        // moxgate (Forge Truth E1c): while the mana planner PRICES a cast (ComputerUtilMana test path inside
        // ManaPlanner.complete) it owns the helper reduction - it searches which helpers to tap, including
        // helpers that also make mana - so the chooser-driven pass is skipped here, mutating nothing.
        if (test && PLANNER_PRICES_HELPERS.get()) {
            return;
        }

        CardCollectionView untappedCards = CardLists.filter(payer.getCardsIn(ZoneType.Battlefield),
                CardPredicates.CAN_TAP);

        Integer maxReduction = null;
        if (artifacts && creatures) {
            maxReduction = sa.getMaxWaterbend();
            Predicate <Card> isArtifactOrCreature = card -> card.isArtifact() || card.isCreature();
            untappedCards = CardLists.filter(untappedCards, isArtifactOrCreature);
        } else if (artifacts) {
            untappedCards = CardLists.filter(untappedCards, CardPredicates.ARTIFACTS);
        } else {
            untappedCards = CardLists.filter(untappedCards, CardPredicates.CREATURES);
        }

        if (untappedCards.isEmpty()) {
            return;
        }

        final Map<Card, ManaCostShard> convokedCards = answersItself(test, payer)
                ? probeConvokeOrImprovise(cost.toManaCost(), untappedCards, artifacts, creatures, maxReduction)
                : payer.getController().chooseCardsForConvokeOrImprovise(sa,
                        cost.toManaCost(), untappedCards, artifacts, creatures, maxReduction);

        CardCollection tapped = new CardCollection();
        for (final Entry<Card, ManaCostShard> conv : convokedCards.entrySet()) {
            Card c = conv.getKey();
            if (!test) {
                // moxgate 0096: the reduction is the tap's payoff - a helper that could not be tapped (already tapped
                // by a racing activation, a replacement) reduces nothing and is not recorded for rollback.
                if (!c.tap(sa, payer)) {
                    continue;
                }
                sa.addTappedForConvoke(c);
                tapped.add(c);
            }
            cost.decreaseShard(conv.getValue(), 1);
        }
        if (!tapped.isEmpty()) {
            final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
            runParams.put(AbilityKey.Cards, tapped);
            payer.getGame().getTriggerHandler().runTrigger(TriggerType.TapAll, runParams, false);
        }
    }

    /** moxgate: true for a TEST pass (affordability probe, canPay pre-check) whose payer is a human seat: the
     *  controller's interactive choosers (delve, convoke/improvise, emerge/offering sacrifice) must not open for a
     *  question whose answer is thrown away, so the pass answers deterministically with the best choice. The real
     *  (non-test) pass and every AI payer still ask the controller. */
    private static boolean answersItself(final boolean test, final Player payer) {
        return test && !payer.getController().isAI();
    }

    private static CardCollection firstCards(final CardCollectionView pool, final int max) {
        final CardCollection take = new CardCollection();
        if (pool != null) {
            for (final Card c : pool) {
                if (take.size() >= max) {
                    break;
                }
                take.add(c);
            }
        }
        return take;
    }

    /** moxgate: the highest-value pick of an emerge / offering sacrifice (the largest reduction) as a one-card
     *  collection; empty when there is no candidate. Ties keep the earlier card. */
    private static CardCollectionView bestSacrifice(final CardCollectionView valid, final boolean byManaCost) {
        Card best = null;
        int bestValue = -1;
        if (valid != null) {
            for (final Card c : valid) {
                final int v = byManaCost ? c.getManaCost().getCMC() : c.getCMC();
                if (v > bestValue) {
                    best = c;
                    bestValue = v;
                }
            }
        }
        final CardCollection out = new CardCollection();
        if (best != null) {
            out.add(best);
        }
        return out;
    }

    /** moxgate: the helper reduction a test pass for a human seat prices - the largest set of untapped helpers that
     *  have no mana ability of their own (a helper that also makes mana is the mana planner's to price: tapped here
     *  it would still sit untapped for the solver and be counted twice), assigned to the cost's shards the way the
     *  AI's own pick is (forge-ai ComputerUtilMana.getConvokeOrImproviseFromList; forge-game cannot call it). */
    private static Map<Card, ManaCostShard> probeConvokeOrImprovise(final ManaCost cost, final CardCollectionView untapped,
            final boolean artifacts, final boolean creatures, final Integer maxReduction) {
        final List<Card> pool = new ArrayList<>();
        for (final Card c : untapped) {
            if (c.getManaAbilities().isEmpty()) {
                pool.add(c);
            }
        }
        return assignConvokeOrImprovise(cost, pool, artifacts, creatures, maxReduction);
    }

    /**
     * moxgate 0045 (r6 M4): which pip each helper pays, as an OPTIMAL assignment instead of first-fit. Convoke
     * (CR 702.51a): each creature tapped pays for {1} or one mana of that creature's colour. A coloured pip can only
     * be paid by a creature of one of its colours, a generic pip by any helper, so the most pips are paid by a
     * maximum bipartite matching of coloured pips to creatures (augmenting paths, pips tried scarcest first, mono
     * coloured creatures before multicoloured ones), then the helpers left over pay generic. First-fit stranded a pip:
     * {W}{G} with [G/W, W] gave the W pip to the G/W creature and left the G pip unpaid. Improvise (artifacts only)
     * and waterbend (CR 701.67: generic only) pay generic; at most {@code max} helpers are used (the waterbend cap),
     * coloured pips first. The result is deterministic for a given list order.
     */
    public static Map<Card, ManaCostShard> assignConvokeOrImprovise(final ManaCost cost, final List<Card> candidates,
            final boolean artifacts, final boolean creatures, final Integer max) {
        final Map<Card, ManaCostShard> out = new java.util.LinkedHashMap<>();
        final int cap = max == null ? Integer.MAX_VALUE : max;
        if (cap <= 0 || candidates == null || candidates.isEmpty()) {
            return out;
        }
        final List<Card> helpers = new ArrayList<>(candidates);
        final List<ManaCostShard> pips = new ArrayList<>();
        if (creatures && !artifacts) {
            for (final ManaCostShard toPay : cost) {
                if (!toPay.isSnow() && !toPay.isColorless() && (toPay.getColorMask() & ManaAtom.ALL_MANA_COLORS) != 0) {
                    pips.add(toPay);
                }
            }
        }
        final int n = helpers.size();
        final int[] helperColors = new int[n];
        for (int i = 0; i < n; i++) {
            helperColors[i] = helpers.get(i).getColor().getColor();
        }
        // search order: single-colour creatures before multicolour ones (a flexible creature is kept for later pips)
        final Integer[] order = new Integer[n];
        for (int i = 0; i < n; i++) {
            order[i] = i;
        }
        java.util.Arrays.sort(order, java.util.Comparator.comparingInt(i -> Integer.bitCount(helperColors[i])));
        // scarcest pip first: fewest creatures could pay it
        final int m = pips.size();
        final int[] fits = new int[m];
        for (int p = 0; p < m; p++) {
            for (int i = 0; i < n; i++) {
                if ((helperColors[i] & pips.get(p).getColorMask()) != 0) {
                    fits[p]++;
                }
            }
        }
        final Integer[] pipOrder = new Integer[m];
        for (int p = 0; p < m; p++) {
            pipOrder[p] = p;
        }
        java.util.Arrays.sort(pipOrder, java.util.Comparator.comparingInt(p -> fits[p]));
        final int[] helperPip = new int[n];
        java.util.Arrays.fill(helperPip, -1);
        for (final int p : pipOrder) {
            augmentConvokePip(p, pips, order, helperColors, helperPip, new boolean[m]);
        }
        int used = 0;
        final boolean[] taken = new boolean[n];
        for (final int i : order) {
            if (helperPip[i] >= 0 && used < cap) {
                out.put(helpers.get(i), pips.get(helperPip[i]));
                taken[i] = true;
                used++;
            }
        }
        int generic = cost.getGenericCost();
        for (int i = 0; i < n && generic > 0 && used < cap; i++) {
            if (!taken[i]) {
                out.put(helpers.get(i), ManaCostShard.GENERIC);
                generic--;
                used++;
            }
        }
        return out;
    }

    /** One augmenting-path step of the pip-to-creature matching (Kuhn): can pip {@code p} get a creature, moving
     *  creatures already matched to other pips if that frees one? */
    private static boolean augmentConvokePip(final int p, final List<ManaCostShard> pips, final Integer[] order,
            final int[] helperColors, final int[] helperPip, final boolean[] seen) {
        if (seen[p]) {
            return false;
        }
        seen[p] = true;
        for (final int i : order) {
            if ((helperColors[i] & pips.get(p).getColorMask()) == 0) {
                continue;
            }
            if (helperPip[i] < 0 || augmentConvokePip(helperPip[i], pips, order, helperColors, helperPip, seen)) {
                helperPip[i] = p;
                return true;
            }
        }
        return false;
    }

    private static String offeringTypeOf(final SpellAbility sa) {
        for (KeywordInterface inst : sa.getHostCard().getKeywords(Keyword.OFFERING)) {
            final String kw = inst.getOriginal();
            return kw.split(":")[1];
        }
        return "";
    }

    private static CardCollectionView offeringCandidates(final SpellAbility sa) {
        return CardLists.filter(sa.getActivatingPlayer().getCardsIn(ZoneType.Battlefield),
                CardPredicates.isType(offeringTypeOf(sa)), CardPredicates.canBeSacrificedBy(sa, false));
    }

    private static CardCollectionView emergeCandidates(final SpellAbility sa) {
        if (!(sa.getKeyword() instanceof Emerge emerge)) {
            return CardCollection.EMPTY;
        }
        final Player p = sa.getActivatingPlayer();
        return CardLists.filter(p.getCardsIn(ZoneType.Battlefield),
                CardPredicates.restriction(emerge.getValidType(), p, sa.getHostCard(), sa),
                CardPredicates.canBeSacrificedBy(sa, false));
    }

    /**
     * moxgate 0096: true when an Offering / Emerge spell has no sacrifice to pay with. A REAL pass needs the pick its
     * {@code adjust} stored on the SA; a TEST pass stores nothing (it must not touch the SA or the creature), so it
     * only asks whether a candidate exists - the pick the pass priced with can only be empty when there is none.
     */
    public static boolean lacksSacrifice(final SpellAbility sa, final boolean test) {
        if (sa.isOffering() && sa.getSacrificedAsOffering() == null
                && !(test && !offeringCandidates(sa).isEmpty())) {
            return true;
        }
        return sa.isEmerge() && sa.getSacrificedAsEmerge() == null
                && !(test && !emergeCandidates(sa).isEmpty());
    }

    private static void adjustCostByOffering(final ManaCostBeingPaid cost, final SpellAbility sa, final boolean test) {
        if (!test) {
            CostPayment.releaseDeferredSacrifice(sa); // a previous real pass of this cast chose its own
        } else if (sa.getSacrificedAsOffering() != null && sa.getSacrificedAsOffering().isUsedToPay()) {
            // a probe inside a live payment prices with the creature the payment already chose
            cost.subtractManaCost(sa.getSacrificedAsOffering().getManaCost());
            return;
        }
        final String offeringType = offeringTypeOf(sa);
        final CardCollectionView canOffer = offeringCandidates(sa);

        final CardCollectionView toSacList = answersItself(test, sa.getHostCard().getController())
                ? bestSacrifice(canOffer, true)
                : sa.getHostCard().getController().getController().choosePermanentsToSacrifice(sa, 0, 1, canOffer, offeringType);

        if (toSacList.isEmpty()) {
            return;
        }
        Card toSac = toSacList.getFirst();

        cost.subtractManaCost(toSac.getManaCost());

        if (test) {
            return; // moxgate 0096: a probe prices the reduction and records nothing
        }
        sa.setSacrificedAsOffering(toSac);
        // chosen, not yet sacrificed: its non-mana abilities and a second sacrifice are off until the commit
        // (CR 601.2h pays the cost; a mana ability of the creature stays usable, see SpellAbilityRestriction)
        toSac.setUsedToPay(true);
    }

    private static void adjustCostByEmerge(final ManaCostBeingPaid cost, final SpellAbility sa, final Emerge emerge, final boolean test) {
        if (!test) {
            CostPayment.releaseDeferredSacrifice(sa); // a previous real pass of this cast chose its own
        } else if (sa.getSacrificedAsEmerge() != null && sa.getSacrificedAsEmerge().isUsedToPay()) {
            // a probe inside a live payment prices with the creature the payment already chose
            cost.decreaseGenericMana(sa.getSacrificedAsEmerge().getCMC());
            return;
        }
        String validStr = emerge.getValidType();
        Player p = sa.getActivatingPlayer();
        CardCollectionView canEmerge = emergeCandidates(sa);

        final CardCollectionView toSacList = answersItself(test, p)
                ? bestSacrifice(canEmerge, false)
                : p.getController().choosePermanentsToSacrifice(sa, 0, 1, canEmerge, validStr);

        if (toSacList.isEmpty()) {
            return;
        }
        Card toSac = toSacList.getFirst();

        cost.decreaseGenericMana(toSac.getCMC());

        if (test) {
            return; // moxgate 0096: a probe prices the reduction and records nothing
        }
        sa.setSacrificedAsEmerge(toSac);
        toSac.setUsedToPay(true); // see adjustCostByOffering
    }
    /**
     * Applies applyRaiseCostAbility ability.
     * 
     * @param staticAbility
     *            a StaticAbility
     * @param sa
     *            the SpellAbility
     * @param manaCost
     *            a ManaCost
     */
    private  static void applySetCostAbility(final StaticAbility staticAbility, final SpellAbility sa, final ManaCostBeingPaid manaCost) {
        final String amount = staticAbility.getParam("Amount");

        if (!checkRequirement(sa, staticAbility)) {
            return;
        }

        int value = Integer.parseInt(amount);

        if (staticAbility.hasParam("RaiseTo")) {
            value = Math.max(value - manaCost.getConvertedManaCost(), 0);
        }

        value = forge.game.EngineLimits.mana(value); // moxgate 0045 (0141): a set/raise adds at most MANA_PER_ACTIVATION generic
        manaCost.increaseGenericMana(value);
        if (value > 0) {
            recordApplied(staticAbility);
            recordAmount(staticAbility, value);
        }
    }

    /**
     * Applies applyReduceCostAbility ability.
     * 
     * @param staticAbility
     *            a StaticAbility
     * @param sa
     *            the SpellAbility
     * @param manaCost
     *            a ManaCost
     */
    private static int applyReduceCostAbility(final StaticAbility staticAbility, final SpellAbility sa, final ManaCostBeingPaid manaCost, int sumReduced, final DisplayProbe display) {
        //Can't reduce zero cost
        if (manaCost.toString().equals("{0}")) {
            return 0;
        }
        final Card hostCard = staticAbility.getHostCard();
        final Card card = sa.getHostCard();
        final String amount = staticAbility.getParam("Amount");

        int value;
        if ("AffectedX".equals(amount)) {
            value = AbilityUtils.calculateAmount(card, amount, staticAbility);
        } else if ("Undaunted".equals(amount)) {
            value = card.getController().getOpponents().size();
        } else if (staticAbility.hasParam("Relative")) {
            // TODO: update cards with "This spell costs X less to cast...if you..."
            // The caster is sa.getActivatingPlayer()
            // cards like Hostage Taker can cast spells from other players.
            value = AbilityUtils.calculateAmount(hostCard, staticAbility.hasSVar(amount) ? staticAbility.getSVar(amount) : amount, sa);
        } else {
            value = AbilityUtils.calculateAmount(hostCard, amount, staticAbility);
        }

        if (staticAbility.hasParam("UpTo")) {
            if (display == null) {
                value = sa.getActivatingPlayer().getController().chooseNumberForCostReduction(sa, 0, value);
            } else if (sa.getActivatingPlayer().getController().isFullControl(FullControlFlag.ChooseCostReductionOrderAndVariableAmount)) {
                display.deterministic = false; // the player picks the amount at cast time; quoted at the maximum
            }
        }

        if (staticAbility.hasParam("Color")) {
            if (value > 0) {
                recordApplied(staticAbility);
            }
            final String color = staticAbility.getParam("Color");
            int sumGeneric = 0;
            // might be problematic for weird hybrid combinations
            for (final String cost : color.split(" ")) {
                if (StringUtils.isNumeric(cost)) {
                    sumGeneric = forge.game.EngineLimits.saturatingPlus(sumGeneric,
                            forge.game.EngineLimits.saturatingTimes(Integer.parseInt(cost), value)); // moxgate 0045 (0141): saturating
                } else if (staticAbility.hasParam("IgnoreGeneric")) {
                    manaCost.decreaseShard(ManaCostShard.parseNonGeneric(cost), value);
                } else {
                    // moxgate 0045 (0141): no more pips than the cost holds are spelled out, whatever the Amount
                    manaCost.subtractManaCost(new ManaCost(Strings.repeat(cost + " ", Math.min(value, Math.max(0, manaCost.getConvertedManaCost())))));
                }
            }
            return sumGeneric;
        } else {
            int minMana = 0;
            if (staticAbility.hasParam("MinMana")) {
                minMana = Integer.parseInt(staticAbility.getParam("MinMana"));
            }

            final int maxReduction = manaCost.getConvertedManaCost() - minMana - sumReduced;
            if (maxReduction > 0) {
                if (value > 0) {
                    recordApplied(staticAbility);
                }
                return Math.min(value, maxReduction);
            }
        }
        return 0;
    }    

    private static boolean checkRequirement(final SpellAbility sa, final StaticAbility st) {
        if (!st.checkConditions()) {
            return false;
        }

        final Card hostCard = st.getHostCard();
        final Player controller = hostCard.getController();
        final Player activator = sa.getActivatingPlayer();
        final Card card = sa.getHostCard();
        final Game game = hostCard.getGame();

        if (!st.matchesValidParam("ValidCard", card)) {
            return false;
        }
        if (!st.matchesValidParam("ValidSpell", sa)) {
            return false;
        }
        if (!st.matchesValidParam("Activator", activator)) {
            return false;
        }

        if (st.hasParam("Type")) {
            switch (st.getParam("Type")) {
                case "Spell" -> {
                    if (!sa.isSpell()) {
                        return false;
                    }
                    if (st.hasParam("OnlyFirstSpell")) {
                        if (activator == null) {
                            return false;
                        }
                        List<Card> list;
                        if (st.hasParam("ValidCard")) {
                            list = CardUtil.getThisTurnCast(st.getParam("ValidCard"), hostCard, st, controller);
                        } else {
                            list = game.getStack().getSpellCardsCastThisTurn();
                        }

                        if (st.hasParam("ValidSpell")) {
                            list = CardLists.filterAsList(list, CardPredicates.castSA(
                                    SpellAbilityPredicates.isValid(st.getParam("ValidSpell").split(","), controller, hostCard, st))
                            );
                        }

                        if (!CardLists.filterControlledBy(list, activator).isEmpty()) return false;
                    }
                }
                case "Ability" -> {
                    if (!sa.isActivatedAbility() || sa.isReplacementAbility()) {
                        return false;
                    }
                }
                case "Foretell" -> {
                    if (!sa.isForetelling()) {
                        return false;
                    }
                    if (st.hasParam("FirstForetell") && activator.getNumForetoldThisTurn() > 0) {
                        return false;
                    }
                }
            }

        }
        if (st.hasParam("AffectedZone")) {
            List<ZoneType> zones = ZoneType.listValueOf(st.getParam("AffectedZone"));
            if (sa.isSpell() && card.wasCast()) {
                if (!zones.contains(card.getCastFrom().getZoneType())) {
                    return false;
                }
            } else {
                Zone z = card.getLastKnownZone();
                if (z == null || !zones.contains(z.getZoneType())) {
                    return false;
                }
            }
        }
        if (st.hasParam("ValidTarget")) {
            SpellAbility curSa = sa;
            boolean targetValid = false;
            outer: while (curSa != null) {
                if (!curSa.usesTargeting()) {
                    curSa = curSa.getSubAbility();
                    continue;
                }
                for (GameObject target : curSa.getTargets()) {
                    if (target.isValid(st.getParam("ValidTarget").split(","), controller, hostCard, curSa)) {
                        targetValid = true;
                        break outer;
                    }
                }
                curSa = curSa.getSubAbility();
            }
            if (st.hasParam("UnlessValidTarget")) {
                if (targetValid) {
                    return false;
                }
            } else if (!targetValid) {
                return false;
            }
        }
        return true;
    }
}
