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
package io.micrometer.registry.otlp;

import io.micrometer.core.instrument.*;
import io.micrometer.core.instrument.Gauge;
import io.micrometer.core.instrument.config.NamingConvention;
import io.micrometer.core.instrument.distribution.CountAtBucket;
import io.micrometer.core.instrument.distribution.HistogramSnapshot;
import io.micrometer.core.instrument.distribution.HistogramSupport;
import io.micrometer.core.instrument.distribution.ValueAtPercentile;
import io.micrometer.core.instrument.util.TimeUtils;
import io.opentelemetry.proto.common.v1.AnyValue;
import io.opentelemetry.proto.common.v1.KeyValue;
import io.opentelemetry.proto.metrics.v1.*;
import io.opentelemetry.proto.metrics.v1.Metric.DataCase;
import org.jspecify.annotations.Nullable;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.function.DoubleSupplier;
import java.util.function.Supplier;
import java.util.stream.Collectors;

/**
 * A bridge for converting Micrometer meters to OTLP metrics.
 */
class OtlpMetricConverter {

    private final Clock clock;

    private final AggregationTemporality aggregationTemporality;

    private final io.opentelemetry.proto.metrics.v1.AggregationTemporality otlpAggregationTemporality;

    private final TimeUnit baseTimeUnit;

    private final NamingConvention namingConvention;

    private final boolean publishMaxGaugeForHistograms;

    private final Map<MetricMetaData, Metric.Builder> metricTypeBuilderMap = new HashMap<>();

    private final long deltaStartTimeUnixNano;

    private final long deltaTimeUnixNano;

    OtlpMetricConverter(Clock clock, Duration step, TimeUnit baseTimeUnit,
            AggregationTemporality aggregationTemporality, NamingConvention namingConvention,
            boolean publishMaxGaugeForHistograms) {
        this(clock, step, baseTimeUnit, aggregationTemporality, namingConvention, publishMaxGaugeForHistograms, false);
    }

    /**
     * @param partialStep whether the meters hold the values of the current step instead
     * of the last completed one, which is the case after the closing rollover
     */
    OtlpMetricConverter(Clock clock, Duration step, TimeUnit baseTimeUnit,
            AggregationTemporality aggregationTemporality, NamingConvention namingConvention,
            boolean publishMaxGaugeForHistograms, boolean partialStep) {
        this.clock = clock;
        this.aggregationTemporality = aggregationTemporality;
        this.otlpAggregationTemporality = AggregationTemporality.toOtlpAggregationTemporality(aggregationTemporality);
        this.baseTimeUnit = baseTimeUnit;
        this.namingConvention = namingConvention;
        this.publishMaxGaugeForHistograms = publishMaxGaugeForHistograms;
        long wallTime = clock.wallTime();
        long stepStartTimeUnixNano = (wallTime / step.toMillis()) * step.toNanos();
        if (partialStep) {
            this.deltaStartTimeUnixNano = stepStartTimeUnixNano;
            this.deltaTimeUnixNano = TimeUnit.MILLISECONDS.toNanos(wallTime);
        }
        else {
            this.deltaStartTimeUnixNano = stepStartTimeUnixNano - step.toNanos();
            this.deltaTimeUnixNano = stepStartTimeUnixNano;
        }
    }

    void addMeters(List<Meter> meters) {
        meters.forEach(this::addMeter);
    }

    void addMeter(Meter meter) {
        meter.use(this::writeGauge, this::writeCounter, this::writeHistogramSupport, this::writeHistogramSupport,
                this::writeHistogramSupport, this::writeGauge, this::writeFunctionCounter, this::writeFunctionTimer,
                this::writeMeter);
    }

    List<Metric> getAllMetrics() {
        List<Metric> metrics = new ArrayList<>();
        for (Metric.Builder metricSet : metricTypeBuilderMap.values()) {
            metrics.add(metricSet.build());
        }
        return metrics;
    }

