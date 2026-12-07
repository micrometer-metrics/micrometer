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
package io.micrometer.benchmark.core;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Tags;
import io.micrometer.core.instrument.binder.kafka.KafkaClientMetrics;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetResetStrategy;
import org.apache.kafka.common.Metric;
import org.apache.kafka.common.MetricName;
import org.apache.kafka.common.metrics.KafkaMetric;
import org.apache.kafka.common.metrics.MetricConfig;
import org.apache.kafka.common.metrics.stats.Value;
import org.apache.kafka.common.utils.Time;
import org.openjdk.jmh.annotations.*;
import org.openjdk.jmh.runner.Runner;
import org.openjdk.jmh.runner.RunnerException;
import org.openjdk.jmh.runner.options.OptionsBuilder;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Measures the total time to bind {@link KafkaClientMetrics} for many consumers into one
 * registry, with and without unrelated meters already registered.
 */
@Fork(1)
@Warmup(iterations = 5)
@Measurement(iterations = 15)
@BenchmarkMode(Mode.SingleShotTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@State(Scope.Benchmark)
public class KafkaMetricsBindBenchmark {

    private static final int METRICS_PER_CLIENT = 50;

    @Param({ "100", "200", "400" })
    int clients;

    @Param({ "0", "20000" })
    int unrelatedMeters;

    MeterRegistry registry;

    ScheduledExecutorService scheduler;

    List<KafkaClientMetrics> binders;

    @Setup(Level.Iteration)
    public void setup() {
        registry = new SimpleMeterRegistry();
        for (int i = 0; i < unrelatedMeters; i++) {
            registry.counter("unrelated." + i);
        }
        scheduler = Executors.newSingleThreadScheduledExecutor();
        binders = new ArrayList<>(clients);
        for (int i = 0; i < clients; i++) {
            binders.add(new KafkaClientMetrics(consumerFor("consumer-" + i), Tags.empty(), scheduler));
        }
    }

    @Benchmark
    public MeterRegistry bindAllClients() {
        for (KafkaClientMetrics binder : binders) {
            binder.bindTo(registry);
        }
        return registry;
    }

    @TearDown(Level.Iteration)
    public void tearDown() {
        binders.forEach(KafkaClientMetrics::close);
        scheduler.shutdownNow();
    }

    private static Consumer<String, String> consumerFor(String clientId) {
        Map<String, String> tags = Collections.singletonMap("client-id", clientId);
        Map<MetricName, KafkaMetric> metrics = new HashMap<>();
        for (int i = 0; i < METRICS_PER_CLIENT; i++) {
            MetricName name = new MetricName("metric-" + i, "consumer-metrics", "", tags);
            metrics.put(name, new KafkaMetric(new Object(), name, new Value(), new MetricConfig(), Time.SYSTEM));
        }
        return new MockConsumer<String, String>(OffsetResetStrategy.EARLIEST) {
            @Override
            public synchronized Map<MetricName, ? extends Metric> metrics() {
                return metrics;
            }
        };
    }

    public static void main(String[] args) throws RunnerException {
        new Runner(new OptionsBuilder().include(KafkaMetricsBindBenchmark.class.getSimpleName()).build()).run();
    }

}
