package forge.ai;

import forge.game.GameActionUtil;
import forge.game.InterruptedGameLoopError;
import forge.game.RefusalReasonSink;
import forge.game.ability.ApiType;
import forge.game.ability.effects.CharmEffect;
import forge.game.card.Card;
import forge.game.card.CardCopyService;
import forge.game.card.CardLists;
import forge.game.card.CardView;
import forge.game.cost.CostPart;
import forge.game.cost.CostPayLife;
import forge.game.player.Player;
import forge.game.replacement.ReplacementHandler;
import forge.game.spellability.AbilityActivated;
import forge.game.spellability.OptionalCost;
import forge.game.spellability.OptionalCostValue;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.TargetRestrictions;
import forge.game.zone.ZoneType;
import org.tinylog.Logger;

import java.util.HashMap;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.BooleanSupplier;
import java.util.function.Predicate;
import java.util.function.Supplier;
import java.util.stream.Collectors;

// Does the player have any playable action this priority window?
// Bounded by timeoutMs; FP-safe on expiry - unvisited cards are marked actionable.
//
// Moxgate (Forge Truth lane E3): this scan is COMPLETE, so a host never has to second-guess it. It walks
// every place the player may cast or activate from, not only Hand, own Battlefield and Flashback:
// ComputerUtilAbility.getAvailableCards (own hand, graveyard, exile, command, library tops, every
// battlefield, and another player's hand/graveyard when a MayPlay grant names this player), so a
// command-zone Effect that names the player as activator (Nafs Asp), an "any player may activate"
// permanent (Armageddon Clock) and a graveyard/exile/library-top grant (Muldrotha, Future Sight) are
// seen. Each ability then passes the same legality as the real play path (canPlay, CantBeActivated /
// CantBeCast, target and charm-mode existence) and is priced by the COMPLETE mana planner
// (ManaPlanner.complete: costed sources, life for Phyrexian pips), across every cost branch.
//
// Moxgate (Forge Truth, plays unification): the same walk, kept as a LIST. plays(player, options) returns one
// verdict per ability (cast face, legality and the gate that refused, the engine's refusal reason, payable),
// and compute()/collectActionable() are filters over the same per-ability functions, so "which plays does
// this seat have, and can it pay for each" has ONE implementation: a host builds its offer list from
// plays() and keeps only its own policy (what to show, when to stop).
public final class AvailableActions {

    private AvailableActions() {}

    /**
     * How a caller prices an ability with context the engine cannot derive on its own (the cast zone a
     * spell will be cast from, keywords it will gain on the stack, the target a cost reducer is gated on).
     * forge-host registers its prediction here; null means price the ability as it sits.
     */
    @FunctionalInterface
    public interface PricingContext {
        boolean price(SpellAbility sa, BooleanSupplier probe);
    }

    private static volatile PricingContext pricingContext;

    public static void setPricingContext(PricingContext ctx) {
        pricingContext = ctx;
    }

    // ---------------------------------------------------------------------------------------------------------
    // The list API
    // ---------------------------------------------------------------------------------------------------------

    /**
     * One ability's verdict. {@code sa} is the ability as the player would click it (the host keeps dispatching
     * against it); {@code castFace} is the same ability re-hosted on the face it will be cast as (== {@code sa}
     * when nothing swaps), which is what every pre-cast probe read. {@code refusedAt} is null for a legal play,
     * else the first gate that said no ({@code GATE_*}); {@code refusal} is the engine's own reason for it when
     * {@link Options#reasons} asked and a hooked branch recorded one (patch 0080's RefusalReasonSink), else null.
     * {@code affordable} is meaningful for a legal play only (a pricing crash fails OPEN and is in
     * {@code error}); an illegal play is never affordable. {@code error} is the crash behind a dropped
     * ({@code GATE_ERROR}) play or a fail-open price.
     *
     * <p>No price is carried: the planner answers payable or not, and the amount a cast will be charged is
     * computed where it is shown, from the same CostAdjustment.</p>
     */
    public record Play(SpellAbility sa, SpellAbility castFace, String refusedAt,
                       RefusalReasonSink.Reason refusal, boolean affordable, Throwable error) {
        /** Passed every legality gate. */
        public boolean legal() {
            return refusedAt == null;
        }

        /** Legal and payable: the play a seat is offered. */
        public boolean offered() {
            return refusedAt == null && affordable;
        }
    }

    /** Told about every crash the scan swallowed: {@code sa} is null when a whole card was dropped. */
    @FunctionalInterface
    public interface ErrorSink {
        void swallowed(Card host, SpellAbility sa, Throwable t);
    }

    /** What {@link #plays} is asked for. All fields optional. */
    public static final class Options {
        boolean includeMana;
        boolean reasons;
        Predicate<SpellAbility> targets;
        ErrorSink errors;

