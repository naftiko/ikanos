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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.io.File;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.data.Method;
import io.ikanos.Capability;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.metrics.SdkMeterProvider;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;
import io.opentelemetry.sdk.trace.data.SpanData;
import tools.jackson.databind.ObjectMapper;

/** The tool search variant on every MCP server span, which shows the fleet mix and its cost. */
class ToolSearchVariantSpanTest {

    private static final String CATALOG = "src/test/resources/mcp/mcp-tool-catalog-capability.yaml";
    private static final ObjectMapper JSON = IkanosMappers.json();

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private McpServerAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(spans))
                .setMeterProvider(SdkMeterProvider.builder().build())
                .build());
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(new File(CATALOG), IkanosSpec.class);
        adapter = (McpServerAdapter) new Capability(spec).getServerAdapters().getFirst();
    }

    @AfterEach
    void tearDown() {
        TelemetryBootstrap.reset();
        spans.reset();
    }

    @Test
    void tracedShouldPutTheVariantOnTheServerSpan() throws Exception {
        new ProtocolDispatcher(adapter).traced(JSON.readTree("""
                {"jsonrpc":"2.0","id":1,"method":"tools/list","params":{"_meta":{
                  "io.modelcontextprotocol/protocolVersion":"%s"}}}
                """.formatted(ProtocolDispatcher.MCP_PROTOCOL_VERSION)),
                new Request(Method.POST, "http://localhost/mcp?tags=incidents"),
                context -> null, e -> null);

        SpanData server = spans.getFinishedSpanItems().stream()
                .filter(span -> span.getAttributes()
                        .get(TelemetryBootstrap.ATTR_TOOL_SEARCH_VARIANT) != null)
                .findFirst().orElseThrow();
        assertEquals("listed",
                server.getAttributes().get(TelemetryBootstrap.ATTR_TOOL_SEARCH_VARIANT));
    }
}
