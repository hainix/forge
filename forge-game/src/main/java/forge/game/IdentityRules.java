package forge.game;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

import forge.card.CardStateName;
import forge.card.CardType;
import forge.card.CardTypeView;
import forge.game.card.Card;
import forge.game.card.CardState;
import forge.game.card.CounterType;
import forge.game.combat.Combat;
import forge.game.ability.AbilityFactory;
import forge.game.cost.Cost;
import forge.game.keyword.Keyword;
import forge.game.keyword.KeywordInterface;
import forge.game.spellability.SpellAbility;
import forge.game.event.GameEventAddLog;
import forge.game.player.GameLossReason;
import forge.game.player.Player;
import forge.game.player.PlayerOutcome;
import forge.game.zone.ZoneType;
import forge.util.MyRandom;

/**
 * moxgate 0155 (Treachery, mtgtreachery.net, CR 907 / 702.TR01-02 / 372; spec 2026-12-05): the Identity card class and its game rules.
 * Generic over the class: nothing here knows a card name. An identity is a card of the {@code Identity} type whose role is its
 * subtype ({@code Leader}, {@code Guardian}, {@code Assassin}, {@code Traitor}), dealt into the command zone by the host
 * ({@code RegisteredPlayer.addExtraCardsInCommandZone}); everything below keys on the type, the subtype, the {@code Unveil:<cost>}
 * and {@code Undercover} keywords and the {@code GameRules} treachery flag.
 *
 * <p><b>Deal</b> ({@link #dealt}): every identity but a Leader's starts face down with a look for its owner alone (the Conspiracy
 * "Hidden agenda" model); the Leader's is face up (907.7). Start-of-game abilities (372.4a) are SVars on the identity:
 * {@code StartingLifeBonus}, {@code StartingHandSizeBonus} and {@code StartingCounters:TYPE/N,TYPE/N} (N an integer or the name of an SVar holding an amount expression).</p>
 *
 * <p><b>Unveil</b> is the {@code Unveil:<cost>} keyword (CardFactoryUtil): a special action (no stack) that pays the cost and turns the
 * identity face up. {@code Undercover} holds it back until {@link #undercoverMet}. "When X is unveiled" is a plain
 * {@code Mode$ TurnFaceUp} trigger: it runs for the unveil and never for {@link #revealOnLeaving} (702.TR01a/d).</p>
 *
 * <p><b>Teams are hidden</b> (907.5): the team of a player is the role of the identity they control now, or the last one they
 * controlled once they left (907.12, {@link IdentityFacts#lastRole}). They are NEVER the engine's team numbers (those drive
 * hand sharing, team plates and the winner list); {@code Player.isOpponentOf} asks {@link #areFaceUpTeammates} (907.5d).</p>
 *
 * <p><b>Win and loss</b> (907.8, {@link #evaluate}): the Leader's team (Leader + Guardians) loses when every Leader has lost, whatever
 * "can't lose" says (907.8b); then the Assassins win if one is still in the game, else the Traitors play on and the last one wins
 * alone. The Leader's team wins when every Assassin and Traitor is gone. A team that wins wins together, members who already left
 * included (907.8e), and an alternate win is the whole team's.</p>
 */
public final class IdentityRules {

    private IdentityRules() { }

    /** The four roles of CR 907.3: the identity's subtype. */
    public enum Role {
        LEADER("Leader"), GUARDIAN("Guardian"), ASSASSIN("Assassin"), TRAITOR("Traitor");

        public final String subtype;

        Role(final String subtype) {
            this.subtype = subtype;
        }

        /** The Leader's team: Leader and Guardians (907.5a). */
        public boolean isLeaderTeam() {
            return this == LEADER || this == GUARDIAN;
        }

        public static Role ofName(final String name) {
            if (name != null) {
                for (final Role r : values()) {
                    if (r.name().equals(name)) {
                        return r;
                    }
                }
            }
            return null;
        }

        /** The role whose subtype {@code s} is, or null. */
        public static Role ofSubtype(final String s) {
            for (final Role r : values()) {
                if (r.subtype.equals(s)) {
                    return r;
                }
            }
            return null;
        }
    }

    // ------------------------------------------------------------------ cards

