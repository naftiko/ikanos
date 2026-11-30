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

import static io.ikanos.engine.observability.OtelTestFixtures.stringAttribute;
import static org.junit.jupiter.api.Assertions.*;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.VersionHelper;
import io.opentelemetry.api.trace.SpanKind;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.MDC;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Integration tests verifying that the stdio MCP transport (the adapter over pipes, see {@link
 * McpStdioSession}) produces the same OTel span hierarchy as the Streamable HTTP transport,
 * including W3C trace context extraction from {@code params._meta} — the only carrier available on
 * stdio, which has no HTTP headers (see {@link
 * io.ikanos.engine.observability.McpMetaTraceContextBridge}).
 *
 * <p>Mirrors {@link ObservabilityMcpHttpLayerTest} and {@link
 * io.ikanos.engine.exposes.rest.ObservabilityRestIntegrationTest} (traceparent extraction) for
 * the stdio transport. The MDC is asserted in {@link ObservabilityMcpHttpLayerTest}, on the code
 * both transports share.</p>
 */
class ObservabilityMcpStdioIntegrationTest {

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

    private static String weatherStdioCapabilityYaml() {
        return """
                ikanos: "%s"
                info:
                  title: "weather-stdio-capability"
                capability:
                  exposes:
                    - type: "mcp"
                      transport: "stdio"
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

    private static String toolsCallRequest(String toolName, String metaExtra) {
        return """
                {"jsonrpc":"2.0","id":1,"method":"tools/call",\
                "params":{"name":"%s","arguments":{"location":"Paris"},\
                "_meta":{"io.modelcontextprotocol/protocolVersion":"%s","io.modelcontextprotocol/clientCapabilities":{}%s}}}
                """.formatted(toolName, ProtocolDispatcher.MCP_PROTOCOL_VERSION, metaExtra).strip();
    }

    /** Serves the capability's stdio adapter over pipes and returns the response to the line. */
    private JsonNode runStdio(Capability capability, String requestLine) throws Exception {
        McpServerAdapter adapter = (McpServerAdapter) capability.getServerAdapters().getFirst();
        try (McpStdioSession session = new McpStdioSession(adapter)) {
            session.send(requestLine);
            return session.next();
        }
    }

    // ─── tests ────────────────────────────────────────────────────────────────

    @Test
    void stdioToolsCallShouldProduceServerSpanWithCorrectAttributes() throws Exception {
        Capability capability = capabilityFromYaml(weatherStdioCapabilityYaml());

        JsonNode response = runStdio(capability, toolsCallRequest("get-forecast", ""));

        assertEquals(1, response.path("id").asInt());

        List<SpanData> spans = exporter.getFinishedSpanItems();
        SpanData serverSpan = spans.stream()
                .filter(s -> s.getName().equals("mcp.request"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing mcp.request span: " + spans));

        assertEquals(SpanKind.SERVER, serverSpan.getKind());
        assertEquals("mcp",
                stringAttribute(serverSpan.getAttributes(), TelemetryBootstrap.ATTR_ADAPTER_TYPE));
        assertEquals("tools/call",
                stringAttribute(serverSpan.getAttributes(), TelemetryBootstrap.ATTR_OPERATION_ID));
        assertEquals("weather-stdio-capability",
                stringAttribute(serverSpan.getAttributes(), TelemetryBootstrap.ATTR_CAPABILITY));
    }

    @Test
    void stdioToolsCallShouldExtractInboundMetaTraceparent() throws Exception {
        Capability capability = capabilityFromYaml(weatherStdioCapabilityYaml());

        // stdio has no HTTP headers — params._meta is the only carrier for trace context.
        String traceparent = "00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01";
        String metaExtra = ",\"traceparent\":\"" + traceparent + "\"";

        runStdio(capability, toolsCallRequest("get-forecast", metaExtra));

        List<SpanData> spans = exporter.getFinishedSpanItems();
        SpanData serverSpan = spans.stream()
                .filter(s -> s.getName().equals("mcp.request"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("Missing mcp.request span: " + spans));

        assertEquals("4bf92f3577b34da6a3ce929d0e0e4736", serverSpan.getTraceId(),
                "Server span should continue the trace carried in params._meta.traceparent");
        assertEquals("00f067aa0ba902b7", serverSpan.getParentSpanId(),
                "Server span parent should be the inbound _meta-carried span");
    }
}
