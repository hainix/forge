package forge.game;

import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import com.google.common.collect.ForwardingTable;
import com.google.common.collect.HashBasedTable;
import com.google.common.collect.HashMultiset;
import com.google.common.collect.Multiset;
import com.google.common.collect.Multisets;
import com.google.common.collect.Table;

import forge.game.ability.AbilityKey;
import forge.game.card.Card;
import forge.game.card.CounterType;
import forge.game.player.Player;
import forge.game.replacement.ReplacementType;
import forge.game.spellability.AbilityStatic;
import forge.game.spellability.SpellAbility;
import forge.game.trigger.TriggerType;
import forge.game.zone.ZoneType;

public class GameEntityCounterTable extends ForwardingTable<Optional<Player>, GameEntity, Multiset<CounterType>> {

    private Table<Optional<Player>, GameEntity, Multiset<CounterType>> dataMap = HashBasedTable.create();

    public GameEntityCounterTable() {
    }

    public GameEntityCounterTable(Table<Optional<Player>, GameEntity, Multiset<CounterType>> counterTable) {
        putAll(counterTable);
    }

    /*
     * (non-Javadoc)
     * @see com.google.common.collect.ForwardingTable#delegate()
     */
    @Override
    protected Table<Optional<Player>, GameEntity, Multiset<CounterType>> delegate() {
        return dataMap;
    }

    public int put(Player putter, GameEntity object, CounterType type, int value) {
        Optional<Player> o = Optional.ofNullable(putter);
        Multiset<CounterType> map = get(o, object);
        if (map == null) {
            map = HashMultiset.create();
            put(o, object, map);
        }
        if (value > 0) {
            // moxgate 0141: Guava's Multiset.add throws IllegalArgumentException past Integer.MAX_VALUE; counters saturate there (0040)
            final int old = map.count(type);
            map.add(type, Math.min(value, Integer.MAX_VALUE - old));
            return old;
        }
        return map.remove(type, -value);
    }

    public int get(Player putter, GameEntity object, CounterType type) {
        Optional<Player> o = Optional.ofNullable(putter);
        Multiset<CounterType> map = get(o, object);
        if (map == null) {
            return 0;
        }
        return map.count(type);
    }

    public int totalValues() {
        // moxgate 0141: saturating (two entries at the int ceiling summed to a negative total)
        return (int) Math.min(Integer.MAX_VALUE, values().stream().mapToLong(Multiset::size).sum());
    }

    /*
     * returns the counters that can still be removed from game entity
     */
    public Multiset<CounterType> filterToRemove(GameEntity ge) {
        if (!containsColumn(ge)) {
            return HashMultiset.create(ge.getCounters());
        }
        Multiset<CounterType> alreadyRemoved = column(ge).get(Optional.<Player>empty());
        return HashMultiset.create(Multisets.difference(ge.getCounters(), alreadyRemoved));
    }

    public Map<GameEntity, Integer> filterTable(CounterType type, String valid, String validSource, Card host, CardTraitBase sa) {
        Map<GameEntity, Integer> result = columnMap().entrySet().stream().filter(gm -> gm.getKey().isValid(valid, host.getController(), host, sa))
            .collect(Collectors.groupingBy(gm -> gm.getKey(),
                            // moxgate 0141: summed as long and saturated (two entries at the int ceiling wrapped negative)
                            Collectors.collectingAndThen(Collectors.summingLong(gm -> gm.getValue().entrySet().stream().
                                    filter(e -> validSource == null || (e.getKey().isPresent() && e.getKey().get().isValid(validSource, host.getController(), host, sa))).
                                    mapToLong(e -> type == null ? e.getValue().size() : e.getValue().count(type)).sum()),
                                    sum -> (int) Math.min(Integer.MAX_VALUE, sum))));
        // entities that only received counters of other types must not count as matches
        result.values().removeIf(v -> v == 0);
        return result;
    }

    public void triggerCountersPutAll(final Game game) {
        if (isEmpty()) {
            return;
        }
        for (Cell<Optional<Player>, GameEntity, Multiset<CounterType>> c : cellSet()) {
            if (c.getValue().isEmpty()) {
                continue;
            }
            final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
            runParams.put(AbilityKey.Source, c.getRowKey().get());
            runParams.put(AbilityKey.Object, c.getColumnKey());
            runParams.put(AbilityKey.CounterMap, c.getValue());
            game.getTriggerHandler().runTrigger(TriggerType.CounterPlayerAddedAll, runParams, false);
        }
        final Map<AbilityKey, Object> runParams = AbilityKey.newMap();
        runParams.put(AbilityKey.Objects, this);
        game.getTriggerHandler().runTrigger(TriggerType.CounterAddedAll, runParams, false);
    }

