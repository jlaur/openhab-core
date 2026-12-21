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

import static org.junit.jupiter.api.Assertions.*;

import java.time.Instant;
import java.util.List;
import java.util.Set;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.junit.jupiter.api.Test;
import org.openhab.core.internal.i18n.TestUnitProvider;
import org.openhab.core.internal.items.ItemStateConverterImpl;
import org.openhab.core.library.items.NumberItem;
import org.openhab.core.library.items.StringItem;
import org.openhab.core.library.items.SwitchItem;
import org.openhab.core.library.types.ArithmeticGroupFunction;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.library.types.OnOffType;
import org.openhab.core.library.types.QuantityType;
import org.openhab.core.library.types.QuantityTypeArithmeticGroupFunction;
import org.openhab.core.library.types.StringType;
import org.openhab.core.library.unit.Units;
import org.openhab.core.types.State;
import org.openhab.core.types.TimeSeries;
import org.openhab.core.types.UnDefType;

/**
 * @author Jacob Laursen - Initial contribution
 */
@NonNullByDefault
class GroupTimeSeriesTest {
    private static final Instant NOW = Instant.parse("2026-01-01T00:00:00Z");
    private final GroupTimeSeries forecast = new GroupTimeSeries();
    private final NumberItem first = new NumberItem("first");
    private final NumberItem second = new NumberItem("second");
    private final NumberItem base = new NumberItem("base");
    private final ItemStateConverter converter = new ItemStateConverterImpl(new TestUnitProvider());

    @Test
    void combinesDifferentIntervalsOnlyWithinCommonCoverage() {
        update(first, 10, 1, 30, 3, 50, 5);
        update(second, 20, 10, 40, 20);
        assertSeries(calculate(), 20, 11, 30, 13, 40, 23);
    }

    @Test
    void recalculatesWhenConstantChangesWithoutChangingLiveStates() {
        first.setState(new DecimalType(99));
        second.setState(new DecimalType(2));
        update(first, 10, 1, 20, 3);
        assertSeries(calculate(), 10, 3, 20, 5);
        second.setState(new DecimalType(4));
        assertSeries(calculate(), 10, 5, 20, 7);
        assertEquals(new DecimalType(99), first.getState());
        assertEquals(new DecimalType(4), second.getState());
    }

    @Test
    void invalidatesPreviouslyPublishedPointsOutsideNewCoverage() {
        second.setState(new DecimalType(2));
        update(first, 10, 1, 20, 2, 30, 3);
        calculate();
        update(second, 20, 10, 25, 20);
        TimeSeries result = calculate();
        assertEquals(TimeSeries.Policy.REPLACE, result.getPolicy());
        assertEquals(List.of(entry(10, UnDefType.UNDEF), entry(20, new DecimalType(12)), entry(25, new DecimalType(22)),
                entry(30, UnDefType.UNDEF)), result.getStates().toList());
    }

    @Test
    void retainsForecastOutsideReplacementInterval() {
        second.setState(DecimalType.ZERO);
        update(first, 10, 1, 20, 2, 30, 3, 40, 4);
        calculate();
        forecast.update(first, series(TimeSeries.Policy.REPLACE, 15, 5, 25, 6), NOW);
        assertSeries(calculate(), 10, 1, 15, 5, 25, 6, 30, 3, 40, 4);
    }

    @Test
    void addRevisesExistingTimestampAndRecalculatesFollowingIntervals() {
        update(first, 10, 1, 30, 3);
        update(second, 10, 10, 20, 20, 30, 30);
        calculate();
        forecast.update(first, series(TimeSeries.Policy.ADD, 10, 5), NOW);
        assertSeries(calculate(), 10, 15, 20, 25, 30, 33);
    }

    @Test
    void ignoresEmptyAndHistoricalInput() {
        forecast.update(first, new TimeSeries(TimeSeries.Policy.REPLACE), NOW);
        forecast.update(first, series(TimeSeries.Policy.REPLACE, -20, 5, -10, 6), NOW);
        assertEquals(0, calculate().size());
    }

