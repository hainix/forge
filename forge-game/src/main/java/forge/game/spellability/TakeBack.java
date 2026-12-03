package forge.game.spellability;

import forge.game.Game;
import forge.game.cost.CostPart;
import forge.game.cost.CostChooseColor;
import forge.game.cost.CostPartMana;
import forge.game.cost.CostPayEnergy;
import forge.game.cost.CostPayShards;
import forge.game.cost.CostPutCounter;
import forge.game.cost.CostTap;
import forge.game.cost.CostTapType;
import forge.game.cost.CostUntap;
import forge.game.cost.CostUntapType;
import forge.game.mana.ManaRefundService;
import forge.game.player.Player;

import java.util.ArrayDeque;

/**
 * moxgate 0151: the player took back the action they are in the middle of (CR 733: an incomplete, proposed spell or ability is
 * rewound). An Error, like InterruptedGameLoopError, so Forge's broad catches cannot swallow it. A decision the host stamps as
 * reversible answers with this instead of a value; the innermost activation frame catches it and takes its existing abort path.
 */
public final class TakeBack extends Error {
    private static final long serialVersionUID = 1L;

    public TakeBack() {
        super("take back", null, false, false);
    }

    /** One activation in progress on this thread: spell, activated ability or mana ability (a trigger's frame is born committed). */
    public static final class Frame {
        final Player player;
        final SpellAbility sa;
        volatile forge.game.cost.CostPayment payment;
        volatile boolean committed;
        /** Set around the steps of a cast that run replacement effects (moveToStack, mana conversion): a prompt there is not stamped. */
        volatile boolean held;

        Frame(final Player player, final SpellAbility sa) {
            this.player = player;
            this.sa = sa;
            this.committed = sa.isTrigger();
        }

        public void setPayment(final forge.game.cost.CostPayment p) {
            payment = p;
        }

        /** The ability reached the stack (CR 601.2i) or its mana was made (CR 605): nothing is taken back past here. */
        public void commit() {
            committed = true;
        }

        public void hold() {
            held = true;
        }

        public void release() {
            held = false;
        }
    }

    private static final ThreadLocal<ArrayDeque<Frame>> FRAMES = ThreadLocal.withInitial(ArrayDeque::new);

    public static Frame open(final Player player, final SpellAbility sa) {
        final Frame f = new Frame(player, sa);
        FRAMES.get().push(f);
        return f;
    }

    public static void close(final Frame f) {
        FRAMES.get().remove(f);
    }

    /** The mana of {@code sa} is made: its frame can no longer be taken back (a later sub-ability prompt must not untap the source and keep the mana). */
    public static void commit(final SpellAbility sa) {
        for (final Frame f : FRAMES.get()) {
            if (f.sa == sa || f.sa == sa.getRootAbility()) {
                f.committed = true;
            }
        }
    }

    /** True while {@code player}'s innermost activation on this thread can be abandoned with every cost paid so far refunded. */
    public static boolean reversible(final Player player) {
        final Frame f = FRAMES.get().peek();
        if (f == null || f.committed || f.held || f.player != player) {
            return false;
        }
        final forge.game.cost.CostPayment pay = f.payment;
        if (pay != null) {
            for (final CostPart part : pay.getPaidCostParts()) {
                if (!refundsOnRollback(part)) {
                    return false; // a sacrifice, discard, exile, life payment or counter removal cannot come back (Lotus Petal)
                }
            }
        }
        return true;
    }

    static boolean refundsOnRollback(final CostPart part) {
        return part instanceof CostTap || part instanceof CostTapType || part instanceof CostUntap || part instanceof CostUntapType
                || part instanceof CostPutCounter || part instanceof CostPayEnergy || part instanceof CostPayShards
                || part instanceof CostChooseColor || part instanceof CostPartMana;
    }

    /** A mana ability taken back before it made mana: only its paid cost comes back (no pool accounting, nothing was added). */
    public static void undoManaAbility(final SpellAbility sa) {
        final Game game = sa.getActivatingPlayer().getGame();
        sa.getPayCosts().refundPaidCost(sa.getHostCard());
        if (sa.getManaPart() != null) {
            sa.getManaPart().clearExpressChoice(); // a taken-back Altar / filter land must not reuse the colours it was pinned to
        }
        game.getStack().clearUndoStack(sa);
        new ManaRefundService(sa).refundManaPaid();
        sa.resetOnceResolved();
    }
}