        /** Also list standalone mana abilities (a full-control seat floats mana by hand). Default: skipped. */
        public Options includeMana(boolean v) {
            includeMana = v;
            return this;
        }

        /** Record the engine's refusal reason for each refused play (a RefusalReasonSink per check). */
        public Options reasons(boolean v) {
            reasons = v;
            return this;
        }

        /**
         * Replaces the default target-existence gate (which never over-filters: a count short of the minimum is
         * overruled when the restriction depends on something unannounced). For a caller that can answer
         * better, such as a real cast on a copy of the game.
         */
        public Options targets(Predicate<SpellAbility> v) {
            targets = v;
            return this;
        }

        /** Where swallowed crashes are reported. */
        public Options errors(ErrorSink v) {
            errors = v;
            return this;
        }
    }

    /**
     * Every ability {@code player} may play from anywhere (own hand, graveyard, exile, command zone, library tops,
     * every battlefield, another player's hand/graveyard under a MayPlay grant), in
     * {@code ComputerUtilAbility.getAvailableCards} order, each with its {@link Play} verdict. The list is not
     * filtered by what the engine refuses: a refused play is in it with the gate that refused it (and, with
     * {@link Options#reasons}, the engine's reason), so a caller can explain as well as offer. What it leaves out
     * is a face the card's zone never supports ({@link #playOfZone}): that is not a refusal, it is not a play.
     * Legality is the real play path's (restrictions, a stack-shaped CantBeCast probe, {@code canPlay(true)},
     * target existence, charm modes); price is {@link #payable}, inside the same scopes {@link #compute} uses.
     *
     * <p>Runs on the CURRENT controller, unlike {@code compute}, which swaps in an AI controller: the caller
     * of a human seat wraps it in its no-prompt guard. Each ability is isolated: a crash drops that ability
     * (or that card), never the list.</p>
     */
    public static List<Play> plays(Player player, Options options) {
        Options o = options == null ? new Options() : options;
        return withFungibleMemo(() -> ManaPlanner.complete(() -> scan(player, o)));
    }

    private static List<Play> scan(Player player, Options o) {
        List<Play> out = new ArrayList<>();
        List<Card> cards;
        try {
            cards = ComputerUtilAbility.getAvailableCards(player.getGame(), player);
        } catch (Throwable t) {
            rethrowIfKill(t);
            swallowed(o, null, null, t);
            return out;
        }
        for (Card card : cards) {
            List<SpellAbility> possible;
            try {
                possible = card.getAbilityCandidates(player, null);
            } catch (Throwable t) {
                rethrowIfKill(t);
                swallowed(o, card, null, t);
                continue;
            }
            for (SpellAbility sa : possible) {
                try {
                    if (!o.includeMana && sa.isManaAbility()) {
                        continue;
                    }
                    if (!playOfZone(card, sa, player)) {
                        continue;
                    }
                    out.add(assess(sa, player, o));
                } catch (Throwable t) {
                    rethrowIfKill(t);
                    swallowed(o, card, sa, t);
                    out.add(new Play(sa, sa, GATE_ERROR, null, false, t));
                }
            }
        }
        return out;
    }

    private static Play assess(SpellAbility sa, Player player, Options o) {
        SpellAbility face = castFace(sa);
        String refused;
        RefusalReasonSink.Reason reason = null;
        if (o.reasons) {
            try (RefusalReasonSink.Sink sink = RefusalReasonSink.open()) {
                refused = refusedAt(sa, face, player, o.targets);
                if (refused != null) {
                    reason = sink.first();
                }
            }
        } else {
            refused = refusedAt(sa, face, player, o.targets);
        }
        if (refused != null) {
            return new Play(sa, face, refused, reason, false, null);
        }
        if (sa.isLandAbility()) {
            return new Play(sa, face, null, null, true, null);
        }
        try {
            return new Play(sa, face, null, null, payable(sa, face, player), null);
        } catch (Throwable t) {
            rethrowIfKill(t);
            // Fail OPEN: legality is established, and a probe crash (CostAdjustment's board-wide static scan
            // poisoned by one malformed permanent) must not drop a legal play and, with it, the whole hand.
            // The real payment path bounces a branch that cannot be paid.
            swallowed(o, sa.getHostCard(), sa, t);
            return new Play(sa, face, null, null, true, t);
        }
    }

    private static void swallowed(Options o, Card host, SpellAbility sa, Throwable t) {
        if (o.errors != null) {
            o.errors.swallowed(host, sa, t);
        }
    }

    /** The cooperative kill (patch 0004) and heap exhaustion must never be contained by a fail-open catch. */
    private static void rethrowIfKill(Throwable t) {
        if (t instanceof InterruptedGameLoopError) {
            throw (InterruptedGameLoopError) t;
        }
        if (t instanceof VirtualMachineError) {
            throw (VirtualMachineError) t;
        }
    }

