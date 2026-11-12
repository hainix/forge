package forge.gamemodes.match.input;

import com.google.common.collect.Iterables;
import com.google.common.collect.Lists;
import com.google.common.collect.Sets;
import forge.game.GameEntity;
import forge.game.GameObject;
import forge.game.ability.ApiType;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.player.Player;
import forge.game.player.PlayerView;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityStackInstance;
import forge.game.spellability.TargetRestrictions;
import forge.gamemodes.match.Selection;
import forge.localinstance.properties.ForgeConstants;
import forge.localinstance.properties.ForgePreferences;
import forge.model.FModel;
import forge.player.PlayerControllerHuman;
import forge.trackable.TrackableObject;
import forge.util.*;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.function.Predicate;

public final class InputSelectTargets extends InputSyncronizedBase {
    private final List<Card> choices;
    // some cards can be targeted several times (eg: distribute damage as you choose)
    private final Set<GameEntity> targets = Sets.newHashSet();
    private final TargetRestrictions tgt;
    private final SpellAbility sa;
    private final Integer numTargets;
    private final int initialMin;
    private final int initialMax;
    private final Collection<Integer> divisionValues;
    private Card lastTarget = null;
    private boolean bCancel = false;
    private boolean bOk = false;
    private final boolean mandatory;
    private Predicate<GameObject> filter;
    private boolean mustTargetFiltered;
    private static final long serialVersionUID = -1091595663541356356L;

    public boolean hasCancelled() { return bCancel; }
    public boolean hasPressedOk() { return bOk; }

    // moxgate patch 0087: typed read access to the window's constructor state, so a host never has to
    // reflect into private fields (a renamed field is a compile error here, not a silent null there).
    /** The engine's own "this window must be answered" flag: a trigger or must-target ability with candidates. */
    public boolean isMandatory() { return mandatory; }
    /** The cards the window offers, read-only. */
    public List<Card> getChoices() { return java.util.Collections.unmodifiableList(choices); }
    /** The ability being targeted. */
    public SpellAbility getSpellAbility() { return sa; }
    /** An exact number of targets owed, or null when the ability's own min/max apply. */
    public Integer getNumTargets() { return numTargets; }
    /** The divided-as-you-choose values still to hand out (live, read-only), or null when not divided. */
    public Collection<Integer> getDivisionValues() {
        return divisionValues == null ? null : java.util.Collections.unmodifiableCollection(divisionValues);
    }
    /** The caller's extra target filter, or null. */
    public Predicate<GameObject> getFilter() { return filter; }
    /** True when the window refuses players outright and ends after one card (a must-target-filtered pick). */
    public boolean isMustTargetFiltered() { return mustTargetFiltered; }

    public InputSelectTargets(final PlayerControllerHuman controller, final List<Card> choices, final SpellAbility sa, final boolean mandatory, Integer numTargets, Collection<Integer> divisionValues, Predicate<GameObject> filter, boolean mustTargetFiltered) {
        super(controller);
        this.choices = choices;
        this.tgt = sa.getTargetRestrictions();
        this.sa = sa;
        this.mandatory = mandatory;
        this.numTargets = numTargets;
        this.divisionValues = divisionValues;
        this.filter = filter;

        this.mustTargetFiltered = mustTargetFiltered;
        for (final Card card : sa.getTargets().getTargetCards()) {
            targets.add(card);
            lastTarget = card;
        }

        initialMin = numTargets != null ? numTargets : sa.getMinTargets();
        initialMax = numTargets != null ? numTargets : sa.getMaxTargets();
    }

