package forge.game.combat;

import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Map.Entry;
import java.util.NoSuchElementException;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import com.google.common.collect.*;
import forge.util.IterableUtil;
import org.apache.commons.lang3.tuple.Pair;

import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityMustAttack;
import forge.util.collect.FCollection;
import forge.util.collect.FCollectionView;

public class AttackConstraints {

    private final CardCollection possibleAttackers;
    private final FCollectionView<GameEntity> possibleDefenders;
    private final GlobalAttackRestrictions globalRestrictions;

    private final Map<Card, AttackRestriction> restrictions = Maps.newHashMap();
    private final Map<Card, AttackRequirement> requirements = Maps.newHashMap();
    /** Per attacking player, the defenders a static ability makes them attack with at least one of their creatures. */
    private final Map<Player, Multimap<GameEntity, StaticAbility>> playerRequirements = Maps.newHashMap();

    public AttackConstraints(final Combat combat) {
        final Player attacking = combat.getAttackingPlayer();
        // CR 805.10b: under shared team turns the team declares one combined attack, and each attacking player keeps their own requirements
        final PlayerCollection attackingPlayers = attacking.getSharedTeam();
        possibleAttackers = attackingPlayers.getCreaturesInPlay();
        possibleDefenders = combat.getDefenders();
        globalRestrictions = GlobalAttackRestrictions.getGlobalRestrictions(attacking, possibleDefenders);
        for (final Player p : attackingPlayers) {
            playerRequirements.put(p, StaticAbilityMustAttack.mustAttackSpecific(p, possibleDefenders));
        }

        for (final Card possibleAttacker : possibleAttackers) {
            restrictions.put(possibleAttacker, new AttackRestriction(possibleAttacker, possibleDefenders));

            final Multimap<Card, StaticAbility> causesToAttack = StaticAbilityMustAttack.getAttackRequirements(possibleAttacker,
                    possibleAttackers.stream().filter(p -> !p.equals(possibleAttacker)).collect(Collectors.toList()));

            final AttackRequirement r = new AttackRequirement(possibleAttacker, causesToAttack, possibleDefenders);
            requirements.put(possibleAttacker, r);
        }
    }

    public Map<Card, AttackRestriction> getRestrictions() {
        return restrictions;
    }
    public GlobalAttackRestrictions getGlobalRestrictions() {
        return globalRestrictions;
    }

    public Map<Card, AttackRequirement> getRequirements() {
        return requirements;
    }

    /**
     * Get a set of legal attackers.
     * 
     * @return a {@link Pair} of
     *         <ul>
     *         <li>A {@link Map} mapping attacking creatures to defenders;</li>
     *         <li>The number of requirements fulfilled by this attack.</li>
     *         </ul>
     */
    public Pair<Map<Card, GameEntity>, Integer> getLegalAttackers() {
        return computeLegalAttackers(null);
    }

    /**
     * Moxgate (patch 0085): true when anything at all constrains the declaration from below - a creature
     * with a requirement (goad, "attacks each combat if able", the conditional AttackRequirement coupling
     * of War's Toll) or a player-level requirement ("a creature must attack [entity]"). With none, the
     * empty declaration is legal and {@link #getLegalAttackers} has nothing to say, so a caller that only
     * wants the minimum-violation attack can skip the solve entirely (it re-derives the whole constraint
     * set, creatures x defenders, and is the one exponential walk in combat).
     */
    public boolean hasAnyRequirement() {
        // moxgate 0085: playerRequirements is a per-attacking-player map since upstream 2.0.16 (Two-Headed Giant), and holds an
        // entry (possibly an empty multimap) for every head, so "any player-level requirement" is any non-empty multimap
        for (final Multimap<GameEntity, StaticAbility> reqs : playerRequirements.values()) {
            if (!reqs.isEmpty()) {
                return true;
            }
        }
        for (final AttackRequirement r : requirements.values()) {
            if (r != null && r.hasRequirement()) {
                return true;
            }
        }
        return false;
    }

    /** What {@link #getLegalAttackers(long)} found: the best attack, or none because the work budget ran out. */
    public static final class BudgetedAttack {
        /** The minimum-violation legal attack ({@link #getLegalAttackers}'s result); null when {@link #timedOut}. */
        public final Pair<Map<Card, GameEntity>, Integer> best;
        /** True when the solve stopped at its budget: no answer, which is not "no requirement". */
        public final boolean timedOut;
        /** Work units spent (one per requirement visited per recursion; the unit of the budget). */
        public final long spent;

