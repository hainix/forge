package forge.gamemodes.match.input;

import com.google.common.collect.Lists;
import forge.ai.ComputerUtilMana;
import forge.ai.PlayerControllerAi;
import forge.card.ColorSet;
import forge.card.MagicColor;
import forge.card.mana.ManaAtom;
import forge.game.Game;
import forge.game.GameActionUtil;
import forge.game.card.Card;
import forge.game.card.CardView;
import forge.game.card.CardCollection;
import forge.game.mana.ManaCostBeingPaid;
import forge.game.player.PlaySpellAbility;
import forge.game.player.Player;
import forge.game.player.PlayerController.FullControlFlag;
import forge.game.player.PlayerView;
import forge.game.player.actions.PayManaFromPoolAction;
import forge.game.spellability.AbilityManaPart;
import forge.game.spellability.SpellAbility;
import forge.game.spellability.SpellAbilityView;
import forge.player.PlayerControllerHuman;
import forge.util.Evaluator;
import forge.util.ITriggerEvent;
import forge.util.Localizer;
import forge.util.TextUtil;

import java.util.*;

public abstract class InputPayMana extends InputSyncronizedBase {
    private static final long serialVersionUID = 718128600948280315L;

    protected volatile int phyLifeToLose = 0;

    protected final Player player;
    protected final Game game;
    protected ManaCostBeingPaid manaCost;
    protected final SpellAbility saPaidFor;
    protected boolean effect;
    protected boolean mandatory = false;
    private final boolean wasFloatingMana;
    private final Queue<Card> delaySelectCards = new LinkedList<>();

    private volatile boolean bPaid = false;
    private final java.util.concurrent.atomic.AtomicBoolean completed = new java.util.concurrent.atomic.AtomicBoolean(false);
    /** null = not yet evaluated, or not payable; otherwise cards Auto would tap */
    private volatile CardCollection autoPayManaSources = null;
    private volatile boolean autoPayManaSourcesKnown = false;

    // Double-Auto guard only (upstream's original "prevent AI taking over from
    // double-clicking Auto"), made an atomic with real visibility: it is checked on the
    // click thread and cleared on the drainer thread (updateMessage). Ordinary payments no
    // longer use it — they serialize through the per-window FIFO below instead of dropping.
    private final java.util.concurrent.atomic.AtomicBoolean locked =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    /** moxgate 0015 + upstream 7b413a3e08: how many mana-ability payments are running in this window right now (see isBusy). */
    private final java.util.concurrent.atomic.AtomicInteger applying = new java.util.concurrent.atomic.AtomicInteger();

    // Per-window FIFO for every mutation of this pay window (mana-ability payments, pool
    // clicks, Auto, the host's take-back). ThreadUtil.invokeInGameThread is a CACHED pool:
    // two mutations submitted back-to-back can run on two threads in either order, which is
    // both the ManaPool corruption above and the reason a take-back could observe a window
    // that a later-dispatched tap had already finished paying. Tasks run in submission order
    // on one drainer at a time; a NESTED pay window (a costed mana ability opening its own
    // window inside a task) drains its own queue on its own thread, so nesting cannot
    // deadlock. Submission order on one dispatch thread = application order, always.
    private final java.util.ArrayDeque<Runnable> serialQueue = new java.util.ArrayDeque<>();
    private boolean draining = false; // guarded by serialQueue's monitor

    /**
     * moxgate patch 0015 part 4 (br-20261019-gui-thread-race-static-effects-cme, production recurrence): the
     * host's view of the threads that run this window's queued payments. {@code drainSerialQueue} runs
     * engine-mutating work (taps, payCost, ManaPool.payManaFromAbility, onStateChanged -> showSelection (getActionable)
     * -> checkStaticAbilities) on a cached-pool "Game-N" thread while the game worker sits parked on the pay
     * latch. A host that lets other threads read the live game "while the worker is parked on a person" needs to
     * know that this thread is mutating, so every drained task (and an inline tryRunNow) is bracketed by
     * enter/exit. Null on desktop Forge: every call site is a no-op there. enter() may BLOCK briefly (the host
     * fences against a reader already in flight) and may throw the cooperative kill; it cleans up after itself
     * when it throws, exit() is only called after a normal enter(). A host ignores calls from its own worker and
     * GUI threads.
     */
    public interface DrainHandoff {
        /** On the draining thread, before it touches the engine. */
        void enter(forge.game.Game game);
        /** On the same thread, in a finally, after the task ended (normally or not). */
        void exit(forge.game.Game game);
    }

    public static volatile DrainHandoff drain;

