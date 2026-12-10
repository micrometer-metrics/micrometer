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
import io.micrometer.core.annotation.Counted;
import io.micrometer.core.aop.*;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tag;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.search.MeterNotFoundException;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.aspectj.lang.ProceedingJoinPoint;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.aop.aspectj.annotation.AspectJProxyFactory;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.function.Predicate;

import static java.util.concurrent.CompletableFuture.supplyAsync;
import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/**
 * Unit tests for the {@link CountedAspect} aspect.
 *
 * @author Ali Dehghani
 * @author Tommy Ludwig
 * @author Johnny Lim
 * @author Yanming Zhou
 */
@SuppressWarnings("TypeParameterUnusedInFormals")
class CountedAspectTest {

    private final MeterRegistry meterRegistry = new SimpleMeterRegistry();

    private final CountedService countedService = getAdvisedService(new CountedService());

    private final AsyncCountedService asyncCountedService = getAdvisedService(new AsyncCountedService());

    @Test
    void countedWithoutSuccessfulMetrics() {
        countedService.succeedWithoutMetrics();

        assertThatThrownBy(() -> meterRegistry.get("metric.none").counter()).isInstanceOf(MeterNotFoundException.class);
    }

    @Test
    void countedWithSuccessfulMetrics() {
        countedService.succeedWithMetrics();

        Counter counter = meterRegistry.get("metric.success")
            .tag("method", "succeedWithMetrics")
            .tag("class", getClass().getName() + "$CountedService")
            .tag("extra", "tag")
            .tag("result", "success")
            .counter();

        assertThat(counter.count()).isOne();
        assertThat(counter.getId().getDescription()).isNull();
    }

    @Test
    void countedWithSkipPredicate() {
        CountedService countedService = getAdvisedService(new CountedService(),
                new CountedAspect(meterRegistry, (Predicate<ProceedingJoinPoint>) proceedingJoinPoint -> true));

        countedService.succeedWithMetrics();

        assertThat(meterRegistry.find("metric.success").counter()).isNull();
    }

    @Test
    void countedWithFailure() {
        try {
            countedService.fail();
        }
        catch (Exception ignored) {
            // expected
        }

        Counter counter = meterRegistry.get("metric.failing")
            .tag("method", "fail")
            .tag("class", getClass().getName() + "$CountedService")
            .tag("exception", "RuntimeException")
            .tag("result", "failure")
            .counter();

        assertThat(counter.count()).isOne();
        assertThat(counter.getId().getDescription()).isEqualTo("To record something");
    }

    @Test
    void countedWithEmptyMetricNames() {
        countedService.emptyMetricName();
        try {
            countedService.emptyMetricNameWithException();
        }
        catch (Exception ignored) {
            // expected
        }

        assertThat(meterRegistry.get("method.counted").counters()).hasSize(2);
        assertThat(meterRegistry.get("method.counted").tag("result", "success").counter().count()).isOne();
        assertThat(meterRegistry.get("method.counted").tag("result", "failure").counter().count()).isOne();
    }

    @Test
    void countedWithoutSuccessfulMetricsWhenCompleted() {
        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = asyncCountedService.succeedWithoutMetrics(guardedResult);
        guardedResult.complete();
        completableFuture.join();

        assertThatThrownBy(() -> meterRegistry.get("metric.none").counter()).isInstanceOf(MeterNotFoundException.class);
    }

    @Test
    void countedWithSuccessfulMetricsWhenCompleted() {
        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = asyncCountedService.succeedWithMetrics(guardedResult);

        assertThat(meterRegistry.find("metric.success")
            .tag("method", "succeedWithMetrics")
            .tag("class", getClass().getName() + "$AsyncCountedService")
            .tag("extra", "tag")
            .tag("exception", "none")
            .tag("result", "success")
            .counter()).isNull();

        guardedResult.complete();
        completableFuture.join();

        Counter counterAfterCompletion = meterRegistry.get("metric.success")
            .tag("method", "succeedWithMetrics")
            .tag("class", getClass().getName() + "$AsyncCountedService")
            .tag("extra", "tag")
            .tag("exception", "none")
            .tag("result", "success")
            .counter();

        assertThat(counterAfterCompletion.count()).isOne();
        assertThat(counterAfterCompletion.getId().getDescription()).isNull();
    }