        BudgetedAttack(final Pair<Map<Card, GameEntity>, Integer> best, final boolean timedOut, final long spent) {
            this.best = best;
            this.timedOut = timedOut;
            this.spent = spent;
        }
    }

    /**
     * Moxgate (patch 0085): {@link #getLegalAttackers()} with a work budget. {@code collectLegalAttackers}
     * forks (with and without a creature) for every creature that "causes to attack" or carries a predicate
     * restriction (NOT_ALONE, NEED_TWO_OTHERS, ...) while a global attack maximum is in force, so it is
     * exponential in those creatures; goad forks nothing. The budget counts work units (deterministic, unlike
     * a clock) and a solve that exhausts it reports {@code timedOut} instead of hanging the game thread.
     */
    public BudgetedAttack getLegalAttackers(final long maxWork) {
        final Budget budget = new Budget(maxWork);
        try {
            return new BudgetedAttack(computeLegalAttackers(budget), false, budget.spent);
        } catch (final BudgetExceeded e) {
            return new BudgetedAttack(null, true, budget.spent);
        }
    }

    private static final class Budget {
        private final long max;
        private long spent;

        Budget(final long max) {
            this.max = max;
        }

        void spend(final long units) {
            spent += units;
            if (spent > max) {
                throw new BudgetExceeded();
            }
        }
    }

    private static final class BudgetExceeded extends RuntimeException {
        private static final long serialVersionUID = 1L;

        BudgetExceeded() {
            super("legal-attack budget exhausted", null, false, false);
        }
    }

    /**
     * Moxgate (patch 0085): the creatures EVERY legal declaration contains, among the required members of {@code best} (the
     * attack {@link #getLegalAttackers} found, {@code v} its violation count). Under a limit that cannot fit every requirement
     * (CR 508.1d) the player chooses which required creatures go, so "the best attack holds it" is not "it is forced": a creature
     * is forced only when the best attack WITHOUT it breaks more requirements than v. With no attack cap, no per-defender cap and
     * no predicate restriction nothing can be traded away, so every required member is forced and no solve runs. One budget
     * covers every probe, and charges each one for its own setup (a probe re-reads every possible attacker); a probe that runs out
     * leaves it, and the rest, unforced (a missing lock costs one refused submission, a wrong one removes a legal play). Past
     * {@link #MAX_FORCED_PROBES} required creatures nothing is probed or locked: N probes are N whole-board solves.
     */
    public Set<Card> getForcedAttackers(final Map<Card, GameEntity> best, final int v, final long maxWork) {
        final Set<Card> required = new java.util.LinkedHashSet<>();
        for (final Card c : best.keySet()) {
            final AttackRequirement r = requirements.get(c);
            if (r != null && r.isRequiredToAttack()) {
                required.add(c);
            }
        }
        if (required.isEmpty() || !canTradeRequirements()) {
            return required;
        }
        final Set<Card> forced = new java.util.LinkedHashSet<>();
        if (required.size() > MAX_FORCED_PROBES) {
            return forced; // moxgate 0085: a few hundred goaded tokens must not cost hundreds of solves
        }
        final Budget budget = new Budget(maxWork);
        try {
            for (final Card c : required) {
                budget.spend(1 + possibleAttackers.size());
                if (computeLegalAttackers(budget, c).getRight() > v) {
                    forced.add(c);
                }
            }
        } catch (final BudgetExceeded e) {
            // out of budget: what is not proven forced stays unlocked
        }
        return forced;
    }

    /** The most required creatures {@link #getForcedAttackers} probes one by one. */
    public static final int MAX_FORCED_PROBES = 16;

    private boolean canTradeRequirements() {
        if (globalRestrictions.getMax() != null || !globalRestrictions.getDefenderMax().isEmpty()) {
            return true;
        }
        for (final AttackRestriction r : restrictions.values()) {
            if (!r.getTypes().isEmpty()) {
                return true;
            }
        }
        return false;
    }

