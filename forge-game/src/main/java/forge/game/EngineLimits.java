package forge.game;

import java.util.Collections;
import java.util.EnumSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

import org.apache.commons.lang3.StringUtils;

import forge.game.event.GameEventAddLog;

/**
 * moxgate patch 0141: the engine's limits on in-game numbers. No card or combo may make the engine's work scale with a
 * number the game produced (a mana ability's Amount, a replacement's multiplier, a counter total): the work is bounded
 * by a constant here, the game keeps running, and the player is told once per game and kind in the game log.
 *
 * <p><b>Why.</b> Forge spelled mana out one string token per unit in the payment solver, every affordability probe
 * ({@code maxAffordableX} runs up to 99 per X spell per offer sweep) and every real tap, and dispatched one
 * {@code CounterAdded} trigger per counter up to 2^31. A source making ~134 million mana allocated GBs per probe (r2
 * heap OOM 2026-11-25); stacked doublers (Mana Reflection, Nyxbloom Ancient) make even a bounded probe answer huge, and
 * an unchecked {@code int} product of two game values wrapped negative. Only tokens (patch 0070, 250 each) and X (99)
 * were capped before.</p>
 *
 * <p><b>Precedent.</b> Like the token cap, a deliberate, disclosed deviation from the Comprehensive Rules whose
 * purpose is liveness: {@link #MANA_PER_ACTIVATION} is far past any finite board (a payment never needs more than the
 * few hundred pips a cost can have), so it only changes combo outcomes that could not be spent anyway. Retire only if
 * the owner lifts the limits.</p>
 *
 * <p><b>Where each binds.</b> {@code MANA}: at the source (SpellAbility.amountOfManaGenerated, ManaEffect's Amount and
 * Each reads, GameActionUtil.generatedMana), on every replacement product (ReplaceManaEffect, the AI's prediction of it)
 * and on the string a tap finally adds (AbilityManaPart.produceMana), so every consumer sees at most the limit.
 * {@code COUNTER_TRIGGERS}: Card.addCounterInternal and Card.subtractCounter dispatch at most this many per-counter
 * triggers per event; the counters themselves are all added (an int, saturated at its ceiling by patch 0040).
 * {@code COPIES}: CopySpellAbilityEffect (its Amount and what a copy-doubling replacement adds) and ImmediateTriggerEffect.
 * {@code REPEATS}: the effects that repeat a whole game action by an Amount: ExploreEffect, RollDiceEffect (the dice of one
 * roll), FlipCoinEffect (the coins of one flip, and the total of a flip-until-you-lose loop), CountersProliferateEffect,
 * InvestigateEffect, IncubateEffect, AddTurnEffect, TimeTravelEffect. Each clamps where it reads its Amount, after any
 * replacement that changes it.</p>
 *
 * <p><b>What a bound costs a card.</b> A per-counter trigger ({@code CounterAdded}) carries the counter's own number in
 * {@code CounterAmount}; an event that adds more than {@link #COUNTER_TRIGGERS_PER_EVENT} counters fires it for the first
 * 1,000 only, so a trigger conditioned on a {@code CounterAmount} past {@code oldValue + 1,000} reached by ONE event never
 * fires from that event (a once-per-event trigger, {@code CounterAddedOnce}, always does, with the whole amount). The same
 * holds for {@code CounterRemoved}'s {@code NewCounterAmount} on a removal. No printed card reads a threshold that high.</p>
 *
 * <p><b>The pool.</b> {@code MANA_POOL}: ManaPool.addMana (every real add: a tap, Doubling Cube, a drained or refunded
 * mana) puts at most {@link #MANA_POOL_PER_PLAYER} units in a player's pool; the no-event add that restores, copies and
 * probes a pool, and the conversions inside a pool, never cut (they hold what was already counted).</p>
 *
 * <p><b>Silence.</b> The clamps ({@link #mana(int)}, {@link #mana(String)}, {@link #repeatMana}, {@link #manaEach},
 * {@link #counterTriggers}, {@link #copies(int)}, {@link #repeats(int)}) are pure: predictions, forecasts, affordability probes and planner candidates call them, and
 * a probe that produces nothing writes no row. The row comes from {@link #note} at the real production or counter event.</p>
 */
