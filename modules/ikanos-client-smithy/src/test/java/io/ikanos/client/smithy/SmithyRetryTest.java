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
package io.ikanos.client.smithy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.FakeRetryTiming;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.smithy.SmithyClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/** Which Smithy calls are idempotent (#1523) and how a failed one is sent again (#384). */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class SmithyRetryTest {

    /** Closes the connection without an answer. */
    private static final int DROP = 0;

    private final FakeRetryTiming timing = new FakeRetryTiming();
    /** The statuses the next requests are answered with. */
    private final Queue<Integer> failures = new ConcurrentLinkedQueue<>();
    private final AtomicInteger received = new AtomicInteger();
    private volatile String retryAfter;
    private volatile String failureBody = "";
    private volatile String body = """
            {"done":true}""";
    private HttpServer upstream;
    private SmithyConsumedAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        upstream.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        upstream.createContext("/", exchange -> {
            try (exchange) {
                exchange.getRequestBody().readAllBytes();
                received.incrementAndGet();
                Integer failure = failures.poll();
                if (failure != null && failure == DROP) {
                    return;
                }
                if (failure != null && retryAfter != null) {
                    exchange.getResponseHeaders().set("Retry-After", retryAfter);
                }
                byte[] bytes = (failure != null ? failureBody : body)
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(failure != null ? failure : 200,
                        bytes.length == 0 ? -1 : bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        upstream.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        upstream.stop(0);
    }

    private void start(String resiliency) throws Exception {
        adapter = new SmithyConsumedAdapter(null, (SmithyClientSpec) IkanosMappers.yaml().readValue("""
                type: smithy
                namespace: retry
                baseUri: "http://localhost:%d"
                model: ./target/test-classes/retry.smithy
                service: "example.retry#Retry"
                %s
                operations:
                  read: { description: Reads., operation: Read }
                  replace: { description: Repeatable., operation: Replace }
                  append: { description: Writes., operation: Append }
                  append-again: { description: Writes., operation: Append, idempotent: true }
                  create:
                    description: Creates once per token.
                    operation: Create
                    inputParameters:
                      token: { type: string, description: Token., wireName: clientToken }
                """.formatted(upstream.getAddress().getPort(), resiliency), ClientSpec.class),
                Map.of());
        if (!resiliency.isEmpty()) {
            adapter.setRetryPolicy(timing.policy(3));
        }
        adapter.start();
    }

    private void start() throws Exception {
        start("resiliency: { retry: { maxAttempts: 3 } }");
    }

    private ConsumedResult call(String operation) throws Exception {
        return adapter.prepare(operation, Map.of()).invoke();
    }

    @ParameterizedTest
    @CsvSource({"429, 2", "502, 2", "503, 2", "504, 2", "0, 2", "400, 1", "403, 1", "500, 1"})
    void onlyAnAnswerThatMayImproveShouldBeRetried(int status, int calls) throws Exception {
        start();
        failures.add(status);

        assertEquals(calls == 2, call("read").isSuccessful());
        assertEquals(calls, received.get());
    }

    @Test
    void theLastAnswerShouldReachTheCallerOnceAttemptsRunOut() throws Exception {
        start();
        failures.addAll(java.util.List.of(503, DROP, 504, 503));

        assertEquals(504, call("read").status());
        assertEquals(3, received.get());
    }

    @Test
    void retryAfterShouldBeTheShortestWaitAndEndTheCallPastTheLimit() throws Exception {
        start();
        retryAfter = "2";
        failures.add(429);
        assertEquals(200, call("read").status());
        assertEquals(2000, timing.slept());

        retryAfter = "31";
        failures.add(503);
        assertEquals(503, call("read").status());
        assertEquals(3, received.get());
    }

    @Test
    void aRefusedConnectionShouldBeTriedAsManyTimesAsDeclared() throws Exception {
        start();
        upstream.stop(0);

        assertTrue(call("read").noResponseReceived());
        assertEquals(600, timing.slept(), "Two waits: 200 ms, then 400 ms");
    }

    @Test
    void withoutResiliencyACallShouldBeSentOnce() throws Exception {
        start("");
        failures.add(503);

        assertEquals(503, call("read").status());
        assertEquals(1, received.get());
    }

    @Test
    void theTraitsShouldDecideUnlessTheOperationDoes() throws Exception {
        start("");

        assertTrue(adapter.prepare("read", Map.of()).idempotent());
        assertTrue(adapter.prepare("replace", Map.of()).idempotent());
        assertFalse(adapter.prepare("append", Map.of()).idempotent());
        assertTrue(adapter.prepare("append-again", Map.of()).idempotent());
    }

    /** Left out, each send could carry a token of its own, and create twice. */
    @Test
    void anIdempotencyTokenShouldBeFilledForTheCallToBeIdempotent() throws Exception {
        start();
        assertFalse(adapter.prepare("create", Map.of()).idempotent());
        assertTrue(adapter.prepare("create", Map.of("token", "t-1")).idempotent());

        failures.add(503);
        assertEquals(503, call("create").status());
        assertEquals(1, received.get());
    }

    @ParameterizedTest
    @CsvSource({"append, 1", "replace, 2", "append-again, 2"})
    void onlyAnIdempotentCallShouldBeSentTwice(String operation, int calls) throws Exception {
        start();
        failures.add(503);

        assertEquals(calls == 2, call(operation).isSuccessful());
        assertEquals(calls, received.get());
    }

    @Test
    void aModeledErrorShouldFollowTheStatusOfItsAnswer() throws Exception {
        start();
        failureBody = "{\"__type\":\"Busy\",\"message\":\"busy\"}";
        failures.add(503);

        assertEquals(200, call("read").status());
        assertEquals(2, received.get());
    }

    @Test
    void anAdapterStoppedDuringTheWaitShouldSendNothingMore() throws Exception {
        start();
        failures.add(503);
        timing.onSleep(() -> {
            try {
                adapter.stop();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals(503, call("read").status());
        assertEquals(1, received.get());
    }

    @ParameterizedTest
    @ValueSource(strings = {"<html>proxy</html>", "{\"done\":", "{\"done\":\"soon\"}"})
    void aSuccessThatCannotBeReadShouldNotBeRetried(String unreadable) throws Exception {
        start();
        body = unreadable;

        assertFalse(call("read").isSuccessful());
        assertEquals(1, received.get());
    }
}
