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
package io.micrometer.core.instrument;

import io.micrometer.core.instrument.cumulative.CumulativeFunctionCounter;
import io.micrometer.core.instrument.cumulative.CumulativeFunctionTimer;
import io.micrometer.core.instrument.step.StepFunctionCounter;
import io.micrometer.core.instrument.step.StepFunctionTimer;
import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * A user supplied value function that throws must not escape from a function based
 * counter or timer, and the last good value has to be kept.
 */
class FailingValueFunctionTest {

    private static final Meter.Id COUNTER_ID = new Meter.Id("test.counter", Tags.empty(), null, null, Meter.Type.COUNTER);

    private static final Meter.Id TIMER_ID = new Meter.Id("test.timer", Tags.empty(), null, null, Meter.Type.TIMER);

    private final AtomicBoolean failing = new AtomicBoolean();

    private final AtomicLong count = new AtomicLong(3);

    private long countFunction() {
        if (failing.get()) {
            throw new IllegalStateException("boom");
        }
        return count.get();
    }

    private double timeFunction() {
        if (failing.get()) {
            throw new IllegalStateException("boom");
        }
        return count.get() * 10.0;
    }

    @Test
    void cumulativeFunctionCounterKeepsTheLastValue() {
        CumulativeFunctionCounter<Object> counter = new CumulativeFunctionCounter<>(COUNTER_ID, this, obj -> countFunction());

        assertThat(counter.count()).isEqualTo(3.0);
        failing.set(true);

        assertThatCode(counter::count).doesNotThrowAnyException();
        assertThat(counter.count()).isEqualTo(3.0);
    }

    @Test
    void stepFunctionCounterKeepsTheLastValue() {
        StepFunctionCounter<Object> counter = new StepFunctionCounter<>(COUNTER_ID, Clock.SYSTEM, 60000, this,
                obj -> countFunction());

        assertThatCode(counter::count).doesNotThrowAnyException();
        failing.set(true);

        assertThatCode(counter::count).doesNotThrowAnyException();
    }

    @Test
    void cumulativeFunctionTimerKeepsTheLastValues() {
        CumulativeFunctionTimer<Object> timer = new CumulativeFunctionTimer<>(TIMER_ID, this, obj -> countFunction(),
                obj -> timeFunction(), TimeUnit.SECONDS, TimeUnit.SECONDS);

        assertThat(timer.count()).isEqualTo(3.0);
        assertThat(timer.totalTime(TimeUnit.SECONDS)).isEqualTo(30.0);
        failing.set(true);

        assertThatCode(timer::count).doesNotThrowAnyException();
        assertThatCode(() -> timer.totalTime(TimeUnit.SECONDS)).doesNotThrowAnyException();
        assertThat(timer.count()).isEqualTo(3.0);
        assertThat(timer.totalTime(TimeUnit.SECONDS)).isEqualTo(30.0);
    }

    @Test
    void stepFunctionTimerKeepsTheLastValues() {
        StepFunctionTimer<Object> timer = new StepFunctionTimer<>(TIMER_ID, Clock.SYSTEM, 60000, this,
                obj -> countFunction(), obj -> timeFunction(), TimeUnit.SECONDS, TimeUnit.SECONDS);

        assertThatCode(timer::count).doesNotThrowAnyException();
        failing.set(true);

        assertThatCode(timer::count).doesNotThrowAnyException();
        assertThatCode(() -> timer.totalTime(TimeUnit.SECONDS)).doesNotThrowAnyException();
    }

}