    @Test
    void countedWithFailureWhenCompleted() {
        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = asyncCountedService.fail(guardedResult);

        assertThat(meterRegistry.find("metric.failing")
            .tag("method", "fail")
            .tag("class", getClass().getName() + "$AsyncCountedService")
            .tag("exception", "RuntimeException")
            .tag("result", "failure")
            .counter()).isNull();

        guardedResult.complete(new RuntimeException());
        assertThatThrownBy(completableFuture::join).isInstanceOf(RuntimeException.class);

        Counter counter = meterRegistry.get("metric.failing")
            .tag("method", "fail")
            .tag("class", getClass().getName() + "$AsyncCountedService")
            .tag("exception", "RuntimeException")
            .tag("result", "failure")
            .counter();

        assertThat(counter.count()).isOne();
        assertThat(counter.getId().getDescription()).isEqualTo("To record something");
    }

    @Test
    void countedWithEmptyMetricNamesWhenCompleted() {
        GuardedResult emptyMetricNameResult = new GuardedResult();
        GuardedResult emptyMetricNameWithExceptionResult = new GuardedResult();
        CompletableFuture<?> emptyMetricNameFuture = asyncCountedService.emptyMetricName(emptyMetricNameResult);
        CompletableFuture<?> emptyMetricNameWithExceptionFuture = asyncCountedService
            .emptyMetricName(emptyMetricNameWithExceptionResult);

        assertThat(meterRegistry.find("method.counted").counters()).hasSize(0);

        emptyMetricNameResult.complete();
        emptyMetricNameWithExceptionResult.complete(new RuntimeException());
        emptyMetricNameFuture.join();
        assertThatThrownBy(emptyMetricNameWithExceptionFuture::join).isInstanceOf(RuntimeException.class);

        assertThat(meterRegistry.get("method.counted").counters()).hasSize(2);
        assertThat(meterRegistry.get("method.counted").tag("result", "success").counter().count()).isOne();
        assertThat(meterRegistry.get("method.counted").tag("result", "failure").counter().count()).isOne();
    }

    @Test
    @Issue("#2461")
    void countedWithJoinPoint() {
        CountedService countedService = getAdvisedService(new CountedService(), jp -> Tags.of("extra", "override"));
        countedService.succeedWithMetrics();

        Counter counter = meterRegistry.get("metric.success")
            .tag("extra", "override")
            .tag("result", "success")
            .counter();

        assertThat(counter.count()).isOne();
        assertThat(counter.getId().getDescription()).isNull();
    }

    @Test
    @Issue("#2461")
    void countedWithJoinPointWhenCompleted() {
        AsyncCountedService asyncCountedService = getAdvisedService(new AsyncCountedService(),
                jp -> Tags.of("extra", "override"));
        GuardedResult guardedResult = new GuardedResult();
        CompletableFuture<?> completableFuture = asyncCountedService.succeedWithMetrics(guardedResult);

        assertThat(meterRegistry.find("metric.success").counters()).isEmpty();

        guardedResult.complete();
        completableFuture.join();

        Counter counter = meterRegistry.get("metric.success")
            .tag("extra", "override")
            .tag("exception", "none")
            .tag("result", "success")
            .counter();

        assertThat(counter.count()).isOne();
        assertThat(counter.getId().getDescription()).isNull();
    }

    @Test
    @Issue("#5584")
    void pjpFunctionThrows() {
        CountedService countedService = getAdvisedService(new CountedService(),
                new CountedAspect(meterRegistry, (Function<ProceedingJoinPoint, Iterable<Tag>>) jp -> {
                    throw new RuntimeException("test");
                }));
        countedService.succeedWithMetrics();

        Counter counter = meterRegistry.get("metric.success").tag("extra", "tag").tag("result", "success").counter();

        assertThat(counter.count()).isOne();
        assertThat(counter.getId().getDescription()).isNull();
    }

    @Test
    void countedWithSuccessfulMetricsWhenReturnsCompletionStageNull() {
        CompletableFuture<?> completableFuture = asyncCountedService.successButNull();
        assertThat(completableFuture).isNull();
        assertThat(meterRegistry.get("metric.success")
            .tag("method", "successButNull")
            .tag("class", getClass().getName() + "$AsyncCountedService")
            .tag("extra", "tag")
            .tag("exception", "none")
            .tag("result", "success")
            .counter()
            .count()).isOne();
    }

