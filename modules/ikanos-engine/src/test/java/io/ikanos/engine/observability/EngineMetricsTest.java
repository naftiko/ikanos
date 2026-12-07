/**
 * Copyright 2025-2026 Naftiko
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */
package io.ikanos.engine.observability;

import static io.ikanos.engine.observability.OtelTestFixtures.longAttribute;
import static io.ikanos.engine.observability.OtelTestFixtures.stringAttribute;
import static io.ikanos.engine.observability.OtelTestFixtures.stringKey;
import static org.junit.jupiter.api.Assertions.*;

import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.Collection;

/**
 * Unit tests for {@link EngineMetrics} — verifies metric registration and recording for
 * request counters, duration histograms, step metrics, HTTP client metrics, and capability
 * active gauge.
 */
class EngineMetricsTest {

    private InMemoryMetricReader metricReader;
    private EngineMetrics metrics;

    @BeforeEach
    void setUp() {
        metricReader = InMemoryMetricReader.create();
        SdkMeterProvider meterProvider = OtelTestFixtures.meterProvider(metricReader);
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setMeterProvider(meterProvider)
                .build();
        TelemetryBootstrap.init(sdk);
        metrics = TelemetryBootstrap.get().getMetrics();
    }

    @AfterEach
    void tearDown() {
        TelemetryBootstrap.reset();
    }

    @Test
    void recordRequestShouldIncrementCounterAndRecordDuration() {
        metrics.recordRequest("rest", "/api GET", "200", 0.342);

        Collection<MetricData> data = metricReader.collectAllMetrics();
        assertTrue(hasMetric(data, "ikanos.request.total"),
                "Should record ikanos.request.total counter");
        assertTrue(hasMetric(data, "ikanos.request.duration.seconds"),
                "Should record ikanos.request.duration.seconds histogram");
    }

    @Test
    void recordRequestErrorShouldIncrementErrorCounter() {
        metrics.recordRequestError("mcp", "get-forecast", "IllegalArgumentException");

        Collection<MetricData> data = metricReader.collectAllMetrics();
        assertTrue(hasMetric(data, "ikanos.request.errors"),
                "Should record ikanos.request.errors counter");
    }

    @Test
    void recordStepShouldRecordStepDuration() {
        metrics.recordStep("call", "weather-api", 0.120);

        Collection<MetricData> data = metricReader.collectAllMetrics();
        assertTrue(hasMetric(data, "ikanos.step.duration.seconds"),
                "Should record ikanos.step.duration.seconds histogram");
    }

    @Test
    void recordHttpClientShouldIncrementCounterAndRecordDuration() {
        metrics.recordHttpClient("GET", "api.weather.gov", 200, 0.298);

        Collection<MetricData> data = metricReader.collectAllMetrics();
        assertTrue(hasMetric(data, "ikanos.http.client.total"),
                "Should record ikanos.http.client.total counter");
        assertTrue(hasMetric(data, "ikanos.http.client.duration.seconds"),
                "Should record ikanos.http.client.duration.seconds histogram");
    }

    @Test
    void capabilityStartedShouldIncrementActiveGauge() {
        metrics.capabilityStarted("Weather Service");

        Collection<MetricData> data = metricReader.collectAllMetrics();
        assertTrue(hasMetric(data, "ikanos.capability.active"),
                "Should record ikanos.capability.active gauge");
    }

    @Test
    void capabilityStoppedShouldDecrementActiveGauge() {
        metrics.capabilityStarted("Weather Service");
        metrics.capabilityStopped("Weather Service");

        Collection<MetricData> data = metricReader.collectAllMetrics();
        assertTrue(hasMetric(data, "ikanos.capability.active"),
                "Should record ikanos.capability.active gauge");
    }

    @Test
    void recordRequestShouldIncludeCorrectAttributes() {
        metrics.recordRequest("rest", "/forecast GET", "200", 0.5);

        Collection<MetricData> data = metricReader.collectAllMetrics();
        MetricData requestTotal = findMetric(data, "ikanos.request.total");
        assertNotNull(requestTotal, "Should find ikanos.request.total metric");

        boolean hasAdapterLabel = requestTotal.getLongSumData().getPoints().stream()
                .anyMatch(p -> "rest".equals(stringAttribute(
                        p.getAttributes(), TelemetryBootstrap.ATTR_ADAPTER_TYPE)));
        assertTrue(hasAdapterLabel, "Counter should have adapter=rest attribute");
    }

    @Test
    void recordHttpClientShouldIncludeStatusCodeAttribute() {
        metrics.recordHttpClient("POST", "example.com", 500, 1.2);

        Collection<MetricData> data = metricReader.collectAllMetrics();
        MetricData total = findMetric(data, "ikanos.http.client.total");
        assertNotNull(total, "Should find ikanos.http.client.total metric");

        boolean hasStatusCode = total.getLongSumData().getPoints().stream()
                .anyMatch(p -> Long.valueOf(500).equals(
                        longAttribute(p.getAttributes(), TelemetryBootstrap.ATTR_HTTP_STATUS_CODE)));
        assertTrue(hasStatusCode, "Counter should have http.response.status_code=500 attribute");
    }

