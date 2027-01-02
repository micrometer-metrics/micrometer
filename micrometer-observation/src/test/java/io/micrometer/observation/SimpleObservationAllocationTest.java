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
package io.micrometer.observation;

import com.sun.management.ThreadMXBean;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.DisabledIfSystemProperty;

import java.lang.management.ManagementFactory;

import static io.micrometer.observation.SimpleObservationAllocationTest.JAVA_VM_NAME_J9_REGEX;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * Test expected allocation (or lack thereof) for hot paths in {@link SimpleObservation}
 * and {@link ObservationRegistry.ObservationConfig}.
 */
@DisabledIfSystemProperty(named = "java.vm.name", matches = JAVA_VM_NAME_J9_REGEX,
        disabledReason = "Sun ThreadMXBean with allocation counter not available on J9 JVM")
class SimpleObservationAllocationTest {

    // Should match "Eclipse OpenJ9 VM" and "IBM J9 VM"
    static final String JAVA_VM_NAME_J9_REGEX = ".*J9 VM$";

    static final ThreadMXBean threadMXBean = (ThreadMXBean) ManagementFactory.getThreadMXBean();

    static final Observation.Event TEST_EVENT = Observation.Event.of("event");

    @SuppressWarnings("StaticAssignmentOfThrowable")
    static final RuntimeException TEST_ERROR = new RuntimeException("boom");

    static final ObservationHandler<Observation.Context> MATCHING_HANDLER = context -> true;

    static final ObservationHandler<Observation.Context> SECOND_MATCHING_HANDLER = context -> true;

    static final ObservationHandler<Observation.Context> NON_MATCHING_HANDLER = context -> false;

    static final ObservationFilter IDENTITY_FILTER = context -> context;

    static final ObservationPredicate ALWAYS_ENABLED = (name, ctx) -> true;

    static final ObservationConvention<Observation.Context> DEFAULT_CONVENTION = new ObservationConvention<Observation.Context>() {
        @Override
        public boolean supportsContext(Observation.Context context) {
            return true;
        }
    };

    static final GlobalObservationConvention<Observation.Context> NON_MATCHING_CONVENTION = new GlobalObservationConvention<Observation.Context>() {
        @Override
        public boolean supportsContext(Observation.Context ctx) {
            return false;
        }
    };

    /**
     * Number of bytes allocated when constructing a {@link SimpleObservation} with no
     * handler array. Measured programmatically since object size can vary by JVM and
     * configuration.
     */
    static long newSimpleObservationBytes;

    @BeforeAll
    static void setup() {
        ObservationRegistry warmupRegistry = ObservationRegistry.create();
        Observation.Context warmupContext = new Observation.Context();
        warmupLifecycle(warmupRegistry, warmupContext);

        warmupRegistry.observationConfig().observationPredicate(ALWAYS_ENABLED);
        warmupRegistry.observationConfig().observationConvention(NON_MATCHING_CONVENTION);
        warmupRegistry.observationConfig().isObservationEnabled("warmup", warmupContext);
        warmupRegistry.observationConfig().getObservationConvention(warmupContext, DEFAULT_CONVENTION);

        warmupRegistry.observationConfig().observationHandler(MATCHING_HANDLER);
        warmupLifecycle(warmupRegistry, warmupContext);

        warmupRegistry.observationConfig().observationHandler(SECOND_MATCHING_HANDLER);
        warmupRegistry.observationConfig().observationFilter(IDENTITY_FILTER);
        warmupLifecycle(warmupRegistry, warmupContext);

        ObservationRegistry emptyRegistry = ObservationRegistry.create();
        Runnable createObservation = () -> new SimpleObservation("obs", emptyRegistry, warmupContext);
        measureAllocatedBytes(createObservation);
        newSimpleObservationBytes = measureAllocatedBytes(createObservation);
    }

    private static void warmupLifecycle(ObservationRegistry registry, Observation.Context context) {
        SimpleObservation observation = new SimpleObservation("warmup", registry, context);
        observation.start();
        observation.error(TEST_ERROR);
        observation.event(TEST_EVENT);
        observation.notifyOnScopeOpened();
        observation.notifyOnScopeClosed();
        observation.stop();
    }