public final class EngineLimits {
    /** The most mana one activation of a mana ability may add, replacements and doublers included. */
    public static final int MANA_PER_ACTIVATION = 1_000; // moxgate 0141: was 10,000 until 2026-11-26 (one game must never take down the box)
    /** The most per-counter triggers (CounterAdded / CounterRemoved) one add or remove event dispatches. */
    public static final int COUNTER_TRIGGERS_PER_EVENT = 1_000; // moxgate 0141: was 100,000 until 2026-11-26
    /**
     * The most copies of a spell or ability (and the most reflexive triggers) ONE effect puts on the stack. Every copy is
     * a whole SpellAbility, and for a spell a whole copied host card (tens of KB), made up front as one list before any
     * of it is played, so the memory scales with the Amount. The stack guard (MagicStack.add) already draws the game when
     * the stack passes 999 objects, so no outcome needs more than 1,000 copies from one effect; 250 (the per-player token cap's number, TokenLimit)
     * is far past any storm count seen in a real game (450 objects once) and costs a quarter of the memory. A card that
     * wants more hits the limit and is reported as a bug: the service staying up is worth more (owner, 2026-11-26).
     */
    public static final int COPIES_PER_EFFECT = 250; // moxgate 0141: was 1,000 until 2026-11-26 (TokenLimit's 250 per player)
    /**
     * The most times ONE effect repeats a step that is a full game action of its own (an explore, a die, a coin, a
     * proliferate, an investigate, an incubate, an extra turn, a time travel): each pass runs replacement effects,
     * triggers, log rows and often a player decision. Printed cards repeat these a handful of times; a doubler chain
     * or an X of a huge board reaches thousands, and the game value itself reaches 2^31. 250 passes is far past any
     * finite board and still seconds of work, not hours.
     */
    public static final int REPEATS_PER_EFFECT = 250; // moxgate 0141: was 1,000 until 2026-11-26
    /**
     * moxgate 0141 (2026-11-26): the most mana a player's floating pool holds in total, all colours together. A pool empties
     * between steps, so this only bites inside one step (a loop that taps without spending); without it a loop piles up
     * tens of thousands of Mana entries (one object per unit) in a single game of a box that hosts ~80. Mana past it is
     * not added (ManaPool.addMana), never a conversion or a restore of mana already in the pool.
     */
    public static final int MANA_POOL_PER_PLAYER = 1_000;
    /**
     * moxgate 0141 (2026-11-27, r3 OOM): the most pips of ONE shard kind a cost being paid (ManaCostBeingPaid) or a ManaCost
     * holds, and the most copies one multiplication of a cost makes ({@link #costCopies}). Everything that spells a cost out
     * per unit (getUnpaidShards, toString, toManaCost's iterator, the host's pay-window probe, the planner) is bounded by the
     * ONE stored count. Equal to {@link #MANA_PER_ACTIVATION}: a player's pool holds at most MANA_POOL_PER_PLAYER (the same
     * 1,000), so no payment pays more of one kind than this; an over-cap cost is payable at the cap, as a cost raise already
     * is (CostAdjustment). forge-core's ManaCost keeps its own copy of the number (core cannot see this class);
     * CostMultiplierLimitTest locks the two equal.
     */
    public static final int COST_PIPS_PER_SHARD = MANA_PER_ACTIVATION;

    /** One game-log row per game per kind. */
    public enum Kind {
        MANA("Mana limit reached (%s): one mana ability can add at most %s mana at once; the rest was not added."),
        MANA_POOL("Mana pool limit reached (%s): a player's pool holds at most %s mana; the rest was not added."),
        COUNTER_TRIGGERS("Counter limit reached (%s): at most %s counters trigger separately in one event; "
                + "every counter was still added or removed."),
        COPIES("Copy limit reached (%s): one effect can put at most %s copies on the stack at once; "
                + "the rest were not made."),
        REPEATS("Repeat limit reached (%s): one effect repeats at most %s times (explores, dice, coin flips, "
                + "proliferates, investigates, extra turns, draws, conjured cards); the rest were not done."), // moxgate 0141: draws and conjured cards bind here too (2026-11-27)
        COST("Cost limit reached (%s): a cost is multiplied at most %s times (cumulative upkeep, cost raises); "
                + "the rest was not added.");

        private final String row;

        Kind(final String row) {
            this.row = row;
        }
    }

