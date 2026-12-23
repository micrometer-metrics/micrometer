/*
 * Copyright 2019 VMware, Inc.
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

import static org.assertj.core.api.Assertions.assertThat;

@GcTest
class JvmMemoryTest {

    @Test
    void getLongLivedHeapPool() {
        assertThat(JvmMemory.getLongLivedHeapPools()).isNotEmpty();
    }

    @Test
    void assertTolerateNullName() {
        // There is a way for the name passed to these methods to be null.
        // Ensure they don't fail;
        assertThat(JvmMemory.isLongLivedPool(null)).isFalse();
        assertThat(JvmMemory.isAllocationPool(null)).isFalse();
    }

    @Test
    void cmsNoGcCauseIsConcurrentPhase() {
        // CMS reports its concurrent cycles with the cause "No GC"
        assertThat(JvmMemory.isConcurrentPhase("No GC", "ConcurrentMarkSweep")).isTrue();
    }

    @Test
    void g1ConcurrentGcPausesAreNotConcurrentPhases() {
        // Since JDK 20, the G1 Remark and Cleanup pauses are reported by the
        // "G1 Concurrent GC" collector with the cause "No GC"
        assertThat(JvmMemory.isConcurrentPhase("No GC", "G1 Concurrent GC")).isFalse();
    }

}
