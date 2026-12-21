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
import static org.mockito.Mockito.*;

import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;

import org.eclipse.jdt.annotation.NonNullByDefault;
import org.eclipse.jdt.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.mockito.ArgumentCaptor;
import org.openhab.core.internal.i18n.TestUnitProvider;
import org.openhab.core.internal.items.ItemStateConverterImpl;
import org.openhab.core.library.items.NumberItem;
import org.openhab.core.library.types.ArithmeticGroupFunction;
import org.openhab.core.library.types.DecimalType;
import org.openhab.core.types.State;
import org.openhab.core.types.TimeSeries;
import org.openhab.core.types.UnDefType;

/**
 * @author Jacob Laursen - Initial contribution
 */
@NonNullByDefault
@Timeout(30)
class GroupItemTimeSeriesTest {
    private final Instant start = Instant.now().plusSeconds(3600);
    private final List<GenericItem> items = new ArrayList<>();

    @AfterEach
    void dispose() {
        items.forEach(GenericItem::dispose);
    }

    @Test
    void memberSeriesAndConstantUpdatesReachGroupListeners() throws Exception {
        GroupItem group = group("total");
        NumberItem price = number("price", 99);
        NumberItem tariff = number("tariff", 2);
        group.addMember(price);
        group.addMember(tariff);
        BlockingQueue<TimeSeries> received = listen(group);
        price.setTimeSeries(series(3, 5));
        await(received, result -> values(result).equals(List.of(new DecimalType(5), new DecimalType(7))));
        assertEquals(new DecimalType(99), price.getState());
        tariff.setState(new DecimalType(4));
        await(received, result -> values(result).equals(List.of(new DecimalType(7), new DecimalType(9))));
    }

    @Test
    void aggregatesThroughTypedAndStructuralGroups() throws Exception {
        GroupItem root = group("root");
        GroupItem subtotal = group("subtotal");
        GroupItem folder = new GroupItem("folder");
        items.add(folder);
        NumberItem price = number("price", 0);
        folder.addMember(price);
        subtotal.addMember(folder);
        subtotal.addMember(number("tax", 2));
        root.addMember(subtotal);
        root.addMember(number("fee", 10));
        BlockingQueue<TimeSeries> received = listen(root);
        price.setTimeSeries(series(3, 5));
        await(received, result -> values(result).equals(List.of(new DecimalType(15), new DecimalType(17))));
        folder.addMember(number("added", 4));
        await(received, result -> values(result).equals(List.of(new DecimalType(19), new DecimalType(21))));
    }

    @Test
    void removingForecastMemberRecalculatesAndDisposalStopsUpdates() throws Exception {
        GroupItem group = group("total");
        NumberItem price = number("price", 0);
        group.addMember(price);
        BlockingQueue<TimeSeries> received = listen(group);
        price.setTimeSeries(series(3, 5));
        await(received, result -> values(result).equals(List.of(new DecimalType(3), new DecimalType(5))));
        group.removeMember(price);
        await(received, result -> values(result).equals(List.of(UnDefType.UNDEF, UnDefType.UNDEF)));
        drain(group);
        received.clear();
        group.dispose();
        group.timeSeriesUpdated(price, series(7, 9));
        assertTrue(received.isEmpty());
    }

    @Test
    void aggregatesWhenStateConverterArrivesAfterForecast() throws Exception {
        GroupItem group = new GroupItem("total", new NumberItem("base"), new ArithmeticGroupFunction.Sum());
        items.add(group);
        NumberItem price = number("price", 0);
        group.addMember(price);
        BlockingQueue<TimeSeries> received = listen(group);
        price.setTimeSeries(series(3, 5));
        drain(price);
        drain(group);
        assertTrue(received.isEmpty());
        group.setItemStateConverter(new ItemStateConverterImpl(new TestUnitProvider()));
        await(received, result -> values(result).equals(List.of(new DecimalType(3), new DecimalType(5))));
    }

    @Test
    void groupCanBeReinitializedAfterDisposal() throws Exception {
        GroupItem group = group("total");
        NumberItem price = number("price", 0);
        group.addMember(price);
        BlockingQueue<TimeSeries> original = listen(group);
        price.setTimeSeries(series(3, 5));
        await(original, result -> values(result).equals(List.of(new DecimalType(3), new DecimalType(5))));
        group.dispose();
        group.setItemStateConverter(new ItemStateConverterImpl(new TestUnitProvider()));
        group.addMember(price);
        BlockingQueue<TimeSeries> reinitialized = listen(group);
        price.setTimeSeries(series(7, 9));
        await(reinitialized, result -> values(result).equals(List.of(new DecimalType(7), new DecimalType(9))));
    }