    /** Runs one queued/inline task bracketed by the host's DrainHandoff (a plain run() on desktop). */
    private void runBracketed(final Runnable task) {
        final DrainHandoff d = drain;
        if (d == null) {
            task.run();
            return;
        }
        d.enter(game);
        try {
            task.run();
        } finally {
            d.exit(game);
        }
    }

    /** Run {@code task} after every previously-submitted mutation of this window, never
     *  concurrently with another one. Public so the host's take-back path can join the
     *  same order (it must see exactly the payments dispatched before it, no more). */
    public void runSerially(final Runnable task) {
        synchronized (serialQueue) {
            serialQueue.add(task);
            if (!ready || draining) {
                // Not interactable yet (parked until updateMessage() completes setup and
                // kicks the queue — early clicks are QUEUED, never dropped: a wire client
                // is edge-triggered, and a silently dropped click is a lost edge), or a
                // drain is already active and will pick this task up.
                return;
            }
            draining = true;
        }
        game.getAction().invoke(this::drainSerialQueue);
    }

    /** Run {@code task} synchronously on the CALLING thread iff the window is interactable
     *  and completely idle (nothing queued, nothing draining) — else return false and let
     *  the caller queue it with {@link #runSerially}. Gives an idle-window mutation (the
     *  common take-back case) synchronous semantics without ever running behind a queued
     *  payment that could block. */
    public boolean tryRunNow(final Runnable task) {
        synchronized (serialQueue) {
            if (!ready || draining || !serialQueue.isEmpty()) {
                return false;
            }
            draining = true;
        }
        try {
            runBracketed(task);
        } finally {
            drainSerialQueue(); // releases draining; also drains anything queued meanwhile
        }
        return true;
    }

    /** Probe/test hook: mark the window interactable without running the real
     *  updateMessage() (a hand-built probe input never shows). Same one-way flip. */
    protected final void markInteractableForProbe() {
        ready = true;
        kickSerialQueue();
    }

    private void kickSerialQueue() {
        synchronized (serialQueue) {
            if (draining || serialQueue.isEmpty()) {
                return;
            }
            draining = true;
        }
        game.getAction().invoke(this::drainSerialQueue);
    }

    private void drainSerialQueue() {
        while (true) {
            final Runnable task;
            synchronized (serialQueue) {
                task = serialQueue.poll();
                if (task == null) {
                    draining = false;
                    return;
                }
            }
            try {
                runBracketed(task);
            } catch (final RuntimeException | Error e) {
                synchronized (serialQueue) {
                    draining = false;
                }
                throw e;
            }
        }
    }

    // A remote/wire client can deliver a card click for this window BEFORE the game thread
    // has finished setting it up (the actionable-sources push happens mid-setup, and a fast
    // client answers that frame instantly — no human can click a window that hasn't rendered).
    // A tap processed mid-setup reads a half-initialized remaining cost: observed as a Forest
    // whose express color choice resolved EMPTY, producing un-typed mana that then floated
    // instead of paying, stalling the window with sources exhausted. Until the first
    // updateMessage() completes, the FIFO below stays PARKED — early clicks queue and apply,
    // in order, the moment setup finishes. Flips once, never back.
    private volatile boolean ready = false;

    protected InputPayMana(final PlayerControllerHuman controller, final SpellAbility saPaidFor0, final Player player0, final boolean effect) {
        super(controller);
        player = player0;
        game = player.getGame();
        saPaidFor = saPaidFor0;
        this.effect = effect;

        //if player is floating mana, show mana pool to make it easier to use that mana
        wasFloatingMana = !player.getManaPool().isEmpty();
        if (wasFloatingMana) {
            getController().getGui().showManaPool(PlayerView.get(player));
        }
    }

    @Override
    protected void onStop() {
        if (!isFinished()) {
            // Clear current Mana cost being paid for SA
            saPaidFor.setManaCostBeingPaid(null);
            player.popPaidForSA();

            if (wasFloatingMana) { //hide mana pool if it was shown due to floating mana
                getController().getGui().hideManaPool(PlayerView.get(player));
            }
        }
    }

    @Override
    protected boolean onCardSelected(final Card card, final List<Card> otherCardsToSelect, final ITriggerEvent triggerEvent) {
        if (getController().getGui().isLibgdxPort()) {
            // Mobile Forge allows to tap cards underneath the current card even if the current one is tapped
            if (otherCardsToSelect != null) {
                for (Card c : otherCardsToSelect) {
                    for (SpellAbility sa : getAllManaAbilities(c)) {
                        if (sa.canPlay()) {
                            delaySelectCards.add(c);
                            break;
                        }
                    }
                }
            }
            if (!getAllManaAbilities(card).isEmpty() && activateManaAbility(card)) {
                return true;
            }
            return activateDelayedCard();
        }

        List<SpellAbility> manaAbilities = getAllManaAbilities(card);
        // Desktop Forge floating menu functionality
        if (manaAbilities.size() == 1) {
            return activateManaAbility(card, manaAbilities.get(0));
        }
        SpellAbility spellAbility = getController().getAbilityToPlay(card, manaAbilities, triggerEvent);
        if (spellAbility != null) {
            return activateManaAbility(card, spellAbility);
        }
        return true;
    }