    public void replaceCounterEffect(final Game game, final SpellAbility cause) {
        replaceCounterEffect(game, cause, cause != null && !(cause instanceof AbilityStatic), false, null);
    }
    @SuppressWarnings("unchecked")
    public boolean replaceCounterEffect(final Game game, final SpellAbility cause, final boolean effect, final boolean etb, Map<AbilityKey, Object> params) {
        if (isEmpty()) {
            return false;
        }
        GameEntityCounterTable result = new GameEntityCounterTable();
        for (Map.Entry<GameEntity, Map<Optional<Player>, Multiset<CounterType>>> gm : columnMap().entrySet()) {
            // moxgate patch 0004: cooperative kill chokepoint, same idiom as patch 0004's
            // GameAction.checkStateEffects / CardLists.filter. Patch 0040 saturates counter
            // addition at Integer.MAX_VALUE instead of letting it wrap negative and crash the
            // worker (br-20260830-counter-overflow-crash) -- but a saturated stacked-doubler
            // board (five "twice that many counters" replacements compounding across many
            // affected permanents) now drives THIS loop, and every AddCounter replacement /
            // CounterTypeAddedAll trigger it fires, through a very large amount of bookkeeping
            // with no point anything can observe Thread.interrupt. Before this check the
            // pre-0040 crash's replacement was a multi-minute CPU-pegged stall that a
            // dispose/concede/watchdog interrupt could not touch -- worse for the player than
            // the crash it replaced, since the session looked frozen instead of failing loud.
            // See patch 0004's header for why an Error, not a bound on the loop: a cap on
            // iteration count changes game rules (how many entities/replacements get applied);
            // an interrupt chokepoint changes nothing about a legal run and only matters to one
            // that has already been cancelled.
            if (Thread.currentThread().isInterrupted()) {
                throw new forge.game.InterruptedGameLoopError();
            }
            Map<Optional<Player>, Multiset<CounterType>> values = gm.getValue();

            // ETB Counters are already handled in the Move Event
            if (!etb) {
                final Map<AbilityKey, Object> repParams = AbilityKey.mapFromAffected(gm.getKey());
                repParams.put(AbilityKey.Cause, cause);
                repParams.put(AbilityKey.EffectOnly, effect);
                repParams.put(AbilityKey.CounterMap, values);
                if (params != null) {
                    repParams.putAll(params);
                }

                switch (game.getReplacementHandler().run(ReplacementType.AddCounter, repParams)) {
                case NotReplaced:
                    break;
                case Updated:
                    values = (Map<Optional<Player>, Multiset<CounterType>>) repParams.get(AbilityKey.CounterMap);
                    break;
                default:
                    continue;
                }
            }

            Map<AbilityKey, Object> runParams = AbilityKey.newMap();
            runParams.put(AbilityKey.Cause, cause);
            if (etb) {
                runParams.put(AbilityKey.Destination, ZoneType.Battlefield);
            }
            if (params != null) {
                runParams.putAll(params);
            }

            boolean firstTime = gm.getKey() instanceof Card c && game.getCounterAddedThisTurn(null, c) == 0;

            // Apply counter after replacement effect
            for (Map.Entry<Optional<Player>, Multiset<CounterType>> e : values.entrySet()) {
                boolean remember = cause != null && cause.hasParam("RememberPut");
                for (Multiset.Entry<CounterType> ec : e.getValue().entrySet()) {
                    int value = ec.getCount();
                    if (cause != null && cause.hasParam("MaxFromEffect")) {
                        value = Math.min(value, Integer.parseInt(cause.getParam("MaxFromEffect")) - gm.getKey().getCounters(ec.getElement()));
                    }
                    gm.getKey().addCounterInternal(ec.getElement(), value, e.getKey().orElse(null), true, result, runParams);
                    if (remember && value > 0) {
                        cause.getHostCard().addRemembered(gm.getKey());
                    }
                }
            }

            if (result.containsColumn(gm.getKey())) {
                runParams = AbilityKey.newMap();
                runParams.put(AbilityKey.Object, gm.getKey());
                runParams.put(AbilityKey.FirstTime, firstTime);
                game.getTriggerHandler().runTrigger(TriggerType.CounterTypeAddedAll, runParams, false);
            }
        }

        int totalAdded = totalValues();
        if (totalAdded > 0 && cause != null && cause.hasParam("RememberAmount")) {
            cause.getHostCard().addRemembered(totalAdded);
        }

        result.triggerCountersPutAll(game);
        return !result.isEmpty();
    }
}
