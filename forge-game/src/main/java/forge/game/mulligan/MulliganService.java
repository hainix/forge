package forge.game.mulligan;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import com.google.common.collect.Lists;

import forge.MulliganDefs;
import forge.StaticData;
import forge.game.Game;
import forge.game.GameRules;
import forge.game.GameType;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.event.GameEventMulliganDecision;
import forge.game.player.Player;
import forge.game.zone.ZoneType;

public class MulliganService {
    Player firstPlayer;
    Game game;
    List<AbstractMulligan> mulligans = Lists.newArrayList();

    public MulliganService(Player player) {
        firstPlayer = player;
        game = firstPlayer.getGame();
    }

    /**
     * CR 103.5c: "In a multiplayer game and in any Brawl game, the first mulligan a player takes
     * doesn't count toward the number of cards that player will put on the bottom of their library
     * or the number of mulligans that player may take."
     *
     * <p>Commander is added to the rule's own two cases because Commander IS the multiplayer
     * variant — the heads-up variant is a separate format. Moxgate seats exactly two players for
     * every solo Commander game (you plus one AI), so a raw seat count left the rule unreachable
     * for the format that needs it most, and the same deck was charged for its first mulligan
     * solo but not in a pod (moxgate, br-20260823-un1ug7).</p>
     *
     * <p>Mirrored on the client by {@code src/formats/mulliganRules.ts} so the casual sim and the
     * strict engine deal the same opening hand.</p>
     *
     * <p>Split out of {@link #initializeMulligans()} so it is directly testable without standing
     * up a whole {@link Game}.</p>
     */
    public static boolean firstMulliganIsFree(final int playerCount, final GameRules rules) {
        if (playerCount > 2) {
            return true;
        }
        // A heads-up format with a plain London mulligan (Duel Commander 401.2) charges it under Commander too.
        if (rules != null && rules.isFirstMulliganChargedHeadsUp()) {
            return false;
        }
        return rules != null
                && (rules.hasAppliedVariant(GameType.Brawl)
                        || rules.hasAppliedVariant(GameType.Commander));
    }

    public void perform() {
        initializeMulligans();
        runPlayerMulligans();
        runPostMulligans();
    }

    private void initializeMulligans() {
        List<Player> whoCanMulligan = Lists.newArrayList(game.getPlayers());
        int offset = whoCanMulligan.indexOf(firstPlayer);

        for (int i = 0; i < offset; i++) {
            whoCanMulligan.add(whoCanMulligan.remove(0));
        }

        boolean firstMullFree = firstMulliganIsFree(game.getPlayers().size(), game.getRules());

        for (Player player : whoCanMulligan) {
            MulliganDefs.MulliganRule rule = StaticData.instance().getMulliganRule();
            AbstractMulligan mulligan;
            switch (rule) {
                case Original:
                    mulligan = new OriginalMulligan(player, firstMullFree);
                    break;
                case Paris:
                    mulligan = new ParisMulligan(player, firstMullFree);
                    break;
                case Vancouver:
                    mulligan = new VancouverMulligan(player, firstMullFree);
                    break;
                case London:
                    mulligan = new LondonMulligan(player, firstMullFree);
                    break;
                case Houston:
                    mulligan = new HoustonMulligan(player, firstMullFree);
                    break;
                default:
                    mulligan = new VancouverMulligan(player, firstMullFree);
                    break;
            }

            mulligans.add(mulligan);
            mulligan.beforeFirstMulligan();
        }
    }

    private void runPlayerMulligans() {
        boolean allKept;
        do {
            allKept = true;
            for (AbstractMulligan mulligan : mulligans) {
                if (mulligan.hasKept()) {
                    continue;
                }

                Player p = mulligan.getPlayer();

                boolean keep = !mulligan.canMulligan() ||
                        p.getController().mulliganKeepHand(
                                firstPlayer,
                                mulligan.tuckCardsDuringMulligan()
                        );

                if (game.isGameOver()) {
                    // conceded during mulligan prompt
                    return;
                }

                final int handSize = p.getCardsIn(ZoneType.Hand).size();
                if (keep) {
                    // moxgate (hookfacts): state the decision. The bottomed cards are what the keep moved out of the
                    // hand (London / Houston tuck inside keep()).
                    final Set<Integer> leftHand = new HashSet<>();
                    for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                        leftHand.add(c.getId());
                    }
                    mulligan.keep();
                    for (final Card c : p.getCardsIn(ZoneType.Hand)) {
                        leftHand.remove(c.getId()); // what is left of it left the hand during keep()
                    }
                    final List<CardView> bottomed = new ArrayList<>();
                    // each tuck appends at the bottom, so the library's own order is the order they were put back
                    for (final Card c : p.getCardsIn(ZoneType.Library)) {
                        if (leftHand.contains(c.getId())) {
                            bottomed.add(c.getView());
                        }
                    }
                    mulligan.logKeep(); // moxgate 0084: the keep row now, not at the end of the process
                    game.fireEvent(new GameEventMulliganDecision(p.getView(), handSize, true, bottomed));
                    continue;
                }

                allKept = false;
                game.fireEvent(new GameEventMulliganDecision(p.getView(), handSize, false, List.of()));
                mulligan.mulligan();
            }
        } while (!allKept);
    }

    private void runPostMulligans() {
        for (AbstractMulligan mulligan : mulligans) {
            mulligan.afterMulligan();
        }
    }
}