package forge.game;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import forge.game.card.Card;
import forge.game.staticability.StaticAbility;

/**
 * Moxgate (patch 0080, Forge Truth E2): WHY the engine said no, captured at the engine's own
 * decision point. A host opens a sink around one probe ({@code try (Sink s = RefusalReasonSink.open())
 * { ...engine predicate... }}); every refusing branch the engine passes through records a
 * structured {@link Reason} just before it returns false. With no sink open on the calling thread
 * every method here is a null check and the engine behaves exactly as stock (the refusing branch
 * still returns false, nothing is recorded, nothing is allocated).
 *
 * <p>Reasons arrive in the order the engine decided them, so {@link Sink#first()} is the branch
 * that actually stopped the probe. A predicate that evaluates an unrelated sub-question whose
 * "false" is not a refusal of the probe (the lure test inside {@code CombatUtil.canBlock}) wraps it
 * in {@link #mute()} / {@link #unmute()}.</p>
 *
 * <p>{@link #exhaustive()} is for the "which statics prohibit this" question: a sink opened with
 * {@code exhaustive=true} makes the can't-be-cast / can't-be-activated / can't-play-land scans keep
 * going after the first match, recording every matching static. The boolean the scan returns does
 * not change.</p>
 */
public final class RefusalReasonSink {

    private RefusalReasonSink() { }

    /** One refusal: a stable {@code code}, the card that caused it, the static ability if one did. */
    public static final class Reason {
        public final String code;
        /** Card id of the responsible card (the static's host, or the card the rule is about); -1 if none. */
        public final int sourceCardId;
        /** {@link StaticAbility#getId()} when a static ability refused; -1 otherwise. */
        public final int staticId;
        public final Map<String, String> params;
        /** True for a FACT the engine computed on the way (a block-count floor, Menace), not a refusal. */
        public final boolean info;

        Reason(final String code, final int sourceCardId, final int staticId, final Map<String, String> params,
               final boolean info) {
            this.code = code;
            this.sourceCardId = sourceCardId;
            this.staticId = staticId;
            this.params = params;
            this.info = info;
        }

        public String param(final String key) {
            return params.get(key);
        }

        @Override
        public String toString() {
            return code + "{card=" + sourceCardId + ", static=" + staticId + ", " + params + "}";
        }
    }

    /** The open scope: collects reasons until closed. */
    public static final class Sink implements AutoCloseable {
        private final Sink previous;
        private final boolean exhaustive;
        private final List<Reason> reasons = new ArrayList<>();
        private int muted;

        private Sink(final Sink previous, final boolean exhaustive) {
            this.previous = previous;
            this.exhaustive = exhaustive;
        }

        /** The refusal that stopped the probe (the first refusing branch the engine took), or null. */
        public Reason first() {
            for (final Reason r : reasons) {
                if (!r.info) {
                    return r;
                }
            }
            return null;
        }

        /** The facts ({@link Reason#info}) recorded with this code, in order. */
        public List<Reason> facts(final String code) {
            final List<Reason> out = new ArrayList<>();
            for (final Reason r : reasons) {
                if (r.info && r.code.equals(code)) {
                    out.add(r);
                }
            }
            return out;
        }

        public List<Reason> all() {
            return Collections.unmodifiableList(reasons);
        }

        public void clear() {
            reasons.clear();
        }

        @Override
        public void close() {
            CURRENT.set(previous);
        }
    }

    private static final ThreadLocal<Sink> CURRENT = new ThreadLocal<>();

    /** Opens a sink on this thread; close it (try-with-resources) to restore the previous one. */
    public static Sink open() {
        return open(false);
    }

    public static Sink open(final boolean exhaustive) {
        final Sink s = new Sink(CURRENT.get(), exhaustive);
        CURRENT.set(s);
        return s;
    }

    public static boolean active() {
        final Sink s = CURRENT.get();
        return s != null && s.muted == 0;
    }

    /** True when the open sink wants every matching static, not just the first. */
    public static boolean exhaustive() {
        final Sink s = CURRENT.get();
        return s != null && s.exhaustive;
    }

    /** Suspends recording (nested sub-questions whose "false" is not a refusal of the probe). */
    public static void mute() {
        final Sink s = CURRENT.get();
        if (s != null) {
            s.muted++;
        }
    }

    public static void unmute() {
        final Sink s = CURRENT.get();
        if (s != null && s.muted > 0) {
            s.muted--;
        }
    }

    /** Records a refusal and returns false, so a branch reads {@code return RefusalReasonSink.no(...)}. */
    public static boolean no(final String code, final Card source) {
        if (active()) {
            note(code, source, null);
        }
        return false;
    }

    public static boolean no(final String code, final Card source, final String key, final String value) {
        if (active()) {
            note(code, source, null, key, value);
        }
        return false;
    }

    public static boolean no(final String code, final StaticAbility st) {
        if (active()) {
            note(code, st.getHostCard(), st);
        }
        return false;
    }

    public static boolean no(final String code, final StaticAbility st, final String key, final String value) {
        if (active()) {
            note(code, st.getHostCard(), st, key, value);
        }
        return false;
    }

    /** Records a refusal even inside {@link #mute()} (the outer predicate's own verdict). Returns false. */
    public static boolean forceNo(final String code, final Card source, final String... kv) {
        add(false, code, source, null, true, kv);
        return false;
    }

    /** The number of reasons recorded so far (0 when no sink is open); pair with {@link #noSince}. */
    public static int mark() {
        final Sink s = CURRENT.get();
        return s == null ? 0 : s.reasons.size();
    }

    /** Records only if nothing more specific was recorded since {@code mark}; returns false. */
    public static boolean noSince(final int mark, final String code, final Card source, final String key,
                                  final String value) {
        final Sink s = CURRENT.get();
        if (s != null && s.muted == 0 && s.reasons.size() == mark) {
            note(code, source, null, key, value);
        }
        return false;
    }

    /** Records without returning (for scans that go on after a match). */
    public static void note(final String code, final Card source, final StaticAbility st, final String... kv) {
        add(false, code, source, st, kv);
    }

    /** Records a fact that is not a refusal (never returned by {@link Sink#first()}). */
    public static void info(final String code, final Card source, final StaticAbility st, final String... kv) {
        add(true, code, source, st, kv);
    }

    private static void add(final boolean info, final String code, final Card source, final StaticAbility st,
                            final String... kv) {
        add(info, code, source, st, false, kv);
    }

    private static void add(final boolean info, final String code, final Card source, final StaticAbility st,
                            final boolean ignoreMute, final String... kv) {
        final Sink s = CURRENT.get();
        if (s == null || (s.muted > 0 && !ignoreMute)) {
            return;
        }
        Map<String, String> params = Collections.emptyMap();
        final String description = st == null ? null : st.getParam("Description");
        if ((kv != null && kv.length > 1) || description != null) {
            params = new LinkedHashMap<>();
            if (kv != null) {
                for (int i = 0; i + 1 < kv.length; i += 2) {
                    params.put(kv[i], kv[i + 1]);
                }
            }
            // the printed rules text of the static (public: it is on the card)
            if (description != null) {
                params.put("description", description);
            }
        }
        s.reasons.add(new Reason(code, source == null ? -1 : source.getId(), st == null ? -1 : st.getId(), params,
                info));
    }
}
