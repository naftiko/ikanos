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
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Status;
import org.restlet.representation.InputRepresentation;
import org.restlet.representation.StringRepresentation;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.data.LongPointData;
import io.opentelemetry.sdk.metrics.data.MetricData;
import io.opentelemetry.sdk.testing.exporter.InMemoryMetricReader;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;

/**
 * Unit tests of {@link OAuth2Retry} (#1218): one renewal and one retry after a {@code 401}, with a
 * token manager whose token endpoint hands out {@code tok-1}, {@code tok-2}… in turn.
 */
class OAuth2RetryTest {

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final InMemoryMetricReader metrics = InMemoryMetricReader.create();
    private final AtomicInteger tokenRequests = new AtomicInteger();
    private volatile boolean tokenEndpointFails;
    /** Interrupted by the second token request. */
    private volatile Thread cancelled;

    private final Restlet tokenEndpoint = new Restlet() {
        @Override
        public void handle(Request request, Response response) {
            int n = tokenRequests.incrementAndGet();
            if (n == 2 && cancelled != null) {
                cancelled.interrupt();
            }
            if (tokenEndpointFails) {
                response.setStatus(Status.SERVER_ERROR_SERVICE_UNAVAILABLE);
                return;
            }
            response.setEntity("{\"access_token\":\"tok-" + n + "\",\"token_type\":\"Bearer\","
                    + "\"expires_in\":3600}", MediaType.APPLICATION_JSON);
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

    /** The {@code ikanos.oauth2.token.retries_on_401} count for the {@code crm} namespace. */
    private long retries() {
        for (MetricData metric : metrics.collectAllMetrics()) {
            if (metric.getName().equals("ikanos.oauth2.token.retries_on_401")) {
                for (LongPointData point : metric.getLongSumData().getPoints()) {
                    if ("crm".equals(point.getAttributes().get(TelemetryBootstrap.ATTR_NAMESPACE))) {
                        return point.getValue();
                    }
                }
            }
        }
        return 0;
    }

    private OAuth2TokenManager tokens() {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("clientCredentials");
        spec.setTokenEndpoint("https://idp.example.com/token");
        spec.setClientId("crm");
        spec.setClientSecret("{{SECRET}}");
        return new OAuth2TokenManager("crm", spec, Map.of("SECRET", "s"), null, tokenEndpoint);
    }

    /** An API that accepts only {@code accepted}, recording the token of each request. */
    private static final class Api extends Restlet {
        final List<String> tokens = new ArrayList<>();
        final String accepted;
        Status refusal = Status.CLIENT_ERROR_UNAUTHORIZED;

        Api(String accepted) {
            this.accepted = accepted;
        }

        @Override
        public synchronized void handle(Request request, Response response) {
            String token = request.getChallengeResponse() == null ? null
                    : request.getChallengeResponse().getRawValue();
            tokens.add(token);
            if (accepted.equals(token)) {
                response.setStatus(Status.SUCCESS_OK);
                response.setEntity("ok", MediaType.TEXT_PLAIN);
            } else {
                response.setStatus(refusal);
                response.setEntity("refused", MediaType.TEXT_PLAIN);
            }
        }
    }

    private static Request request(OAuth2TokenManager tokens) {
        Request request = new Request(Method.POST, "https://api.example.com/items");
        request.setEntity(new StringRepresentation("{\"a\":1}", MediaType.APPLICATION_JSON));
        OAuth2Retry.attach(request, tokens.token(CallerKey.SERVICE));
        return request;
    }

    @Test
    void handleShouldRenewTheTokenAndRetryOnceAfterA401() throws Exception {
        OAuth2TokenManager tokens = tokens();
        Api api = new Api("tok-2");
        Request request = request(tokens);
        Response response = new Response(request);

        response = OAuth2Retry.handle(api, request, response, tokens);

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("ok", response.getEntity().getText());
        assertEquals(List.of("tok-1", "tok-2"), api.tokens);
        assertEquals(2, tokenRequests.get());
    }

    @Test
    void aCallCancelledDuringTheRenewalShouldNotBeSentAgain() {
        OAuth2TokenManager tokens = tokens();
        Api api = new Api("tok-2");
        Request request = request(tokens);
        cancelled = Thread.currentThread();

        assertThrows(TokenUnavailableException.class,
                () -> OAuth2Retry.handle(api, request, new Response(request), tokens));

        assertTrue(Thread.interrupted(), "the caller still learns it was cancelled");
        assertEquals(List.of("tok-1"), api.tokens);
        assertEquals("tok-2", tokens.token(CallerKey.SERVICE), "kept for the next call");
        assertEquals(2, tokenRequests.get());
    }

    @Test
    void aRetryShouldBeCountedWithTheNamespaceAndNothingElseShouldBe() {
        // A 401 that is retried
        OAuth2TokenManager tokens = tokens();
        Request request = request(tokens);
        OAuth2Retry.handle(new Api("tok-2"), request, new Response(request), tokens);
        assertEquals(1, retries());

        // A 403 is not retried, and nor is a body streamed from the caller
        OAuth2TokenManager other = tokens();
        Api forbidding = new Api("tok-2");
        forbidding.refusal = Status.CLIENT_ERROR_FORBIDDEN;
        Request forbidden = request(other);
        OAuth2Retry.handle(forbidding, forbidden, new Response(forbidden), other);
        Request streamed = request(other);
        streamed.setEntity(new InputRepresentation(new ByteArrayInputStream(new byte[] {1}),
                MediaType.APPLICATION_OCTET_STREAM));
        OAuth2Retry.handle(new Api("tok-2"), streamed, new Response(streamed), other);
        assertEquals(1, retries(), "Neither the 403 nor the streamed body counted");
    }

    @Test
    void aRefusedTokenShouldBeRenewedAtMostOnceEveryFewSeconds() {
        OAuth2TokenManager tokens = tokens();
        Api api = new Api("never");

        Request first = request(tokens);
        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED,
                OAuth2Retry.handle(api, first, new Response(first), tokens).getStatus());
        assertEquals(2, tokenRequests.get(), "The first refusal renews the token");

        // An upstream that refuses every token costs no more token requests for a while
        for (int i = 0; i < 5; i++) {
            Request again = request(tokens);
            assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED,
                    OAuth2Retry.handle(api, again, new Response(again), tokens).getStatus());
        }
        assertEquals(2, tokenRequests.get(), "No renewal inside the interval");
        assertEquals(1, retries());
        assertEquals(List.of("tok-1", "tok-2", "tok-2", "tok-2", "tok-2", "tok-2", "tok-2"),
                api.tokens, "The calls inside the interval are sent once");
    }

