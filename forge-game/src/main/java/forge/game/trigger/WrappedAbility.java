package forge.game.trigger;

import java.util.List;
import java.util.Map;

import com.google.common.collect.Maps;
import com.google.common.collect.TreeBasedTable;

import forge.card.mana.ManaCost;
import forge.game.EventFacts;
import forge.game.Game;
import forge.game.GameEntityCounterTable;
import forge.game.GameLogEntryType;
import forge.game.ability.AbilityKey;
import forge.game.ability.ApiType;
import forge.game.ability.SpellAbilityEffect;
import forge.game.card.Card;
import forge.game.card.CardCollection;
import forge.game.card.CardDamageTable;
import forge.game.card.CardState;
import forge.game.card.CardZoneTable;
import forge.game.cost.Cost;
import forge.game.event.GameEventAddLog;
import forge.game.keyword.Keyword;
import forge.game.player.Player;
import forge.game.spellability.Ability;
import forge.game.spellability.AbilitySub;
import forge.game.spellability.AlternativeCost;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityRestriction;
import forge.game.spellability.TargetChoices;
import forge.game.spellability.TargetRestrictions;

// Wrapper ability that checks the requirements again just before
// resolving, for intervening if clauses.
// Yes, it must wrap ALL SpellAbility methods in order to handle
// possible corner cases.
// (The trigger can have a hardcoded OverridingAbility which can make
// use of any of the methods)
public class WrappedAbility extends Ability {

    private final SpellAbility sa;
    private Player decider;

    public WrappedAbility(final Trigger regtrig0, final SpellAbility sa0, final Player decider0) {
        super(sa0.getHostCard(), ManaCost.ZERO);
        setTrigger(regtrig0);
        sa = sa0;
        sa.setTrigger(regtrig0);
        decider = decider0;
    }

    public SpellAbility getWrappedAbility() {
        return sa;
    }

    @Override
    public boolean isWrapper() {
        return true;
    }

    public Player getDecider() {
        return decider;
    }

    @Override
    public String getParam(String key) { return sa.getParam(key); }

    @Override
    public boolean hasParam(String key) { return sa.hasParam(key); }

    @Override
    public String getParamOrDefault(String key, String defaultValue) { return sa.getParamOrDefault(key, defaultValue); }

    @Override
    public ApiType getApi() {
        return sa.getApi();
    }

    @Override
    public void setPaidHash(final TreeBasedTable<String, Boolean, CardCollection> hash) {
        sa.setPaidHash(hash);
    }

    @Override
    public TreeBasedTable<String, Boolean, CardCollection> getPaidHash() {
        return sa.getPaidHash();
    }

    @Override
    public CardCollection getPaidList(final String str, boolean intrinsic) {
        return sa.getPaidList(str, intrinsic);
    }

    @Override
    public void addCostToHashList(final Card c, final String str, final boolean intrinsic) {
        sa.addCostToHashList(c, str, intrinsic);
    }

    @Override
    public void resetPaidHash() {
        sa.resetPaidHash();
    }

    @Override
    public Map<AbilityKey, Object> getTriggeringObjects() {
        return sa.getTriggeringObjects();
    }

    @Override
    public void setTriggeringObjects(final Map<AbilityKey, Object> triggeredObjects) {
        sa.setTriggeringObjects(triggeredObjects);
    }

    @Override
    public void setTriggeringObject(final AbilityKey type, final Object o) {
        sa.setTriggeringObject(type, o);
    }

    @Override
    public Object getTriggeringObject(final AbilityKey type) {
        return sa.getTriggeringObject(type);
    }

    @Override
    public boolean hasTriggeringObject(final AbilityKey type) {
        return sa.hasTriggeringObject(type);
    }

    @Override
    public void resetTriggeringObjects() {
        sa.resetTriggeringObjects();
    }

    @Override
    public boolean canPlay() {
        return sa.canPlay();
    }

    @Override
    public SpellAbility copy() {
        return sa.copy();
    }

    @Override
    public SpellAbilityRestriction getRestrictions() {
        return sa.getRestrictions();
    }

