# openHAB Core: Group time series

A Group with a base type and aggregation function can derive a future time series from its members.
It uses the same function and member-selection rules as live Group state aggregation.
No separate forecast function or rule is required.

## Example: total electricity price

A `SUM` Group can combine a spot-price forecast, a tariff forecast, and a member holding a fixed charge.
All contributions must use compatible types and units.
Assume the following times are still in the future and the fixed-charge member has state `2` but has never supplied a forecast:

| Time  | Spot-price entry | Tariff entry | Derived total |
| ----- | ---------------- | ------------ | ------------- |
| 10:00 | 10               | 3            | 15            |
| 10:30 |                  | 5            | 17            |
| 11:00 | 20               |              | 27            |
| 12:00 | 30               | 5            | 37            |

Between entries, the latest value at or before the timestamp is used; there is no interpolation.
At 10:30, the spot price is therefore still 10.
Coverage ends at 12:00: the last values are not extended beyond their final timestamps.
Changing the fixed charge to 4 recalculates the remaining future totals with that contribution.

Member forecasts must reach the items' time series update path, for example through a binding or an `ItemTimeSeriesEvent`.
Writing data directly to a persistence service does not notify the Group.
The derived Group series is delivered to time series listeners, including the persistence manager when configured for it.
Storing or applying that series requires the corresponding persistence configuration and service capabilities.
Forecast calculation itself does not change the live state of the Group or its members.

## Coverage and member selection

- Only timestamps strictly after calculation time are emitted. Empty series and historical-only series are ignored, including historical-only corrections.
- A series containing both past and future entries can provide a past predecessor needed for future calculations. Historical Group results are not calculated.
- Future member timestamps are combined within the intersection of all forecasting members' first-to-last coverage. No value is extrapolated before a member's first entry or beyond its last entry.
- A member without a received forecast contributes its current state. At least one member forecast is needed to supply future timestamps.
- A member whose forecast has expired remains distinct from one that has never supplied a forecast. It prevents further common coverage until a new forecast arrives or it is removed.
- A nested Group with a base type and function contributes as a member. A Group without them exposes its descendants. Members reached through multiple structural paths are counted once. Cyclic dependencies between aggregating Groups do not produce valid forecasts.
- The existing Group function operates on state snapshots. Results are converted to the base item's accepted type and, for numeric Groups, its configured unit. An undefined forecast contribution propagates `UNDEF` rather than producing a misleading partial aggregate; constant contributions follow the function's normal state handling.

## Updates and events

For the in-memory member forecast cache, `ADD` merges entries and replaces values at matching timestamps.
`REPLACE` first removes cached entries within the supplied interval, including both boundaries, then inserts the new entries.
Values outside that interval remain cached: a shorter replacement is not a request to discard the entire previous forecast.

Member time series updates, member state updates, membership changes, and relevant Group metadata changes trigger recalculation once forecasting has started.
An unchanged aggregate is suppressed.
A changed aggregate is emitted with policy `REPLACE`.
Previously published future predictions that are no longer covered are explicitly overwritten with `UNDEF`, because a time series cannot express deletion alone.

A changed, non-empty derived series produces:

- Time series listener callbacks and an ordinary `ItemTimeSeriesUpdatedEvent` for the Group.
- A `GroupTimeSeriesUpdatedEvent` identifying the item that triggered recalculation. Group-level changes can identify the Group itself.

These describe the same aggregate; consumers subscribing to both event types must account for both notifications.
An incoming member event does not guarantee a Group event: the result might be unchanged or there might be no output.
Expiry cleanup does not publish an event.

`GenericItem` copies submitted series and delivers them asynchronously in submission order per item.
Listeners must not modify the supplied series or block the shared item executor.
There is no global ordering or atomic snapshot across different member items, so independently arriving updates can produce intermediate aggregates.

## Retention and lifecycle

The Group holds member forecasts and previously published future results in memory.
Updates prune obsolete entries, and a single pending timer per Group schedules cleanup for the next value expiry even when updates stop:

- A published Group value is no longer needed once its timestamp is reached.
- A member value is retained until its successor's timestamp, since it may still contribute between timestamps.
- At the member's final timestamp, all remaining member values can be released. An empty marker preserves the fact that its forecast expired.

Cleanup runs through the Group's ordered item tasks, so a busy executor can delay it.
Updates adjust the timer when the next expiry changes.
No timer remains when there are no cached values, and disposal cancels cleanup and releases the cache.
Removed members are discarded during membership reconciliation; replaced items are distinguished by identity even when their names match.
Stale cleanup callbacks cannot restart cleanup for a disposed or reinitialized Group.

The cache is not restored from persistence.
After a restart, Group replacement, or joining a Group, members must deliver forecasts again; previously delivered series are not replayed to newly registered listeners.
Until such delivery, a member without a forecast contributes its current state.

Expiry cleanup does not impose a maximum forecast horizon, series size, or pending-update queue size.
Historical aggregation and loading existing persisted forecasts are not implemented.

## Implementation and tests

The behavior is implemented in [GroupItem](src/main/java/org/openhab/core/items/GroupItem.java) and [GroupTimeSeries](src/main/java/org/openhab/core/items/GroupTimeSeries.java).
The callback contract is documented in [TimeSeriesListener](src/main/java/org/openhab/core/items/TimeSeriesListener.java), and event semantics in [GroupTimeSeriesUpdatedEvent](src/main/java/org/openhab/core/items/events/GroupTimeSeriesUpdatedEvent.java).

[GroupTimeSeriesTest](src/test/java/org/openhab/core/items/GroupTimeSeriesTest.java) covers aggregation and retention semantics.
[GroupItemTimeSeriesTest](src/test/java/org/openhab/core/items/GroupItemTimeSeriesTest.java) covers delivery, membership, lifecycle, and cleanup scheduling.
Persistence and OSGi event-bus coverage reside in the corresponding persistence and integration-test modules.
