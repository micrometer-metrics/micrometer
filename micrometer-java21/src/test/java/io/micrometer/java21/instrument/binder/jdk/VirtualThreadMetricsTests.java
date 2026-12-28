/*
 * Copyright 2024 VMware, Inc.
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
package io.micrometer.java21.instrument.binder.jdk;

import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.Timer;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledForJreRange;
import org.junit.jupiter.api.condition.JRE;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.*;

import static java.util.concurrent.TimeUnit.MILLISECONDS;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * Tests for {@link VirtualThreadMetrics}.
 *
 * @author Artyom Gabeev
 * @author Jonatan Ivanov
 */
class VirtualThreadMetricsTests {

    private static final Tags TAGS = Tags.of("k", "v");

    private SimpleMeterRegistry registry;

    private VirtualThreadMetrics virtualThreadMetrics;

    @BeforeEach
    void setUp() {
        registry = new SimpleMeterRegistry();
        virtualThreadMetrics = new VirtualThreadMetrics(TAGS);
        virtualThreadMetrics.bindTo(registry);
    }

    @AfterEach
    void tearDown() {
        virtualThreadMetrics.close();
    }

    @Test
    void flightRecorderMetersShouldNotBeRegisteredWhenFlightRecorderIsNotAvailable() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        try (VirtualThreadMetrics virtualThreadMetrics = new VirtualThreadMetrics(TAGS, false)) {
            virtualThreadMetrics.bindTo(registry);

            assertThat(registry.find("jvm.threads.virtual.pinned").timer()).isNull();
            assertThat(registry.find("jvm.threads.virtual.submit.failed").counter()).isNull();
        }
    }

    @Test
    @DisabledForJreRange(min = JRE.JAVA_24,
            disabledReason = "It's not easy to test pinning with synchronized block pinning fixed in 24.")
    void pinnedEventsShouldBeRecorded() {
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch latch = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 3; i++) {
                futures.add(executor.submit(() -> pinCurrentThreadAndAwait(latch)));
            }
            sleep(Duration.ofMillis(50)); // the time the threads will be pinned for
            latch.countDown();
            for (Future<?> future : futures) {
                waitFor(future);
            }

            Timer timer = registry.get("jvm.threads.virtual.pinned").tags(TAGS).timer();
            await().atMost(Duration.ofSeconds(2)).until(() -> timer.count() == 3);
            assertThat(timer.max(MILLISECONDS)).isGreaterThan(10);
            assertThat(timer.totalTime(MILLISECONDS)).isGreaterThan(30);
        }
    }

    private void pinCurrentThreadAndAwait(CountDownLatch latch) {
        synchronized (new Object()) { // assumes that synchronized pins the thread
            try {
                if (!latch.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("Timed out waiting for latch");
                }
            }
            catch (InterruptedException e) {
                throw new RuntimeException(e);
            }
        }
    }

    private void sleep(Duration duration) {
        try {
            Thread.sleep(duration);
        }
        catch (InterruptedException e) {
            throw new RuntimeException(e);
        }
    }

    private void waitFor(Future<?> future) {
        try {
            future.get();
        }
        catch (ExecutionException | InterruptedException e) {
            throw new RuntimeException(e);
        }
        finally {
            future.cancel(true);
        }
    }

    @Test
    void defaultConstructorIsUnchanged() {
        try (VirtualThreadMetrics metrics = new VirtualThreadMetrics()) {
            // no exception expected — regression guard for default ctor
        }
    }

    @Test
    void customPinnedThresholdConstructorAcceptsValidDuration() {
        try (VirtualThreadMetrics metrics = new VirtualThreadMetrics(Duration.ofMillis(50))) {
            // no exception expected
        }
    }

    @Test
    void customPinnedThresholdWithTagsConstructorAcceptsValidDuration() {
        try (VirtualThreadMetrics metrics = new VirtualThreadMetrics(Duration.ofMillis(50), Tags.of("k", "v"))) {
            // no exception expected
        }
    }

    @Test
    @SuppressWarnings("NullAway")
    void customPinnedThresholdConstructorRejectsNullThreshold() {
        assertThatThrownBy(() -> new VirtualThreadMetrics((Duration) null)).isInstanceOf(NullPointerException.class);
    }

    @Test
    @SuppressWarnings("NullAway")
    void customPinnedThresholdWithTagsConstructorRejectsNullThreshold() {
        assertThatThrownBy(() -> new VirtualThreadMetrics(null, Tags.empty())).isInstanceOf(NullPointerException.class);
    }

    @Test
    void customPinnedThresholdConstructorRejectsNegativeThreshold() {
        assertThatThrownBy(() -> new VirtualThreadMetrics(Duration.ofMillis(-1)))
            .isInstanceOf(IllegalArgumentException.class);
    }

}
