/*
 * Copyright 2020 VMware, Inc.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package io.micrometer.core.instrument.binder.jvm;

import com.sun.management.GarbageCollectionNotificationInfo;
import com.tngtech.archunit.base.DescribedPredicate;
import com.tngtech.archunit.core.domain.JavaClasses;
import com.tngtech.archunit.core.importer.ClassFileImporter;
import com.tngtech.archunit.lang.ArchRule;
import io.micrometer.core.Issue;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.binder.jvm.JvmGcMetrics.GcMetricsNotificationListener;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledForJreRange;
import org.junit.jupiter.api.condition.EnabledIf;
import org.junit.jupiter.api.condition.JRE;

import javax.management.ListenerNotFoundException;
import javax.management.Notification;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import java.lang.ref.WeakReference;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryManagerMXBean;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.tngtech.archunit.core.domain.JavaClass.Predicates.resideInAPackage;
import static com.tngtech.archunit.lang.syntax.ArchRuleDefinition.methods;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Tests for {@link JvmGcMetrics}.
 *
 * @author Johnny Lim
 */
@GcTest
class JvmGcMetricsTest {

    private static final Tags DEFAULT_TAGS = Tags.of("key", "value");

    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    JvmGcMetrics binder = new JvmGcMetrics(DEFAULT_TAGS);

    @AfterEach
    void cleanUp() {
        binder.close();
    }

    @Test
    void noJvmImplementationSpecificApiSignatures() {
        JavaClasses importedClasses = new ClassFileImporter()
            .importPackages("io.micrometer.core.instrument.binder.jvm");

        ArchRule noSunManagementInMethodSignatures = methods().should()
            .notHaveRawReturnType(resideInAPackage("com.sun.management.."))
            .andShould()
            .notHaveRawParameterTypes(DescribedPredicate.anyElementThat(resideInAPackage("com.sun.management..")));

        noSunManagementInMethodSignatures.check(importedClasses);
    }

    @Test
    void gcMetricsAvailableAfterGc() {
        binder.bindTo(registry);
        // GC notifications are posted and processed asynchronously. We must assert all
        // metrics inside the await block to avoid race conditions where some metrics are
        // not yet updated when the await block exits early (e.g. if a different GC
        // notification triggers it).
        // We also trigger System.gc() inside the await block because generational GCs
        // require multiple cycles to promote objects to the long-lived pool.
        await().atMost(5, TimeUnit.SECONDS).alias("NotificationListener takes time after GC").untilAsserted(() -> {
            System.gc();
            assertThat(registry.get("jvm.gc.live.data.size").gauge().value()).isPositive();
            assertThat(registry.get("jvm.gc.memory.allocated").counter().count()).isPositive();
            assertThat(registry.get("jvm.gc.max.data.size").gauge().value()).isPositive();
            Timer gcTimer = registry.get("jvm.gc.pause").tag("cause", "System.gc()").timer();
            assertThat(gcTimer).isNotNull();
            assertThat(gcTimer.count()).isPositive();
            assertThat(gcTimer.getId().getTag("gc")).isNotBlank();
            assertThat(gcTimer.getId().getTag("key")).isEqualTo("value");
            assertThat(gcTimer.getId().getTag("action")).isNotBlank();
        });

        if (!binder.isGenerationalGc) {
            return;
        }
        // cannot guarantee an object was promoted, so cannot check for positive count
        assertThat(registry.find("jvm.gc.memory.promoted").counter()).isNotNull();
    }

    @Test
    @EnabledForJreRange(min = JRE.JAVA_26)
    void gcCpuTimeAvailable() {
        binder.bindTo(registry);
        // ensure some GC time has been spent
        System.gc();

        assertThat(registry.get("jvm.gc.cpu.time").functionCounter().count()).isPositive();
    }

    @Test
    @EnabledForJreRange(max = JRE.JAVA_25)
    void gcCpuTimeNotAvailable() {
        binder.bindTo(registry);
        // ensure some GC time has been spent
        System.gc();

        assertThat(registry.find("jvm.gc.cpu.time").functionCounter()).isNull();
    }