    protected List<SpellAbility> getAllManaAbilities(Card card) {
        return getAllManaAbilities(card, player);
    }

    /**
     * The playable mana abilities of {@code card} for {@code activator}. Only mana abilities (and
     * their alternative costs) are considered, never spells, so this does not reach the stack
     * look-ahead in {@link GameActionUtil#getAlternativeCosts} that rewrites layer state through
     * {@code checkStaticAbilities}. That makes it the right predicate for UI-thread callers
     * such as the payment highlights, which must not mutate the game while the game thread runs.
     */
    public static List<SpellAbility> getAllManaAbilities(Card card, Player activator) {
        List<SpellAbility> result = Lists.newArrayList();
        for (SpellAbility sa : card.getManaAbilities()) {
            result.add(sa);
            result.addAll(GameActionUtil.getAlternativeCosts(sa, activator, false));
        }
        final Collection<SpellAbility> toRemove = Lists.newArrayListWithCapacity(result.size());
        for (final SpellAbility sa : result) {
            sa.setActivatingPlayer(activator);
            if (sa.canPlay(true)) {
                continue;
            }
            toRemove.add(sa);
        }
        result.removeAll(toRemove);
        return result;
    }

    @Override
    public String getActivateAction(Card card) {
        for (SpellAbility sa : getAllManaAbilities(card)) {
            if (sa.canPlay()) {
                return Localizer.getInstance().getMessage("lblPayManaWithCard");
            }
        }
        return null;
    }

    private boolean activateDelayedCard() {
        if (delaySelectCards.isEmpty()) {
            return false;
        }
        if (manaCost.isPaid()) {
            delaySelectCards.clear(); //clear delayed cards if mana cost already paid
            return false;
        }
        if (activateManaAbility(delaySelectCards.poll())) {
            return true;
        }
        return activateDelayedCard();
    }

    @Override
    public boolean selectAbility(final SpellAbility ab) {
        if (ab != null && ab.isManaAbility()) {
            return activateManaAbility(ab.getHostCard(), ab);
        }
        return false;
    }

    @Deprecated
    public List<SpellAbility> getUsefulManaAbilities(Card card) {
        List<SpellAbility> abilities = new ArrayList<>();

        if (card.getController() != player) {
            return abilities;
        }

        byte colorCanUse = 0;
        for (final byte color : ManaAtom.MANATYPES) {
            if (manaCost.isAnyPartPayableWith(color, player.getManaPool())) {
                colorCanUse |= color;
            }
        }
        if (manaCost.isAnyPartPayableWith((byte) ManaAtom.GENERIC, player.getManaPool())) {
            colorCanUse |= ManaAtom.GENERIC;
        }
        if (colorCanUse == 0) { // no mana cost or something
            return abilities;
        }

        //        final String typeRes = manaCost.getSourceRestriction();
        //        if (StringUtils.isNotBlank(typeRes) && !card.getType().hasStringType(typeRes)) {
        //            return abilities;
        //        }

        for (SpellAbility ma : getAllManaAbilities(card)) {
            ma.setActivatingPlayer(player);
            if (ma.isManaAbilityFor(saPaidFor, colorCanUse))
                abilities.add(ma);
        }
        return abilities;
    }

    /**
     * moxgate (br-20261030-to3kzq, br-20261031-0ej00r): may the mana a hand click is applying (already out of the pool)
     * pay a Phyrexian pip rather than the generic / coloured part beside it? Only if the rest of the pool and the
     * untapped sources can still pay everything that is NOT a Phyrexian pip, the pips left over being the life the
     * player clicks (CR 601.2h, 107.4f). The question is the engine's own planner on the cost with its Phyrexian pips
     * taken off; a probe that fails to answer keeps the stock rank.
     */
    private boolean mayPayPhyrexianPip(final forge.game.mana.Mana mana) {
        try {
            final ManaCostBeingPaid rest = new ManaCostBeingPaid(manaCost);
            while (rest.payPhyrexian()) {
                // each pip stands for 2 life the player may still pay
            }
            return forge.ai.ManaPlanner.plan(rest, saPaidFor, player, true, false) != null;
        } catch (final RuntimeException e) {
            return true;
        }
    }

