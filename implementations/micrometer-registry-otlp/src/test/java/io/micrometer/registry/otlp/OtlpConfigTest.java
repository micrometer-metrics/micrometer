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
package io.micrometer.registry.otlp;

import io.micrometer.core.instrument.config.InvalidConfigurationException;
import io.micrometer.core.instrument.config.validate.InvalidReason;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.Collections;
import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

import static io.micrometer.registry.otlp.HistogramFlavor.BASE2_EXPONENTIAL_BUCKET_HISTOGRAM;
import static io.micrometer.registry.otlp.HistogramFlavor.EXPLICIT_BUCKET_HISTOGRAM;
import static org.assertj.core.api.Assertions.*;
import static uk.org.webcompere.systemstubs.SystemStubs.withEnvironmentVariable;
import static uk.org.webcompere.systemstubs.SystemStubs.withEnvironmentVariables;

/**
 * Tests for {@link OtlpConfig}.
 *
 * @author Tommy Ludwig
 * @author Johnny Lim
 * @author Tigran Kavanosyan
 * @author Taeik Lim
 */
class OtlpConfigTest {

    @Test
    void resourceAttributesInputParsing() {
        OtlpConfig config = k -> "key1=value1,";
        assertThat(config.resourceAttributes()).containsEntry("key1", "value1").hasSize(1);
        config = k -> "k=v,a";
        assertThat(config.resourceAttributes()).containsEntry("k", "v").hasSize(1);
        config = k -> "k=v,a==";
        assertThat(config.resourceAttributes()).containsEntry("k", "v").containsEntry("a", "=").hasSize(2);
        config = k -> " k = v, a= b ";
        assertThat(config.resourceAttributes()).containsEntry("k", "v").containsEntry("a", "b").hasSize(2);
    }

    @Test
    void headersEmptyishInputParsing() {
        Stream<OtlpConfig> configs = Stream.of(k -> null, k -> "", k -> "  ", k -> " ,");
        configs.forEach(config -> assertThat(config.headers()).isEmpty());
    }

    @Test
    void urlConfigTakesPrecedenceOverEnvVars() throws Exception {
        OtlpConfig config = k -> "https://test.example.org/url1";
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_ENDPOINT", "https://test.example.org/url2")
            .execute(() -> assertThat(config.url()).isEqualTo("https://test.example.org/url1"));
    }

