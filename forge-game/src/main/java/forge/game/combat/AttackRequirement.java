package forge.game.combat;

import java.util.LinkedHashMap;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityMustAttack;
import org.apache.commons.lang3.tuple.Pair;

import com.google.common.collect.Lists;
import com.google.common.collect.Multimap;

import forge.game.Game;
import forge.game.GameEntity;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.util.collect.FCollectionView;

public class AttackRequirement {

    private final Map<GameEntity, Integer> defenderSpecific;
    private final Multimap<Card, StaticAbility> causesToAttack;
    private final Card attacker;
    /** moxgate 0085: the MustAttack statics that put a live requirement on this creature (goad is the creature's own state). */
    private final List<StaticAbility> mustAttackStatics = new java.util.ArrayList<>();

    public AttackRequirement(final Card attacker, final Multimap<Card, StaticAbility> causesToAttack, final FCollectionView<GameEntity> possibleDefenders) {
        this.defenderSpecific = new LinkedHashMap<>();
        this.attacker = attacker;
        this.causesToAttack = causesToAttack;

        final Game game = attacker.getGame();
        int nAttackAnything = 0;

        if (attacker.isGoaded()) {
            // Goad has two requirements but the other is handled by CombatUtil currently
            nAttackAnything += attacker.getGoaded().size();
        }

        //MustAttack static check
        final Multimap<StaticAbility, GameEntity> mustAttackBy = StaticAbilityMustAttack.mustAttackSources(attacker);
        for (GameEntity e : mustAttackBy.values()) {
            if (e.equals(attacker)) {
                nAttackAnything++;
            } else {
                defenderSpecific.merge(e, 1, Integer::sum);
            }
        }

        for (final GameEntity defender : possibleDefenders) {
            // use put here because we want to always put it, even if the value is 0
            defenderSpecific.merge(defender, nAttackAnything, Integer::sum);
        }

        // Remove GameEntities that are no longer on an opposing battlefield or are
        // related to Players who have lost the game
        final List<GameEntity> toRemove = Lists.newArrayListWithCapacity(defenderSpecific.size());
        for (final GameEntity entity : defenderSpecific.keySet()) {
            boolean removeThis = false;
            if (entity instanceof Player) {
                // moxgate 0085: a required player that is not an opponent (a teammate, the attacker's own controller) can
                // never be attacked, so the requirement is impossible and ignored (CR 508.1d, 506.2, 102.3).
                final Player reqPlayer = (Player) entity;
                if (!reqPlayer.isInGame() || !reqPlayer.isOpponentOf(attacker.getController())) {
                    removeThis = true;
                }
            } else if (entity instanceof Card) {
                final Card reqPW = (Card) entity;
                final Card gamePW = game.getCardState(reqPW, null);
                if (gamePW == null || !gamePW.getController().isInGame() || !gamePW.equalsWithGameTimestamp(reqPW)
                        || (!gamePW.isBattle() && !gamePW.getController().isOpponentOf(attacker.getController()))) {
                    removeThis = true;
                }
            }
            if (removeThis) {
                toRemove.add(entity);
            }
        }
        defenderSpecific.keySet().removeAll(toRemove);

        // moxgate 0085: keep the statics whose requirement survived (a static that names only a dropped entity is no source)
        for (final Map.Entry<StaticAbility, Collection<GameEntity>> en : mustAttackBy.asMap().entrySet()) {
            if (en.getValue().stream().anyMatch(e -> e.equals(attacker) || !toRemove.contains(e))) {
                mustAttackStatics.add(en.getKey());
            }
        }
    }

    /** moxgate 0085: the MustAttack statics behind this creature's requirement (empty when goad alone, or nothing, requires it). */
    public List<StaticAbility> getMustAttackStatics() {
        return mustAttackStatics;
    }

    /** moxgate 0085: how many requirements attacking {@code defender} (null: not attacking) obeys. */
    public int requiredAt(final GameEntity defender) {
        return defender == null ? 0 : defenderSpecific.getOrDefault(defender, 0);
    }

    public Card getAttacker() {
        return attacker;
    }

    public boolean hasRequirement() {
        return defenderSpecific.values().stream().anyMatch(i -> i > 0 ) || !causesToAttack.isEmpty();
    }

    /**
     * Moxgate (patch 0085): true when THIS creature is itself required to attack: goad, "attacks each
     * combat if able", or "must attack [entity]" leave a count above zero on some defender. It is the
     * per-creature lock; it is false for the conditional {@link #getCausesToAttack} coupling (War's Toll:
     * "if a creature attacks, all creatures that player controls attack if able"), which obliges no
     * creature until another one attacks, and for player-level requirements (those force SOME attack, not
     * a particular creature). {@link #hasRequirement()} is the broader "something is required of this
     * creature" the constraint solver uses.
     */
    public boolean isRequiredToAttack() {
        return defenderSpecific.values().stream().anyMatch(i -> i > 0);
    }

    public final Multimap<Card, StaticAbility> getCausesToAttack() {
        return causesToAttack;
    }

    public int countViolations(final GameEntity defender, final Map<Card, GameEntity> attackers) {
        if (!hasRequirement()) {
            return 0;
        }

        final boolean isAttacking = defender != null;
        int violations = defenderSpecific.values().stream().mapToInt(Integer::intValue).sum()
                - (isAttacking ? defenderSpecific.getOrDefault(defender, 0) : 0);
        if (isAttacking) {
            final Combat combat = defender.getGame().getCombat();
            final Map<Card, AttackRestriction> constraints = combat.getAttackConstraints().getRestrictions();

            // check if a restriction will apply such that the requirement is no longer relevant
            if (attackers.size() != 1 || !constraints.get(attackers.entrySet().iterator().next().getKey()).getTypes().contains(AttackRestrictionType.ONLY_ALONE)) {
                for (final Map.Entry<Card, Collection<StaticAbility>> mustAttack : causesToAttack.asMap().entrySet()) {
                    if (constraints.get(mustAttack.getKey()).getTypes().contains(AttackRestrictionType.ONLY_ALONE)) continue;
                    int max = Objects.requireNonNullElse(GlobalAttackRestrictions.getGlobalRestrictions(mustAttack.getKey().getController(), combat.getDefenders()).getMax(), Integer.MAX_VALUE);

                    // only count violations if the forced creature can actually attack and has no cost incurred for doing so
                    if (attackers.size() < max && !attackers.containsKey(mustAttack.getKey()) && CombatUtil.canAttack(mustAttack.getKey()) && CombatUtil.getAttackCost(defender.getGame(), mustAttack.getKey(), defender) == null) {
                        violations += mustAttack.getValue().size();
                    }
                }
            }
        }
        return violations;
    }

    public List<Pair<GameEntity, Integer>> getSortedRequirements() {
        final List<Pair<GameEntity, Integer>> entries = Lists.newArrayListWithCapacity(defenderSpecific.size());
        for (final Map.Entry<GameEntity, Integer> entry : defenderSpecific.entrySet()) {
            entries.add(Pair.of(entry.getKey(), entry.getValue()));
        }
        entries.sort(Map.Entry.comparingByValue());
        return entries;
    }

}