    /**
     * Moxgate (patch 0085): the creatures whose requirement {@code declared} leaves unmet although they could have met it (a
     * defender they may attack, at no cost, that obeys more of it), for the refusal's reason. A creature that cannot attack at
     * all (tapped, taxed) owes the same violations to every declaration and is not named.
     */
    public List<Card> getUnmetRequirers(final Map<Card, GameEntity> declared) {
        final List<Card> out = new java.util.ArrayList<>();
        for (final Card c : possibleAttackers) {
            final AttackRequirement r = requirements.get(c);
            if (r == null || !r.isRequiredToAttack()) {
                continue;
            }
            int reachable = 0;
            for (final Pair<GameEntity, Integer> p : r.getSortedRequirements()) {
                if (restrictions.get(c).canAttack(p.getLeft()) && CombatUtil.getAttackCost(c.getGame(), c, p.getLeft()) == null) {
                    reachable = Math.max(reachable, p.getRight());
                }
            }
            if (r.requiredAt(declared.get(c)) < reachable) {
                out.add(c);
            }
        }
        return out;
    }

    /** Moxgate (patch 0085): the PlayerMustAttack statics {@code declared} leaves unmet (same read as {@link #countViolations}). */
    public List<StaticAbility> getUnmetPlayerRequirements(final Map<Card, GameEntity> declared) {
        final List<StaticAbility> out = new java.util.ArrayList<>();
        for (final Entry<Player, Multimap<GameEntity, StaticAbility>> requirementsOf : playerRequirements.entrySet()) {
            final List<GameEntity> attacked = declared.entrySet().stream()
                    .filter(e -> e.getKey().getController().equals(requirementsOf.getKey())).map(Entry::getValue).collect(Collectors.toList());
            final Multimap<StaticAbility, GameEntity> inverted = MultimapBuilder.hashKeys().arrayListValues().build();
            for (final Entry<StaticAbility, Collection<GameEntity>> en : Multimaps.invertFrom(requirementsOf.getValue(), inverted).asMap().entrySet()) {
                if (Collections.disjoint(en.getValue(), attacked)) {
                    out.add(en.getKey());
                }
            }
        }
        return out;
    }

    private Pair<Map<Card, GameEntity>, Integer> computeLegalAttackers(final Budget budget) {
        return computeLegalAttackers(budget, null);
    }

    /** {@code excluded}: a creature that may not attack in this solve (null: none), the probe of {@link #getForcedAttackers}. */
    private Pair<Map<Card, GameEntity>, Integer> computeLegalAttackers(final Budget budget, final Card excluded) {
        final int myMax = Math.min(Objects.requireNonNullElse(globalRestrictions.getMax(), Integer.MAX_VALUE), possibleAttackers.size());
        if (myMax == 0) {
            return Pair.of(Collections.emptyMap(), 0);
        }

        final Map<Map<Card, GameEntity>, Integer> possible = new LinkedHashMap<>();
        final List<Attack> reqs = getSortedFilteredRequirements();
        if (excluded != null) {
            reqs.removeIf(findAll(excluded));
        }
        final CardCollection myPossibleAttackers = new CardCollection(possibleAttackers);

        // First, remove all requirements of creatures that aren't going attack this combat anyway
        final CardCollection attackersToRemove = new CardCollection();
        for (final Card attacker : myPossibleAttackers) {
            final Set<AttackRestrictionType> types = restrictions.get(attacker).getTypes();
            if ((types.contains(AttackRestrictionType.NEED_TWO_OTHERS)     && myMax <= 2
                    ) || (
                 types.contains(AttackRestrictionType.NOT_ALONE)           && myMax <= 1
                    ) || (
                 types.contains(AttackRestrictionType.NEED_BLACK_OR_GREEN) && myMax <= 1
                    ) || (
                 types.contains(AttackRestrictionType.NEED_GREATER_POWER)  && myMax <= 1
                            )) {
                reqs.removeIf(findAll(attacker));
                attackersToRemove.add(attacker);
            }
        }
        myPossibleAttackers.removeAll(attackersToRemove);
        attackersToRemove.clear();

        // Next, remove creatures with constraints that can't be fulfilled.
        for (final Card attacker : myPossibleAttackers) {
            final Set<AttackRestrictionType> types = restrictions.get(attacker).getTypes();
            if (types.contains(AttackRestrictionType.NEED_BLACK_OR_GREEN)) {
                if (!myPossibleAttackers.anyMatch(AttackRestrictionType.NEED_BLACK_OR_GREEN.getPredicate(attacker))) {
                    attackersToRemove.add(attacker);
                }
            } else if (types.contains(AttackRestrictionType.NEED_GREATER_POWER)) {
                if (!myPossibleAttackers.anyMatch(AttackRestrictionType.NEED_GREATER_POWER.getPredicate(attacker))) {
                    attackersToRemove.add(attacker);
                }
            }
        }
        myPossibleAttackers.removeAll(attackersToRemove);
        for (final Card toRemove : attackersToRemove) {
            reqs.removeIf(findAll(toRemove));
        }

        // First, successively try each creature that must attack alone.
        for (final Card attacker : myPossibleAttackers) {
            if (restrictions.get(attacker).getTypes().contains(AttackRestrictionType.ONLY_ALONE)) {
                final Attack attack = findFirst(reqs, attacker);
                if (attack == null) {
                    // no requirements, we don't care anymore
                    continue;
                }
                final Map<Card, GameEntity> attackMap = ImmutableMap.of(attack.attacker, attack.defender);
                final int violations = countViolations(attackMap);
                if (violations != -1) {
                    possible.put(attackMap, violations);
                }
                // remove them from the requirements, as they'll not be relevant to this calculation any more
                reqs.removeIf(findAll(attacker));
            }
        }

        // Now try all others (plus empty attack) and count their violations. Iterate the ordered
        // FCollection rather than asSet(): the min() below keeps the first entry on a
        // violation-count tie, so insertion order decides which attack is chosen instead of a
        // HashSet keyed by attack-config maps whose hashCodes come from Card identity hashes,
        // i.e. per-JVM-random - which made the AI's attack nondeterministic.
        final FCollection<Map<Card, GameEntity>> legalAttackers = collectLegalAttackers(reqs, myMax, budget);
        for (final Map<Card, GameEntity> attackMap : legalAttackers) {
            possible.put(attackMap, countViolations(attackMap));
        }
        int empty = countViolations(Collections.emptyMap());
        if (empty != -1) {
            possible.put(Collections.emptyMap(), empty);
        }

        // take the case with the fewest violations
        return possible.entrySet().stream()
                .min(Comparator.comparingInt(Entry::getValue))
                .map(e -> Pair.of(e.getKey(), e.getValue()))
                .orElseThrow(NoSuchElementException::new);
    }

