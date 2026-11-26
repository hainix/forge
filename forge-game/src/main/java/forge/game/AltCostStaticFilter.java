package forge.game;

import java.util.Collections;
import java.util.List;
import java.util.Set;

import forge.game.card.Card;
import forge.game.card.CardCollectionView;
import forge.game.card.CardPredicates;
import forge.game.keyword.KeywordInterface;
import forge.game.spellability.SpellAbility;
import forge.game.staticability.StaticAbility;
import forge.game.staticability.StaticAbilityContinuous;
import forge.game.staticability.StaticAbilityMode;
import forge.game.zone.ZoneType;

/**
 * moxgate patch 0114 (br-20261103-runaway-draws-on-late-ai-boards): decides whether {@link GameActionUtil#getAlternativeCosts}
 * has to run its targeted static pass (and the whole-board reset that follows it) for ONE throwaway copy of a card.
 *
 * <p>The stock code runs {@code checkStaticAbilities(false, {copy}, preList)} for every spell ability of every card the AI
 * enumerates whenever any permanent has a static that affects the stack, then {@code checkStaticAbilities(false)} to put the
 * real board back. Each is a clear-and-reapply of every static on the board (the dependency layers are quadratic in the
 * statics), and the AI enumerates hand, graveyard, exile, command zone and every library top at every priority decision.
 * But the pass only does anything for the copy if some static would actually be applied to it, and what the caller reads
 * back is the copy's own keyword abilities.
 *
 * <p>{@link #mustRecheck} answers "may the pass change anything the caller reads?" conservatively (true means run the
 * stock pass, so a wrong "true" only costs time and a wrong "false" would change a play):
 * <ol>
 * <li>The copy carries a continuous static of its own that could function on it (a characteristic-defining one, one with an
 *     {@code EffectZone}, any hidden one), or any card on the board has a pending static command: run.
 * <li>Otherwise every continuous static that functions on the board (the same {@code checkMode} + {@code zonesCheck} filter the
 *     pass uses, over the same {@code forEachCardInGame} walk) is asked whether it would affect the copy, with the engine's own
 *     {@link StaticAbilityContinuous#getAffectedCards} and the same pre-list, so the answer is exactly the pass's membership
 *     test. A static that cannot reach the copy (wrong zone, wrong Affected) is skipped without a pass.
 * <li>If one or more statics DO reach the copy, the pass may still be skipped when {@code allowHarmless}: the copy is a
 *     fresh LKI copy only the keyword loop reads, it holds no non-intrinsic spell keyword ability already, and every reaching
 *     static only grants keywords from {@link #INERT_KEYWORDS} (none of which creates a spell ability: they are not in
 *     {@code CardFactoryUtil.addSpellAbility}) with no other effect parameter.
 * </ol>
 *
 * <p>A skipped pass leaves the board exactly as it was (the stock reset restores it), so the reset is skipped with it.
 * The stock reset also re-ran the "Always" state triggers and the control-change / pairing corrections against an unchanged
 * board; those run at the next real {@code checkStaticAbilities} instead. The cooperative kill seam of patch 0004 sits at
 * the top of every pass; it is repeated here so the enumeration stays interruptible when the passes are skipped.
 */
public final class AltCostStaticFilter {
    private AltCostStaticFilter() {
    }

    /** Keywords whose KeywordInterface creates no spell ability (CardFactoryUtil.addSpellAbility has no branch for them). */
    private static final Set<String> INERT_KEYWORDS = Set.of("Convoke", "Improvise", "Cascade", "Casualty", "Storm",
            "Rebound", "Replicate", "Lifelink", "Flash", "Haste");

    /** The only static parameters a "harmless keyword grant" may carry. */
    private static final Set<String> INERT_PARAMS = Set.of("Mode", "Affected", "AffectedZone", "AddKeyword", "Description",
            "EffectZone", "Condition", "CheckSVar", "SVarCompare", "IsPresent", "PresentZone", "PresentCompare", "PresentPlayer");

    /**
     * @param copy            the throwaway copy the pass would be run for (LKZ / cast SA already set as the pass would see it)
     * @param preList         the pre-list the pass would get ({@code [copy]})
     * @param allowHarmless   true only for a fresh copy that no earlier spell ability of this call is hosted on
     * @return true when the stock targeted pass (and the reset after it) must run
     */
    public static boolean mustRecheck(final Game game, final Card copy, final CardCollectionView preList,
            final boolean allowHarmless) {
        if (!MoxStaticPassStats.skipEnabled || MoxStaticPassStats.FORCE_STOCK.get()) {
            return true;
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedGameLoopError();
        }
        final boolean must = decide(game, copy, preList, allowHarmless);
        if (must) {
            MoxStaticPassStats.RECHECK_REQUIRED.incrementAndGet();
        } else {
            MoxStaticPassStats.SKIPPED_SPELLS.incrementAndGet();
        }
        return must;
    }