    public void useManaFromPool(byte colorCode) {
        // Joins the same per-window FIFO as mana-ability payments, so a pool click and a
        // land click apply in exactly the order they were made (queued, never dropped —
        // the FIFO parks until the window is interactable).
        runSerially(() -> {
            if (isFinished()) {
                return;
            }
            // find the matching mana in pool.
            final boolean paidFromPool;
            synchronized (player.getManaPool()) {
                manaCost.setMoxPhyrexianGuard(this::mayPayPhyrexianPip);
                try {
                    paidFromPool = player.getManaPool().tryPayCostWithColor(colorCode, saPaidFor, manaCost, saPaidFor.getPayingMana());
                } finally {
                    manaCost.setMoxPhyrexianGuard(null);
                }
            }
            if (paidFromPool) {
                // Record paying mana from pool here
                getController().macros().addRememberedAction(new PayManaFromPoolAction(colorCode));
                showMessage();
            }
        });
    }

    protected boolean activateManaAbility(final Card card) {
        return activateManaAbility(card, null);
    }
    protected boolean activateManaAbility(final Card card, SpellAbility chosenAbility) {
        return activateManaAbility(card, chosenAbility, false);
    }
    /**
     * Host replay door for a take-back (unpay): re-applies a KEPT payment inline on the
     * caller's thread instead of queueing it. A take-back refunds the whole payment and
     * replays every kept entry back-to-back; the queued path can only carry one payment at
     * a time, so a sequential batch needs each application to complete before the next
     * call. Clean (cost-free) mana abilities only — an inline costed ability would try to
     * open a nested pay window on the dispatch thread.
     */
    public boolean replayManaAbility(final SpellAbility ab) {
        if (ab == null || !ab.isManaAbility()) {
            return false;
        }
        return activateManaAbility(ab.getHostCard(), ab, true);
    }
    private boolean activateManaAbility(final Card card, SpellAbility chosenAbility, final boolean inline) {
        if (inline) {
            return computeAndApplyManaAbility(card, chosenAbility, true);
        }
        // The WHOLE activation — including the express-color computation below, which reads
        // the live remaining cost — runs inside the per-window FIFO. Computed at dispatch
        // time it can read a mid-setup cost (observed: an express choice resolving EMPTY, so
        // a Forest produced un-typed mana that floated instead of paying).
        runSerially(() -> {
            if (!isFinished()) {
                computeAndApplyManaAbility(card, chosenAbility, false);
            }
        });
        return true;
    }