    /** The role of an identity card, read from its ORIGINAL state so a face-down card still answers; null for any other card. */
    public static Role roleOf(final Card c) {
        if (c == null) {
            return null;
        }
        final CardState original = c.getState(CardStateName.Original);
        final CardTypeView type = original == null ? c.getType() : original.getType();
        if (!type.hasType(CardType.CoreType.Identity)) {
            return null;
        }
        for (final Role r : Role.values()) {
            if (type.hasSubtype(r.subtype)) {
                return r;
            }
        }
        return null;
    }

    /** The identity cards {@code p} controls, in the command zones (an identity stays in its owner's zone when another player takes it). */
    public static List<Card> identitiesOf(final Player p) {
        final List<Card> out = new ArrayList<>();
        for (final Player owner : p.getGame().getRegisteredPlayers()) {
            for (final Card c : owner.getCardsIn(ZoneType.Command)) {
                if (c.getController() == p && roleOf(c) != null) {
                    out.add(c);
                }
            }
        }
        return out;
    }

    /** The role of the face-UP identity {@code p} controls (372.7: what makes them "a [Role] player"), or null. */
    public static Role faceUpRole(final Player p) {
        for (final Card c : identitiesOf(p)) {
            if (!c.isFaceDown()) {
                return roleOf(c);
            }
        }
        return null;
    }

    /** True for a player who controls a face-up identity with {@code r}'s subtype (372.7 "[Role] player"). */
    public static boolean isRolePlayer(final Player p, final Role r) {
        for (final Card c : identitiesOf(p)) {
            if (!c.isFaceDown() && roleOf(c) == r) {
                return true;
            }
        }
        return false;
    }

    /** The role of the identity {@code p} controls now, face down or up; else the last one they controlled (907.12); else null. */
    public static Role teamRole(final Player p) {
        final List<Card> held = identitiesOf(p);
        if (!held.isEmpty()) {
            return roleOf(held.get(0));
        }
        return Role.ofName(p.getGame().identityFacts.lastRole(p));
    }

    /** True when two roles are on one team: Leader and Guardians together, Assassins together, a Traitor alone. */
    public static boolean sameTeam(final Role a, final Role b) {
        if (a == null || b == null) {
            return false;
        }
        return a.isLeaderTeam() && b.isLeaderTeam() || a == Role.ASSASSIN && b == Role.ASSASSIN;
    }

    /** 907.5d: true when both players control FACE-UP identities and the two are on one team. Never true for a player and themselves. */
    public static boolean areFaceUpTeammates(final Player a, final Player b) {
        if (a == b || a == null || b == null) {
            return false;
        }
        final Role ra = faceUpRole(a);
        return ra != null && sameTeam(ra, faceUpRole(b));
    }

    /** The members of {@code p}'s hidden team, {@code p} included, departed players too (907.12). A Traitor's team is themselves. */
    public static List<Player> teamOf(final Game game, final Player p) {
        final List<Player> out = new ArrayList<>();
        final Role mine = teamRole(p);
        for (final Player q : game.getRegisteredPlayers()) {
            if (q == p || sameTeam(mine, teamRole(q))) {
                out.add(q);
            }
        }
        return out;
    }

    // ------------------------------------------------------------------ the deal

    /**
     * Called for every extra command-zone card the engine deals a player. An identity starts face down, visible to its owner only,
     * unless it is a Leader's (907.7); its start-of-game abilities (372.4a) are applied. Any other card is left alone.
     */
    public static void dealt(final Player owner, final Card card) {
        final Role role = roleOf(card);
        if (role == null) {
            return;
        }
        // read BEFORE the card turns face down: a face-down card has no characteristics, its SVars included
        final int life = intSvar(card, "StartingLifeBonus");
        final int hand = intSvar(card, "StartingHandSizeBonus");
        final String counters = originalSvar(card, "StartingCounters");
        // the amounts too, before the card turns face down (a face-down card has no SVars)
        final List<String> counterTypes = new ArrayList<>();
        final List<Integer> counterAmounts = new ArrayList<>();
        if (counters != null && !counters.isEmpty()) {
            for (final String part : counters.split(",")) {
                final String[] kv = part.trim().split("/");
                if (kv.length == 2) {
                    counterTypes.add(kv[0].trim());
                    counterAmounts.add(startingAmount(card, kv[1].trim()));
                }
            }
        }
        if (role != Role.LEADER) {
            card.turnFaceDown();
            card.addMayLookAt(owner.getGame().getNextTimestamp(), List.of(owner));
        }
        if (life != 0) {
            owner.setStartingLife(owner.getStartingLife() + life);
        }
        if (hand != 0) {
            owner.setStartingHandSize(owner.getStartingHandSize() + hand);
        }
        for (int i = 0; i < counterTypes.size(); i++) {
            if (counterAmounts.get(i) > 0) {
                card.addCounterInternal(CounterType.getType(counterTypes.get(i)), counterAmounts.get(i), owner, false, null, null);
            }
        }
    }