    /** The valid cards, the players that can still be picked, and what this spell's steps have chosen so far. */
    @Override
    protected Selection getSelection() {
        final List<Player> valid = new ArrayList<>();
        if (!mustTargetFiltered) { // same checks as onPlayerSelected
            for (final Player p : getController().getGame().getPlayers()) {
                if (targets.contains(p) || p.hasLost() || !sa.canTarget(p)) { continue; }
                if (sa.isSpell() && sa.getHostCard().isAura() && !p.canBeAttached(sa.getHostCard(), sa)) { continue; }
                if (filter != null && !filter.test(p)) { continue; }
                valid.add(p);
            }
        }
        final List<TrackableObject> offered = new ArrayList<>(PlayerView.getCollection(valid));
        final List<TrackableObject> chosen = TargetingProgress.chosenTargets(sa);
        // spells on the stack that are valid Card targets: make their stack entries tappable
        for (final SpellAbilityStackInstance si : getController().getGame().getStack()) {
            final SpellAbility onStack = si.getSpellAbility();
            final Card host = onStack.getHostCard();
            if (!onStack.isSpell() || host == null || !choices.contains(host)) { continue; }
            offered.add(si.getView());
            if (targets.contains(host)) {
                chosen.add(si.getView());
            }
        }
        return new Selection(new ArrayList<>(CardView.getCollection(choices)), initialMin, initialMax, offered, chosen, List.of());
    }

    @Override
    public void showMessage() {
        // Display targeting card in cardDetailPane in case it's not obviously visible.
        getController().getGui().setCard(CardView.get(sa.getHostCard()));
        final StringBuilder sb = new StringBuilder();
        if (FModel.getPreferences().getPrefBoolean(ForgePreferences.FPref.UI_DETAILED_SPELLDESC_IN_PROMPT)) {
            // sb.append(sa.getStackDescription().replace("(Targeting ERROR)", "")).append("\n").append(tgt.getVTSelection());
            // Apparently <b>...</b> tags do not work in mobile Forge, so don't include them (for now)
            sb.append(sa.getHostCard().toString()).append(" - ");
            String abilityDescript = sa.toString();
            if(abilityDescript.isEmpty()) //If this is a sub-ability with no description, inherit from the parent.
                abilityDescript = sa.getRootAbility().toString();
            sb.append(abilityDescript).append("\n");
            if(!ForgeConstants.isGdxPortLandscape)
                sb.append("\n");
            sb.append(tgt.getVTSelection());
        } else {
            sb.append(sa.getHostCard()).append(" - ").append(tgt.getVTSelection());
        }
        if (!targets.isEmpty()) {
            sb.append("\nTargeted: ");
        }
        for (final GameEntity o : targets) {
            //if it's not in gdx port landscape mode, append the linebreak
            if (!ForgeConstants.isGdxPortLandscape)
                sb.append("\n");
            sb.append(o);
            //if it's in gdx port landscape mode, instead append the comma with space...
            if (ForgeConstants.isGdxPortLandscape)
                sb.append(", ");
        }
        if (!sa.getUniqueTargets().isEmpty()) {
            sb.append("\nParent Targeted:");
            sb.append(sa.getUniqueTargets());
        }

        final int maxTargets = Objects.requireNonNullElse(numTargets, sa.getMaxTargets());
        final int targeted = sa.getTargets().size();
        if (maxTargets > 1) {
            sb.append(TextUtil.concatNoSpace("\n(", String.valueOf(maxTargets - targeted), " more can be targeted)"));
        }

        String name = sa.getHostCard().getTranslatedName();
        String message = TextUtil.fastReplace(TextUtil.fastReplace(sb.toString(),
                "CARDNAME", name), "(Targeting ERROR)", "");
        message = TextUtil.fastReplace(message, "NICKNAME", Lang.getInstance().getNickName(name));
        showMessage(message, sa.getView());

        if (divisionValues != null && !divisionValues.isEmpty() && sa.getMinTargets() == 0 && sa.getTargets().size() == 0) {
            // extra logic for Divided with min targets = 0, should only work if num targets are 0 too
            getController().getGui().updateButtons(getOwner(), true, true, false);
        } else if (!sa.isMinTargetChosen() || (numTargets != null && targets.size() != numTargets) || (divisionValues != null && !divisionValues.isEmpty())) {
            // If reached Minimum targets, enable OK button
            if (mandatory && tgt.hasCandidates(sa)) {
                // Player has to click on a target
                getController().getGui().updateButtons(getOwner(), false, false, false);
            } else {
                getController().getGui().updateButtons(getOwner(), false, true, false);
            }
        } else {
            if (mandatory && tgt.hasCandidates(sa)) {
                // Player has to click on a target or ok
                getController().getGui().updateButtons(getOwner(), true, false, true);
            } else {
                getController().getGui().updateButtons(getOwner(), true, true, true);
            }
        }
    }