    @Test
    void urlUseEnvVarWhenConfigNotSet() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_ENDPOINT", "https://test.example.org/url2")
            .execute(() -> assertThat(config.url()).isEqualTo("https://test.example.org/url2/v1/metrics"));
    }

    @Test
    void metricUrlHasPrecedence() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariables("OTEL_EXPORTER_OTLP_METRICS_ENDPOINT", "https://test.example.org/url3",
                "OTEL_EXPORTER_OTLP_ENDPOINT", "https://test.example.org/url2")
            .execute(() -> assertThat(config.url()).isEqualTo("https://test.example.org/url3/v1/metrics"));
    }

    @Test
    void stepConfigTakesPrecedenceOverEnvVars() throws Exception {
        OtlpConfig config = k -> "10s";
        withEnvironmentVariable("OTEL_METRIC_EXPORT_INTERVAL", "20000")
            .execute(() -> assertThat(config.step()).isEqualTo(Duration.ofSeconds(10)));
    }

    @Test
    void stepUseEnvVarWhenConfigNotSet() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariable("OTEL_METRIC_EXPORT_INTERVAL", "20000")
            .execute(() -> assertThat(config.step()).isEqualTo(Duration.ofSeconds(20)));
    }

    @Test
    void headersConfigTakesPrecedenceOverEnvVars() throws Exception {
        OtlpConfig config = k -> "header1=value1";
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_HEADERS", "header2=value")
            .execute(() -> assertThat(config.headers()).containsEntry("header1", "value1").hasSize(1));
    }

    @Test
    void headersUseEnvVarWhenConfigNotSet() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_HEADERS", "header2=va%20lue,header3=f oo")
            .execute(() -> assertThat(config.headers()).containsEntry("header2", "va lue")
                .containsEntry("header3", "f oo")
                .hasSize(2));
    }

    @Test
    void headersDecodingError() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_HEADERS", "header2=%-1").execute(() -> {
            assertThatThrownBy(config::headers).isInstanceOf(InvalidConfigurationException.class)
                .hasMessage("Cannot URL decode headers value: header2=%-1,");
        });
    }

    @Test
    void combineHeadersFromEnvVars() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariables().set("OTEL_EXPORTER_OTLP_HEADERS", "common=v")
            .set("OTEL_EXPORTER_OTLP_METRICS_HEADERS", "metrics=m")
            .execute(() -> assertThat(config.headers()).containsEntry("common", "v")
                .containsEntry("metrics", "m")
                .hasSize(2));
    }

    @Test
    void metricsHeadersEnvVarOverwritesGenericHeadersEnvVar() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariables().set("OTEL_EXPORTER_OTLP_HEADERS", "metrics=m,auth=token")
            .set("OTEL_EXPORTER_OTLP_METRICS_HEADERS", "metrics=t")
            .execute(() -> assertThat(config.headers()).containsEntry("auth", "token")
                .containsEntry("metrics", "t")
                .hasSize(2));
    }

    @Test
    void resourceAttributesFromEnvironmentVariables() throws Exception {
        withEnvironmentVariables("OTEL_RESOURCE_ATTRIBUTES", "a=1,b=2", "OTEL_SERVICE_NAME", "my-service")
            .execute(() -> {
                assertThat(OtlpConfig.DEFAULT.resourceAttributes()).hasSize(3)
                    .containsEntry("a", "1")
                    .containsEntry("b", "2")
                    .containsEntry("service.name", "my-service");
            });
    }

    @Test
    void resourceAttributesFromGetTakePrecedenceOverOnesFromEnvironmentVariables() throws Exception {
        Map<String, String> map = Collections.singletonMap("otlp.resourceAttributes",
                "a=100,service.name=your-service");
        OtlpConfig config = map::get;
        withEnvironmentVariables("OTEL_RESOURCE_ATTRIBUTES", "a=1,b=2", "OTEL_SERVICE_NAME", "my-service")
            .execute(() -> {
                assertThat(config.resourceAttributes()).hasSize(2)
                    .containsEntry("a", "100")
                    .containsEntry("service.name", "your-service");
            });
    }

    @Test
    void resourceDisabledKeysDefault() {
        OtlpConfig config = k -> null;
        assertThat(config.resourceDisabledKeys()).isEmpty();
    }

    @Test
    void resourceDisabledKeysInputParsing() {
        OtlpConfig config = k -> " key1 , ,key2,";
        assertThat(config.resourceDisabledKeys()).containsExactlyInAnyOrder("key1", "key2");
    }

    @Test
    void resourceDisabledKeysFromEnvironmentVariable() throws Exception {
        withEnvironmentVariables("OTEL_RESOURCE_DISABLED_KEYS", "a,b")
            .execute(() -> assertThat(OtlpConfig.DEFAULT.resourceDisabledKeys()).containsExactlyInAnyOrder("a", "b"));
    }

    @Test
    void resourceDisabledKeysFromGetTakePrecedenceOverEnvironmentVariable() throws Exception {
        Map<String, String> map = Collections.singletonMap("otlp.resourceDisabledKeys", "c");
        OtlpConfig config = map::get;
        withEnvironmentVariables("OTEL_RESOURCE_DISABLED_KEYS", "a,b")
            .execute(() -> assertThat(config.resourceDisabledKeys()).containsExactly("c"));
    }

    @Test
    void aggregationTemporalityDefault() {
        Map<String, String> properties = new HashMap<>();

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.aggregationTemporality()).isSameAs(AggregationTemporality.CUMULATIVE);

        properties.put("otlp.aggregationTemporality", AggregationTemporality.CUMULATIVE.name());
        assertThat(otlpConfig.aggregationTemporality()).isSameAs(AggregationTemporality.CUMULATIVE);
    }

    @Test
    void aggregationTemporalityDelta() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.aggregationTemporality", AggregationTemporality.DELTA.name());

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.aggregationTemporality()).isSameAs(AggregationTemporality.DELTA);
    }

    @Test
    void aggregationTemporalityConfigTakesPrecedenceOverEnvVars() throws Exception {
        OtlpConfig config = k -> "DELTA";
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_METRICS_TEMPORALITY_PREFERENCE", "CUMULATIVE")
            .execute(() -> assertThat(config.aggregationTemporality()).isEqualTo(AggregationTemporality.DELTA));
    }

    @Test
    void aggregationTemporalityUseEnvVarWhenConfigNotSet() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_METRICS_TEMPORALITY_PREFERENCE", "DELTA")
            .execute(() -> assertThat(config.aggregationTemporality()).isEqualTo(AggregationTemporality.DELTA));
    }

    @Test
    void invalidAggregationTemporalityShouldBeCaptured() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.aggregationTemporality", "some_random_thing");

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isFalse();
    }

    @Test
    void baseTimeUnitDefault() {
        Map<String, String> properties = new HashMap<>();

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.baseTimeUnit()).isSameAs(TimeUnit.MILLISECONDS);

        properties.put("otlp.baseTimeUnit", TimeUnit.MILLISECONDS.name());
        assertThat(otlpConfig.baseTimeUnit()).isSameAs(TimeUnit.MILLISECONDS);
    }

    @Test
    void baseTimeUnitSeconds() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.baseTimeUnit", TimeUnit.SECONDS.name());

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.baseTimeUnit()).isSameAs(TimeUnit.SECONDS);
    }

    @Test
    void invalidBaseTimeUnitShouldBeCaptured() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.baseTimeUnit", "some_random_thing");

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isFalse();
    }

    @Test
    void exemplarsSizeShouldHaveDefault() {
        OtlpConfig otlpConfig = k -> null;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.exemplarsSize()).isEqualTo(1);
    }

    @Test
    void exemplarsSizeShouldBePositive() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.exemplarsSize", "-1");
        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isFalse();
        assertThat(otlpConfig.validate().failures()).singleElement().satisfies(failure -> {
            assertThat(failure.getMessage()).isEqualTo("exemplarsSize must be positive!");
            assertThat(failure.getProperty()).isEqualTo("otlp.exemplarsSize");
            assertThat(failure.getReason()).isSameAs(InvalidReason.MALFORMED);
            assertThat(failure.getValue()).isEqualTo(-1);
        });
    }

    @Test
    void exemplarsSizeShouldBeOverridden() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.exemplarsSize", "3");
        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.exemplarsSize()).isEqualTo(3);
    }

    @Test
    void maxScaleAndMaxBucketsDefault() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.maxScale", "8");
        properties.put("otlp.maxBucketCount", "80");

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.maxScale()).isSameAs(8);
        assertThat(otlpConfig.maxBucketCount()).isSameAs(80);
    }

    @Test
    void histogramPreference() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.histogramFlavor", "base2_exponential_bucket_histogram");

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.histogramFlavor()).isEqualTo(BASE2_EXPONENTIAL_BUCKET_HISTOGRAM);
    }

    @Test
    void histogramPreferenceConfigTakesPrecedenceOverEnvVars() throws Exception {
        OtlpConfig config = k -> "base2_exponential_bucket_histogram";
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_METRICS_DEFAULT_HISTOGRAM_AGGREGATION", "explicit_bucket_histogram")
            .execute(() -> assertThat(config.histogramFlavor()).isEqualTo(BASE2_EXPONENTIAL_BUCKET_HISTOGRAM));
    }

    @Test
    void histogramPreferenceUseEnvVarWhenConfigNotSet() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_METRICS_DEFAULT_HISTOGRAM_AGGREGATION",
                "base2_exponential_bucket_histogram")
            .execute(() -> assertThat(config.histogramFlavor()).isEqualTo(BASE2_EXPONENTIAL_BUCKET_HISTOGRAM));
    }

    @Test
    void histogramFlavorPerMeter() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.histogramFlavorPerMeter",
                "a.b.c=explicit_bucket_histogram ,expo =base2_exponential_bucket_histogram");
        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.histogramFlavorPerMeter()).containsExactly(entry("a.b.c", EXPLICIT_BUCKET_HISTOGRAM),
                entry("expo", BASE2_EXPONENTIAL_BUCKET_HISTOGRAM));
    }

    @Test
    void maxBucketsPerMeter() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.maxBucketsPerMeter", "a.b.c = 10");
        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.maxBucketsPerMeter()).containsExactly(entry("a.b.c", 10));
    }

    @Test
    void compressionModeDefault() {
        Map<String, String> properties = new HashMap<>();

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.compressionMode()).isSameAs(CompressionMode.NONE);

        properties.put("otlp.compressionMode", CompressionMode.NONE.name());
        assertThat(otlpConfig.compressionMode()).isSameAs(CompressionMode.NONE);
    }

    @Test
    void compressionModeOn() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.compressionMode", CompressionMode.GZIP.name());

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.compressionMode()).isSameAs(CompressionMode.GZIP);
    }

    @Test
    void compressionModeConfigTakesPrecedenceOverEnvVars() throws Exception {
        OtlpConfig config = k -> "GZIP";
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_METRICS_COMPRESSION", "NONE")
            .execute(() -> assertThat(config.compressionMode()).isEqualTo(CompressionMode.GZIP));
    }

    @Test
    void compressionModeUseEnvVarWhenConfigNotSet() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_METRICS_COMPRESSION", "GZIP")
            .execute(() -> assertThat(config.compressionMode()).isEqualTo(CompressionMode.GZIP));
    }

    @Test
    void compressionModeUseFallbackEnvVarWhenConfigNotSet() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariable("OTEL_EXPORTER_OTLP_COMPRESSION", "GZIP")
            .execute(() -> assertThat(config.compressionMode()).isEqualTo(CompressionMode.GZIP));
    }

    @Test
    void compressionModeMetricsEnvVarTakesPrecedenceOverGenericEnvVar() throws Exception {
        OtlpConfig config = k -> null;
        withEnvironmentVariables().set("OTEL_EXPORTER_OTLP_COMPRESSION", "NONE")
            .set("OTEL_EXPORTER_OTLP_METRICS_COMPRESSION", "GZIP")
            .execute(() -> assertThat(config.compressionMode()).isEqualTo(CompressionMode.GZIP));
    }

    @Test
    void invalidCompressionModeShouldBeCaptured() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.compressionMode", "some_random_thing");

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isFalse();
    }

    @Test
    void publishMaxGaugeForHistogramsDefault() {
        Map<String, String> properties = new HashMap<>();

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.publishMaxGaugeForHistograms()).isTrue();

        properties.put("otlp.publishMaxGaugeForHistograms", "true");
        assertThat(otlpConfig.publishMaxGaugeForHistograms()).isTrue();
    }

    @Test
    void publishMaxGaugeForHistogramsDefaultWithDeltaTemporality() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.aggregationTemporality", AggregationTemporality.DELTA.name());

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.publishMaxGaugeForHistograms()).isFalse();
    }

    @Test
    void publishMaxGaugeForHistogramsDisabled() {
        Map<String, String> properties = new HashMap<>();
        properties.put("otlp.publishMaxGaugeForHistograms", "false");

        OtlpConfig otlpConfig = properties::get;
        assertThat(otlpConfig.validate().isValid()).isTrue();
        assertThat(otlpConfig.publishMaxGaugeForHistograms()).isFalse();
    }

}
