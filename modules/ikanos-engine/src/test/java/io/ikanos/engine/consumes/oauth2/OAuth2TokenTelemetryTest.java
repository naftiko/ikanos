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
package io.ikanos.engine.consumes.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;

/**
 * Telemetry of the token requests of a consumed {@code oauth2} adapter (#260, acceptance
 * criterion 10): a client span per token request, and the {@code ikanos.oauth2.token.requests}
 * counter with {@code namespace}, {@code ikanos.oauth2.grant} and {@code ikanos.oauth2.outcome}.
 * Neither carries the token, the secret or the response body.
 */
class OAuth2TokenTelemetryTest {

    private static final String COUNTER = "ikanos.oauth2.token.requests";
    private static final String SECRET = "telemetry-secret";
    private static final String TOKEN = "telemetry-token";

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final InMemoryMetricReader metrics = InMemoryMetricReader.create();
    private volatile int status = 200;
    private final Restlet endpoint = new Restlet() {
        @Override
        public void handle(Request request, Response response) {
            response.setStatus(Status.valueOf(status));
            response.setEntity("{\"access_token\":\"" + TOKEN
                    + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}",
                    MediaType.APPLICATION_JSON);
        }
    };
    private final AtomicReference<Instant> now =
            new AtomicReference<>(Instant.parse("2026-11-28T12:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now.get();
        }
    };

    @BeforeEach
    void setUp() {
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(spans))
                .setMeterProvider(OtelTestFixtures.meterProvider(metrics))
                .build());
    }

    @AfterEach
    void tearDown() {
        TelemetryBootstrap.reset();
        spans.reset();
    }

    private OAuth2TokenManager manager() {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("clientCredentials");
        spec.setTokenEndpoint("https://login.example.com/token");
        spec.setClientId("{{CLIENT_ID}}");
        spec.setClientSecret("{{CLIENT_SECRET}}");
        spec.setClientAuthentication("clientSecretPost");
        return new OAuth2TokenManager("crm", spec,
                Map.of("CLIENT_ID", "crm-client", "CLIENT_SECRET", SECRET), null, endpoint, clock);
    }

    private long counter(String outcome) {
        for (MetricData metric : metrics.collectAllMetrics()) {
            if (metric.getName().equals(COUNTER)) {
                for (LongPointData point : metric.getLongSumData().getPoints()) {
                    if (outcome.equals(point.getAttributes()
                            .get(AttributeKey.stringKey("ikanos.oauth2.outcome")))) {
                        assertEquals("crm", point.getAttributes()
                                .get(AttributeKey.stringKey("namespace")));
                        assertEquals("clientCredentials", point.getAttributes()
                                .get(AttributeKey.stringKey("ikanos.oauth2.grant")));
                        return point.getValue();
                    }
                }
            }
        }
        return 0;
    }

    @Test
    void aTokenRequestShouldRecordAClientSpanAndCountAnOkOutcome() {
        manager().token(CallerKey.SERVICE);

        List<SpanData> finished = spans.getFinishedSpanItems();
        assertEquals(1, finished.size());
        SpanData span = finished.getFirst();
        assertEquals("http.client.POST", span.getName());
        assertEquals("crm", span.getAttributes().get(
                AttributeKey.stringKey(TelemetryBootstrap.ATTR_NAMESPACE)));
        assertEquals("clientCredentials",
                span.getAttributes().get(AttributeKey.stringKey("ikanos.oauth2.grant")));
        assertEquals(200L, span.getAttributes()
                .get(AttributeKey.longKey(TelemetryBootstrap.ATTR_HTTP_STATUS_CODE)));
        assertEquals(1, counter("ok"));
        assertFalse(span.toString().contains(TOKEN));
        assertFalse(span.toString().contains(SECRET));
    }

    @Test
    void aRefusedTokenRequestShouldCountAnErrorOutcome() {
        status = 401;
        OAuth2TokenManager manager = manager();

        assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));

        assertEquals(1, counter("error"));
        assertEquals(0, counter("ok"));
        assertEquals(1, spans.getFinishedSpanItems().size());
    }

    @Test
    void aCallServedTheValidTokenShouldNotCountBackoffButOneRefusedShould() {
        OAuth2TokenManager manager = manager();
        assertEquals(TOKEN, manager.token(CallerKey.SERVICE));
        status = 503;

        // Inside the refresh margin the renewal fails, then the backoff holds: the calls are
        // served the valid token, and none was refused
        now.set(Instant.parse("2026-11-28T12:59:10Z"));
        assertEquals(TOKEN, manager.token(CallerKey.SERVICE));
        assertEquals(TOKEN, manager.token(CallerKey.SERVICE));
        assertEquals(TOKEN, manager.token(CallerKey.SERVICE));
        assertEquals(0, counter("backoff"));
        assertEquals(1, counter("error"));

        // Once the token has expired, the first call asks again and fails, the next is refused
        now.set(Instant.parse("2026-11-28T13:00:10Z"));
        assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));
        assertThrows(TokenUnavailableException.class, () -> manager.token(CallerKey.SERVICE));
        assertEquals(1, counter("backoff"));
        assertEquals(2, counter("error"));
    }
}