    private static final Map<Game, Set<Kind>> NOTED = Collections.synchronizedMap(new WeakHashMap<>());

    private EngineLimits() {
    }

    // ---- saturating arithmetic -------------------------------------------------------------------------------

    /** {@code a * b}, saturated at the int range instead of wrapping. */
    public static int saturatingTimes(final int a, final int b) {
        final long p = (long) a * b;
        return p > Integer.MAX_VALUE ? Integer.MAX_VALUE : p < Integer.MIN_VALUE ? Integer.MIN_VALUE : (int) p;
    }

    /** {@code a + b}, saturated at the int range instead of wrapping. */
    public static int saturatingPlus(final int a, final int b) {
        final long s = (long) a + b;
        return s > Integer.MAX_VALUE ? Integer.MAX_VALUE : s < Integer.MIN_VALUE ? Integer.MIN_VALUE : (int) s;
    }

    /**
     * The int a run of digits reads as, saturated at {@link Integer#MAX_VALUE} (a script or an engine string can carry
     * a number past the int range, where {@code Integer.parseInt} throws). A leading '-' reads the negative; text with
     * no digits reads 0.
     */
    public static int parseSaturating(final String s) {
        if (s == null || s.isEmpty()) {
            return 0;
        }
        int i = 0;
        boolean negative = false;
        if (s.charAt(0) == '-' || s.charAt(0) == '+') {
            negative = s.charAt(0) == '-';
            i = 1;
        }
        long v = 0;
        for (; i < s.length(); i++) {
            final int d = Character.digit(s.charAt(i), 10);
            if (d < 0) {
                return 0;
            }
            v = v * 10 + d;
            if (v > Integer.MAX_VALUE) {
                return negative ? Integer.MIN_VALUE : Integer.MAX_VALUE;
            }
        }
        return negative ? (int) -v : (int) v;
    }

    // ---- mana -----------------------------------------------------------------------------------------------

    /** {@code amount} limited to {@link #MANA_PER_ACTIVATION}; a non-positive amount (conditions unmet) is untouched. Silent:
     *  it is read by predictions and probes too, which make nothing. */
    public static int mana(final int amount) {
        return Math.min(amount, MANA_PER_ACTIVATION);
    }

    /** {@code each} (units per chosen colour) held so that {@code amount * each} stays within the limit. */
    public static int manaEach(final int amount, final int each) {
        if ((long) amount * each <= MANA_PER_ACTIVATION) {
            return each;
        }
        return Math.max(1, MANA_PER_ACTIVATION / Math.max(1, amount));
    }

    /** The units of mana a space-separated mana string holds: a number token is that many colourless, any other token
     *  one. Saturated, and no allocation. */
    public static int manaUnits(final String mana) {
        if (mana == null) {
            return 0;
        }
        long units = 0;
        final int n = mana.length();
        int i = 0;
        while (i < n) {
            while (i < n && mana.charAt(i) == ' ') {
                i++;
            }
            if (i >= n) {
                break;
            }
            int j = mana.indexOf(' ', i);
            if (j < 0) {
                j = n;
            }
            units += tokenUnits(mana, i, j);
            if (units > Integer.MAX_VALUE) {
                return Integer.MAX_VALUE;
            }
            i = j;
        }
        return (int) units;
    }

    private static long tokenUnits(final String s, final int from, final int to) {
        long v = 0;
        for (int k = from; k < to; k++) {
            final int d = Character.digit(s.charAt(k), 10);
            if (d < 0) {
                return 1; // a colour (or anything else that is not a number) is one unit
            }
            v = Math.min(Integer.MAX_VALUE, v * 10 + d);
        }
        return v;
    }

    /** A reader of {@link #forEachRun}: {@code count} consecutive occurrences of the token {@code token}. */
    @FunctionalInterface
    public interface RunConsumer {
        void accept(String token, int count);
    }

