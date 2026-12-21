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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.common.ThreadPoolManager;
import org.openhab.core.events.EventPublisher;
import org.openhab.core.items.events.ItemEventFactory;
import org.openhab.core.service.CommandDescriptionService;
import org.openhab.core.service.StateDescriptionService;
import org.openhab.core.types.Command;
import org.openhab.core.types.State;
import org.openhab.core.types.TimeSeries;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * An item that groups members and optionally derives its state using a base item type and a group function.
 * <p>
 * Groups with a base item and function also derive future time series using that function. At each future member
 * timestamp within the common forecast coverage, the latest member values at or before that timestamp are combined.
 * Values are carried forward between entries, but never beyond a forecasting member's final timestamp. Members
 * without a received forecast contribute their current state; subsequent state updates recalculate the forecast.
 * Expired forecasts do not become constant contributions. Empty and historical-only series are ignored; a mixed
 * past/future series may supply a predecessor for future calculations, but no historical results are generated.
 * <p>
 * Member series with {@link TimeSeries.Policy#ADD} merge into the cache, replacing values at matching timestamps.
 * {@link TimeSeries.Policy#REPLACE} first clears the supplied interval, including both boundaries; cached values
 * outside that interval remain. Changed aggregates are published as replacement series, using {@code UNDEF} to
 * invalidate previously published future predictions outside the new coverage. Unchanged aggregates are suppressed.
 * Calculation uses state snapshots and does not update the live states of the members or group.
 * <p>
 * Member selection follows live state aggregation: groups with their own state contribute as members, while groups
 * without a base item and function expose their descendants. Cyclic dependencies between aggregating groups do not
 * produce valid forecasts. Results are converted to the base item's accepted state type and, for numbers, its unit.
 * <p>
 * Forecasts are held in memory and require fresh member updates after a restart or item replacement; persisted series
 * are not loaded into this cache. Cleanup is scheduled for the next cached value expiry and runs through the group's
 * ordered time series tasks, so executor congestion can delay it. A predecessor is retained only while the member
 * still has future forecast values. Empty member entries preserve expiry information until the member is removed or the
 * Group is
 * disposed. Cleanup does not publish updates or change live states. Disposal cancels cleanup and releases the cache.
 *
 * @author Kai Kreuzer - Initial contribution
 * @author Jacob Laursen - Future time series aggregation
 */
@NonNullByDefault
public class GroupItem extends GenericItem implements StateChangeListener, TimeSeriesListener, MetadataAwareItem {

    public static final String TYPE = "Group";

    private final Logger logger = LoggerFactory.getLogger(GroupItem.class);

    protected @Nullable final Item baseItem;
    protected @Nullable GroupFunction function;
    protected final CopyOnWriteArrayList<Item> members;

    private volatile @Nullable GroupTimeSeries forecast = new GroupTimeSeries();
    private volatile boolean hasForecast;
    private final ScheduledExecutorService forecastScheduler;
    private final Clock forecastClock;
    // Guarded by this; cache access remains confined to ordered time series tasks.
    private @Nullable ScheduledFuture<?> forecastCleanup;
    private @Nullable Instant forecastCleanupTime;
    private long forecastCleanupGeneration;

    /**
     * Creates a plain GroupItem
     *
     * @param name name of the group
     */
    public GroupItem(String name) {
        this(name, null, null);
    }

    public GroupItem(String name, @Nullable Item baseItem) {
        // only baseItem but no function set -> use Equality
        this(name, baseItem, new GroupFunction.Equality());
    }

    /**
     * Creates a GroupItem with function
     *
     * @param name name of the group
     * @param baseItem type of items in the group
     * @param function function to calculate group status out of member status
     */
    public GroupItem(String name, @Nullable Item baseItem, @Nullable GroupFunction function) {
        this(name, baseItem, function, ThreadPoolManager.getScheduledPool("group-forecast"), Clock.systemUTC());
    }

    GroupItem(String name, @Nullable Item baseItem, @Nullable GroupFunction function,
            ScheduledExecutorService forecastScheduler, Clock forecastClock) {
        super(TYPE, name);
        this.forecastScheduler = forecastScheduler;
        this.forecastClock = forecastClock;

        // we only allow GroupItem with BOTH, baseItem AND function set, or NONE of them set
        if (baseItem == null || function == null) {
            this.baseItem = null;
            this.function = null;
        } else {
            this.baseItem = baseItem;
            this.function = function;
        }

        members = new CopyOnWriteArrayList<>();
    }

    @Override
    public void dispose() {
        synchronized (this) {
            forecast = null;
            hasForecast = false;
            forecastCleanupGeneration++;
            ScheduledFuture<?> cleanup = forecastCleanup;
            if (cleanup != null) {
                cleanup.cancel(false);
                forecastCleanup = null;
                forecastCleanupTime = null;
            }
        }
        super.dispose();
        // don't use #removeAllMembers here: the members keep the name of this group, so that the registry can collect
        // them again when this group is updated or re-added
        for (Item member : members) {
            unregisterStateListener(member);
        }
        members.clear();
    }

    /**
     * Returns the base item of this {@link GroupItem}. This method is only
     * intended to allow instance checks of the underlying BaseItem. It must
     * not be changed in any way.
     *
     * @return the base item of this GroupItem
     */
    public @Nullable Item getBaseItem() {
        return baseItem;
    }

    /**
     * Returns the function of this {@link GroupItem}.
     *
     * @return the function of this GroupItem
     */
    public @Nullable GroupFunction getFunction() {
        return function;
    }

    /**
     * Returns the direct members of this {@link GroupItem} regardless if these
     * members are {@link GroupItem}s as well.
     *
     * @return the direct members of this {@link GroupItem}
     */
    public Set<Item> getMembers() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(members));
    }

    /**
     * Returns the direct members of this {@link GroupItem} and recursively all members of the potentially contained
     * {@link GroupItem}s as well. The {@link GroupItem}s itself aren't contained.
     * The returned items are unique.
     *
     * @return all members of this and all contained {@link GroupItem}s
     */
    public Set<Item> getAllMembers() {
        return Collections.unmodifiableSet(new LinkedHashSet<>(getMembers((Item i) -> !(i instanceof GroupItem))));
    }

    /**
     * Returns the direct members of this {@link GroupItem} and recursively all members of the potentially contained
     * {@link GroupItem}s as well. The {@link GroupItem}s itself are contained if they can have a state.
     * The returned items are unique.
     *
     * @return all members of this and all contained {@link GroupItem}s
     */
    public Set<Item> getAllStateMembers() {
        return Collections.unmodifiableSet(
                new LinkedHashSet<>(getMembers((Item i) -> !(i instanceof GroupItem) || hasOwnState((GroupItem) i))));
    }

    private void collectMembers(Collection<Item> allMembers, Collection<Item> members) {
        for (Item member : members) {
            if (allMembers.contains(member)) {
                continue;
            }
            allMembers.add(member);
            if (member instanceof GroupItem item) {
                collectMembers(allMembers, item.members);
            }
        }
    }

    /**
     * Retrieves ALL members of this group and filters it with the given Predicate
     *
     * @param filterItem Predicate with settings to filter member list
     * @return Set of member items filtered by filterItem
     */
    public Set<Item> getMembers(Predicate<Item> filterItem) {
        Set<Item> allMembers = new LinkedHashSet<>();
        collectMembers(allMembers, members);
        return allMembers.stream().filter(filterItem).collect(Collectors.toSet());
    }

    /**
     * Adds the given item to the members of this group item.
     *
     * @param item the item to be added (must not be null)
     * @throws IllegalArgumentException if the given item is null
     */
    public void addMember(Item item) {
        boolean added = members.addIfAbsent(item);

        // in case membership is constructed programmatically this sanitizes
        // the group names on the item:
        if (added && item instanceof GenericItem genericItem) {
            genericItem.addGroupName(getName());
        }
        registerStateListener(item);
        forecastChanged(this, null, Set.of());
    }

    private void registerStateListener(Item item) {
        if (item instanceof GenericItem genericItem) {
            genericItem.addStateChangeListener(this);
            genericItem.addTimeSeriesListener(this);
        }
    }

    private void unregisterStateListener(Item old) {
        if (old instanceof GenericItem genericItem) {
            genericItem.removeStateChangeListener(this);
            genericItem.removeTimeSeriesListener(this);
        }
    }

    public void replaceMember(Item oldItem, Item newItem) {
        int index = members.indexOf(oldItem);
        if (index > -1) {
            Item old = members.set(index, newItem);
            unregisterStateListener(old);
        }
        registerStateListener(newItem);
        forecastChanged(this, null, Set.of());
    }

    /**
     * Removes the given item from the members of this group item.
     * The name of this group is removed from the group names of the item as well, even if it was not a member.
     *
     * @param item the item to be removed (must not be null)
     * @throws IllegalArgumentException if the given item is null
     */
    public void removeMember(Item item) {
        members.remove(item);

        if (item instanceof GenericItem genericItem) {
            genericItem.removeGroupName(getName());
        }
        unregisterStateListener(item);
        forecastChanged(this, null, Set.of());
    }

    /**
     * Removes all items from the members of this group item.
     * The name of this group is removed from the group names of these items as well.
     */
    public void removeAllMembers() {
        for (Item member : getMembers()) {
            removeMember(member);
        }
    }

    /**
     * The accepted data types of a group item is the same as of the underlying base item.
     * If none is defined, the intersection of all sets of accepted data types of all group
     * members is used instead.
     *
     * @return the accepted data types of this group item
     */
    @Override
    public List<Class<? extends State>> getAcceptedDataTypes() {
        if (baseItem instanceof Item item) {
            return item.getAcceptedDataTypes();
        } else {
            List<Class<? extends State>> acceptedDataTypes = null;

            for (Item item : members) {
                if (acceptedDataTypes == null) {
                    acceptedDataTypes = new ArrayList<>(item.getAcceptedDataTypes());
                } else {
                    acceptedDataTypes.retainAll(item.getAcceptedDataTypes());
                }
            }
            return acceptedDataTypes == null ? List.of() : Collections.unmodifiableList(acceptedDataTypes);
        }
    }

    /**
     * The accepted command types of a group item is the same as of the underlying base item.
     * If none is defined, the intersection of all sets of accepted command types of all group
     * members is used instead.
     *
     * @return the accepted command types of this group item
     */
    @Override
    public List<Class<? extends Command>> getAcceptedCommandTypes() {
        if (baseItem instanceof Item item) {
            return item.getAcceptedCommandTypes();
        } else {
            List<Class<? extends Command>> acceptedCommandTypes = null;

            for (Item item : members) {
                if (acceptedCommandTypes == null) {
                    acceptedCommandTypes = new ArrayList<>(item.getAcceptedCommandTypes());
                } else {
                    acceptedCommandTypes.retainAll(item.getAcceptedCommandTypes());
                }
            }
            return acceptedCommandTypes == null ? List.of() : Collections.unmodifiableList(acceptedCommandTypes);
        }
    }

    /**
     * Send a command to the each member of the group.
     *
     * @param command the command to be sent
     */
    public void send(Command command) {
        send(command, null);
    }

    /**
     * Send a command to the each member of the group.
     *
     * @param command the command to be sent
     * @param source the source of the command. See
     *            https://www.openhab.org/docs/developer/utils/events.html#the-core-events
     */
    public void send(Command command, @Nullable String source) {
        if (getAcceptedCommandTypes().contains(command.getClass())) {
            internalSend(command, source);
        } else {
            logger.warn("Command '{}' has been ignored for group '{}' as it is not accepted.", command, getName());
        }
    }

    @Override
    protected void internalSend(Command command, @Nullable String source) {
        EventPublisher eventPublisher = this.eventPublisher;
        if (eventPublisher != null) {
            for (Item member : members) {
                // try to send the command to the bus
                eventPublisher.post(ItemEventFactory.createCommandEvent(member.getName(), command, source));
            }
        }
    }

    @Override
    public <T extends State> @Nullable T getStateAs(Class<T> typeClass) {
        // if a group does not have a function it cannot have a state
        @Nullable
        T newState = null;
        if (function instanceof GroupFunction groupFunction) {
            newState = groupFunction.getStateAs(getStateMembers(getMembers()), typeClass);
        }

        Item baseItem = this.baseItem;
        if (newState == null && baseItem instanceof GenericItem item) {
            // we use the transformation method from the base item
            item.setState(state);
            newState = baseItem.getStateAs(typeClass);
        }
        if (newState == null) {
            newState = super.getStateAs(typeClass);
        }
        return newState;
    }

    @Override
    public String toString() {
        StringBuilder sb = new StringBuilder();
        sb.append(getName());
        sb.append(" (");
        sb.append("Type=");
        sb.append(getClass().getSimpleName());
        sb.append(", ");
        if (getBaseItem() instanceof Item item) {
            sb.append("BaseType=");
            sb.append(item.getClass().getSimpleName());
            sb.append(", ");
        }
        sb.append("Members=");
        sb.append(members.size());
        sb.append(", ");
        sb.append("State=");
        sb.append(getState());
        sb.append(", ");
        sb.append("Label=");
        sb.append(getLabel());
        sb.append(", ");
        sb.append("Category=");
        sb.append(getCategory());
        if (!getTags().isEmpty()) {
            sb.append(", ");
            sb.append("Tags=[");
            sb.append(String.join(", ", getTags()));
            sb.append("]");
        }
        if (!getGroupNames().isEmpty()) {
            sb.append(", ");
            sb.append("Groups=[");
            sb.append(String.join(", ", getGroupNames()));
            sb.append("]");
        }
        sb.append(")");
        return sb.toString();
    }

    @Override
    public void stateChanged(Item item, State oldState, State newState) {
    }

    @Override
    public void stateUpdated(Item item, State state) {
        State oldState = this.state;
        State newState = oldState;
        ItemStateConverter itemStateConverter = this.itemStateConverter;
        ZonedDateTime lastStateUpdate = this.lastStateUpdate;
        ZonedDateTime lastStateChange = this.lastStateChange;
        if (function instanceof GroupFunction groupFunction && baseItem != null && itemStateConverter != null) {
            State calculatedState = groupFunction.calculate(getStateMembers(getMembers()));
            newState = itemStateConverter.convertToAcceptedState(calculatedState, baseItem);
            setState(newState);
            sendGroupStateUpdatedEvent(item.getName(), newState, lastStateUpdate);
        }
        if (!oldState.equals(newState)) {
            sendGroupStateChangedEvent(item.getName(), newState, oldState, lastStateUpdate, lastStateChange);
        }
        forecastChanged(item, null, Set.of());
    }

    @Override
    public void timeSeriesUpdated(Item item, TimeSeries timeSeries) {
        TimeSeries snapshot = new TimeSeries(timeSeries.getPolicy());
        timeSeries.getStates().forEach(entry -> snapshot.add(entry.timestamp(), entry.state()));
        forecastChanged(item, snapshot, Set.of());
    }

    // Identity distinguishes replaced items with the same name and forecasts from earlier lifecycle generations.
    private void forecastChanged(Item member, @Nullable TimeSeries series, Set<GroupItem> visited) {
        GroupTimeSeries forecast = this.forecast;
        if (visited.contains(this) || forecast == null) {
            return;
        }
        Set<GroupItem> path = new HashSet<>(visited);
        path.add(this);
        GroupFunction groupFunction = function;
        Item baseItem = this.baseItem;
        if (baseItem == null || groupFunction == null) {
            // Forward structural groups synchronously so multiple paths cannot reorder a member's revisions.
            for (TimeSeriesListener listener : timeSeriesListeners) {
                if (listener instanceof GroupItem parent) {
                    parent.forecastChanged(member, series, path);
                }
            }
            return;
        }
        if (series != null && series.getEnd().isAfter(forecastClock.instant())) {
            hasForecast = true;
        }
        if (!hasForecast) {
            return;
        }
        executeTimeSeriesTask(() -> {
            if (forecast != this.forecast) { // NOPMD - Compare lifecycle identity.
                return;
            }
            Set<Item> stateMembers = getStateMembers(getMembers());
            if (member != this && stateMembers.stream().noneMatch(candidate -> candidate == member) // NOPMD - Identity.
                    && (series != null || !getMembers(GroupItem.class::isInstance).contains(member))) {
                return;
            }
            // A cyclic dependency between aggregating groups has no well-defined forecast.
            if (getMembers(GroupItem.class::isInstance).contains(this)) {
                stateMembers = Set.of();
            }
            Instant now = forecastClock.instant();
            forecast.retainMembers(stateMembers);
            if (series != null && stateMembers.contains(member)) {
                forecast.update(member, series, now);
            }
            try {
                ItemStateConverter converter = itemStateConverter;
                if (converter != null) {
                    TimeSeries result = forecast.calculate(stateMembers, groupFunction, baseItem, converter, now);
                    if (result.size() > 0 && this.forecast == forecast) { // NOPMD - Compare lifecycle identity.
                        applyTimeSeries(result);
                        sendGroupTimeSeriesUpdatedEvent(member.getName(), result);
                    }
                }
            } finally {
                scheduleForecastCleanup(forecast);
            }
        });
    }

    private synchronized void scheduleForecastCleanup(GroupTimeSeries expected) {
        if (forecast != expected) { // NOPMD - Compare lifecycle identity.
            return;
        }
        Instant next = expected.nextExpiry();
        if (Objects.equals(next, forecastCleanupTime)) {
            return;
        }
        long generation = ++forecastCleanupGeneration;
        ScheduledFuture<?> cleanup = forecastCleanup;
        if (cleanup != null) {
            cleanup.cancel(false);
            forecastCleanup = null;
        }
        forecastCleanupTime = next;
        if (next != null) {
            Duration delay = Duration.between(forecastClock.instant(), next);
            // Rearm only after the ordered cleanup finishes, so a busy item executor cannot accumulate timer tasks.
            forecastCleanup = forecastScheduler.schedule(() -> executeTimeSeriesTask(() -> {
                synchronized (this) {
                    if (forecast != expected // NOPMD - Lifecycle identity.
                            || generation != forecastCleanupGeneration) {
                        return;
                    }
                    forecastCleanup = null;
                    forecastCleanupTime = null;
                }
                expected.cleanup(forecastClock.instant());
                scheduleForecastCleanup(expected);
            }), TimeUnit.NANOSECONDS.convert(delay), TimeUnit.NANOSECONDS);
        }
    }

    @Override
    public void setState(State state, @Nullable String source) {
        ZonedDateTime now = ZonedDateTime.now();
        State oldState = this.state;
        Item baseItem = this.baseItem;
        if (baseItem instanceof GenericItem item) {
            item.setState(state, source);
            this.state = baseItem.getState();
        } else {
            this.state = state;
        }
        notifyListeners(oldState, state);
        if (!oldState.equals(state)) {
            lastStateChange = now;
        }
        lastStateUpdate = now;
    }

    @Override
    public void setItemStateConverter(@Nullable ItemStateConverter itemStateConverter) {
        if (itemStateConverter != null && forecast == null) {
            forecast = new GroupTimeSeries();
        }
        super.setItemStateConverter(itemStateConverter);
        forecastChanged(this, null, Set.of());
    }

    @Override
    public void setStateDescriptionService(@Nullable StateDescriptionService stateDescriptionService) {
        super.setStateDescriptionService(stateDescriptionService);
        if (baseItem instanceof GenericItem item) {
            item.setStateDescriptionService(stateDescriptionService);
        }
    }

    @Override
    public void setCommandDescriptionService(@Nullable CommandDescriptionService commandDescriptionService) {
        super.setCommandDescriptionService(commandDescriptionService);
        if (baseItem instanceof GenericItem item) {
            item.setCommandDescriptionService(commandDescriptionService);
        }
    }

    private void sendGroupStateUpdatedEvent(String memberName, State state, @Nullable ZonedDateTime lastStateUpdate) {
        EventPublisher eventPublisher1 = this.eventPublisher;
        if (eventPublisher1 != null) {
            eventPublisher1.post(
                    ItemEventFactory.createGroupStateUpdatedEvent(getName(), memberName, state, lastStateUpdate, null));
        }
    }

    private void sendGroupStateChangedEvent(String memberName, State newState, State oldState,
            @Nullable ZonedDateTime lastStateUpdate, @Nullable ZonedDateTime lastStateChange) {
        EventPublisher eventPublisher1 = this.eventPublisher;
        if (eventPublisher1 != null) {
            eventPublisher1.post(ItemEventFactory.createGroupStateChangedEvent(getName(), memberName, newState,
                    oldState, lastStateUpdate, lastStateChange));
        }
    }

    private void sendGroupTimeSeriesUpdatedEvent(String memberName, TimeSeries timeSeries) {
        EventPublisher eventPublisher1 = this.eventPublisher;
        if (eventPublisher1 != null) {
            eventPublisher1
                    .post(ItemEventFactory.createGroupTimeSeriesUpdatedEvent(getName(), memberName, timeSeries, null));
        }
    }

    private Set<Item> getStateMembers(Set<Item> items) {
        Set<Item> result = new HashSet<>();
        collectStateMembers(result, items);

        // filter out group items w/o state. we had those in to detect cyclic membership.
        return result.stream().filter(i -> !isGroupItem(i) || hasOwnState((GroupItem) i)).collect(Collectors.toSet());
    }

    private void collectStateMembers(Set<Item> result, Set<Item> items) {
        for (Item item : items) {
            if (result.contains(item)) {
                continue;
            }
            if (!isGroupItem(item) || (isGroupItem(item) && hasOwnState((GroupItem) item))) {
                result.add(item);
            } else {
                result.add(item); // also add group items w/o state to detect cyclic membership.
                collectStateMembers(result, ((GroupItem) item).getMembers());
            }
        }
    }

    private boolean isGroupItem(Item item) {
        return item instanceof GroupItem;
    }

    private boolean hasOwnState(GroupItem item) {
        return item.getFunction() != null && item.getBaseItem() != null;
    }

    @Override
    public void addedMetadata(Metadata metadata) {
        if (baseItem instanceof MetadataAwareItem metadataAwareItem) {
            metadataAwareItem.addedMetadata(metadata);
        }
        forecastChanged(this, null, Set.of());
    }

    @Override
    public void updatedMetadata(Metadata oldMetadata, Metadata newMetadata) {
        if (baseItem instanceof MetadataAwareItem metadataAwareItem) {
            metadataAwareItem.updatedMetadata(oldMetadata, newMetadata);
        }
        forecastChanged(this, null, Set.of());
    }

    @Override
    public void removedMetadata(Metadata metadata) {
        if (baseItem instanceof MetadataAwareItem metadataAwareItem) {
            metadataAwareItem.removedMetadata(metadata);
        }
        forecastChanged(this, null, Set.of());
    }
}