    /** Boolean form: early-exits on the first actionable card. */
    public static boolean compute(Player player, long timeoutMs) {
        return withAiController(player, () -> withFungibleMemo(
                () -> ManaPlanner.complete(() -> !walk(player, timeoutMs, true).isEmpty())));
    }

    /** Set form: walks every card so highlight consumers can mark the actionable subset. */
    public static Set<CardView> collectActionable(Player player, long timeoutMs) {
        return withAiController(player, () -> withFungibleMemo(
                () -> ManaPlanner.complete(() -> walk(player, timeoutMs, false))));
    }

    /** Run the predictive sweep under an AI controller so cost-adjustment chooseX
     *  dispatches don't prompt (mirrors InputPayMana auto-pay). */
    private static <T> T withAiController(Player player, Supplier<T> body) {
        AtomicReference<T> result = new AtomicReference<>();
        player.runWithController(
                () -> result.set(body.get()),
                new PlayerControllerAi(player.getGame(), player, player.getOriginalLobbyPlayer()));
        return result.get();
    }

    /** Every card this player may act with, cheap-cost-first within the own hand so early-exit hits sooner. */
    private static List<Card> candidates(Player player) {
        Map<Integer, Card> ordered = new LinkedHashMap<>();
        for (Card c : sortedCardsIn(player, ZoneType.Hand)) {
            ordered.put(c.getId(), c);
        }
        for (Card c : sortedCardsIn(player, ZoneType.Flashback)) {
            ordered.putIfAbsent(c.getId(), c);
        }
        for (Card c : ComputerUtilAbility.getAvailableCards(player.getGame(), player)) {
            ordered.putIfAbsent(c.getId(), c);
        }
        return new ArrayList<>(ordered.values());
    }

    private static Set<CardView> walk(Player player, long timeoutMs, boolean earlyExit) {
        long deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L;
        Set<CardView> actionable = new HashSet<>();
        Set<CardView> visited = new HashSet<>();
        List<Card> cards = candidates(player);

        for (Card card : cards) {
            if (checkTimeout(deadlineNanos, timeoutMs)) {
                addUnvisited(actionable, visited, cards);
                return actionable;
            }
            CardView cv = card.getView();
            visited.add(cv);
            if (cardHasActionable(card, player)) {
                actionable.add(cv);
                if (earlyExit) return actionable;
            }
        }
        return actionable;
    }

    // Land plays come through with no cost, no targets; spells and activated abilities (incl.
    // hand-activations like Channel) all hit the same shape: not a mana ability, legal, targetable, affordable.
    private static boolean cardHasActionable(Card card, Player player) {
        for (SpellAbility sa : card.getAllPossibleAbilities(player, true)) {
            if (sa.isManaAbility()) {
                continue;
            }
            SpellAbility face = castFace(sa);
            if (refusedAt(sa, face, player, null) == null && affordable(sa, face, player)) {
                return true;
            }
        }
        return false;
    }

    /** Gate names {@link Play#refusedAt()} reports, in the order they are tried. */
    public static final String GATE_CAN_PLAY = "canPlay";
    public static final String GATE_RESTRICTIONS = "checkRestrictions";
    public static final String GATE_TARGETS = "targets";
    public static final String GATE_CHARM_MODES = "charmModes";
    /** The ability's verdict threw: it is dropped (not legal) and reported to {@link Options#errors}. */
    public static final String GATE_ERROR = "error";

    /**
     * Whether {@code sa} is a play {@code card} has from the zone it sits in, so a refusal of it is worth listing:
     * the engine generates a card's every face for every zone, and a creature's front face in the graveyard is not
     * a refused cast, it is not a cast at all. A face passes on its own zone check, or (outside the hand) through
     * an optional cost that changes where it may be cast from (retrace, jump-start); a play {@code canPlay} accepts
     * always passes, so nothing legal is ever left out.
     */
    private static boolean playOfZone(Card card, SpellAbility sa, Player player) {
        sa.setActivatingPlayer(player);
        if (sa.getRestrictions().checkZoneRestrictions(card, sa)) {
            return true;
        }
        if (sa.isSpell() && !card.isInZone(ZoneType.Hand)) {
            for (OptionalCostValue val : GameActionUtil.getOptionalCostValues(sa)) {
                SpellAbility variant = GameActionUtil.addOptionalCosts(sa, List.of(val));
                variant.setActivatingPlayer(player);
                if (variant.getRestrictions().checkZoneRestrictions(card, variant)) {
                    return true;
                }
            }
        }
        return sa.canPlay(true);
    }

