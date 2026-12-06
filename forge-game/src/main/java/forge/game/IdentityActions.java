package forge.game;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import forge.StaticData;
import forge.card.CardType;
import forge.card.CardTypeView;
import forge.card.ICardFace;
import forge.game.ability.AbilityFactory;
import forge.game.ability.AbilityKey;
import forge.game.ability.AbilityUtils;
import forge.game.card.Card;
import forge.game.card.CardCloneStates;
import forge.game.card.CardCollection;
import forge.game.card.CardCollectionView;
import forge.game.card.CardFactory;
import forge.game.card.CardState;
import forge.game.event.GameEventAddLog;
import forge.game.event.GameEventCardStatsChanged;
import forge.game.IdentityRules.Role;
import forge.game.player.Player;
import forge.game.replacement.ReplacementResult;
import forge.game.spellability.SpellAbility;
import forge.item.PaperCard;
import forge.util.MyRandom;
import forge.util.collect.FCollection;

/**
 * moxgate 0155 (Treachery, CR 907, 702.TR01, spec 2026-12-05, Task 4c): what the identity cards that touch the identity system itself do, behind ONE
 * effect API, {@code DB$ IdentityAction | Mode$ ...} (patch 0155's {@code IdentityActionEffect}, a one-line enum entry in {@code ApiType}). Nothing here
 * knows a card name: a script picks a mode and its parameters, and a 63rd identity that wants one of these works by adding its script.
 *
 * <ul>
 *   <li>{@code Mode$ Take | FromPlayer$ <player> | NewController$ <player, default You> | HideNonLeaders$ True}: the new controller takes every identity
 *       card the player controls ({@link #giveControl}), turning those that are not Leaders face down ({@link #hide}). {@code FromPlayer$ Replaced<Key>}
 *       reads the player the replaced event is about from the event's own parameters (a {@code GameLoss} replacement: {@code ReplacedAffected}).</li>
 *   <li>{@code Mode$ Remove | Defined$ <identity cards>}: the card leaves the game (outside the game, not exiled).</li>
 *   <li>{@code Mode$ Redistribute | HideNonLeaders$ True}: the activating player picks any number of the OTHER identity cards in the game and who of
 *       the players that control them takes which ({@code each player must control one identity card}); the picked cards that are not Leaders turn face down.</li>
 *   <li>{@code Mode$ Mask | Defined$ Self | NotRole$ Leader | AsRole$ Traitor}: as the identity is unveiled, X identity cards of another role than
 *       Leader are revealed at random from outside the game and the controller may make the card a copy of one of them, with its role replaced;
 *       the copy lasts until the card is turned face down ({@link #hide}) or masked again. The X paid is the unveil's; the copied card's own X is 0.</li>
 *   <li>{@code Continue$ True} (on a replacement chain's last ability): the event still happens as it would have, the effect only reacted to it.</li>
 * </ul>
 *
 * <p>Control of an identity moves its card to the new controller's command zone, remembers the team the old controller was on (907.12, so a player
 * who lost their identity is still on their last known team) and gives the face-down card's look to its NEW controller alone (the old grants go).
 * "May look at face-down identity cards you don't control" is an ordinary static ({@code MayLookAt$ You}), not code.</p>
 */
public final class IdentityActions {

    private IdentityActions() { }

    // ------------------------------------------------------------------ dispatch

    /** {@code IdentityActionEffect.resolve}: the whole effect, so the effect class is a one-line delegation. */
    public static void resolve(final SpellAbility sa) {
        final String mode = sa.getParamOrDefault("Mode", "");
        switch (mode) {
            case "Take":
                take(sa);
                break;
            case "Remove":
                remove(sa);
                break;
            case "Redistribute":
                redistribute(sa);
                break;
            case "Mask":
                mask(sa);
                break;
            default:
                // a typo in a script must never be a silent no-op (the corpus test also reads every script)
                throw new IllegalStateException("IdentityAction needs Mode$ Take, Remove, Redistribute or Mask, not '" + mode + "' (" + sa.getHostCard() + ")");
        }
        if ("True".equals(sa.getParam("Continue"))) {
            @SuppressWarnings("unchecked")
            final Map<AbilityKey, Object> original = (Map<AbilityKey, Object>) sa.getReplacingObject(AbilityKey.OriginalParams);
            if (original != null) {
                // this only reacted to the event ("as a player loses the game ..."): it is not replaced, the stock check goes on and the player loses
                original.put(AbilityKey.ReplacementResult, ReplacementResult.NotReplaced);
            }
        }
    }