    private void writeMeter(Meter meter) {
        // TODO support writing custom meters
        // one gauge per measurement
        getOrCreateMetricBuilder(meter.getId(), DataCase.GAUGE);
    }

    private void writeGauge(Gauge gauge) {
        Metric.Builder metricBuilder = getOrCreateMetricBuilder(gauge.getId(), DataCase.GAUGE);
        if (!metricBuilder.hasGauge()) {
            metricBuilder.setGauge(io.opentelemetry.proto.metrics.v1.Gauge.newBuilder());
        }
        metricBuilder.getGaugeBuilder()
            .addDataPoints(NumberDataPoint.newBuilder()
                .setTimeUnixNano(TimeUnit.MILLISECONDS.toNanos(clock.wallTime()))
                .setAsDouble(gauge.value())
                .addAllAttributes(getKeyValuesForId(gauge.getId()))
                .build());
    }

    private void writeCounter(Counter counter) {
        Metric.Builder metricBuilder = getOrCreateMetricBuilder(counter.getId(), DataCase.SUM);
        setSumDataPoint(metricBuilder, counter, counter::count, ((OtlpExemplarsSupport) counter)::exemplars);
    }

    private void writeFunctionCounter(FunctionCounter functionCounter) {
        Metric.Builder metricBuilder = getOrCreateMetricBuilder(functionCounter.getId(), DataCase.SUM);
        setSumDataPoint(metricBuilder, functionCounter, functionCounter::count, Collections::emptyList);
    }

    private void writeHistogramSupport(HistogramSupport histogramSupport) {
        Meter.Id id = histogramSupport.getId();
        boolean isTimeBased = isTimeBasedMeter(id);
        HistogramSnapshot histogramSnapshot = histogramSupport.takeSnapshot();
        List<Exemplar> exemplars = getExemplars(histogramSupport);

        Iterable<KeyValue> tags = getKeyValuesForId(id);
        long startTimeNanos = getStartTimeNanos(histogramSupport);
        double total = isTimeBased ? histogramSnapshot.total(baseTimeUnit) : histogramSnapshot.total();
        double max = isTimeBased ? histogramSnapshot.max(baseTimeUnit) : histogramSnapshot.max();
        long count = histogramSnapshot.count();

        if (publishMaxGaugeForHistograms) {
            addMaxGaugeForHistogramSupport(id, tags, max);
        }

        // if percentiles configured, use summary
        if (histogramSnapshot.percentileValues().length != 0) {
            buildSummaryDataPoint(histogramSupport, tags, startTimeNanos, total, count, isTimeBased, histogramSnapshot);
            return;
        }

        Optional<ExponentialHistogramSnapShot> exponentialHistogramSnapShot = getExponentialHistogramSnapShot(
                histogramSupport);
        if (exponentialHistogramSnapShot.isPresent()) {
            buildExponentialHistogramDataPoint(histogramSupport, tags, startTimeNanos, total, max, count,
                    exponentialHistogramSnapShot.get(), exemplars);
        }
        else {
            buildHistogramDataPoint(histogramSupport, tags, startTimeNanos, total, max, count, isTimeBased,
                    histogramSnapshot, exemplars);
        }

    }

    private static List<Exemplar> getExemplars(HistogramSupport histogramSupport) {
        if (histogramSupport instanceof OtlpExemplarsSupport) {
            return ((OtlpExemplarsSupport) histogramSupport).exemplars();
        }
        else {
            return Collections.emptyList();
        }
    }

    private static Optional<ExponentialHistogramSnapShot> getExponentialHistogramSnapShot(
            final HistogramSupport histogramSupport) {
        if (histogramSupport instanceof OtlpHistogramSupport) {
            return Optional.ofNullable(((OtlpHistogramSupport) histogramSupport).getExponentialHistogramSnapShot());
        }

        return Optional.empty();
    }

