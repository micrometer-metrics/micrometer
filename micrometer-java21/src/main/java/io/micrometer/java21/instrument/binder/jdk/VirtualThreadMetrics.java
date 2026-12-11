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

import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.binder.BaseUnits;
import io.micrometer.core.instrument.binder.MeterBinder;
import jdk.jfr.FlightRecorder;
import jdk.jfr.consumer.RecordingStream;
import org.jspecify.annotations.Nullable;

import java.io.Closeable;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.lang.management.ManagementFactory;
import java.lang.management.PlatformManagedObject;
import java.time.Duration;
import java.util.Objects;

import static java.util.Collections.emptyList;

/**
 * Metrics instrumentation for Java Virtual Threads.
 * <p>
 * The {@code jvm.threads.virtual.pinned} and {@code jvm.threads.virtual.submit.failed}
 * meters use JDK Flight Recorder events. They are not registered when Flight Recorder is
 * not available, for example in a GraalVM native image that was built without
 * {@code --enable-monitoring=jfr}.
 *
 * @author Artyom Gabeev
 * @see <a href="https://openjdk.org/jeps/425#JDK-Flight-Recorder-JFR">JEP 425</a>
 * @see <a href=
 * "https://www.oracle.com/java/technologies/javase/24-relnote-issues.html#JDK-8338890">jdk.management.VirtualThreadSchedulerMXBean</a>
 * @since 1.14.0
 */
public class VirtualThreadMetrics implements MeterBinder, Closeable {

    private static final String PINNED_EVENT = "jdk.VirtualThreadPinned";

    private static final String SUBMIT_FAILED_EVENT = "jdk.VirtualThreadSubmitFailed";

    private static final Duration DEFAULT_MAX_AGE = Duration.ofSeconds(5);

    private static final long DEFAULT_MAX_SIZE_BYTES = 10L * 1024 * 1024;

    private static final Duration DEFAULT_PINNED_THRESHOLD = Duration.ofMillis(20);

    private static final String LIVE_THREADS_DESCRIPTION = "Approximate current number of virtual threads that are unfinished";

    private static final String METER_NAME_PREFIX = "jvm.threads.virtual.";

    private final @Nullable RecordingStream recordingStream;

    private final Iterable<Tag> tags;

    public VirtualThreadMetrics() {
        this(new RecordingConfig(), emptyList());
    }

    public VirtualThreadMetrics(Iterable<Tag> tags) {
        this(new RecordingConfig(), tags);
    }

    /**
     * Creates a new {@code VirtualThreadMetrics} with the specified JFR pinned-event
     * threshold. Events shorter than the threshold will not be recorded by JFR.
     * @param pinnedThreshold minimum duration a virtual thread must be pinned before the
     * JFR event is emitted; must not be {@code null} or negative
     * @since 1.18.0
     */
    public VirtualThreadMetrics(Duration pinnedThreshold) {
        this(new RecordingConfig(DEFAULT_MAX_AGE, DEFAULT_MAX_SIZE_BYTES, pinnedThreshold), emptyList());
    }

    /**
     * Creates a new {@code VirtualThreadMetrics} with the specified JFR pinned-event
     * threshold and tags. Events shorter than the threshold will not be recorded by JFR.
     * @param pinnedThreshold minimum duration a virtual thread must be pinned before the
     * JFR event is emitted; must not be {@code null} or negative
     * @param tags tags to apply to all meters registered by this binder
     * @since 1.18.0
     */
    public VirtualThreadMetrics(Duration pinnedThreshold, Iterable<Tag> tags) {
        this(new RecordingConfig(DEFAULT_MAX_AGE, DEFAULT_MAX_SIZE_BYTES, pinnedThreshold), tags);
    }

    private VirtualThreadMetrics(RecordingConfig config, Iterable<Tag> tags) {
        this(config, tags, FlightRecorder.isAvailable());
    }

    // VisibleForTesting
    VirtualThreadMetrics(Iterable<Tag> tags, boolean flightRecorderAvailable) {
        this(new RecordingConfig(), tags, flightRecorderAvailable);
    }

    private VirtualThreadMetrics(RecordingConfig config, Iterable<Tag> tags, boolean flightRecorderAvailable) {
        this.recordingStream = flightRecorderAvailable ? createRecordingStream(config) : null;
        this.tags = tags;
    }

    @Override
    public void bindTo(MeterRegistry registry) {
        if (recordingStream != null) {
            bindFlightRecorderEvents(registry, recordingStream);
        }

        bindVirtualThreadSchedulerMXBean(registry);
    }