    // ------------------------------------------------------------------ control

    private static void take(final SpellAbility sa) {
        final List<Player> from = players(sa, "FromPlayer");
        final List<Player> to = AbilityUtils.getDefinedPlayers(sa.getHostCard(), sa.getParamOrDefault("NewController", "You"), sa);
        if (to.isEmpty()) {
            return;
        }
        final boolean hide = "True".equals(sa.getParam("HideNonLeaders"));
        for (final Player p : from) {
            for (final Card c : IdentityRules.identitiesOf(p)) {
                giveControl(c, to.get(0));
                if (hide) {
                    hide(c);
                }
            }
        }
    }

    private static void remove(final SpellAbility sa) {
        for (final Card c : AbilityUtils.getDefinedCards(sa.getHostCard(), sa.getParamOrDefault("Defined", "Self"), sa)) {
            if (IdentityRules.roleOf(c) != null) {
                unmask(c);
                c.getGame().getAction().ceaseToExist(c, true);
            }
        }
    }

    /**
     * The activating player picks any number of the other identity cards and, one by one, which of the players that control them takes it
     * (907: every player ends up controlling one identity card). Nothing is applied until every card has its new controller.
     */
    private static void redistribute(final SpellAbility sa) {
        final Player you = sa.getActivatingPlayer();
        final Game game = you.getGame();
        final Card source = sa.getHostCard();
        final CardCollection candidates = new CardCollection();
        for (final Player owner : game.getRegisteredPlayers()) {
            for (final Card c : owner.getCardsIn(forge.game.zone.ZoneType.Command)) {
                if (c != source && IdentityRules.roleOf(c) != null && c.getController().isInGame()) {
                    candidates.add(c);
                }
            }
        }
        if (candidates.isEmpty()) {
            return;
        }
        final CardCollectionView picked = you.getController().chooseCardsForEffect(candidates, sa,
                "Choose any number of other identity cards to redistribute", 0, candidates.size(), true, null);
        if (picked == null || picked.isEmpty()) {
            return;
        }
        final List<Player> free = new ArrayList<>();
        for (final Card c : picked) {
            if (!free.contains(c.getController())) {
                free.add(c.getController());
            }
        }
        final List<Card> order = new ArrayList<>(picked);
        final List<Player> newControllers = new ArrayList<>();
        for (final Card c : order) {
            Player next;
            if (free.isEmpty()) {
                next = c.getController();
            } else if (free.size() == 1) {
                next = free.get(0);
            } else {
                next = you.getController().chooseSingleEntityForEffect(new FCollection<>(free), sa,
                        "Choose the player who controls " + IdentityRules.nameOf(c), false, null);
                if (next == null || !free.contains(next)) {
                    next = free.get(0);
                }
            }
            free.remove(next);
            newControllers.add(next);
        }
        final boolean hide = "True".equals(sa.getParam("HideNonLeaders"));
        for (int i = 0; i < order.size(); i++) {
            giveControl(order.get(i), newControllers.get(i));
        }
        if (hide) {
            for (final Card c : order) {
                hide(c);
            }
        }
    }

    /**
     * {@code to} controls {@code c} from now on. The old controller's team is remembered first (907.12: nobody is ever without a last known team),
     * the card moves to the new controller's command zone like any permanent that changes hands, and a face-down card's look follows it.
     */
    public static void giveControl(final Card c, final Player to) {
        final Player prev = c.getController();
        if (prev == to) {
            return;
        }
        final Game game = c.getGame();
        final Role role = IdentityRules.roleOf(c);
        if (role != null) {
            game.identityFacts.setLastRole(prev, role.name());
            game.identityFacts.setLastName(prev, IdentityRules.nameOf(c));
            game.identityFacts.setLastCard(prev, c.getId());
        }
        c.setController(to, game.getNextTimestamp());
        game.getAction().controllerChangeZoneCorrection(c);
        relook(c);
    }

