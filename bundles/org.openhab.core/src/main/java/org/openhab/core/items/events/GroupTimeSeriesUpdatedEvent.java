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
package org.openhab.core.items.events;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.openhab.core.types.TimeSeries;

/**
 * Reports a changed derived group time series and the item that triggered recalculation.
 * <p>
 * {@link org.openhab.core.items.GroupItem} emits this event for a non-empty changed aggregate, including explicit
 * {@code UNDEF} invalidations. Receiving a member series alone does not guarantee this event: unchanged results and
 * calculations with no output are suppressed. Expiry cleanup does not emit it.
 * <p>
 * The group also delivers the result to time series listeners and emits an ordinary {@link ItemTimeSeriesUpdatedEvent}.
 * Consumers subscribing to both event types must account for both notifications describing the same aggregate.
 * This event does not indicate a live state change. Create instances through {@link ItemEventFactory}.
 *
 * @author Jacob Laursen - Initial contribution
 */
@NonNullByDefault
public class GroupTimeSeriesUpdatedEvent extends ItemTimeSeriesUpdatedEvent {

    /**
     * The group item time series updated event type.
     */
    public static final String TYPE = GroupTimeSeriesUpdatedEvent.class.getSimpleName();

    private final String memberName;

    protected GroupTimeSeriesUpdatedEvent(String topic, String payload, String itemName, String memberName,
            TimeSeries timeSeries, @Nullable String source) {
        super(topic, payload, itemName, timeSeries, source);
        this.memberName = memberName;
    }

    /**
     * @return the name of the item that triggered recalculation, or the group's own name for group-level changes
     */
    public String getMemberName() {
        return this.memberName;
    }

    @Override
    public String getType() {
        return TYPE;
    }

    @Override
    public String toString() {
        return String.format("Group '%s' shall process time series %s through %s", itemName,
                timeSeries.getStates().toList(), memberName);
    }
}