    /**
     * The amount of a {@code StartingCounters} entry: an integer, or the NAME of an SVar on the identity holding any Forge amount
     * expression, read at the deal so it can count the table ({@code SVar:X:PlayerCountPlayers$Amount/HalfDown}: half the players,
     * rounded down). Never a card name; zero or less puts no counters.
     */
    private static int startingAmount(final Card card, final String amount) {
        try {
            return Integer.parseInt(amount);
        } catch (final NumberFormatException e) {
            final String expr = originalSvar(card, amount);
            if (expr == null || expr.isEmpty()) {
                return 0;
            }
            // the expression is evaluated against the card as it is now (the owner controls it, every player is registered)
            return forge.game.ability.AbilityUtils.calculateAmount(card, amount, null);
        }
    }

    /** An SVar of the card's ORIGINAL state, whichever way up the card is. */
    private static String originalSvar(final Card card, final String name) {
        final CardState original = card.getState(CardStateName.Original);
        return original == null ? card.getSVar(name) : original.getSVar(name);
    }

    private static int intSvar(final Card card, final String name) {
        final String v = originalSvar(card, name);
        if (v == null || v.isEmpty()) {
            return 0;
        }
        try {
            return Integer.parseInt(v.trim());
        } catch (final NumberFormatException e) {
            return 0;
        }
    }

    /** 907.7: the player who starts, a player controlling a face-up Leader identity (random among several), or null when there is none. */
    public static Player startingLeader(final Game game) {
        final List<Player> leaders = new ArrayList<>();
        for (final Player p : game.getPlayers()) {
            if (isRolePlayer(p, Role.LEADER)) {
                leaders.add(p);
            }
        }
        return leaders.isEmpty() ? null : leaders.get(MyRandom.getRandom().nextInt(leaders.size()));
    }

    // ------------------------------------------------------------------ Unveil, Undercover

    /** Called when a card turns face up (Card.turnFaceUp, unveil or the loss reveal alike): a non-Leader identity out counts for Undercover. */
    public static void onTurnedFaceUp(final Card card) {
        final Role r = roleOf(card);
        if (r != null && r != Role.LEADER) {
            card.getGame().identityFacts.addRevealedNonLeader();
        }
    }

    /** Called from the declare-attackers step (508.1, never for a creature put onto the battlefield attacking): who attacked a Leader player. */
    public static void onAttackersDeclared(final Game game, final Combat combat) {
        for (final GameEntity defender : combat.getDefenders()) {
            if (defender instanceof Player d && isRolePlayer(d, Role.LEADER)) {
                for (final Card attacker : combat.getAttackersOf(defender)) {
                    final int seat = game.getRegisteredPlayers().indexOf(attacker.getController());
                    if (seat >= 0 && seat < Long.SIZE) {
                        game.identityFacts.addLeaderAttacker(seat);
                    }
                }
            }
        }
    }

    /**
     * 702.TR02a: another non-Leader identity has been revealed this game, or a player other than {@code who} declared an attacker
     * at a Leader player this game.
     */
    public static boolean undercoverMet(final Game game, final Player who) {
        if (game.identityFacts.revealedNonLeaders() > 0) {
            return true;
        }
        final int me = game.getRegisteredPlayers().indexOf(who);
        final long attackers = game.identityFacts.leaderAttackers();
        final long others = me >= 0 && me < Long.SIZE ? attackers & ~(1L << me) : attackers;
        return others != 0L;
    }

    /** False only for an Unveil on an {@code Undercover} identity whose condition is not met yet. */
    public static boolean mayUnveil(final Card identity, final Player activator) {
        final CardState original = identity.getState(CardStateName.Original);
        if (original == null || !original.hasKeyword(Keyword.UNDERCOVER)) {
            return true;
        }
        return undercoverMet(identity.getGame(), activator);
    }

    // ------------------------------------------------------------------ "until you lose the game"