    /**
     * @param replay true ONLY for a take-back putting a kept payment back ({@link #replayManaAbility}). A live click is
     *               never a replay even when it arrives with a chosen ability ({@code onCardSelected} hands the
     *               card's single ability, or the "which ability" pick, straight in): moxgate 0015 part 4
     *               (br-20261022-jhe477) -- {@code chosenAbility != null} used to stand for "replay", so a Shattered
     *               Sanctum that last made {W} re-made {W} in a later window that owed only {B}.
     */
    private boolean computeAndApplyManaAbility(final Card card, SpellAbility chosenAbility, final boolean replay) {
        // make sure computer's lands aren't selected

        byte colorCanUse = 0;
        byte colorNeeded = 0;

        for (final byte color : ManaAtom.MANATYPES) {
            if (manaCost.isAnyPartPayableWith(color, player.getManaPool())) { colorCanUse |= color; }
            if (manaCost.needsColor(color, player.getManaPool()))           { colorNeeded |= color; }
        }
        if (manaCost.isAnyPartPayableWith((byte) ManaAtom.GENERIC, player.getManaPool())) {
            colorCanUse |= ManaAtom.GENERIC;
        }

        if (colorCanUse == 0) { // no mana cost or something
            return false;
        }

        final SpellAbility chosen;

        if (chosenAbility == null) {
            HashMap<SpellAbilityView, SpellAbility> abilitiesMap = new HashMap<>();
            // you can't remove unneeded abilities inside a for (am:abilities) loop :(

            boolean guessAbilityWithRequiredColors = true;
            int amountOfMana = -1;
            for (SpellAbility ma : getAllManaAbilities(card)) {
                ma.setActivatingPlayer(player);

                if (!ma.isManaAbilityFor(saPaidFor, colorCanUse)) { continue; }

                // If Mana Abilities produce differing amounts of mana, let the player choose
                int maAmount = ma.totalAmountOfManaGenerated(saPaidFor, true);
                if (amountOfMana == -1) {
                    amountOfMana = maAmount;
                } else if (amountOfMana != maAmount) {
                    guessAbilityWithRequiredColors = false;
                }

                abilitiesMap.put(ma.getView(), ma);

                // skip express mana if the ability is not undoable or reusable
                if (!ma.isUndoable() || !ma.getPayCosts().isRenewableResource() || ma.getSubAbility() != null
                        || ma.isManaCannotCounter(saPaidFor)) {
                    guessAbilityWithRequiredColors = false;
                }
            }

            if (abilitiesMap.isEmpty()) {
                return false;
            }

            // Store some information about color costs to help with any mana choices
            if (colorNeeded == 0) { // only colorless left
                if (saPaidFor.getHostCard() != null && saPaidFor.getHostCard().hasSVar("ManaNeededToAvoidNegativeEffect")) {
                    String[] negEffects = saPaidFor.getHostCard().getSVar("ManaNeededToAvoidNegativeEffect").split(",");
                    for (String negColor : negEffects) {
                        byte col = ManaAtom.fromName(negColor);
                        colorCanUse |= col;
                    }
                }
            }

            // If the card has any ability that tracks mana spent, skip express Mana choice
            if (saPaidFor.tracksManaSpent()) {
                colorCanUse = ColorSet.WUBRG.getColor();
                guessAbilityWithRequiredColors = false;
            }

            boolean choice = true;
            if (guessAbilityWithRequiredColors) {
                // express Mana Choice
                if (colorNeeded == 0) {
                    choice = false;
                    //avoid unnecessary prompt by pretending we need White
                    //for the sake of "Add one mana of any color" effects
                    colorNeeded = MagicColor.WHITE;
                } else {
                    final HashMap<SpellAbilityView, SpellAbility> colorMatches = new HashMap<>();
                    for (SpellAbility sa : abilitiesMap.values()) {
                        if (sa.isManaAbilityFor(saPaidFor, colorNeeded)) {
                            colorMatches.put(sa.getView(), sa);
                        }
                    }

                    if (colorMatches.isEmpty()) {
                        // can only match colorless just grab the first and move on.
                        // This is wrong. Sometimes all abilities aren't created equal
                        choice = false;
                    }
                    else if (colorMatches.size() < abilitiesMap.size()) {
                        // leave behind only color matches
                        abilitiesMap = colorMatches;
                    }
                }
            }

            ArrayList<SpellAbilityView> choices = new ArrayList<>(abilitiesMap.keySet());
            chosen = abilitiesMap.size() > 1 && choice ? abilitiesMap.get(getController().getGui().one(Localizer.getInstance().getMessage("lblChooseManaAbility"),  choices)) : abilitiesMap.get(choices.get(0));
        } else {
            chosen = chosenAbility;
        }

        ColorSet colors = ColorSet.fromMask(0 == colorNeeded ? colorCanUse : colorNeeded);

        // Filter the colors for the express choice so that only actually producible colors can be chosen
        int producedColorMask = 0;
        for (final byte color : ManaAtom.MANATYPES) {
            if (chosen.canProduce(MagicColor.toShortString(color)) && colors.hasAnyColor(color)) {
                producedColorMask |= color;
            }
        }

        applyExpressChoice(chosen, ColorSet.fromMask(producedColorMask), replay);

        // System.out.println("Chosen sa=" + chosen + " of " + chosen.getHostCard() + " to pay mana");

        // moxgate (0015 part 2): the REPLAY path (replay == true: a take-back putting a
        // kept payment back, InputPayMana.replayManaAbility) must report the REAL result. It used
        // to return an unconditional true while applyManaAbilityPayment discarded
        // PlaySpellAbility.playSpellAbility's boolean, so a kept payment that failed to re-apply
        // after a refund was counted as replayed — the caller's lost-payment disclosure
        // (WebPlayerController.replayKeptPaymentsAndDisclose) could never fire, and the seat was
        // left short a payment it never asked to take back with no toast and no metric
        // (br-20260820-cavern-of-souls-cast-stalled). The INTERACTIVE path (replay == false,
        // a live click) keeps returning true: its failure handling is the input's own state
        // machine, and changing its return would change click behaviour.
        final boolean applied = applyManaAbilityPayment(chosen);
        return !replay || applied;
    }

    private static final byte[] EXPRESS_ORDER = { MagicColor.BLACK, MagicColor.BLUE, MagicColor.WHITE, MagicColor.RED, MagicColor.GREEN };

    /**
     * moxgate 0015 part 3 (br-20261020-filter-land-no-output-choice): pins what the payment owes. A mana ability that
     * makes several mana with a choice of colours (a filter land: {W}{W}, {W}{B} or {B}{B}; "two mana in any
     * combination of colors") gets ONE express token per OWED pip; units past the owed pips are surplus (they float,
     * CR 106.4) and stay unpinned, so ManaEffect asks the controller (CR 605.3b, 106.1a). Every other mana ability
     * keeps the colour SET of old.
     */
    private void applyExpressChoice(final SpellAbility chosen, final ColorSet legacy, final boolean replay) {
        for (SpellAbility s = chosen; s != null; s = s.getSubAbility()) {
            final AbilityManaPart mp = s.getManaPart();
            if (mp == null) {
                continue;
            }
            // r6 R2: a take-back REPLAYS a kept payment on the lane thread. It puts the same colours back (the player
            // already chose them, surplus units included) and never prompts: the controller is not asked twice.
            String perUnit = mp.isComboMana() && replay ? replayExpress(mp) : null;
            if (perUnit == null && mp.isComboMana()) {
                perUnit = comboExpress(s, mp, legacy);
            }
            if (perUnit != null) {
                mp.setExpressChoice(perUnit);
            } else {
                mp.setExpressChoice(legacy);
            }
        }
    }

