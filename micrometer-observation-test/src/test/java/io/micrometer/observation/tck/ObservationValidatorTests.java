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
package io.micrometer.observation.tck;

import io.micrometer.observation.NullObservation;
import io.micrometer.observation.Observation;
import io.micrometer.observation.Observation.Event;
import io.micrometer.observation.Observation.Scope;
import io.micrometer.observation.ObservationRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Tests for {@link ObservationValidator}.
 *
 * @author Jonatan Ivanov
 * @author Seonghyeok Lee
 */
class ObservationValidatorTests {

    private final ObservationRegistry registry = TestObservationRegistry.create();

    @AfterEach
    void tearDown() {
        // Clean up the thread-local current observation scope after each test to prevent
        // thread pollution and ensure test isolation.
        registry.setCurrentObservationScope(null);
    }

    @Test
    void doubleStartShouldBeInvalid() {
        assertThatThrownBy(() -> Observation.start("test", registry).start())
            .isExactlyInstanceOf(InvalidObservationException.class)
            .hasNoCause()
            .hasMessage("Invalid start: Observation 'test' has already been started")
            .satisfies(exception -> assertThat(exception.toString()).matches(
                    "(?s)^io\\.micrometer\\.observation\\.tck\\.InvalidObservationException: Invalid start: Observation 'test' has already been started\n"
                            + "START: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$doubleStartShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)\n"
                            + "START: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$doubleStartShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)$"));
    }

    @Test
    void stopBeforeStartShouldBeInvalid() {
        assertThatThrownBy(() -> Observation.createNotStarted("test", registry).stop())
            .isExactlyInstanceOf(InvalidObservationException.class)
            .hasNoCause()
            .hasMessage("Invalid stop: Observation 'test' has not been started yet")
            .satisfies(exception -> assertThat(exception.toString()).matches(
                    "(?s)^io\\.micrometer\\.observation\\.tck\\.InvalidObservationException: Invalid stop: Observation 'test' has not been started yet\n"
                            + "STOP: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$stopBeforeStartShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)$"));
    }

    @Test
    void errorBeforeStartShouldBeInvalid() {
        assertThatThrownBy(() -> Observation.createNotStarted("test", registry).error(new RuntimeException()))
            .isExactlyInstanceOf(InvalidObservationException.class)
            .hasNoCause()
            .hasMessage("Invalid error signal: Observation 'test' has not been started yet")
            .satisfies(exception -> assertThat(exception.toString()).matches(
                    "(?s)^io\\.micrometer\\.observation\\.tck\\.InvalidObservationException: Invalid error signal: Observation 'test' has not been started yet\n"
                            + "ERROR: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$errorBeforeStartShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)$"));
    }

    @Test
    void eventBeforeStartShouldBeInvalid() {
        assertThatThrownBy(() -> Observation.createNotStarted("test", registry).event(Event.of("test")))
            .isExactlyInstanceOf(InvalidObservationException.class)
            .hasNoCause()
            .hasMessage("Invalid event signal: Observation 'test' has not been started yet")
            .satisfies(exception -> assertThat(exception.toString()).matches(
                    "(?s)^io\\.micrometer\\.observation\\.tck\\.InvalidObservationException: Invalid event signal: Observation 'test' has not been started yet\n"
                            + "EVENT: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$eventBeforeStartShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)$"));
    }

    @Test
    @SuppressWarnings("resource")
    void scopeBeforeStartShouldBeInvalid() {
        // Since openScope throws an exception, reset and close can't happen
        assertThatThrownBy(() -> Observation.createNotStarted("test", registry).openScope())
            .isExactlyInstanceOf(InvalidObservationException.class)
            .hasNoCause()
            .hasMessage("Invalid scope opening: Observation 'test' has not been started yet")
            .satisfies(exception -> assertThat(exception.toString()).matches(
                    "(?s)^io\\.micrometer\\.observation\\.tck\\.InvalidObservationException: Invalid scope opening: Observation 'test' has not been started yet\n"
                            + "SCOPE_OPEN: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$scopeBeforeStartShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)$"));
    }

