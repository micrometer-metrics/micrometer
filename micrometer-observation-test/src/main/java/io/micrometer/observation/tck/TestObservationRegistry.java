/*
 * Copyright 2022 VMware, Inc.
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

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import org.assertj.core.api.AssertProvider;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentLinkedQueue;

import static io.micrometer.observation.tck.TestObservationRegistry.Capability.OBSERVATIONS_WITH_THE_SAME_NAME_SHOULD_HAVE_THE_SAME_SET_OF_LOW_CARDINALITY_KEYS;

/**
 * Implementation of {@link ObservationRegistry} used for testing.
 *
 * @author Jonatan Ivanov
 * @author Tommy Ludwig
 * @author Marcin Grzejszczak
 * @since 1.10.0
 */
public final class TestObservationRegistry
        implements ObservationRegistry, AssertProvider<TestObservationRegistryAssert> {

    private final ObservationRegistry delegate;

    private final StoringObservationHandler handler;

    private final ObservationValidator validator;

    private TestObservationRegistry(Set<Capability> capabilities) {
        this.delegate = ObservationRegistry.create();
        this.handler = new StoringObservationHandler();
        this.validator = new ObservationValidator(capabilities);
        observationConfig().observationHandler(this.handler).observationHandler(this.validator);
    }

    /**
     * Crates a new instance of mock observation registry.
     * @return mock instance of observation registry
     */
    public static TestObservationRegistry create() {
        return builder().build();
    }

    /**
     * @return builder to create {@link TestObservationRegistry}.
     * @since 1.16.0
     */
    public static TestObservationRegistryBuilder builder() {
        return new TestObservationRegistryBuilder();
    }

    @Override
    public @Nullable Observation getCurrentObservation() {
        return this.delegate.getCurrentObservation();
    }

    @Override
    public Observation.@Nullable Scope getCurrentObservationScope() {
        return this.delegate.getCurrentObservationScope();
    }

    @Override
    public void setCurrentObservationScope(Observation.@Nullable Scope current) {
        this.delegate.setCurrentObservationScope(current);
    }

    @Override
    public ObservationConfig observationConfig() {
        return this.delegate.observationConfig();
    }

    Queue<TestObservationContext> getContexts() {
        return this.handler.contexts;
    }

    Queue<InvalidObservationException> getInvalidObservations() {
        return this.validator.getInvalidObservations();
    }

    /**
     * Clears the stored {@link Observation.Context} and the state of the validator.
     * @since 1.11.0
     */
    public void clear() {
        this.handler.clear();
        this.validator.clear();
    }

    /**
     * Return an assert for AspectJ.
     * @return an AspectJ assert
     * @deprecated to prevent accidental use. Prefer standard AssertJ
     * {@code assertThat(observationRegistry)...} calls instead.
     */
    @Deprecated
    @Override
    public TestObservationRegistryAssert assertThat() {
        return TestObservationRegistryAssert.assertThat(this);
    }

    private static class StoringObservationHandler implements ObservationHandler<Observation.Context> {

        private final Queue<TestObservationContext> contexts = new ConcurrentLinkedQueue<>();

        @Override
        public void onStart(Observation.Context context) {
            this.contexts.add(new TestObservationContext(context).setObservationStarted(true));
        }

        @Override
        @SuppressWarnings("ReferenceEquality")
        public void onStop(Observation.Context context) {
            this.contexts.stream()
                .filter(testContext -> testContext.getContext() == context)
                .findFirst()
                .ifPresent(testContext -> testContext.setObservationStopped(true));
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
            return true;
        }

        @Override
        @SuppressWarnings("ReferenceEquality")
        public void onEvent(Observation.Event event, Observation.Context context) {
            this.contexts.stream()
                .filter(testContext -> testContext.getContext() == context)
                .findFirst()
                .ifPresent(testContext -> testContext.addEvent(event));
        }

        private void clear() {
            this.contexts.clear();
        }

    }

    /**
     * Builder to create {@link TestObservationRegistry}.
     *
     * @since 1.16.0
     */
    public static class TestObservationRegistryBuilder {

        private final Set<Capability> capabilities = EnumSet.noneOf(Capability.class);

        /**
         * Enables/disables validating that Observations with the same name should have
         * the same set of low cardinality keys.
         * <p>
         * Example 1:
         * <p>
         * <pre>
         * observation{name=test, lowCardinalityKeyValues=[color=red]}
         * observation{name=test, lowCardinalityKeyValues=[color=green]}
         * observation{name=test, lowCardinalityKeyValues=[color=blue]}
         * </pre>
         * <p>
         * Example 1 is valid since all the observations with the same name ("test") has
         * the same set of low cardinality keys ("color").
         * <p>
         * Example 2:
         * <p>
         * <pre>
         * observation{name=test, lowCardinalityKeyValues=[color=red]}
         * observation{name=test, lowCardinalityKeyValues=[]}
         * observation{name=test, lowCardinalityKeyValues=[status=ok]}
         * </pre>
         * <p>
         * Example 2 is invalid since the second observation is missing a key the first
         * one has ("color") and the third observation is not only missing a key the first
         * one has ("color") but it also has an extra key the first one does not have
         * ("status").
         */
        public TestObservationRegistryBuilder validateObservationsWithTheSameNameHavingTheSameSetOfLowCardinalityKeys(
                boolean flag) {
            if (flag) {
                this.capabilities.add(OBSERVATIONS_WITH_THE_SAME_NAME_SHOULD_HAVE_THE_SAME_SET_OF_LOW_CARDINALITY_KEYS);
            }
            else {
                this.capabilities
                    .remove(OBSERVATIONS_WITH_THE_SAME_NAME_SHOULD_HAVE_THE_SAME_SET_OF_LOW_CARDINALITY_KEYS);
            }
            return this;
        }

        /**
         * Enables/disables validating that scopes are closed in the reverse order of
         * opening (LIFO). For example, if scope A is opened and then scope B is opened,
         * scope B must be closed before scope A.
         * @param flag whether to enable this validation
         * @return this builder
         * @since 1.17.0
         */
        public TestObservationRegistryBuilder validateScopesClosedInReverseOrderOfOpening(boolean flag) {
            if (flag) {
                this.capabilities.add(Capability.SCOPES_SHOULD_BE_CLOSED_IN_REVERSE_ORDER_OF_OPENING);
            }
            else {
                this.capabilities.remove(Capability.SCOPES_SHOULD_BE_CLOSED_IN_REVERSE_ORDER_OF_OPENING);
            }
            return this;
        }

        /**
         * Enables/disables validating that scopes are opened and closed on the same
         * thread. This can catch situations where a scope is opened on one thread but
         * closed on another, which is typically a programming error.
         * @param flag whether to enable this validation
         * @return this builder
         * @since 1.17.0
         */
        public TestObservationRegistryBuilder validateScopesOpenedAndClosedOnTheSameThread(boolean flag) {
            if (flag) {
                this.capabilities.add(Capability.SCOPES_SHOULD_BE_OPENED_AND_CLOSED_ON_THE_SAME_THREAD);
            }
            else {
                this.capabilities.remove(Capability.SCOPES_SHOULD_BE_OPENED_AND_CLOSED_ON_THE_SAME_THREAD);
            }
            return this;
        }

        public TestObservationRegistry build() {
            return new TestObservationRegistry(capabilities);
        }

    }

    enum Capability {

        OBSERVATIONS_WITH_THE_SAME_NAME_SHOULD_HAVE_THE_SAME_SET_OF_LOW_CARDINALITY_KEYS,

        SCOPES_SHOULD_BE_CLOSED_IN_REVERSE_ORDER_OF_OPENING,

        SCOPES_SHOULD_BE_OPENED_AND_CLOSED_ON_THE_SAME_THREAD;

    }

    static class TestObservationContext {

        private final Observation.Context context;

        private boolean observationStarted;

        private boolean observationStopped;

        private final Set<Observation.Event> contextEvents = new HashSet<>();

        TestObservationContext(Observation.Context context) {
            this.context = context;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o) {
                return true;
            }
            if (!(o instanceof TestObservationContext)) {
                return false;
            }
            TestObservationContext that = (TestObservationContext) o;
            return Objects.equals(this.context, that.context);
        }

        @Override
        public int hashCode() {
            return Objects.hashCode(this.context);
        }

        TestObservationContext setObservationStarted(boolean observationStarted) {
            this.observationStarted = observationStarted;
            return this;
        }

        TestObservationContext setObservationStopped(boolean observationStopped) {
            this.observationStopped = observationStopped;
            return this;
        }

        /**
         * Was {@link Observation} started?
         * @return {@code true} if observation was started
         */
        boolean isObservationStarted() {
            return this.observationStarted;
        }

        /**
         * Was {@link Observation} stopped?
         * @return {@code true} if observation was stopped
         */
        boolean isObservationStopped() {
            return this.observationStopped;
        }

        Observation.Context getContext() {
            return this.context;
        }

        /**
         * Stores an {@link Observation.Event} in this context.
         * @param event the event to store
         */
        void addEvent(Observation.Event event) {
            this.contextEvents.add(event);
        }

        /**
         * Check if an {@link Observation.Event} with the given name was stored in this
         * context.
         * @param name name of the event to check
         * @return {@code true} if an event was stored under the given name
         */
        boolean hasEvent(String name) {
            return this.contextEvents.stream().anyMatch(event -> event.getName().equals(name));
        }

        /**
         * Check if an {@link Observation.Event} with the given name and contextual name
         * was stored in this context.
         * @param name name of the event to check
         * @param contextualName contextual name of the event to check
         * @return {@code true} if an event was stored under the given name and contextual
         * name
         */
        boolean hasEvent(String name, String contextualName) {
            return this.contextEvents.stream()
                .anyMatch(event -> event.getName().equals(name) && event.getContextualName().equals(contextualName));
        }

    }

}
