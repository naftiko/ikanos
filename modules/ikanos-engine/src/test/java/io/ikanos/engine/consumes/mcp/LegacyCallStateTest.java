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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.restlet.Request;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.ext.mcp.McpProtocol;
import com.nimbusds.jwt.JWTClaimsSet;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.engine.consumes.mcp.RestletUpstreamTransport.CallState;
import io.ikanos.engine.consumes.oauth2.LiveCaller;
import io.ikanos.engine.exposes.OAuth2AuthenticationRestlet;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.opentelemetry.context.Context;
import tools.jackson.databind.JsonNode;

/** A request to a legacy upstream carries the state of the call it belongs to. */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class LegacyCallStateTest {

    private static final String CALL = """
            {"jsonrpc":"2.0","id":"1","method":"tools/call","params":{"name":"act"}}""";
    private static final String INITIALIZE = """
            {"jsonrpc":"2.0","id":"1","method":"initialize","params":{}}""";
    private static final String REPLY = """
            {"jsonrpc":"2.0","id":"1","error":{"code":-32601,"message":"Method not found"}}""";

    private final RestletUpstreamTransport transport = new RestletUpstreamTransport(null, "old",
            "http://localhost/mcp", new BearerAuthenticationSpec("{{token}}"),
            Map.of("token", "start"), null,
            java.time.Duration.ofSeconds(5), McpProtocol.VERSION);

    private static CallState state(String token) {
        return new CallState(Map.of("token", token), true, null, Context.root());
    }

    /** Customizes a request with {@code body}, and returns the token it gets, or {@code null}. */
    private String customize(String body) {
        return customize(transport, body);
    }

    private static String customize(RestletUpstreamTransport transport, String body) {
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.setEntity(body, MediaType.APPLICATION_JSON);
        transport.customizeLegacy(request);
        return request.getChallengeResponse() == null ? null
                : request.getChallengeResponse().getRawValue();
    }

    /**
     * What {@code body} gets when a first call asks for it on a new thread, as Restlet does, which
     * customizes it only once that call has ended and the next one is in progress.
     */
    private String customizedAfterItsCall(String body) throws Exception {
        CountDownLatch next = new CountDownLatch(1);
        FutureTask<String> request = new FutureTask<>(() -> {
            next.await();
            return customize(body);
        });
        transport.legacy(state("first"), () -> Thread.startVirtualThread(request));
        return transport.legacy(state("second"), () -> {
            next.countDown();
            try {
                return request.get(30, TimeUnit.SECONDS);
            } catch (ExecutionException e) {
                throw (RuntimeException) e.getCause();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
    }

    @Test
    void requestShouldCarryTheStateOfItsCall() {
        String token = transport.legacy(state("first"), () -> {
            FutureTask<String> request = new FutureTask<>(() -> customize(CALL));
            Thread.startVirtualThread(request);
            try {
                return request.get(30, TimeUnit.SECONDS);
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals("first", token);
    }

    @Test
    void replyShouldKeepTheStateOfItsCallWhenSentDuringTheNextOne() throws Exception {
        assertEquals("first", customizedAfterItsCall(REPLY));
    }

    @Test
    void handshakeShouldKeepTheStateOfItsCallWhenSentDuringTheNextOne() throws Exception {
        assertEquals("first", customizedAfterItsCall(INITIALIZE));
    }

    @Test
    void threadThatOutlivesItsCallShouldNotKeepTheState() throws Exception {
        RestletUpstreamTransport brief = new RestletUpstreamTransport(null, "old",
                "http://localhost/mcp", new BearerAuthenticationSpec("{{token}}"),
                Map.of("token", "start"), null, java.time.Duration.ofMillis(200),
                McpProtocol.VERSION);
        CountDownLatch read = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        FutureTask<List<String>> tokens = new FutureTask<>(() -> {
            List<String> seen = new java.util.ArrayList<>();
            try {
                seen.add(customize(brief, INITIALIZE));
            } finally {
                read.countDown();
            }
            ended.await();
            while (!"start".equals(seen.getLast())) {
                Thread.sleep(20);
                seen.add(customize(brief, INITIALIZE));
            }
            return seen;
        });
        brief.legacy(state("first"), () -> {
            Thread.ofPlatform().daemon().start(tokens);
            try {
                return read.await(30, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                throw new IllegalStateException(e);
            }
        });
        ended.countDown();

        List<String> seen = tokens.get(30, TimeUnit.SECONDS);

        assertEquals(Set.of("first", "start"), Set.copyOf(seen));
    }

    @Test
    void requestShouldNotBeSentWhenItsCallHasEnded() {
        RuntimeException refused = assertThrows(RuntimeException.class,
                () -> customizedAfterItsCall(CALL));

        assertEquals("The request was not sent: no call in progress asks for it",
                refused.getMessage());
    }

    @Test
    void requestShouldNotBeSentWhenNoCallAsksForIt() {
        assertThrows(RuntimeException.class, () -> customize(CALL));
    }

    @Test
    void handshakeShouldCarryTheStartCredentialOutsideACall() {
        assertEquals("start", customize(INITIALIZE));

        transport.legacy(state("first"), () -> null);

        assertEquals("start", customize(INITIALIZE), "the calling thread keeps no state");
    }

    @Test
    void stateShouldLeaveOutACallerWhoseTokenIsNotExchanged() {
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE,
                new JWTClaimsSet.Builder().issuer("https://idp.example").subject("alice").build());
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_TOKEN_ATTRIBUTE,
                "alice-token");

        CallState state = LiveCaller.runAs(LiveCaller.of(request), () -> {
            assertNotNull(LiveCaller.current());
            return transport.stateOf(Map.of("token", "first"), true);
        });

        assertNull(state.caller());
        assertEquals("first", transport.legacy(state, () -> customize(CALL)));
    }

    @Test
    void callShouldGoOnceWithItsStateWhenItComesDuringANewHandshake() throws Exception {
        List<String> seen = new CopyOnWriteArrayList<>();
        AtomicInteger handshakes = new AtomicInteger();
        CountDownLatch renewed = new CountDownLatch(1);
        HttpServer upstream = HttpServer.create(
                new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        upstream.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        upstream.createContext("/mcp", exchange -> answer(exchange, seen, handshakes, renewed));
        upstream.start();
        McpClientAdapter adapter = new McpClientAdapter(null,
                (McpClientSpec) IkanosMappers.yaml().readValue("""
                        type: mcp
                        namespace: old
                        endpoint: http://localhost:%d/mcp
                        protocolVersion: legacy
                        authentication: { type: bearer, token: "{{token}}" }
                        discovery: off
                        tools:
                          act:
                            description: Acts
                            inputParameters:
                              token: { type: string, description: Token }
                        """.formatted(upstream.getAddress().getPort()), ClientSpec.class));
        adapter.start();
        try {
            // Its session has expired: the call fails, and Restlet sends a new handshake
            assertThrows(Exception.class, () -> call(adapter, "first"));

            FutureTask<Object> second = new FutureTask<>(() -> call(adapter, "second"));
            Thread caller = Thread.ofPlatform().start(second);
            while (!awaitsTheUpstream(caller) && !second.isDone()) {
                Thread.sleep(5);
            }
            renewed.countDown();
            second.get(30, TimeUnit.SECONDS);
        } finally {
            renewed.countDown();
            adapter.stop();
            upstream.stop(0);
        }

        assertEquals(2, handshakes.get());
        assertEquals(List.of("Bearer first", "Bearer second"), seen);
    }

    private static Object call(McpClientAdapter adapter, String token) throws Exception {
        return adapter.prepare("act", Map.of("token", token)).invoke();
    }

    /** Whether {@code caller} has asked for its call and waits for the result. */
    private static boolean awaitsTheUpstream(Thread caller) {
        return caller.getState() == Thread.State.TIMED_WAITING
                && Arrays.stream(caller.getStackTrace())
                        .anyMatch(frame -> frame.getClassName().startsWith("reactor.core."));
    }

    /**
     * A legacy server whose first session has expired by the first {@code tools/call}, and whose
     * second handshake is answered when {@code renewed} says so.
     */
    private static void answer(HttpExchange exchange, List<String> seen, AtomicInteger handshakes,
            CountDownLatch renewed) throws java.io.IOException {
        try (exchange) {
            JsonNode rpc = IkanosMappers.json().readTree(exchange.getRequestBody().readAllBytes());
            String result;
            switch (rpc.path("method").asString("")) {
                case "initialize" -> {
                    int handshake = handshakes.incrementAndGet();
                    if (handshake == 2) {
                        renewed.await();
                    }
                    exchange.getResponseHeaders().set("Mcp-Session-Id", "session-" + handshake);
                    result = """
                            {"protocolVersion":"2025-11-25","capabilities":{"tools":{}},\
                            "serverInfo":{"name":"old","version":"1"}}""";
                }
                case "tools/call" -> {
                    seen.add(exchange.getRequestHeaders().getFirst("Authorization"));
                    if ("session-1".equals(
                            exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    result = "{\"content\":[],\"structuredContent\":{\"ok\":true}}";
                }
                default -> {
                    exchange.sendResponseHeaders(202, -1);
                    return;
                }
            }
            byte[] body = ("{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ",\"result\":" + result
                    + "}").getBytes(java.nio.charset.StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