    @Test
    @EnabledIf(value = "isPauseCyclesGc", disabledReason = "test only works with certain collectors")
    // available for some platforms and distributions earlier, but broadest availability
    // in an LTS is 17
    @EnabledForJreRange(min = JRE.JAVA_17)
    void gcTimingIsCorrectForPauseCycleCollectors() {
        // Try to reduce chances for GCs to happen between collecting initial values and
        // binding metrics.
        System.gc();

        // get initial GC timing metrics from JMX, if any
        // GC could have happened before this test due to testing infrastructure
        // If it did, it will not be captured in the metrics
        long initialPauseCount = 0;
        long initialPauseTimeMs = 0;
        long initialConcurrentCount = 0;
        long initialConcurrentTimeMs = 0;
        for (GarbageCollectorMXBean mbean : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (mbean.getName().contains("Pauses")) {
                initialPauseCount += mbean.getCollectionCount();
                initialPauseTimeMs += mbean.getCollectionTime();
            }
            else if (mbean.getName().contains("Cycles")) {
                initialConcurrentCount += mbean.getCollectionCount();
                initialConcurrentTimeMs += mbean.getCollectionTime();
            }
        }

        // bind to start tracking GC metrics with Micrometer
        binder.bindTo(registry);
        // cause GC to record new metrics
        System.gc();

        checkPhaseCountAndCollectionTime(initialPauseCount, initialConcurrentCount, initialPauseTimeMs,
                initialConcurrentTimeMs);
    }

    static boolean isPauseCyclesGc() {
        return ManagementFactory.getGarbageCollectorMXBeans()
            .stream()
            .map(MemoryManagerMXBean::getName)
            .anyMatch(name -> name.contains("Pauses"));
    }

    @Test
    @Issue("gh-2872")
    void sizeMetricsNotSetToZero() throws InterruptedException {
        binder.bindTo(registry);
        GcMetricsNotificationListener gcMetricsNotificationListener = binder.gcNotificationListener;
        NotificationCapturingListener capturingListener = new NotificationCapturingListener();
        Collection<Runnable> notificationListenerCleanUpRunnables = new ArrayList<>();

        // register capturing notification listener
        for (GarbageCollectorMXBean gcBean : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (!(gcBean instanceof NotificationEmitter)) {
                continue;
            }
            NotificationEmitter notificationEmitter = (NotificationEmitter) gcBean;
            notificationEmitter.addNotificationListener(capturingListener, notification -> notification.getType()
                .equals(GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION), null);
            notificationListenerCleanUpRunnables.add(() -> {
                try {
                    notificationEmitter.removeNotificationListener(capturingListener);
                }
                catch (ListenerNotFoundException ignore) {
                    // best effort listener removal
                }
            });
        }

        try {
            // capture real gc notifications
            System.gc();
            // reduce flakiness by sleeping to give time for gc notifications to be sent
            // to listeners.
            // note: we cannot just wait for any notification because we don't know how
            // many notifications to expect.
            // this can still be flawed if we didn't wait for all notifications and
            // proceed with assertions on an
            // incomplete set of notifications.
            Thread.sleep(100);
            List<Notification> notifications = capturingListener.getNotifications();
            assertThat(notifications).isNotEmpty();
            // replay each notification and check size metrics not set to zero
            for (Notification notification : notifications) {
                gcMetricsNotificationListener.handleNotification(notification, new Object());
                assertThat(registry.get("jvm.gc.live.data.size").gauge().value()).isPositive();
                assertThat(registry.get("jvm.gc.max.data.size").gauge().value()).isPositive();
            }
        }
        finally {
            notificationListenerCleanUpRunnables.forEach(Runnable::run);
        }
    }

    @Test
    @Issue("gh-3601")
    void gaugesStayAvailableWhenBoundToMultipleRegistries() {
        SimpleMeterRegistry other = new SimpleMeterRegistry();
        binder.bindTo(registry);
        binder.bindTo(other);

        // The gauges reference their state weakly: collect until a weakly referenced
        // object is gone, so state that only the gauges referenced would be too.
        WeakReference<Object> sentinel = new WeakReference<>(new Object());
        await().atMost(5, TimeUnit.SECONDS).until(() -> {
            System.gc();
            return sentinel.get() == null;
        });

        for (MeterRegistry bound : Arrays.asList(registry, other)) {
            assertThat(bound.get("jvm.gc.live.data.size").gauge().value()).isNotNaN();
            assertThat(bound.get("jvm.gc.max.data.size").gauge().value()).isPositive();
        }
    }