    private static String letters(final int mask) {
        final StringBuilder sb = new StringBuilder();
        for (final byte c : EXPRESS_ORDER) {
            if ((mask & c) != 0) {
                sb.append(MagicColor.toShortString(c));
            }
        }
        return sb.toString();
    }

    private static String firstLetter(final int mask) {
        final String all = letters(mask);
        return all.isEmpty() ? all : all.substring(0, 1);
    }

    /** The colours the ability made the last time it was activated, one token per unit, or null when it made none
     *  (or any colourless mana). */
    private static String replayExpress(final AbilityManaPart mp) {
        final java.util.Collection<forge.game.mana.Mana> last = mp.getLastManaProduced();
        if (last == null || last.isEmpty()) {
            return null;
        }
        final List<String> tokens = new ArrayList<>();
        for (final forge.game.mana.Mana m : last) {
            if ((m.getColor() & ManaAtom.ALL_MANA_COLORS) == 0) {
                return null;
            }
            tokens.add(MagicColor.toShortString(m.getColor()));
        }
        return String.join(" ", tokens);
    }

    /** One token per unit the payment owes, or null to keep the legacy colour set. */
    private String comboExpress(final SpellAbility s, final AbilityManaPart mp, final ColorSet legacy) {
        if (s.hasParam("Each") || mp.getOrigProduced().contains("Different")) {
            return null;
        }
        final String combo = mp.getComboColors(s);
        if (combo == null || combo.isBlank()) {
            return null;
        }
        final int full = ColorSet.fromNames(combo.split(" ")).getColor() & ManaAtom.ALL_MANA_COLORS;
        final int units = s.hasParam("Amount")
                ? forge.game.ability.AbilityUtils.calculateAmount(s.getHostCard(), s.getParam("Amount"), s) : 1;
        if (full == 0 || units <= 0) {
            return null;
        }
        final List<Integer> coloured = new ArrayList<>();     // the colours each owed coloured pip accepts from this source
        int generic = 0;
        // r6 R3: a unit is OWED only if this source's mana can actually pay that pip
        final boolean snowSource = s.getHostCard().isSnow();
        final boolean lifeMayPayPhyrexian = player.canPayLife(2, false, saPaidFor);
        for (final forge.card.mana.ManaCostShard shard : manaCost.getUnpaidShards()) {
            if (shard.isOfKind(ManaAtom.IS_X)) {
                continue;
            }
            final int m = shard.getColorMask() & ManaAtom.ALL_MANA_COLORS;
            if (m == 0) {
                if (shard.isSnow()) {
                    if (snowSource) {
                        generic++;                            // {S} wants mana from a snow source; only a snow source's mana pays it
                    }
                } else if (!shard.isColorless() && shard.isOfKind(ManaAtom.GENERIC)) {
                    generic++;
                }
            } else if ((m & full) != 0) {
                if (shard.isPhyrexian() && lifeMayPayPhyrexian) {
                    continue;                                 // the player may pay this pip with life (CR 107.4f): not known to be owed
                }
                coloured.add(m & full);
            }
        }
        Collections.sort(coloured, Comparator.comparingInt(Integer::bitCount));
        // a payment that tracks the colours spent (converge, sunburst) cares which colour pays an indifferent pip
        final boolean tracks = saPaidFor.tracksManaSpent();
        final List<String> tokens = new ArrayList<>();
        if (coloured.size() > units) {
            // more coloured pips owed than this source makes: WHICH it pays is the player's choice, unless every
            // pip accepts the same colours
            int union = 0;
            final Set<Integer> distinct = new TreeSet<>(coloured);
            for (final int m : distinct) {
                union |= m;
            }
            final String tok = distinct.size() == 1 && !tracks ? firstLetter(union) : letters(union);
            for (int u = 0; u < units; u++) {
                tokens.add(tok);
            }
        } else {
            for (final int m : coloured) {
                tokens.add(Integer.bitCount(m) == 1 || !tracks ? firstLetter(m) : letters(m));
            }
            final int pref = (legacy.getColor() & full) != 0 ? (legacy.getColor() & full) : full;
            for (int g = 0; g < generic && tokens.size() < units; g++) {
                tokens.add(tracks ? letters(pref) : firstLetter(pref));
            }
            // units beyond the owed pips are SURPLUS: left off the list, ManaEffect asks for them
        }
        return tokens.isEmpty() ? null : String.join(" ", tokens);
    }