    /**
     * What the real play path would refuse before any cost is paid: the name of the first gate that says no, or
     * null when the play is legal. {@code targets} replaces the default target-existence gate (a host with a
     * better answer, such as a real cast on a copy of the game); null uses {@link #targetsPossible}.
     */
    private static String refusedAt(SpellAbility sa, SpellAbility face, Player player, Predicate<SpellAbility> targets) {
        // canPlay first: it is the cheap refusal (timing, zone, a cost that cannot be paid, summoning sickness) and
        // the one a player is told about before a static that also forbids the play; the CantBeCast probe below
        // builds a stack-shaped copy per ability, so it runs only for a play that got past timing.
        if (!sa.canPlay(true)) {
            return GATE_CAN_PLAY;
        }
        // Restrictions are not reachable from canPlay for an activated ability (it delegates to
        // StaticAbilityCantBeCast.cantBeActivatedAbility), and the real play path checks them.
        if (sa instanceof AbilityActivated && !sa.checkRestrictions(player)) {
            return GATE_RESTRICTIONS;
        }
        // The spell twin: CantBeCast is judged on a stack-shaped copy of the face that will be cast
        // (the real cast checks once the card is on the stack, with its cast-from recorded). An X spell's
        // mana value on the stack depends on the X chosen, so it is left to the cast itself.
        if (sa.isSpell() && !sa.costHasManaX() && sa.getHostCard() != null
                && !face.checkRestrictions(stackShapedCastHost(face, sa.getHostCard()), player)) {
            return GATE_RESTRICTIONS;
        }
        if (!(targets == null ? targetsPossible(sa, face) : targets.test(sa))) {
            return GATE_TARGETS;
        }
        return charmModesPossible(sa) ? null : GATE_CHARM_MODES;
    }

    /**
     * A stack-shaped LKI copy of the card {@code face} will be cast from, for a CantBeCast probe: the real cast
     * checks its restrictions once the card is on the stack with its cast-from recorded, never in hand (Drannith
     * Magistrate's {@code Card.!wasCastFromTheirHand} hides nothing from a card still in hand; Steel Golem hides
     * Bonecrusher Giant's Stomp only while the card is still a creature). The copy also absorbs
     * {@code cantBeCastAbility}'s {@code card.setCastSA}, a real mutation of the card it is handed.
     */
    public static Card stackShapedCastHost(SpellAbility face, Card offerHost) {
        Card spellHost = CardCopyService.getLKICopy(face.getHostCard() != null ? face.getHostCard() : offerHost);
        spellHost.setLKICMC(-1);
        spellHost.setLastKnownZone(offerHost.getGame().getStackZone());
        spellHost.setCastFrom(offerHost.getZone());
        return spellHost;
    }

    /**
     * {@code sa} re-hosted on the face it will be cast as (Adventure half, Disturb, split, bestow), else itself.
     * Every probe that runs BEFORE the cast reads this face: a cost static keys off types, colour and name, a
     * target restriction off the type line, and all three differ across a face swap (Stomp is an Instant on the
     * stack and a Creature in hand; a Disturb Aura sits in the graveyard as a creature). The engine flips the
     * card before it targets or pays; this is the same answer without touching the live card. Total: returns
     * {@code sa} unchanged when nothing swaps and on any RuntimeException. Known limit: Prototype is not
     * modelled ({@code Spell.getAlternateHost} has no branch for it).
     */
    public static SpellAbility castFace(SpellAbility sa) {
        if (sa == null) {
            return null;
        }
        try {
            Card host = sa.getHostCard();
            if (host == null) {
                return sa;
            }
            Card alt = sa.getAlternateHost(host);
            if (alt == null || alt == host) {
                return sa;
            }
            SpellAbility probe = sa.copy(alt, true);
            if (probe == null) {
                return sa;
            }
            probe.setActivatingPlayer(sa.getActivatingPlayer());
            return probe;
        } catch (RuntimeException e) {
            return sa;
        }
    }

    /**
     * Every mandatory target has a candidate, on the cast face. Never over-filters: a short candidate count
     * is overruled when the restriction depends on something unannounced at offer time (X, the chosen
     * promise, the parent's target, the targeting player), where the real cast can still find a target.
     */
    private static boolean targetsPossible(SpellAbility top, SpellAbility face) {
        for (SpellAbility sa = face; sa != null; sa = sa.getSubAbility()) {
            try {
                if (!sa.usesTargeting()) {
                    continue;
                }
                int min = Math.max(0, sa.getMinTargets());
                TargetRestrictions tr = sa.getTargetRestrictions();
                if (min > 0 && tr.getNumCandidates(sa) < min && !targetDependsOnUnannounced(sa, tr)) {
                    return false;
                }
            } catch (RuntimeException e) {
                // unexpected shape: do not over-filter
            }
        }
        return true;
    }

