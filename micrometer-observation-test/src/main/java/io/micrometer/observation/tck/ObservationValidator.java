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

import io.micrometer.common.KeyValue;
import io.micrometer.common.KeyValues;
import io.micrometer.observation.NullObservation.NullContext;
import io.micrometer.observation.Observation.Context;
import io.micrometer.observation.Observation.Event;
import io.micrometer.observation.ObservationHandler;
import io.micrometer.observation.tck.InvalidObservationException.EventName;
import io.micrometer.observation.tck.InvalidObservationException.HistoryElement;
import org.jspecify.annotations.Nullable;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.stream.Collectors;

import static io.micrometer.observation.tck.TestObservationRegistry.Capability;
import static io.micrometer.observation.tck.TestObservationRegistry.Capability.*;

/**
 * An {@link ObservationHandler} that validates the order of events of an Observation (for
 * example stop should be called after start), records detected violations, and publishes
 * them to the configured {@link Consumer}.
 *
 * @author Jonatan Ivanov
 * @author Seonghyeok Lee
 */
class ObservationValidator implements ObservationHandler<Context> {

    private final Set<Capability> capabilities;

    private final Consumer<InvalidObservationException> consumer;

    private final Predicate<Context> supportsContextPredicate;

    private final Map<String, Set<String>> lowCardinalityKeysByObservationName;

    private final Queue<InvalidObservationException> invalidObservations = new ConcurrentLinkedQueue<>();

    private ThreadLocal<Deque<Context>> scopedContexts;

    ObservationValidator(Set<Capability> capabilities) {
        this(capabilities, ObservationValidator::throwInvalidObservationException);
    }

    ObservationValidator(Set<Capability> capabilities, Consumer<InvalidObservationException> consumer) {
        this.capabilities = capabilities;
        this.consumer = consumer;
        this.supportsContextPredicate = context -> !(context instanceof NullContext);
        this.lowCardinalityKeysByObservationName = new ConcurrentHashMap<>();
        this.scopedContexts = ThreadLocal.withInitial(ArrayDeque::new);
    }

    @Override
    public void onStart(Context context) {
        addHistoryElement(context, EventName.START);
        Status status = context.computeIfAbsent(Status.class, clazz -> new Status());
        if (!status.markStarted()) {
            handleValidationResult(new ValidationResult(
                    "Invalid start: Observation '" + context.getName() + "' has already been started", context));
        }
    }

    @Override
    public void onError(Context context) {
        addHistoryElement(context, EventName.ERROR);
        checkIfObservationWasStartedButNotStopped("Invalid error signal", context);
    }

    @Override
    public void onEvent(Event event, Context context) {
        addHistoryElement(context, EventName.EVENT);
        checkIfObservationWasStartedButNotStopped("Invalid event signal", context);
    }

    @Override
    public void onScopeOpened(Context context) {
        History history = addHistoryElement(context, EventName.SCOPE_OPEN);
        // In some cases (Reactor) scope open can happen after the observation is stopped
        checkIfObservationWasStarted("Invalid scope opening", context);
        if (capabilities.contains(SCOPES_SHOULD_BE_CLOSED_IN_REVERSE_ORDER_OF_OPENING)) {
            scopedContexts.get().push(context);
        }
        if (capabilities.contains(SCOPES_SHOULD_BE_OPENED_AND_CLOSED_ON_THE_SAME_THREAD)) {
            history.addCurrentThreadToScopeOpeningThreadIds();
        }
    }

    @Override
    @SuppressWarnings("ReferenceEquality")
    public void onScopeClosed(Context context) {
        History history = addHistoryElement(context, EventName.SCOPE_CLOSE);
        // In some cases (Reactor) scope close can happen after the observation is stopped
        checkIfObservationWasStarted("Invalid scope closing", context);
        if (capabilities.contains(SCOPES_SHOULD_BE_CLOSED_IN_REVERSE_ORDER_OF_OPENING)) {
            Context currentContext = scopedContexts.get().pollFirst();
            if (currentContext != null && currentContext != context) {
                handleValidationResult(
                        new ValidationResult("Invalid scope closing order: Observation '" + context.getName()
                                + "' had its scope closed before the most recently opened scope for Observation '"
                                + currentContext.getName() + "' was closed", context));
            }
        }
        if (capabilities.contains(SCOPES_SHOULD_BE_OPENED_AND_CLOSED_ON_THE_SAME_THREAD)) {
            Long openingThreadId = history.pollFirstScopeOpeningThreadId();
            if (openingThreadId != null) {
                long closingThreadId = Thread.currentThread().getId();
                if (!openingThreadId.equals(closingThreadId)) {
                    handleValidationResult(new ValidationResult("Invalid scope closing thread: Observation '"
                            + context.getName() + "' had a scope opened on thread '" + openingThreadId
                            + "' but closed on thread '" + closingThreadId + "'", context));
                }
            }
        }
    }

    @Override
    @SuppressWarnings({ "deprecation", "ReferenceEquality" })
    public void onScopeReset(Context context) {
        History history = addHistoryElement(context, EventName.SCOPE_RESET);
        // In some cases (Reactor) scope reset can happen after the observation is stopped
        checkIfObservationWasStarted("Invalid scope resetting", context);
        if (capabilities.contains(SCOPES_SHOULD_BE_CLOSED_IN_REVERSE_ORDER_OF_OPENING)) {
            scopedContexts.get().removeIf(ctx -> ctx == context);
        }
        if (capabilities.contains(SCOPES_SHOULD_BE_OPENED_AND_CLOSED_ON_THE_SAME_THREAD)) {
            history.clearScopeOpeningThreadIds();
        }
    }