    @Test
    void observeAfterStartShouldBeInvalid() {
        assertThatThrownBy(() -> Observation.start("test", registry).observe(() -> ""))
            .isExactlyInstanceOf(InvalidObservationException.class)
            .hasNoCause()
            .hasMessage("Invalid start: Observation 'test' has already been started")
            .satisfies(exception -> assertThat(exception.toString()).matches(
                    "(?s)^io\\.micrometer\\.observation\\.tck\\.InvalidObservationException: Invalid start: Observation 'test' has already been started\n"
                            + "START: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$observeAfterStartShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)\n"
                            + "START: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$observeAfterStartShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)$"));
    }

    @Test
    void doubleStopShouldBeInvalid() {
        assertThatThrownBy(() -> {
            Observation observation = Observation.start("test", registry);
            observation.stop();
            observation.stop();
        }).isExactlyInstanceOf(InvalidObservationException.class)
            .hasNoCause()
            .hasMessage("Invalid stop: Observation 'test' has already been stopped")
            .satisfies(exception -> assertThat(exception.toString()).matches(
                    "(?s)^io\\.micrometer\\.observation\\.tck\\.InvalidObservationException: Invalid stop: Observation 'test' has already been stopped\n"
                            + "START: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$doubleStopShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)\n"
                            + "STOP: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$doubleStopShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)\n"
                            + "STOP: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$doubleStopShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)$"));
    }

    @Test
    void errorAfterStopShouldBeInvalid() {
        assertThatThrownBy(() -> {
            Observation observation = Observation.start("test", registry);
            observation.stop();
            observation.error(new RuntimeException());
        }).isExactlyInstanceOf(InvalidObservationException.class)
            .hasNoCause()
            .hasMessage("Invalid error signal: Observation 'test' has already been stopped")
            .satisfies(exception -> assertThat(exception.toString()).matches(
                    "(?s)^io\\.micrometer\\.observation\\.tck\\.InvalidObservationException: Invalid error signal: Observation 'test' has already been stopped\n"
                            + "START: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$errorAfterStopShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)\n"
                            + "STOP: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$errorAfterStopShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)\n"
                            + "ERROR: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$errorAfterStopShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)$"));
    }

    @Test
    void eventAfterStopShouldBeInvalid() {
        assertThatThrownBy(() -> {
            Observation observation = Observation.start("test", registry);
            observation.stop();
            observation.event(Event.of("test"));
        }).isExactlyInstanceOf(InvalidObservationException.class)
            .hasNoCause()
            .hasMessage("Invalid event signal: Observation 'test' has already been stopped")
            .satisfies(exception -> assertThat(exception.toString()).matches(
                    "(?s)^io\\.micrometer\\.observation\\.tck\\.InvalidObservationException: Invalid event signal: Observation 'test' has already been stopped\n"
                            + "START: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$eventAfterStopShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)\n"
                            + "STOP: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$eventAfterStopShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)\n"
                            + "EVENT: io\\.micrometer\\.observation\\.tck\\.ObservationValidatorTests\\.lambda\\$eventAfterStopShouldBeInvalid\\$\\d+\\(ObservationValidatorTests\\.java:\\d+\\)$"));
    }

    @Test
    void scopeOpenAfterStopShouldBeValid() {
        Observation observation = Observation.start("test", registry);
        observation.stop();
        Scope scope = observation.openScope();

        // The scope should be closed to clear its entry in the static
        // localObservationScope in the SimpleObservationRegistry. Otherwise, it will
        // pollute it and could affect other tests.
        scope.close();
    }

    @Test
    void scopeCloseAfterStopShouldBeValid() {
        Observation observation = Observation.start("test", registry);
        Scope scope = observation.openScope();
        observation.stop();
        scope.close();
    }

