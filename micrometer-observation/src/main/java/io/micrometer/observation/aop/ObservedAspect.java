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
package io.micrometer.observation.aop;

import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.Observations;
import io.micrometer.observation.annotation.Observed;
import io.micrometer.observation.ObservationConvention;
import io.micrometer.observation.annotation.ObservationKeyValue;
import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.jspecify.annotations.NullUnmarked;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Method;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

/**
 * <p>
 * AspectJ aspect for intercepting types or methods annotated with
 * {@link Observed @Observed}.<br>
 * The aspect supports programmatic customizations through constructor-injectable custom
 * logic.
 * </p>
 * <p>
 * You might want to add {@link io.micrometer.common.KeyValue}s programmatically to the
 * {@link Observation}.<br>
 * In this case, the {@link ObservationConvention} can help. It receives an
 * {@link ObservedAspectContext} that also contains the {@link ProceedingJoinPoint} and
 * returns the {@link io.micrometer.common.KeyValue}s that will be attached to the
 * {@link Observation}.
 * </p>
 * <p>
 * You might also want to skip the {@link Observation} creation programmatically.<br>
 * One use-case can be having another component in your application that already processes
 * the {@link Observed @Observed} annotation in some cases so that {@code ObservedAspect}
 * should not intercept these methods. E.g.: Spring Boot does this for its controllers. By
 * using the skip predicate (<code>Predicate&lt;ProceedingJoinPoint&gt;</code>) you can
 * tell the {@code ObservedAspect} when not to create an {@link Observation}.
 *
 * Here's an example to disable {@link Observation} creation for Spring controllers:
 * </p>
 * <pre>
 * &#064;Bean
 * public ObservedAspect observedAspect(ObservationRegistry observationRegistry) {
 *     return new ObservedAspect(observationRegistry, this::skipControllers);
 * }
 *
 * private boolean skipControllers(ProceedingJoinPoint pjp) {
 *     Class&lt;?&gt; targetClass = pjp.getTarget().getClass();
 *     return targetClass.isAnnotationPresent(RestController.class) || targetClass.isAnnotationPresent(Controller.class);
 * }
 * </pre>
 *
 * To add support for {@link ObservationKeyValue} annotations, set the
 * {@link ObservationKeyValueAnnotationHandler} via
 * {@link ObservedAspect#setObservationKeyValueAnnotationHandler(ObservationKeyValueAnnotationHandler)}
 *
 * @author Jonatan Ivanov
 * @author Yanming Zhou
 * @author Jeonggi Kim
 * @author Maksim Petelin
 * @author Seungyong Hong
 * @since 1.10.0
 */
@Aspect
public class ObservedAspect {

    private final ObservationRegistry registry;

    private final @Nullable ObservationConvention<ObservedAspectContext> observationConvention;

    private final Predicate<ProceedingJoinPoint> shouldSkip;

    private @Nullable ObservationKeyValueAnnotationHandler observationKeyValueAnnotationHandler;

    private static boolean dontSkipAnything(ProceedingJoinPoint pjp) {
        return false;
    }

    /**
     * Create an {@code ObservedAspect} with {@link Observations#getGlobalRegistry()}.
     *
     * This is for compile-time weaving.
     *
     * @since 1.14.0
     */
    public ObservedAspect() {
        this(Observations.getGlobalRegistry(), null, ObservedAspect::dontSkipAnything);
    }

    public ObservedAspect(ObservationRegistry registry) {
        this(registry, null, ObservedAspect::dontSkipAnything);
    }

    public ObservedAspect(ObservationRegistry registry,
            ObservationConvention<ObservedAspectContext> observationConvention) {
        this(registry, observationConvention, ObservedAspect::dontSkipAnything);
    }

    public ObservedAspect(ObservationRegistry registry, Predicate<ProceedingJoinPoint> shouldSkip) {
        this(registry, null, shouldSkip);
    }

    public ObservedAspect(ObservationRegistry registry,
            @Nullable ObservationConvention<ObservedAspectContext> observationConvention,
            Predicate<ProceedingJoinPoint> shouldSkip) {
        this.registry = registry;
        this.observationConvention = observationConvention;
        this.shouldSkip = shouldSkip;
    }

    @Around("@within(io.micrometer.observation.annotation.Observed) && !@annotation(io.micrometer.observation.annotation.Observed) && execution(* *.*(..))")
    public @NullUnmarked Object observeClass(ProceedingJoinPoint pjp) throws Throwable {
        if (shouldSkip.test(pjp)) {
            return pjp.proceed();
        }

        Method method = ((MethodSignature) pjp.getSignature()).getMethod();
        Observed observed = getDeclaringClass(pjp).getAnnotation(Observed.class);
        return observe(pjp, method, observed);
    }