    @Test
    void theFilterShouldFillTheResponseItWasGivenWithTheRetry() throws Exception {
        OAuth2TokenManager tokens = tokens();
        Api api = new Api("tok-2");
        Request request = request(tokens);
        Response response = new Response(request);

        new OAuth2RetryFilter(api, tokens).handle(request, response);

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("ok", response.getEntity().getText());
        assertEquals(List.of("tok-1", "tok-2"), api.tokens);
        assertEquals(1, retries());
    }

    @Test
    void handleShouldAnswerASecond401AsIs() {
        OAuth2TokenManager tokens = tokens();
        Api api = new Api("never");
        Request request = request(tokens);
        Response response = new Response(request);

        response = OAuth2Retry.handle(api, request, response, tokens);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertEquals(List.of("tok-1", "tok-2"), api.tokens, "Retried once, not more");
    }

    @Test
    void handleShouldNotRetryA403() {
        OAuth2TokenManager tokens = tokens();
        Api api = new Api("tok-2");
        api.refusal = Status.CLIENT_ERROR_FORBIDDEN;
        Request request = request(tokens);
        Response response = new Response(request);

        response = OAuth2Retry.handle(api, request, response, tokens);

        assertEquals(Status.CLIENT_ERROR_FORBIDDEN, response.getStatus());
        assertEquals(1, api.tokens.size());
        assertEquals(1, tokenRequests.get());
    }

    @Test
    void handleShouldNotRetryARequestWhoseBodyIsAStream() {
        OAuth2TokenManager tokens = tokens();
        Api api = new Api("tok-2");
        Request request = request(tokens);
        request.setEntity(new InputRepresentation(new ByteArrayInputStream(new byte[] {1}),
                MediaType.APPLICATION_OCTET_STREAM));
        Response response = new Response(request);

        response = OAuth2Retry.handle(api, request, response, tokens);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertEquals(1, api.tokens.size());
    }

    @Test
    void handleShouldNotRetryWithoutATokenManagerOrABearerToken() {
        Api api = new Api("tok-2");
        Request request = new Request(Method.GET, "https://api.example.com/items");
        request.setChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "user", "pass"));

        OAuth2Retry.handle(api, request, new Response(request), null);
        OAuth2Retry.handle(api, request, new Response(request), tokens());

        assertEquals(2, api.tokens.size(), "Each call sent once");
        assertFalse(OAuth2Retry.canReplay(request));
    }

    @Test
    void concurrent401sShouldShareOneRenewal() throws Exception {
        OAuth2TokenManager tokens = tokens();
        Api api = new Api("tok-2");
        tokens.token(CallerKey.SERVICE);
        ExecutorService pool = Executors.newFixedThreadPool(8);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<Status>> statuses = new ArrayList<>();
            for (int i = 0; i < 8; i++) {
                statuses.add(pool.submit(() -> {
                    start.await();
                    Request request = request(tokens);
                    // Every call starts with tok-1 unless the renewal already happened
                    Response response = new Response(request);
                    response = OAuth2Retry.handle(api, request, response, tokens);
                    return response.getStatus();
                }));
            }
            start.countDown();
            for (Future<Status> status : statuses) {
                assertEquals(Status.SUCCESS_OK, status.get(5, TimeUnit.SECONDS));
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(2, tokenRequests.get(), "One renewal for every 401");
        assertTrue(api.tokens.contains("tok-1"));
    }

    @Test
    void handleShouldReleaseTheRefusedAnswerEvenWhenRenewalFails() {
        OAuth2TokenManager tokens = tokens();
        Request request = request(tokens);
        AtomicInteger released = new AtomicInteger();
        Restlet refusing = new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
                response.setEntity(new StringRepresentation("refused") {
                    @Override
                    public void release() {
                        released.incrementAndGet();
                        super.release();
                    }
                });
            }
        };
        // The token endpoint now fails, so the renewal throws
        tokenEndpointFails = true;

        org.junit.jupiter.api.Assertions.assertThrows(TokenUnavailableException.class,
                () -> OAuth2Retry.handle(refusing, request, new Response(request), tokens));

        assertEquals(1, released.get(), "The 401 body is released before renewing");
    }
}
