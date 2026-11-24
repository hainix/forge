package forge.game;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;

import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.player.PlayerView;

/**
 * moxgate patch 0027 (Forge Truth E4): the identity and parameters of the event that produced a
 * {@link GameLogEntry}, kept as DATA so a consumer reads facts off the entry instead of pairing
 * the entry with its event by bus order or recovering structure from the rendered sentence.
 *
 * <p>Two layers. The flat facts every event gets ({@link #eventClass}, {@link #sourceCardId},
 * {@link #affectedIds}, {@link #amount}, {@link #zoneFrom}/{@link #zoneTo}, {@link #mode}) are
 * filled by {@link GameLogEntry#withEvent}. The explanatory facts ({@link #kind} plus the cards,
 * player, and numbers the row is about) are filled by the engine code that KNOWS them at the
 * moment something did (or did not) happen, and ride on a {@code GameEventAddLog}: a trigger a
 * static ability switched off, a trigger with no legal target, a counterspell, a damage
 * prevention, a capped token, a milled library. Same rules, same sentences; only the facts are
 * new.</p>
 *
 * <p>Built once with the fluent setters, then read-only by convention. {@link #event} is the typed
 * event object itself for in-JVM readers; it is transient and never serialized.</p>
 */
public final class EventFacts implements Serializable {
    private static final long serialVersionUID = 1L;

    private transient GameEvent event;
    private String kind;
    private Integer amount;
    private Integer limit;
    private String zoneTo;
    private String mode;
    private CardView object;
    private CardView cause;
    private PlayerView player;
    private List<CardView> cards = Collections.emptyList();
    private List<String> cardTokens = Collections.emptyList();
    private String variant;
    private String outcome;
    private String causeText;
    private String rule;
    private String text;
    private String objectName;
    private boolean quiet;
    private PlayerView actor;
    private List<String> modes = Collections.emptyList();
    private List<Target> targets = Collections.emptyList();
    private Animated animated;

    private EventFacts() {
    }

    /** Facts for an explanatory row of the given kind ({@code suppressed}, {@code noTarget},
     *  {@code countered}, {@code prevented}, {@code replaced}, {@code capped}, {@code mill}, ...). */
    public static EventFacts of(final String kind) {
        final EventFacts f = new EventFacts();
        f.kind = kind;
        return f;
    }

    /** Facts that only name the player the row is about (the sentence's subject), for a direct log
     *  row that has no event fields of its own ("X keeps 7 cards", "X picked Y."): no {@code kind},
     *  so a consumer does not take it for an explanatory row. */
    public static EventFacts byActor(final PlayerView who) {
        return new EventFacts().actor(who);
    }

    /** A copy bound to {@code ev}: carries its class name and (transiently) the event itself. */
    public EventFacts forEvent(final GameEvent ev) {
        final EventFacts f = copy();
        f.event = ev;
        return f;
    }

    private EventFacts copy() {
        final EventFacts f = new EventFacts();
        f.event = event;
        f.kind = kind;
        f.amount = amount;
        f.limit = limit;
        f.zoneTo = zoneTo;
        f.mode = mode;
        f.object = object;
        f.cause = cause;
        f.player = player;
        f.cards = cards;
        f.cardTokens = cardTokens;
        f.variant = variant;
        f.outcome = outcome;
        f.causeText = causeText;
        f.rule = rule;
        f.text = text;
        f.objectName = objectName;
        f.quiet = quiet;
        f.actor = actor;
        f.modes = modes;
        f.targets = targets;
        f.animated = animated;
        return f;
    }

    /** Flat facts only (no explanatory kind), for an event that had none of its own. */
    static EventFacts flat(final GameEvent ev) {
        return new EventFacts().forEvent(ev);
    }

    // ── Fluent setters (build once) ─────────────────────────────────────────────────

    public EventFacts amount(final Integer n) {
        amount = n;
        return this;
    }

    public EventFacts limit(final Integer n) {
        limit = n;
        return this;
    }

    public EventFacts zoneTo(final String to) {
        zoneTo = to;
        return this;
    }

    public EventFacts mode(final String m) {
        mode = m;
        return this;
    }

    /** The card the row is about (the spell, the trigger's source, the permanent). */
    public EventFacts object(final CardView v) {
        object = v;
        return this;
    }