    @SuppressWarnings("deprecation")
    private static long measureAllocatedBytes(Runnable runnable) {
        long currentThreadId = Thread.currentThread().getId();
        long allocatedBytesBefore = threadMXBean.getThreadAllocatedBytes(currentThreadId);

        runnable.run();

        return threadMXBean.getThreadAllocatedBytes(currentThreadId) - allocatedBytesBefore;
    }

    @Test
    void isObservationEnabled_noAllocation() {
        ObservationRegistry registry = ObservationRegistry.create();
        Observation.Context context = new Observation.Context();

        assertNoAllocation(() -> registry.observationConfig().isObservationEnabled("obs", context));

        registry.observationConfig().observationPredicate(ALWAYS_ENABLED);
        assertNoAllocation(() -> registry.observationConfig().isObservationEnabled("obs", context));
    }

    @Test
    void getObservationConvention_noAllocation() {
        ObservationRegistry registry = ObservationRegistry.create();
        Observation.Context context = new Observation.Context();

        assertNoAllocation(() -> registry.observationConfig().getObservationConvention(context, DEFAULT_CONVENTION));

        registry.observationConfig().observationConvention(NON_MATCHING_CONVENTION);
        assertNoAllocation(() -> registry.observationConfig().getObservationConvention(context, DEFAULT_CONVENTION));
    }

    @Test
    void createSimpleObservation_noMatchingHandlers_onlyObservationAllocation() {
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(NON_MATCHING_HANDLER);
        registry.observationConfig().observationHandler(NON_MATCHING_HANDLER);
        Observation.Context context = new Observation.Context();

        assertBytesAllocated(newSimpleObservationBytes, () -> new SimpleObservation("obs", registry, context));
    }

    @Test
    void createSimpleObservation_singleMatchingHandler_onlyObservationAllocation() {
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(NON_MATCHING_HANDLER);
        registry.observationConfig().observationHandler(MATCHING_HANDLER);
        registry.observationConfig().observationHandler(NON_MATCHING_HANDLER);
        Observation.Context context = new Observation.Context();

        assertBytesAllocated(newSimpleObservationBytes, () -> new SimpleObservation("obs", registry, context));
    }

    @Test
    void lifecycleNotifications_noAllocation_zeroHandlers() {
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(NON_MATCHING_HANDLER);
        SimpleObservation observation = new SimpleObservation("obs", registry, new Observation.Context());

        assertLifecycleNoAllocation(observation);
    }

    @Test
    void lifecycleNotifications_noAllocation_singleHandler() {
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(MATCHING_HANDLER);
        SimpleObservation observation = new SimpleObservation("obs", registry, new Observation.Context());

        assertLifecycleNoAllocation(observation);
    }

    @Test
    void lifecycleNotifications_noAllocation_multipleHandlers() {
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(MATCHING_HANDLER);
        registry.observationConfig().observationHandler(SECOND_MATCHING_HANDLER);
        registry.observationConfig().observationFilter(IDENTITY_FILTER);
        SimpleObservation observation = new SimpleObservation("obs", registry, new Observation.Context());

        assertLifecycleNoAllocation(observation);
    }

    private void assertLifecycleNoAllocation(SimpleObservation observation) {
        assertNoAllocation(observation::start);
        assertNoAllocation(() -> observation.error(TEST_ERROR));
        assertNoAllocation(() -> observation.event(TEST_EVENT));
        assertNoAllocation(observation::notifyOnScopeOpened);
        assertNoAllocation(observation::notifyOnScopeClosed);
        assertNoAllocation(observation::stop);
    }

    private void assertBytesAllocated(long bytes, Runnable runnable) {
        assertThat(measureAllocatedBytes(runnable)).isEqualTo(bytes);
    }

    private void assertNoAllocation(Runnable runnable) {
        assertBytesAllocated(0, runnable);
    }

}