    @Override
    public SpellAbility getSATargetingCard() {
        return sa.getSATargetingCard();
    }

    // key for autoyield - if there is a trigger use its description as the wrapper now has triggering information in its description
    @Override
    public String yieldKey() {
        if (getTrigger() != null) {
            if (getHostCard() != null) {
                return getHostCard().toString() + ": " + getTrigger().toString();
            }
            return getTrigger().toString();
        }
        return super.yieldKey();
    }

    // include triggering information so that different effects look different
    // this information is in the stack description so just use that
    // a real solution would include only the triggering information that actually is used, but that's a major change
    @Override
    public String toUnsuppressedString() {
        String desc = this.getStackDescription(false); /* use augmented stack description as string for wrapped things */
        String card = getHostCard().toString();
        if (!desc.contains(card) && desc.contains(" this ")) { /* a hack for Evolve and similar that don't have CARDNAME */
                return card + ": " + desc;
        }
        return desc;
    }

    @Override
    public String getStackDescription() {
        return getStackDescription(true);
    }

    public String getStackDescription(boolean withTargets) {
        final Trigger regtrig = getTrigger();
        if (regtrig == null) return "";
        final StringBuilder sb =
                new StringBuilder(regtrig.replaceAbilityText(regtrig.toString(true), this, true));
        if (!regtrig.getTriggerRemembered().isEmpty()) {
            sb.append(" (").append(regtrig.getTriggerRemembered()).append(")");
        }

        // prevent text growing too long when SA target other in a chain and also potential StackOverflow
        if (withTargets) {
            List<TargetChoices> allTargets = sa.getAllTargetChoices();
            if (!allTargets.isEmpty() && !ApiType.Charm.equals(sa.getApi())) {
                sb.append(" (Targeting: ");
                sb.append(allTargets);
                sb.append(")");
            }
        }

        String important = regtrig.getImportantStackObjects(this);
        if (!important.isEmpty()) {
            sb.append(" [");
            sb.append(important);
            sb.append("]");
        }

        return sb.toString();
    }

    @Override
    public void setStackDescription(final String s) {
        sa.setStackDescription(s);
    }

    @Override
    public TargetRestrictions getTargetRestrictions() {
        return sa.getTargetRestrictions();
    }
    @Override
    public void setTargetRestrictions(final TargetRestrictions tgt) {
        sa.setTargetRestrictions(tgt);
    }

    @Override
    public Card getTargetCard() {
        return sa.getTargetCard();
    }

    @Override
    public TargetChoices getTargets() {
        return sa.getTargets();
    }
    @Override
    public void setTargets(TargetChoices targets) {
        sa.setTargets(targets);
    }

    @Override
    public boolean isAbility() {
        return sa.isAbility();
    }

    @Override
    public boolean isBuyback() {
        return sa.isBuyback();
    }

    @Override
    public boolean isCycling() {
        return sa.isCycling();
    }

    @Override
    public boolean isChapter() {
        return sa.isChapter();
    }

    @Override
    public Integer getChapter() {
        return sa.getChapter();
    }

    @Override
    public boolean isFlashback() {
        return sa.isFlashback();
    }

    @Override
    public boolean isSpell() {
        return sa.isSpell();
    }

    @Override
    public boolean hasSVar(String name) {
        return sa.hasSVar(name);
    }

    @Override
    public String getSVar(String name) {
        return sa.getSVar(name);
    }

    @Override
    public Integer getSVarInt(String name) {
        return sa.getSVarInt(name);
    }

    @Override
    public void setSVar(final String name, final String value) {
        sa.setSVar(name, value);
    }

    @Override
    public Map<String, String> getSVars() {
        return sa.getSVars();
    }

    @Override
    public void resetOnceResolved() {
        // Fixing an issue with Targeting + Paying Mana
        // sa.resetOnceResolved();
    }

    @Override
    public Player getActivatingPlayer() {
        return sa.getActivatingPlayer();
    }
    @Override
    public void setActivatingPlayer(final Player player) {
        sa.setActivatingPlayer(player);
    }