    private FCollection<Map<Card, GameEntity>> collectLegalAttackers(final List<Attack> reqs, final int maximum, final Budget budget) {
        return new FCollection<>
                (collectLegalAttackers(Collections.emptyMap(), deepClone(reqs), new CardCollection(), maximum, budget));
    }
    private List<Map<Card, GameEntity>> collectLegalAttackers(final Map<Card, GameEntity> attackers, final List<Attack> reqs, final CardCollection reserved, final int maximum, final Budget budget) {
        final List<Map<Card, GameEntity>> result = Lists.newLinkedList();
        if (budget != null) {
            budget.spend(1 + reqs.size());
        }

        int localMaximum = maximum;
        final boolean isLimited = globalRestrictions.getMax() != null;
        final Map<Card, GameEntity> myAttackers = Maps.newHashMap(attackers);
        final Map<GameEntity, Integer> toDefender = new LinkedHashMap<>();
        int attackersNeeded = 0;

        outer: while (!reqs.isEmpty()) {
            if (budget != null) {
                budget.spend(1);
            }
            final Iterator<Attack> iterator = reqs.iterator();
            final Attack req = iterator.next();
            final boolean isReserved = reserved.contains(req.attacker);

            boolean skip = false;
            if (!isReserved) {
                if (localMaximum <= 0) {
                    // can't add any more creatures (except reserved creatures)
                    skip = true;
                } else if (req.requirements == 0 && attackersNeeded == 0 && reserved.isEmpty()) {
                    // we don't need this creature
                    skip = true;
                }
            }
            final Integer defMax = globalRestrictions.getDefenderMax().get(req.defender);
            if (defMax != null && toDefender.getOrDefault(req.defender, 0) >= defMax) {
                // too many to this defender already
                skip = true;
            } else if (null != CombatUtil.getAttackCost(req.attacker.getGame(), req.attacker, req.defender)) {
                // has to pay a cost: skip!
                skip = true;
            }

            if (skip) {
                iterator.remove();
                continue;
            }

            boolean haveTriedWithout = false;
            final AttackRestriction restriction = restrictions.get(req.attacker);
            final AttackRequirement requirement = requirements.get(req.attacker);

            // construct the predicate restrictions
            final Collection<Predicate<Card>> predicateRestrictions = Lists.newLinkedList();
            for (final AttackRestrictionType rType : restriction.getTypes()) {
                final Predicate<Card> predicate = rType.getPredicate(req.attacker);
                if (predicate != null) {
                    predicateRestrictions.add(predicate);
                }
            }

            if (!requirement.getCausesToAttack().isEmpty()) {
                final List<Attack> clonedReqs = deepClone(reqs);
                for (final Entry<Card, Collection<StaticAbility>> causesToAttack : requirement.getCausesToAttack().asMap().entrySet()) {
                    for (final Attack a : IterableUtil.filter(reqs, findAll(causesToAttack.getKey()))) {
                        a.requirements += causesToAttack.getValue().size();
                    }
                }
                // if maximum < no of possible attackers, try both with and without this creature
                if (isLimited) {
                    // try without
                    clonedReqs.removeIf(findAll(req.attacker));
                    final CardCollection clonedReserved = new CardCollection(reserved);
                    result.addAll(collectLegalAttackers(myAttackers, clonedReqs, clonedReserved, localMaximum, budget));
                    haveTriedWithout = true;
                }
            }

            for (final Predicate<Card> predicateRestriction : predicateRestrictions) {
                if (Sets.union(myAttackers.keySet(), reserved.asSet()).stream().anyMatch(predicateRestriction)) {
                    // predicate fulfilled already, ignore!
                    continue;
                }
                // otherwise: reserve first creature to match it!
                final Attack match = findFirst(reqs, predicateRestriction);
                if (match == null) {
                    // no match: remove this creature completely
                    reqs.removeIf(findAll(req.attacker));
                    continue outer;
                }
                // found one! add it to reserve and lower local maximum
                reserved.add(match.attacker);
                localMaximum--;

                // if limited, try both with and without this creature
                if (!haveTriedWithout && isLimited) {
                    // try without
                    final List<Attack> clonedReqs = deepClone(reqs);
                    clonedReqs.removeIf(findAll(req.attacker));
                    final CardCollection clonedReserved = new CardCollection(reserved);
                    result.addAll(collectLegalAttackers(myAttackers, clonedReqs, clonedReserved, localMaximum, budget));
                    haveTriedWithout = true;
                }
            }

            // finally: add the creature
            myAttackers.put(req.attacker, req.defender);
            toDefender.merge(req.defender, 1, Integer::sum);
            reqs.removeIf(findAll(req.attacker));
            reserved.remove(req.attacker);
            localMaximum--;

            // need two other attackers: set that number to the number of attackers we still need (but never < 0)
            if (restrictions.get(req.attacker).getTypes().contains(AttackRestrictionType.NEED_TWO_OTHERS)) {
                final int previousNeeded = attackersNeeded;
                attackersNeeded = Math.max(3 - (myAttackers.size() + reserved.size()), 0);
                localMaximum -= Math.max(attackersNeeded - previousNeeded, 0);
            } else if (restrictions.get(req.attacker).getTypes().contains(AttackRestrictionType.NOT_ALONE)) {
                attackersNeeded = Math.max(2 - (myAttackers.size() + reserved.size()), 0);
            }
        }

        // success if we've added everything we want
        if (reserved.isEmpty() && attackersNeeded == 0) {
            result.add(myAttackers);
        }

        return result;
    }