    private void bindFlightRecorderEvents(MeterRegistry registry, RecordingStream recordingStream) {
        Timer pinnedTimer = Timer.builder(METER_NAME_PREFIX + "pinned")
            .description("The duration while the virtual thread was pinned without releasing its platform thread")
            .tags(tags)
            .register(registry);

        Counter submitFailedCounter = Counter.builder(METER_NAME_PREFIX + "submit.failed")
            .description("The number of events when starting or unparking a virtual thread failed")
            .tags(tags)
            .register(registry);

        recordingStream.onEvent(PINNED_EVENT, event -> pinnedTimer.record(event.getDuration()));
        recordingStream.onEvent(SUBMIT_FAILED_EVENT, event -> submitFailedCounter.increment());
    }

    private void bindVirtualThreadSchedulerMXBean(MeterRegistry registry) {
        try {
            Class<? extends PlatformManagedObject> clazz = Class.forName("jdk.management.VirtualThreadSchedulerMXBean")
                .asSubclass(PlatformManagedObject.class);
            PlatformManagedObject platformMXBean = ManagementFactory.getPlatformMXBean(clazz);

            MethodHandle getParallelism = MethodHandles.publicLookup()
                .findVirtual(clazz, "getParallelism", MethodType.methodType(int.class));
            MethodHandle getPoolSize = MethodHandles.publicLookup()
                .findVirtual(clazz, "getPoolSize", MethodType.methodType(int.class));
            MethodHandle getMountedVirtualThreadCount = MethodHandles.publicLookup()
                .findVirtual(clazz, "getMountedVirtualThreadCount", MethodType.methodType(int.class));
            MethodHandle getQueuedVirtualThreadCount = MethodHandles.publicLookup()
                .findVirtual(clazz, "getQueuedVirtualThreadCount", MethodType.methodType(long.class));

            Gauge.builder(METER_NAME_PREFIX + "parallelism", platformMXBean, o -> invoke(getParallelism, o))
                .description("Virtual thread scheduler's target parallelism")
                .register(registry);

            Gauge.builder(METER_NAME_PREFIX + "pool.size", platformMXBean, o -> invoke(getPoolSize, o))
                .baseUnit(BaseUnits.THREADS)
                .description(
                        "Current number of platform threads that the scheduler has started but have not terminated; -1 if not known.")
                .register(registry);

            Gauge.builder(METER_NAME_PREFIX + "live", platformMXBean, o -> invoke(getMountedVirtualThreadCount, o))
                .tag("scheduling.status", "mounted")
                .baseUnit(BaseUnits.THREADS)
                .description(LIVE_THREADS_DESCRIPTION)
                .register(registry);

            Gauge.builder(METER_NAME_PREFIX + "live", platformMXBean, o -> invoke(getQueuedVirtualThreadCount, o))
                .tag("scheduling.status", "queued")
                .baseUnit(BaseUnits.THREADS)
                .description(LIVE_THREADS_DESCRIPTION)
                .register(registry);
        }
        catch (ClassNotFoundException | ClassCastException | NoSuchMethodException | IllegalAccessException
                | IllegalArgumentException ignored) {
            // cannot instrument VirtualThreadSchedulerMXBean
        }
    }

    private <T> double invoke(MethodHandle methodHandle, T arg) {
        try {
            return (double) methodHandle.invoke(arg);
        }
        catch (Throwable t) {
            throw new RuntimeException(t);
        }
    }

    private RecordingStream createRecordingStream(RecordingConfig config) {
        RecordingStream recordingStream = new RecordingStream();
        recordingStream.enable(PINNED_EVENT).withThreshold(config.pinnedThreshold);
        recordingStream.enable(SUBMIT_FAILED_EVENT);
        recordingStream.setMaxAge(config.maxAge);
        recordingStream.setMaxSize(config.maxSizeBytes);
        recordingStream.startAsync();

        return recordingStream;
    }

    @Override
    public void close() {
        if (recordingStream != null) {
            recordingStream.close();
        }
    }

    private record RecordingConfig(Duration maxAge, long maxSizeBytes, Duration pinnedThreshold) {
        private RecordingConfig() {
            this(DEFAULT_MAX_AGE, DEFAULT_MAX_SIZE_BYTES, DEFAULT_PINNED_THRESHOLD);
        }

        private RecordingConfig {
            Objects.requireNonNull(maxAge, "maxAge parameter must not be null");
            Objects.requireNonNull(pinnedThreshold, "pinnedThreshold must not be null");
            if (maxSizeBytes < 0) {
                throw new IllegalArgumentException("maxSizeBytes must be positive");
            }
            if (pinnedThreshold.isNegative()) {
                throw new IllegalArgumentException("pinnedThreshold must not be negative");
            }
        }
    }

}