    @Test
    void retainsOnePastPredecessorForFutureCalculations() {
        update(first, -20, 1, -10, 2, 20, 3);
        update(second, 10, 10, 30, 20);
        assertSeries(calculate(), 10, 12, 20, 13);
    }

    @Test
    void expiredForecastDoesNotBecomeAConstant() {
        first.setState(new DecimalType(999));
        update(first, -20, 1, 10, 2);
        update(second, 20, 10, 30, 20);
        assertEquals(0, forecast.calculate(Set.of(first, second), new ArithmeticGroupFunction.Sum(), base, converter,
                NOW.plusSeconds(15)).size());
    }

    @Test
    void cleanupReleasesExpiredValuesWithoutTurningMembersIntoConstants() {
        first.setState(new DecimalType(999));
        second.setState(DecimalType.ZERO);
        update(first, 10, 1, 20, 2);
        calculate();
        assertNotNull(forecast.nextExpiry());

        forecast.cleanup(NOW.plusSeconds(20));
        assertNull(forecast.nextExpiry());
        forecast.cleanup(NOW.plusSeconds(30));
        update(second, 40, 10, 50, 20);
        assertEquals(0, forecast.calculate(Set.of(first, second), new ArithmeticGroupFunction.Sum(), base, converter,
                NOW.plusSeconds(30)).size());

        update(first, 40, 1, 50, 2);
        assertSeries(forecast.calculate(Set.of(first, second), new ArithmeticGroupFunction.Sum(), base, converter,
                NOW.plusSeconds(30)), 40, 11, 50, 22);
    }

    @Test
    void cleanupRetainsPredecessorUntilLastForecastExpires() {
        second.setState(DecimalType.ZERO);
        update(first, 10, 1, 30, 3);
        calculate();
        forecast.cleanup(NOW.plusSeconds(15));
        assertNotNull(forecast.nextExpiry());

        update(second, 20, 10, 30, 20);
        assertSeries(forecast.calculate(Set.of(first, second), new ArithmeticGroupFunction.Sum(), base, converter,
                NOW.plusSeconds(15)), 20, 11, 30, 23);
        forecast.cleanup(NOW.plusSeconds(30));
        assertNull(forecast.nextExpiry());
    }

    @Test
    void nextExpiryTracksMemberSuccessorsAndPublishedValues() {
        assertNull(forecast.nextExpiry());
        update(first, 10, 1, 20, 2, 30, 3);
        assertEquals(NOW.plusSeconds(20), forecast.nextExpiry());
        calculate();
        assertEquals(NOW.plusSeconds(10), forecast.nextExpiry());
        forecast.cleanup(NOW.plusSeconds(10));
        assertEquals(NOW.plusSeconds(20), forecast.nextExpiry());
        forecast.cleanup(NOW.plusSeconds(20));
        assertEquals(NOW.plusSeconds(30), forecast.nextExpiry());
        forecast.cleanup(NOW.plusSeconds(30));
        assertNull(forecast.nextExpiry());
        update(second, 40, 4);
        assertEquals(NOW.plusSeconds(40), forecast.nextExpiry());
        forecast.retainMembers(Set.of(first));
        assertNull(forecast.nextExpiry());
    }

    @Test
    void suppressesUnchangedSeries() {
        update(first, 10, 1, 20, 2);
        calculate();
        assertEquals(0, calculate().size());
        update(first, 10, 1, 20, 2);
        assertEquals(0, calculate().size());
    }

    @Test
    void removesForecastOfReplacedItemEvenWithSameName() {
        update(first, 10, 1, 20, 2);
        update(second, 10, 10, 20, 20);
        calculate();
        NumberItem replacement = new NumberItem(first.getName());
        replacement.setState(new DecimalType(5));
        Set<Item> members = Set.of(replacement, second);
        forecast.retainMembers(members);
        assertSeries(forecast.calculate(members, new ArithmeticGroupFunction.Sum(), base, converter, NOW), 10, 15, 20,
                25);
    }

