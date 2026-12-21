/*
 * Copyright (c) 2010-2026 Contributors to the openHAB project
 *
 * See the NOTICE file(s) distributed with this work for additional
 * information.
 *
 * This program and the accompanying materials are made available under the
 * terms of the Eclipse Public License 2.0 which is available at
 * http://www.eclipse.org/legal/epl-2.0
 *
 * SPDX-License-Identifier: EPL-2.0
 */
package org.openhab.core.items;

import java.time.Instant;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import javax.measure.Unit;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.library.items.NumberItem;
import org.openhab.core.library.items.StringItem;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;
import org.openhab.core.types.TimeSeries;
import org.openhab.core.types.UnDefType;

/**
 * Aggregates future member states. Access is confined to the owning group's ordered time series tasks.
 *
 * @author Jacob Laursen - Initial contribution
 */
@NonNullByDefault
final class GroupTimeSeries {
    private final Map<Item, NavigableMap<Instant, State>> forecasts = new IdentityHashMap<>();
    private final NavigableMap<Instant, State> published = new TreeMap<>();

    void retainMembers(Set<Item> members) {
        Set<Item> retained = Collections.newSetFromMap(new IdentityHashMap<>());
        retained.addAll(members);
        forecasts.keySet().retainAll(retained);
    }

    /**
     * Merges a series containing future entries, preserving cached values outside a replacement interval.
     * Empty and historical-only updates do not change the cache, including historical-only corrections.
     */
    void update(Item item, TimeSeries series, Instant now) {
        if (series.size() == 0 || !series.getEnd().isAfter(now)) {
            return;
        }
        NavigableMap<Instant, State> states = Objects
                .requireNonNull(forecasts.computeIfAbsent(item, key -> new TreeMap<>()));
        if (series.getPolicy() == TimeSeries.Policy.REPLACE) {
            states.subMap(series.getBegin(), true, series.getEnd(), true).clear();
        }
        series.getStates().forEach(entry -> states.put(entry.timestamp(), entry.state()));
        prune(states, now);
    }

    TimeSeries calculate(Set<Item> members, GroupFunction function, Item baseItem, ItemStateConverter converter,
            Instant now) {
        cleanup(now);
        Instant begin = Instant.MIN;
        Instant end = Instant.MAX;
        Set<Instant> timestamps = new TreeSet<>();
        Map<Item, State> currentStates = new IdentityHashMap<>();
        members.forEach(member -> currentStates.put(member, member.getState()));
        boolean hasForecast = false;
        for (NavigableMap<Instant, State> states : forecasts.values()) {
            hasForecast = true;
            if (states.isEmpty()) {
                // An expired forecast still limits coverage; it must not become a constant contribution.
                begin = Instant.MAX;
                end = Instant.MIN;
                continue;
            }
            begin = begin.isAfter(states.firstKey()) ? begin : states.firstKey();
            end = end.isBefore(states.lastKey()) ? end : states.lastKey();
            timestamps.addAll(states.tailMap(now, false).keySet());
        }
        for (Instant timestamp : published.keySet()) {
            if (!hasForecast || timestamp.isBefore(begin) || timestamp.isAfter(end)) {
                timestamps.add(timestamp);
            }
        }
        NavigableMap<Instant, State> calculated = new TreeMap<>();
        for (Instant timestamp : timestamps) {
            if (hasForecast && !timestamp.isBefore(begin) && !timestamp.isAfter(end)) {
                Set<Item> snapshots = new HashSet<>();
                boolean unknown = false;
                for (Item member : members) {
                    NavigableMap<Instant, State> states = forecasts.get(member);
                    State state = currentStates.getOrDefault(member, UnDefType.NULL);
                    if (states != null) {
                        state = Objects.requireNonNull(states.floorEntry(timestamp)).getValue();
                        // Invalidated forecasts must not turn into partial sums in a parent group.
                        unknown |= state instanceof UnDefType;
                    }
                    GenericItem snapshot = member instanceof StringItem
                            || member instanceof GroupItem group && group.getBaseItem() instanceof StringItem
                                    ? new StringItem(member.getName())
                                    : new StateSnapshot(member, state);
                    snapshot.state = state;
                    snapshots.add(snapshot);
                }
                State state = unknown ? UnDefType.UNDEF : function.calculate(snapshots);
                calculated.put(timestamp, convert(state, baseItem, converter));
            } else if (published.containsKey(timestamp)) {
                // TimeSeries cannot express deletion alone. Overwrite obsolete predictions explicitly.
                calculated.put(timestamp, UnDefType.UNDEF);
            }
        }
        TimeSeries result = new TimeSeries(TimeSeries.Policy.REPLACE);
        if (!calculated.equals(published)) {
            calculated.forEach(result::add);
            published.clear();
            published.putAll(calculated);
        }
        return result;
    }

    /**
     * Drops published entries at or before {@code now} and member values no longer needed for future calculations.
     * An empty member map records an expired forecast, distinct from a member that has never supplied one.
     */
    void cleanup(Instant now) {
        published.headMap(now, true).clear();
        forecasts.values().forEach(states -> prune(states, now));
    }

    /**
     * Returns the earliest instant at which a retained value can be removed, or {@code null} if none remain.
     * Published values expire at their own timestamps. A member value expires at its successor's timestamp;
     * the final value expires at its own timestamp because coverage must not extend beyond it.
     */
    @Nullable
    Instant nextExpiry() {
        Instant next = published.isEmpty() ? null : published.firstKey();
        for (NavigableMap<Instant, State> states : forecasts.values()) {
            if (!states.isEmpty()) {
                // The first value is needed until its successor, or until its own timestamp for a singleton.
                Instant expiry = states.size() == 1 ? states.firstKey() : states.higherKey(states.firstKey());
                if (next == null || expiry.isBefore(next)) {
                    next = expiry;
                }
            }
        }
        return next;
    }

    private void prune(NavigableMap<Instant, State> states, Instant now) {
        if (states.isEmpty()) {
            return;
        }
        if (!states.lastKey().isAfter(now)) {
            // Keep the member entry as an expiry marker without retaining its last state.
            states.clear();
            return;
        }
        NavigableMap<Instant, State> past = states.headMap(now, true);
        if (!past.isEmpty()) {
            past.headMap(past.lastKey(), false).clear();
        }
    }

    private State convert(State state, Item baseItem, ItemStateConverter converter) {
        State converted = converter.convertToAcceptedState(state, baseItem);
        if (baseItem instanceof NumberItem number) {
            Unit<?> unit = number.getUnit();
            if (converted instanceof QuantityType<?> quantity) {
                if (unit == null) {
                    return new DecimalType(quantity);
                }
                QuantityType<?> normalized = quantity.toInvertibleUnit(unit);
                return normalized == null ? UnDefType.UNDEF : normalized;
            } else if (converted instanceof DecimalType decimal && unit != null) {
                return new QuantityType<>(decimal.toBigDecimal(), unit);
            }
        }
        return converted;
    }

    private static final class StateSnapshot extends GenericItem {
        private final List<Class<? extends State>> dataTypes;
        private final List<Class<? extends Command>> commandTypes;

        StateSnapshot(Item item, State state) {
            super(item.getType(), item.getName());
            this.state = state;
            dataTypes = item.getAcceptedDataTypes();
            commandTypes = item.getAcceptedCommandTypes();
        }

        @Override
        public List<Class<? extends State>> getAcceptedDataTypes() {
            return dataTypes;
        }

        @Override
        public List<Class<? extends Command>> getAcceptedCommandTypes() {
            return commandTypes;
        }
    }
}