    @Test
    void startEventStopShouldBeValid() {
        Observation.start("test", registry).event(Event.of("test")).stop();
    }

    @Test
    void startEventErrorStopShouldBeValid() {
        Observation.start("test", registry).event(Event.of("test")).error(new RuntimeException()).stop();
    }

    @Test
    void startErrorEventStopShouldBeValid() {
        Observation.start("test", registry).error(new RuntimeException()).event(Event.of("test")).stop();
    }

    @Test
    void startScopeEventStopShouldBeValid() {
        Observation observation = Observation.start("test", registry);
        observation.openScope().close();
        observation.event(Event.of("test"));
        observation.stop();
    }

    @Test
    void startScopeEventErrorStopShouldBeValid() {
        Observation observation = Observation.start("test", registry);
        Scope scope = observation.openScope();
        observation.event(Event.of("test"));
        observation.error(new RuntimeException());
        scope.close();
        observation.stop();
    }

    @Test
    void startScopeErrorEventStopShouldBeValid() {
        Observation observation = Observation.start("test", registry);
        Scope scope = observation.openScope();
        observation.error(new RuntimeException());
        observation.event(Event.of("test"));
        scope.close();
        observation.stop();
    }

    @Test
    void startErrorErrorStopShouldBeValid() {
        Observation.start("test", registry).error(new RuntimeException()).error(new RuntimeException()).stop();
    }

    @Test
    @SuppressWarnings("resource")
    void nullObservationShouldBeIgnored() {
        new NullObservation(registry).openScope();
    }

