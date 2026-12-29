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
package io.ikanos.engine.exposes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Client;
import org.restlet.data.Protocol;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.spec.consumes.http.OAuth2IntrospectionSpec;

/**
 * Unit tests of {@link TokenIntrospection} against an in-process introspection endpoint: the
 * request it sends (RFC 7662 §2.1), how it reads the answer, and its cache.
 */
class TokenIntrospectionTest {

    private HttpServer server;
    private String endpoint;
    private Client client;
    private final AtomicLong now = new AtomicLong(1_000_000_000_000L);
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger status = new AtomicInteger(200);
    private final AtomicReference<String> answer = new AtomicReference<>();
    private final java.util.concurrent.atomic.AtomicBoolean chunked =
            new java.util.concurrent.atomic.AtomicBoolean();
    private final List<String> authorizations = new CopyOnWriteArrayList<>();
    private final List<String> forms = new CopyOnWriteArrayList<>();

    @BeforeEach
    void startServer() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/introspect", this::introspect);
        server.start();
        endpoint = "http://127.0.0.1:" + server.getAddress().getPort() + "/introspect";
        client = new Client(Protocol.HTTP);
        client.start();
    }

    @AfterEach
    void stopServer() throws Exception {
        client.stop();
        server.stop(0);
    }

    @Test
    void introspectShouldPostTheTokenWithBasicClientCredentials() {
        answer.set("{\"active\":true}");

        introspection("PT1M").introspect(endpoint, "opaque-token");

        String expected = "Basic " + Base64.getEncoder().encodeToString(
                "resource%40server:s%26cret".getBytes(StandardCharsets.UTF_8));
        assertEquals(expected, authorizations.get(0));
        assertEquals("token=opaque-token&token_type_hint=access_token",
                URLDecoder.decode(forms.get(0), StandardCharsets.UTF_8));
    }

    @Test
    void introspectShouldReturnTheMembersOfAnActiveAnswerAsClaims() throws Exception {
        answer.set("{\"active\":true,\"sub\":\"agent-42\",\"scope\":\"records.read\"}");

        TokenIntrospection.Answer result = introspection("PT1M").introspect(endpoint, "token");

        TokenIntrospection.Active active = assertInstanceOf(TokenIntrospection.Active.class, result);
        assertEquals("agent-42", active.claims().getSubject());
        assertEquals("records.read", active.claims().getStringClaim("scope"));
    }

    @Test
    void introspectShouldReturnInactiveWhenTheAnswerSaysSo() {
        answer.set("{\"active\":false}");

        assertInstanceOf(TokenIntrospection.Inactive.class,
                introspection("PT1M").introspect(endpoint, "token"));
    }

    @Test
    void introspectShouldReturnInactiveWhenTheAnswerCannotBeRead() {
        answer.set("<html>not json</html>");

        assertInstanceOf(TokenIntrospection.Inactive.class,
                introspection("PT1M").introspect(endpoint, "token"));
    }

    @Test
    void introspectShouldReturnInactiveWhenActiveIsNotABoolean() {
        answer.set("{\"active\":\"true\"}");

        assertInstanceOf(TokenIntrospection.Inactive.class,
                introspection("PT1M").introspect(endpoint, "token"));
    }

    @Test
    void introspectShouldReturnInactiveWhenTheAnswerIsTooLarge() {
        answer.set(tooLargeAnswer());

        assertInstanceOf(TokenIntrospection.Inactive.class,
                introspection("PT1M").introspect(endpoint, "token"));
    }

    @Test
    void introspectShouldReturnInactiveWhenAChunkedAnswerIsTooLarge() {
        chunked.set(true);
        answer.set(tooLargeAnswer());

        assertInstanceOf(TokenIntrospection.Inactive.class,
                introspection("PT1M").introspect(endpoint, "token"));
    }

    /** An active answer padded past the bound, which would be accepted if it were read whole. */
    private static String tooLargeAnswer() {
        return "{\"active\":true,\"pad\":\""
                + "x".repeat(TokenIntrospection.MAX_ANSWER_CHARS) + "\"}";
    }

    @Test
    void introspectShouldReturnUnavailableWhenTheEndpointAnswersAnError() {
        status.set(500);
        answer.set("{}");

        assertInstanceOf(TokenIntrospection.Unavailable.class,
                introspection("PT1M").introspect(endpoint, "token"));
    }

    @Test
    void introspectShouldReturnUnavailableWhenTheEndpointRejectsTheClient() {
        status.set(401);
        answer.set("{\"error\":\"invalid_client\"}");

        assertInstanceOf(TokenIntrospection.Unavailable.class,
                introspection("PT1M").introspect(endpoint, "token"));
    }

    @Test
    void introspectShouldReturnUnavailableWhenTheEndpointCannotBeReached() {
        server.stop(0);

        assertInstanceOf(TokenIntrospection.Unavailable.class,
                introspection("PT1M").introspect(endpoint, "token"));
    }

    @Test
    void introspectShouldReuseAnActiveAnswerWithinTheCacheTtl() {
        answer.set("{\"active\":true}");
        TokenIntrospection introspection = introspection("PT1M");

        introspection.introspect(endpoint, "token");
        now.addAndGet(59_000);
        introspection.introspect(endpoint, "token");

        assertEquals(1, calls.get());
    }

    @Test
    void introspectShouldAskAgainOnceTheCacheTtlHasPassed() {
        answer.set("{\"active\":true}");
        TokenIntrospection introspection = introspection("PT1M");

        introspection.introspect(endpoint, "token");
        now.addAndGet(60_000);
        introspection.introspect(endpoint, "token");

        assertEquals(2, calls.get());
    }

    @Test
    void introspectShouldNotCacheAnActiveAnswerPastTheTokenExpiry() {
        long exp = (now.get() + 10_000) / 1000;
        answer.set("{\"active\":true,\"exp\":" + exp + "}");
        TokenIntrospection introspection = introspection("PT1M");

        introspection.introspect(endpoint, "token");
        now.addAndGet(10_000);
        introspection.introspect(endpoint, "token");

        assertEquals(2, calls.get());
    }

    @Test
    void introspectShouldNotCacheAnInactiveAnswer() {
        answer.set("{\"active\":false}");
        TokenIntrospection introspection = introspection("PT1M");

        introspection.introspect(endpoint, "token");
        introspection.introspect(endpoint, "token");

        assertEquals(2, calls.get());
    }

    @Test
    void introspectShouldCacheNothingWithAZeroCacheTtl() {
        answer.set("{\"active\":true}");
        TokenIntrospection introspection = introspection("PT0S");

        introspection.introspect(endpoint, "token");
        introspection.introspect(endpoint, "token");

        assertEquals(2, calls.get());
        assertEquals(0, introspection.cachedTokens());
    }

    @Test
    void introspectShouldCacheEachTokenSeparately() {
        answer.set("{\"active\":true}");
        TokenIntrospection introspection = introspection("PT1M");

        introspection.introspect(endpoint, "token-a");
        introspection.introspect(endpoint, "token-b");

        assertEquals(2, calls.get());
    }

    @Test
    void introspectShouldBeUnavailableWithinItsTimeoutWhenTheEndpointNeverAnswers()
            throws Exception {
        try (SilentServer silent = new SilentServer()) {
            TokenIntrospection introspection = boundedIntrospection();
            try {
                long started = System.nanoTime();
                TokenIntrospection.Answer result =
                        introspection.introspect(silent.endpoint(), "token");
                long elapsedMs = (System.nanoTime() - started) / 1_000_000;

                assertInstanceOf(TokenIntrospection.Unavailable.class, result);
                // Within the 10 s idle timeout, with room for a loaded machine, and well before
                // the connector's 30 s default
                assertTrue(elapsedMs < 25_000, "waited " + elapsedMs + " ms");
            } finally {
                introspection.stop();
            }
        }
    }

    @Test
    void startShouldBuildTheClientAgainAfterStop() throws Exception {
        answer.set("{\"active\":true}");
        TokenIntrospection introspection = boundedIntrospection();
        try {
            assertInstanceOf(TokenIntrospection.Active.class,
                    introspection.introspect(endpoint, "first"));

            introspection.stop();
            introspection.start();

            assertInstanceOf(TokenIntrospection.Active.class,
                    introspection.introspect(endpoint, "second"));
        } finally {
            introspection.stop();
        }
    }

    @Test
    void newClientShouldCarryTheTimeouts() {
        Client bounded = TokenIntrospection.newClient();
        try {
            assertEquals(Long.toString(TokenIntrospection.CONNECT_TIMEOUT_MS),
                    bounded.getContext().getParameters().getFirstValue("connectTimeout"));
            assertEquals(Long.toString(TokenIntrospection.IDLE_TIMEOUT_MS),
                    bounded.getContext().getParameters().getFirstValue("idleTimeout"));
        } finally {
            try {
                bounded.stop();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        }
    }

    /** With the client the engine builds, its timeouts included. */
    private static TokenIntrospection boundedIntrospection() {
        OAuth2IntrospectionSpec spec = new OAuth2IntrospectionSpec();
        spec.setClientId("resource-server");
        spec.setClientSecret("{{CLIENT_SECRET}}");
        return new TokenIntrospection(spec, Map.of("CLIENT_SECRET", "s3cret"));
    }

    /** Accepts connections and reads them, but never answers. */
    static final class SilentServer implements AutoCloseable {

        private final java.net.ServerSocket socket;
        private final List<java.net.Socket> accepted = new CopyOnWriteArrayList<>();

        SilentServer() throws IOException {
            socket = new java.net.ServerSocket(0, 50,
                    java.net.InetAddress.getLoopbackAddress());
            Thread.ofVirtual().start(() -> {
                while (!socket.isClosed()) {
                    try {
                        accepted.add(socket.accept());
                    } catch (IOException e) {
                        return;
                    }
                }
            });
        }

        String endpoint() {
            return "http://127.0.0.1:" + socket.getLocalPort() + "/introspect";
        }

        @Override
        public void close() throws IOException {
            socket.close();
            for (java.net.Socket each : accepted) {
                each.close();
            }
        }
    }

    @Test
    void cacheKeyShouldNotHoldTheToken() {
        String key = TokenIntrospection.cacheKey("secret-token");

        assertFalse(key.contains("secret-token"));
        assertEquals(64, key.length());
    }

    @Test
    void readShouldTreatABlankAnswerAsInactive() {
        assertTrue(TokenIntrospection.read("") instanceof TokenIntrospection.Inactive);
    }

    private TokenIntrospection introspection(String cacheTtl) {
        OAuth2IntrospectionSpec spec = new OAuth2IntrospectionSpec();
        spec.setClientId("{{CLIENT_ID}}");
        spec.setClientSecret("{{CLIENT_SECRET}}");
        spec.setCacheTtl(cacheTtl);
        return new TokenIntrospection(spec,
                Map.of("CLIENT_ID", "resource@server", "CLIENT_SECRET", "s&cret"), client,
                now::get);
    }

    private void introspect(HttpExchange exchange) throws IOException {
        calls.incrementAndGet();
        authorizations.add(exchange.getRequestHeaders().getFirst("Authorization"));
        forms.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
        byte[] body = answer.get().getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        // 0 sends the answer chunked, with no length to check before reading
        exchange.sendResponseHeaders(status.get(), chunked.get() ? 0 : body.length);
        exchange.getResponseBody().write(body);
        exchange.close();
    }
}
