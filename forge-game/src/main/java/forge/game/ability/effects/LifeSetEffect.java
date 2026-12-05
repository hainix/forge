package forge.game.ability.effects;

import com.google.common.collect.Lists;
import com.google.common.collect.Maps;
import forge.game.ability.AbilityKey;
import forge.game.ability.AbilityUtils;
import forge.game.ability.SpellAbilityEffect;
import forge.game.card.Card;
import forge.game.player.Player;
import forge.game.player.PlayerCollection;
import forge.game.player.PlayerController;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.TriggerType;
import forge.util.Lang;
import forge.util.Localizer;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

public class LifeSetEffect extends SpellAbilityEffect {

    /* (non-Javadoc)
     * @see forge.card.abilityfactory.AbilityFactoryAlterLife.SpellEffect#resolve(java.util.Map, forge.card.spellability.SpellAbility)
     */
    @Override
    public void resolve(SpellAbility sa) {
        final Card source = sa.getHostCard();
        final boolean redistribute = sa.hasParam("Redistribute");
        final int lifeAmount = redistribute ? 0 : AbilityUtils.calculateAmount(source, sa.getParam("LifeAmount"), sa);
        final List<Integer> lifetotals = new ArrayList<>();
        final PlayerController pc = sa.getActivatingPlayer().getController();

        PlayerCollection players = new PlayerCollection();
        if (sa.hasParam("PlayerChoices")) {
            PlayerCollection choices = AbilityUtils.getDefinedPlayers(source, sa.getParam("PlayerChoices"), sa);
            int n = 1;
            int min = 1;
            if (sa.hasParam("ChoiceAmount")) {
                if (sa.getParam("ChoiceAmount").equals("Any")) {
                    n = choices.size();
                    min = 0;
                } else {
                    n = AbilityUtils.calculateAmount(source, sa.getParam("ChoiceAmount"), sa);
                    min = n;
                }
            }
            final String prompt = sa.hasParam("ChoicePrompt") ? sa.getParam("ChoicePrompt") :
                    Localizer.getInstance().getMessage("lblChoosePlayer");
            List<Player> chosen = pc.chooseEntitiesForEffect(choices, min, n, null, sa, prompt, null,
                    null);
            players.addAll(chosen);
        } else {
            players = getTargetPlayers(sa);
        }

        if (players.isEmpty()) {
            return;
        }

        if (source.getGame().getRules().isSharedTeamLife()) {
            players = onePlayerPerTeam(players, sa);
        }

        if (redistribute) {
            for (final Player p : players) {
                if (!p.isInGame()) {
                    continue;
                }
                lifetotals.add(p.getLife());
            }
        }

        final Map<Player, Integer> lossMap = Maps.newHashMap();
        for (final Player p : players.threadSafeIterable()) {
            if (!p.isInGame()) {
                continue;
            }
            final int preLife = p.getLife();
            if (!redistribute) {
                p.setLife(lifeAmount, sa);
            } else {
                List<Integer> validChoices = getDistribution(players, true, lifetotals);
                int life = pc.chooseNumber(sa, Localizer.getInstance().getMessage("lblLifeTotal") + ": " + p, validChoices, p);
                p.setLife(life, sa);
                lifetotals.remove((Integer) life);
                players.remove(p);
            }
            final int diff = preLife - p.getLife();
            if (diff > 0) {
                lossMap.put(p, diff);
            }
        }
        if (!lossMap.isEmpty()) { // Run triggers if any player actually lost life
            final Map<AbilityKey, Object> runParams = AbilityKey.mapFromPIMap(lossMap);
            source.getGame().getTriggerHandler().runTrigger(TriggerType.LifeLostAll, runParams, false);
        }
    }

    /**
     * moxgate (Two-Headed Giant, CR 810.9d / 810.9f): "if an effect would set the life total of each player on a team
     * to a number, that team chooses one of its members. On that team, only that player is affected", and a
     * redistribution may not affect more than one member of each team. The team shares one total, so setting both
     * heads would only choose who takes the life-loss and life-gain triggers; this keeps one head per team. The
     * activating player chooses for their own team, a team the effect's controller is not on picks through its
     * first member. A team with a single member in {@code players} is untouched (order is preserved).
     */
    private static PlayerCollection onePlayerPerTeam(final PlayerCollection players, final SpellAbility sa) {
        final PlayerCollection kept = new PlayerCollection();
        final PlayerCollection handled = new PlayerCollection();
        for (final Player p : players) {
            if (handled.contains(p)) {
                continue;
            }
            final PlayerCollection team = new PlayerCollection();
            for (final Player q : players) {
                if (q.equals(p) || p.sameTeam(q)) {
                    team.add(q);
                }
            }
            handled.addAll(team);
            if (team.size() == 1) {
                kept.add(p);
                continue;
            }
            final Player chooser = team.contains(sa.getActivatingPlayer()) ? sa.getActivatingPlayer() : team.get(0);
            final Player pick = chooser.getController().chooseSingleEntityForEffect(team, sa,
                    Localizer.getInstance().getMessage("lblChoosePlayer"), null);
            kept.add(pick == null ? team.get(0) : pick);
        }
        final PlayerCollection ordered = new PlayerCollection();
        for (final Player p : players) {
            if (kept.contains(p)) {
                ordered.add(p);
            }
        }
        return ordered;
    }

    private static List<Integer> getDistribution(List<Player> players, boolean top, List<Integer> remainingChoices) {
        // distribution was successful
        if (players.isEmpty()) {
            // carry signal back
            remainingChoices.add(1);
            return remainingChoices;
        }
        List<Integer> validChoices = Lists.newArrayList(remainingChoices);
        for (Player p : players) {
            for (Integer choice : remainingChoices) {
                // 119.7/8 illegal choice
                if ((p.getLife() < choice && !p.canGainLife()) || (p.getLife() > choice && !p.canLoseLife())) {
                    if (top) {
                        validChoices.remove(choice);
                    }
                    continue;
                }

                // combination is valid, check next
                PlayerCollection nextPlayers = new PlayerCollection(players);
                nextPlayers.remove(p);
                List<Integer> nextChoices = Lists.newArrayList(remainingChoices);
                nextChoices.remove(choice);
                nextChoices = getDistribution(nextPlayers, false, nextChoices);
                if (nextChoices.isEmpty()) {
                    if (top) {
                        // top of recursion stack
                        validChoices.remove(choice);
                    }
                } else if (!top) {
                    return nextChoices;
                }
            }
            if (top) {
                // checking first player is enough
                return validChoices;
            }
        }
        return Lists.newArrayList();
    }

    /* (non-Javadoc)
     * @see forge.card.abilityfactory.AbilityFactoryAlterLife.SpellEffect#getStackDescription(java.util.Map, forge.card.spellability.SpellAbility)
     */
    @Override
    protected String getStackDescription(SpellAbility sa) {
        if (sa.hasParam("Redistribute")) {
            if (sa.hasParam("SpellDescription")) {
                return sa.getParam("SpellDescription");
            } else {
                return ("Please add StackDescription or SpellDescription for Redistribute in LifeSetEffect.");
            }
        }
        final StringBuilder sb = new StringBuilder();
        final int amount = AbilityUtils.calculateAmount(sa.getHostCard(), sa.getParam("LifeAmount"), sa);

        sb.append(Lang.joinHomogenous(getTargetPlayers(sa)));
        sb.append(" life total becomes ").append(amount).append(".");
        return sb.toString();
    }

}