    private void addMaxGaugeForHistogramSupport(Meter.Id id, Iterable<KeyValue> tags, double max) {
        String metricName = id.getName() + ".max";
        Metric.Builder metricBuilder = getOrCreateMetricBuilder(id.withName(metricName), DataCase.GAUGE);
        if (!metricBuilder.hasGauge()) {
            metricBuilder.setGauge(io.opentelemetry.proto.metrics.v1.Gauge.newBuilder());
        }

        metricBuilder.getGaugeBuilder()
            .addDataPoints(NumberDataPoint.newBuilder()
                .setTimeUnixNano(TimeUnit.MILLISECONDS.toNanos(clock.wallTime()))
                .setAsDouble(max)
                .addAllAttributes(tags)
                .build());
    }

    private void writeFunctionTimer(FunctionTimer functionTimer) {
        Metric.Builder builder = getOrCreateMetricBuilder(functionTimer.getId(), DataCase.HISTOGRAM);
        HistogramDataPoint.Builder histogramDataPoint = HistogramDataPoint.newBuilder()
            .addAllAttributes(getKeyValuesForId(functionTimer.getId()))
            .setStartTimeUnixNano(getStartTimeNanos(functionTimer))
            .setTimeUnixNano(getTimeUnixNano())
            .setSum(functionTimer.totalTime(baseTimeUnit))
            .setCount((long) functionTimer.count());

        setHistogramDataPoint(builder, histogramDataPoint.build());
    }

    private boolean isTimeBasedMeter(Meter.Id id) {
        return id.getType() == Meter.Type.TIMER || id.getType() == Meter.Type.LONG_TASK_TIMER;
    }

    private void buildHistogramDataPoint(HistogramSupport histogramSupport, Iterable<KeyValue> tags,
            long startTimeNanos, double total, double max, long count, boolean isTimeBased,
            HistogramSnapshot histogramSnapshot, List<Exemplar> exemplars) {
        Metric.Builder metricBuilder = getOrCreateMetricBuilder(histogramSupport.getId(), DataCase.HISTOGRAM);
        HistogramDataPoint.Builder histogramDataPoint = HistogramDataPoint.newBuilder()
            .addAllAttributes(tags)
            .setStartTimeUnixNano(startTimeNanos)
            .setTimeUnixNano(getTimeUnixNano())
            .setSum(total)
            .setCount(count)
            .addAllExemplars(exemplars);

        if (isDelta()) {
            histogramDataPoint.setMax(max);
        }

        if (histogramSnapshot.histogramCounts().length > 0) {
            // OTLP requires the histogram count to equal the sum of the bucket counts.
            // Micrometer HistogramSnapshot's count may not be equal because they are not
            // updated atomically.
            long bucketsCount = 0L;
            for (CountAtBucket countAtBucket : histogramSnapshot.histogramCounts()) {
                if (countAtBucket.bucket() != Double.POSITIVE_INFINITY) {
                    // OTLP expects explicit bounds to not contain POSITIVE_INFINITY but
                    // there should be a bucket count representing values between last
                    // bucket and POSITIVE_INFINITY.
                    histogramDataPoint
                        .addExplicitBounds(isTimeBased ? countAtBucket.bucket(baseTimeUnit) : countAtBucket.bucket());
                }
                long bCount = (long) countAtBucket.count();
                histogramDataPoint.addBucketCounts(bCount);
                bucketsCount += bCount;
            }
            histogramDataPoint.setCount(bucketsCount);
        }

        setHistogramDataPoint(metricBuilder, histogramDataPoint.build());
    }