    @Override
    protected void onCancel() {
        bCancel = true;
        this.done();
    }

    @Override
    protected void onOk() {
        bOk = true;
        this.done();
    }

    @Override
    protected boolean onCardSelected(final Card card, final List<Card> otherCardsToSelect, final ITriggerEvent triggerEvent) {
        if (targets.contains(card)) {
            removeTarget(card);
            return false;
        }

        final String refusal = cardRefusal(card, targets, lastTarget);
        if (refusal != null) {
            showMessage(sa.getHostCard() + " - " + refusal);
            return false;
        }

        if (divisionValues != null && !divisionValues.isEmpty()) {
            Boolean val = onDividedAsYouChoose(card);
            if (val != null) {
                return val;
            }
        }
        addTarget(card);
        if (otherCardsToSelect != null) {
            for (final Card other : otherCardsToSelect) {
                if (isFinished() || hasAllTargets()) break;
                onCardSelected(other, null, triggerEvent);
            }
        }
        return true;
    }

    /**
     * moxgate patch 0087: why {@code card} cannot be picked as a target in this window right now, or
     * {@code null} when it can. The text is what the window shows after "{host} - ". Pure: nothing is
     * selected, shown or mutated, and a card that is ALREADY a target is not special-cased (selecting
     * one toggles it off, which {@link #onCardSelected} handles before asking this).
     *
     * <p>The cumulative tests (a total mana value / power cap, same or different controllers, equal
     * toughness, different mana values or names, a shared creature or card type) read the picks made
     * SO FAR, passed in as {@code picked} (and {@code last}, the most recent card among them): the live
     * window passes its own, {@link #refusalGiven} passes a caller's staged list.
     */
    private String cardRefusal(final Card card, final Collection<? extends GameEntity> picked, final Card last) {
        // TODO should use sa.canTarget(card) instead?
        // it doesn't have messages

        if (sa.isSpell() && sa.getHostCard().isAura()) {
            String msg = card.cantBeAttachedMsg(sa.getHostCard(), sa);
            if (msg != null) {
                return msg;
            }
        }
        //If the card is not a valid target
        if (!card.canBeTargetedBy(sa)) {
            return "Cannot target this card (Shroud? Protection? Restrictions).";
        }

        // If the cards can't share a creature type
        if (tgt.isWithoutSameCreatureType() && last != null && card.sharesCreatureTypeWith(last)) {
            return "Cannot target this card (should not share a creature type)";
        }
        // If the cards share a creature type
        if (tgt.isWithSameCreatureType() && last != null && !card.sharesCreatureTypeWith(last)) {
            return "Cannot target this card (should share a creature type)";
        }

        // If the cards share a card type
        if (tgt.isWithSameCardType() && last != null && !card.sharesCardTypeWith(last)) {
            return "Cannot target this card (should share a Card type)";
        }

        if (sa.hasParam("MaxTotalTargetCMC")) {
            int maxTotalCMC = tgt.getMaxTotalCMC(sa.getHostCard(), sa);
            if (maxTotalCMC > 0) {
                int soFar = Aggregates.sum(cardsOf(picked), Card::getCMC);
                if (!picked.contains(card)) {
                    soFar += card.getCMC();
                }
                if (soFar > maxTotalCMC) {
                    return "Cannot target this card (mana value limit exceeded)";
                }
            }
        }

        if (sa.hasParam("MaxTotalTargetPower")) {
            int maxTotalPower = tgt.getMaxTotalPower(sa.getHostCard(), sa);
            if (maxTotalPower > 0) {
                int soFar = Aggregates.sum(cardsOf(picked), Card::getNetPower);
                if (!picked.contains(card)) {
                    soFar += card.getNetPower();
                }
                if (soFar > maxTotalPower) {
                    return "Cannot target this card (power limit exceeded)";
                }
            }
        }

        // If all cards must have same controllers
        if (tgt.isSameController()) {
            final List<Player> targetedControllers = new ArrayList<>();
            for (final GameObject o : picked) {
                if (o instanceof Card) {
                    final Player p = ((Card) o).getController();
                    targetedControllers.add(p);
                }
            }
            if (!targetedControllers.isEmpty() && !targetedControllers.contains(card.getController())) {
                return "Cannot target this card (must have same controller)";
            }
        }

        // If all cards must have different controllers
        if (tgt.isDifferentControllers() || tgt.isForEachPlayer()) {
            final List<Player> targetedControllers = new ArrayList<>();
            for (final GameObject o : picked) {
                if (o instanceof Card) {
                    final Player p = ((Card) o).getController();
                    targetedControllers.add(p);
                }
            }
            if (targetedControllers.contains(card.getController())) {
                return "Cannot target this card (must have different controllers)";
            }
        }

        // If all cards must have equal toughness
        if (tgt.isEqualToughness()) {
            final List<Integer> tgtTs = new ArrayList<>();
            for (final GameObject o : picked) {
                if (o instanceof Card) {
                    final Integer cmc = ((Card) o).getNetToughness();
                    tgtTs.add(cmc);
                }
            }
            if (!tgtTs.isEmpty() && !tgtTs.contains(card.getNetToughness())) {
                return "Cannot target this card (must have equal toughness)";
            }
        }

        // If all cards must have different mana values
        if (tgt.isDifferentCMC()) {
            final List<Integer> targetedCMCs = new ArrayList<>();
            for (final GameObject o : picked) {
                if (o instanceof Card) {
                    final Integer cmc = ((Card) o).getCMC();
                    targetedCMCs.add(cmc);
                }
            }
            if (targetedCMCs.contains(card.getCMC())) {
                return "Cannot target this card (must have different mana values)";
            }
        }

        if (tgt.isDifferentNames()) {
            for (final GameObject o : picked) {
                if (o instanceof Card c && c.sharesNameWith(card)) {
                    return "Cannot target this card (must have different names)";
                }
            }
        }

        if (!choices.contains(card)) {
            return "The selected card is not " + Lang.nounWithAmount(1, tgt.getValidDesc()) + ".";
        }
        return null;
    }