    @Override
    public void onStop(Context context) {
        addHistoryElement(context, EventName.STOP);
        Status status = checkIfObservationWasStarted("Invalid stop", context);
        if (status != null && !status.markStopped()) {
            handleValidationResult(new ValidationResult(
                    "Invalid stop: Observation '" + context.getName() + "' has already been stopped", context));
        }
        if (capabilities.contains(OBSERVATIONS_WITH_THE_SAME_NAME_SHOULD_HAVE_THE_SAME_SET_OF_LOW_CARDINALITY_KEYS)) {
            checkIfObservationsWithTheSameNameHaveTheSameSetOfLowCardinalityKeys(context);
        }
    }

    @Override
    public boolean supportsContext(Context context) {
        return supportsContextPredicate.test(context);
    }

    Queue<InvalidObservationException> getInvalidObservations() {
        return this.invalidObservations;
    }

    void clear() {
        this.lowCardinalityKeysByObservationName.clear();
        this.scopedContexts = ThreadLocal.withInitial(ArrayDeque::new);
        this.invalidObservations.clear();
    }

    private History addHistoryElement(Context context, EventName eventName) {
        History history = context.computeIfAbsent(History.class, clazz -> new History());
        history.addHistoryElement(eventName);
        return history;
    }

    private @Nullable Status checkIfObservationWasStarted(String prefix, Context context) {
        Status status = context.get(Status.class);
        if (status == null || !status.isStarted()) {
            handleValidationResult(new ValidationResult(
                    prefix + ": Observation '" + context.getName() + "' has not been started yet", context));
            return null;
        }

        return status;
    }

    private @Nullable Status checkIfObservationWasStartedButNotStopped(String prefix, Context context) {
        Status status = checkIfObservationWasStarted(prefix, context);
        if (status != null && status.isStopped()) {
            handleValidationResult(new ValidationResult(
                    prefix + ": Observation '" + context.getName() + "' has already been stopped", context));
        }

        return status;
    }

    private void checkIfObservationsWithTheSameNameHaveTheSameSetOfLowCardinalityKeys(Context context) {
        Set<String> currentKeys = getLowCardinalityKeys(context);
        Set<String> existingKeys = lowCardinalityKeysByObservationName
            .putIfAbsent(Objects.requireNonNull(context.getName()), currentKeys);
        if (existingKeys != null && !existingKeys.equals(currentKeys)) {
            String message = "Using a consistent set of low cardinality keys for Observations with the same name is "
                    + "recommended best practice if metrics will be produced from the Observations."
                    + " There is already an existing observation named '" + context.getName() + "' containing keys ["
                    + String.join(", ", existingKeys) + "]. The observation you are attempting to register"
                    + " has keys [" + String.join(", ", currentKeys) + "].";
            handleValidationResult(new ValidationResult(message, context));
        }
    }

    private Set<String> getLowCardinalityKeys(Context context) {
        return getKeys(context.getLowCardinalityKeyValues());
    }

    private Set<String> getKeys(KeyValues keyValues) {
        return keyValues.stream().map(KeyValue::getKey).collect(Collectors.toSet());
    }

    private void handleValidationResult(ValidationResult validationResult) {
        History history = validationResult.getContext().getOrDefault(History.class, History::new);
        InvalidObservationException exception = new InvalidObservationException(validationResult.getMessage(),
                validationResult.getContext(), history.getHistoryElements());
        this.invalidObservations.add(exception);
        this.consumer.accept(exception);
    }

    private static void throwInvalidObservationException(InvalidObservationException exception) {
        throw exception;
    }

    static class ValidationResult {

        private final String message;

        private final Context context;

        ValidationResult(String message, Context context) {
            this.message = message;
            this.context = context;
        }

        String getMessage() {
            return message;
        }

        Context getContext() {
            return context;
        }

        @Override
        public String toString() {
            return getMessage() + " - " + getContext();
        }

    }

    static class Status {

        private final AtomicBoolean started = new AtomicBoolean(false);

        private final AtomicBoolean stopped = new AtomicBoolean(false);

        boolean markStarted() {
            return started.compareAndSet(false, true);
        }

        boolean isStarted() {
            return started.get();
        }

        boolean isStopped() {
            return stopped.get();
        }

        boolean markStopped() {
            return stopped.compareAndSet(false, true);
        }

    }

    static class History {

        private final List<HistoryElement> historyElements = new ArrayList<>();

        private final Deque<Long> scopeOpeningThreadIds = new ArrayDeque<>();

        private synchronized void addHistoryElement(EventName eventName) {
            historyElements.add(new HistoryElement(eventName));
        }

        private synchronized List<HistoryElement> getHistoryElements() {
            return Collections.unmodifiableList(new ArrayList<>(historyElements));
        }

        private synchronized void addCurrentThreadToScopeOpeningThreadIds() {
            scopeOpeningThreadIds.push(Thread.currentThread().getId());
        }

        private synchronized @Nullable Long pollFirstScopeOpeningThreadId() {
            return scopeOpeningThreadIds.pollFirst();
        }

        private synchronized void clearScopeOpeningThreadIds() {
            scopeOpeningThreadIds.clear();
        }

    }

}