    private final static class Attack implements Comparable<Attack> {
        private final Card attacker;
        private final GameEntity defender;
        private int requirements;
        private Attack(final Attack other) {
            this(other.attacker, other.defender, other.requirements);
        }
        private Attack(final Card attacker, final GameEntity defender, final int requirements) {
            this.attacker = attacker;
            this.defender = defender;
            this.requirements = requirements;
        }
        @Override
        public int compareTo(final Attack other) {
            return Integer.compare(this.requirements, other.requirements);
        }
        @Override
        public String toString() {
            return "[" + requirements + "] " + attacker + " to " + defender; 
        }
    }

    private List<Attack> getSortedFilteredRequirements() {
        final List<Attack> result = Lists.newArrayList();
        final Map<Card, List<Pair<GameEntity, Integer>>> sortedRequirements = Maps.transformValues(requirements, AttackRequirement::getSortedRequirements);
        for (final Entry<Card, List<Pair<GameEntity, Integer>>> reqList : sortedRequirements.entrySet()) {
            final AttackRestriction restriction = restrictions.get(reqList.getKey());
            final List<Pair<GameEntity, Integer>> list = reqList.getValue();
            for (Pair<GameEntity, Integer> attackReq : list) {
                if (restriction.canAttack(attackReq.getLeft())) {
                    result.add(new Attack(reqList.getKey(), attackReq.getLeft(), attackReq.getRight()));
                }
            }
        }

        result.sort(Comparator.reverseOrder());

        CardCollection usedAttackers = new CardCollection();
        for (final Entry<Player, Multimap<GameEntity, StaticAbility>> requirementsOf : playerRequirements.entrySet()) {
            Multimap<GameEntity, StaticAbility> playerReqs = MultimapBuilder.hashKeys().arrayListValues().build(requirementsOf.getValue());
            while (!playerReqs.isEmpty()) {
                Map.Entry<GameEntity, Collection<StaticAbility>> playerReq = playerReqs.asMap().entrySet().stream()
                        .max(Comparator.comparing(e -> e.getValue().size())).orElse(null);
                // find best attack to also fulfill the additional requirements, one with a cost would be skipped later
                Attack bestMatch = result.stream().filter(att -> !usedAttackers.contains(att.attacker) && att.defender.equals(playerReq.getKey())
                        && att.attacker.getController().equals(requirementsOf.getKey())
                        && CombatUtil.getAttackCost(att.attacker.getGame(), att.attacker, att.defender) == null).findFirst().orElse(null);
                if (bestMatch != null) {
                    bestMatch.requirements += playerReq.getValue().size();
                    usedAttackers.add(bestMatch.attacker);
                    // recalculate remaining requirements
                    playerReqs.values().removeAll(playerReq.getValue());
                } else {
                    playerReqs.removeAll(playerReq.getKey());
                }
            }
        }
        if (!usedAttackers.isEmpty()) {
            // order could have changed
            result.sort(Comparator.reverseOrder());
        }

        return result;
    }
    private static List<Attack> deepClone(final List<Attack> original) {
        final List<Attack> newList = Lists.newLinkedList();
        for (final Attack attack : original) {
            newList.add(new Attack(attack));
        }
        return newList;
    }
    private static Attack findFirst(final List<Attack> reqs, final Predicate<Card> predicate) {
        for (final Attack req : reqs) {
            if (predicate.test(req.attacker)) {
                return req;
            }
        }
        return null;
    }
    private static Attack findFirst(final List<Attack> reqs, final Card attacker) {
        return findFirst(reqs, attacker::equals);
    }
    private static Predicate<Attack> findAll(final Card attacker) {
        return input -> input.attacker.equals(attacker);
    }

