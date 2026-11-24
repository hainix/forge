package forge.game;

import java.io.Serializable;

import forge.game.card.CardView;
import forge.game.event.GameEvent;
import forge.game.event.GameEventAddLog;
import forge.game.event.GameEventAttackersDeclared;
import forge.game.event.GameEventBlockersDeclared;
import forge.game.event.GameEventCardChangeZone;
import forge.game.event.GameEventCardDamaged;
import forge.game.event.GameEventCardForetold;
import forge.game.event.GameEventCardModeChosen;
import forge.game.event.GameEventCardPlotted;
import forge.game.event.GameEventLandPlayed;
import forge.game.event.GameEventMulligan;
import forge.game.event.GameEventPlayerControl;
import forge.game.event.GameEventPlayerDamaged;
import forge.game.event.GameEventPlayerLivesChanged;
import forge.game.event.GameEventPlayerPoisoned;
import forge.game.event.GameEventPlayerRadiation;
import forge.game.event.GameEventScry;
import forge.game.event.GameEventSpellAbilityCast;
import forge.game.event.GameEventSpellResolved;
import forge.game.event.GameEventSurveil;
import forge.game.event.GameEventTurnBegan;
import forge.game.event.ZoneChangeCause;
import forge.game.player.PlayerView;

// moxgate patch 0027: the record additionally retains the originating GameEvent's
// identity (eventType = the event's simple class name) and, for lives-changed
// events, the subject player + both totals. Upstream discards these the moment the
// formatter renders the message, which forces every downstream consumer (forge-host
// redaction, the web client's log adapter) to regex-parse the rendered English to
// recover structure. Meta is null for entries created outside the formatter's
// dispatch point (direct GameLog.add calls) — consumers must treat it as optional.
// Forge Truth E4: the entry also carries {@link EventFacts} — the typed event itself plus its
// flat facts (amount, destination zone, mode) and, for the rows the engine
// writes to explain a thing that did or did not happen, the explanatory facts — so a consumer
// reads them off the entry instead of pairing it with its event by bus order.
public record GameLogEntry(GameLogEntryType type, String message, CardView sourceCard,
        String eventType, PlayerView subjectPlayer, Integer lifeBefore, Integer lifeAfter,
        EventFacts facts)
        implements Serializable {
    public GameLogEntry(final GameLogEntryType type, final String message, final CardView sourceCard,
            final String eventType, final PlayerView subjectPlayer, final Integer lifeBefore,
            final Integer lifeAfter) {
        this(type, message, sourceCard, eventType, subjectPlayer, lifeBefore, lifeAfter, null);
    }

    public GameLogEntry(final GameLogEntryType type, final String message) {
        this(type, message, null);
    }

    public GameLogEntry(final GameLogEntryType type, final String message, final CardView sourceCard) {
        this(type, message, sourceCard, null, null, null, null, null);
    }

    /** A copy stamped with {@code ev}'s identity; first-writer-wins (an already-
     *  stamped entry is returned unchanged), null-safe. moxgate patch 0027. */
    public GameLogEntry withEvent(final GameEvent ev) {
        if (ev == null || eventType != null) {
            return this;
        }
        final EventFacts facts = factsOf(ev);
        if (ev instanceof GameEventPlayerLivesChanged lc) {
            return new GameLogEntry(type, message, sourceCard,
                    "GameEventPlayerLivesChanged", lc.player(), lc.oldLives(), lc.newLives(), facts);
        }
        return new GameLogEntry(type, message, sourceCard, ev.getClass().getSimpleName(), null, null, null, facts);
    }

    /** The player the engine says acted, or null: the subject of the row's sentence (patch 0027,
     *  Forge Truth). Null for a row whose event names no player and whose emit site did not say. */
    public PlayerView actor() {
        return facts == null ? null : facts.actor();
    }

    /** {@link #actor()}'s game id, or null. */
    public Integer actorId() {
        final PlayerView who = actor();
        return who == null ? null : who.getId();
    }

    /** The facts {@code ev} carries: its own explanatory facts when it is an AddLog that has them
     *  (bound to the event), else the flat facts every event gets. moxgate patch 0027 (E4). */
    private static EventFacts factsOf(final GameEvent ev) {
        if (ev instanceof GameEventAddLog al && al.facts() != null) {
            return al.facts().forEvent(ev);
        }
        final EventFacts f = EventFacts.flat(ev);
        f.actor(actorOf(ev));
        if (ev instanceof GameEventCardChangeZone cz) {
            f.zoneTo(cz.to() == null || cz.to().zoneType() == null ? null : cz.to().zoneType().name());
            if (cz.cause().kind() != ZoneChangeCause.Kind.OTHER) {
                f.mode(cz.cause().kind().name());
                f.rule(cz.cause().rule());
                f.cause(cz.cause().source());
            }
        } else if (ev instanceof GameEventPlayerDamaged d) {
            f.amount(d.amount());
            f.mode(d.infect() ? "infect" : d.combat() ? "combat" : "noncombat");
        } else if (ev instanceof GameEventCardDamaged d) {
            f.amount(d.amount());
            f.mode(d.combat() ? "combat" : "noncombat");
        } else if (ev instanceof GameEventSpellAbilityCast c) {
            f.modes(c.modes());
            f.targets(c.targets());
        } else if (ev instanceof GameEventSpellResolved r) {
            f.mode(r.hasFizzled() ? "fizzled" : "resolved");
            f.animated(r.animated());
        } else if (ev instanceof GameEventCardModeChosen mc) {
            f.mode(mc.mode());
        } else if (ev instanceof GameEventScry s) {
            f.amount(s.toTop() + s.toBottom());
        } else if (ev instanceof GameEventSurveil s) {
            f.amount(s.toLibrary() + s.toGraveyard());
        }
        return f;
    }

    /** The acting player of an event that names one (the subject of its sentence), else null. */
    private static PlayerView actorOf(final GameEvent ev) {
        if (ev instanceof GameEventSpellAbilityCast c) {
            return c.si() == null ? null : c.si().getActivatingPlayer();
        } else if (ev instanceof GameEventAttackersDeclared a) {
            return a.player();
        } else if (ev instanceof GameEventBlockersDeclared b) {
            return b.defendingPlayer();
        } else if (ev instanceof GameEventScry s) {
            return s.player();
        } else if (ev instanceof GameEventSurveil s) {
            return s.player();
        } else if (ev instanceof GameEventTurnBegan t) {
            return t.turnOwner();
        } else if (ev instanceof GameEventMulligan m) {
            return m.player();
        } else if (ev instanceof GameEventLandPlayed lp) {
            return lp.player();
        } else if (ev instanceof GameEventCardModeChosen mc) {
            return mc.player();
        } else if (ev instanceof GameEventPlayerControl pc) {
            return pc.player();
        } else if (ev instanceof GameEventPlayerPoisoned p) {
            return p.receiver();
        } else if (ev instanceof GameEventPlayerRadiation r) {
            return r.receiver();
        } else if (ev instanceof GameEventCardForetold f) {
            return f.activatingPlayer();
        } else if (ev instanceof GameEventCardPlotted pl) {
            return pl.activatingPlayer();
        } else if (ev instanceof GameEventCardChangeZone cz && cz.card() != null && cz.to() != null
                && cz.to().zoneType() == forge.game.zone.ZoneType.Ante
                && (cz.from() == null || cz.from().zoneType() != forge.game.zone.ZoneType.Ante)) {
            return cz.card().getOwner();
        }
        return null;
    }

    @Override
    public String toString() {
        return type.getCaption() + ": " + message;
    }
}
