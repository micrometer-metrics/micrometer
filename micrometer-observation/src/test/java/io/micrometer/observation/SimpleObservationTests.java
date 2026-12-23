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

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * Tests for {@link SimpleObservation} handler matching and notification order.
 */
class SimpleObservationTests {

    @Test
    void singleMatchingHandlerAmongMultipleConfiguredHandlers() {
        List<String> calls = new ArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(recordingHandler("h1", false, calls));
        registry.observationConfig().observationHandler(recordingHandler("h2", true, calls));
        registry.observationConfig().observationHandler(recordingHandler("h3", false, calls));

        runFullLifecycle(registry);

        assertThat(calls).containsExactly("h2:start", "h2:scopeOpened", "h2:event", "h2:error", "h2:scopeClosed",
                "h2:stop");
    }

    @Test
    void multipleMatchingHandlersWithNonMatchingHandlersInterleaved() {
        List<String> calls = new ArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(recordingHandler("h1", true, calls));
        registry.observationConfig().observationHandler(recordingHandler("h2", false, calls));
        registry.observationConfig().observationHandler(recordingHandler("h3", true, calls));
        registry.observationConfig().observationHandler(recordingHandler("h4", false, calls));

        runFullLifecycle(registry);

        assertThat(calls).containsExactly("h1:start", "h3:start", "h1:scopeOpened", "h3:scopeOpened", "h1:event",
                "h3:event", "h1:error", "h3:error", "h3:scopeClosed", "h1:scopeClosed", "h3:stop", "h1:stop");
    }

    @Test
    void threeMatchingHandlersPreserveForwardAndReverseOrder() {
        List<String> calls = new ArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(recordingHandler("h1", true, calls));
        registry.observationConfig().observationHandler(recordingHandler("h2", true, calls));
        registry.observationConfig().observationHandler(recordingHandler("h3", true, calls));

        runFullLifecycle(registry);

        assertThat(calls).containsExactly("h1:start", "h2:start", "h3:start", "h1:scopeOpened", "h2:scopeOpened",
                "h3:scopeOpened", "h1:event", "h2:event", "h3:event", "h1:error", "h2:error", "h3:error",
                "h3:scopeClosed", "h2:scopeClosed", "h1:scopeClosed", "h3:stop", "h2:stop", "h1:stop");
    }

    @Test
    void noMatchingHandlersDoesNotInvokeAnyHandler() {
        List<String> calls = new ArrayList<>();
        ObservationRegistry registry = ObservationRegistry.create();
        registry.observationConfig().observationHandler(recordingHandler("h1", false, calls));
        registry.observationConfig().observationHandler(recordingHandler("h2", false, calls));

        runFullLifecycle(registry);

        assertThat(calls).isEmpty();
    }

    private static void runFullLifecycle(ObservationRegistry registry) {
        Observation observation = Observation.start("test", registry);
        try (Observation.Scope ignored = observation.openScope()) {
            observation.event(Observation.Event.of("evt"));
            observation.error(new RuntimeException("boom"));
        }
        observation.stop();
    }

    private static ObservationHandler<Observation.Context> recordingHandler(String id, boolean supports,
            List<String> calls) {
        return new ObservationHandler<Observation.Context>() {
            @Override
            public boolean supportsContext(Observation.Context context) {
                return supports;
            }

            @Override
            public void onStart(Observation.Context context) {
                calls.add(id + ":start");
            }

            @Override
            public void onError(Observation.Context context) {
                calls.add(id + ":error");
            }

            @Override
            public void onEvent(Observation.Event event, Observation.Context context) {
                calls.add(id + ":event");
            }

            @Override
            public void onScopeOpened(Observation.Context context) {
                calls.add(id + ":scopeOpened");
            }

            @Override
            public void onScopeClosed(Observation.Context context) {
                calls.add(id + ":scopeClosed");
            }

            @Override
            public void onStop(Observation.Context context) {
                calls.add(id + ":stop");
            }
        };
    }

}
