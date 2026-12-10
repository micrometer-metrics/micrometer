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
package io.micrometer.core.aop;

import org.jspecify.annotations.Nullable;

import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BiConsumer;

/**
 * Support for aspects that record when a {@link CompletionStage} returned by an
 * intercepted method completes.
 */
final class CompletionStageSupport {

    private CompletionStageSupport() {
    }

    /**
     * Runs the action exactly once: when the given stage completes or, if the stage
     * returned to the caller is a {@link CompletableFuture}, when the caller completes or
     * cancels it first (for example with {@code cancel} or {@code orTimeout}). An action
     * registered only on the given stage would be skipped in that case. The given stage
     * is not completed or cancelled.
     * @param stage the stage returned by the intercepted method
     * @param action the action, receiving the result and the error, if any
     * @return the stage to return to the caller
     */
    static CompletionStage<?> whenCompleteOnce(CompletionStage<?> stage,
            BiConsumer<@Nullable Object, @Nullable Throwable> action) {
        AtomicBoolean done = new AtomicBoolean();
        BiConsumer<@Nullable Object, @Nullable Throwable> once = (result, error) -> {
            if (done.compareAndSet(false, true)) {
                action.accept(result, error);
            }
        };
        CompletionStage<?> returnedStage = stage.whenComplete(once);
        if (returnedStage instanceof CompletableFuture) {
            alsoWhenComplete((CompletableFuture<?>) returnedStage, once);
        }
        return returnedStage;
    }

    // Nothing needs the dependent future: the action only records.
    @SuppressWarnings("FutureReturnValueIgnored")
    private static void alsoWhenComplete(CompletableFuture<?> future,
            BiConsumer<@Nullable Object, @Nullable Throwable> action) {
        future.whenComplete(action);
    }

}
