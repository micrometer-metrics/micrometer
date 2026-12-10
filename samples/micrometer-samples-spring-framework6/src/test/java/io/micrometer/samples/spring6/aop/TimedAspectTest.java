/*
 * Copyright 2017 VMware, Inc.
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

import io.micrometer.common.annotation.ValueExpressionResolver;
import io.micrometer.common.annotation.ValueResolver;
import io.micrometer.core.Issue;
import io.micrometer.core.annotation.Timed;
import io.micrometer.core.aop.MeterTag;
import io.micrometer.core.aop.MeterTagAnnotationHandler;
import io.micrometer.core.aop.MeterTags;
import io.micrometer.core.aop.TimedAspect;
import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.distribution.DistributionStatisticConfig;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import io.micrometer.core.instrument.distribution.pause.PauseDetector;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.core.instrument.util.TimeUtils;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

import java.time.Duration;
import java.util.Locale;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

import static java.util.concurrent.CompletableFuture.supplyAsync;
import static org.assertj.core.api.Assertions.*;
import static org.assertj.core.api.Assertions.assertThatNoException;
import static org.awaitility.Awaitility.await;

@SuppressWarnings("TypeParameterUnusedInFormals")
class TimedAspectTest {

    @Test
    void timeMethod() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry));

        TimedService service = pf.getProxy();

        service.call();

        assertThat(registry.get("call")
            .tag("class", getClass().getName() + "$TimedService")
            .tag("method", "call")
            .tag("extra", "tag")
            .timer()
            .count()).isEqualTo(1);
    }

    @Test
    void timeMethodWithSkipPredicate() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry, (Predicate<ProceedingJoinPoint>) pjp -> true));

        TimedService service = pf.getProxy();

        service.call();

        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void timeMethodWithLongTaskTimer() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry));

        TimedService service = pf.getProxy();

        service.longCall();

        assertThat(registry.get("longCall")
            .tag("class", getClass().getName() + "$TimedService")
            .tag("method", "longCall")
            .tag("extra", "tag")
            .longTaskTimers()).hasSize(1);
    }

    @Test
    void timeMethodWithSloTimer() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry));

        TimedService service = pf.getProxy();

        service.sloCall();

        assertThat(registry.get("sloCall")
            .tag("class", getClass().getName() + "$TimedService")
            .tag("method", "sloCall")
            .tag("extra", "tag")
            .timer()
            .takeSnapshot()
            .histogramCounts()).extracting(CountAtBucket::bucket)
            .containsExactly(TimeUtils.secondsToUnit(0.1, TimeUnit.NANOSECONDS),
                    TimeUtils.secondsToUnit(0.5, TimeUnit.NANOSECONDS));
    }

    @Test
    void timeMethodWithPercentilesTimer() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry));

        TimedService service = pf.getProxy();

        service.percentilesCall();

        assertThat(registry.get("percentilesCall")
            .tag("class", getClass().getName() + "$TimedService")
            .tag("method", "percentilesCall")
            .timer()
            .takeSnapshot()
            .percentileValues()).extracting(ValueAtPercentile::percentile).containsExactly(0.1, 0.5);
    }

    @Test
    void timeMethodFailure() {
        MeterRegistry failingRegistry = new FailingMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(failingRegistry));

        TimedService service = pf.getProxy();

        service.call();

        assertThat(failingRegistry.getMeters()).isEmpty();
    }

    @Test
    void timeMethodFailureWithLongTaskTimer() {
        MeterRegistry failingRegistry = new FailingMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(failingRegistry));

        TimedService service = pf.getProxy();

        service.longCall();

        assertThat(failingRegistry.getMeters()).isEmpty();
    }

    @Test
    void timeMethodWithError() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry));

        TimedService service = pf.getProxy();

        assertThat(registry.getMeters()).isEmpty();

        assertThatThrownBy(service::callRaisingError).isInstanceOf(TestError.class);

        assertThat(registry.get("callRaisingError")
            .tag("class", getClass().getName() + "$TimedService")
            .tag("method", "callRaisingError")
            .tag("extra", "tag")
            .tag("exception", "TestError")
            .timer()
            .count()).isEqualTo(1);
    }

    @Test
    void timeMethodWithErrorAndLongTaskTimer() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry));

        TimedService service = pf.getProxy();

        assertThat(registry.getMeters()).isEmpty();

        assertThatThrownBy(service::longCallRaisingError).isInstanceOf(TestError.class);

        assertThat(registry.get("longCallRaisingError")
            .tag("class", getClass().getName() + "$TimedService")
            .tag("method", "longCallRaisingError")
            .tag("extra", "tag")
            .longTaskTimer()
            .activeTasks()).isEqualTo(0);
    }

    @Test
    void timeMethodWhenCompleted() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new AsyncTimedService());
        pf.addAspect(new TimedAspect(registry));

        AsyncTimedService service = pf.getProxy();

        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = service.call(guardedResult);

        assertThat(registry.getMeters()).isEmpty();

        guardedResult.complete();
        completableFuture.join();

        assertThat(registry.get("call")
            .tag("class", getClass().getName() + "$AsyncTimedService")
            .tag("method", "call")
            .tag("extra", "tag")
            .tag("exception", "none")
            .timer()
            .count()).isEqualTo(1);
    }

    @Test
    void timeMethodWhenCompletedExceptionally() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new AsyncTimedService());
        pf.addAspect(new TimedAspect(registry));

        AsyncTimedService service = pf.getProxy();

        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = service.call(guardedResult);

        assertThat(registry.getMeters()).isEmpty();

        guardedResult.complete(new IllegalStateException("simulated"));
        assertThatThrownBy(completableFuture::join).isInstanceOf(CompletionException.class);

        assertThat(registry.get("call")
            .tag("class", getClass().getName() + "$AsyncTimedService")
            .tag("method", "call")
            .tag("extra", "tag")
            .tag("exception", "IllegalStateException")
            .timer()
            .count()).isEqualTo(1);
    }

    @Test
    void timeMethodWhenReturnCompletionStageNull() {
        MeterRegistry registry = new SimpleMeterRegistry();
        AspectJProxyFactory pf = new AspectJProxyFactory(new AsyncTimedService());
        pf.addAspect(new TimedAspect(registry));
        AsyncTimedService service = pf.getProxy();
        CompletableFuture<?> completableFuture = service.callNull();
        assertThat(completableFuture).isNull();
        assertThat(registry.getMeters()).isNotEmpty();
        assertThat(registry.get("callNull")
            .tag("class", getClass().getName() + "$AsyncTimedService")
            .tag("method", "callNull")
            .tag("extra", "tag")
            .tag("exception", "none")
            .timer()
            .count()).isEqualTo(1);
    }

    @Test
    void timeMethodWithLongTaskTimerWhenCompleted() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new AsyncTimedService());
        pf.addAspect(new TimedAspect(registry));

        AsyncTimedService service = pf.getProxy();

        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = service.longCall(guardedResult);

        assertThat(registry.find("longCall")
            .tag("class", getClass().getName() + "$AsyncTimedService")
            .tag("method", "longCall")
            .tag("extra", "tag")
            .longTaskTimer()
            .activeTasks()).isEqualTo(1);

        guardedResult.complete();
        completableFuture.join();

        assertThat(registry.get("longCall")
            .tag("class", getClass().getName() + "$AsyncTimedService")
            .tag("method", "longCall")
            .tag("extra", "tag")
            .longTaskTimer()
            .activeTasks()).isEqualTo(0);
    }

    @Test
    void timeMethodWithLongTaskTimerWhenCompletedExceptionally() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new AsyncTimedService());
        pf.addAspect(new TimedAspect(registry));

        AsyncTimedService service = pf.getProxy();

        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = service.longCall(guardedResult);

        assertThat(registry.find("longCall")
            .tag("class", getClass().getName() + "$AsyncTimedService")
            .tag("method", "longCall")
            .tag("extra", "tag")
            .longTaskTimer()
            .activeTasks()).isEqualTo(1);

        guardedResult.complete(new IllegalStateException("simulated"));
        assertThatThrownBy(completableFuture::join).isInstanceOf(CompletionException.class);

        assertThat(registry.get("longCall")
            .tag("class", getClass().getName() + "$AsyncTimedService")
            .tag("method", "longCall")
            .tag("extra", "tag")
            .longTaskTimer()
            .activeTasks()).isEqualTo(0);
    }

    @Test
    void timeMethodWithLongTaskTimerWhenReturnCompletionStageNull() {
        MeterRegistry registry = new SimpleMeterRegistry();
        AspectJProxyFactory pf = new AspectJProxyFactory(new AsyncTimedService());
        pf.addAspect(new TimedAspect(registry));
        AsyncTimedService service = pf.getProxy();
        CompletableFuture<?> completableFuture = service.longCallNull();
        assertThat(completableFuture).isNull();
        assertThat(registry.get("longCallNull")
            .tag("class", getClass().getName() + "$AsyncTimedService")
            .tag("method", "longCallNull")
            .tag("extra", "tag")
            .longTaskTimers()).hasSize(1);
        assertThat(registry.find("longCallNull")
            .tag("class", getClass().getName() + "$AsyncTimedService")
            .tag("method", "longCallNull")
            .tag("extra", "tag")
            .longTaskTimer()
            .activeTasks()).isEqualTo(0);
    }

    @Test
    void timeMethodFailureWhenCompletedExceptionally() {
        MeterRegistry failingRegistry = new FailingMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new AsyncTimedService());
        pf.addAspect(new TimedAspect(failingRegistry));

        AsyncTimedService service = pf.getProxy();

        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = service.call(guardedResult);
        guardedResult.complete();
        completableFuture.join();

        assertThat(failingRegistry.getMeters()).isEmpty();
    }

    @Test
    void timeMethodFailureWithLongTaskTimerWhenCompleted() {
        MeterRegistry failingRegistry = new FailingMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new AsyncTimedService());
        pf.addAspect(new TimedAspect(failingRegistry));

        AsyncTimedService service = pf.getProxy();

        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = service.longCall(guardedResult);
        guardedResult.complete();
        completableFuture.join();

        assertThat(failingRegistry.getMeters()).isEmpty();
    }

    @Test
    void timeClass() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedClass());
        pf.addAspect(new TimedAspect(registry));

        TimedClass service = pf.getProxy();

        service.call();

        assertThat(registry.get("call")
            .tag("class", this.getClass().getName() + "$TimedClass")
            .tag("method", "call")
            .tag("extra", "tag")
            .timer()
            .count()).isEqualTo(1);
    }

    @Test
    void timeClassWithSkipPredicate() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedClass());
        pf.addAspect(new TimedAspect(registry, (Predicate<ProceedingJoinPoint>) pjp -> true));

        TimedClass service = pf.getProxy();

        service.call();

        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void timeClassImplementingInterface() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedImpl());
        pf.addAspect(new TimedAspect(registry));

        TimedInterface service = pf.getProxy();

        service.call();

        assertThat(registry.get("call")
            .tag("class", this.getClass().getName() + "$TimedInterface")
            .tag("method", "call")
            .tag("extra", "tag")
            .timer()
            .count()).isEqualTo(1);
    }

    @Test
    void timeClassFailure() {
        MeterRegistry failingRegistry = new FailingMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedClass());
        pf.addAspect(new TimedAspect(failingRegistry));

        TimedClass service = pf.getProxy();

        service.call();

        assertThat(failingRegistry.getMeters()).isEmpty();
    }

    @Issue("#5584")
    void pjpFunctionThrows() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry, (Function<ProceedingJoinPoint, Iterable<Tag>>) jp -> {
            throw new RuntimeException("test");
        }));

        TimedService service = pf.getProxy();

        service.call();

        assertThat(registry.get("call").tag("extra", "tag").timer().count()).isEqualTo(1);
    }

    @Test
    void ignoreClassLevelAnnotationIfMethodLevelPresent() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedClass());
        pf.addAspect(new TimedAspect(registry));

        TimedClass service = pf.getProxy();

        service.annotatedOnMethod();

        assertThat(registry.getMeters()).hasSize(1);
        assertThat(registry.get("annotatedOnMethod")
            .tag("class", this.getClass().getName() + "$TimedClass")
            .tag("method", "annotatedOnMethod")
            .tag("extra", "tag2")
            .timer()
            .count()).isEqualTo(1);
    }

    @Test
    @Issue("#2461")
    void timeMethodWithJoinPoint() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry,
                (Function<ProceedingJoinPoint, Iterable<Tag>>) jp -> Tags.of("extra", "override")));

        TimedService service = pf.getProxy();

        service.call();

        assertThat(registry.get("call").tag("extra", "override").timer().count()).isEqualTo(1);
    }

    @Test
    void brokenExtraTags() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new TimedService());
        pf.addAspect(new TimedAspect(registry));

        TimedService service = pf.getProxy();

        assertThatNoException().isThrownBy(() -> service.brokenExtraTags());
        assertThat(registry.getMeters()).isEmpty();
    }

    @Test
    void brokenExtraTagsWithCompletionStage() {
        MeterRegistry registry = new SimpleMeterRegistry();

        AspectJProxyFactory pf = new AspectJProxyFactory(new AsyncTimedService());
        pf.addAspect(new TimedAspect(registry));

        AsyncTimedService service = pf.getProxy();

        assertThatNoException().isThrownBy(() -> service.brokenExtraTags().get());
        assertThat(registry.getMeters()).isEmpty();
    }

    /**
     * The caller completing or cancelling the returned {@link CompletableFuture} (for
     * example with {@code cancel} or {@code orTimeout}) before the method's own stage
     * completes must still record, exactly once, and must not complete or cancel the
     * method's own stage.
     */
    @Nested
    @SuppressWarnings("FutureReturnValueIgnored")
    class CallerCompletesReturnedFutureTests {

        private final MeterRegistry registry = new SimpleMeterRegistry();

        private final PassThroughTimedService service = proxy(new TimedAspect(registry));

        private PassThroughTimedService proxy(TimedAspect aspect) {
            AspectJProxyFactory pf = new AspectJProxyFactory(new PassThroughTimedService());
            pf.addAspect(aspect);
            return pf.getProxy();
        }

        private long timerCount() {
            return registry.find("passThrough").timers().stream().mapToLong(Timer::count).sum();
        }

        private long timerCount(String exception) {
            return registry.get("passThrough").tag("exception", exception).timer().count();
        }

        private int activeLongTasks() {
            return registry.get("longPassThrough").longTaskTimer().activeTasks();
        }

        @Test
        void cancellingReturnedFutureRecordsTimerAndLeavesSourceAlone() {
            CompletableFuture<String> source = new CompletableFuture<>();
            AtomicInteger sourceCallbacks = new AtomicInteger();
            source.whenComplete((result, error) -> sourceCallbacks.incrementAndGet());
            CompletableFuture<String> returned = service.passThrough(source);

            assertThat(returned.cancel(true)).isTrue();

            assertThat(timerCount("CancellationException")).isEqualTo(1);
            assertThat(timerCount()).isEqualTo(1);
            assertThat(source).isNotDone();
            assertThat(sourceCallbacks).hasValue(0);
        }

        @Test
        void completingReturnedFutureRecordsTimerAndLeavesSourceAlone() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);

            assertThat(returned.complete("from caller")).isTrue();

            assertThat(timerCount("none")).isEqualTo(1);
            assertThat(timerCount()).isEqualTo(1);
            assertThat(source).isNotDone();
        }

        @Test
        void completingReturnedFutureExceptionallyRecordsTimerWithException() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);

            assertThat(returned.completeExceptionally(new IllegalStateException("simulated"))).isTrue();

            assertThat(timerCount("IllegalStateException")).isEqualTo(1);
            assertThat(timerCount()).isEqualTo(1);
            assertThat(source).isNotDone();
        }

        @Test
        void timingOutReturnedFutureRecordsTimerWithTimeoutException() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);

            returned.orTimeout(10, TimeUnit.MILLISECONDS);

            // recorded on the timeout scheduler thread
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(timerCount("TimeoutException")).isEqualTo(1);
                assertThat(timerCount()).isEqualTo(1);
            });
            assertThat(source).isNotDone();
        }

        @Test
        void completingReturnedFutureOnTimeoutRecordsTimer() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);

            returned.completeOnTimeout("fallback", 10, TimeUnit.MILLISECONDS);

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(timerCount("none")).isEqualTo(1);
                assertThat(timerCount()).isEqualTo(1);
            });
            assertThat(source).isNotDone();
        }

        @Test
        void completingSourceAfterReturnedFutureWasCancelledDoesNotRecordAgain() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);
            returned.cancel(true);

            assertThat(source.complete("later")).isTrue();

            assertThat(timerCount("CancellationException")).isEqualTo(1);
            assertThat(timerCount()).isEqualTo(1);
        }

        @Test
        void cancellingReturnedFutureAfterSourceCompletedDoesNotRecordAgain() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);
            source.complete("result");

            assertThat(returned.cancel(true)).isFalse();

            assertThat(timerCount("none")).isEqualTo(1);
            assertThat(timerCount()).isEqualTo(1);
        }

        @Test
        void cancellingReturnedFutureWhileRecordingRecordsOnlyOnce() throws Exception {
            CountDownLatch recordingEntered = new CountDownLatch(1);
            CountDownLatch releaseRecording = new CountDownLatch(1);
            AtomicBoolean blockNextRecording = new AtomicBoolean();
            // the tags are resolved while recording, so this blocks the first recording
            Function<ProceedingJoinPoint, Iterable<Tag>> blockingTags = pjp -> {
                if (blockNextRecording.compareAndSet(true, false)) {
                    recordingEntered.countDown();
                    try {
                        releaseRecording.await(5, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
                return Tags.empty();
            };
            PassThroughTimedService blockingService = proxy(new TimedAspect(registry, blockingTags));
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = blockingService.passThrough(source);
            blockNextRecording.set(true);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<Boolean> completer = executor.submit(() -> source.complete("result"));
                assertThat(recordingEntered.await(5, TimeUnit.SECONDS)).isTrue();

                // the returned future is not done yet: the source completion is recording
                returned.cancel(true);

                releaseRecording.countDown();
                assertThat(completer.get(5, TimeUnit.SECONDS)).isTrue();
            }
            finally {
                releaseRecording.countDown();
                executor.shutdownNow();
            }

            assertThat(timerCount("none")).isEqualTo(1);
            assertThat(timerCount()).isEqualTo(1);
        }

        @Test
        void cancelRacingWithCompletionRecordsEachCallExactlyOnce() throws Exception {
            int iterations = 1_000;
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                for (int i = 0; i < iterations; i++) {
                    CompletableFuture<String> source = new CompletableFuture<>();
                    CompletableFuture<String> returned = service.passThrough(source);
                    CyclicBarrier barrier = new CyclicBarrier(2);
                    Future<Boolean> canceller = executor.submit(() -> {
                        barrier.await();
                        return returned.cancel(true);
                    });
                    Future<Boolean> completer = executor.submit(() -> {
                        barrier.await();
                        return source.complete("result");
                    });
                    canceller.get(5, TimeUnit.SECONDS);
                    completer.get(5, TimeUnit.SECONDS);
                }
            }
            finally {
                executor.shutdownNow();
            }

            assertThat(timerCount()).isEqualTo(iterations);
        }

        @Test
        void returnedStageThatIsNotACompletableFutureGetsNoExtraDependent() {
            CompletableFuture<String> delegate = new CompletableFuture<>();
            AtomicInteger whenCompleteCalls = new AtomicInteger();

            service.passThroughStage(new WhenCompleteCountingStage<>(delegate, whenCompleteCalls));

            // only the action that records when the method's stage completes
            assertThat(whenCompleteCalls).hasValue(1);

            delegate.complete("result");

            assertThat(registry.get("passThroughStage").tag("exception", "none").timer().count()).isEqualTo(1);
        }

        @Test
        void cancellingReturnedFutureStopsLongTaskTimerAndLeavesSourceAlone() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.longPassThrough(source);
            assertThat(activeLongTasks()).isEqualTo(1);

            returned.cancel(true);

            assertThat(activeLongTasks()).isZero();
            assertThat(source).isNotDone();

            source.complete("later");

            assertThat(activeLongTasks()).isZero();
        }

        @Test
        void completingReturnedFutureStopsLongTaskTimer() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.longPassThrough(source);

            returned.complete("from caller");

            assertThat(activeLongTasks()).isZero();
            assertThat(source).isNotDone();
        }

        @Test
        void timingOutReturnedFutureStopsLongTaskTimer() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.longPassThrough(source);

            returned.orTimeout(10, TimeUnit.MILLISECONDS);

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> assertThat(activeLongTasks()).isZero());
            assertThat(source).isNotDone();
        }

        @Test
        void cancelRacingWithCompletionLeavesNoActiveLongTask() throws Exception {
            int iterations = 1_000;
            ExecutorService executor = Executors.newFixedThreadPool(2);
            try {
                for (int i = 0; i < iterations; i++) {
                    CompletableFuture<String> source = new CompletableFuture<>();
                    CompletableFuture<String> returned = service.longPassThrough(source);
                    CyclicBarrier barrier = new CyclicBarrier(2);
                    Future<Boolean> canceller = executor.submit(() -> {
                        barrier.await();
                        return returned.cancel(true);
                    });
                    Future<Boolean> completer = executor.submit(() -> {
                        barrier.await();
                        return source.complete("result");
                    });
                    canceller.get(5, TimeUnit.SECONDS);
                    completer.get(5, TimeUnit.SECONDS);
                }
            }
            finally {
                executor.shutdownNow();
            }

            assertThat(activeLongTasks()).isZero();
        }

    }

    static class PassThroughTimedService {

        @Timed("passThrough")
        CompletableFuture<String> passThrough(CompletableFuture<String> future) {
            return future;
        }

        @Timed(value = "longPassThrough", longTask = true)
        CompletableFuture<String> longPassThrough(CompletableFuture<String> future) {
            return future;
        }

        @Timed("passThroughStage")
        CompletionStage<String> passThroughStage(CompletionStage<String> stage) {
            return stage;
        }

    }

    @Nested
    class MeterTagsTests {

        ValueResolver valueResolver = parameter -> "Value from myCustomTagValueResolver [" + parameter + "]";

        ValueExpressionResolver valueExpressionResolver = new SpelValueExpressionResolver();

        MeterTagAnnotationHandler meterTagAnnotationHandler = new MeterTagAnnotationHandler(aClass -> valueResolver,
                aClass -> valueExpressionResolver);

        MeterRegistry registry;

        TimedAspect timedAspect;

        @BeforeEach
        void setup() {
            registry = new SimpleMeterRegistry();
            timedAspect = new TimedAspect(registry);
            timedAspect.setMeterTagAnnotationHandler(meterTagAnnotationHandler);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsWithText(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            service.getAnnotationForArgumentToString(15L);

            assertThat(registry.get("method.timed").tag("test", "15").timer().count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsWithResolver(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            service.getAnnotationForTagValueResolver("foo");

            assertThat(registry.get("method.timed")
                .tag("test", "Value from myCustomTagValueResolver [foo]")
                .timer()
                .count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsWithExpression(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            service.getAnnotationForTagValueExpression("15L");

            assertThat(registry.get("method.timed").tag("test", "hello characters.overridden").timer().count())
                .isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void multipleMeterTagsWithExpression(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            service.getMultipleAnnotationsForTagValueExpression(new DataHolder("zxe", "qwe"));

            assertThat(registry.get("method.timed")
                .tag("value1", "value1: zxe")
                .tag("value2", "value2.overridden: qwe")
                .timer()
                .count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void multipleMeterTagsWithinContainerWithExpression(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            service.getMultipleAnnotationsWithContainerForTagValueExpression(new DataHolder("zxe", "qwe"));

            assertThat(registry.get("method.timed")
                .tag("value1", "value1: zxe")
                .tag("value2", "value2: qwe")
                .tag("value3", "value3.overridden: ZXEQWE")
                .timer()
                .count()).isEqualTo(1);
        }

        @Test
        void meterTagOnPackagePrivateMethod() {
            AspectJProxyFactory pf = new AspectJProxyFactory(new MeterTagClass());
            pf.setProxyTargetClass(true);
            pf.addAspect(timedAspect);

            MeterTagClass service = pf.getProxy();

            service.getAnnotationForPackagePrivateMethod("bar");

            assertThat(registry.get("method.timed").tag("foo", "bar").timer().count()).isEqualTo(1);
        }

        @Test
        void meterTagOnSuperClass() {
            MeterTagSub service = getProxyWithTimedAspect(new MeterTagSub());

            service.superMethod("someValue");

            assertThat(registry.get("method.timed").tag("superTag", "someValue").timer().count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsOnReturnValueWithText(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            Long value = service.getAnnotationForReturnValueToString();

            assertThat(registry.get("method.timed").tag("test", value.toString()).timer().count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsOnReturnValueWithResolver(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            String value = service.getReturnValueAnnotationForTagValueResolver();

            assertThat(registry.get("method.timed")
                .tag("test", String.format("Value from myCustomTagValueResolver [%s]", value))
                .timer()
                .count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsOnReturnValueWithExpression(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            service.getReturnValueAnnotationForTagValueExpression();

            assertThat(registry.get("method.timed").tag("test", "hello characters. overridden").timer().count())
                .isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void multipleMeterTagsOnReturnValueWithExpression(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            DataHolder value = service.getMultipleAnnotationsOnReturnValueForTagValueExpression();

            assertThat(registry.get("method.timed")
                .tag("value1", "value1: " + value.value1)
                .tag("value2", "value2. overridden: " + value.value2)
                .timer()
                .count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void multipleMeterTagsOnReturnValueWithinContainerWithExpression(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithTimedAspect(annotatedClass.newInstance());

            DataHolder value = service.getMultipleAnnotationsOnReturnValueWithContainerForTagValueExpression();

            assertThat(registry.get("method.timed")
                .tag("value1", "value1: " + value.value1)
                .tag("value2", "value2: " + value.value2)
                .tag("value3",
                        "value3. overridden: " + value.value1.toUpperCase(Locale.ROOT)
                                + value.value2.toUpperCase(Locale.ROOT))
                .timer()
                .count()).isEqualTo(1);
        }

        @Test
        void meterTagOnReturnValueOnPackagePrivateMethod() {
            AspectJProxyFactory pf = new AspectJProxyFactory(new MeterTagClass());
            pf.setProxyTargetClass(true);
            pf.addAspect(timedAspect);

            MeterTagClass service = pf.getProxy();

            String value = service.getReturnValueAnnotationForPackagePrivateMethod();

            assertThat(registry.get("method.timed").tag("foo", value).timer().count()).isEqualTo(1);
        }

        @Test
        void meterTagOnReturnValueOnSuperClass() {
            MeterTagSub service = getProxyWithTimedAspect(new MeterTagSub());

            String value = service.superMethod();

            assertThat(registry.get("method.timed").tag("superTag", value).timer().count()).isEqualTo(1);
        }

        private <T> T getProxyWithTimedAspect(T object) {
            AspectJProxyFactory pf = new AspectJProxyFactory(object);
            pf.addAspect(timedAspect);
            return pf.getProxy();
        }

    }

    enum AnnotatedTestClass {

        CLASS_WITHOUT_INTERFACE(MeterTagClass.class), CLASS_WITH_INTERFACE(MeterTagClassChild.class);

        private final Class<? extends MeterTagClassInterface> clazz;

        AnnotatedTestClass(Class<? extends MeterTagClassInterface> clazz) {
            this.clazz = clazz;
        }

        @SuppressWarnings("unchecked")
        <T extends MeterTagClassInterface> T newInstance() {
            try {
                return (T) clazz.getDeclaredConstructor().newInstance();
            }
            catch (Exception e) {
                throw new RuntimeException(e);
            }
        }

    }

    interface MeterTagClassInterface {

        @Timed
        void getAnnotationForTagValueResolver(@MeterTag(key = "test", resolver = ValueResolver.class) String test);

        @Timed
        @MeterTag(key = "test", resolver = ValueResolver.class)
        String getReturnValueAnnotationForTagValueResolver();

        @Timed
        void getAnnotationForTagValueExpression(
                @MeterTag(key = "test", expression = "'hello' + ' characters'") String test);

        @Timed
        @MeterTag(key = "test", expression = "'hello' + ' characters'")
        String getReturnValueAnnotationForTagValueExpression();

        @Timed
        void getAnnotationForArgumentToString(@MeterTag("test") Long param);

        @Timed
        @MeterTag("test")
        Long getAnnotationForReturnValueToString();

        @Timed
        void getMultipleAnnotationsForTagValueExpression(
                @MeterTag(key = "value1", expression = "'value1: ' + value1") @MeterTag(key = "value2",
                        expression = "'value2: ' + value2") DataHolder param);

        @Timed
        @MeterTag(key = "value1", expression = "'value1: ' + value1")
        @MeterTag(key = "value2", expression = "'value2: ' + value2")
        DataHolder getMultipleAnnotationsOnReturnValueForTagValueExpression();

        @Timed
        void getMultipleAnnotationsWithContainerForTagValueExpression(@MeterTags({
                @MeterTag(key = "value1", expression = "'value1: ' + value1"),
                @MeterTag(key = "value2", expression = "'value2: ' + value2"), @MeterTag(key = "value3",
                        expression = "'value3: ' + value1.toUpperCase + value2.toUpperCase") }) DataHolder param);

        @Timed
        @MeterTags({ @MeterTag(key = "value1", expression = "'value1: ' + value1"),
                @MeterTag(key = "value2", expression = "'value2: ' + value2"),
                @MeterTag(key = "value3", expression = "'value3: ' + value1.toUpperCase + value2.toUpperCase") })
        DataHolder getMultipleAnnotationsOnReturnValueWithContainerForTagValueExpression();

    }

    static class MeterTagClass implements MeterTagClassInterface {

        @Timed
        @Override
        public void getAnnotationForTagValueResolver(
                @MeterTag(key = "test", resolver = ValueResolver.class) String test) {
        }

        @Timed
        @MeterTag(key = "test", resolver = ValueResolver.class)
        @Override
        public String getReturnValueAnnotationForTagValueResolver() {
            return "foo";
        }

        @Timed
        @Override
        public void getAnnotationForTagValueExpression(
                @MeterTag(key = "test", expression = "'hello' + ' characters.overridden'") String test) {
        }

        @Timed
        @MeterTag(key = "test", expression = "'hello' + ' characters. overridden'")
        @Override
        public String getReturnValueAnnotationForTagValueExpression() {
            return "foo";
        }

        @Timed
        @Override
        public void getAnnotationForArgumentToString(@MeterTag("test") Long param) {
        }

        @Timed
        @MeterTag("test")
        @Override
        public Long getAnnotationForReturnValueToString() {
            return 15L;
        }

        @Timed
        void getAnnotationForPackagePrivateMethod(@MeterTag("foo") String foo) {
        }

        @Timed
        @MeterTag("foo")
        String getReturnValueAnnotationForPackagePrivateMethod() {
            return "bar";
        }

        @Timed
        @Override
        public void getMultipleAnnotationsForTagValueExpression(
                @MeterTag(key = "value1", expression = "'value1: ' + value1") @MeterTag(key = "value2",
                        expression = "'value2.overridden: ' + value2") DataHolder param) {

        }

        @Timed
        @MeterTag(key = "value1", expression = "'value1: ' + value1")
        @MeterTag(key = "value2", expression = "'value2. overridden: ' + value2")
        @Override
        public DataHolder getMultipleAnnotationsOnReturnValueForTagValueExpression() {
            return new DataHolder("zxe", "qwe");
        }

        @Timed
        @Override
        public void getMultipleAnnotationsWithContainerForTagValueExpression(@MeterTags({
                @MeterTag(key = "value1", expression = "'value1: ' + value1"),
                @MeterTag(key = "value2", expression = "'value2: ' + value2"), @MeterTag(key = "value3",
                        expression = "'value3.overridden: ' + value1.toUpperCase + value2.toUpperCase") }) DataHolder param) {
        }

        @Timed
        @MeterTags({ @MeterTag(key = "value1", expression = "'value1: ' + value1"),
                @MeterTag(key = "value2", expression = "'value2: ' + value2"),
                @MeterTag(key = "value3",
                        expression = "'value3. overridden: ' + value1.toUpperCase + value2.toUpperCase") })
        @Override
        public DataHolder getMultipleAnnotationsOnReturnValueWithContainerForTagValueExpression() {
            return new DataHolder("zxe", "qwe");
        }

    }

    static class MeterTagClassChild implements MeterTagClassInterface {

        @Timed
        @Override
        public void getAnnotationForTagValueResolver(String test) {
        }

        @Timed
        @Override
        public String getReturnValueAnnotationForTagValueResolver() {
            return "foo";
        }

        @Timed
        @Override
        public void getAnnotationForTagValueExpression(
                @MeterTag(key = "test", expression = "'hello' + ' characters.overridden'") String test) {
        }

        @Timed
        @MeterTag(key = "test", expression = "'hello' + ' characters. overridden'")
        @Override
        public String getReturnValueAnnotationForTagValueExpression() {
            return "foo";
        }

        @Timed
        @Override
        public void getAnnotationForArgumentToString(Long param) {
        }

        @Timed
        @Override
        public Long getAnnotationForReturnValueToString() {
            return 15L;
        }

        @Timed
        @Override
        public void getMultipleAnnotationsForTagValueExpression(
                @MeterTag(key = "value2", expression = "'value2.overridden: ' + value2") DataHolder param) {
        }

        @Timed
        @Override
        @MeterTag(key = "value2", expression = "'value2. overridden: ' + value2")
        public DataHolder getMultipleAnnotationsOnReturnValueForTagValueExpression() {
            return new DataHolder("zxe", "qwe");
        }

        @Timed
        @Override
        public void getMultipleAnnotationsWithContainerForTagValueExpression(@MeterTag(key = "value3",
                expression = "'value3.overridden: ' + value1.toUpperCase + value2.toUpperCase") DataHolder param) {
        }

        @Timed
        @MeterTag(key = "value3", expression = "'value3. overridden: ' + value1.toUpperCase + value2.toUpperCase")
        @Override
        public DataHolder getMultipleAnnotationsOnReturnValueWithContainerForTagValueExpression() {
            return new DataHolder("zxe", "qwe");
        }

    }

    static class MeterTagSuper {

        @Timed
        public void superMethod(@MeterTag("superTag") String foo) {
        }

        @Timed
        @MeterTag("superTag")
        public String superMethod() {
            return "someValue";
        }

    }

    static class MeterTagSub extends MeterTagSuper {

        @Timed
        public void subMethod(@MeterTag("subTag") String foo) {
        }

        @Timed
        @MeterTag("subTag")
        public String subMethod() {
            return "someValue";
        }

    }

    private static final class FailingMeterRegistry extends SimpleMeterRegistry {

        private FailingMeterRegistry() {
            super();
        }

        @Override
        protected Timer newTimer(Meter.Id id, DistributionStatisticConfig distributionStatisticConfig,
                PauseDetector pauseDetector) {
            throw new RuntimeException("FailingMeterRegistry");
        }

        @Override
        protected LongTaskTimer newLongTaskTimer(Meter.Id id, DistributionStatisticConfig distributionStatisticConfig) {
            throw new RuntimeException("FailingMeterRegistry");
        }

    }

    static class TimedService {

        @Timed(value = "call", extraTags = { "extra", "tag" })
        void call() {
        }

        @Timed(value = "longCall", extraTags = { "extra", "tag" }, longTask = true)
        void longCall() {
        }

        @Timed(value = "sloCall", extraTags = { "extra", "tag" }, histogram = true,
                serviceLevelObjectives = { 0.1, 0.5 })
        void sloCall() {
        }

        @Timed(value = "percentilesCall", percentiles = { 0.1, 0.5 })
        void percentilesCall() {
        }

        @Timed(value = "callRaisingError", extraTags = { "extra", "tag" })
        void callRaisingError() {
            throw new TestError();
        }

        @Timed(value = "longCallRaisingError", extraTags = { "extra", "tag" }, longTask = true)
        void longCallRaisingError() {
            throw new TestError();
        }

        @Timed(value = "broken", extraTags = { "key1" })
        void brokenExtraTags() {
        }

    }

    static class AsyncTimedService {

        @Timed(value = "call", extraTags = { "extra", "tag" })
        CompletableFuture<?> call(GuardedResult guardedResult) {
            return supplyAsync(guardedResult::get);
        }

        @Timed(value = "callNull", extraTags = { "extra", "tag" })
        CompletableFuture<?> callNull() {
            return null;
        }

        @Timed(value = "longCall", extraTags = { "extra", "tag" }, longTask = true)
        CompletableFuture<?> longCall(GuardedResult guardedResult) {
            return supplyAsync(guardedResult::get);
        }

        @Timed(value = "longCallNull", extraTags = { "extra", "tag" }, longTask = true)
        CompletableFuture<?> longCallNull() {
            return null;
        }

        @Timed(value = "broken", extraTags = { "key1" })
        CompletableFuture<String> brokenExtraTags() {
            return CompletableFuture.completedFuture("test");
        }

    }

    static class GuardedResult {

        private boolean complete;

        private RuntimeException withException;

        synchronized Object get() {
            while (!complete) {
                try {
                    wait();
                }
                catch (InterruptedException e) {
                    // Intentionally empty
                }
            }

            if (withException == null) {
                return new Object();
            }

            throw withException;
        }

        synchronized void complete() {
            complete(null);
        }

        synchronized void complete(RuntimeException withException) {
            this.complete = true;
            this.withException = withException;
            notifyAll();
        }

    }

    @Timed(value = "call", extraTags = { "extra", "tag" })
    static class TimedClass {

        void call() {
        }

        @Timed(value = "annotatedOnMethod", extraTags = { "extra", "tag2" })
        void annotatedOnMethod() {
        }

    }

    interface TimedInterface {

        void call();

    }

    @Timed(value = "call", extraTags = { "extra", "tag" })
    static class TimedImpl implements TimedInterface {

        @Override
        public void call() {
        }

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

    static class TestError extends Error {

    }

}