    private boolean applyManaAbilityPayment(final SpellAbility chosen) {
        // moxgate 0015 + upstream 7b413a3e08 (#12501): a mana ability with its own cost opens a nested pay window, and when that
        // one closes it redraws THIS window (showMessageInitial) while the ability is still resolving; isBusy() skips that
        // redraw for the whole payment, and the window shows itself again when the ability ends, even if it failed or threw.
        applying.incrementAndGet();
        try {
            if (PlaySpellAbility.playSpellAbility(getController(), chosen.getActivatingPlayer(), chosen)) {
                final List<AbilityManaPart> manaAbilities = chosen.getAllManaParts();
                boolean restrictionsMet = true;

                for (AbilityManaPart sa : manaAbilities) {
                    if (!sa.meetsManaRestrictions(saPaidFor)) {
                        restrictionsMet = false;
                        break;
                    }
                }

                if (restrictionsMet && !player.getController().isFullControl(FullControlFlag.NoPaymentFromManaAbility)) {
                    // The pool monitor makes the payment atomic against the ensureAutoPayManaSources
                    // probe in updateMessage(), which TEST-pays against this same live pool
                    // (ComputerUtilMana.getManaSourcesToPayCost copies the cost, not the pool: it
                    // drains and refunds the real ManaPool as its "read"). Un-serialized, a probe on
                    // another thread interleaves with this payment and corrupts the pool's multimap
                    // (ArrayIndexOutOfBoundsException in removeMana) or steals the mana mid-payment
                    // so it silently floats instead of paying. Never held across a blocking call, so
                    // a nested pay window (a filter land paying its own {1} inside this cast's
                    // window) cannot deadlock.
                    synchronized (player.getManaPool()) {
                        manaCost.setMoxPhyrexianGuard(this::mayPayPhyrexianPip);
                        try {
                            player.getManaPool().payManaFromAbility(saPaidFor, manaCost, chosen);
                        } finally {
                            manaCost.setMoxPhyrexianGuard(null);
                        }
                    }
                }
                // ANY payment attempt changes the pool and/or the remaining cost, so the cached
                // auto-tap verdict is stale either way. The old conditional-only reset is how a tap
                // whose mana ended up FLOATING left Auto permanently disabled: the cache still said
                // "unpayable" from before the float existed, and once every source was exhausted
                // the window parked forever (the ManualManaCast stall).
                invalidateAutoPayManaSources();
                return true;
            }
            return false;
        } finally {
            applying.decrementAndGet();
            // Need to call this to unlock, and to set the buttons if a render was skipped while busy
            showMessage();
        }
    }

    @Override
    protected boolean isBusy() {
        // upstream's `locked`, which is an atomic here (see its declaration), plus the payment our serial drainer runs inline
        return locked.get() || applying.get() > 0;
    }

    protected boolean isAlreadyPaid() {
        if (manaCost.isPaid()) {
            bPaid = true;
        }
        return bPaid;
    }

    protected boolean supportAutoPay() {
        return true;
    }

    protected void runAsAi(Runnable proc) {
        player.runWithController(proc, new PlayerControllerAi(game, player, player.getOriginalLobbyPlayer()));
    }

    @Override
    protected void onOk() {
        if (supportAutoPay() && locked.compareAndSet(false, true)) { //prevent AI taking over from double-clicking Auto
            //use AI utility to automatically pay mana cost if possible
            final Runnable proc = () -> ComputerUtilMana.payManaCost(manaCost, saPaidFor, player, effect);
            //must run in game thread as certain payment actions can only be automated there
            runSerially(() -> {
                if (isFinished()) {
                    return;
                }
                // Atomic against the ensureAutoPayManaSources probe — see applyManaAbilityPayment above.
                synchronized (player.getManaPool()) {
                    runAsAi(proc);
                }
                onStateChanged();
            });
        }
    }

    protected void updateButtons() {
        if (supportAutoPay()) {
            getController().getGui().updateButtons(getOwner(), Localizer.getInstance().getMessage("lblAuto"), Localizer.getInstance().getMessage("lblCancel"), false, !mandatory, false);
        } else {
            getController().getGui().updateButtons(getOwner(), "", Localizer.getInstance().getMessage("lblCancel"), false, !mandatory, false);
        }
    }

