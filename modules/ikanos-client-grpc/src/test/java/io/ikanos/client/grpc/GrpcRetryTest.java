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
package io.ikanos.client.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import io.grpc.Status;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.FakeRetryTiming;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.grpc.GrpcClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/** Which gRPC calls are idempotent (#1523) and how a failed one is sent again (#384). */
@Timeout(value = 60, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GrpcRetryTest {

    private static final Map<String, Object> INPUT = Map.of("id", "42");

    private final FakeRetryTiming timing = new FakeRetryTiming();
    private OrdersFixture fixture;
    private GrpcConsumedAdapter adapter;
    private int port;
    private String scheme = "http";
    private String descriptorSet;

    @BeforeEach
    void setUp() throws Exception {
        // Under the working directory: contract files outside it are refused
        Path dir = Files.createDirectories(Path.of("target", "grpc-retry-contracts"));
        fixture = new OrdersFixture();
        descriptorSet = fixture.writeDescriptorSet(dir).toString().replace('\\', '/');
        port = fixture.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        fixture.stop();
    }

    private void start(String resiliency) throws Exception {
        adapter = new GrpcConsumedAdapter(null, (GrpcClientSpec) IkanosMappers.yaml().readValue("""
                type: grpc
                namespace: orders
                endpoint: "%s://localhost:%d"
                descriptorSet: "%s"
                service: test.orders.OrderService
                %s
                procedures:
                  get: { description: Reads., rpc: GetOrder, inputParameters: { id: { type: string } } }
                  get-once: { description: Reads., rpc: GetOrder, idempotent: false, inputParameters: { id: { type: string } } }
                  hold: { description: Repeatable., rpc: HoldOrder, inputParameters: { id: { type: string } } }
                  cancel: { description: Writes., rpc: CancelOrder, inputParameters: { id: { type: string } } }
                  cancel-again: { description: Writes., rpc: CancelOrder, idempotent: true, inputParameters: { id: { type: string } } }
                """.formatted(scheme, port, descriptorSet, resiliency), ClientSpec.class), Map.of());
        if (!resiliency.isEmpty()) {
            adapter.setRetryPolicy(timing.policy(3));
        }
        adapter.start();
    }

    private void start() throws Exception {
        start("resiliency: { retry: { maxAttempts: 3 } }");
    }

    private ConsumedResult call(String procedure) throws Exception {
        return adapter.prepare(procedure, INPUT).invoke();
    }

    @Test
    void theIdempotencyLevelShouldDecideUnlessTheProcedureDoes() throws Exception {
        start("");

        assertTrue(adapter.prepare("get", INPUT).idempotent());
        assertTrue(adapter.prepare("hold", INPUT).idempotent());
        assertFalse(adapter.prepare("cancel", INPUT).idempotent());
        assertFalse(adapter.prepare("get-once", INPUT).idempotent());
        assertTrue(adapter.prepare("cancel-again", INPUT).idempotent());
    }

    @ParameterizedTest
    @CsvSource({"UNAVAILABLE, 2", "RESOURCE_EXHAUSTED, 2", "DEADLINE_EXCEEDED, 2", "INTERNAL, 1",
        "UNKNOWN, 1", "ABORTED, 1", "NOT_FOUND, 1", "PERMISSION_DENIED, 1"})
    void onlyAStatusThatMayImproveShouldBeRetried(Status.Code code, int calls) throws Exception {
        start();
        fixture.failures.add(code.toStatus());

        assertEquals(calls == 2, call("get").isSuccessful());
        assertEquals(calls, fixture.received.get());
    }

    @Test
    void theLastStatusShouldReachTheCallerOnceAttemptsRunOut() throws Exception {
        start();
        fixture.failures.add(Status.UNAVAILABLE);
        fixture.failures.add(Status.UNAVAILABLE);
        fixture.failures.add(Status.RESOURCE_EXHAUSTED.withDescription("quota"));

        ConsumedResult result = call("get");

        assertEquals(429, result.status());
        assertEquals("quota", result.reason());
        assertEquals(3, fixture.received.get());
    }

    @ParameterizedTest
    @CsvSource({"cancel, 1", "get-once, 1", "cancel-again, 2"})
    void onlyAnIdempotentCallShouldBeSentTwice(String procedure, int calls) throws Exception {
        start();
        fixture.failures.add(Status.UNAVAILABLE);

        assertEquals(calls == 2, call(procedure).isSuccessful());
        assertEquals(calls, fixture.received.get());
    }

    @Test
    void aRefusedConnectionShouldBeTriedAsManyTimesAsDeclared() throws Exception {
        start();
        fixture.stop();

        assertFalse(call("get").isSuccessful());
        assertEquals(600, timing.slept(), "Two waits: 200 ms, then 400 ms");
    }

    @Test
    void withoutResiliencyACallShouldBeSentOnce() throws Exception {
        start("");
        fixture.failures.add(Status.UNAVAILABLE);

        assertEquals(503, call("get").status());
        assertEquals(1, fixture.received.get());
    }

    @Test
    void anAdapterStoppedDuringTheWaitShouldSendNothingMore() throws Exception {
        start();
        fixture.failures.add(Status.UNAVAILABLE);
        timing.onSleep(() -> {
            try {
                adapter.stop();
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });

        assertEquals(503, call("get").status());
        assertEquals(1, fixture.received.get());
    }

    @Test
    void aMessageOverTheLimitShouldNotBeRetried() throws Exception {
        start();

        assertEquals(429, adapter.prepare("get", Map.of("id", "big")).invoke().status());
        assertEquals(1, fixture.received.get());

        fixture.failures.add(Status.RESOURCE_EXHAUSTED.withDescription(
                "grpc: received message larger than max (700000 vs. 524288)"));
        assertEquals(429, call("get").status());
        assertEquals(2, fixture.received.get(), "Refused by a server written in Go");
    }

    @Test
    void retryAfterShouldBeTheShortestWaitAndEndTheCallPastTheLimit() throws Exception {
        start();
        fixture.retryAfter = "2";
        fixture.failures.add(Status.UNAVAILABLE);
        assertTrue(call("get").isSuccessful());
        assertEquals(2000, timing.slept());

        fixture.retryAfter = "31";
        fixture.failures.add(Status.UNAVAILABLE);
        assertEquals(503, call("get").status());
        assertEquals(3, fixture.received.get());
    }

    private static String stackTrace(Throwable failure) {
        java.io.StringWriter trace = new java.io.StringWriter();
        failure.printStackTrace(new java.io.PrintWriter(trace));
        return trace.toString();
    }

    @Test
    void anUntrustedCertificateShouldNotBeRetried(@TempDir Path tmp) throws Exception {
        fixture.stop();
        port = GrpcConsumedAdapterTest.startTls(fixture,
                GrpcConsumedAdapterTest.selfSignedStore(tmp, "dns:localhost"));
        scheme = "https";
        start();

        ConsumedResult result = call("get");

        assertFalse(result.isSuccessful());
        assertEquals(0, timing.slept(), () -> stackTrace(result.failureCause()));
    }
}