    @Test
    void countedWithoutSuccessfulMetricsWhenReturnsCompletionStageNull() {
        CompletableFuture<?> completableFuture = asyncCountedService.successButNullWithoutMetrics();
        assertThat(completableFuture).isNull();
        assertThatThrownBy(() -> meterRegistry.get("metric.none").counter()).isInstanceOf(MeterNotFoundException.class);
    }

    @Test
    void brokenExtraTags() {
        assertThatNoException().isThrownBy(() -> countedService.brokenExtraTags());
        assertThat(meterRegistry.getMeters()).isEmpty();
    }

    @Test
    void brokenExtraTagsWithCompletionStage() {
        assertThatNoException().isThrownBy(() -> asyncCountedService.brokenExtraTags().get());
        assertThat(meterRegistry.getMeters()).isEmpty();
    }

    static class CountedService {

        @Counted(value = "metric.none", recordFailuresOnly = true)
        void succeedWithoutMetrics() {

        }

        @Counted(value = "metric.success", extraTags = { "extra", "tag" })
        void succeedWithMetrics() {

        }

        @Counted(value = "metric.failing", description = "To record something")
        void fail() {
            throw new RuntimeException("Failing always");
        }

        @Counted
        void emptyMetricName() {

        }

        @Counted
        void emptyMetricNameWithException() {
            throw new RuntimeException("This is it");
        }

        @Counted(value = "metric.broken", extraTags = { "key1" })
        void brokenExtraTags() {
        }

    }

    private <T> T getAdvisedService(T countedService) {
        return getAdvisedService(countedService, new CountedAspect(meterRegistry));
    }

    private <T> T getAdvisedService(T countedService, CountedAspect countedAspect) {
        AspectJProxyFactory proxyFactory = new AspectJProxyFactory(countedService);
        proxyFactory.addAspect(countedAspect);
        return proxyFactory.getProxy();
    }

    private <T> T getAdvisedService(T countedService, Function<ProceedingJoinPoint, Iterable<Tag>> joinPoint) {
        return getAdvisedService(countedService, new CountedAspect(meterRegistry, joinPoint));
    }

    static class AsyncCountedService {

        @Counted(value = "metric.none", recordFailuresOnly = true)
        CompletableFuture<?> succeedWithoutMetrics(GuardedResult guardedResult) {
            return supplyAsync(guardedResult::get);
        }

        @Counted(value = "metric.success", extraTags = { "extra", "tag" })
        CompletableFuture<?> succeedWithMetrics(GuardedResult guardedResult) {
            return supplyAsync(guardedResult::get);
        }

        @Counted(value = "metric.failing", description = "To record something")
        CompletableFuture<?> fail(GuardedResult guardedResult) {
            return supplyAsync(guardedResult::get);
        }

        @Counted
        CompletableFuture<?> emptyMetricName(GuardedResult guardedResult) {
            return supplyAsync(guardedResult::get);
        }

        @Counted(value = "metric.success", extraTags = { "extra", "tag" })
        CompletableFuture<?> successButNull() {
            return null;
        }

        @Counted(value = "metric.none", recordFailuresOnly = true)
        CompletableFuture<?> successButNullWithoutMetrics() {
            return null;
        }

        @Counted(value = "metric.broken", extraTags = { "key1" })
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

    @Test
    void countClassWithSuccess() {
        CountedClassService service = getAdvisedService(new CountedClassService());

        service.hello();

        assertThat(meterRegistry.get("class.counted")
            .tag("class", this.getClass().getName() + "$CountedClassService")
            .tag("method", "hello")
            .tag("result", "success")
            .tag("exception", "none")
            .counter()
            .count()).isEqualTo(1);
    }

    @Test
    void countClassWithFailure() {
        CountedClassService service = getAdvisedService(new CountedClassService());

        assertThatThrownBy(() -> service.fail()).isInstanceOf(RuntimeException.class);

        meterRegistry.forEachMeter((m) -> {
            System.out.println(m.getId().getTags());
        });

        assertThat(meterRegistry.get("class.counted")
            .tag("class", this.getClass().getName() + "$CountedClassService")
            .tag("method", "fail")
            .tag("result", "failure")
            .tag("exception", "RuntimeException")
            .counter()
            .count()).isEqualTo(1);
    }

    @Test
    void ignoreClassLevelAnnotationIfMethodLevelPresent() {
        CountedClassService service = getAdvisedService(new CountedClassService());

        service.greet();

        assertThatExceptionOfType(MeterNotFoundException.class)
            .isThrownBy(() -> meterRegistry.get("class.counted").counter());

        assertThat(meterRegistry.get("method.counted")
            .tag("class", this.getClass().getName() + "$CountedClassService")
            .tag("method", "greet")
            .tag("result", "success")
            .tag("exception", "none")
            .counter()
            .count()).isEqualTo(1);
    }