    @Test
    void capabilitiesCanBeDisabledUsingTheBuilder() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateObservationsWithTheSameNameHavingTheSameSetOfLowCardinalityKeys(false)
            .build();
        Observation.createNotStarted("test", registry).lowCardinalityKeyValue("key1", "value1").start().stop();
        Observation.createNotStarted("test", registry).start().stop();
        Observation.createNotStarted("test", registry).lowCardinalityKeyValue("key2", "value2").start().stop();
    }

    @Test
    void observationsWithTheSameNameShouldHaveTheSameSetOfLowCardinalityKeysNotValidatedByDefaultUsingCreate() {
        TestObservationRegistry registry = TestObservationRegistry.create();

        Observation.createNotStarted("test", registry).lowCardinalityKeyValue("key1", "value1").start().stop();
        Observation.createNotStarted("test", registry).start().stop();
        Observation.createNotStarted("test", registry).lowCardinalityKeyValue("key2", "value2").start().stop();
    }

    @Test
    void observationsWithTheSameNameShouldHaveTheSameSetOfLowCardinalityKeysWhenEnabledUsingTheBuilder() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateObservationsWithTheSameNameHavingTheSameSetOfLowCardinalityKeys(true)
            .build();

        Observation.createNotStarted("test", registry).lowCardinalityKeyValue("key1", "value1").start().stop();
        assertThatThrownBy(() -> Observation.createNotStarted("test", registry).start().stop())
            .isExactlyInstanceOf(InvalidObservationException.class)
            .hasMessageContaining(
                    "Using a consistent set of low cardinality keys for Observations with the same name is recommended best practice if metrics will be produced from the Observations.");

        assertThatThrownBy(() -> Observation.createNotStarted("test", registry)
            .lowCardinalityKeyValue("key2", "value2")
            .start()
            .stop()).isExactlyInstanceOf(InvalidObservationException.class)
            .hasMessageContaining(
                    "Using a consistent set of low cardinality keys for Observations with the same name is recommended best practice if metrics will be produced from the Observations.");

        Observation.createNotStarted("test", registry).lowCardinalityKeyValue("key1", "value2").start().stop();
    }

    @Test
    void scopeClosedInCorrectOrderShouldBeValid() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateScopesClosedInReverseOrderOfOpening(true)
            .build();
        Observation observation = Observation.start("test", registry);
        Scope outerScope = observation.openScope();
        observation.openScope().close();
        outerScope.close();
        observation.stop();
    }

    @Test
    @SuppressWarnings("resource")
    void scopeClosedInWrongOrderShouldBeInvalid() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateScopesClosedInReverseOrderOfOpening(true)
            .build();
        Observation outerObservation = Observation.start("outerObservation", registry);
        Scope outerScope = outerObservation.openScope();
        Observation innerObservation = Observation.start("innerObservation", registry);
        innerObservation.openScope();
        assertThatThrownBy(outerScope::close).isExactlyInstanceOf(InvalidObservationException.class)
            .hasMessageContaining(
                    "Invalid scope closing order: Observation 'outerObservation' had its scope closed before the most recently opened scope for Observation 'innerObservation' was closed");
    }

    @Test
    void scopeClosedOnSameThreadShouldBeValid() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateScopesOpenedAndClosedOnTheSameThread(true)
            .build();
        Observation observation = Observation.start("test", registry);
        observation.openScope().close();
        observation.stop();
    }

    @Test
    void multipleScopesOpenedAndClosedOnSameThreadShouldBeValid() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateScopesOpenedAndClosedOnTheSameThread(true)
            .build();
        Observation observation = Observation.start("test", registry);
        Scope scope1 = observation.openScope();
        Scope scope2 = observation.openScope();
        observation.openScope().close();
        scope2.close();
        scope1.close();
        observation.stop();
    }

    @Test
    void multipleScopesWithOneClosedOnDifferentThreadShouldBeInvalid() throws Exception {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateScopesOpenedAndClosedOnTheSameThread(true)
            .build();
        Observation observation = Observation.start("test", registry);
        Scope outerScope = observation.openScope();
        Scope innerScope = observation.openScope();

        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                innerScope.close();
            }
            catch (Throwable t) {
                error.set(t);
            }
        });
        thread.start();
        thread.join();

        assertThat(error.get()).isExactlyInstanceOf(InvalidObservationException.class)
            .hasMessageMatching(
                    "Invalid scope closing thread: Observation 'test' had a scope opened on thread '.+' but closed on thread '.+'");

        // outer scope should still close fine on the original thread
        outerScope.close();
        observation.stop();
    }

    @Test
    void scopeClosedOnDifferentThreadShouldBeInvalid() throws Exception {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateScopesOpenedAndClosedOnTheSameThread(true)
            .build();
        Observation observation = Observation.start("test", registry);
        Scope scope = observation.openScope();

        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread thread = new Thread(() -> {
            try {
                scope.close();
            }
            catch (Throwable t) {
                error.set(t);
            }
        });
        thread.start();
        thread.join();

        assertThat(error.get()).isExactlyInstanceOf(InvalidObservationException.class)
            .hasMessageMatching(
                    "Invalid scope closing thread: Observation 'test' had a scope opened on thread '.+' but closed on thread '.+'");
    }

    @Test
    void scopeValidationNotEnabledByDefault() {
        TestObservationRegistry registry = TestObservationRegistry.create();
        Observation outerObservation = Observation.start("outerObservation", registry);
        Scope outerScope = outerObservation.openScope();
        Observation innerObservation = Observation.start("obs2", registry);
        Scope innerScope = innerObservation.openScope();
        // Closing in wrong order should not throw when validation is not enabled
        outerScope.close();
        innerScope.close();
        innerObservation.stop();
        outerObservation.stop();
    }

    @Test
    void siblingScopesOnDifferentThreadsShouldBeValid() throws InterruptedException {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateScopesClosedInReverseOrderOfOpening(true)
            .build();

        CountDownLatch scopeOneOpenLatch = new CountDownLatch(1);
        CountDownLatch scopeTwoOpenLatch = new CountDownLatch(1);
        CountDownLatch scopeOneCloseLatch = new CountDownLatch(1);

        AtomicReference<Throwable> error = new AtomicReference<>();
        Thread thread1 = new Thread(() -> {
            Observation observation1 = Observation.start("one", registry);
            try {
                Scope scope1 = observation1.openScope();
                scopeOneOpenLatch.countDown();
                scopeTwoOpenLatch.await();
                scope1.close();
                scopeOneCloseLatch.countDown();
                observation1.stop();
            }
            catch (Throwable t) {
                error.set(t);
                scopeOneCloseLatch.countDown();
            }
        });
        Thread thread2 = new Thread(() -> {
            try {
                scopeOneOpenLatch.await();
                Observation observation2 = Observation.start("two", registry);
                Scope scope2 = observation2.openScope();
                scopeTwoOpenLatch.countDown();
                scopeOneCloseLatch.await();
                scope2.close();
                observation2.stop();
            }
            catch (Throwable t) {
                // noop
            }
        });

        thread1.start();
        thread2.start();
        thread1.join();
        thread2.join();

        assertThat(error.get()).isNull();
    }

    @Test
    void nestedScopesOnSameObservationClosedInCorrectOrderShouldBeValid() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateScopesClosedInReverseOrderOfOpening(true)
            .validateScopesOpenedAndClosedOnTheSameThread(true)
            .build();
        Observation observation = Observation.start("test", registry);
        Scope scope1 = observation.openScope();
        Scope scope2 = observation.openScope();
        observation.openScope().close();
        scope2.close();
        scope1.close();
        observation.stop();
    }

    @Test
    void validatorShouldLoseStateWhenCleared() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateObservationsWithTheSameNameHavingTheSameSetOfLowCardinalityKeys(true)
            .validateScopesClosedInReverseOrderOfOpening(true)
            .build();

        // verify if the validator forgets low cardinality key-values
        Observation.createNotStarted("test", registry).lowCardinalityKeyValue("key1", "value1").start().stop();
        registry.clear();
        Observation.createNotStarted("test", registry).lowCardinalityKeyValue("key2", "value2").start().stop();

        // verify if the validator forgets the opened scopes
        Observation outerObservation = Observation.start("outerObservation", registry);
        Scope outerScope = outerObservation.openScope();
        Scope innerScope = Observation.start("innerObservation", registry).openScope();
        registry.clear();
        outerScope.close();
        innerScope.close();
    }

    @Test
    void concurrentDoubleStopShouldRecordSingleViolation() throws Exception {
        Observation observation = Observation.start("concurrent", registry);
        CountDownLatch ready = new CountDownLatch(2);
        CountDownLatch start = new CountDownLatch(1);
        AtomicInteger caughtExceptions = new AtomicInteger();
        Runnable stopTask = () -> {
            ready.countDown();
            try {
                start.await();
            }
            catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            try {
                observation.stop();
            }
            catch (InvalidObservationException ex) {
                caughtExceptions.incrementAndGet();
            }
        };
        Thread t1 = new Thread(stopTask);
        Thread t2 = new Thread(stopTask);
        t1.start();
        t2.start();
        ready.await();
        start.countDown();
        t1.join();
        t2.join();

        assertThat(caughtExceptions).hasValue(1);
        assertThat(((TestObservationRegistry) registry).getInvalidObservations()).hasSize(1)
            .singleElement()
            .satisfies(
                    ex -> assertThat(ex).hasMessage("Invalid stop: Observation 'concurrent' has already been stopped"));
    }

    @Test
    void lowCardinalityKeysMismatchShouldBeRecorded() {
        TestObservationRegistry registry = TestObservationRegistry.builder()
            .validateObservationsWithTheSameNameHavingTheSameSetOfLowCardinalityKeys(true)
            .build();
        Observation.createNotStarted("test", registry).lowCardinalityKeyValue("key1", "value1").start().stop();

        assertThatThrownBy(() -> Observation.createNotStarted("test", registry).start().stop())
            .isExactlyInstanceOf(InvalidObservationException.class);
        assertThat(registry.getInvalidObservations()).hasSize(1);
    }

}
