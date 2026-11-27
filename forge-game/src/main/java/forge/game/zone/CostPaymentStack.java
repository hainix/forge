package forge.game.zone;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.Stack;

import forge.game.cost.CostPart;
import forge.game.cost.CostPayment;

/*
 * simple stack wrapper class for tracking cost payments (mainly for triggers to use)
 */
public class CostPaymentStack implements Iterable<CostPaymentStack.Entry> {

    private Stack<Entry> stack;

    public CostPaymentStack() {
        stack = new Stack<>();
    }

    public Entry push(final CostPart cost, final CostPayment payment) {
        return stack.push(new Entry(cost, payment));
    }

    public Entry pop() {
        return stack.pop();
    }

    public Entry peek() {
        if (stack.empty()) {
            return null;
        }

        return stack.peek();
    }

    public void clear() {
        stack.clear();
    }

    /**
     * Snapshot iterator. Scanning this stack must never be able to kill the game thread, and
     * handing out the live one did exactly that.
     *
     * <p>{@link Stack} extends {@link java.util.Vector}, whose individual methods are synchronized
     * but whose iterator is fail-fast on {@code modCount}. Every consumer of this method is a
     * read-only scan ({@code SpellAbilityRestriction.checkOtherRestrictions} for rule 605.3c, and
     * {@code AbilityUtils}), and every one of them runs where a push can land underneath it:
     * {@code CostPayment.payCost} brackets its work in push/pop, and building the pay-mana message
     * re-enters that bracket on the SAME thread, because the moxgate host's headless
     * {@code invokeInEdtLater} runs the GUI callback inline instead of posting it to an EDT.
     * {@code updateMessage} then walks every land's mana ability for playability, each check
     * iterating this stack, while the payment it is describing is still on it. The result was a
     * reproducible {@link java.util.ConcurrentModificationException} out of
     * {@code Vector$Itr.checkForComodification} that unwound through the input lifecycle and ended
     * the player's game.
     *
     * <p>Same invariant as patch 0013 on {@code ManaCostBeingPaid}: a display path may never abort
     * engine control flow. A snapshot answers the membership question for the instant the scan
     * began, which is the only instant the caller was ever entitled to.
     *
     * <p>The empty fast path matters. This is reached once per mana ability per playability check,
     * which is one of the hottest loops in the pay-mana UI, and the stack is empty for all of it
     * outside an actual cost payment. Unmodifiable so a future caller that wants
     * {@link Iterator#remove()} fails loudly instead of silently mutating a copy.
     */
    @Override
    public Iterator<Entry> iterator() {
        if (stack.isEmpty()) {
            return Collections.emptyIterator();
        }
        return Collections.unmodifiableList(new ArrayList<>(stack)).iterator();
    }

    @Override
    public String toString() {
        return stack.toString();
    }

    public record Entry(CostPart cost, CostPayment payment) {

    }
}