    /**
     * "Exile ... until you lose the game" (The Cathar): an identity whose original state has {@code SVar:ReturnExiledWhenYouLose:True}
     * returns every card it REMEMBERS (its exile effect has {@code RememberChanged$ True}) from exile to the battlefield, under its owner's
     * control, as the identity's controller loses. Nothing is kept outside the game: the cards are remembered ON the identity (which a
     * snapshot already carries), so a restored game returns them too. A token is gone from exile already and stays gone.
     */
    private static void returnExiledOnLoss(final Player p) {
        for (final Card id : identitiesOf(p)) {
            if (!"True".equals(originalSvar(id, "ReturnExiledWhenYouLose"))) {
                continue;
            }
            final List<Card> remembered = new ArrayList<>();
            for (final Object o : id.getRemembered()) {
                if (o instanceof Card c) {
                    remembered.add(c);
                }
            }
            id.clearRemembered();
            for (final Card c : remembered) {
                final Card now = p.getGame().getCardState(c, null);
                if (now != null && now.isInZone(ZoneType.Exile) && now.equalsWithGameTimestamp(c) && now.getOwner().isInGame()) {
                    p.getGame().getAction().moveTo(ZoneType.Battlefield, now, null, null);
                }
            }
        }
    }

    // ------------------------------------------------------------------ leaving the game

    /**
     * 702.TR01a: "as you lose the game, turn this face up", and 907.12, the game remembers the team a departed player was on. Turns
     * every face-down identity {@code p} controls face up WITHOUT its unveil trigger (it is not an unveil, 702.TR01d) and records
     * their role. Called first thing in {@code Game.onPlayerLost}, before the player's objects leave.
     */
    public static void revealOnLeaving(final Player p) {
        final Role r = teamRole(p);
        if (r != null) {
            p.getGame().identityFacts.setLastRole(p, r.name());
        }
        final List<Card> held = identitiesOf(p);
        if (!held.isEmpty()) {
            p.getGame().identityFacts.setLastName(p, nameOf(held.get(0)));
            p.getGame().identityFacts.setLastCard(p, held.get(0).getId());
        }
        returnExiledOnLoss(p);   // "until you lose the game" exile effects end first, before p's objects leave
        for (final Card c : held) {
            if (c.isFaceDown()) {
                c.forceTurnFaceUp();
                // the host words this row (identityRevealed); the card is face up and public from here on
                p.getGame().fireEvent(new GameEventAddLog(GameLogEntryType.STACK_RESOLVE,
                        p + " revealed their identity: " + nameOf(c), logFacts(p, c, "revealed")));
            }
        }
    }

    /** The {@link EventFacts} kind of the unveil and reveal rows; the host turns them into {@code identityUnveiled} / {@code identityRevealed}. */
    public static final String LOG_KIND = "identity";

    /** Facts for the log row of {@code p} unveiling or being revealed as {@code card} ({@code variant}: unveiled | revealed). */
    public static EventFacts logFacts(final Player p, final Card card, final String variant) {
        return EventFacts.of(LOG_KIND).actor(p.getView()).variant(variant).objectName(nameOf(card));
    }

    /** The card's own name, whichever way up it is (a face-down card has no characteristics, its Original state keeps the name). */
    public static String nameOf(final Card c) {
        final CardState original = c.getState(CardStateName.Original);
        return original == null ? c.getName() : original.getName();
    }

    /**
     * The name of the identity {@code p} is revealed as: the identity they control now, else the last one they controlled (907.12,
     * 907.13), else null. The caller decides who may be told (a face-down identity of a player still in the game is private).
     */
    public static String identityName(final Player p) {
        final List<Card> held = identitiesOf(p);
        return held.isEmpty() ? p.getGame().identityFacts.lastName(p) : nameOf(held.get(0));
    }

    /** 907.11b: an identity {@code owner} owned but another player controls stays in the game when {@code owner} leaves. */
    public static boolean staysWithController(final Card c, final Player owner) {
        return roleOf(c) != null && c.getController() != owner;
    }

    // ------------------------------------------------------------------ the hooks the core engine files call