    @Test
    void recordHttpClientShouldOmitStatusCodeOnTransportFailure() {
        metrics.recordHttpClient("GET", "unreachable.host", 0, 0.05);

        Collection<MetricData> data = metricReader.collectAllMetrics();
        MetricData total = findMetric(data, "ikanos.http.client.total");
        assertNotNull(total, "Should find ikanos.http.client.total metric");

        boolean hasErrorType = total.getLongSumData().getPoints().stream()
                .anyMatch(p -> "transport".equals(stringAttribute(p.getAttributes(),
                        stringKey("error.type"))));
        assertTrue(hasErrorType,
                "Counter should have error.type=transport attribute for status code 0");

        boolean hasStatusCode = total.getLongSumData().getPoints().stream()
                .anyMatch(p -> longAttribute(p.getAttributes(),
                        TelemetryBootstrap.ATTR_HTTP_STATUS_CODE) != null);
        assertFalse(hasStatusCode,
                "Counter should NOT have http.response.status_code attribute for transport failure");
    }

    @Test
    void multipleRecordCallsShouldAccumulate() {
        metrics.recordRequest("rest", "/api GET", "200", 0.1);
        metrics.recordRequest("rest", "/api GET", "200", 0.2);
        metrics.recordRequest("rest", "/api GET", "200", 0.3);

        Collection<MetricData> data = metricReader.collectAllMetrics();
        MetricData requestTotal = findMetric(data, "ikanos.request.total");
        assertNotNull(requestTotal);

        long totalCount = requestTotal.getLongSumData().getPoints().stream()
                .mapToLong(p -> p.getValue())
                .sum();
        assertEquals(3, totalCount, "Counter should accumulate to 3 after 3 recordings");
    }

    @Test
    void oauth2MetricsShouldBeRecordedUnderTheirNames() {
        metrics.recordOAuth2TokenRequest("crm", "refreshToken", "ok");
        metrics.recordOAuth2RetryOn401("crm");
        metrics.recordOAuth2RefreshTokenRotation("crm");

        Collection<MetricData> data = metricReader.collectAllMetrics();
        assertTrue(hasMetric(data, "ikanos.oauth2.token.requests"));
        assertTrue(hasMetric(data, "ikanos.oauth2.token.retries_on_401"));
        MetricData rotations = findMetric(data, "ikanos.oauth2.refresh_token.rotations");
        assertEquals(1, rotations.getLongSumData().getPoints().iterator().next().getValue());
    }

    @Test
    void mtlsCallsShouldBeCountedByOutcome() {
        metrics.recordMtlsCall("partner", "ok");
        metrics.recordMtlsCall("partner", "handshake_failure");

        MetricData calls = findMetric(metricReader.collectAllMetrics(), "ikanos.mtls.calls");
        assertNotNull(calls);
        assertEquals(2, calls.getLongSumData().getPoints().size(),
                "one point per outcome");
    }

    @Test
    void mtlsCertificateExpiryShouldBeReportedForEachRegisteredCertificate() {
        Object owner = new Object();
        java.time.Instant notAfter = java.time.Instant.now().plus(java.time.Duration.ofDays(10));
        MtlsCertificates.register(owner, "partner", notAfter);
        try {
            MetricData expiry = findMetric(metricReader.collectAllMetrics(),
                    "ikanos.mtls.certificate.expiry.seconds");

            assertNotNull(expiry);
            var point = expiry.getDoubleGaugeData().getPoints().stream()
                    .filter(p -> "partner".equals(
                            p.getAttributes().get(TelemetryBootstrap.ATTR_NAMESPACE)))
                    .findFirst().orElseThrow();
            double days = point.getValue() / 86_400;
            assertTrue(days > 9.9 && days <= 10, "about ten days left, got " + days);
        } finally {
            MtlsCertificates.unregister(owner);
        }
    }

    @Test
    void mtlsCertificateExpiryShouldStopOnceUnregistered() {
        Object owner = new Object();
        MtlsCertificates.register(owner, "gone", java.time.Instant.now());
        MtlsCertificates.unregister(owner);

        MetricData expiry = findMetric(metricReader.collectAllMetrics(),
                "ikanos.mtls.certificate.expiry.seconds");

        assertTrue(expiry == null || expiry.getDoubleGaugeData().getPoints().stream()
                .noneMatch(p -> "gone".equals(
                        p.getAttributes().get(TelemetryBootstrap.ATTR_NAMESPACE))));
    }

    private boolean hasMetric(Collection<MetricData> data, String name) {
        return data.stream().anyMatch(m -> m.getName().equals(name));
    }

    private MetricData findMetric(Collection<MetricData> data, String name) {
        return data.stream().filter(m -> m.getName().equals(name)).findFirst().orElse(null);
    }
}