    private static boolean targetDependsOnUnannounced(SpellAbility sa, TargetRestrictions tr) {
        if (sa.costHasManaX() || sa.hasParam("TargetingPlayer") || sa.hasParam("TargetsWithDefinedController")
                || referencesPromisedGift(sa, tr.getMinTargets()) || referencesPromisedGift(sa, tr.getMaxTargets())) {
            return true;
        }
        String[] valid = tr.getValidTgts();
        if (valid != null) {
            for (String alt : valid) {
                if (alt == null) {
                    continue;
                }
                if (alt.contains("ParentTarget")) {
                    return true;
                }
                for (String token : alt.split("[.+]")) {
                    if (token.matches("(?:cmc|power|toughness)(?:LT|LE|EQ|GE|GT|NE)X")) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean referencesPromisedGift(SpellAbility sa, String token) {
        if (token == null || token.isEmpty() || token.chars().allMatch(Character::isDigit)) {
            return false;
        }
        String text = sa.getSVar(token);
        return text != null && text.startsWith("Count$PromisedGift");
    }

    /** A fixed-count Charm with fewer legal modes than it must choose is a dead click. */
    private static boolean charmModesPossible(SpellAbility sa) {
        try {
            if (sa.getApi() != ApiType.Charm || sa.hasParam("CanRepeatModes")) {
                return true;
            }
            Card source = sa.getHostCard();
            int min = sa.hasParam("MinCharmNum")
                    ? forge.game.ability.AbilityUtils.calculateAmount(source, sa.getParam("MinCharmNum"), sa)
                    : forge.game.ability.AbilityUtils.calculateAmount(source, sa.getParamOrDefault("CharmNum", "1"), sa);
            return min <= 0 || CharmEffect.makePossibleOptions(sa).size() >= min;
        } catch (RuntimeException e) {
            return true;
        }
    }

    /** Timeout fallback: mark only the cards we never got to evaluate (FP-safe).
     *  Cards we visited and ruled out keep their determination. */
    private static void addUnvisited(Set<CardView> actionable, Set<CardView> visited, List<Card> cards) {
        for (Card c : cards) {
            CardView cv = c.getView();
            if (!visited.contains(cv)) actionable.add(cv);
        }
    }

    // Sort cheap cards first so cheap-to-validate matches early-exit
    private static Iterable<Card> sortedCardsIn(Player player, ZoneType zone) {
        return player.getCardsIn(zone).stream().sorted(CardLists.CmcComparator).collect(Collectors.toList());
    }

    /**
     * The scan's own affordability: a land play is free, everything else is priced (a cost-increasing static
     * taxes a free ability too: Suppression Field on a {T}-only ability), and a pricing crash must not hide a
     * legal play, so it answers yes.
     */
    private static boolean affordable(SpellAbility sa, SpellAbility face, Player player) {
        if (sa.isLandAbility()) {
            return true;
        }
        try {
            return payable(sa, face, player);
        } catch (RuntimeException e) {
            return true;
        }
    }

    /**
     * <b>The model.</b> True when {@code sa} is payable by any cost branch the player could choose, priced on
     * the face it will be cast as, by the complete mana planner (costed sources, life pips, helpers) under the
     * registered {@link PricingContext}. An {@code AlternateCost$} ability is ONE ability carrying two payable
     * branches ("Equip {3} or discard a card"; {@code GameActionUtil.getAdditionalCostSpell} splits them), so
     * every branch is tried. Non-mana parts of a branch are trusted: legality is established first, and the
     * real payment path bounces a branch that cannot be paid.
     *
     * <p>Verdicts of interchangeable copies are shared inside {@link #withFungibleMemo}. THROWS (the caller picks
     * the fail direction: a scan fails open, a veto probe fails closed), and runs on the CURRENT controller: a
     * caller whose seat is a human wraps it in its own no-prompt guard, because CostAdjustment's Delve /
     * Convoke / Improvise and cost-reducer branches ask the controller even on the {@code test=true} path.</p>
     */
    public static boolean payable(SpellAbility sa, Player player) {
        return payable(sa, castFace(sa), player);
    }

    private static boolean payable(SpellAbility sa, SpellAbility face, Player player) {
        Map<String, Boolean> memo = FUNGIBLE_MEMO.get();
        String key = memo == null ? null : fungibleAffordKey(sa, player);
        if (key != null) {
            Boolean known = memo.get(key);
            if (known != null) {
                return known;
            }
        }
        PROBES.increment();
        boolean verdict = ManaPlanner.complete(() -> anyBranchPayable(sa, face, player));
        if (key != null) {
            memo.put(key, verdict);
        }
        return verdict;
    }

    private static boolean anyBranchPayable(SpellAbility sa, SpellAbility face, Player player) {
        if (branchPayable(face, player, false)) {
            return true;
        }
        if (optionalReductionPayable(sa, player) || harmonizeTapPayable(sa, player)) {
            return true;
        }
        if (!sa.isActivatedAbility() || !sa.hasParam("AlternateCost")) {
            return false;
        }
        // "Equip {3} or discard a card" is ONE ability carrying two payable branches.
        for (SpellAbility alt : GameActionUtil.getAdditionalCostSpell(sa)) {
            if (alt != sa && branchPayable(castFace(alt), player, false)) {
                return true;
            }
        }
        return false;
    }

    /**
     * A spell that is unpayable as printed but payable when the player takes every cost-REDUCING optional additional
     * cost on offer (Offering, and Defiler of Vigor: "you may pay 2 life; costs {G} less if you did") is payable by a branch the
     * player can choose (CR 601.2b: optional costs are chosen at announcement). The branch is priced on a COPY that
     * carries the options: the pips live on that copy only (SpellAbility.pipsToReduce is copy-on-write), never on
     * the ability being offered, so a declined option can not leave its discount behind. All reducers together are
     * the cheapest variant; if even that is unpayable no single one is. Non-mana parts (the life) are trusted, as for
     * every other branch: the real payment path bounces what it cannot pay.
     */
    private static boolean optionalReductionPayable(SpellAbility sa, Player player) {
        if (!sa.isSpell()) {
            return false;
        }
        final List<OptionalCostValue> reducers = new ArrayList<>();
        for (OptionalCostValue v : GameActionUtil.getOptionalCostValues(sa)) {
            // Offering (CR 702.48) is an optional cost chosen at announcement whose reduction is the sacrificed
            // creature's mana cost (excess to generic, 702.48c); it has no pip but IS a reducer, and the priced copy
            // below makes the pricing pass pick the largest sacrifice. Without it a spell payable only through the
            // offering (Patron of the Kitsune on four Plains and a Fox) was never offered.
            if (!v.getType().getPip().isEmpty() || v.getType() == OptionalCost.Offering) {
                reducers.add(v);
            }
        }
        if (reducers.isEmpty()) {
            return false;
        }
        // CR 119.4: a player can pay life only if their life total is at least the amount, and the optional life
        // costs are paid together. Take the largest set of reducers whose combined life the player can pay.
        final int n = Math.min(reducers.size(), 6);
        for (int size = n; size >= 1; size--) {
            for (int mask = 1; mask < (1 << n); mask++) {
                if (Integer.bitCount(mask) != size) {
                    continue;
                }
                final List<OptionalCostValue> taken = new ArrayList<>();
                int life = 0;
                for (int i = 0; i < n; i++) {
                    if ((mask & (1 << i)) != 0) {
                        taken.add(reducers.get(i));
                        life += optionalLife(reducers.get(i), sa);
                    }
                }
                if (life > 0 && !player.canPayLife(life, false, sa)) {
                    continue;
                }
                final SpellAbility priced = GameActionUtil.addOptionalCosts(sa, taken);
                priced.setActivatingPlayer(player);
                if (branchPayable(castFace(priced), player, false)) {
                    return true;
                }
            }
        }
        return false;
    }

    /**
     * Harmonize (CR 702.180a) is a cost REDUCTION chosen at announcement, not an OptionalCost: the player taps a
     * creature and the generic part drops by its power. The ReduceCost static reads the power off the cast SA
     * ({@code Count$OptionalKeywordAmount}), which is 0 until the player has chosen, so the printed cost alone
     * left a cast payable only through the tap (Wild Ride, one Mountain and a 5-power creature) never offered. Priced
     * on a copy that carries the power of the creature that would be tapped. The creature tapped for the cost cannot
     * also be tapped for mana, so a creature with a mana ability is hidden from the solver (tapped, put back in a
     * finally) while its own power is priced; creatures without one are interchangeable per power and priced once. A
     * bigger reduction is not always better then, so every distinct power is tried, largest first, and the first that
     * is payable wins (the number of hidden mana creatures tried is capped). The reducer reads the HOST's cast SA, so
     * the copy stands there for the probe and the previous one is put back on every exit. The tap itself is a
     * non-mana part, trusted as in {@link #optionalReductionPayable}.
     */
    private static boolean harmonizeTapPayable(SpellAbility sa, Player player) {
        final Card host = sa.getHostCard();
        if (!sa.isSpell() || !sa.isHarmonize() || host == null || sa.getKeyword() == null) {
            return false;
        }
        final List<Card> tappers = player.getCreaturesInPlay().stream()
                .filter(c -> c.canTap() && c.getNetPower() > 0)
                .sorted((a, b) -> Integer.compare(b.getNetPower(), a.getNetPower()))
                .collect(Collectors.toList());
        if (tappers.isEmpty()) {
            return false;
        }
        final SpellAbility priced = sa.copy();
        priced.setActivatingPlayer(player);
        final SpellAbility castBefore = host.getCastSA();
        host.setCastSA(priced);
        try {
            final Set<String> tried = new HashSet<>();
            int hiddenTries = 0;
            for (Card tapper : tappers) {
                final boolean makesMana = !tapper.getManaAbilities().isEmpty();
                if (!tried.add(tapper.getNetPower() + (makesMana ? "#" + tapper.getId() : ""))) {
                    continue;
                }
                if (makesMana && ++hiddenTries > HARMONIZE_HIDDEN_TRIES) {
                    continue;
                }
                priced.setOptionalKeywordAmount(sa.getKeyword(), tapper.getNetPower());
                if (makesMana) {
                    tapper.setTapped(true);
                }
                try {
                    if (branchPayable(castFace(priced), player, false)) {
                        return true;
                    }
                } finally {
                    if (makesMana) {
                        tapper.setTapped(false);
                    }
                }
            }
            return false;
        } finally {
            host.setCastSA(castBefore);
        }
    }

    /** Mana creatures priced as the Harmonize tapper in one probe; a board past this prices the strongest few. */
    private static final int HARMONIZE_HIDDEN_TRIES = 8;

    /** Life an optional cost asks for (0 when it has no pay-life part). */
    private static int optionalLife(OptionalCostValue v, SpellAbility sa) {
        int life = 0;
        if (v.getCost() != null) {
            for (CostPart part : v.getCost().getCostParts()) {
                if (part instanceof CostPayLife) {
                    life += ((CostPayLife) part).getAbilityAmount(sa);
                }
            }
        }
        return life;
    }

    /**
     * ONE already-priced cost branch: {@code ComputerUtilMana.canPayManaCost} inside {@code ManaPlanner.complete}
     * under the registered {@link PricingContext} (the cast zone a restricted source needs, stack-granted cost
     * keywords, the target a reducer is gated on). {@code effect=false} is a pre-cast prediction; true is a
     * resolution-time payment. THROWS.
     */
    public static boolean branchPayable(SpellAbility sa, Player player, boolean effect) {
        // TODO include RemoveDeck:All when they weren't used (upstream's note, carried from the old canAfford)
        BooleanSupplier probe = () -> ComputerUtilMana.canPayManaCost(sa, player, 0, effect);
        PricingContext ctx = pricingContext;
        BooleanSupplier priced = () -> ManaPlanner.complete(() -> ctx == null ? probe.getAsBoolean() : ctx.price(sa, probe));
        // Inside a sweep, the first prediction records the colours the sweep must give back (see leavesNoColour).
        return effect ? priced.getAsBoolean() : leavesNoColourInSweep(player, priced::getAsBoolean);
    }

    /**
     * A probe leaves every mana source as it found it. The solver records its per-shard colour in
     * {@code AbilityManaPart.expressChoice} on the card's SHARED mana part as it probes and clears it only for
     * the sources it added to its own payment list, so a colour left behind narrows the next real activation's
     * colour menu to one colour and {@code chooseColor} returns it without asking (a Black Lotus gave mana of a
     * colour the player never picked). The outermost probe scope ({@link #payable}, a predicting {@link #branchPayable} or a
     * {@link #withFungibleMemo} sweep) records every battlefield mana part's choice before its first probe and
     * restores each one on exit, so a choice set on purpose survives and a probe's own colour does not.
     */
    private static final ThreadLocal<ColourScope> COLOUR_SCOPE = new ThreadLocal<>();

    private static final class ColourScope {
        Map<forge.game.spellability.AbilityManaPart, String> before;
    }

    /** Records into an open sweep's scope at its first prediction; outside a sweep a lone probe is left alone. */
    private static boolean leavesNoColourInSweep(Player player, BooleanSupplier body) {
        ColourScope open = COLOUR_SCOPE.get();
        if (open != null && open.before == null && player != null) {
            open.before = recordColours(player);
        }
        return body.getAsBoolean();
    }

    private static <T> T leavesNoColour(Player player, Supplier<T> body) {
        ColourScope open = COLOUR_SCOPE.get();
        if (open != null) {
            if (open.before == null && player != null) {
                open.before = recordColours(player);
            }
            return body.get();
        }
        ColourScope mine = new ColourScope();
        mine.before = player == null ? null : recordColours(player);
        COLOUR_SCOPE.set(mine);
        try {
            return body.get();
        } finally {
            COLOUR_SCOPE.remove();
            if (mine.before != null) {
                for (Map.Entry<forge.game.spellability.AbilityManaPart, String> e : mine.before.entrySet()) {
                    String was = e.getValue();
                    if (!was.equals(e.getKey().getExpressChoice())) {
                        if (was.isEmpty()) {
                            e.getKey().clearExpressChoice();
                        } else {
                            e.getKey().setExpressChoice(was);
                        }
                    }
                }
            }
        }
    }

    private static Map<forge.game.spellability.AbilityManaPart, String> recordColours(Player player) {
        Map<forge.game.spellability.AbilityManaPart, String> out = new java.util.IdentityHashMap<>();
        for (Card c : player.getGame().getCardsIn(ZoneType.Battlefield)) {
            for (SpellAbility ma : c.getManaAbilities()) {
                for (forge.game.spellability.AbilityManaPart mp : ma.getAllManaParts()) {
                    if (mp != null) {
                        out.put(mp, mp.getExpressChoice());
                    }
                }
            }
        }
        return out;
    }

    /** Verdicts shared between interchangeable copies of one ability inside one read-only sweep; null outside
     *  {@link #withFungibleMemo}, so a lone probe never caches and nothing survives a board change. A throw is
     *  never cached. */
    private static final ThreadLocal<Map<String, Boolean>> FUNGIBLE_MEMO = new ThreadLocal<>();

    /** Full probes run (memo misses and unscoped calls). Read by the scaling gate. */
    private static final LongAdder PROBES = new LongAdder();

    public static long probesRun() {
        return PROBES.sum();
    }

    /**
     * Runs {@code sweep} with a fresh fungible memo and the engine's mana-scan cache
     * ({@code ReplacementHandler.withManaScanCache}); re-entrant (an inner sweep shares the outer scope, which
     * is still the same unchanged board). The sweep must not change game state: 140 identical permanents price
     * their shared ability once, not 140 times (each pricing walks every mana source).
     */
    public static <T> T withFungibleMemo(Supplier<T> sweep) {
        if (FUNGIBLE_MEMO.get() != null) {
            return sweep.get();
        }
        FUNGIBLE_MEMO.set(new HashMap<>());
        try {
            // One colour scope for the whole sweep: recorded at its first probe, restored once at the end.
            return leavesNoColour(null, () -> ReplacementHandler.withManaScanCache(sweep));
        } finally {
            FUNGIBLE_MEMO.remove();
        }
    }

    /** Kill switch for A/B measurement and an emergency off: -Dforge.fungibleAffordMemo=false makes every key null. */
    private static final boolean FUNGIBLE_MEMO_ENABLED =
            !"false".equalsIgnoreCase(System.getProperty("forge.fungibleAffordMemo"));

    /**
     * Affordability-equivalence key for an activated ability of a battlefield permanent, or null when
     * it is not safe to share a verdict. Two abilities with the same key cost the same after
     * CostAdjustment (same host characteristics, same cost text) and are paid from the same pool of
     * sources (each host is excluded from its own {T} payment the same way), so the mana solver
     * gives both the same answer. Without this, a board of N identical permanents runs the solver
     * over N sources N times per scan, O(N^2) per priority window (140 Luck Bobbleheads: seconds).
     *
     * Deliberately conservative: targeted and X-cost abilities, spells, face-down or attached hosts,
     * and hosts carrying per-object choices (chosen color/type/card/player/number, a named card,
     * remembered or imprinted objects) are never shared. Only valid inside one read-only scan of an unchanged
     * board; callers scope the memo.
     */
    public static String fungibleAffordKey(SpellAbility sa, Player activator) {
        if (!FUNGIBLE_MEMO_ENABLED || sa == null || activator == null || sa.isSpell() || !sa.isActivatedAbility()
                || sa.usesTargeting() || sa.costHasManaX() || sa.getPayCosts() == null) {
            return null;
        }
        Card host = sa.getHostCard();
        if (host == null || !host.isInZone(ZoneType.Battlefield) || host.isFaceDown() || host.isPhasedOut()
                || host.hasCardAttachments() || host.isAttachedToEntity() || host.hasRemembered() || host.hasImprintedCard()
                || host.hasChosenColor() || host.hasChosenType() || host.hasChosenType2() || host.hasChosenCard()
                || host.hasChosenPlayer() || host.hasChosenNumber() || host.hasNamedCard()) {
            return null;
        }
        StringBuilder sb = new StringBuilder(160);
        sb.append(activator.getId()).append('|').append(host.getController() == null ? -1 : host.getController().getId())
          .append('|').append(host.getName()).append('|').append(host.getCurrentStateName())
          .append('|').append(host.isToken()).append('|').append(host.isTapped()).append('|').append(host.hasSickness())
          .append('|').append(host.getType()).append('|').append(host.getColor().getColor()).append('|').append(host.getCMC())
          .append('|').append(host.getCounters()).append('|').append(host.getDamage())
          .append('|').append(host.getKeywords())
          // Each copy is a mana source for its twins, so a granted mana ability or a P/T-scaled one
          // on one copy changes what the others can pay with.
          .append('|').append(host.getManaAbilities().size())
          .append('|').append(host.isCreature() ? host.getNetPower() + "/" + host.getNetToughness() : "-")
          .append('|').append(sa.getPayCosts()).append('|').append(sa.getDescription());
        return sb.toString();
    }

    private static boolean checkTimeout(long deadlineNanos, long timeoutMs) {
        if (System.nanoTime() < deadlineNanos) {
            return false;
        }
        Logger.warn("AvailableActions: heuristic timed out after {}ms; returning true.", timeoutMs);
        return true;
    }
}