    @Counted("class.counted")
    static class CountedClassService {

        String hello() {
            return "hello";
        }

        void fail() {
            throw new RuntimeException("Oops");
        }

        @Counted("method.counted")
        String greet() {
            return "hello";
        }

    }

    /**
     * The caller completing or cancelling the returned {@link CompletableFuture} (for
     * example with {@code cancel} or {@code orTimeout}) before the method's own stage
     * completes must still count, exactly once, and must not complete or cancel the
     * method's own stage.
     */
    @Nested
    @SuppressWarnings("FutureReturnValueIgnored")
    class CallerCompletesReturnedFutureTests {

        private final MeterRegistry registry = new SimpleMeterRegistry();

        private final PassThroughCountedService service = proxy(new CountedAspect(registry));

        private PassThroughCountedService proxy(CountedAspect aspect) {
            AspectJProxyFactory pf = new AspectJProxyFactory(new PassThroughCountedService());
            pf.addAspect(aspect);
            return pf.getProxy();
        }

        private double count(String name) {
            return registry.find(name).counters().stream().mapToDouble(Counter::count).sum();
        }

        private double count(String name, String result, String exception) {
            return registry.get(name).tag("result", result).tag("exception", exception).counter().count();
        }

        @Test
        void cancellingReturnedFutureCountsFailureAndLeavesSourceAlone() {
            CompletableFuture<String> source = new CompletableFuture<>();
            AtomicInteger sourceCallbacks = new AtomicInteger();
            source.whenComplete((result, error) -> sourceCallbacks.incrementAndGet());
            CompletableFuture<String> returned = service.passThrough(source);

            assertThat(returned.cancel(true)).isTrue();

            assertThat(count("passThrough", "failure", "CancellationException")).isEqualTo(1);
            assertThat(count("passThrough")).isEqualTo(1);
            assertThat(source).isNotDone();
            assertThat(sourceCallbacks).hasValue(0);
        }

        @Test
        void completingReturnedFutureCountsSuccessAndLeavesSourceAlone() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);

            assertThat(returned.complete("from caller")).isTrue();

            assertThat(count("passThrough", "success", "none")).isEqualTo(1);
            assertThat(count("passThrough")).isEqualTo(1);
            assertThat(source).isNotDone();
        }