    /**
     * {@code GameAction.checkGameOverCondition}'s Treachery hook (907.8, 907.8e), called with the stock check's {@code reason} and
     * {@code losers} once the ordinary losses are marked, and only when the flag is on. Returns false when the stock check must go on
     * alone (an ordinary loss in a game with no Leader); otherwise this method has done the rest of that check itself, exactly as the
     * stock tail does (remove the losers, set the outcome, end the game), and returns true. An alternate win ({@code reason} set) is the
     * whole hidden team's: the departed members win with the winner.
     */
    public static boolean settleGameOver(final Game game, final GameEndReason reason, final List<Player> losers) {
        final List<Player> out = losers == null ? new ArrayList<>() : losers;
        Verdict verdict = null;
        List<Player> altTeam = null;
        if (reason == null) {
            verdict = evaluate(game, out);
            if (verdict == null) {
                return false;   // no Leader: not a dealt Treachery game, the stock end-of-game check decides
            }
        } else {
            for (final Player p : game.getPlayers()) {
                if (p.hasWon()) {
                    altTeam = teamOf(game, p);
                    break;
                }
            }
        }
        for (final Player p : out) {
            game.onPlayerLost(p);
        }
        GameEndReason end = reason;
        if (verdict != null) {
            if (!verdict.over()) {
                return true;
            }
            recordTeamWin(verdict.winners());
            end = verdict.reason();
        } else if (altTeam != null) {
            recordTeamWin(altTeam);
        }
        game.setGameOver(end);
        game.getStack().clearSimultaneousStack();
        return true;
    }

    /** {@code PlayerProperty}'s hook: true for the 372.7 "[Role] player" properties ({@code IdentityLeader} ...). */
    public static boolean isRoleProperty(final String property) {
        return property.startsWith("Identity") && Role.ofSubtype(property.substring("Identity".length())) != null;
    }

    /** True when {@code player} satisfies the role property (see {@link #isRoleProperty}): they control a face-up identity of that role. */
    public static boolean hasRoleProperty(final Player player, final String property) {
        return isRolePlayer(player, Role.ofSubtype(property.substring("Identity".length())));
    }

    /** {@code Card.getAbilityCandidates}' hook: the Unveil special actions a face-down identity offers (702.TR01c). */
    public static List<SpellAbility> unveilAbilities(final CardState original) {
        final List<SpellAbility> out = new ArrayList<>();
        for (final KeywordInterface k : original.getCachedKeyword(Keyword.UNVEIL)) {
            out.addAll(k.getAbilities());
        }
        return out;
    }

    /**
     * {@code CardFactoryUtil}'s {@code Unveil:<cost>} (702.TR01c): a special action (ST$ = no stack) that pays the cost and turns this
     * identity face up. It exists only while the identity is face down in the command zone; Undercover is checked by
     * {@code SpellAbilityRestriction} ({@link #mayUnveil}). The cost may hold X, which the unveiled trigger reads (702.TR01e).
     * An optional second field names an SVar that reduces the cost ({@code K:Unveil:9:UnveilReduction}: "this cost is reduced by {1} for
     * each ..."), the stock {@code ReduceCost$ 1 | ReduceAmount$} ability parameters, so cost adjustment does the rest.
     */
    public static void addUnveil(final CardState card, final KeywordInterface inst, final String keyword, final boolean intrinsic) {
        final String[] fields = keyword.split(":", 3);
        final String unveilCost = fields[1];
        final String reduction = fields.length > 2 && !fields[2].isEmpty() ? " | ReduceCost$ 1 | ReduceAmount$ " + fields[2] : "";
        final String unveilAb = "ST$ SetState | Cost$ " + unveilCost + " | Mode$ TurnFaceUp | ActivationZone$ Command" + reduction
                + " | Secondary$ True | PresentDefined$ Self | IsPresent$ Card.faceDown+inZoneCommand"
                + " | SpellDescription$ Unveil " + new Cost(unveilCost, false).toSimpleString()
                + " (" + inst.getReminderText() + ")";
        final SpellAbility unveil = AbilityFactory.getAbility(unveilAb, card);
        // The AI pays an X (and a human's announced X is kept) by reading the ability's own SVar X as Count$xPaid, which a script
        // that names its X another way (XPaid, Reach) never defines.
        if (unveilCost.contains("X") && unveil.getSVar("X").isEmpty()) {
            unveil.setSVar("X", "Count$xPaid");
        }
        unveil.setIntrinsic(intrinsic);
        inst.addSpellAbility(unveil);
    }

    /**
     * {@code SetStateEffect}'s unveil (702.TR01e): the X paid for the unveil must outlive the special action, because the unveiled
     * trigger reads it later ({@code Count$xPaid}) and an activated ability's X is cleared as soon as it resolves: the trigger's cause
     * is a snapshot of the ability.
     */
    public static SpellAbility unveilCause(final SpellAbility sa) {
        return sa.getXManaCostPaid() == null ? sa : sa.copy(sa.getHostCard(), true);
    }