    /** A face-down identity may be looked at by its controller only (the old grants, its previous controller's, go); a face-up one needs none. */
    static void relook(final Card c) {
        if (!c.isFaceDown()) {
            return;
        }
        for (final Long ts : new ArrayList<>(c.getMayLookAtGrants().keySet())) {
            c.removeMayLookAt(ts);
        }
        c.addMayLookAt(c.getGame().getNextTimestamp(), List.of(c.getController()));
    }

    /** Turn an identity face down (never a Leader's: a Leader stays face up, 907.7), ending a mask it wore, and look only for its controller. */
    public static void hide(final Card c) {
        if (IdentityRules.roleOf(c) == Role.LEADER) {
            return;
        }
        if (!c.isFaceDown()) {
            unmask(c);
            c.turnFaceDown();
        }
        relook(c);
    }

    // ------------------------------------------------------------------ masks

    /**
     * "As this identity is unveiled, reveal up to X identity cards of another role than {@code NotRole} at random from outside the game; you may
     * choose one. Until it is turned face down it is a copy of that card, except for its role": the replacement of the turn face up, so the copied
     * card's own "when unveiled" abilities are the ones that trigger. The unveil's X is read (and the copy's own X made 0) from the cause.
     */
    private static void mask(final SpellAbility sa) {
        final Card host = AbilityUtils.getDefinedCards(sa.getHostCard(), sa.getParamOrDefault("Defined", "Self"), sa).stream().findFirst().orElse(null);
        if (host == null || IdentityRules.roleOf(host) == null) {
            return;
        }
        final Game game = host.getGame();
        int x = 0;
        @SuppressWarnings("unchecked")
        final Map<AbilityKey, Object> original = (Map<AbilityKey, Object>) sa.getReplacingObject(AbilityKey.OriginalParams);
        if (original != null && original.get(AbilityKey.Cause) instanceof SpellAbility cause) {
            x = cause.getXManaCostPaid() == null ? 0 : cause.getXManaCostPaid();
            cause.setXManaCostPaid(0);   // "If the copied identity card has an X in its abilities, X is 0"
        }
        final Role notRole = Role.ofSubtype(sa.getParamOrDefault("NotRole", ""));
        final Role asRole = Role.ofSubtype(sa.getParamOrDefault("AsRole", IdentityRules.roleOf(host).subtype));
        final List<String> pool = outsideTheGame(game, notRole);
        Collections.shuffle(pool, MyRandom.getRandom());
        final List<String> revealed = new ArrayList<>(pool.subList(0, Math.max(0, Math.min(x, pool.size()))));
        if (revealed.isEmpty()) {
            return;
        }
        final Player you = host.getController();
        game.fireEvent(new GameEventAddLog(GameLogEntryType.STACK_RESOLVE, you + " reveals identity cards from outside the game: " + String.join(", ", revealed)));
        if (!you.getController().confirmAction(sa, null, "Choose one of the revealed identity cards to become a copy of?", host, null)) {
            return;
        }
        final List<ICardFace> faces = new ArrayList<>();
        for (final String name : revealed) {
            final PaperCard pc = StaticData.instance().getCommonCards().getUniqueByName(name);
            if (pc != null) {
                faces.add(pc.getRules().getMainPart());
            }
        }
        final String chosen = you.getController().chooseCardName(sa, faces, "Choose the identity card to become a copy of");
        if (chosen == null || chosen.isEmpty() || !revealed.contains(chosen)) {
            return;
        }
        applyMask(host, chosen, asRole);
    }