    /**
     * moxgate patch 0087: whether this window would take {@code card} as a target if it were selected,
     * ignoring whether it is already targeted (the exact test {@link #onCardSelected} applies before it
     * adds one). A pure query for hosts that must answer "may this be aimed at here?" without driving the
     * input.
     */
    public boolean acceptsCard(final Card card) {
        return cardRefusal(card, targets, lastTarget) == null;
    }

    private static List<Card> cardsOf(final Collection<? extends GameEntity> picked) {
        final List<Card> cards = new ArrayList<>();
        for (final GameEntity ge : picked) {
            if (ge instanceof Card c) {
                cards.add(c);
            }
        }
        return cards;
    }

    /**
     * moxgate patch 0087: why {@code card} would be refused if it were selected AFTER the picks in
     * {@code picked} (in click order; the last card in it plays the part of the window's own most
     * recent target), or {@code null} when it would be taken. The same test {@link #onCardSelected}
     * applies, against a caller's pick list instead of the window's own: a host answers "would this
     * staged set be legal?" without driving the input or touching the picks the window holds.
     */
    public String refusalGiven(final Card card, final List<? extends GameEntity> picked) {
        Card last = null;
        for (final GameEntity ge : picked) {
            if (ge instanceof Card c) {
                last = c;
            }
        }
        return cardRefusal(card, picked, last);
    }

    /** moxgate patch 0087: why {@code player} cannot be picked here, or {@code null} (no test reads other picks). */
    public String refusalGiven(final Player player) {
        return playerRefusal(player);
    }

    /**
     * moxgate patch 0087: why {@code player} cannot be picked as a target here, or {@code null} when it
     * can. Same contract as {@link #cardRefusal}.
     */
    private String playerRefusal(final Player player) {
        if (player.hasLost()) {
            return "Cannot target this player - already lost.";
        }

        //TODO return the correct reason to display
        if (sa.isSpell() && sa.getHostCard().isAura() && !player.canBeAttached(sa.getHostCard(), sa)) {
            return "Cannot enchant this player (Hexproof? Protection? Restrictions?).";
        }
        if (!sa.canTarget(player) || mustTargetFiltered) {
            return "Cannot target this player (Hexproof? Protection? Restrictions?).";
        }
        if (filter != null && !filter.test(player)) {
            return "Cannot target this player (Hexproof? Protection? Restrictions?).";
        }
        return null;
    }