    /** {@code SetStateEffect}'s unveil row; the host words it from the facts (identityUnveiled), the card is face up and public now. */
    public static void logUnveiled(final Player p, final Card card) {
        p.getGame().fireEvent(new GameEventAddLog(GameLogEntryType.STACK_RESOLVE, p + " has unveiled " + card.getDisplayName(),
                logFacts(p, card, "unveiled")));
    }

    // ------------------------------------------------------------------ win and loss

    /** What the Treachery game-over check decided: still going, or over with these winners (empty: a draw). */
    public static final class Verdict {
        private final boolean over;
        private final List<Player> winners;

        private Verdict(final boolean over, final List<Player> winners) {
            this.over = over;
            this.winners = winners;
        }

        public boolean over() {
            return over;
        }

        public List<Player> winners() {
            return winners;
        }

        public GameEndReason reason() {
            return winners.isEmpty() ? GameEndReason.Draw : GameEndReason.AllOpponentsLost;
        }
    }

    /**
     * 907.8 after the ordinary loss checks marked their losers: returns null when the game has no Leader (not a dealt Treachery
     * game; the stock end-of-game check decides), else the verdict. Players the team loss takes out (907.8b, "can't lose" does not
     * save them) are marked lost and added to {@code losers}, which the caller then removes from the game.
     */
    public static Verdict evaluate(final Game game, final List<Player> losers) {
        final List<Player> all = new ArrayList<>(game.getRegisteredPlayers());
        final List<Player> leaders = new ArrayList<>();
        for (final Player p : all) {
            if (teamRole(p) == Role.LEADER) {
                leaders.add(p);
            }
        }
        if (leaders.isEmpty()) {
            return null;
        }
        boolean leaderLost = true;
        for (final Player l : leaders) {
            leaderLost &= l.hasLost();
        }
        if (leaderLost) {
            // 907.8b: the Leader's team loses with its Leader, even to "can't lose the game"
            for (final Player p : all) {
                if (!p.hasLost() && teamRole(p) != null && teamRole(p).isLeaderTeam()) {
                    loseWithTeam(p, losers);
                }
            }
            final List<Player> assassins = new ArrayList<>();
            boolean assassinInGame = false;
            for (final Player p : all) {
                if (teamRole(p) == Role.ASSASSIN) {
                    assassins.add(p);
                    assassinInGame |= !p.hasLost();
                }
            }
            if (assassinInGame) {
                for (final Player p : all) {
                    if (!p.hasLost() && teamRole(p) != Role.ASSASSIN) {
                        loseWithTeam(p, losers);   // the Traitors lose when the Assassins win
                    }
                }
                return new Verdict(true, assassins);
            }
            final List<Player> alive = new ArrayList<>();
            for (final Player p : all) {
                if (!p.hasLost()) {
                    alive.add(p);
                }
            }
            return alive.size() > 1 ? new Verdict(false, List.of()) : new Verdict(true, alive);
        }
        boolean opposition = false;
        for (final Player p : all) {
            final Role r = teamRole(p);
            if (!p.hasLost() && (r == null || !r.isLeaderTeam())) {
                opposition = true;
            }
        }
        if (opposition) {
            return new Verdict(false, List.of());
        }
        final List<Player> team = new ArrayList<>();
        for (final Player p : all) {
            final Role r = teamRole(p);
            if (r != null && r.isLeaderTeam()) {
                team.add(p);
            }
        }
        return new Verdict(true, team);
    }

    /** What the loss text names as the cause of a team loss: the engine prints it ("lost because an opponent has won by %s"). */
    public static final String LOSS_SOURCE = "Treachery";

    private static void loseWithTeam(final Player p, final List<Player> losers) {
        if (!losers.contains(p) && p.loseConditionMet(GameLossReason.OpponentWon, LOSS_SOURCE)) {
            losers.add(p);
        }
    }

    /**
     * 907.8e: a winning team wins together, members who already left included. Marks every departed member of {@code winners} as a
     * winner, so the outcome the engine and the host read lists the whole team.
     */
    public static void recordTeamWin(final Collection<Player> winners) {
        for (final Player p : winners) {
            if (p.hasLost()) {
                p.getStats().setOutcome(PlayerOutcome.win());   // a departed member of a winning team wins with it (907.8e)
            }
        }
    }
}