    protected final void updateMessage() {
        ready = true; // set BEFORE the pushes below, so the frames they emit meet an interactable window
        kickSerialQueue(); // release any clicks that arrived while the window was still setting up
        locked.set(false);
        if (activateDelayedCard()) {
            return;
        }
        if (supportAutoPay()) {
            ensureAutoPayManaSources();
            if (autoPayManaSources != null) { //enabled Auto button if mana cost can be paid
                getController().getGui().updateButtons(getOwner(), Localizer.getInstance().getMessage("lblAuto"), Localizer.getInstance().getMessage("lblCancel"), true, !mandatory, true);
            }
        }
        // Just-tapped sources leave the highlights, and the AI's auto-tap plan is emphasized
        showSelection();
        showMessage(getMessage(), saPaidFor.getView());
    }

    @Override
    public void showMessage() {
        if (isFinished()) { return; }
        updateButtons();
        onStateChanged();
    }

    protected void onStateChanged() {
        if (isAlreadyPaid()) {
            // moxgate (br-20261031-0ej00r follow-up): a paid window completes ONCE. onStateChanged is reached from the
            // window's serial drainer (a pool click's trailing showMessage) and from the lane thread of a life click
            // (selectPlayer -> onPlayerSelected -> showMessage, not queued), and both can see the cost paid before
            // either has reached stop(): done() ran twice and InputPayManaOfCostPayment charged the same 2 life twice.
            if (completed.compareAndSet(false, true)) {
                done();
                stop();
            }
        } else {
            // Re-plan on THIS thread, never posted to the game's GUI thread (moxgate-edt): after a payment
            // this runs on the window's serial drainer, and the next queued click must find the plan this
            // call rebuilds, with no probe left walking the game while that click taps a source (a CME in
            // ComputerUtilMana's mana-source scan). On the GUI thread (the window's first showMessage) it is
            // inline exactly as FThreads.invokeInEdtNowOrLater would be. The inline model ran it here too.
            updateMessage();
        }
    }

    protected abstract void done();
    protected abstract String getMessage();

    private void invalidateAutoPayManaSources() {
        autoPayManaSourcesKnown = false;
        autoPayManaSources = null;
    }

    private void ensureAutoPayManaSources() {
        if (autoPayManaSourcesKnown) {
            return;
        }
        final ManaCostBeingPaid costCopy = new ManaCostBeingPaid(manaCost);
        Evaluator<CardCollection> proc = new Evaluator<>() {
            @Override
            public CardCollection evaluate() {
                return ComputerUtilMana.getManaSourcesToPayCost(costCopy, saPaidFor, player, effect);
            }
        };
        // The probe TEST-pays against the live pool (drain + refund) — hold the pool monitor
        // for the whole unit so an in-flight real payment can neither interleave with the
        // drain/refund nor have its mana stolen mid-probe.
        synchronized (player.getManaPool()) {
            runAsAi(proc);
            autoPayManaSources = proc.getResult();
        }
        autoPayManaSourcesKnown = true;
    }

    @Override
    protected List<CardView> getActionable() {
        return getController().getActionableCards(true, getAutoTapPreviewViews());
    }

    /**
     * moxgate patch 0015: the cards the Auto button would tap, read-only, or {@code null} when the plan is not
     * evaluated yet (or is not payable). Read off the window rather than recomputed, because computing it
     * test-pays against the live pool.
     */
    public forge.game.card.CardCollectionView getAutoPayManaSources() {
        if (!autoPayManaSourcesKnown) {
            return null;
        }
        final CardCollection plan = autoPayManaSources;
        return plan == null ? null : CardCollection.getView(plan);
    }

    /**
     * moxgate patch 0015: whether the Auto plan is currently computed. False between a tap (which invalidates it)
     * and the queued re-plan; a computed plan may still be {@code null} (not payable).
     */
    public boolean isAutoPayManaSourcesKnown() {
        return autoPayManaSourcesKnown;
    }

    /** Cards the Auto button would tap, for emphasized highlighting; null when unavailable. */
    private Iterable<CardView> getAutoTapPreviewViews() {
        if (!supportAutoPay() || manaCost == null || manaCost.isPaid()
                || !autoPayManaSourcesKnown || autoPayManaSources == null) {
            return null;
        }
        final Set<CardView> views = new HashSet<>();
        for (Card c : autoPayManaSources) {
            views.add(c.getView());
        }
        return views;
    }

    @Override
    public String toString() {
        return TextUtil.concatNoSpace("PayManaBase ", manaCost.toString(), " left");
    }

    public boolean isPaid() { return bPaid; }

    public boolean isActivatingManaAbility() {
        if (locked.get()) {
            return true;
        }
        synchronized (serialQueue) {
            return draining || !serialQueue.isEmpty();
        }
    }

    protected String messagePrefix;
    public void setMessagePrefix(String prompt) {
        // TODO Auto-generated method stub
        messagePrefix = prompt;
    }
}