    /** The identity cards of the card database that are not in this game and not of {@code notRole}: "outside the game" (the host registers only scripted ones). */
    public static List<String> outsideTheGame(final Game game, final Role notRole) {
        final List<String> inGame = new ArrayList<>();
        for (final Card c : game.getCardsInGame()) {
            if (IdentityRules.roleOf(c) != null) {
                inGame.add(IdentityRules.nameOf(c));
            }
        }
        final List<String> out = new ArrayList<>();
        for (final PaperCard pc : StaticData.instance().getCommonCards().getUniqueCards()) {
            final CardTypeView type = pc.getRules().getType();
            if (!type.hasType(CardType.CoreType.Identity)) {
                continue;
            }
            Role r = null;
            for (final Role role : Role.values()) {
                if (type.hasSubtype(role.subtype)) {
                    r = role;
                }
            }
            if (r != null && r != notRole && !inGame.contains(pc.getName())) {
                out.add(pc.getName());
            }
        }
        return out;
    }

    /** {@code host} becomes a copy of the identity card {@code name}, except its role is {@code asRole}; remembered per game so a snapshot can put it back. */
    public static void applyMask(final Card host, final String name, final Role asRole) {
        applyMask(host, name, asRole, 0L, 0);
    }

    /**
     * {@link #applyMask(Card, String, Role)} at the clone state's own timestamp {@code stamp} and the template card id {@code templateId} (a snapshot
     * restore puts the copy back exactly as it was, so the restored game is the live game); 0 mints new ones.
     */
    public static void applyMask(final Card host, final String name, final Role asRole, final long stamp, final int templateId) {
        final PaperCard pc = StaticData.instance().getCommonCards().getUniqueByName(name);
        if (pc == null) {
            return;
        }
        unmask(host);
        final Game game = host.getGame();
        final Card template = templateId > 0 ? CardFactory.getCard(pc, host.getOwner(), templateId, game) : Card.fromPaperCard(pc, host.getOwner());
        final SpellAbility cause = AbilityFactory.getAbility("DB$ IdentityAction | Mode$ Mask", host);
        final CardCloneStates states = CardFactory.getCloneStates(template, host, cause);
        for (final CardState st : states.values()) {
            final CardType type = new CardType(st.getType());
            for (final Role r : Role.values()) {
                type.remove(r.subtype);
            }
            if (asRole != null) {
                type.addAll(List.of(asRole.subtype));
            }
            st.setType(type);
        }
        final long ts = stamp > 0L ? stamp : game.getNextTimestamp();
        host.addCloneState(states, ts);
        host.updateStateForView();
        game.identityFacts.setMask(host.getId(), name, ts, template.getId());
        game.fireEvent(new GameEventCardStatsChanged(host));
    }

    /** {@code Card.turnFaceDown}'s delegation: whatever turned the identity face down (its own ability, an effect, {@link #hide}), a mask it wore ends. */
    public static void turnedFaceDown(final Card c) {
        unmask(c);
    }

    /** The copy a mask made ends (turned face down, removed, masked again). */
    static void unmask(final Card c) {
        final IdentityFacts facts = c.getGame().identityFacts;
        final Long ts = facts.maskTimestamp(c.getId());
        if (ts != null) {
            c.removeCloneState(ts);
            facts.clearMask(c.getId());
            c.updateStateForView();
        }
    }

    // ------------------------------------------------------------------ parameters

    /** The players a param names; {@code Replaced<Key>} reads that key of the replaced event's own parameters (the loser of a GameLoss: {@code ReplacedAffected}). */
    private static List<Player> players(final SpellAbility sa, final String key) {
        final String value = sa.getParamOrDefault(key, "You");
        if (value.startsWith("Replaced")) {
            @SuppressWarnings("unchecked")
            final Map<AbilityKey, Object> original = (Map<AbilityKey, Object>) sa.getReplacingObject(AbilityKey.OriginalParams);
            final List<Player> out = new ArrayList<>();
            if (original != null && original.get(AbilityKey.fromString(value.substring("Replaced".length()))) instanceof Player p) {
                out.add(p);
            }
            return out;
        }
        return AbilityUtils.getDefinedPlayers(sa.getHostCard(), value, sa);
    }
}
