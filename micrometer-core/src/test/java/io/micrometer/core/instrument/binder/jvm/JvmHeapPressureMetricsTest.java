/*
 * Copyright 2026 VMware, Inc.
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
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIf;

import javax.management.ListenerNotFoundException;
import javax.management.NotificationEmitter;
import javax.management.NotificationListener;
import javax.management.openmbean.CompositeData;
import java.lang.management.GarbageCollectorMXBean;
import java.lang.management.ManagementFactory;
import java.lang.management.MemoryPoolMXBean;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.awaitility.Awaitility.await;

/**
 * Tests for {@link JvmHeapPressureMetrics}.
 */
@GcTest
class JvmHeapPressureMetricsTest {

    SimpleMeterRegistry registry = new SimpleMeterRegistry();

    JvmHeapPressureMetrics binder = new JvmHeapPressureMetrics();

    @AfterEach
    void cleanUp() {
        binder.close();
    }

    @Test
    @EnabledIf(value = "io.micrometer.core.instrument.binder.jvm.JvmGcMetricsTest#isPauseCyclesGc",
            disabledReason = "only some collectors send notifications without memory pool sizes")
    void usageAfterGcIsNotChangedByNotificationsWithoutMemoryPoolSizes() {
        binder.bindTo(registry);
        Gauge usageAfterGc = registry.get("jvm.memory.usage.after.gc").gauge();
        Set<String> longLivedPoolNames = JvmMemory.getLongLivedHeapPools()
            .map(MemoryPoolMXBean::getName)
            .collect(Collectors.toSet());

        // On HotSpot, the listeners of a collector are called one at a time, in
        // registration order. This listener is registered after the ones of the
        // binder, so it sees the value the binder set for each notification.
        List<UsageAfterGc> usagesAfterGc = new CopyOnWriteArrayList<>();
        NotificationListener usageRecordingListener = (notification, handback) -> {
            Map<String, MemoryUsage> after = GarbageCollectionNotificationInfo
                .from((CompositeData) notification.getUserData())
                .getGcInfo()
                .getMemoryUsageAfterGc();
            long used = longLivedPoolNames.stream()
                .mapToLong(pool -> Objects.requireNonNull(after.get(pool)).getUsed())
                .sum();
            long max = longLivedPoolNames.stream()
                .mapToLong(pool -> Objects.requireNonNull(after.get(pool)).getMax())
                .sum();
            usagesAfterGc.add(new UsageAfterGc(used, max, usageAfterGc.value()));
        };
        Collection<Runnable> notificationListenerCleanUpRunnables = new ArrayList<>();
        for (GarbageCollectorMXBean gcBean : ManagementFactory.getGarbageCollectorMXBeans()) {
            if (!(gcBean instanceof NotificationEmitter)) {
                continue;
            }
            NotificationEmitter notificationEmitter = (NotificationEmitter) gcBean;
            notificationEmitter.addNotificationListener(usageRecordingListener, notification -> notification.getType()
                .equals(GarbageCollectionNotificationInfo.GARBAGE_COLLECTION_NOTIFICATION), null);
            notificationListenerCleanUpRunnables.add(() -> {
                try {
                    notificationEmitter.removeNotificationListener(usageRecordingListener);
                }
                catch (ListenerNotFoundException ignore) {
                    // best effort listener removal
                }
            });
        }

        try {
            // ZGC and Shenandoah send "Pauses" notifications in which the size of every
            // memory pool is 0. Wait for one after a notification with a non-zero usage,
            // and for at least two notifications with pool sizes.
            await().atMost(5, TimeUnit.SECONDS).untilAsserted(() -> {
                System.gc();
                assertThat(hasNotificationsToCheck(usagesAfterGc)).isTrue();
            });
        }
        finally {
            notificationListenerCleanUpRunnables.forEach(Runnable::run);
        }

        List<UsageAfterGc> recorded = new ArrayList<>(usagesAfterGc);
        for (int i = 0; i < recorded.size(); i++) {
            UsageAfterGc usage = recorded.get(i);
            assertThat(usage.value).as("value after notification %d", i).isBetween(0.0, 1.0);
            if (usage.max > 0) {
                assertThat(usage.value).as("value after notification %d", i).isEqualTo((double) usage.used / usage.max);
            }
            else if (i > 0) {
                assertThat(usage.value).as("value after notification %d without pool sizes", i)
                    .isEqualTo(recorded.get(i - 1).value);
            }
        }
    }

    private static boolean hasNotificationsToCheck(List<UsageAfterGc> usagesAfterGc) {
        int notificationsWithPoolSizes = 0;
        boolean lastUsageWithPoolSizesIsNonZero = false;
        boolean notificationWithoutPoolSizesAfterNonZeroUsage = false;
        for (UsageAfterGc usage : usagesAfterGc) {
            if (usage.max > 0) {
                notificationsWithPoolSizes++;
                lastUsageWithPoolSizesIsNonZero = usage.used > 0;
            }
            else if (lastUsageWithPoolSizesIsNonZero) {
                notificationWithoutPoolSizesAfterNonZeroUsage = true;
            }
        }
        return notificationsWithPoolSizes > 1 && notificationWithoutPoolSizesAfterNonZeroUsage;
    }

    private static class UsageAfterGc {

        private final long used;

        private final long max;

        private final double value;

        UsageAfterGc(long used, long max, double value) {
            this.used = used;
            this.max = max;
            this.value = value;
        }

    }

}