    @Around("execution (@io.micrometer.observation.annotation.Observed * *.*(..))")
    public @NullUnmarked Object observeMethod(ProceedingJoinPoint pjp) throws Throwable {
        if (shouldSkip.test(pjp)) {
            return pjp.proceed();
        }

        Method method = getMethod(pjp);
        Observed observed = method.getAnnotation(Observed.class);
        return observe(pjp, method, observed);
    }

    private @NullUnmarked Object observe(ProceedingJoinPoint pjp, Method method, Observed observed) throws Throwable {
        Observation observation = ObservedAspectObservationDocumentation.of(pjp, observed, this.registry,
                this.observationConvention);
        if (observationKeyValueAnnotationHandler != null) {
            observationKeyValueAnnotationHandler.addAnnotatedParameters(observation.getContext(), pjp);
        }

        observation.start();
        try (Observation.Scope scope = observation.openScope()) {
            Object result = pjp.proceed();
            if (result != null && CompletionStage.class.isAssignableFrom(method.getReturnType())) {
                CompletionStage<?> stage = (CompletionStage<?>) result;
                // Stopped by whichever happens first: the stage completing, or the stage
                // returned to the caller being completed or cancelled from the outside.
                AtomicBoolean stopped = new AtomicBoolean();
                CompletionStage<?> observedStage = stage.whenComplete((res, error) -> {
                    if (stopped.compareAndSet(false, true)) {
                        stopObservation(observation, pjp, res, error);
                    }
                });
                // The action above is skipped if the returned stage is already done, so
                // handle it being completed or cancelled by the caller. Claiming the
                // stop first makes sure the observation is stopped before callbacks of
                // the original stage run and even if passing the completion on fails.
                observedStage.whenComplete((res, error) -> {
                    if (stopped.compareAndSet(false, true)) {
                        try {
                            stopObservation(observation, pjp, res, error);
                        }
                        finally {
                            propagateCompletion(stage, res, error);
                        }
                    }
                });
                return observedStage;
            }
            stopObservation(observation, pjp, result, null);
            return result;
        }
        catch (Throwable error) {
            stopObservation(observation, pjp, null, error);
            throw error;
        }
    }

    @SuppressWarnings("unchecked")
    private void propagateCompletion(CompletionStage<?> stage, @Nullable Object result, @Nullable Throwable error) {
        try {
            CompletableFuture<Object> future = (CompletableFuture<Object>) stage.toCompletableFuture();
            if (error instanceof CancellationException) {
                // the caller's mayInterruptIfRunning cannot be recovered from the
                // CancellationException, so never request an interrupt
                future.cancel(false);
            }
            else if (error != null) {
                future.completeExceptionally(error);
            }
            else {
                future.complete(result);
            }
        }
        catch (UnsupportedOperationException ex) {
            // the original stage cannot be completed through this API; nothing to pass on
        }
    }

    private Class<?> getDeclaringClass(ProceedingJoinPoint pjp) {
        Method method = ((MethodSignature) pjp.getSignature()).getMethod();
        Class<?> declaringClass = method.getDeclaringClass();
        if (!declaringClass.isAnnotationPresent(Observed.class)) {
            return pjp.getTarget().getClass();
        }

        return declaringClass;
    }

    private Method getMethod(ProceedingJoinPoint pjp) throws NoSuchMethodException {
        Method method = ((MethodSignature) pjp.getSignature()).getMethod();
        if (method.getAnnotation(Observed.class) == null) {
            return pjp.getTarget().getClass().getMethod(method.getName(), method.getParameterTypes());
        }

        return method;
    }

    private void stopObservation(Observation observation, ProceedingJoinPoint pjp, @Nullable Object result,
            @Nullable Throwable error) {
        if (observationKeyValueAnnotationHandler != null) {
            observationKeyValueAnnotationHandler.addAnnotatedMethodResult(observation.getContext(), pjp, result);
        }
        if (error != null) {
            observation.error(error);
        }
        observation.stop();
    }

    public static class ObservedAspectContext extends Observation.Context {

        private final ProceedingJoinPoint proceedingJoinPoint;

        public ObservedAspectContext(ProceedingJoinPoint proceedingJoinPoint) {
            this.proceedingJoinPoint = proceedingJoinPoint;
        }

        public ProceedingJoinPoint getProceedingJoinPoint() {
            return this.proceedingJoinPoint;
        }

    }

    /**
     * Setting this enables support for {@link ObservationKeyValue}.
     * @param observationKeyValueAnnotationHandler annotation handler
     * @since 1.16.0
     */
    public void setObservationKeyValueAnnotationHandler(
            ObservationKeyValueAnnotationHandler observationKeyValueAnnotationHandler) {
        this.observationKeyValueAnnotationHandler = observationKeyValueAnnotationHandler;
    }

}