    private static boolean decide(final Game game, final Card copy, final CardCollectionView preList,
            final boolean allowHarmless) {
        if (copyHasLiveStatics(copy)) {
            return true;
        }
        final boolean[] verdict = new boolean[2]; // [0] some static reaches the copy, [1] one of them is not harmless
        game.forEachCardInGame(c -> {
            if (c.equals(copy)) {
                return true; // the pass reads the copy's statics in its place (judged above)
            }
            if (!c.getStaticCommandList().isEmpty()) {
                verdict[0] = true;
                verdict[1] = true;
                return false;
            }
            scan(c.getStaticAbilities(), copy, preList, verdict, allowHarmless);
            if (!verdict[1]) {
                scan(c.getHiddenStaticAbilities(), copy, preList, verdict, allowHarmless);
            }
            return !verdict[1];
        }, true);
        if (!verdict[0]) {
            return false;
        }
        if (allowHarmless && !verdict[1] && !hasNonIntrinsicSpellKeyword(copy)) {
            return false;
        }
        return true;
    }

    private static void scan(final Iterable<StaticAbility> statics, final Card copy, final CardCollectionView preList,
            final boolean[] verdict, final boolean allowHarmless) {
        for (final StaticAbility st : statics) {
            if (!st.checkMode(StaticAbilityMode.Continuous) || !st.zonesCheck()) {
                continue;
            }
            if (st.isCharacteristicDefining()) {
                continue; // affects its own host only, and the host is never the copy here
            }
            if (!st.hasParam("AffectedDefined")) {
                // getAffectedCards adds the pre-list filtered by the affected zone (Battlefield by default); the game's own
                // zones hold the real card, never the copy
                final List<ZoneType> zones = st.hasParam("AffectedZone")
                        ? ZoneType.listValueOf(st.getParam("AffectedZone"))
                        : Collections.singletonList(ZoneType.Battlefield);
                if (!CardPredicates.inZone(zones).test(copy)) {
                    continue;
                }
            }
            if (!reaches(st, copy, preList)) {
                continue;
            }
            verdict[0] = true;
            if (!allowHarmless || !isInertKeywordGrant(st)) {
                verdict[1] = true;
                return;
            }
        }
    }

    private static boolean reaches(final StaticAbility st, final Card copy, final CardCollectionView preList) {
        for (final Card affected : StaticAbilityContinuous.getAffectedCards(st, preList)) {
            if (affected == copy) {
                return true;
            }
        }
        return false;
    }

    private static boolean isInertKeywordGrant(final StaticAbility st) {
        if (!st.hasParam("AddKeyword")) {
            return false;
        }
        for (final String param : st.getMapParams().keySet()) {
            if (!INERT_PARAMS.contains(param)) {
                return false;
            }
        }
        for (final String kw : st.getParam("AddKeyword").split(" & ")) {
            if (!INERT_KEYWORDS.contains(kw.split(":")[0].trim())) {
                return false;
            }
        }
        return true;
    }

    private static boolean copyHasLiveStatics(final Card copy) {
        if (!copy.getStaticCommandList().isEmpty()) {
            return true;
        }
        for (final StaticAbility st : copy.getHiddenStaticAbilities()) {
            if (st.checkMode(StaticAbilityMode.Continuous)) {
                return true;
            }
        }
        for (final StaticAbility st : copy.getStaticAbilities()) {
            if (st.checkMode(StaticAbilityMode.Continuous)
                    && (st.isCharacteristicDefining() || st.hasParam("EffectZone") || copy.isInPlay())) {
                return true;
            }
        }
        return false;
    }

    /** The condition under which the caller's keyword loop adds an alternative cost to the result. */
    private static boolean hasNonIntrinsicSpellKeyword(final Card copy) {
        for (final KeywordInterface inst : copy.getUnhiddenKeywords()) {
            for (final SpellAbility iSa : inst.getAbilities()) {
                if (iSa.isSpell() && !iSa.isIntrinsic()) {
                    return true;
                }
            }
        }
        return false;
    }
}
