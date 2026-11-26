/*
 * Forge: Play Magic: the Gathering.
 * Copyright (C) 2011  Forge Team
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 * 
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 * 
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <http://www.gnu.org/licenses/>.
 */
package forge.game;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;
import java.util.Observable;
import java.util.Set;

/**
 * <p>
 * GameLog class.
 * 
 * @author Forge
 * @version $Id: GameLog.java 12297 2011-11-28 19:56:47Z slapshot5 $
 */
public class GameLog extends Observable implements Serializable {
    private static final long serialVersionUID = 6465283802022948827L;

    /**
     * moxgate 0114: rows one game's log keeps. The log used to keep every row of a game for good, and each row's
     * {@link EventFacts} holds the typed GameEvent (with its views): a loop run writes a row per pass (2026-11-26 r1, a game
     * held 515,440 Card objects). Past this many rows the OLDEST are dropped. Every index this class hands out or takes
     * ({@link #size()}, {@link #entriesSince(int)}, {@link #truncateTo(int)}) stays ABSOLUTE (rows ever written, counted from
     * the first), so a reader's cursor, or an undo mark, taken before rows were dropped still means the same row;
     * {@link #firstIndex()} is the absolute index of the oldest row still kept.
     */
    public static final int MAX_ROWS = 5000;

    /** The kept rows: chronological while under {@link #MAX_ROWS}, then a ring whose oldest row is at {@link #head}. */
    private final List<GameLogEntry> log = new ArrayList<>();
    /** Index into {@link #log} of the oldest kept row (0 until the ring is full). */
    private int head;
    /** Rows dropped off the front so far: the absolute index of the oldest kept row. */
    private int dropped;

    private final transient GameLogFormatter formatter = new GameLogFormatter(this);
    private long matchStartMillis = -1;

    public void markMatchStartIfNeeded() {
        if (matchStartMillis < 0) {
            matchStartMillis = System.currentTimeMillis();
        }
    }

    public long getMatchStartMillis() {
        return matchStartMillis;
    }

    /** Logging level:
     * 0 - Turn
     * 2 - Stack items
     * 3 - Poison Counters
     * 4 - Mana abilities
     * 6 - All Phase information
     */

    public GameLog() {
    }

    public void add(final GameLogEntryType type, final String message) {
        add(new GameLogEntry(type, message));
    }

    void add(GameLogEntry entry) {
        synchronized (log) {
            if (log.size() < MAX_ROWS) {
                log.add(entry);
            } else {
                log.set(head, entry);   // the ring is full: the new row takes the oldest row's place
                head = (head + 1) % MAX_ROWS;
                dropped++;
            }
        }
        this.setChanged();
        this.notifyObservers();
    }

    /** The kept row at chronological position {@code i} (0 = oldest kept). Caller holds the lock. */
    private GameLogEntry kept(final int i) {
        return log.get((head + i) % log.size());
    }

    private List<GameLogEntry> snapshot() {
        synchronized (log) {
            final int n = log.size();
            final List<GameLogEntry> out = new ArrayList<>(n);
            for (int i = 0; i < n; i++) {
                out.add(kept(i));
            }
            return out;
        }
    }

    /** Rows ever written (absolute, includes the ones dropped past {@link #MAX_ROWS}): the next row's absolute index. */
    public int size() {
        synchronized (log) {
            return dropped + log.size();
        }
    }

    /** Rows currently kept (at most {@link #MAX_ROWS}). */
    public int retainedSize() {
        synchronized (log) {
            return log.size();
        }
    }

    /** The absolute index of the oldest row still kept (0 until a row has been dropped). */
    public int firstIndex() {
        synchronized (log) {
            return dropped;
        }
    }

    /**
     * Undo support: drops every entry added after the log had {@code size} entries (an absolute count, as {@link #size()}
     * returned it). A mark older than the oldest kept row empties the kept rows: the dropped ones cannot come back.
     */
    public void truncateTo(final int size) {
        synchronized (log) {
            if (size < 0 || size >= dropped + log.size()) {
                return;
            }
            final int keep = Math.max(0, size - dropped);
            final List<GameLogEntry> rows = new ArrayList<>(keep);
            for (int i = 0; i < keep; i++) {
                rows.add(kept(i));
            }
            log.clear();
            log.addAll(rows);
            head = 0;
        }
        this.setChanged();
        this.notifyObservers();
    }

    /**
     * moxgate 0114 (perf): the entries at raw index {@code rawIndex} and after, CHRONOLOGICAL (oldest first), as a copy. O(returned)
     * where {@link #getAllEntries} / {@link #getLogEntriesForTypes} are O(whole log) per call. {@code rawIndex} is ABSOLUTE (see
     * {@link #MAX_ROWS}); an index at or past the end returns an empty list, one before the oldest kept row (or negative)
     * reads from the oldest kept row.
     */
    public List<GameLogEntry> entriesSince(final int rawIndex) {
        // moxgate 0114: under the log lock, like upstream 2.0.16's snapshot()/size()/truncateTo (undo can shrink the log)
        synchronized (log) {
            final int n = log.size();
            final int from = Math.max(0, rawIndex - dropped);
            final List<GameLogEntry> result = new ArrayList<>(Math.max(0, n - from));
            for (int i = from; i < n; i++) {
                result.add(kept(i));
            }
            return result;
        }
    }

    /** All entries in chronological (insertion) order — note {@link #getLogEntries} returns newest-first. */
    public List<GameLogEntry> getAllEntries() {
        return snapshot();
    }

    /**
     * Gets the log entries below a certain level as a list.
     *
     * @param logLevel the log level
     * @return the log text
     */
    public List<GameLogEntry> getLogEntries(final GameLogEntryType logLevel) { // null to fetch all
        final List<GameLogEntry> all = snapshot();
        final List<GameLogEntry> result = new ArrayList<>();
    
        for (int i = all.size() - 1; i >= 0; i--) {
            GameLogEntry le = all.get(i);
            if (logLevel == null || le.type().compareTo(logLevel) <= 0) {
                result.add(le);
            }
        }
        return result;
    }

    public List<GameLogEntry> getLogEntriesForVerbosity(final GameLogVerbosity verbosity) {
        return getLogEntriesForTypes(verbosity.getIncludedTypes());
    }

    public List<GameLogEntry> getLogEntriesForTypes(final Set<GameLogEntryType> types) {
        final List<GameLogEntry> all = snapshot();
        final List<GameLogEntry> result = new ArrayList<>();
        for (int i = all.size() - 1; i >= 0; i--) {
            GameLogEntry le = all.get(i);
            if (types.contains(le.type())) {
                result.add(le);
            }
        }
        return result;
    }

    public List<GameLogEntry> getLogEntriesExact(final GameLogEntryType logLevel) { // null to fetch all
        final List<GameLogEntry> all = snapshot();
        final List<GameLogEntry> result = new ArrayList<>();
    
        for (int i = all.size() - 1; i >= 0; i--) {
            GameLogEntry le = all.get(i);
            if (logLevel == null || le.type().compareTo(logLevel) == 0) {
                result.add(le);
            }
        }
        return result;
    }

    public GameLogFormatter getEventVisitor() {
        return formatter;
    }
}