    @Override
    public String getDescription() {
        return sa.getDescription();
    }
    @Override
    public void setDescription(final String s) {
        sa.setDescription(s);
    }

    @Override
    public void setPayCosts(final Cost abCost) {
        sa.setPayCosts(abCost);
    }

    @Override
    public void setRestrictions(final SpellAbilityRestriction restrict) {
        sa.setRestrictions(restrict);
    }

    @Override
    public void setHostCard(final Card c) {
        sa.setHostCard(c);
    }

    @Override
    public AbilitySub getSubAbility() {
        return sa.getSubAbility();
    }
    @Override
    public void setSubAbility(final AbilitySub subAbility) {
        sa.setSubAbility(subAbility);
    }

    @Override
    public void setTargetCard(final Card card) {
        sa.setTargetCard(card);
    }

    @Override
    public int getSourceTrigger() {
        return sa.getSourceTrigger();
    }

    @Override
    public void setOptionalTrigger(final boolean b) {
        sa.setOptionalTrigger(b);
    }

    @Override
    public boolean isOptionalTrigger() {
        return sa.isOptionalTrigger();
    }

    @Override
    public boolean usesTargeting() {
        return sa.usesTargeting();
    }

    @Override
    public boolean hasAdditionalAbility(String ability) {
        return sa.hasAdditionalAbility(ability);
    }

    @Override
    public SpellAbility getAdditionalAbility(String ability) {
        return sa.getAdditionalAbility(ability);
    }

    public Map<String, List<AbilitySub>> getAdditionalAbilityLists() {
        return sa.getAdditionalAbilityLists();
    }
    public List<AbilitySub> getAdditionalAbilityList(final String name) {
        return sa.getAdditionalAbilityList(name);
    }
    public void setAdditionalAbilityList(final String name, final List<AbilitySub> list) {
        sa.setAdditionalAbilityList(name, list);
    }

    @Override
    public void resetTargets() {
        sa.resetTargets();
    }

    // //////////////////////////////////////
    // THIS ONE IS ALL THAT MATTERS
    // //////////////////////////////////////
    @Override
    public void resolve() {
        final Game game = getActivatingPlayer().getGame();
        final Trigger regtrig = getTrigger();

        if (!TriggerType.Always.equals(regtrig.getMode()) && !regtrig.hasParam("NoResolvingCheck")) {
            // recheck "intervening if" conditions and requirements on the triggered objects (e.g. evolve)
            if (!regtrig.checkWith(this, () -> regtrig.requirementsCheck(game)
                    && regtrig.meetsRequirementsOnTriggeredObjects(game, getTriggeringObjects()))) {
                didNothing("condition"); // moxgate 0081: say why the trigger did nothing
                return;
            }
        }

        if (!regtrig.checkResolvedLimit(getActivatingPlayer())) {
            didNothing("condition");
            return;
        }

        if (regtrig.hasParam("ResolvingCheck")) {
            // rare cases: Hidden Predators (state trigger, but have "Intervening If" to check IsPresent2) etc.
            Map<String, String> recheck = Maps.newHashMap();
            String key = regtrig.getParam("ResolvingCheck");
            recheck.put(key, regtrig.getParam(key));
            if (!meetsCommonRequirements(recheck)) {
                didNothing("condition");
                return;
            }
        }

        if (decider != null) {
            if (!decider.isInGame()) {
                decider = SpellAbilityEffect.getNewChooser(sa, decider);
            }
            if (!decider.getController().confirmTrigger(this)) {
                // moxgate: a human seat's "no" is worded by the host at its own confirm (it knows Pass All and standing
                // answers); an AI's "no" had no row at all, so the trigger just stopped.
                if (decider.getController().isAI()) {
                    // An AI that cannot pay the cost did not choose anything: the cost row says why nothing happened.
                    final Cost payCosts = sa.getPayCosts();
                    if (payCosts != null && !payCosts.isFree() && !payCosts.canPay(sa, decider, true)) {
                        didNothing("cost");
                    } else {
                        declinedRow(decider);
                    }
                }
                return;
            }
        }

        // moxgate: false = the optional cost was not paid (declined, cancelled, or unpayable, e.g. no creature card to exile)
        if (!getActivatingPlayer().getController().playSpellAbilityNoStack(sa, false)) {
            didNothing("cost");
        }
    }

