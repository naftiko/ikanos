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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.*;
import io.ikanos.Capability;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.VersionHelper;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Non-regression tests for issue #548: during a {@code tools/call} MCP request processed by
 * {@link ProtocolDispatcher}, the Logback MDC must contain non-empty {@code trace_id} and
 * {@code span_id} keys for log-trace correlation to work.
 *
 * <p>The underlying cause: {@link TelemetryBootstrap#populateMdc} was never invoked within the
 * SERVER span scope, so {@code %X{trace_id}} / {@code %X{span_id}} stayed empty. The
 * {@code OpenTelemetryAppender} in the runtime {@code logback.xml} (now owned by {@code ikanos-cli}, #801) only forwards log events to the OTel
 * pipeline — it does not populate MDC keys for pattern interpolation. As a result, both fields
 * were always empty regardless of whether a span existed.</p>
 *
 * <p>Both transports (Streamable HTTP and stdio) run a request through {@link
 * ProtocolDispatcher#traced}, which owns the SERVER span scope and the MDC, so the MDC is
 * observed there, from the work it runs inside the scope. One test also sends a request over HTTP
 * to prove the transport runs it through that scope.</p>
 */
class ObservabilityMcpHttpLayerTest {

    private static final String SCHEMA_VERSION = VersionHelper.getSchemaVersion();

    private final InMemorySpanExporter exporter = InMemorySpanExporter.create();

    @BeforeEach
    void setUp() {
        OpenTelemetrySdk sdk = OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(exporter))
                .setPropagators(OtelTestFixtures.w3cPropagators())
                .build();
        TelemetryBootstrap.init(sdk);
    }

    @AfterEach
    void tearDown() {
        TelemetryBootstrap.reset();
        exporter.reset();
        MDC.clear();
    }

    // ─── helpers ──────────────────────────────────────────────────────────────

    private Capability capabilityFromYaml(String yaml) throws Exception {
        ObjectMapper mapper = IkanosMappers.lenientYaml();
        IkanosSpec spec = mapper.readValue(yaml, IkanosSpec.class);
        return new Capability(spec);
    }

    private static String weatherCapabilityYaml() {
        return """
                ikanos: "%s"
                info:
                  title: "weather-capability"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "localhost"
                      port: 0
                      namespace: "weather"
                      tools:
                        - name: "get-forecast"
                          description: "Returns the weather forecast for a location"
                          ref: "forecast.get-forecast"
                          inputParameters:
                            - name: "location"
                              type: "string"
                              description: "City name"
                              required: true
                  aggregates:
                    - namespace: "forecast"
                      flows:
                        - name: "get-forecast"
                          inputParameters:
                            - name: "location"
                              type: "string"
                          outputParameters:
                            - name: "summary"
                              type: "string"
                              value: "Sunny"
                  consumes: []
                """.formatted(SCHEMA_VERSION);
    }

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();

    private static String toolsCallBody(String toolName) {
        return """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",\
                "params":{"name":"%s","arguments":{"location":"Paris"},\
                "_meta":{"io.modelcontextprotocol/protocolVersion":"%s",\n                "io.modelcontextprotocol/clientCapabilities":{}}}}"""
                .formatted(toolName, ProtocolDispatcher.MCP_PROTOCOL_VERSION);
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    // ─── tests ────────────────────────────────────────────────────────────────

    /**
     * Regression test for issue #548.
     *
     * <p>During the execution of a {@code tools/call} request, the OTel span context must be
     * bridged into the Logback MDC so that {@code %X{trace_id}} and {@code %X{span_id}} are
     * non-empty in log lines. If {@link TelemetryBootstrap#populateMdc} is not called within the
     * span scope, these values are always empty.</p>
     */
    @Test
    void mcpToolsCallShouldPopulateMdcTraceIdAndSpanIdDuringExecution() throws Exception {
        Capability capability = capabilityFromYaml(weatherCapabilityYaml());
        McpServerAdapter adapter = (McpServerAdapter) capability.getServerAdapters().get(0);
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(adapter);

        // The work runs inside the SERVER span scope opened by traced(): capture the MDC there.
        AtomicReference<String> capturedTraceId = new AtomicReference<>();
        AtomicReference<String> capturedSpanId = new AtomicReference<>();

        dispatcher.traced(JSON.readTree(toolsCallBody("get-forecast")), null, context -> {
            capturedTraceId.set(MDC.get(TelemetryBootstrap.MDC_TRACE_ID));
            capturedSpanId.set(MDC.get(TelemetryBootstrap.MDC_SPAN_ID));
            return null;
        }, e -> null);

        assertNotNull(capturedTraceId.get(),
                "MDC trace_id must be non-null inside the span scope (issue #548: "
                + "populateMdc() not called within the span scope)");
        assertFalse(capturedTraceId.get().isBlank(),
                "MDC trace_id must not be blank inside the span scope — was: '"
                + capturedTraceId.get() + "'");

        assertNotNull(capturedSpanId.get(),
                "MDC span_id must be non-null inside the span scope (issue #548)");
        assertFalse(capturedSpanId.get().isBlank(),
                "MDC span_id must not be blank inside the span scope — was: '"
                + capturedSpanId.get() + "'");
    }

    /**
     * The MDC must be cleared after the request completes so that subsequent unrelated log lines
     * from the same thread do not carry a stale traceId.
     */
    @Test
    void mcpToolsCallShouldClearMdcAfterRequestCompletes() throws Exception {
        Capability capability = capabilityFromYaml(weatherCapabilityYaml());
        McpServerAdapter adapter = (McpServerAdapter) capability.getServerAdapters().get(0);
        ProtocolDispatcher dispatcher = new ProtocolDispatcher(adapter);

        dispatcher.traced(JSON.readTree(toolsCallBody("get-forecast")), null, context -> null,
                e -> null);

        // After the span scope exits, the OTel Logback bridge must have cleared the MDC keys
        String traceIdAfter = MDC.get(TelemetryBootstrap.MDC_TRACE_ID);
        String spanIdAfter = MDC.get(TelemetryBootstrap.MDC_SPAN_ID);

        assertTrue(traceIdAfter == null || traceIdAfter.isBlank(),
                "MDC trace_id must be blank after span scope ends — was: '" + traceIdAfter + "'");
        assertTrue(spanIdAfter == null || spanIdAfter.isBlank(),
                "MDC span_id must be blank after span scope ends — was: '" + spanIdAfter + "'");
    }

    /** The HTTP transport runs a {@code tools/call} within a SERVER span of the dispatcher. */
    @Test
    void mcpToolsCallOverHttpShouldRunWithinTheServerSpan() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(weatherCapabilityYaml(),
                IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        serverSpec.setAddress("127.0.0.1");
        serverSpec.setPort(findFreePort());
        McpServerAdapter adapter =
                (McpServerAdapter) new Capability(spec).getServerAdapters().get(0);
        adapter.start();
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> response = client.send(HttpRequest.newBuilder(URI.create(
                    "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/"))
                    .POST(HttpRequest.BodyPublishers.ofString(toolsCallBody("get-forecast")))
                    .header("Content-Type", "application/json")
                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                    .header("Mcp-Method", "tools/call")
                    .header("Mcp-Name", "get-forecast")
                    .build(), HttpResponse.BodyHandlers.ofString());

            assertEquals(200, response.statusCode(), response.body());
            JsonNode body = JSON.readTree(response.body());
            assertEquals(1, body.path("id").asInt(), response.body());
        } finally {
            adapter.stop();
        }

        List<SpanData> spans = exporter.getFinishedSpanItems();
        SpanData serverSpan = spans.stream().filter(s -> s.getName().equals("mcp.request"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing mcp.request span: " + spans));
        assertEquals(SpanKind.SERVER, serverSpan.getKind());
    }
}
