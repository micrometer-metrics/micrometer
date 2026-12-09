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
package io.micrometer.samples.spring6.aop;

import io.micrometer.common.KeyValues;
import io.micrometer.common.annotation.ValueExpressionResolver;
import io.micrometer.common.annotation.ValueResolver;
import io.micrometer.context.ContextRegistry;
import io.micrometer.context.ContextSnapshot;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationConvention;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.ObservationTextPublisher;
import io.micrometer.observation.annotation.Observed;
import io.micrometer.observation.annotation.ObservationKeyValue;
import io.micrometer.observation.annotation.ObservationKeyValues;
import io.micrometer.observation.aop.Cardinality;
import io.micrometer.observation.aop.ObservedAspect;
import io.micrometer.observation.aop.ObservationKeyValueAnnotationHandler;
import io.micrometer.observation.tck.TestObservationRegistry;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.function.Supplier;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.awaitility.Awaitility.await;

/**
 * {@link ObservedAspect} tests.
 */
@SuppressWarnings({ "FutureReturnValueIgnored", "TypeParameterUnusedInFormals" })
class ObservedAspectTests {

    private final TestObservationRegistry registry = TestObservationRegistry.create();

    @Test
    void annotatedCallShouldBeObserved() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedService());
        pf.addAspect(new ObservedAspect(registry));

        ObservedService service = pf.getProxy();
        service.call();

        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasBeenStopped()
            .hasNameEqualTo("test.call")
            .hasContextualNameEqualTo("test#call")
            .hasLowCardinalityKeyValue("abc", "123")
            .hasLowCardinalityKeyValue("test", "42")
            .hasLowCardinalityKeyValue("class", ObservedService.class.getName())
            .hasLowCardinalityKeyValue("method", "call")
            .doesNotHaveError();
    }

    @Test
    void annotatedCallOnAnInterfaceObserved() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new TestBean());
        pf.addAspect(new ObservedAspect(registry));
        pf.addAspect(new AspectWithParameterHandler());

        TestBeanInterface service = pf.getProxy();
        service.testMethod("bar");

        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasBeenStopped()
            .hasNameEqualTo("test.method")
            .hasContextualNameEqualTo("foo")
            .hasHighCardinalityKeyValue("foo", "bar")
            .doesNotHaveError();
    }

    @Test
    void annotatedCallShouldBeObservedAndErrorRecorded() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedService());
        pf.addAspect(new ObservedAspect(registry));

        ObservedService service = pf.getProxy();
        assertThatThrownBy(service::error);

        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasBeenStopped()
            .hasNameEqualTo("test.error")
            .hasContextualNameEqualTo("ObservedService#error")
            .hasLowCardinalityKeyValue("class", ObservedService.class.getName())
            .hasLowCardinalityKeyValue("method", "error")
            .thenError()
            .isInstanceOf(RuntimeException.class)
            .hasMessage("simulated")
            .hasNoCause();
    }

    @Test
    void annotatedAsyncCallShouldBeObserved() throws ExecutionException, InterruptedException {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedService());
        pf.addAspect(new ObservedAspect(registry));

        ObservedService service = pf.getProxy();
        FakeAsyncTask fakeAsyncTask = new FakeAsyncTask("test-result");
        CompletableFuture<String> asyncResult = service.async(fakeAsyncTask);
        fakeAsyncTask.proceed();
        fakeAsyncTask.get();

        assertThat(asyncResult.get()).isEqualTo("test-result");
        await().atMost(Duration.ofMillis(200))
            .untilAsserted(() -> assertThat(registry).hasSingleObservationThat().hasBeenStopped());

        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasNameEqualTo("test.async")
            .hasContextualNameEqualTo("ObservedService#async")
            .hasLowCardinalityKeyValue("class", ObservedService.class.getName())
            .hasLowCardinalityKeyValue("method", "async")
            .doesNotHaveError();
    }

    @Test
    void annotatedAsyncCallShouldBeObservedAndErrorRecorded() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedService());
        pf.addAspect(new ObservedAspect(registry));

        ObservedService service = pf.getProxy();
        RuntimeException simulatedException = new RuntimeException("simulated");
        FakeAsyncTask fakeAsyncTask = new FakeAsyncTask(simulatedException);
        service.async(fakeAsyncTask);
        fakeAsyncTask.proceed();

        assertThatThrownBy(fakeAsyncTask::get).isEqualTo(simulatedException);
        await().atMost(Duration.ofMillis(200))
            .untilAsserted(() -> assertThat(registry).hasSingleObservationThat().hasBeenStopped());

        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasNameEqualTo("test.async")
            .hasContextualNameEqualTo("ObservedService#async")
            .hasLowCardinalityKeyValue("class", ObservedService.class.getName())
            .hasLowCardinalityKeyValue("method", "async")
            .thenError()
            .isInstanceOf(CompletionException.class)
            .rootCause()
            .isEqualTo(simulatedException);
    }

    @Test
    void observationShouldNotLeakToFutureCompletionThread() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedService());
        pf.addAspect(new ObservedAspect(registry));

        ObservedService service = pf.getProxy();
        FakeAsyncTask fakeAsyncTask = new FakeAsyncTask("test-result");

        ExecutorService executor = Executors.newSingleThreadExecutor();
        CompletableFuture<String> asyncResult = service.supply(() -> service.async(fakeAsyncTask, executor));
        // must run in the thread of the executor (async task)
        CompletableFuture<Void> asyncAssertion = asyncResult
            .thenRunAsync(() -> assertThat(registry).doesNotHaveAnyRemainingCurrentObservation(), executor);
        fakeAsyncTask.proceed();

        assertThat(asyncAssertion).succeedsWithin(Duration.ofMillis(200));
    }

    @Test
    void customObservationConventionShouldBeUsed() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedService());
        pf.addAspect(new ObservedAspect(registry, new CustomObservationConvention()));

        ObservedService service = pf.getProxy();
        service.call();
        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasBeenStopped()
            .hasNameEqualTo("test.call")
            .hasContextualNameEqualTo("test#call")
            .hasLowCardinalityKeyValue("abc", "123")
            .hasLowCardinalityKeyValue("test", "24")
            .hasLowCardinalityKeyValue("class", ObservedService.class.getName())
            .hasLowCardinalityKeyValue("method", "call");
    }

    @Test
    void skipPredicateShouldTakeEffect() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedService());
        pf.addAspect(new ObservedAspect(registry, (Predicate<ProceedingJoinPoint>) pjp -> true));

        ObservedService service = pf.getProxy();
        service.call();
        assertThat(registry).doesNotHaveAnyObservation();
    }

    @Test
    void annotatedClassShouldBeObserved() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedClassLevelAnnotatedService());
        pf.addAspect(new ObservedAspect(registry));

        ObservedClassLevelAnnotatedService service = pf.getProxy();
        service.call();

        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasBeenStopped()
            .hasNameEqualTo("test.class")
            .hasContextualNameEqualTo("test.class#call")
            .hasLowCardinalityKeyValue("abc", "123")
            .hasLowCardinalityKeyValue("test", "42")
            .hasLowCardinalityKeyValue("class", ObservedClassLevelAnnotatedService.class.getName())
            .hasLowCardinalityKeyValue("method", "call")
            .doesNotHaveError();
    }

    @Test
    void annotatedClassShouldBeObservedAndErrorRecorded() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedClassLevelAnnotatedService());
        pf.addAspect(new ObservedAspect(registry));

        ObservedClassLevelAnnotatedService service = pf.getProxy();
        assertThatThrownBy(service::error);

        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasBeenStopped()
            .hasNameEqualTo("test.class")
            .hasContextualNameEqualTo("test.class#call")
            .hasLowCardinalityKeyValue("abc", "123")
            .hasLowCardinalityKeyValue("test", "42")
            .hasLowCardinalityKeyValue("class", ObservedClassLevelAnnotatedService.class.getName())
            .hasLowCardinalityKeyValue("method", "error")
            .thenError()
            .isInstanceOf(RuntimeException.class)
            .hasMessage("simulated")
            .hasNoCause();
    }

    @Test
    void annotatedAsyncClassCallShouldBeObserved() throws ExecutionException, InterruptedException {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedClassLevelAnnotatedService());
        pf.addAspect(new ObservedAspect(registry));

        ObservedClassLevelAnnotatedService service = pf.getProxy();
        FakeAsyncTask fakeAsyncTask = new FakeAsyncTask("test-result");
        CompletableFuture<String> asyncResult = service.async(fakeAsyncTask);
        fakeAsyncTask.proceed();
        fakeAsyncTask.get();

        assertThat(asyncResult.get()).isEqualTo("test-result");
        await().atMost(Duration.ofMillis(200))
            .untilAsserted(() -> assertThat(registry).hasSingleObservationThat().hasBeenStopped());

        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasNameEqualTo("test.class")
            .hasContextualNameEqualTo("test.class#call")
            .hasLowCardinalityKeyValue("abc", "123")
            .hasLowCardinalityKeyValue("test", "42")
            .hasLowCardinalityKeyValue("class", ObservedClassLevelAnnotatedService.class.getName())
            .hasLowCardinalityKeyValue("method", "async")
            .doesNotHaveError();
    }

    @Test
    void annotatedAsyncClassCallShouldBeObservedAndErrorRecorded() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedClassLevelAnnotatedService());
        pf.addAspect(new ObservedAspect(registry));

        ObservedClassLevelAnnotatedService service = pf.getProxy();
        RuntimeException simulatedException = new RuntimeException("simulated");
        FakeAsyncTask fakeAsyncTask = new FakeAsyncTask(simulatedException);
        service.async(fakeAsyncTask);
        fakeAsyncTask.proceed();

        assertThatThrownBy(fakeAsyncTask::get).isEqualTo(simulatedException);
        await().atMost(Duration.ofMillis(200))
            .untilAsserted(() -> assertThat(registry).hasSingleObservationThat().hasBeenStopped());

        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasNameEqualTo("test.class")
            .hasContextualNameEqualTo("test.class#call")
            .hasLowCardinalityKeyValue("abc", "123")
            .hasLowCardinalityKeyValue("test", "42")
            .hasLowCardinalityKeyValue("class", ObservedClassLevelAnnotatedService.class.getName())
            .hasLowCardinalityKeyValue("method", "async")
            .thenError()
            .isInstanceOf(CompletionException.class)
            .rootCause()
            .isEqualTo(simulatedException);
    }

    @Test
    void customObservationConventionShouldBeUsedForClass() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedClassLevelAnnotatedService());
        pf.addAspect(new ObservedAspect(registry, new CustomObservationConvention()));

        ObservedClassLevelAnnotatedService service = pf.getProxy();
        service.call();
        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasBeenStopped()
            .hasNameEqualTo("test.class")
            .hasContextualNameEqualTo("test.class#call")
            .hasLowCardinalityKeyValue("abc", "123")
            .hasLowCardinalityKeyValue("test", "24")
            .hasLowCardinalityKeyValue("class", ObservedClassLevelAnnotatedService.class.getName())
            .hasLowCardinalityKeyValue("method", "call");
    }

    @Test
    void skipPredicateShouldTakeEffectForClass() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedClassLevelAnnotatedService());
        pf.addAspect(new ObservedAspect(registry, (Predicate<ProceedingJoinPoint>) pjp -> true));

        ObservedClassLevelAnnotatedService service = pf.getProxy();
        service.call();
        assertThat(registry).doesNotHaveAnyObservation();
    }

    @Test
    void ignoreClassLevelAnnotationIfMethodLevelPresent() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());

        ObservedClassLevelAnnotatedService annotatedService = new ObservedClassLevelAnnotatedService();
        AspectJProxyFactory pf = new AspectJProxyFactory(annotatedService);
        pf.addAspect(new ObservedAspect(registry));

        ObservedClassLevelAnnotatedService service = pf.getProxy();
        service.annotatedOnMethod();
        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasBeenStopped()
            .hasNameEqualTo("test.class")
            .hasContextualNameEqualTo("test.class#annotatedOnMethod");
    }

    @Test
    void annotatedAsyncClassCallWithNullShouldBeObserved() {
        registry.observationConfig().observationHandler(new ObservationTextPublisher());
        AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedClassLevelAnnotatedService());
        pf.addAspect(new ObservedAspect(registry));
        ObservedClassLevelAnnotatedService service = pf.getProxy();
        CompletableFuture<String> asyncResult = service.asyncNull();
        assertThat(asyncResult).isNull();
        assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
            .hasSingleObservationThat()
            .hasNameEqualTo("test.class")
            .hasContextualNameEqualTo("test.class#call")
            .hasLowCardinalityKeyValue("abc", "123")
            .hasLowCardinalityKeyValue("test", "42")
            .hasLowCardinalityKeyValue("class", ObservedClassLevelAnnotatedService.class.getName())
            .hasLowCardinalityKeyValue("method", "asyncNull")
            .doesNotHaveError();
    }

    /**
     * Scenarios for methods that return a {@link CompletionStage}. The returned stage is
     * what the caller holds, so completing or cancelling it must be reflected in the
     * stage the observed method returned, and the {@link Observation} must be stopped
     * exactly once, as soon as the stage the method returned is done.
     */
    @Nested
    class CompletionStageTests {

        private final StopCountingHandler stopCounter = new StopCountingHandler();

        private ObservedService service;

        private ObservedClassLevelAnnotatedService classLevelService;

        @BeforeEach
        void setUp() {
            registry.observationConfig().observationHandler(stopCounter);

            AspectJProxyFactory pf = new AspectJProxyFactory(new ObservedService());
            pf.addAspect(new ObservedAspect(registry));
            service = pf.getProxy();

            AspectJProxyFactory classLevelPf = new AspectJProxyFactory(new ObservedClassLevelAnnotatedService());
            classLevelPf.addAspect(new ObservedAspect(registry));
            classLevelService = classLevelPf.getProxy();
        }

        // ---- Behavior that must not change: how the observation follows the stage
        // the observed method returned ----

        @Test
        void observationIsStoppedWhenSourceCompletes() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            assertThat(stopCounter.totalStops()).isZero();

            source.complete("result");

            assertThat(observed).isCompletedWithValue("result");
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasNameEqualTo("test.async.passthrough")
                .hasBeenStopped()
                .doesNotHaveError();
        }

        @Test
        void observationIsStoppedWithErrorWhenSourceFails() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            RuntimeException simulated = new RuntimeException("simulated");

            source.completeExceptionally(simulated);

            assertThat(observed).isCompletedExceptionally();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isSameAs(simulated);
        }

        @Test
        void observationIsStoppedWithErrorWhenSourceIsCancelled() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);

            assertThat(source.cancel(true)).isTrue();

            assertThat(observed).isCompletedExceptionally();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isInstanceOf(CancellationException.class);
        }

        @Test
        void observationIsStoppedBeforeCallbacksOnReturnedStageRunWhenSourceCompletes() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            // e.g. slow post-processing that must not be part of the observed duration
            AtomicInteger stopsSeenByCallback = new AtomicInteger(-1);
            CompletableFuture<Void> downstream = observed
                .thenAccept(result -> stopsSeenByCallback.set(stopCounter.totalStops()));

            source.complete("result");

            assertThat(downstream).succeedsWithin(Duration.ofSeconds(1));
            assertThat(stopsSeenByCallback).hasValue(1);
        }

        @Test
        void observationIsStoppedBeforeCallbacksOnReturnedStageRunWhenSourceFails() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            AtomicInteger stopsSeenByCallback = new AtomicInteger(-1);
            CompletableFuture<String> downstream = observed.exceptionally(error -> {
                stopsSeenByCallback.set(stopCounter.totalStops());
                return "recovered";
            });

            source.completeExceptionally(new RuntimeException("simulated"));

            assertThat(downstream).succeedsWithin(Duration.ofSeconds(1)).isEqualTo("recovered");
            assertThat(stopsSeenByCallback).hasValue(1);
        }

        @Test
        void alreadyCompletedSourceIsObservedBeforeMethodReturns() {
            CompletableFuture<String> observed = service.passThrough(CompletableFuture.completedFuture("result"));

            assertThat(observed).isCompletedWithValue("result");
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .doesNotHaveError();
        }

        @Test
        void alreadyFailedSourceIsObservedBeforeMethodReturns() {
            RuntimeException simulated = new RuntimeException("simulated");

            CompletableFuture<String> observed = service.passThrough(CompletableFuture.failedFuture(simulated));

            assertThat(observed).isCompletedExceptionally();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isSameAs(simulated);
        }

        @Test
        void alreadyCancelledSourceIsObservedBeforeMethodReturns() {
            CompletableFuture<String> source = new CompletableFuture<>();
            source.cancel(true);

            CompletableFuture<String> observed = service.passThrough(source);

            assertThat(observed).isCompletedExceptionally();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isInstanceOf(CancellationException.class);
        }

        @Test
        void exceptionThrownSynchronouslyByMethodReturningStageIsObservedOnce() {
            assertThatThrownBy(() -> service.failFast()).isInstanceOf(RuntimeException.class).hasMessage("simulated");

            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isInstanceOf(RuntimeException.class)
                .hasMessage("simulated");
        }

        @Test
        void returnedStageCompletesExceptionallyWithCancellationWhenSourceIsCancelled() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);

            source.cancel(true);

            assertThat(observed).isCompletedExceptionally();
            assertThat(observed).failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCauseInstanceOf(CancellationException.class);
        }

        @Test
        void returnedStageKeepsWrappingFailureOfSourceInCompletionException() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            RuntimeException simulated = new RuntimeException("simulated");
            AtomicReference<@Nullable Throwable> seenByCaller = new AtomicReference<>();
            observed.exceptionally(error -> {
                seenByCaller.set(error);
                return "recovered";
            });

            source.completeExceptionally(simulated);

            // same as a stage derived with whenComplete, i.e. what callers get today
            assertThat(seenByCaller.get()).isInstanceOf(CompletionException.class).hasCause(simulated);
        }

        @Test
        void cancellingDownstreamStageDoesNotCancelSourceOrStopObservation() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);

            // standard CompletableFuture semantics: dependents do not cancel upstream
            CompletableFuture<Integer> downstream = observed.thenApply(String::length);
            downstream.cancel(true);

            assertThat(source).isNotDone();
            assertThat(stopCounter.totalStops()).isZero();

            source.complete("result");

            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .doesNotHaveError();
        }

        // ---- Completing or cancelling the returned stage must reach the source ----

        @Test
        void cancellingReturnedStageCancelsSourceAndStopsObservation() {
            CompletableFuture<String> source = new CompletableFuture<>();
            // the service reacting to cancellation, e.g. to release resources
            AtomicReference<@Nullable Throwable> sourceCallbackError = new AtomicReference<>();
            source.whenComplete((result, error) -> sourceCallbackError.set(error));
            CompletableFuture<String> observed = service.passThrough(source);

            assertThat(observed.cancel(true)).isTrue();

            assertThat(observed).isCancelled();
            assertThat(source).isCancelled();
            assertThat(sourceCallbackError.get()).isInstanceOf(CancellationException.class);
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasNameEqualTo("test.async.passthrough")
                .hasBeenStopped()
                .thenError()
                .isInstanceOf(CancellationException.class);
        }

        @Test
        void cancellingReturnedStageWithoutInterruptCancelsSourceAndStopsObservation() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);

            assertThat(observed.cancel(false)).isTrue();

            assertThat(source).isCancelled();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isInstanceOf(CancellationException.class);
        }

        @Test
        void completingReturnedStageCompletesSourceAndStopsObservation() {
            CompletableFuture<String> source = new CompletableFuture<>();
            AtomicReference<@Nullable String> sourceCallbackResult = new AtomicReference<>();
            AtomicReference<@Nullable Throwable> sourceCallbackError = new AtomicReference<>();
            source.whenComplete((result, error) -> {
                sourceCallbackResult.set(result);
                sourceCallbackError.set(error);
            });
            CompletableFuture<String> observed = service.passThrough(source);

            assertThat(observed.complete("from caller")).isTrue();

            assertThat(source).isCompletedWithValue("from caller");
            assertThat(sourceCallbackResult.get()).isEqualTo("from caller");
            assertThat(sourceCallbackError.get()).isNull();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .doesNotHaveError();
        }

        @Test
        void completingReturnedStageExceptionallyFailsSourceAndStopsObservation() {
            CompletableFuture<String> source = new CompletableFuture<>();
            AtomicReference<@Nullable Throwable> sourceCallbackError = new AtomicReference<>();
            source.whenComplete((result, error) -> sourceCallbackError.set(error));
            CompletableFuture<String> observed = service.passThrough(source);
            RuntimeException simulated = new RuntimeException("simulated");

            assertThat(observed.completeExceptionally(simulated)).isTrue();

            assertThat(sourceCallbackError.get()).isSameAs(simulated);
            assertThat(source).isCompletedExceptionally();
            assertThat(source).failsWithin(Duration.ZERO)
                .withThrowableOfType(ExecutionException.class)
                .withCause(simulated);
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isSameAs(simulated);
        }

        @Test
        void cancellingReturnedStageCancelsSourceForClassLevelAnnotation() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = classLevelService.passThrough(source);

            assertThat(observed.cancel(true)).isTrue();

            assertThat(source).isCancelled();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasNameEqualTo("test.class")
                .hasBeenStopped()
                .thenError()
                .isInstanceOf(CancellationException.class);
        }

        @Test
        void completingReturnedStageCompletesSourceForClassLevelAnnotation() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = classLevelService.passThrough(source);

            assertThat(observed.complete("from caller")).isTrue();

            assertThat(source).isCompletedWithValue("from caller");
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasNameEqualTo("test.class")
                .hasBeenStopped()
                .doesNotHaveError();
        }

        @Test
        void cancellationOnAnotherThreadStopsObservationWithoutLeakingToCallerThread() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            // the caller of the observed method must not have the observation current
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation();

            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                CompletableFuture<Boolean> cancelled = CompletableFuture.supplyAsync(() -> {
                    boolean result = observed.cancel(true);
                    // the observation must not be left current on the cancelling thread
                    assertThat(registry).doesNotHaveAnyRemainingCurrentObservation();
                    return result;
                }, executor);
                assertThat(cancelled).succeedsWithin(Duration.ofSeconds(1)).isEqualTo(true);
            }
            finally {
                executor.shutdownNow();
            }

            assertThat(source).isCancelled();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation();
        }

        @Test
        void observationIsStoppedBeforeCallbacksOnSourceRunWhenReturnedStageIsCancelled() {
            CompletableFuture<String> source = new CompletableFuture<>();
            // e.g. the service releasing resources, which must not be observed
            AtomicInteger stopsSeenByCallback = new AtomicInteger(-1);
            source.whenComplete((result, error) -> stopsSeenByCallback.set(stopCounter.totalStops()));
            CompletableFuture<String> observed = service.passThrough(source);

            observed.cancel(true);

            assertThat(stopsSeenByCallback).hasValue(1);
        }

        @Test
        void observationIsStoppedBeforeCallbacksOnSourceRunWhenReturnedStageIsCompleted() {
            CompletableFuture<String> source = new CompletableFuture<>();
            AtomicInteger stopsSeenByCallback = new AtomicInteger(-1);
            source.whenComplete((result, error) -> stopsSeenByCallback.set(stopCounter.totalStops()));
            CompletableFuture<String> observed = service.passThrough(source);

            observed.complete("from caller");

            assertThat(stopsSeenByCallback).hasValue(1);
        }

        @Test
        void observationIsStoppedBeforeCallbacksOnSourceRunWhenReturnedStageIsCompletedExceptionally() {
            CompletableFuture<String> source = new CompletableFuture<>();
            AtomicInteger stopsSeenByCallback = new AtomicInteger(-1);
            source.whenComplete((result, error) -> stopsSeenByCallback.set(stopCounter.totalStops()));
            CompletableFuture<String> observed = service.passThrough(source);

            observed.completeExceptionally(new RuntimeException("simulated"));

            assertThat(stopsSeenByCallback).hasValue(1);
        }

        @ParameterizedTest
        @ValueSource(booleans = { true, false })
        void cancellingReturnedStageCancelsSourceWithoutInterrupt(boolean mayInterruptIfRunning) {
            AtomicReference<@Nullable Boolean> flagSeenBySource = new AtomicReference<>();
            CompletableFuture<String> source = new CompletableFuture<String>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    flagSeenBySource.set(mayInterruptIfRunning);
                    return super.cancel(mayInterruptIfRunning);
                }
            };
            CompletableFuture<String> observed = service.passThrough(source);

            observed.cancel(mayInterruptIfRunning);

            assertThat(source).isCancelled();
            // The flag cannot be recovered from the CancellationException the returned
            // stage completes with, so it is never passed on: cancelling must not
            // interrupt work (for example an HTTP exchange) the caller did not ask to.
            assertThat(flagSeenBySource.get()).isFalse();
        }

        // ---- The observation is stopped exactly once, whichever side finishes first
        // ----

        @Test
        void completingSourceAfterReturnedStageWasCancelledDoesNotStopObservationAgain() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            observed.cancel(true);

            // already done because the cancellation reached the source
            assertThat(source.complete("too late")).isFalse();

            assertThat(stopCounter.stopCounts()).containsExactly(1);
        }

        @Test
        void cancellingReturnedStageAfterSourceCompletedHasNoEffect() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            source.complete("result");

            assertThat(observed.cancel(true)).isFalse();

            assertThat(observed).isCompletedWithValue("result");
            assertThat(source).isCompletedWithValue("result");
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).hasSingleObservationThat().hasBeenStopped().doesNotHaveError();
        }

        @Test
        void cancellingReturnedStageAfterSourceFailedHasNoEffect() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            RuntimeException simulated = new RuntimeException("simulated");
            source.completeExceptionally(simulated);

            assertThat(observed.cancel(true)).isFalse();

            assertThat(observed).isCompletedExceptionally().isNotCancelled();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).hasSingleObservationThat().hasBeenStopped().thenError().isSameAs(simulated);
        }

        @Test
        void cancellingReturnedStageWhileObservationIsBeingStoppedStopsItOnlyOnce() throws Exception {
            CountDownLatch stopEntered = new CountDownLatch(1);
            CountDownLatch releaseStop = new CountDownLatch(1);
            // blocks the first stop, which is triggered by the source completing
            registry.observationConfig().observationHandler(new ObservationHandler<Observation.Context>() {
                @Override
                public void onStop(Observation.Context context) {
                    stopEntered.countDown();
                    try {
                        releaseStop.await(5, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }

                @Override
                public boolean supportsContext(Observation.Context context) {
                    return true;
                }
            });
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> observed = service.passThrough(source);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<Boolean> completer = executor.submit(() -> source.complete("result"));
                assertThat(stopEntered.await(5, TimeUnit.SECONDS)).isTrue();

                // the returned stage is not done yet: the observation is being stopped
                observed.cancel(true);

                releaseStop.countDown();
                assertThat(completer.get(5, TimeUnit.SECONDS)).isTrue();
            }
            finally {
                releaseStop.countDown();
                executor.shutdownNow();
            }

            assertThat(source).isCompletedWithValue("result");
            assertThat(stopCounter.stopCounts()).containsExactly(1);
        }

        @Test
        void cancelRacingWithCompletionStopsEachObservationExactlyOnce() throws Exception {
            raceCancelOfReturnedStageAgainst(source -> source.complete("result"));
        }

        @Test
        void cancelRacingWithFailureStopsEachObservationExactlyOnce() throws Exception {
            raceCancelOfReturnedStageAgainst(source -> source.completeExceptionally(new RuntimeException("simulated")));
        }

        @Test
        void cancelRacingWithCancellationOfSourceStopsEachObservationExactlyOnce() throws Exception {
            raceCancelOfReturnedStageAgainst(source -> source.cancel(true));
        }

        /**
         * Cancels the stage returned by the observed method on one thread while another
         * thread finishes the source stage, many times over, and verifies every
         * observation was stopped exactly once no matter which side won.
         */
        private void raceCancelOfReturnedStageAgainst(Function<CompletableFuture<String>, Boolean> sourceAction)
                throws Exception {
            int iterations = 1_000;
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                for (int i = 0; i < iterations; i++) {
                    CompletableFuture<String> source = new CompletableFuture<>();
                    CompletableFuture<String> observed = service.passThrough(source);
                    CyclicBarrier barrier = new CyclicBarrier(2);

                    Future<Boolean> canceller = executor.submit(() -> {
                        barrier.await();
                        return observed.cancel(true);
                    });
                    Future<Boolean> finisher = executor.submit(() -> {
                        barrier.await();
                        return sourceAction.apply(source);
                    });
                    canceller.get(5, TimeUnit.SECONDS);
                    finisher.get(5, TimeUnit.SECONDS);

                    assertThat(source).isDone();
                    assertThat(observed).isDone();
                }
            }
            finally {
                executor.shutdownNow();
            }

            assertThat(stopCounter.stopCounts()).hasSize(iterations).containsOnly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation();
        }

        // ---- CompletionStage implementations that are not a CompletableFuture ----

        @Test
        void stageWithoutToCompletableFutureSupportIsObservedWhenItCompletes() {
            CompletableFuture<String> delegate = new CompletableFuture<>();
            CompletionStage<String> observed = service.passThroughStage(new DelegatingStage<>(delegate));

            delegate.complete("result");

            assertThat(observed.toCompletableFuture()).isCompletedWithValue("result");
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .doesNotHaveError();
        }

        @Test
        void stageWithoutToCompletableFutureSupportIsObservedWhenItFails() {
            CompletableFuture<String> delegate = new CompletableFuture<>();
            CompletionStage<String> observed = service.passThroughStage(new DelegatingStage<>(delegate));
            RuntimeException simulated = new RuntimeException("simulated");

            delegate.completeExceptionally(simulated);

            assertThat(observed.toCompletableFuture()).isCompletedExceptionally();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isSameAs(simulated);
        }

        @Test
        void cancellingReturnedStageWhoseSourceCannotBeCancelledStillObservesExactlyOnce() {
            CompletableFuture<String> delegate = new CompletableFuture<>();
            CompletionStage<String> observed = service.passThroughStage(new DelegatingStage<>(delegate));

            // the source cannot be reached through the returned stage; this must not
            // fail or break the observation
            assertThatCode(() -> observed.toCompletableFuture().cancel(true)).doesNotThrowAnyException();

            // the cancellation itself stops the observation
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isInstanceOf(CancellationException.class);

            delegate.complete("result");

            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation();
        }

        @Test
        void cancellingReturnedStageWhoseSourceOnlyOffersADetachedCopyStopsObservationOnce() {
            CompletableFuture<String> delegate = new CompletableFuture<>();
            CompletionStage<String> observed = service
                .passThroughStage(new DelegatingStage<>(delegate, () -> new CompletableFuture<>()));

            assertThat(observed.toCompletableFuture().cancel(true)).isTrue();
            delegate.complete("result");

            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isInstanceOf(CancellationException.class);
        }

        @Test
        void cancellingReturnedStageStopsObservationEvenIfSourceFailsToProvideACompletableFuture() {
            CompletableFuture<String> delegate = new CompletableFuture<>();
            CompletionStage<String> observed = service.passThroughStage(new DelegatingStage<>(delegate, () -> {
                throw new IllegalStateException("simulated");
            }));

            assertThat(observed.toCompletableFuture().cancel(true)).isTrue();
            delegate.complete("result");

            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .isInstanceOf(CancellationException.class);
        }

        @Test
        void cancellingReturnedStageStopsObservationEvenIfCancellingSourceThrows() {
            CompletableFuture<String> source = new CompletableFuture<String>() {
                @Override
                public boolean cancel(boolean mayInterruptIfRunning) {
                    throw new IllegalStateException("simulated");
                }
            };
            CompletableFuture<String> observed = service.passThrough(source);

            observed.cancel(true);
            source.complete("result");

            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped();
        }

        @Test
        void minimalCompletionStageIsObservedWhenItCompletes() {
            CompletableFuture<String> delegate = new CompletableFuture<>();
            CompletionStage<String> observed = service.passThroughStage(delegate.minimalCompletionStage());

            delegate.complete("result");

            assertThat(observed.toCompletableFuture()).isCompletedWithValue("result");
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .doesNotHaveError();
        }

        @Test
        void minimalCompletionStageIsObservedWhenItFails() {
            CompletableFuture<String> delegate = new CompletableFuture<>();
            CompletionStage<String> observed = service.passThroughStage(delegate.minimalCompletionStage());
            RuntimeException simulated = new RuntimeException("simulated");

            delegate.completeExceptionally(simulated);

            assertThat(observed.toCompletableFuture()).isCompletedExceptionally();
            assertThat(stopCounter.stopCounts()).containsExactly(1);
            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .thenError()
                .hasCause(simulated);
        }

    }

    @Nested
    class ObservationKeyValueTests {

        ValueResolver valueResolver = parameter -> "Value from myCustomValueResolver [" + parameter + "]";

        ValueExpressionResolver valueExpressionResolver = new SpelValueExpressionResolver();

        ObservationKeyValueAnnotationHandler observationKeyValueAnnotationHandler = new ObservationKeyValueAnnotationHandler(
                aClass -> valueResolver, aClass -> valueExpressionResolver);

        TestObservationRegistry registry;

        ObservedAspect observedAspect;

        @BeforeEach
        void setup() {
            registry = TestObservationRegistry.create();
            observedAspect = new ObservedAspect(registry);
            observedAspect.setObservationKeyValueAnnotationHandler(observationKeyValueAnnotationHandler);
        }

        @Test
        void observationKeyValuesWithTextLowCardinality() {
            ObservationKeyValueCardinalityClass service = getProxyWithObservedAspect(
                    new ObservationKeyValueCardinalityClass());

            service.lowCardinality("value");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasLowCardinalityKeyValue("test", "value")
                .doesNotHaveError();
        }

        @Test
        void observationKeyValuesWithTextHighCardinality() {
            ObservationKeyValueCardinalityClass service = getProxyWithObservedAspect(
                    new ObservationKeyValueCardinalityClass());

            service.highCardinlity("value");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "value")
                .doesNotHaveError();
        }

        @ParameterizedTest
        @EnumSource
        void observationKeyValuesWithText(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            service.getAnnotationForArgumentToString(15L);

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "15")
                .doesNotHaveError();
        }

        @ParameterizedTest
        @EnumSource
        void observationKeyValuesWithResolver(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            service.getAnnotationForValueResolver("foo");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "Value from myCustomValueResolver [foo]")
                .doesNotHaveError();
        }

        @ParameterizedTest
        @EnumSource
        void observationKeyValuesWithExpression(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            service.getAnnotationForValueExpression("15L");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "hello characters.overridden")
                .doesNotHaveError();
        }

        @ParameterizedTest
        @EnumSource
        void multipleObservationKeyValuesWithExpression(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            service.getMultipleAnnotationsForValueExpression(new DataHolder("zxe", "qwe"));

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("value1", "value1: zxe")
                .hasHighCardinalityKeyValue("value2", "value2.overridden: qwe")
                .doesNotHaveError();
        }

        @ParameterizedTest
        @EnumSource
        void multipleObservationKeyValuesWithinContainerWithExpression(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            service.getMultipleAnnotationsWithContainerForValueExpression(new DataHolder("zxe", "qwe"));

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("value1", "value1: zxe")
                .hasHighCardinalityKeyValue("value2", "value2: qwe")
                .hasHighCardinalityKeyValue("value3", "value3.overridden: ZXEQWE")
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnPackagePrivateMethod() {
            AspectJProxyFactory pf = new AspectJProxyFactory(new ObservationKeyValueClass());
            pf.setProxyTargetClass(true);
            pf.addAspect(observedAspect);

            ObservationKeyValueClass service = pf.getProxy();

            service.getAnnotationForPackagePrivateMethod("bar");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("foo", "bar")
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnSuperClass() {
            ObservationKeyValueSub service = getProxyWithObservedAspect(new ObservationKeyValueSub());

            service.superMethod("someValue");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("superKey", "someValue")
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnReturnValueWhenException() {
            ObservationKeyValueExceptionClass service = getProxyWithObservedAspect(
                    new ObservationKeyValueExceptionClass());

            assertThatThrownBy(service::exceptionReturnValue).isInstanceOf(RuntimeException.class)
                .hasMessage("exceptionReturnValue");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "")
                .hasError();
        }

        @Test
        void observationKeyValueOnParameterWhenException() {
            ObservationKeyValueExceptionClass service = getProxyWithObservedAspect(
                    new ObservationKeyValueExceptionClass());

            assertThatThrownBy(() -> service.exceptionParameter("value")).isInstanceOf(RuntimeException.class)
                .hasMessage("exceptionParameter");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "value")
                .hasError();
        }

        @ParameterizedTest
        @EnumSource
        void observationKeyValueOnReturnValueWithText(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            Long value = service.getAnnotationForReturnValueToString();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", value.toString())
                .doesNotHaveError();
        }

        @ParameterizedTest
        @EnumSource
        void observationKeyValueOnReturnValueWithResolver(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            String value = service.getReturnValueAnnotationForValueResolver();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", String.format("Value from myCustomValueResolver [%s]", value))
                .doesNotHaveError();
        }

        @ParameterizedTest
        @EnumSource
        void observationKeyValueOnReturnValueWithExpression(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            service.getReturnValueAnnotationForValueExpression();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "hello characters. overridden")
                .doesNotHaveError();
        }

        @ParameterizedTest
        @EnumSource
        void multipleObservationKeyValueOnReturnValueWithExpression(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            DataHolder value = service.getMultipleAnnotationsOnReturnValueForValueExpression();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("value1", "value1: " + value.value1)
                .hasHighCardinalityKeyValue("value2", "value2. overridden: " + value.value2)
                .doesNotHaveError();
        }

        @ParameterizedTest
        @EnumSource
        void multipleObservationKeyValueOnReturnValueWithinContainerWithExpression(AnnotatedTestClass annotatedClass) {
            ObservationKeyValueClassInterface service = getProxyWithObservedAspect(annotatedClass.newInstance());

            DataHolder value = service.getMultipleAnnotationsOnReturnValueWithContainerForValueExpression();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("value1", "value1: " + value.value1)
                .hasHighCardinalityKeyValue("value2", "value2: " + value.value2)
                .hasHighCardinalityKeyValue("value3",
                        "value3. overridden: " + value.value1.toUpperCase(Locale.ROOT)
                                + value.value2.toUpperCase(Locale.ROOT))
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnReturnValueOnPackagePrivateMethod() {
            AspectJProxyFactory pf = new AspectJProxyFactory(new ObservationKeyValueClass());
            pf.setProxyTargetClass(true);
            pf.addAspect(observedAspect);

            ObservationKeyValueClass service = pf.getProxy();

            String value = service.getReturnValueAnnotationForPackagePrivateMethod();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("foo", value)
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnReturnValueOnSuperClass() {
            ObservationKeyValueSub service = getProxyWithObservedAspect(new ObservationKeyValueSub());

            String value = service.superMethod();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("superKey", value)
                .doesNotHaveError();
        }

        @Test
        void observationKeyValuesWithTextAsync() {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            service.getAnnotationForArgumentToString(15L);

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "15")
                .doesNotHaveError();
        }

        @Test
        void observationKeyValuesWithResolverAsync() {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            service.getAnnotationForValueResolver("foo");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "Value from myCustomValueResolver [foo]")
                .doesNotHaveError();
        }

        @Test
        void observationKeyValuesWithExpressionAsync() {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            service.getAnnotationForValueExpression("15L");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "hello characters.overridden")
                .doesNotHaveError();
        }

        @Test
        void multipleObservationKeyValuesWithExpressionAsync() {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            service.getMultipleAnnotationsForValueExpression(new DataHolder("zxe", "qwe"));

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("value1", "value1: zxe")
                .hasHighCardinalityKeyValue("value2", "value2.overridden: qwe")
                .doesNotHaveError();
        }

        @Test
        void multipleObservationKeyValuesWithinContainerWithExpressionAsync() {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            service.getMultipleAnnotationsWithContainerForValueExpression(new DataHolder("zxe", "qwe"));

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("value1", "value1: zxe")
                .hasHighCardinalityKeyValue("value2", "value2: qwe")
                .hasHighCardinalityKeyValue("value3", "value3.overridden: ZXEQWE")
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnPackagePrivateMethodAsync() {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            service.getAnnotationForPackagePrivateMethod("bar");

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("foo", "bar")
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnReturnValueWithTextAsync() throws ExecutionException, InterruptedException {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            Long value = service.getAnnotationForReturnValueToString().get();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", value.toString())
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnReturnValueWithResolverAsync() throws ExecutionException, InterruptedException {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            String value = service.getReturnValueAnnotationForValueResolver().get();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", String.format("Value from myCustomValueResolver [%s]", value))
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnReturnValueWithExpressionAsync() {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            service.getReturnValueAnnotationForValueExpression();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("test", "hello characters. overridden")
                .doesNotHaveError();
        }

        @Test
        void multipleObservationKeyValueOnReturnValueWithExpressionAsync()
                throws ExecutionException, InterruptedException {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            DataHolder value = service.getMultipleAnnotationsOnReturnValueForValueExpression().get();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("value1", "value1: " + value.value1)
                .hasHighCardinalityKeyValue("value2", "value2. overridden: " + value.value2)
                .doesNotHaveError();
        }

        @Test
        void multipleObservationKeyValueOnReturnValueWithinContainerWithExpressionAsync()
                throws ExecutionException, InterruptedException {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            DataHolder value = service.getMultipleAnnotationsOnReturnValueWithContainerForValueExpression().get();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("value1", "value1: " + value.value1)
                .hasHighCardinalityKeyValue("value2", "value2: " + value.value2)
                .hasHighCardinalityKeyValue("value3",
                        "value3. overridden: " + value.value1.toUpperCase(Locale.ROOT)
                                + value.value2.toUpperCase(Locale.ROOT))
                .doesNotHaveError();
        }

        @Test
        void observationKeyValueOnReturnValueOnPackagePrivateMethodAsync()
                throws ExecutionException, InterruptedException {
            ObservationKeyValueAsyncClass service = getProxyWithObservedAspect(new ObservationKeyValueAsyncClass());

            String value = service.getReturnValueAnnotationForPackagePrivateMethod().get();

            assertThat(registry).doesNotHaveAnyRemainingCurrentObservation()
                .hasSingleObservationThat()
                .hasBeenStopped()
                .hasNameEqualTo("method.observed")
                .hasHighCardinalityKeyValue("foo", value)
                .doesNotHaveError();
        }

        private <T> T getProxyWithObservedAspect(T object) {
            AspectJProxyFactory pf = new AspectJProxyFactory(object);
            pf.addAspect(observedAspect);
            return pf.getProxy();
        }

    }

    enum AnnotatedTestClass {

        CLASS_WITHOUT_INTERFACE(ObservationKeyValueClass.class),
        CLASS_WITH_INTERFACE(ObservationKeyValueClassChild.class);

        private final Class<? extends ObservationKeyValueClassInterface> clazz;

        AnnotatedTestClass(Class<? extends ObservationKeyValueClassInterface> clazz) {
            this.clazz = clazz;
        }

        @SuppressWarnings("unchecked")
        <T extends ObservationKeyValueClassInterface> T newInstance() {
            try {
                return (T) clazz.getDeclaredConstructor().newInstance();
            }
            catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

    }

    static class ObservationKeyValueAsyncClass {

        @Observed
        public CompletableFuture<Void> getAnnotationForValueResolver(
                @ObservationKeyValue(key = "test", resolver = ValueResolver.class) String test) {
            return CompletableFuture.completedFuture(null);
        }

        @Observed
        @ObservationKeyValue(key = "test", resolver = ValueResolver.class)
        public CompletableFuture<String> getReturnValueAnnotationForValueResolver() {
            return CompletableFuture.completedFuture("foo");
        }

        @Observed
        public CompletableFuture<Void> getAnnotationForValueExpression(
                @ObservationKeyValue(key = "test", expression = "'hello' + ' characters.overridden'") String test) {
            return CompletableFuture.completedFuture(null);
        }

        @Observed
        @ObservationKeyValue(key = "test", expression = "'hello' + ' characters. overridden'")
        public CompletableFuture<String> getReturnValueAnnotationForValueExpression() {
            return CompletableFuture.completedFuture("foo");
        }

        @Observed
        public CompletableFuture<Void> getAnnotationForArgumentToString(@ObservationKeyValue("test") Long param) {
            return CompletableFuture.completedFuture(null);
        }

        @Observed
        @ObservationKeyValue("test")
        public CompletableFuture<Long> getAnnotationForReturnValueToString() {
            return CompletableFuture.completedFuture(15L);
        }

        @Observed
        CompletableFuture<Void> getAnnotationForPackagePrivateMethod(@ObservationKeyValue("foo") String foo) {
            return CompletableFuture.completedFuture(null);
        }

        @Observed
        @ObservationKeyValue("foo")
        CompletableFuture<String> getReturnValueAnnotationForPackagePrivateMethod() {
            return CompletableFuture.completedFuture("bar");
        }

        @Observed
        public CompletableFuture<Void> getMultipleAnnotationsForValueExpression(
                @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1") @ObservationKeyValue(
                        key = "value2", expression = "'value2.overridden: ' + value2") DataHolder param) {
            return CompletableFuture.completedFuture(null);
        }

        @Observed
        @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1")
        @ObservationKeyValue(key = "value2", expression = "'value2. overridden: ' + value2")
        public CompletableFuture<DataHolder> getMultipleAnnotationsOnReturnValueForValueExpression() {
            return CompletableFuture.completedFuture(new DataHolder("zxe", "qwe"));
        }

        @Observed
        public CompletableFuture<Void> getMultipleAnnotationsWithContainerForValueExpression(@ObservationKeyValues({
                @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1"),
                @ObservationKeyValue(key = "value2", expression = "'value2: ' + value2"),
                @ObservationKeyValue(key = "value3",
                        expression = "'value3.overridden: ' + value1.toUpperCase + value2.toUpperCase") }) DataHolder param) {
            return CompletableFuture.completedFuture(null);
        }

        @Observed
        @ObservationKeyValues({ @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1"),
                @ObservationKeyValue(key = "value2", expression = "'value2: ' + value2"),
                @ObservationKeyValue(key = "value3",
                        expression = "'value3. overridden: ' + value1.toUpperCase + value2.toUpperCase") })
        public CompletableFuture<DataHolder> getMultipleAnnotationsOnReturnValueWithContainerForValueExpression() {
            return CompletableFuture.completedFuture(new DataHolder("zxe", "qwe"));
        }

    }

    static class ObservationKeyValueExceptionClass {

        @Observed
        @ObservationKeyValue(key = "test")
        public String exceptionReturnValue() {
            throw new RuntimeException("exceptionReturnValue");
        }

        @Observed
        public String exceptionParameter(@ObservationKeyValue(key = "test") String param) {
            throw new RuntimeException("exceptionParameter");
        }

    }

    static class ObservationKeyValueCardinalityClass {

        @Observed
        void lowCardinality(@ObservationKeyValue(key = "test", cardinality = Cardinality.LOW) String test) {
        }

        @Observed
        void highCardinlity(@ObservationKeyValue(key = "test", cardinality = Cardinality.HIGH) String test) {
        }

    }

    interface ObservationKeyValueClassInterface {

        @Observed
        void getAnnotationForValueResolver(
                @ObservationKeyValue(key = "test", resolver = ValueResolver.class) String test);

        @Observed
        @ObservationKeyValue(key = "test", resolver = ValueResolver.class)
        String getReturnValueAnnotationForValueResolver();

        @Observed
        void getAnnotationForValueExpression(
                @ObservationKeyValue(key = "test", expression = "'hello' + ' characters'") String test);

        @Observed
        @ObservationKeyValue(key = "test", expression = "'hello' + ' characters'")
        String getReturnValueAnnotationForValueExpression();

        @Observed
        void getAnnotationForArgumentToString(@ObservationKeyValue("test") Long param);

        @Observed
        @ObservationKeyValue("test")
        Long getAnnotationForReturnValueToString();

        @Observed
        void getMultipleAnnotationsForValueExpression(
                @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1") @ObservationKeyValue(
                        key = "value2", expression = "'value2: ' + value2") DataHolder param);

        @Observed
        @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1")
        @ObservationKeyValue(key = "value2", expression = "'value2: ' + value2")
        DataHolder getMultipleAnnotationsOnReturnValueForValueExpression();

        @Observed
        void getMultipleAnnotationsWithContainerForValueExpression(@ObservationKeyValues({
                @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1"),
                @ObservationKeyValue(key = "value2", expression = "'value2: ' + value2"),
                @ObservationKeyValue(key = "value3",
                        expression = "'value3: ' + value1.toUpperCase + value2.toUpperCase") }) DataHolder param);

        @Observed
        @ObservationKeyValues({ @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1"),
                @ObservationKeyValue(key = "value2", expression = "'value2: ' + value2"), @ObservationKeyValue(
                        key = "value3", expression = "'value3: ' + value1.toUpperCase + value2.toUpperCase") })
        DataHolder getMultipleAnnotationsOnReturnValueWithContainerForValueExpression();

    }

    static class ObservationKeyValueClass implements ObservationKeyValueClassInterface {

        @Observed
        @Override
        public void getAnnotationForValueResolver(
                @ObservationKeyValue(key = "test", resolver = ValueResolver.class) String test) {
        }

        @Observed
        @ObservationKeyValue(key = "test", resolver = ValueResolver.class)
        @Override
        public String getReturnValueAnnotationForValueResolver() {
            return "foo";
        }

        @Observed
        @Override
        public void getAnnotationForValueExpression(
                @ObservationKeyValue(key = "test", expression = "'hello' + ' characters.overridden'") String test) {
        }

        @Observed
        @ObservationKeyValue(key = "test", expression = "'hello' + ' characters. overridden'")
        @Override
        public String getReturnValueAnnotationForValueExpression() {
            return "foo";
        }

        @Observed
        @Override
        public void getAnnotationForArgumentToString(@ObservationKeyValue("test") Long param) {
        }

        @Observed
        @ObservationKeyValue("test")
        @Override
        public Long getAnnotationForReturnValueToString() {
            return 15L;
        }

        @Observed
        void getAnnotationForPackagePrivateMethod(@ObservationKeyValue("foo") String foo) {
        }

        @Observed
        @ObservationKeyValue("foo")
        String getReturnValueAnnotationForPackagePrivateMethod() {
            return "bar";
        }

        @Observed
        @Override
        public void getMultipleAnnotationsForValueExpression(
                @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1") @ObservationKeyValue(
                        key = "value2", expression = "'value2.overridden: ' + value2") DataHolder param) {

        }

        @Observed
        @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1")
        @ObservationKeyValue(key = "value2", expression = "'value2. overridden: ' + value2")
        @Override
        public DataHolder getMultipleAnnotationsOnReturnValueForValueExpression() {
            return new DataHolder("zxe", "qwe");
        }

        @Observed
        @Override
        public void getMultipleAnnotationsWithContainerForValueExpression(@ObservationKeyValues({
                @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1"),
                @ObservationKeyValue(key = "value2", expression = "'value2: ' + value2"),
                @ObservationKeyValue(key = "value3",
                        expression = "'value3.overridden: ' + value1.toUpperCase + value2.toUpperCase") }) DataHolder param) {
        }

        @Observed
        @ObservationKeyValues({ @ObservationKeyValue(key = "value1", expression = "'value1: ' + value1"),
                @ObservationKeyValue(key = "value2", expression = "'value2: ' + value2"),
                @ObservationKeyValue(key = "value3",
                        expression = "'value3. overridden: ' + value1.toUpperCase + value2.toUpperCase") })
        @Override
        public DataHolder getMultipleAnnotationsOnReturnValueWithContainerForValueExpression() {
            return new DataHolder("zxe", "qwe");
        }

    }

    static class ObservationKeyValueClassChild implements ObservationKeyValueClassInterface {

        @Observed
        @Override
        public void getAnnotationForValueResolver(String test) {
        }

        @Observed
        @Override
        public String getReturnValueAnnotationForValueResolver() {
            return "foo";
        }

        @Observed
        @Override
        public void getAnnotationForValueExpression(
                @ObservationKeyValue(key = "test", expression = "'hello' + ' characters.overridden'") String test) {
        }

        @Observed
        @ObservationKeyValue(key = "test", expression = "'hello' + ' characters. overridden'")
        @Override
        public String getReturnValueAnnotationForValueExpression() {
            return "foo";
        }

        @Observed
        @Override
        public void getAnnotationForArgumentToString(Long param) {
        }

        @Observed
        @Override
        public Long getAnnotationForReturnValueToString() {
            return 15L;
        }

        @Observed
        @Override
        public void getMultipleAnnotationsForValueExpression(
                @ObservationKeyValue(key = "value2", expression = "'value2.overridden: ' + value2") DataHolder param) {
        }

        @Observed
        @ObservationKeyValue(key = "value2", expression = "'value2. overridden: ' + value2")
        @Override
        public DataHolder getMultipleAnnotationsOnReturnValueForValueExpression() {
            return new DataHolder("zxe", "qwe");
        }

        @Observed
        @Override
        public void getMultipleAnnotationsWithContainerForValueExpression(@ObservationKeyValue(key = "value3",
                expression = "'value3.overridden: ' + value1.toUpperCase + value2.toUpperCase") DataHolder param) {
        }

        @Observed
        @ObservationKeyValue(key = "value3",
                expression = "'value3. overridden: ' + value1.toUpperCase + value2.toUpperCase")
        @Override
        public DataHolder getMultipleAnnotationsOnReturnValueWithContainerForValueExpression() {
            return new DataHolder("zxe", "qwe");
        }

    }

    static class ObservationKeyValueSuper {

        @Observed
        public void superMethod(@ObservationKeyValue("superKey") String foo) {
        }

        @Observed
        @ObservationKeyValue("superKey")
        public String superMethod() {
            return "someValue";
        }

    }

    static class ObservationKeyValueSub extends ObservationKeyValueSuper {

    }

    static class DataHolder {

        private final String value1;

        private final String value2;

        private DataHolder(String value1, String value2) {
            this.value1 = value1;
            this.value2 = value2;
        }

        public String getValue1() {
            return value1;
        }

        public String getValue2() {
            return value2;
        }

    }

    static class ObservedService {

        @Observed(name = "test.call", contextualName = "test#call",
                lowCardinalityKeyValues = { "abc", "123", "test", "42" })
        void call() {
            System.out.println("call");
        }

        @Observed(name = "test.error")
        void error() {
            System.out.println("error");
            throw new RuntimeException("simulated");
        }

        @Observed(name = "test.async")
        CompletableFuture<String> async(FakeAsyncTask fakeAsyncTask) {
            ContextSnapshot contextSnapshot = ContextSnapshotFactory.builder()
                .captureKeyPredicate(key -> true)
                .contextRegistry(ContextRegistry.getInstance())
                .build()
                .captureAll();
            return supplyAsync(fakeAsyncTask, contextSnapshot.wrapExecutor(Executors.newSingleThreadExecutor()));
        }

        @Observed(name = "test.async")
        CompletableFuture<String> async(FakeAsyncTask fakeAsyncTask, Executor singleThreadExecutor) {
            return supplyAsync(fakeAsyncTask, singleThreadExecutor);
        }

        @Observed(name = "test.async.passthrough")
        CompletableFuture<String> passThrough(CompletableFuture<String> future) {
            return future;
        }

        @Observed(name = "test.async.passthrough")
        CompletionStage<String> passThroughStage(CompletionStage<String> stage) {
            return stage;
        }

        @Observed(name = "test.async.failfast")
        CompletableFuture<String> failFast() {
            throw new RuntimeException("simulated");
        }

        @Observed(name = "test.supply")
        <T> T supply(Supplier<T> supplier) {
            System.out.println("supply");
            return supplier.get();
        }

        private CompletableFuture<String> supplyAsync(FakeAsyncTask fakeAsyncTask, Executor executor) {
            System.out.println("async");
            return CompletableFuture.supplyAsync(fakeAsyncTask, executor);
        }

    }

    interface TestBeanInterface {

        @Observed(name = "test.method", contextualName = "foo")
        default void testMethod(@HighCardinality(key = "foo") String foo) {

        }

    }

    // Example of an implementation class
    static class TestBean implements TestBeanInterface {

    }

    @Aspect
    static class AspectWithParameterHandler {

        private final HighCardinalityAnnotationHandler handler = new HighCardinalityAnnotationHandler(
                aClass -> parameter -> "", aClass -> (expression, parameter) -> "");

        private final ObservationRegistry observationRegistry = ObservationRegistry.create();

        @Around("execution (@io.micrometer.observation.annotation.Observed * *.*(..))")
        public @Nullable Object observeMethod(ProceedingJoinPoint pjp) throws Throwable {
            Observation observation = observationRegistry.getCurrentObservation();
            handler.addAnnotatedParameters(observation, pjp);
            return pjp.proceed();
        }

    }

    @Observed(name = "test.class", contextualName = "test.class#call",
            lowCardinalityKeyValues = { "abc", "123", "test", "42" })
    static class ObservedClassLevelAnnotatedService {

        void call() {
            System.out.println("call");
        }

        void error() {
            System.out.println("error");
            throw new RuntimeException("simulated");
        }

        CompletableFuture<String> async(FakeAsyncTask fakeAsyncTask) {
            System.out.println("async");
            ContextSnapshot contextSnapshot = ContextSnapshotFactory.builder()
                .captureKeyPredicate(key -> true)
                .contextRegistry(ContextRegistry.getInstance())
                .build()
                .captureAll();
            return CompletableFuture.supplyAsync(fakeAsyncTask,
                    contextSnapshot.wrapExecutor(Executors.newSingleThreadExecutor()));
        }

        @Observed(name = "test.class", contextualName = "test.class#annotatedOnMethod")
        void annotatedOnMethod() {
        }

        CompletableFuture<String> asyncNull() {
            return null;
        }

        CompletableFuture<String> passThrough(CompletableFuture<String> future) {
            return future;
        }

    }

    /**
     * Counts how many times each observation was stopped.
     * <p>
     * {@link TestObservationRegistry} already validates that an observation is not
     * stopped twice, but it does so by throwing from {@code Observation#stop()}. The
     * stage-completion callbacks under test swallow exceptions into a dependent stage no
     * one reads, so a double stop would go unnoticed. This handler makes it observable.
     */
    static class StopCountingHandler implements ObservationHandler<Observation.Context> {

        private final Map<Observation.Context, AtomicInteger> stops = Collections
            .synchronizedMap(new IdentityHashMap<>());

        @Override
        public void onStart(Observation.Context context) {
            stops.computeIfAbsent(context, key -> new AtomicInteger());
        }

        @Override
        public void onStop(Observation.Context context) {
            stops.computeIfAbsent(context, key -> new AtomicInteger()).incrementAndGet();
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
            return true;
        }

        int totalStops() {
            return stopCounts().stream().mapToInt(Integer::intValue).sum();
        }

        /**
         * Number of stops for each observation that was started.
         */
        List<Integer> stopCounts() {
            synchronized (stops) {
                List<Integer> counts = new ArrayList<>();
                stops.values().forEach(count -> counts.add(count.get()));
                return counts;
            }
        }

    }

    /**
     * A {@link CompletionStage} delegating to another one, with a customizable
     * {@link #toCompletableFuture()}.
     */
    static class DelegatingStage<T> implements CompletionStage<T> {

        private final CompletionStage<T> delegate;

        private final Supplier<CompletableFuture<T>> toCompletableFuture;

        /**
         * Creates a stage that does not support {@link #toCompletableFuture()}, as
         * permitted by the {@link CompletionStage} contract.
         */
        DelegatingStage(CompletionStage<T> delegate) {
            this(delegate, () -> {
                throw new UnsupportedOperationException();
            });
        }

        DelegatingStage(CompletionStage<T> delegate, Supplier<CompletableFuture<T>> toCompletableFuture) {
            this.delegate = delegate;
            this.toCompletableFuture = toCompletableFuture;
        }

        @Override
        public CompletableFuture<T> toCompletableFuture() {
            return toCompletableFuture.get();
        }

        @Override
        public <U> CompletionStage<U> thenApply(Function<? super T, ? extends U> fn) {
            return delegate.thenApply(fn);
        }

        @Override
        public <U> CompletionStage<U> thenApplyAsync(Function<? super T, ? extends U> fn) {
            return delegate.thenApplyAsync(fn);
        }

        @Override
        public <U> CompletionStage<U> thenApplyAsync(Function<? super T, ? extends U> fn, Executor executor) {
            return delegate.thenApplyAsync(fn, executor);
        }

        @Override
        public CompletionStage<Void> thenAccept(Consumer<? super T> action) {
            return delegate.thenAccept(action);
        }

        @Override
        public CompletionStage<Void> thenAcceptAsync(Consumer<? super T> action) {
            return delegate.thenAcceptAsync(action);
        }

        @Override
        public CompletionStage<Void> thenAcceptAsync(Consumer<? super T> action, Executor executor) {
            return delegate.thenAcceptAsync(action, executor);
        }

        @Override
        public CompletionStage<Void> thenRun(Runnable action) {
            return delegate.thenRun(action);
        }

        @Override
        public CompletionStage<Void> thenRunAsync(Runnable action) {
            return delegate.thenRunAsync(action);
        }

        @Override
        public CompletionStage<Void> thenRunAsync(Runnable action, Executor executor) {
            return delegate.thenRunAsync(action, executor);
        }

        @Override
        public <U, V> CompletionStage<V> thenCombine(CompletionStage<? extends U> other,
                BiFunction<? super T, ? super U, ? extends V> fn) {
            return delegate.thenCombine(other, fn);
        }

        @Override
        public <U, V> CompletionStage<V> thenCombineAsync(CompletionStage<? extends U> other,
                BiFunction<? super T, ? super U, ? extends V> fn) {
            return delegate.thenCombineAsync(other, fn);
        }

        @Override
        public <U, V> CompletionStage<V> thenCombineAsync(CompletionStage<? extends U> other,
                BiFunction<? super T, ? super U, ? extends V> fn, Executor executor) {
            return delegate.thenCombineAsync(other, fn, executor);
        }

        @Override
        public <U> CompletionStage<Void> thenAcceptBoth(CompletionStage<? extends U> other,
                BiConsumer<? super T, ? super U> action) {
            return delegate.thenAcceptBoth(other, action);
        }

        @Override
        public <U> CompletionStage<Void> thenAcceptBothAsync(CompletionStage<? extends U> other,
                BiConsumer<? super T, ? super U> action) {
            return delegate.thenAcceptBothAsync(other, action);
        }

        @Override
        public <U> CompletionStage<Void> thenAcceptBothAsync(CompletionStage<? extends U> other,
                BiConsumer<? super T, ? super U> action, Executor executor) {
            return delegate.thenAcceptBothAsync(other, action, executor);
        }

        @Override
        public CompletionStage<Void> runAfterBoth(CompletionStage<?> other, Runnable action) {
            return delegate.runAfterBoth(other, action);
        }

        @Override
        public CompletionStage<Void> runAfterBothAsync(CompletionStage<?> other, Runnable action) {
            return delegate.runAfterBothAsync(other, action);
        }

        @Override
        public CompletionStage<Void> runAfterBothAsync(CompletionStage<?> other, Runnable action, Executor executor) {
            return delegate.runAfterBothAsync(other, action, executor);
        }

        @Override
        public <U> CompletionStage<U> applyToEither(CompletionStage<? extends T> other, Function<? super T, U> fn) {
            return delegate.applyToEither(other, fn);
        }

        @Override
        public <U> CompletionStage<U> applyToEitherAsync(CompletionStage<? extends T> other,
                Function<? super T, U> fn) {
            return delegate.applyToEitherAsync(other, fn);
        }

        @Override
        public <U> CompletionStage<U> applyToEitherAsync(CompletionStage<? extends T> other, Function<? super T, U> fn,
                Executor executor) {
            return delegate.applyToEitherAsync(other, fn, executor);
        }

        @Override
        public CompletionStage<Void> acceptEither(CompletionStage<? extends T> other, Consumer<? super T> action) {
            return delegate.acceptEither(other, action);
        }

        @Override
        public CompletionStage<Void> acceptEitherAsync(CompletionStage<? extends T> other, Consumer<? super T> action) {
            return delegate.acceptEitherAsync(other, action);
        }

        @Override
        public CompletionStage<Void> acceptEitherAsync(CompletionStage<? extends T> other, Consumer<? super T> action,
                Executor executor) {
            return delegate.acceptEitherAsync(other, action, executor);
        }

        @Override
        public CompletionStage<Void> runAfterEither(CompletionStage<?> other, Runnable action) {
            return delegate.runAfterEither(other, action);
        }

        @Override
        public CompletionStage<Void> runAfterEitherAsync(CompletionStage<?> other, Runnable action) {
            return delegate.runAfterEitherAsync(other, action);
        }

        @Override
        public CompletionStage<Void> runAfterEitherAsync(CompletionStage<?> other, Runnable action, Executor executor) {
            return delegate.runAfterEitherAsync(other, action, executor);
        }

        @Override
        public <U> CompletionStage<U> thenCompose(Function<? super T, ? extends CompletionStage<U>> fn) {
            return delegate.thenCompose(fn);
        }

        @Override
        public <U> CompletionStage<U> thenComposeAsync(Function<? super T, ? extends CompletionStage<U>> fn) {
            return delegate.thenComposeAsync(fn);
        }

        @Override
        public <U> CompletionStage<U> thenComposeAsync(Function<? super T, ? extends CompletionStage<U>> fn,
                Executor executor) {
            return delegate.thenComposeAsync(fn, executor);
        }

        @Override
        public <U> CompletionStage<U> handle(BiFunction<? super T, Throwable, ? extends U> fn) {
            return delegate.handle(fn);
        }

        @Override
        public <U> CompletionStage<U> handleAsync(BiFunction<? super T, Throwable, ? extends U> fn) {
            return delegate.handleAsync(fn);
        }

        @Override
        public <U> CompletionStage<U> handleAsync(BiFunction<? super T, Throwable, ? extends U> fn, Executor executor) {
            return delegate.handleAsync(fn, executor);
        }

        @Override
        public CompletionStage<T> whenComplete(BiConsumer<? super T, ? super Throwable> action) {
            return delegate.whenComplete(action);
        }

        @Override
        public CompletionStage<T> whenCompleteAsync(BiConsumer<? super T, ? super Throwable> action) {
            return delegate.whenCompleteAsync(action);
        }

        @Override
        public CompletionStage<T> whenCompleteAsync(BiConsumer<? super T, ? super Throwable> action,
                Executor executor) {
            return delegate.whenCompleteAsync(action, executor);
        }

        @Override
        public CompletionStage<T> exceptionally(Function<Throwable, ? extends T> fn) {
            return delegate.exceptionally(fn);
        }

    }

    static class FakeAsyncTask implements Supplier<String> {

        private final @Nullable String result;

        private final @Nullable RuntimeException exception;

        private final CountDownLatch countDownLatch;

        FakeAsyncTask(String result) {
            this(result, null);
        }

        FakeAsyncTask(RuntimeException exception) {
            this(null, exception);
        }

        private FakeAsyncTask(@Nullable String result, @Nullable RuntimeException exception) {
            this.result = result;
            this.exception = exception;
            this.countDownLatch = new CountDownLatch(1);
        }

        public void proceed() {
            countDownLatch.countDown();
        }

        @Override
        public @Nullable String get() {
            try {
                countDownLatch.await();
            }
            catch (InterruptedException e) {
                throw new RuntimeException(e);
            }

            if (exception != null) {
                throw exception;
            }
            else {
                return result;
            }
        }

    }

    static class CustomObservationConvention implements ObservationConvention<ObservedAspect.ObservedAspectContext> {

        @Override
        public KeyValues getLowCardinalityKeyValues(ObservedAspect.ObservedAspectContext context) {
            return KeyValues.of("test", "24");
        }

        @Override
        public boolean supportsContext(Observation.Context context) {
            return context instanceof ObservedAspect.ObservedAspectContext;
        }

    }

}