    /**
     * Walks a space-separated mana string as RUNS of equal tokens, in order, allocating one string per run (not per
     * token): ten thousand "W" tokens are one call. The tokens are exactly what {@code split("\\s+")} gives (stray
     * spaces are not tokens).
     */
    public static void forEachRun(final String mana, final RunConsumer out) {
        if (mana == null) {
            return;
        }
        final int n = mana.length();
        String run = null;
        int count = 0;
        int i = 0;
        while (i < n) {
            while (i < n && Character.isWhitespace(mana.charAt(i))) {
                i++;
            }
            if (i >= n) {
                break;
            }
            int j = i;
            while (j < n && !Character.isWhitespace(mana.charAt(j))) {
                j++;
            }
            if (run != null && run.length() == j - i && mana.startsWith(run, i)) {
                count++;
            } else {
                if (run != null) {
                    out.accept(run, count);
                }
                run = mana.substring(i, j);
                count = 1;
            }
            i = j;
        }
        if (run != null) {
            out.accept(run, count);
        }
    }

    /** The tokens of a space-separated mana string (what {@code split} would give), counted without allocating them. */
    public static int tokenCount(final String mana) {
        if (mana == null) {
            return 0;
        }
        int tokens = 0;
        boolean inToken = false;
        for (int i = 0; i < mana.length(); i++) {
            final boolean space = Character.isWhitespace(mana.charAt(i));
            if (!space && !inToken) {
                tokens++;
            }
            inToken = !space;
        }
        return tokens;
    }

    /** {@code mana} cut to at most {@link #MANA_PER_ACTIVATION} units (a number token is cut to what is left), the same
     *  string when it already fits. */
    public static String mana(final String mana) {
        if (mana == null || mana.length() <= 1 || manaUnits(mana) <= MANA_PER_ACTIVATION) {
            return mana;
        }
        final StringBuilder out = new StringBuilder();
        int left = MANA_PER_ACTIVATION;
        final int n = mana.length();
        int i = 0;
        while (i < n && left > 0) {
            while (i < n && mana.charAt(i) == ' ') {
                i++;
            }
            if (i >= n) {
                break;
            }
            int j = mana.indexOf(' ', i);
            if (j < 0) {
                j = n;
            }
            final long units = tokenUnits(mana, i, j);
            if (out.length() > 0) {
                out.append(' ');
            }
            if (units <= left) {
                out.append(mana, i, j);
                left -= (int) units;
            } else {
                out.append(left); // a number token past what is left: only what is left of it
                left = 0;
            }
            i = j;
        }
        return out.toString();
    }

    /**
     * {@code mana} repeated {@code times} times (a "twice that much" replacement), space-separated, never more than
     * {@link #MANA_PER_ACTIVATION} units however large {@code times} is or how many replacements already multiplied
     * it. Identical to {@code StringUtils.repeat(mana, " ", times)} while that fits.
     */
    public static String repeatMana(final String mana, final int times) {
        if (times <= 0) {
            return "";
        }
        final int units = manaUnits(mana);
        if (units <= 0) {
            return mana;
        }
        if ((long) units * times <= MANA_PER_ACTIVATION) {
            return StringUtils.repeat(mana, " ", times);
        }
        final int copies = (int) Math.min(times, (MANA_PER_ACTIVATION + units - 1L) / units);
        return mana(StringUtils.repeat(mana, " ", copies));
    }

    // ---- costs ----------------------------------------------------------------------------------------------

    /**
     * moxgate 0141 (2026-11-27): the copies of a unit cost one multiplication ({@code Cost.mergeTo}: a cumulative upkeep's age
     * count, a cost raise) makes, held to {@link #MANA_PER_ACTIVATION}; the same number as a raise's. A non-positive amount is
     * untouched. Silent: mergeTo runs in probes; the row comes from {@link #note} at the real payment.
     */
    public static int costCopies(final int amount) {
        return Math.min(amount, COST_PIPS_PER_SHARD);
    }

    // ---- counters -------------------------------------------------------------------------------------------

    /** How many per-counter triggers an event adding or removing {@code counters} counters dispatches. */
    public static int counterTriggers(final int counters) {
        return Math.min(counters, COUNTER_TRIGGERS_PER_EVENT);
    }

    // ---- copies and repeats ---------------------------------------------------------------------------------

    /** {@code amount} copies held to {@link #COPIES_PER_EFFECT}; a non-positive amount is untouched. Silent (a stack
     *  description or a prediction reads it too). */
    public static int copies(final int amount) {
        return Math.min(amount, COPIES_PER_EFFECT);
    }

    /** {@code amount} repeats held to {@link #REPEATS_PER_EFFECT}; a non-positive amount is untouched. Silent. */
    public static int repeats(final int amount) {
        return Math.min(amount, REPEATS_PER_EFFECT);
    }