    /**
     * @param attackers
     *            a {@link Map} of each attacking {@link Card} to the
     *            {@link GameEntity} it's attacking.
     * @return the number of requirements violated by this attack, or -1 if a
     *         restriction is violated.
     */
    public final int countViolations(final Map<Card, GameEntity> attackers) {
        if (!globalRestrictions.isLegal(attackers)) {
            return -1;
        }
        for (final Entry<Card, GameEntity> attacker : attackers.entrySet()) {
            final AttackRestriction restriction = restrictions.get(attacker.getKey());
            if (restriction != null && !restriction.canAttack(attacker.getValue(), attackers)) {
                // Violating a restriction!
                return -1;
            }
        }

        int violations = 0;
        for (final Card possibleAttacker : possibleAttackers) {
            final AttackRequirement requirement = requirements.get(possibleAttacker);
            if (requirement != null) {
                violations += requirement.countViolations(attackers.get(possibleAttacker), attackers);
            }
        }

        for (final Entry<Player, Multimap<GameEntity, StaticAbility>> requirementsOf : playerRequirements.entrySet()) {
            final List<GameEntity> attacked = attackers.entrySet().stream()
                    .filter(e -> e.getKey().getController().equals(requirementsOf.getKey())).map(Entry::getValue).collect(Collectors.toList());
            Multimap<StaticAbility, GameEntity> inverted = MultimapBuilder.hashKeys().arrayListValues().build();
            for (Collection<GameEntity> defSet : Multimaps.invertFrom(requirementsOf.getValue(), inverted).asMap().values()) {
                if (Collections.disjoint(defSet, attacked)) {
                    violations++;
                }
            }
        }

        return violations;
    }
}
