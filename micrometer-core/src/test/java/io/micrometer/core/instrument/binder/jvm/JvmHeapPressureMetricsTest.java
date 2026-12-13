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
package io.micrometer.core.instrument.binder.jvm;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;

class JvmHeapPressureMetricsTest {

    @Test
    void windowLengthCountsWholeTestIntervalsInTheLookback() {
        assertThat(JvmHeapPressureMetrics.windowLength(Duration.ofMinutes(5), Duration.ofMinutes(1))).isEqualTo(5);
        assertThat(JvmHeapPressureMetrics.windowLength(Duration.ofMinutes(10), Duration.ofMinutes(1))).isEqualTo(10);
        assertThat(JvmHeapPressureMetrics.windowLength(Duration.ofMinutes(5), Duration.ofSeconds(30))).isEqualTo(10);
    }

    @Test
    void windowLengthRoundsDownAPartialInterval() {
        assertThat(JvmHeapPressureMetrics.windowLength(Duration.ofSeconds(90), Duration.ofMinutes(1))).isEqualTo(1);
        assertThat(JvmHeapPressureMetrics.windowLength(Duration.ofSeconds(30), Duration.ofMinutes(1))).isZero();
    }

}