    @Test
    @Issue("gh-3601")
    void countersUpdatedInEveryRegistry() {
        SimpleMeterRegistry other = new SimpleMeterRegistry();
        binder.bindTo(registry);
        binder.bindTo(other);

        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            System.gc();
            for (MeterRegistry bound : Arrays.asList(registry, other)) {
                assertThat(bound.get("jvm.gc.memory.allocated").counter().count()).isPositive();
                assertThat(gcTimerCount(bound)).isPositive();
            }
        });
    }

    @Test
    @Issue("gh-3601")
    void everyBindingCountsTheSameDeltas() throws InterruptedException {
        SimpleMeterRegistry other = new SimpleMeterRegistry();
        SimpleMeterRegistry alone = new SimpleMeterRegistry();
        binder.bindTo(registry);
        binder.bindTo(other);
        JvmGcMetrics reference = new JvmGcMetrics(DEFAULT_TAGS);
        reference.bindTo(alone);
        List<GcMetricsNotificationListener> listeners = new ArrayList<>(binder.gcNotificationListeners);
        listeners.addAll(reference.gcNotificationListeners);
        assertThat(listeners).hasSize(3);
        // Detach every listener from the JVM, then replay the same notifications to each.
        binder.close();
        reference.close();
        List<Notification> notifications = captureGcNotifications();

        // The first pass aligns the allocation pool state of the listeners, which real
        // notifications before close may have left apart; the second pass is compared.
        replay(notifications, listeners);
        double[] allocatedBefore = allocated(registry, other, alone);
        double[] promotedBefore = promoted(registry, other, alone);
        replay(notifications, listeners);
        double[] allocatedAfter = allocated(registry, other, alone);
        double[] promotedAfter = promoted(registry, other, alone);

        double expectedAllocated = allocatedAfter[2] - allocatedBefore[2];
        assertThat(allocatedAfter[0] - allocatedBefore[0]).isEqualTo(expectedAllocated);
        assertThat(allocatedAfter[1] - allocatedBefore[1]).isEqualTo(expectedAllocated);
        double expectedPromoted = promotedAfter[2] - promotedBefore[2];
        assertThat(promotedAfter[0] - promotedBefore[0]).isEqualTo(expectedPromoted);
        assertThat(promotedAfter[1] - promotedBefore[1]).isEqualTo(expectedPromoted);
    }

    @Test
    @Issue("gh-3601")
    void closeRemovesTheListenerOfEveryBinding() throws InterruptedException {
        SimpleMeterRegistry other = new SimpleMeterRegistry();
        binder.bindTo(registry);
        binder.bindTo(other);
        binder.close();
        assertThat(binder.gcNotificationListeners).as("a closed binder keeps no listener").isEmpty();
        long countBefore = gcTimerCount(registry);
        long otherCountBefore = gcTimerCount(other);

        // A binder that stays open shows when a collection after close has been notified.
        SimpleMeterRegistry witness = new SimpleMeterRegistry();
        JvmGcMetrics open = new JvmGcMetrics();
        open.bindTo(witness);
        try {
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
                System.gc();
                assertThat(gcTimerCount(witness)).isPositive();
            });
            // give the notification time to reach any listener close left behind
            Thread.sleep(100);
            assertThat(gcTimerCount(registry)).isEqualTo(countBefore);
            assertThat(gcTimerCount(other)).isEqualTo(otherCountBefore);
        }
        finally {
            open.close();
        }
    }

    private static long gcTimerCount(MeterRegistry registry) {
        return registry.find("jvm.gc.pause").timers().stream().mapToLong(Timer::count).sum()
                + registry.find("jvm.gc.concurrent.phase.time").timers().stream().mapToLong(Timer::count).sum();
    }

    private static void replay(List<Notification> notifications, List<GcMetricsNotificationListener> listeners) {
        for (Notification notification : notifications) {
            for (GcMetricsNotificationListener listener : listeners) {
                listener.handleNotification(notification, new Object());
            }
        }
    }

    private static double[] allocated(MeterRegistry... registries) {
        return Arrays.stream(registries).mapToDouble(r -> r.get("jvm.gc.memory.allocated").counter().count()).toArray();
    }

    private static double[] promoted(MeterRegistry... registries) {
        return Arrays.stream(registries).mapToDouble(r -> {
            io.micrometer.core.instrument.Counter promoted = r.find("jvm.gc.memory.promoted").counter();
            return promoted == null ? 0 : promoted.count();
        }).toArray();
    }

    /**
     * Captures the notifications of a {@code System.gc()} with a listener of its own.
     */
    private static List<Notification> captureGcNotifications() throws InterruptedException {
        NotificationCapturingListener capturingListener = new NotificationCapturingListener();
        Collection<Runnable> cleanUp = new ArrayList<>();
        for (GarbageCollectorMXBean gcBean : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (!(gcBean instanceof NotificationEmitter)) {
                continue;
            }
            NotificationEmitter notificationEmitter = (NotificationEmitter) gcBean;
            notificationEmitter.addNotificationListener(capturingListener, notification -> notification.getType()
                .equals(GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION), null);
            cleanUp.add(() -> {
                try {
                    notificationEmitter.removeNotificationListener(capturingListener);
                }
                catch (ListenerNotFoundException ignore) {
                    // best effort listener removal
                }
            });
        }
        try {
            System.gc();
            // as in sizeMetricsNotSetToZero: give the notifications time to arrive
            Thread.sleep(100);
            List<Notification> notifications = new ArrayList<>(capturingListener.getNotifications());
            assertThat(notifications).isNotEmpty();
            return notifications;
        }
        finally {
            cleanUp.forEach(Runnable::run);
        }
    }

    static class NotificationCapturingListener implements NotificationListener {

        private final List<Notification> notifications = new ArrayList<>();

        List<Notification> getNotifications() {
            return Collections.unmodifiableList(notifications);
        }

        @Override
        public void handleNotification(Notification notification, Object handback) {
            notifications.add(notification);
        }

    }

    private void checkPhaseCountAndCollectionTime(long initialPauseCount, long initialConcurrentCount,
            long initialPauseTimeMs, long initialConcurrentTimeMs) {
        await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
            long pauseCount = 0;
            long concurrentCount = 0;
            long pauseTimeMs = 0;
            long concurrentTimeMs = 0;

            // get metrics from JMX again to obtain the difference
            for (GarbageCollectorMXBean mbean : ManagementFactory.getGarbageCollectorMXBeans()) {
                if (mbean.getName().contains("Pauses")) {
                    pauseCount += mbean.getCollectionCount();
                    pauseTimeMs += mbean.getCollectionTime();
                }
                else if (mbean.getName().contains("Cycles")) {
                    concurrentCount += mbean.getCollectionCount();
                    concurrentTimeMs += mbean.getCollectionTime();
                }
            }

            long expectedPauseCount = pauseCount - initialPauseCount;
            long expectedConcurrentCount = concurrentCount - initialConcurrentCount;
            long expectedPauseTimeMs = pauseTimeMs - initialPauseTimeMs;
            long expectedConcurrentTimeMs = concurrentTimeMs - initialConcurrentTimeMs;

            long observedPauseCount = registry.find("jvm.gc.pause").timers().stream().mapToLong(Timer::count).sum();
            long observedConcurrentCount = registry.find("jvm.gc.concurrent.phase.time")
                .timers()
                .stream()
                .mapToLong(Timer::count)
                .sum();
            assertThat(observedPauseCount).isEqualTo(expectedPauseCount);
            assertThat(observedConcurrentCount).isEqualTo(expectedConcurrentCount);

            double observedPauseTimeMs = registry.find("jvm.gc.pause")
                .timers()
                .stream()
                .mapToDouble(timer -> timer.totalTime(TimeUnit.MILLISECONDS))
                .sum();
            double observedConcurrentTimeMs = registry.find("jvm.gc.concurrent.phase.time")
                .timers()
                .stream()
                .mapToDouble(timer -> timer.totalTime(TimeUnit.MILLISECONDS))
                .sum();
            // small difference can happen when less than 1ms timing gets rounded
            assertThat(observedPauseTimeMs).isCloseTo((double) expectedPauseTimeMs, within(1d));
            assertThat(observedConcurrentTimeMs).isCloseTo((double) expectedConcurrentTimeMs, within(1d));
        });
    }

}