    /** How many more copies one effect may add when it already made {@code made}; never negative. */
    public static int copiesRoom(final int made) {
        return Math.max(0, COPIES_PER_EFFECT - Math.max(0, made));
    }

    /** True when adding {@code extra} copies to the {@code made} ones would pass {@link #COPIES_PER_EFFECT}; a non-positive
     *  {@code extra} adds nothing, so it never cuts. */
    public static boolean copiesCut(final int made, final int extra) {
        return extra > 0 && extra > copiesRoom(made);
    }

    /**
     * {@link #copies(int)} for an effect that is REALLY resolving in {@code game}: when it cuts, the game-log row is
     * written (once per game). Call it where the effect reads its Amount to resolve, never from a description or a probe.
     */
    public static int copies(final Game game, final int amount) {
        if (amount > COPIES_PER_EFFECT) {
            note(Kind.COPIES, game);
        }
        return copies(amount);
    }

    /** {@link #repeats(int)} for an effect that is REALLY resolving in {@code game}; writes the row when it cuts. */
    public static int repeats(final Game game, final int amount) {
        if (amount > REPEATS_PER_EFFECT) {
            note(Kind.REPEATS, game);
        }
        return repeats(amount);
    }

    // ---- remembered units -----------------------------------------------------------------------------------

    /**
     * moxgate 0141 (2026-11-27): ONE remembered entry standing for {@code count} units of {@code kind} (the counters a
     * RememberRemoved removal took past {@link #COUNTER_TRIGGERS_PER_EVENT}: "CounterNum$ All" reads up to 2^31 and Forge added one
     * remembered pair per counter, a heap crash). {@code Card.getRememberedCount} counts it as {@code count}, so
     * {@code Count$RememberedSize} (Give // Take's "draw that many", Coalition Relic, Delaying Shield) stays exact.
     */
    public record RememberedUnits(Object kind, int count) {
        @Override
        public String toString() {
            return "+" + count + " " + kind;
        }
    }

    /**
     * The remembered entries for {@code removed} counters of {@code type} taken off one object: the per-counter pairs Forge always
     * made for the first {@link #COUNTER_TRIGGERS_PER_EVENT} (a normal removal is byte-identical to before), then ONE
     * {@link RememberedUnits} for the rest.
     */
    public static java.util.List<Object> rememberedRemoval(final Object type, final int removed) {
        final int each = counterTriggers(Math.max(0, removed));
        final java.util.List<Object> entries = new java.util.ArrayList<>(each + 1);
        for (int i = 0; i < each; i++) {
            entries.add(org.apache.commons.lang3.tuple.Pair.of(type, i));
        }
        if (removed > each) {
            entries.add(new RememberedUnits(type, removed - each));
        }
        return entries;
    }

    // ---- the game-log row -----------------------------------------------------------------------------------

    /** The limit of {@code kind}, as the row shows it. */
    public static int limitOf(final Kind kind) {
        switch (kind) {
            case MANA:
                return MANA_PER_ACTIVATION;
            case MANA_POOL:
                return MANA_POOL_PER_PLAYER;
            case COPIES:
                return COPIES_PER_EFFECT;
            case REPEATS:
                return REPEATS_PER_EFFECT;
            case COST:
                return MANA_PER_ACTIVATION;
            default:
                return COUNTER_TRIGGERS_PER_EVENT;
        }
    }

    /**
     * Write the one row for {@code kind} in {@code game}, the first time that limit binds there. Called ONLY where the game
     * really produced or changed something (a tap resolving, a replacement cutting a real tap, a counter event), never from a
     * read, a prediction, an affordability probe or a planner candidate: those bound what they compute and say nothing.
     */
    public static void note(final Kind kind, final Game game) {
        if (game == null) {
            return;
        }
        synchronized (NOTED) {
            if (!NOTED.computeIfAbsent(game, g -> EnumSet.noneOf(Kind.class)).add(kind)) {
                return;
            }
        }
        final String shown = String.format(Locale.ROOT, "%,d", limitOf(kind));
        game.fireEvent(new GameEventAddLog(GameLogEntryType.INFORMATION, String.format(Locale.ROOT, kind.row, shown, shown)));
    }
}
