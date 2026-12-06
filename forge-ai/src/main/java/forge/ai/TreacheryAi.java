package forge.ai;

import forge.card.CardStateName;
import forge.game.Game;
import forge.game.GameEntity;
import forge.game.IdentityRules;
import forge.game.IdentityRules.Role;
import forge.game.card.Card;
import forge.game.card.CardPredicates;
import forge.game.card.CardState;
import forge.game.card.CounterEnumType;
import forge.game.combat.Combat;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.spellability.SpellAbility;
import forge.game.cost.Cost;
import forge.util.Aggregates;
import forge.util.collect.FCollectionView;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * moxgate 0155 (Treachery, CR 907): how an AI seat plays the hidden roles. Everything here is Treachery-owned; the stock AI reaches it
 * through ONE guarded line in {@code AiAttackController.choosePreferredDefenderPlayer} (patch 0006) and the host's AI controller asks
 * {@link #chooseUnveil} for the identity special action. Both are asked only when the game's rules say Treachery.
 *
 * <p><b>What an AI may know.</b> Its own identity ({@link #ownRole}) and, of every other player, only a FACE-UP identity or one the
 * AI was granted a look at ({@link #knownRole}; the Puppet Master's static look grant). Nothing else reads a role: a face-down card
 * is never opened here. Public history is fair game (who declared an attacker at a Leader, {@code IdentityFacts.leaderAttackers}).</p>
 *
 * <p><b>Who to attack</b> ({@link #preferredDefender}): by the AI's own role, each opponent gets a tier: never (a known teammate), a
 * known enemy, the role's main target (an Assassin's face-up Leader), a player who attacked the Leader, or unknown. The best tier wins;
 * inside a tier the stock threat score (board plus low life) decides. A table with no role information at all returns null and the
 * stock choice runs unchanged.</p>
 *
 * <p><b>When to unveil</b> ({@link #chooseUnveil}): only with an empty stack and nothing else the stock AI wants to play (the host asks
 * after the stock choice), when the cost is affordable and sane, and per the card's {@code AIUnveil} SVar: absent = whenever affordable,
 * {@code InDanger} = only when the AI is about to lose (the Treacherous Masochist: unveiling just exposes it), {@code Never}. An X cost
 * is worth paying only for X of two or more, and takes every spare mana.</p>
 */
public final class TreacheryAi {

    private TreacheryAi() { }

    /** An unveil is not worth an X below this: the Wearer of Masks reveals up to X identities. */
    static final int MIN_WORTHWHILE_X = 2;
    /** A life or discard cost may not leave the AI at or under this life total. */
    private static final int LIFE_FLOOR = 4;

    // ------------------------------------------------------------------ what an AI may know

    /** The role of {@code ai}'s own identity (face down or up), or null for a seat with none. */
    public static Role ownRole(final Player ai) {
        return IdentityRules.teamRole(ai);
    }

    /**
     * The role of {@code other}'s identity as {@code ai} may know it: the AI's own, a face-UP identity, or a face-down one the AI may
     * look at; else null. This is the ONLY place another player's role is read.
     */
    public static Role knownRole(final Player ai, final Player other) {
        if (ai == null || other == null) {
            return null;
        }
        if (other == ai) {
            return ownRole(ai);
        }
        for (final Card c : IdentityRules.identitiesOf(other)) {
            if (!c.isFaceDown() || c.mayPlayerLook(ai)) {
                return IdentityRules.roleOf(c);
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ attacks

    private static final int NEVER = -1;
    private static final int UNKNOWN = 1;
    private static final int LEADER_ATTACKER = 2;
    private static final int KNOWN_ENEMY = 3;
    private static final int MAIN_TARGET = 4;

    /** How much {@code mine} wants to hit a player whose role it knows to be {@code seen} (null: unknown). */
    private static int tier(final Role mine, final Role seen, final boolean attackedALeader) {
        if (seen != null && IdentityRules.sameTeam(mine, seen)) {
            return NEVER;   // a known teammate (Leader/Guardian, or two Assassins)
        }
        switch (mine) {
            case ASSASSIN:
                if (seen == Role.LEADER) {
                    return MAIN_TARGET;
                }
                return seen == Role.GUARDIAN ? KNOWN_ENEMY : UNKNOWN;
            case TRAITOR:
                if (seen == Role.LEADER) {
                    return NEVER;   // the Leader stays alive until the Assassins are gone: dead too early, the Assassins win
                }
                return seen == Role.ASSASSIN ? MAIN_TARGET : seen == Role.GUARDIAN ? KNOWN_ENEMY : UNKNOWN;
            default:   // Leader and Guardian: protect the Leader's team
                if (seen == Role.ASSASSIN || seen == Role.TRAITOR) {
                    return KNOWN_ENEMY;
                }
                return attackedALeader ? LEADER_ATTACKER : UNKNOWN;
        }
    }

    /** The tier {@code ai} (of role {@code mine}) gives {@code o}: what it may know of {@code o}'s role, and whether {@code o} attacked a Leader. */
    private static int playerTier(final Player ai, final Role mine, final Player o) {
        final Game game = ai.getGame();
        final int seat = game.getRegisteredPlayers().indexOf(o);
        final boolean attackedALeader = seat >= 0 && seat < Long.SIZE && (game.identityFacts.leaderAttackers() & (1L << seat)) != 0L;
        return tier(mine, knownRole(ai, o), attackedALeader);
    }

    /**
     * The player this AI would rather attack (or aim an opponent-directed effect at), or null to leave the choice to the stock code
     * (no role information, nobody to choose from).
     */
    public static Player preferredDefender(final Player ai, final boolean forCombatDmg) {
        final Role mine = ownRole(ai);
        final PlayerCollection opponents = ai.getOpponents();
        if (mine == null || opponents.size() < 1) {
            return null;
        }
        final Map<Player, Integer> tiers = new HashMap<>();
        int best = NEVER;
        boolean informed = false;
        for (final Player o : opponents) {
            final int t = playerTier(ai, mine, o);
            tiers.put(o, t);
            best = Math.max(best, t);
            informed |= t != UNKNOWN;
        }
        if (!informed) {
            return null;
        }
        if (best == NEVER) {
            return null;   // everyone left is a known teammate or the Leader a Traitor spares: nothing better than the stock choice
        }
        final List<Player> pool = new ArrayList<>();
        for (final Map.Entry<Player, Integer> e : tiers.entrySet()) {
            if (e.getValue() == best) {
                pool.add(e.getKey());
            }
        }
        Collections.sort(pool, (a, b) -> Integer.compare(a.getId(), b.getId()));   // a stable order before the seeded pick
        return pool.size() == 1 ? pool.get(0) : mostThreatening(ai, pool, forCombatDmg);
    }

    // ------------------------------------------------------------------ attacks: when the pick cannot be attacked, and which planeswalker or battle

    /**
     * The stock fallback when no creature can attack the player picked ({@code AiAttackController.declareAttackersWithinBudget}, one
     * flag-first line in patch 0006): {@code others} is every opponent but the one that cannot be attacked, and the stock code picks
     * one of them at random. This trims it, in place, to the best tier still open to this AI (never a known teammate, the Leader for a
     * Traitor, nor a lesser tier while a better one remains); when nothing is left it puts {@code unattackable} back, so the stock
     * pick lands on the same player and the AI attacks nobody rather than a teammate. A table with no role information is unchanged.
     */
    public static void fallbackPool(final Player ai, final PlayerCollection others, final Player unattackable) {
        final Role mine = ownRole(ai);
        if (mine == null || others.isEmpty()) {
            return;
        }
        int best = NEVER;
        for (final Player o : others) {
            best = Math.max(best, playerTier(ai, mine, o));
        }
        final List<Player> keep = new ArrayList<>();
        for (final Player o : others) {
            if (best != NEVER && playerTier(ai, mine, o) == best) {
                keep.add(o);
            }
        }
        others.clear();
        others.addAll(keep.isEmpty() ? Collections.singletonList(unattackable) : keep);
    }

    /** The player a defender is aimed at for roles: a planeswalker's controller, a battle's protector, a player itself. */
    private static Player ownerOf(final GameEntity defender) {
        if (defender instanceof Card c) {
            return c.isBattle() ? c.getProtectingPlayer() : c.getController();
        }
        return defender instanceof Player p ? p : null;
    }

    /**
     * Which defender (a player, a planeswalker or a battle) this AI aims its whole attack at, by role; null leaves the choice to the
     * stock code ({@code AiAttackController.chooseDefender}, one flag-first hook in patch 0006). It follows the stock order (the
     * preferred player when assaulting; else a planeswalker before a battle before the preferred player) but over the defenders this
     * role may attack: a known teammate's, and for a Traitor the Leader's, planeswalkers and battles are out like the player, and a
     * planeswalker or battle of a lesser tier than the best player waits (an Assassin goes for the Leader's planeswalker, and not for
     * a Guardian's while the Leader can be attacked). Null while the roles tell the defenders nothing apart.
     */
    public static GameEntity chooseDefender(final Player ai, final Combat combat, final Player preferred, final boolean assault) {
        final Role mine = ownRole(ai);
        if (mine == null) {
            return null;
        }
        final FCollectionView<GameEntity> defenders = combat.getDefenders();
        final Map<GameEntity, Integer> tiers = new HashMap<>();
        final List<GameEntity> players = new ArrayList<>();
        final List<Card> walkers = new ArrayList<>();
        final List<Card> battles = new ArrayList<>();
        int bestPlayer = NEVER;
        int lowest = Integer.MAX_VALUE;
        int highest = NEVER;
        for (final GameEntity d : defenders) {
            final Player owner = ownerOf(d);
            if (owner == null) {
                continue;
            }
            final int t = owner == ai ? NEVER : playerTier(ai, mine, owner);
            lowest = Math.min(lowest, t);
            highest = Math.max(highest, t);
            if (t == NEVER) {
                continue;
            }
            tiers.put(d, t);
            if (d instanceof Player) {
                players.add(d);
                bestPlayer = Math.max(bestPlayer, t);
            } else if (d instanceof Card c && c.isBattle()) {
                battles.add(c);
            } else if (d instanceof Card c) {
                walkers.add(c);
            }
        }
        if (tiers.isEmpty() || lowest == highest) {
            return null;   // nobody to prefer (or nobody spared and nobody told apart): the stock choice
        }
        // the player: the one picked if it may be attacked, else the best of the tier still open
        GameEntity player = preferred != null && players.contains(preferred) ? preferred : null;
        if (player == null && !players.isEmpty()) {
            final List<Player> pool = new ArrayList<>();
            for (final GameEntity d : players) {
                if (tiers.get(d) == bestPlayer) {
                    pool.add((Player) d);
                }
            }
            Collections.sort(pool, (a, b) -> Integer.compare(a.getId(), b.getId()));
            player = pool.size() == 1 ? pool.get(0) : mostThreatening(ai, pool, true);
        }
        if (assault && player != null) {
            return player;
        }
        final List<Card> walkerPool = bestTier(walkers, tiers, bestPlayer);
        if (!walkerPool.isEmpty()) {
            final Card nearUltimate = ComputerUtilCard.getBestPlaneswalkerToDamage(walkerPool);
            return nearUltimate != null ? nearUltimate : ComputerUtilCard.getBestPlaneswalkerAI(walkerPool);
        }
        // moxgate 0155: only the AI's OWN battle (stock never attacks another player's: defeating it flips the back face for them)
        final List<Card> own = new ArrayList<>(bestTier(battles, tiers, bestPlayer));
        own.removeIf(b -> b.getController() != ai);
        if (!own.isEmpty()) {
            return Collections.min(own, CardPredicates.compareByCounterType(CounterEnumType.DEFENSE));
        }
        return player != null ? player : tiers.keySet().iterator().next();
    }

    /** The cards of {@code cards} whose tier is the best of them and no lower than {@code floor} (the best player's tier). */
    private static List<Card> bestTier(final List<Card> cards, final Map<GameEntity, Integer> tiers, final int floor) {
        int best = NEVER;
        for (final Card c : cards) {
            best = Math.max(best, tiers.get(c));
        }
        final List<Card> out = new ArrayList<>();
        if (best != NEVER && best >= floor) {
            for (final Card c : cards) {
                if (tiers.get(c) == best) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    /** The stock threat pick (board position plus a low-life term, a window below the top scorer, then random) over {@code pool}. */
    private static Player mostThreatening(final Player ai, final List<Player> pool, final boolean forCombatDmg) {
        final Map<Player, Integer> scores = new HashMap<>();
        int top = Integer.MIN_VALUE;
        for (final Player opp : pool) {
            int score = ComputerUtil.evaluateBoardPosition(ai, opp);
            final int lowLifeThreshold = Math.min(20, opp.getStartingLife());
            if (opp.getLife() > 0 && opp.getLife() < lowLifeThreshold) {
                final int deficit = lowLifeThreshold - opp.getLife();
                score += deficit * deficit;
            }
            if (forCombatDmg && !opp.canLoseLife()) {
                score -= 100;
            }
            scores.put(opp, score);
            top = Math.max(top, score);
        }
        final int limit = top - 10 - ai.getGame().getPhaseHandler().getTurn();
        final List<Player> close = new ArrayList<>();
        for (final Player opp : pool) {
            if (scores.get(opp) >= limit) {
                close.add(opp);
            }
        }
        return Aggregates.random(close);
    }

    // ------------------------------------------------------------------ unveil

    /** The original state's {@code AIUnveil} SVar: "", {@code InDanger} or {@code Never} (a script's hint to the AI). */
    private static String hint(final Card identity) {
        final CardState original = identity.getState(CardStateName.Original);
        return original == null ? "" : original.getSVar("AIUnveil");
    }

    /** True when the AI is close to dying: a quarter of the starting life, or the next combat would be dangerous. */
    private static boolean inDanger(final Player ai) {
        return ai.getLife() * 4 <= ai.getStartingLife() || ComputerUtil.aiLifeInDanger(ai, false, 0);
    }

    /**
     * The unveil special action {@code ai} wants to play now (a one-element list, X already chosen), or null. Asked by the host AI
     * controller AFTER the stock choice found nothing to play, so an unveil never competes with developing the board.
     */
    public static List<SpellAbility> chooseUnveil(final Player ai) {
        final Game game = ai.getGame();
        if (!game.getRules().isTreachery() || !(ai.getController() instanceof PlayerControllerAi pc) || !game.getStack().isEmpty()) {
            return null;
        }
        for (final Card identity : IdentityRules.identitiesOf(ai)) {
            if (!identity.isFaceDown()) {
                continue;
            }
            for (final SpellAbility sa : identity.getAllPossibleAbilities(ai, true)) {
                if (sa.isKeyword(Keyword.UNVEIL) && !pc.getAi().hasFailedToCast(sa) && wantsUnveil(ai, identity, sa)) {
                    return Collections.singletonList(sa);
                }
            }
        }
        return null;
    }

    private static boolean wantsUnveil(final Player ai, final Card identity, final SpellAbility sa) {
        final String hint = hint(identity);
        if ("Never".equals(hint) || "InDanger".equals(hint) && !inDanger(ai)) {
            return false;
        }
        final Cost cost = sa.getPayCosts();
        if (cost != null && cost.hasXInAnyCostPart()) {
            final int x = ComputerUtilMana.determineLeftoverMana(sa, ai, false);
            if (x < MIN_WORTHWHILE_X) {
                return false;
            }
            sa.setXManaCostPaid(x);
        }
        // a life cost (the Metamorph's) is paid only when it leaves the AI something; a discard cost needs a card in hand (canPayCost),
        // and the stock checkDiscardCost is not asked: it refuses any discard the card's script gives no AIPreference for
        return ComputerUtilCost.checkLifeCost(ai, cost, identity, LIFE_FLOOR, sa) && ComputerUtilCost.canPayCost(sa, ai, false);
    }
}