    /**
     * moxgate patch 0087: whether this window would take {@code player} as a target if selected, ignoring
     * whether it is already targeted: a seat that has lost, an Aura it cannot be attached by,
     * {@code sa.canTarget} (refused wholesale when {@code mustTargetFiltered}), then the window's own
     * filter, in that order. {@link #onPlayerSelected} applies this same test.
     */
    public boolean acceptsPlayer(final Player player) {
        return playerRefusal(player) == null;
    }

    @Override
    public boolean selectAbility(final SpellAbility ab) {
        final Card host = ab == null ? null : ab.getHostCard();
        if (isFinished() || ab == null || !ab.isSpell()) { return false; }
        if (host == null || !choices.contains(host)) { return false; }
        return onCardSelected(host, null, null);
    }

    @Override
    public String getActivateAction(final Card card) {
        if (!tgt.isUniqueTargets() && targets.contains(card)) {
            return null;
        }
        if (choices.contains(card)) {
            return "select card as target";
        }
        return null;
    }

    @Override
    protected void onPlayerSelected(final Player player, final ITriggerEvent triggerEvent) {
        if (targets.contains(player)) {
            removeTarget(player);
            return;
        }

        final String refusal = playerRefusal(player);
        if (refusal != null) {
            showMessage(sa.getHostCard() + " - " + refusal);
            return;
        }

        if (divisionValues != null && !divisionValues.isEmpty()) {
            Boolean val = onDividedAsYouChoose(player);
            if (val != null) {
                return;
            }
        }
        addTarget(player);
    }

    public boolean selectPlayerForMacro(final Player player, final ITriggerEvent triggerEvent) {
        final int oldTargetCount = targets.size();
        onPlayerSelected(player, triggerEvent);
        return targets.contains(player) && targets.size() > oldTargetCount;
    }

    public boolean selectCardForMacro(final Card card, final ITriggerEvent triggerEvent) {
        final int oldTargetCount = targets.size();
        onCardSelected(card, null, triggerEvent);
        return targets.contains(card) && targets.size() > oldTargetCount;
    }

    protected Boolean onDividedAsYouChoose(GameObject go) {
        String apiBasedMessage = "Distribute how much to ";
        if (sa.getApi() == ApiType.DealDamage) {
            apiBasedMessage = "Select how much damage to deal to ";
        }
        else if (sa.getApi() == ApiType.PreventDamage) {
            apiBasedMessage = "Select how much damage to prevent to ";
        }
        else if (sa.getApi() == ApiType.PutCounter) {
            apiBasedMessage = "Select how many counters to distribute to ";
        }
        final StringBuilder sb = new StringBuilder();
        sb.append(apiBasedMessage);
        sb.append(go.toString());
        final Integer chosen = getController().getGui().oneOrNone(sb.toString(), Lists.newArrayList(divisionValues));
        if (chosen == null) {
            return true; //still return true since there was a valid choice
        }
        divisionValues.remove(chosen);
        sa.addDividedAllocation(go, chosen);
        return null;
    }

    private void addTarget(final GameEntity ge) {
        sa.getTargets().add(ge);
        targets.add(ge);
        if (ge instanceof Card c) {
            lastTarget = c;
        }
        showSelection();

        if (hasAllTargets()) {
            bOk = true;
            this.done();
        } else {
            // If selected one card that is must target, finish this selection, then populate target list again from caller.
            if (ge instanceof Card && mustTargetFiltered) {
                this.done();
            } else {
                this.showMessage();
            }
        }
    }

    private void removeTarget(final GameEntity ge) {
        if (divisionValues != null) {
            divisionValues.add(sa.getDividedValue(ge));
        }
        targets.remove(ge);
        sa.getTargets().remove(ge);
        if (ge instanceof Card) {
            // try to get last selected card
            lastTarget = Iterables.getLast(IterableUtil.filter(targets, Card.class), null);
        }
        showSelection();

        this.showMessage();
    }

    private void done() {
        this.stop();
    }

    private boolean hasAllTargets() {
        return sa.isMaxTargetChosen() || (numTargets != null && numTargets == targets.size()) || (divisionValues != null && sa.getStillToDivide() <= 0)
            || (divisionValues == null && sa.isDividedAsYouChoose() && targets.size() == sa.getStillToDivide());
    }

}