    /**
     * moxgate (owner 2026-11-10): a visible trigger that does nothing says so. Every way a triggered ability is cut short at
     * resolution is an exit of resolve() above, so this is the one place the row is written. {@code variant} is
     * {@code condition} (an intervening-if or resolution limit that no longer holds) or {@code cost} (its cost was not paid).
     */
    private void didNothing(final String variant) {
        didNothingRow(getActivatingPlayer(), getHostCard(), variant);
    }

    /** The one writer of a "didNothing" row (also AbilityUtils.handleUnlessCost, a "you may pay ... if you do" nobody paid). */
    public static void didNothingRow(final Player who, final Card host, final String variant) {
        if (who == null || host == null) {
            return;
        }
        // variant "error" (owner-gated wording, 2026-11-11): MagicStack skipped this object because resolving it threw (ThrowRecovery)
        final boolean error = "error".equals(variant);
        final String why = "cost".equals(variant) ? "the cost wasn't paid" : "its condition wasn't met";
        who.getGame().fireEvent(new GameEventAddLog(GameLogEntryType.INFORMATION,
                error ? host.getName() + " ran into an error and was skipped" : host.getName() + ": " + why + ", so nothing happened",
                EventFacts.of("didNothing").object(host.getView()).variant(variant).player(who.getView())));
    }

    /** An AI answered "no" to an optional trigger (the same sentence and facts as the host's row for a human seat). */
    private void declinedRow(final Player decliner) {
        final Card host = getHostCard();
        if (host == null) {
            return;
        }
        decliner.getGame().fireEvent(new GameEventAddLog(GameLogEntryType.INFORMATION,
                decliner.getName() + " declined " + host.getName() + "'s optional ability",
                EventFacts.of("declined").object(host.getView()).player(decliner.getView())));
    }

    @Override
    public CardDamageTable getDamageMap() {
        return sa.getDamageMap();
    }
    @Override
    public CardDamageTable getPreventMap() {
        return sa.getPreventMap();
    }
    @Override
    public GameEntityCounterTable getCounterTable() {
        return sa.getCounterTable();
    }
    @Override
    public CardZoneTable getChangeZoneTable() {
        return sa.getChangeZoneTable();
    }
    @Override
    public void setDamageMap(final CardDamageTable map) {
        sa.setDamageMap(map);
    }
    @Override
    public void setPreventMap(final CardDamageTable map) {
        sa.setPreventMap(map);
    }
    @Override
    public void setCounterTable(final GameEntityCounterTable table) {
        sa.setCounterTable(table);
    }
    @Override
    public void setChangeZoneTable(final CardZoneTable table) {
        sa.setChangeZoneTable(table);
    }

    public boolean isAlternativeCost(AlternativeCost ac) {
        return sa.isAlternativeCost(ac);
    }

    public AlternativeCost getAlternativeCost() {
        return sa.getAlternativeCost();
    }

    public void setAlternativeCost(AlternativeCost ac) {
        sa.setAlternativeCost(ac);
    }

    public Integer getXManaCostPaid() {
        return sa.getXManaCostPaid();
    }
    public void setXManaCostPaid(final Integer n) {
        sa.setXManaCostPaid(n);
    }

    public CardState getCardState() {
        return sa.getCardState();
    }
    public void setCardState(CardState state) {
        sa.setCardState(state);
    }

    public List<AbilitySub> getChosenList() {
        return sa.getChosenList();
    }
    public void setChosenList(List<AbilitySub> choices) {
        sa.setChosenList(choices);
    }

    public boolean isIntrinsic() {
        return sa.isIntrinsic();
    }

    public boolean isKeyword(Keyword kw) {
        return sa.isKeyword(kw);
    }

    @Override
    public String getName() {
        return sa.getName();
    }
}