    private void buildExponentialHistogramDataPoint(HistogramSupport histogramSupport, Iterable<KeyValue> tags,
            long startTimeNanos, double total, double max, long count,
            ExponentialHistogramSnapShot exponentialHistogramSnapShot, List<Exemplar> exemplars) {
        Metric.Builder metricBuilder = getOrCreateMetricBuilder(histogramSupport.getId(),
                DataCase.EXPONENTIAL_HISTOGRAM);
        ExponentialHistogramDataPoint.Builder exponentialDataPoint = ExponentialHistogramDataPoint.newBuilder()
            .addAllAttributes(tags)
            .setStartTimeUnixNano(startTimeNanos)
            .setTimeUnixNano(getTimeUnixNano())
            .setCount(count)
            .setSum(total)
            .setScale(exponentialHistogramSnapShot.scale())
            .setZeroCount(exponentialHistogramSnapShot.zeroCount())
            .setZeroThreshold(exponentialHistogramSnapShot.zeroThreshold())
            .addAllExemplars(exemplars);

        // Currently, micrometer doesn't support negative recordings hence we will only
        // add positive buckets.
        if (!exponentialHistogramSnapShot.positive().isEmpty()) {
            // OTLP requires the histogram count to equal the sum of the bucket counts.
            // Micrometer HistogramSnapshot's count may not be equal because they are not
            // updated atomically.
            long bucketsCount = exponentialHistogramSnapShot.zeroCount();
            exponentialDataPoint.setPositive(ExponentialHistogramDataPoint.Buckets.newBuilder()
                .addAllBucketCounts(exponentialHistogramSnapShot.positive().bucketCounts())
                .setOffset(exponentialHistogramSnapShot.positive().offset())
                .build());
            bucketsCount += exponentialHistogramSnapShot.positive()
                .bucketCounts()
                .stream()
                .mapToLong(Long::longValue)
                .sum();
            exponentialDataPoint.setCount(bucketsCount);
        }

        if (isDelta()) {
            exponentialDataPoint.setMax(max);
        }

        setExponentialHistogramDataPoint(metricBuilder, exponentialDataPoint.build());
    }

    private void buildSummaryDataPoint(HistogramSupport histogramSupport, Iterable<KeyValue> tags, long startTimeNanos,
            double total, long count, boolean isTimeBased, HistogramSnapshot histogramSnapshot) {
        Metric.Builder metricBuilder = getOrCreateMetricBuilder(histogramSupport.getId(), DataCase.SUMMARY);
        SummaryDataPoint.Builder summaryDataPoint = SummaryDataPoint.newBuilder()
            .addAllAttributes(tags)
            .setStartTimeUnixNano(startTimeNanos)
            .setTimeUnixNano(getTimeUnixNano())
            .setSum(total)
            .setCount(count);
        for (ValueAtPercentile percentile : histogramSnapshot.percentileValues()) {
            double value = percentile.value();
            summaryDataPoint.addQuantileValues(SummaryDataPoint.ValueAtQuantile.newBuilder()
                .setQuantile(percentile.percentile())
                .setValue(isTimeBased ? TimeUtils.convert(value, TimeUnit.NANOSECONDS, baseTimeUnit) : value));
        }

        setSummaryDataPoint(metricBuilder, summaryDataPoint);
    }

    private void setSumDataPoint(Metric.Builder builder, Meter meter, DoubleSupplier countSupplier,
            Supplier<List<Exemplar>> exemplarsSupplier) {
        if (!builder.hasSum()) {
            builder.setSum(Sum.newBuilder().setIsMonotonic(true).setAggregationTemporality(otlpAggregationTemporality));
        }

        builder.getSumBuilder()
            .addDataPoints(NumberDataPoint.newBuilder()
                .setStartTimeUnixNano(getStartTimeNanos(meter))
                .setTimeUnixNano(getTimeUnixNano())
                .setAsDouble(countSupplier.getAsDouble())
                .addAllAttributes(getKeyValuesForId(meter.getId()))
                .addAllExemplars(exemplarsSupplier.get())
                .build());
    }

    private void setHistogramDataPoint(Metric.Builder builder, HistogramDataPoint histogramDataPoint) {
        if (!builder.hasHistogram()) {
            builder.setHistogram(Histogram.newBuilder().setAggregationTemporality(otlpAggregationTemporality));
        }
        builder.getHistogramBuilder().addDataPoints(histogramDataPoint);
    }