    @Test
    void structuralCyclesDoNotLoopOrDuplicateMembers() throws Exception {
        GroupItem root = group("root");
        GroupItem a = new GroupItem("a");
        GroupItem b = new GroupItem("b");
        items.add(a);
        items.add(b);
        NumberItem price = number("price", 0);
        a.addMember(b);
        b.addMember(a);
        a.addMember(price);
        b.addMember(price);
        root.addMember(a);
        BlockingQueue<TimeSeries> received = listen(root);
        price.setTimeSeries(series(3, 5));
        await(received, result -> values(result).equals(List.of(new DecimalType(3), new DecimalType(5))));
    }

    @Test
    void multipleMembershipPathsDoNotReplayOlderRevisions() throws Exception {
        GroupItem root = group("root");
        GroupItem folder = new GroupItem("folder");
        items.add(folder);
        NumberItem price = number("price", 0);
        root.addMember(price);
        folder.addMember(price);
        root.addMember(folder);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        folder.executeTimeSeriesTask(() -> {
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        });
        BlockingQueue<TimeSeries> received = listen(root);
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            price.setTimeSeries(series(1, 2));
            await(received, result -> values(result).equals(List.of(new DecimalType(1), new DecimalType(2))));
            price.setTimeSeries(series(3, 4));
            await(received, result -> values(result).equals(List.of(new DecimalType(3), new DecimalType(4))));
            drain(price);
        } finally {
            release.countDown();
        }
        drain(folder);
        drain(root);
        assertTrue(received.isEmpty(), "A second membership path must not replay old forecasts");
    }

    @Test
    void timeSeriesRevisionsReachListenersInOrderAndAreCopied() throws Exception {
        NumberItem item = number("source", 0);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        BlockingQueue<TimeSeries> received = new LinkedBlockingQueue<>();
        item.addTimeSeriesListener((source, series) -> {
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
                received.add(series);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(e);
            }
        });
        try {
            item.setTimeSeries(series(1, 2));
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            TimeSeries second = series(3, 4);
            item.setTimeSeries(second);
            second.add(start.plusSeconds(120), new DecimalType(99));
            assertTrue(received.isEmpty());
        } finally {
            release.countDown();
        }
        TimeSeries first = received.poll(10, TimeUnit.SECONDS);
        TimeSeries second = received.poll(10, TimeUnit.SECONDS);
        assertNotNull(first);
        assertNotNull(second);
        assertEquals(List.of(new DecimalType(1), new DecimalType(2)), values(first));
        assertEquals(List.of(new DecimalType(3), new DecimalType(4)), values(second));
    }

    @Test
    void disposedItemDoesNotNotifyQueuedListeners() throws Exception {
        GenericItem item = number("source", 0);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<@Nullable Void> finished = new CompletableFuture<>();
        item.executeTimeSeriesTask(() -> {
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                finished.complete(null);
            }
        });
        BlockingQueue<TimeSeries> received = listen(item);
        try {
            assertTrue(entered.await(10, TimeUnit.SECONDS));
            item.setTimeSeries(series(1, 2));
            item.dispose();
        } finally {
            release.countDown();
        }
        finished.get(10, TimeUnit.SECONDS);
        assertTrue(received.isEmpty());
    }

    @Test
    void expiryCleanupRunsWithoutUpdatesAndRestartsForNewForecasts() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> firstCleanup = mock(ScheduledFuture.class);
        ScheduledFuture<?> secondCleanup = mock(ScheduledFuture.class);
        ScheduledFuture<?> thirdCleanup = mock(ScheduledFuture.class);
        doReturn(firstCleanup, secondCleanup, thirdCleanup).when(scheduler).schedule(any(Runnable.class), anyLong(),
                eq(TimeUnit.NANOSECONDS));
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(start.minusSeconds(1));
        GroupItem group = new GroupItem("total", new NumberItem("base"), new ArithmeticGroupFunction.Sum(), scheduler,
                clock);
        items.add(group);
        group.setItemStateConverter(new ItemStateConverterImpl(new TestUnitProvider()));
        NumberItem price = number("price", 99);
        group.addMember(price);
        BlockingQueue<TimeSeries> received = listen(group);
        group.timeSeriesUpdated(price, series(1, 2));
        drain(group);
        assertNotNull(received.poll());
        ArgumentCaptor<Runnable> cleanup = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(cleanup.capture(), anyLong(), eq(TimeUnit.NANOSECONDS));
        Runnable firstCallback = cleanup.getValue();
        verify(scheduler).schedule(any(Runnable.class), eq(TimeUnit.SECONDS.toNanos(1)), eq(TimeUnit.NANOSECONDS));

        // Unchanged updates must not create additional cleanup jobs.
        group.timeSeriesUpdated(price, series(1, 2));
        drain(group);
        verify(scheduler).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS));

        when(clock.instant()).thenReturn(start.plusSeconds(1));
        firstCallback.run();
        drain(group);
        verify(scheduler, times(2)).schedule(cleanup.capture(), anyLong(), eq(TimeUnit.NANOSECONDS));
        Runnable secondCallback = cleanup.getValue();
        verify(scheduler).schedule(any(Runnable.class), eq(TimeUnit.SECONDS.toNanos(59)), eq(TimeUnit.NANOSECONDS));

        when(clock.instant()).thenReturn(start.plusSeconds(60));
        secondCallback.run();
        drain(group);
        verify(scheduler, times(2)).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS));
        assertTrue(received.isEmpty(), "Expiry cleanup must not publish a new series");

        TimeSeries refreshed = new TimeSeries(TimeSeries.Policy.REPLACE);
        refreshed.add(start.plusSeconds(120), new DecimalType(3));
        group.timeSeriesUpdated(price, refreshed);
        drain(group);
        assertNotNull(received.poll());
        verify(scheduler, times(3)).schedule(cleanup.capture(), anyLong(), eq(TimeUnit.NANOSECONDS));
        Runnable thirdCallback = cleanup.getValue();

        // A callback from an earlier cleanup must not take ownership of the new timer.
        secondCallback.run();
        drain(group);
        verify(scheduler, times(3)).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS));
        group.dispose();
        verify(thirdCleanup).cancel(false);
        thirdCallback.run();
        verify(scheduler, times(3)).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS));
    }

    @Test
    void updatesRescheduleChangedExpiryAndInvalidateOldCallback() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> firstCleanup = mock(ScheduledFuture.class);
        ScheduledFuture<?> secondCleanup = mock(ScheduledFuture.class);
        ScheduledFuture<?> thirdCleanup = mock(ScheduledFuture.class);
        doReturn(firstCleanup, secondCleanup, thirdCleanup).when(scheduler).schedule(any(Runnable.class), anyLong(),
                eq(TimeUnit.NANOSECONDS));
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(start.minusSeconds(1));
        GroupItem group = new GroupItem("total", new NumberItem("base"), new ArithmeticGroupFunction.Sum(), scheduler,
                clock);
        items.add(group);
        group.setItemStateConverter(new ItemStateConverterImpl(new TestUnitProvider()));
        NumberItem price = number("price", 99);
        group.addMember(price);
        group.timeSeriesUpdated(price, series(1, 2));
        drain(group);
        ArgumentCaptor<Runnable> cleanup = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(cleanup.capture(), eq(TimeUnit.SECONDS.toNanos(1)), eq(TimeUnit.NANOSECONDS));
        Runnable oldCallback = cleanup.getValue();

        TimeSeries earlier = new TimeSeries(TimeSeries.Policy.ADD);
        earlier.add(start.minusMillis(500), new DecimalType(3));
        group.timeSeriesUpdated(price, earlier);
        drain(group);
        verify(firstCleanup).cancel(false);
        verify(scheduler).schedule(any(Runnable.class), eq(TimeUnit.MILLISECONDS.toNanos(500)),
                eq(TimeUnit.NANOSECONDS));
        oldCallback.run();
        drain(group);
        verify(scheduler, times(2)).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS));
        verify(secondCleanup, never()).cancel(anyBoolean());

        when(clock.instant()).thenReturn(start.plusSeconds(1));
        group.timeSeriesUpdated(price, series(1, 2));
        drain(group);
        verify(secondCleanup).cancel(false);
        verify(scheduler).schedule(any(Runnable.class), eq(TimeUnit.SECONDS.toNanos(59)), eq(TimeUnit.NANOSECONDS));
        verify(scheduler, times(3)).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS));
    }

    @Test
    void cleanupCallbackFromDisposedGroupCannotAffectReinitializedGroup() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        ScheduledFuture<?> firstCleanup = mock(ScheduledFuture.class);
        ScheduledFuture<?> secondCleanup = mock(ScheduledFuture.class);
        doReturn(firstCleanup, secondCleanup).when(scheduler).schedule(any(Runnable.class), anyLong(),
                eq(TimeUnit.NANOSECONDS));
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(start.minusSeconds(1));
        GroupItem group = new GroupItem("total", new NumberItem("base"), new ArithmeticGroupFunction.Sum(), scheduler,
                clock);
        items.add(group);
        group.setItemStateConverter(new ItemStateConverterImpl(new TestUnitProvider()));
        NumberItem price = number("price", 99);
        group.addMember(price);
        group.timeSeriesUpdated(price, series(1, 2));
        drain(group);
        ArgumentCaptor<Runnable> cleanup = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(cleanup.capture(), anyLong(), eq(TimeUnit.NANOSECONDS));
        Runnable oldCallback = cleanup.getValue();
        group.dispose();
        verify(firstCleanup).cancel(false);

        group.setItemStateConverter(new ItemStateConverterImpl(new TestUnitProvider()));
        group.addMember(price);
        group.timeSeriesUpdated(price, series(3, 4));
        drain(group);
        oldCallback.run();
        drain(group);
        verify(scheduler, times(2)).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS));
        verify(secondCleanup, never()).cancel(anyBoolean());
    }

    @Test
    void failedCalculationStillSchedulesExpiryCleanup() throws Exception {
        ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
        doReturn(mock(ScheduledFuture.class)).when(scheduler).schedule(any(Runnable.class), anyLong(),
                eq(TimeUnit.NANOSECONDS));
        Clock clock = mock(Clock.class);
        when(clock.instant()).thenReturn(start.minusSeconds(1));
        GroupItem group = new GroupItem("total", new NumberItem("base"), new ArithmeticGroupFunction.Sum(), scheduler,
                clock);
        items.add(group);
        group.setItemStateConverter((state, item) -> {
            throw new IllegalArgumentException("Conversion failed");
        });
        NumberItem price = number("price", 99);
        group.addMember(price);
        group.timeSeriesUpdated(price, series(1, 2));
        drain(group);
        ArgumentCaptor<Runnable> cleanup = ArgumentCaptor.forClass(Runnable.class);
        verify(scheduler).schedule(cleanup.capture(), anyLong(), eq(TimeUnit.NANOSECONDS));

        when(clock.instant()).thenReturn(start.plusSeconds(60));
        cleanup.getValue().run();
        drain(group);
        verify(scheduler).schedule(any(Runnable.class), anyLong(), eq(TimeUnit.NANOSECONDS));
    }

    private GroupItem group(String name) {
        GroupItem group = new GroupItem(name, new NumberItem(name + "Base"), new ArithmeticGroupFunction.Sum());
        group.setItemStateConverter(new ItemStateConverterImpl(new TestUnitProvider()));
        items.add(group);
        return group;
    }

    private NumberItem number(String name, int state) {
        NumberItem item = new NumberItem(name);
        item.setState(new DecimalType(state));
        items.add(item);
        return item;
    }

    private BlockingQueue<TimeSeries> listen(GenericItem item) {
        BlockingQueue<TimeSeries> received = new LinkedBlockingQueue<>();
        item.addTimeSeriesListener((source, series) -> received.add(series));
        return received;
    }

    private TimeSeries series(int first, int second) {
        TimeSeries result = new TimeSeries(TimeSeries.Policy.REPLACE);
        result.add(start, new DecimalType(first));
        result.add(start.plusSeconds(60), new DecimalType(second));
        return result;
    }

    private static List<State> values(TimeSeries series) {
        return series.getStates().map(TimeSeries.Entry::state).toList();
    }

    private static void await(BlockingQueue<TimeSeries> received, Predicate<TimeSeries> condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (true) {
            TimeSeries series = received.poll(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
            assertNotNull(series, "Expected group forecast was not delivered");
            if (condition.test(series)) {
                return;
            }
        }
    }

    private static void drain(GenericItem item) throws Exception {
        CompletableFuture<@Nullable Void> completed = new CompletableFuture<>();
        item.executeTimeSeriesTask(() -> item.executeTimeSeriesTask(() -> completed.complete(null)));
        completed.get(10, TimeUnit.SECONDS);
    }
}