        @Test
        void completingReturnedFutureExceptionallyCountsFailure() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);

            assertThat(returned.completeExceptionally(new IllegalStateException("simulated"))).isTrue();

            assertThat(count("passThrough", "failure", "IllegalStateException")).isEqualTo(1);
            assertThat(count("passThrough")).isEqualTo(1);
            assertThat(source).isNotDone();
        }

        @Test
        void timingOutReturnedFutureCountsFailureWithTimeoutException() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);

            returned.orTimeout(10, TimeUnit.MILLISECONDS);

            // counted on the timeout scheduler thread
            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(count("passThrough", "failure", "TimeoutException")).isEqualTo(1);
                assertThat(count("passThrough")).isEqualTo(1);
            });
            assertThat(source).isNotDone();
        }

        @Test
        void completingReturnedFutureOnTimeoutCountsSuccess() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);

            returned.completeOnTimeout("fallback", 10, TimeUnit.MILLISECONDS);

            await().atMost(Duration.ofSeconds(5)).untilAsserted(() -> {
                assertThat(count("passThrough", "success", "none")).isEqualTo(1);
                assertThat(count("passThrough")).isEqualTo(1);
            });
            assertThat(source).isNotDone();
        }

        @Test
        void cancellingReturnedFutureCountsFailureWhenRecordingFailuresOnly() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.failuresOnly(source);

            returned.cancel(true);

            assertThat(count("failuresOnly", "failure", "CancellationException")).isEqualTo(1);
            assertThat(count("failuresOnly")).isEqualTo(1);
        }

        @Test
        void completingReturnedFutureCountsNothingWhenRecordingFailuresOnly() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.failuresOnly(source);

            returned.complete("from caller");
            source.completeExceptionally(new IllegalStateException("later"));

            assertThat(registry.find("failuresOnly").counters()).isEmpty();
        }

        @Test
        void completingSourceAfterReturnedFutureWasCancelledDoesNotCountAgain() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);
            returned.cancel(true);

            assertThat(source.complete("later")).isTrue();

            assertThat(count("passThrough", "failure", "CancellationException")).isEqualTo(1);
            assertThat(count("passThrough")).isEqualTo(1);
        }

        @Test
        void cancellingReturnedFutureAfterSourceCompletedDoesNotCountAgain() {
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = service.passThrough(source);
            source.complete("result");

            assertThat(returned.cancel(true)).isFalse();

            assertThat(count("passThrough", "success", "none")).isEqualTo(1);
            assertThat(count("passThrough")).isEqualTo(1);
        }

        @Test
        void cancellingReturnedFutureWhileCountingCountsOnlyOnce() throws Exception {
            CountDownLatch countingEntered = new CountDownLatch(1);
            CountDownLatch releaseCounting = new CountDownLatch(1);
            AtomicBoolean blockNextCounting = new AtomicBoolean();
            // the tags are resolved while counting, so this blocks the first count
            Function<ProceedingJoinPoint, Iterable<Tag>> blockingTags = pjp -> {
                if (blockNextCounting.compareAndSet(true, false)) {
                    countingEntered.countDown();
                    try {
                        releaseCounting.await(5, TimeUnit.SECONDS);
                    }
                    catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                    }
                }
                return Tags.empty();
            };
            PassThroughCountedService blockingService = proxy(new CountedAspect(registry, blockingTags));
            CompletableFuture<String> source = new CompletableFuture<>();
            CompletableFuture<String> returned = blockingService.passThrough(source);
            blockNextCounting.set(true);
            ExecutorService executor = Executors.newSingleThreadExecutor();
            try {
                Future<Boolean> completer = executor.submit(() -> source.complete("result"));
                assertThat(countingEntered.await(5, TimeUnit.SECONDS)).isTrue();

                // the returned future is not done yet: the source completion is counting
                returned.cancel(true);

                releaseCounting.countDown();
                assertThat(completer.get(5, TimeUnit.SECONDS)).isTrue();
            }
            finally {
                releaseCounting.countDown();
                executor.shutdownNow();
            }

            assertThat(count("passThrough", "success", "none")).isEqualTo(1);
            assertThat(count("passThrough")).isEqualTo(1);
        }

        @Test
        void cancelRacingWithCompletionCountsEachCallExactlyOnce() throws Exception {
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

            assertThat(count("passThrough")).isEqualTo(iterations);
        }

        @Test
        void returnedStageThatIsNotACompletableFutureGetsNoExtraDependent() {
            CompletableFuture<String> delegate = new CompletableFuture<>();
            AtomicInteger whenCompleteCalls = new AtomicInteger();

            service.passThroughStage(new WhenCompleteCountingStage<>(delegate, whenCompleteCalls));

            // only the action that counts when the method's stage completes
            assertThat(whenCompleteCalls).hasValue(1);

            delegate.complete("result");

            assertThat(count("passThroughStage", "success", "none")).isEqualTo(1);
        }

    }

    static class PassThroughCountedService {

        @Counted("passThrough")
        CompletableFuture<String> passThrough(CompletableFuture<String> future) {
            return future;
        }

        @Counted(value = "failuresOnly", recordFailuresOnly = true)
        CompletableFuture<String> failuresOnly(CompletableFuture<String> future) {
            return future;
        }

        @Counted("passThroughStage")
        CompletionStage<String> passThroughStage(CompletionStage<String> stage) {
            return stage;
        }

    }

    @Nested
    class MeterTagsTests {

        ValueResolver valueResolver = parameter -> "Value from myCustomTagValueResolver [" + parameter + "]";

        ValueExpressionResolver valueExpressionResolver = new SpelValueExpressionResolver();

        CountedMeterTagAnnotationHandler meterTagAnnotationHandler = new CountedMeterTagAnnotationHandler(
                aClass -> valueResolver, aClass -> valueExpressionResolver);

        MeterRegistry registry;

        CountedAspect countedAspect;

        @BeforeEach
        void setup() {
            registry = new SimpleMeterRegistry();
            countedAspect = new CountedAspect(registry);
            countedAspect.setMeterTagAnnotationHandler(meterTagAnnotationHandler);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsWithText(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithCountedAspect(annotatedClass.newInstance());

            service.getAnnotationForArgumentToString(15L);

            assertThat(registry.get("method.counted").tag("test", "15").counter().count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsWithResolver(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithCountedAspect(annotatedClass.newInstance());

            service.getAnnotationForTagValueResolver("foo");

            assertThat(registry.get("method.counted")
                .tag("test", "Value from myCustomTagValueResolver [foo]")
                .counter()
                .count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsWithExpression(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithCountedAspect(annotatedClass.newInstance());

            service.getAnnotationForTagValueExpression("15L");

            assertThat(registry.get("method.counted").tag("test", "hello characters").counter().count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void multipleMeterTagsWithExpression(AnnotatedTestClass annotatedClass) {
            MeterRegistry registry = new SimpleMeterRegistry();
            CountedAspect countedAspect = new CountedAspect(registry);
            countedAspect.setMeterTagAnnotationHandler(meterTagAnnotationHandler);

            AspectJProxyFactory pf = new AspectJProxyFactory(annotatedClass.newInstance());
            pf.addAspect(countedAspect);

            MeterTagClassInterface service = pf.getProxy();

            service.getMultipleAnnotationsForTagValueExpression(new DataHolder("zxe", "qwe"));

            assertThat(registry.get("method.counted")
                .tag("value1", "value1: zxe")
                .tag("value2", "value2.overridden: qwe")
                .counter()
                .count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void multipleMeterTagsWithinContainerWithExpression(AnnotatedTestClass annotatedClass) {
            MeterRegistry registry = new SimpleMeterRegistry();
            CountedAspect countedAspect = new CountedAspect(registry);
            countedAspect.setMeterTagAnnotationHandler(meterTagAnnotationHandler);

            AspectJProxyFactory pf = new AspectJProxyFactory(annotatedClass.newInstance());
            pf.addAspect(countedAspect);

            MeterTagClassInterface service = pf.getProxy();

            service.getMultipleAnnotationsWithContainerForTagValueExpression(new DataHolder("zxe", "qwe"));

            assertThat(registry.get("method.counted")
                .tag("value1", "value1: zxe")
                .tag("value2", "value2: qwe")
                .tag("value3", "value3.overridden: ZXEQWE")
                .counter()
                .count()).isEqualTo(1);
        }

        @Test
        void meterTagOnPackagePrivateMethod() {
            AspectJProxyFactory pf = new AspectJProxyFactory(new MeterTagClass());
            pf.setProxyTargetClass(true);
            pf.addAspect(countedAspect);

            MeterTagClass service = pf.getProxy();

            service.getAnnotationForPackagePrivateMethod("bar");

            assertThat(registry.get("method.counted").tag("foo", "bar").counter().count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsOnReturnValueWithText(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithCountedAspect(annotatedClass.newInstance());

            Long value = service.getAnnotationForReturnValueToString();

            assertThat(registry.get("method.counted").tag("test", value.toString()).counter().count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsOnReturnValueWithResolver(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithCountedAspect(annotatedClass.newInstance());

            String value = service.getReturnValueAnnotationForTagValueResolver();

            assertThat(registry.get("method.counted")
                .tag("test", String.format("Value from myCustomTagValueResolver [%s]", value))
                .counter()
                .count()).isEqualTo(1);
        }

        @ParameterizedTest
        @EnumSource
        void meterTagsOnReturnValueWithExpression(AnnotatedTestClass annotatedClass) {
            MeterTagClassInterface service = getProxyWithCountedAspect(annotatedClass.newInstance());

            service.getReturnValueAnnotationForTagValueExpression();

            assertThat(registry.get("method.counted").tag("test", "hello characters").counter().count()).isEqualTo(1);
        }

        @Test
        void meterTagOnReturnValueOnPackagePrivateMethod() {
            AspectJProxyFactory pf = new AspectJProxyFactory(new MeterTagClass());
            pf.setProxyTargetClass(true);
            pf.addAspect(countedAspect);

            MeterTagClass service = pf.getProxy();

            String value = service.getReturnValueAnnotationForPackagePrivateMethod();

            assertThat(registry.get("method.counted").tag("foo", value).counter().count()).isEqualTo(1);
        }

        private <T> T getProxyWithCountedAspect(T object) {
            AspectJProxyFactory pf = new AspectJProxyFactory(object);
            pf.addAspect(countedAspect);
            return pf.getProxy();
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

            @Counted
            void getAnnotationForTagValueResolver(@MeterTag(key = "test", resolver = ValueResolver.class) String test);

            @Counted
            @MeterTag(key = "test", resolver = ValueResolver.class)
            String getReturnValueAnnotationForTagValueResolver();

            @Counted
            void getAnnotationForTagValueExpression(
                    @MeterTag(key = "test", expression = "'hello' + ' characters'") String test);

            @Counted
            @MeterTag(key = "test", expression = "'hello' + ' characters'")
            String getReturnValueAnnotationForTagValueExpression();

            @Counted
            void getAnnotationForArgumentToString(@MeterTag("test") Long param);

            @Counted
            @MeterTag("test")
            Long getAnnotationForReturnValueToString();

            @Counted
            void getMultipleAnnotationsForTagValueExpression(
                    @MeterTag(key = "value1", expression = "'value1: ' + value1") @MeterTag(key = "value2",
                            expression = "'value2: ' + value2") DataHolder param);

            @Counted
            void getMultipleAnnotationsWithContainerForTagValueExpression(@MeterTags({
                    @MeterTag(key = "value1", expression = "'value1: ' + value1"),
                    @MeterTag(key = "value2", expression = "'value2: ' + value2"), @MeterTag(key = "value3",
                            expression = "'value3: ' + value1.toUpperCase + value2.toUpperCase") }) DataHolder param);

        }

        static class MeterTagClass implements MeterTagClassInterface {

            @Counted
            @Override
            public void getAnnotationForTagValueResolver(
                    @MeterTag(key = "test", resolver = ValueResolver.class) String test) {
            }

            @Counted
            @MeterTag(key = "test", resolver = ValueResolver.class)
            @Override
            public String getReturnValueAnnotationForTagValueResolver() {
                return "foo";
            }

            @Counted
            @Override
            public void getAnnotationForTagValueExpression(
                    @MeterTag(key = "test", expression = "'hello' + ' characters'") String test) {
            }

            @Counted
            @MeterTag(key = "test", expression = "'hello' + ' characters'")
            @Override
            public String getReturnValueAnnotationForTagValueExpression() {
                return "15L";
            }

            @Counted
            @Override
            public void getAnnotationForArgumentToString(@MeterTag("test") Long param) {
            }

            @Counted
            @MeterTag("test")
            @Override
            public Long getAnnotationForReturnValueToString() {
                return 15L;
            }

            @Counted
            void getAnnotationForPackagePrivateMethod(@MeterTag("foo") String foo) {
            }

            @MeterTag("foo")
            @Counted
            String getReturnValueAnnotationForPackagePrivateMethod() {
                return "bar";
            }

            @Counted
            @Override
            public void getMultipleAnnotationsForTagValueExpression(
                    @MeterTag(key = "value1", expression = "'value1: ' + value1") @MeterTag(key = "value2",
                            expression = "'value2.overridden: ' + value2") DataHolder param) {
            }

            @Counted
            @Override
            public void getMultipleAnnotationsWithContainerForTagValueExpression(@MeterTags({
                    @MeterTag(key = "value1", expression = "'value1: ' + value1"),
                    @MeterTag(key = "value2", expression = "'value2: ' + value2"), @MeterTag(key = "value3",
                            expression = "'value3.overridden: ' + value1.toUpperCase + value2.toUpperCase") }) DataHolder param) {
            }

        }

        static class MeterTagClassChild implements MeterTagClassInterface {

            @Counted
            @Override
            public void getAnnotationForTagValueResolver(String test) {
            }

            @Counted
            @Override
            public String getReturnValueAnnotationForTagValueResolver() {
                return "foo";
            }

            @Counted
            @Override
            public void getAnnotationForTagValueExpression(String test) {
            }

            @Counted
            @Override
            public String getReturnValueAnnotationForTagValueExpression() {
                return "15L";
            }

            @Counted
            @Override
            public void getAnnotationForArgumentToString(Long param) {
            }

            @Counted
            @Override
            public Long getAnnotationForReturnValueToString() {
                return 15L;
            }

            @Counted
            @Override
            public void getMultipleAnnotationsForTagValueExpression(
                    @MeterTag(key = "value2", expression = "'value2.overridden: ' + value2") DataHolder param) {
            }

            @Counted
            @Override
            public void getMultipleAnnotationsWithContainerForTagValueExpression(@MeterTag(key = "value3",
                    expression = "'value3.overridden: ' + value1.toUpperCase + value2.toUpperCase") DataHolder param) {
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

    }

}