    /** What caused it (the suppressing static's card, the counterspell, the preventing card). */
    public EventFacts cause(final CardView v) {
        cause = v;
        return this;
    }

    /** The player the row belongs to (the object's controller, the searcher, the capped player). */
    public EventFacts player(final PlayerView v) {
        player = v;
        return this;
    }

    public EventFacts cards(final Collection<CardView> v) {
        cards = v == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(v));
        return this;
    }

    /** The engine's own rendering of each of {@link #cards()} inside the row's sentence, in order,
     *  so a seat that may not see a card can have exactly that token scrubbed from the English. */
    public EventFacts cardTokens(final Collection<String> v) {
        cardTokens = v == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(v));
        return this;
    }

    public EventFacts variant(final String v) {
        variant = v;
        return this;
    }

    public EventFacts outcome(final String v) {
        outcome = v;
        return this;
    }

    public EventFacts causeText(final String v) {
        causeText = v;
        return this;
    }

    public EventFacts rule(final String v) {
        rule = v;
        return this;
    }

    public EventFacts text(final String v) {
        text = v;
        return this;
    }

    public EventFacts objectName(final String v) {
        objectName = v;
        return this;
    }

    public EventFacts quiet(final boolean v) {
        quiet = v;
        return this;
    }

    /** The player the engine says acted (cast, declared, played, chose, received): the subject of
     *  the row's sentence. Set where the engine knows it, never recovered from the sentence. */
    public EventFacts actor(final PlayerView v) {
        actor = v;
        return this;
    }

    /** The modes chosen for a modal spell or ability, in chosen order, as their rules text. */
    public EventFacts modes(final Collection<String> v) {
        modes = v == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(v));
        return this;
    }

    /** What a spell or ability on the stack targeted, flattened across its target choices. */
    public EventFacts targets(final Collection<Target> v) {
        targets = v == null ? Collections.emptyList() : Collections.unmodifiableList(new ArrayList<>(v));
        return this;
    }

    /** What an Animate effect set on the permanents it animated, by the effect itself. */
    public EventFacts animated(final Animated v) {
        animated = v;
        return this;
    }

    /**
     * One chosen target. {@code kind} is {@code card}, {@code player}, {@code spell} or
     * {@code ability}; {@code id} is the card's or player's game id (for a spell or ability on the
     * stack, the id of its host card); {@code name} is how the cast row names it.
     */
    public record Target(String kind, int id, String name) implements Serializable {
    }

    /**
     * What an Animate effect set, taken at the moment it applied it (patch 0084, AnimateEffect):
     * the resolved base power and toughness, the core types and the other types (super- and
     * subtypes) it added, the colors, the plain keywords, the duration. {@code grantsAbilities} is
     * true when it also granted a quoted ability (an SVar keyword), which no plain list states.
     * {@code power}/{@code toughness} are null when the effect set neither.
     */
    public record Animated(List<CardView> cards, Integer power, Integer toughness, List<String> coreTypes,
                           List<String> otherTypes, List<String> colors, List<String> keywords, String duration,
                           boolean renamed, boolean removesTypes, boolean grantsAbilities) implements Serializable {
    }

    // ── Readers ─────────────────────────────────────────────────────────────────────

    /** The typed event itself; null after deserialization. */
    public GameEvent event() {
        return event;
    }

    public String kind() {
        return kind;
    }

    public Integer amount() {
        return amount;
    }

    public Integer limit() {
        return limit;
    }

    public String zoneTo() {
        return zoneTo;
    }

    public String mode() {
        return mode;
    }

    public CardView object() {
        return object;
    }

    public CardView cause() {
        return cause;
    }

    public PlayerView player() {
        return player;
    }

    public List<CardView> cards() {
        return cards;
    }

    public List<String> cardTokens() {
        return cardTokens;
    }

    public String variant() {
        return variant;
    }

    public String outcome() {
        return outcome;
    }

    public String causeText() {
        return causeText;
    }

    public String rule() {
        return rule;
    }

    public String text() {
        return text;
    }

    public String objectName() {
        return objectName;
    }

    public boolean quiet() {
        return quiet;
    }

    /** The acting player the engine named; null when the row has none. */
    public PlayerView actor() {
        return actor;
    }

    public List<String> modes() {
        return modes;
    }

    public List<Target> targets() {
        return targets;
    }

    public Animated animated() {
        return animated;
    }
}