    @Test
    void removingAllForecastsInvalidatesPublishedValues() {
        update(first, 10, 1, 20, 2);
        calculate();
        forecast.retainMembers(Set.of());
        assertEquals(List.of(entry(10, UnDefType.UNDEF), entry(20, UnDefType.UNDEF)), forecast
                .calculate(Set.of(), new ArithmeticGroupFunction.Sum(), base, converter, NOW).getStates().toList());
    }

    @Test
    void undefinedForecastDoesNotProducePartialSum() {
        TimeSeries invalidated = new TimeSeries(TimeSeries.Policy.REPLACE);
        invalidated.add(NOW.plusSeconds(10), UnDefType.UNDEF);
        forecast.update(first, invalidated, NOW);
        second.setState(new DecimalType(5));
        assertEquals(List.of(entry(10, UnDefType.UNDEF)), calculate().getStates().toList());
    }

    @Test
    void reusesAverageAndBooleanFunctions() {
        update(first, 10, 10, 20, 20);
        second.setState(new DecimalType(2));
        assertSeries(forecast.calculate(Set.of(first, second), new ArithmeticGroupFunction.Avg(), base, converter, NOW),
                10, 6, 20, 11);
        GroupTimeSeries switches = new GroupTimeSeries();
        SwitchItem a = new SwitchItem("a");
        SwitchItem b = new SwitchItem("b");
        b.setState(OnOffType.OFF);
        TimeSeries input = new TimeSeries(TimeSeries.Policy.REPLACE);
        input.add(NOW.plusSeconds(10), OnOffType.ON);
        input.add(NOW.plusSeconds(20), OnOffType.OFF);
        switches.update(a, input, NOW);
        assertEquals(input.getStates().toList(), switches
                .calculate(Set.of(a, b), new ArithmeticGroupFunction.Or(OnOffType.ON, OnOffType.OFF), a, converter, NOW)
                .getStates().toList());
    }

    @Test
    void preservesStringItemStateConversion() {
        StringItem text = new StringItem("text");
        text.setState(new StringType("5"));
        update(first, 10, 1, 20, 2);
        assertSeries(forecast.calculate(Set.of(first, text), new ArithmeticGroupFunction.Sum(), base, converter, NOW),
                10, 6, 20, 7);
    }

    @Test
    void convertsQuantitiesToGroupUnit() {
        NumberItem power = new NumberItem("Number:Power", "power", new TestUnitProvider());
        TimeSeries input = new TimeSeries(TimeSeries.Policy.REPLACE);
        input.add(NOW.plusSeconds(10), new QuantityType<>("1 kW"));
        forecast.update(first, input, NOW);
        NumberItem constant = new NumberItem("Number:Power", "constant", new TestUnitProvider());
        constant.setState(new QuantityType<>("500 W"));
        TimeSeries result = forecast.calculate(Set.of(first, constant),
                new QuantityTypeArithmeticGroupFunction.Sum(Units.WATT), power, converter, NOW);
        assertEquals(List.of(entry(10, new QuantityType<>("1500 W"))), result.getStates().toList());
    }

    private void update(Item item, int... values) {
        forecast.update(item, series(TimeSeries.Policy.REPLACE, values), NOW);
    }

    private TimeSeries calculate() {
        return forecast.calculate(Set.of(first, second), new ArithmeticGroupFunction.Sum(), base, converter, NOW);
    }

    private static TimeSeries series(TimeSeries.Policy policy, int... values) {
        TimeSeries series = new TimeSeries(policy);
        for (int i = 0; i < values.length; i += 2) {
            series.add(NOW.plusSeconds(values[i]), new DecimalType(values[i + 1]));
        }
        return series;
    }

    private static TimeSeries.Entry entry(int offset, State state) {
        return new TimeSeries.Entry(NOW.plusSeconds(offset), state);
    }

    private static void assertSeries(TimeSeries actual, int... expected) {
        assertEquals(series(TimeSeries.Policy.REPLACE, expected).getStates().toList(), actual.getStates().toList());
    }
}