    private void setExponentialHistogramDataPoint(Metric.Builder builder,
            ExponentialHistogramDataPoint exponentialHistogramDataPoint) {
        if (!builder.hasExponentialHistogram()) {
            builder.setExponentialHistogram(
                    ExponentialHistogram.newBuilder().setAggregationTemporality(otlpAggregationTemporality));
        }
        builder.getExponentialHistogramBuilder().addDataPoints(exponentialHistogramDataPoint);
    }

    private void setSummaryDataPoint(Metric.Builder builder, SummaryDataPoint.Builder summaryDataPoint) {
        if (!builder.hasSummary()) {
            builder.setSummary(Summary.newBuilder());
        }
        builder.getSummaryBuilder().addDataPoints(summaryDataPoint);
    }

    private long getStartTimeNanos(Meter meter) {
        return isDelta() ? deltaStartTimeUnixNano : ((StartTimeAwareMeter) meter).getStartTimeNanos();
    }

    private long getTimeUnixNano() {
        return isDelta() ? deltaTimeUnixNano : TimeUnit.MILLISECONDS.toNanos(clock.wallTime());
    }

    private boolean isDelta() {
        return this.aggregationTemporality == AggregationTemporality.DELTA;
    }

    // VisibleForTesting
    Metric.Builder getOrCreateMetricBuilder(Meter.Id id, DataCase dataCase) {
        String conventionName = id.getConventionName(namingConvention);

        MetricMetaData metricMetaData = new MetricMetaData(dataCase, conventionName, id.getBaseUnit(),
                id.getDescription());
        Metric.Builder builder = metricTypeBuilderMap.get(metricMetaData);
        return builder != null ? builder : createMetricBuilder(metricMetaData);
    }

    private Metric.Builder createMetricBuilder(MetricMetaData metricMetaData) {
        Metric.Builder builder = Metric.newBuilder().setName(metricMetaData.getName());
        if (metricMetaData.getBaseUnit() != null) {
            builder.setUnit(metricMetaData.getBaseUnit());
        }
        if (metricMetaData.getDescription() != null) {
            builder.setDescription(metricMetaData.getDescription());
        }
        metricTypeBuilderMap.put(metricMetaData, builder);
        return builder;
    }

    private Iterable<KeyValue> getKeyValuesForId(Meter.Id id) {
        return id.getConventionTags(namingConvention)
            .stream()
            .map(tag -> createKeyValue(tag.getKey(), tag.getValue()))
            .collect(Collectors.toList());
    }

    private static KeyValue createKeyValue(String key, String value) {
        return KeyValue.newBuilder().setKey(key).setValue(AnyValue.newBuilder().setStringValue(value)).build();
    }

    private static class MetricMetaData {

        final DataCase dataCase;

        final String name;

        final @Nullable String baseUnit;

        final @Nullable String description;

        MetricMetaData(DataCase dataCase, String name, @Nullable String baseUnit, @Nullable String description) {
            this.dataCase = dataCase;
            this.name = name;
            this.baseUnit = baseUnit;
            this.description = description;
        }

        private String getName() {
            return name;
        }

        private @Nullable String getBaseUnit() {
            return baseUnit;
        }

        private @Nullable String getDescription() {
            return description;
        }

        @Override
        public boolean equals(Object o) {
            if (this == o)
                return true;
            if (!(o instanceof MetricMetaData))
                return false;
            MetricMetaData that = (MetricMetaData) o;
            return Objects.equals(dataCase, that.dataCase) && Objects.equals(name, that.name)
                    && Objects.equals(baseUnit, that.baseUnit) && Objects.equals(description, that.description);
        }

        @Override
        public int hashCode() {
            return Objects.hash(dataCase, name, baseUnit, description);
        }

    }

}
