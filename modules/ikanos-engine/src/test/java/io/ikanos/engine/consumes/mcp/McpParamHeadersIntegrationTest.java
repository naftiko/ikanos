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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.util.Series;
import org.restlet.data.Header;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * SEP-2243 {@code x-mcp-header} on the consumed MCP adapter, end to end over HTTP: a stub
 * upstream MCP server lists annotated tools and records the headers of each {@code tools/call};
 * a capability consumes it and re-exposes its tools over MCP. Restlet's MCP client mirrors the
 * arguments, leaves out a tool with an invalid annotation and lists the tools again on a
 * {@code HeaderMismatch}; this checks that Ikanos's calls get all three. Everything runs
 * in-process on a free port; no external network.
 */
class McpParamHeadersIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String TOOLS = """
            [{"name":"regional","inputSchema":{"type":"object","properties":{
               "region":{"type":"string","x-mcp-header":"Region"},
               "priority":{"type":"integer","x-mcp-header":"Priority"},
               "verbose":{"type":"boolean","x-mcp-header":"Verbose"},
               "label":{"type":"string","x-mcp-header":"Label"},
               "empty":{"type":"string","x-mcp-header":"EmptyVal"},
               "query":{"type":"string"}},
              "required":["region"]}},
             {"name":"broken","inputSchema":{"type":"object","properties":{
               "value":{"type":"string","x-mcp-header":"My Region"}},
              "required":["value"]}}]""";

    /** Upstream stub: lists {@link #TOOLS}, records each tools/call with its headers. */
    private final List<Map<String, String>> calls = new ArrayList<>();
    private final List<String> calledTools = new ArrayList<>();
    /** When set, a tools/call without {@code Mcp-Param-Region} is refused with HeaderMismatch. */
    private volatile boolean enforceHeaders;
    /**
     * Whether the listing annotates {@code region}; when not, the first refused call annotates it,
     * as an upstream whose tool gained an annotation since it was listed.
     */
    private volatile boolean regionAnnotated = true;
    private Component upstream;
    private Capability consumer;

    @AfterEach
    void tearDown() throws Exception {
        if (consumer != null) {
            consumer.stop();
        }
        if (upstream != null) {
            upstream.stop();
        }
    }

    private int startUpstream() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attach("/mcp", new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                try {
                    JsonNode rpc = JSON.readTree(request.getEntity().getText());
                    String method = rpc.path("method").asString();
                    String id = rpc.path("id").toString();
                    String result;
                    if ("server/discover".equals(method)) {
                        // The probe Restlet's MCP client sends when it starts
                        result = "{\"supportedVersions\":[\"2026-07-28\"],\"capabilities\":"
                                + "{\"tools\":{}},\"serverInfo\":{\"name\":\"up\",\"version\":"
                                + "\"1\"},\"resultType\":\"complete\",\"ttlMs\":0,"
                                + "\"cacheScope\":\"private\"}";
                    } else if ("tools/list".equals(method)) {
                        String tools = regionAnnotated ? TOOLS
                                : TOOLS.replace(",\"x-mcp-header\":\"Region\"", "");
                        result = "{\"resultType\":\"complete\",\"tools\":" + tools + "}";
                    } else if ("tools/call".equals(method)) {
                        Map<String, String> headers = new LinkedHashMap<>();
                        @SuppressWarnings("unchecked")
                        Series<Header> received = (Series<Header>) request.getHeaders();
                        for (Header header : received) {
                            if (header.getName().toLowerCase().startsWith("mcp-param-")) {
                                headers.put(header.getName().toLowerCase(), header.getValue());
                            }
                        }
                        synchronized (calls) {
                            calls.add(headers);
                            calledTools.add(rpc.path("params").path("name").asString());
                        }
                        if (enforceHeaders && !headers.containsKey("mcp-param-region")) {
                            regionAnnotated = true;
                            response.setStatus(Status.CLIENT_ERROR_BAD_REQUEST);
                            response.setEntity("{\"jsonrpc\":\"2.0\",\"id\":" + id
                                    + ",\"error\":{\"code\":-32020,\"message\":\"Header"
                                    + " mismatch: missing Mcp-Param-Region\"}}",
                                    MediaType.APPLICATION_JSON);
                            return;
                        }
                        result = "{\"resultType\":\"complete\",\"content\":[{\"type\":\"text\","
                                + "\"text\":\"{\\\"ok\\\":true}\"}]}";
                    } else {
                        result = "{}";
                    }
                    response.setEntity("{\"jsonrpc\":\"2.0\",\"id\":" + id + ",\"result\":"
                            + result + "}", MediaType.APPLICATION_JSON);
                } catch (Exception e) {
                    response.setStatus(Status.SERVER_ERROR_INTERNAL, e);
                }
            }
        });
        upstream.start();
        return port;
    }

    /** Consumes the upstream with the {@code regional} tool only. */
    private void startConsumer(String discovery) throws Exception {
        startConsumer(discovery, false);
    }

    /** Consumes the upstream, with its {@code broken} tool too when asked. */
    private void startConsumer(String discovery, boolean withBroken) throws Exception {
        int port = startUpstream();
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: upstream
                      description: Upstream with x-mcp-header annotations
                      endpoint: http://localhost:%d/mcp
                      discovery: %s
                      tools:
                        regional:
                          description: Annotated tool
                          inputParameters:
                            region: { type: string, description: Region, required: true }
                            priority: { type: integer, description: Priority }
                            verbose: { type: boolean, description: Verbose }
                            label: { type: string, description: Label }
                            empty: { type: string, description: Empty value }
                            query: { type: string, description: Not annotated }
                %s
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: 0
                      namespace: driver
                      tools:
                        regional:
                          description: Calls the annotated tool
                          inputParameters:
                            region: { type: string, description: Region, required: true }
                            priority: { type: integer, description: Priority }
                            verbose: { type: boolean, description: Verbose }
                            label: { type: string, description: Label }
                            empty: { type: string, description: Empty value }
                            query: { type: string, description: Not annotated }
                          call: upstream.regional
                          with:
                            region: driver.region
                            priority: driver.priority
                            verbose: driver.verbose
                            label: driver.label
                            empty: driver.empty
                            query: driver.query
                %s
                """.formatted(IKANOS, port, discovery, withBroken ? BROKEN_CONSUMED : "",
                withBroken ? BROKEN_EXPOSED : "");
        consumer = new Capability(YAML.readValue(yaml, IkanosSpec.class));
        consumer.start();
    }

    /** The consumed {@code broken} tool, indented under the consumed {@code tools}. */
    private static final String BROKEN_CONSUMED = """
                    broken:
                      description: Tool with an invalid annotation
                      inputParameters:
                        value: { type: string, description: Value, required: true }\
            """;

    /** The exposed tool that calls {@code broken}, indented under the exposed {@code tools}. */
    private static final String BROKEN_EXPOSED = """
                    broken:
                      description: Calls the tool with an invalid annotation
                      inputParameters:
                        value: { type: string, description: Value, required: true }
                      call: upstream.broken
                      with:
                        value: driver.value\
            """;

    private McpSchema.CallToolResult call(String tool, Map<String, Object> args) throws Exception {
        McpServerAdapter mcp = (McpServerAdapter) consumer.getServerAdapters().get(0);
        return mcp.getToolHandler().handleToolCall(tool, args);
    }

    @Test
    void toolsCallShouldCarryTheMcpParamHeadersOfTheAnnotatedArguments() throws Exception {
        startConsumer("verify");
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("region", "us-west1");
        args.put("priority", 42);
        args.put("verbose", false);
        args.put("label", "Hello, 世界");
        args.put("empty", "");
        args.put("query", "SELECT 1");

        McpSchema.CallToolResult result = call("regional", args);

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result.content()));
        Map<String, String> headers = calls.get(0);
        assertEquals("us-west1", headers.get("mcp-param-region"));
        assertEquals("42", headers.get("mcp-param-priority"));
        assertEquals("false", headers.get("mcp-param-verbose"));
        assertEquals("=?base64?SGVsbG8sIOS4lueVjA==?=", headers.get("mcp-param-label"));
        assertEquals("", headers.get("mcp-param-emptyval"), "An empty string is sent empty");
        assertFalse(headers.containsKey("mcp-param-query"), "Unannotated: not mirrored");
    }

    @Test
    void toolsCallShouldOmitTheHeaderOfAnAbsentArgument() throws Exception {
        startConsumer("verify");

        call("regional", Map.of("region", "eu-west-1"));

        assertEquals(Map.of("mcp-param-region", "eu-west-1"), calls.get(0));
    }

    @Test
    void aToolWithAnInvalidAnnotationShouldBeLeftOutWhileTheOthersStayUsable()
            throws Exception {
        startConsumer("off", true);

        McpSchema.CallToolResult broken = call("broken", Map.of("value", "x"));
        McpSchema.CallToolResult regional = call("regional", Map.of("region", "eu"));

        assertTrue(Boolean.TRUE.equals(broken.isError()), "The left-out tool fails");
        assertFalse(Boolean.TRUE.equals(regional.isError()), String.valueOf(regional.content()));
        assertEquals(List.of("regional"), calledTools, "The left-out tool is never called");
    }

    @Test
    void discoveryShouldFailNamingADeclaredToolLeftOutForItsAnnotation() throws Exception {
        IllegalStateException error =
                assertThrows(IllegalStateException.class, () -> startConsumer("verify", true));

        assertTrue(error.getMessage().contains("tool 'broken' not found upstream"),
                error.getMessage());
        assertTrue(error.getMessage().contains("x-mcp-header"), error.getMessage());
        assertTrue(calledTools.isEmpty(), "Nothing is called");
    }

    @Test
    void withDiscoveryOffTheFirstCallShouldAlreadyCarryTheHeaders() throws Exception {
        enforceHeaders = true;
        startConsumer("off");

        McpSchema.CallToolResult result = call("regional", Map.of("region", "eu"));

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result.content()));
        assertEquals(List.of(Map.of("mcp-param-region", "eu")), calls,
                "The client lists the tools before the first call");
    }

    @Test
    void aHeaderMismatchShouldListTheToolsAgainAndRetryWithTheHeaders() throws Exception {
        enforceHeaders = true;
        regionAnnotated = false;
        startConsumer("verify");

        McpSchema.CallToolResult result = call("regional", Map.of("region", "eu"));

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result.content()));
        assertEquals(2, calls.size(), "Refused once, then sent with the headers");
        assertNull(calls.get(0).get("mcp-param-region"));
        assertEquals("eu", calls.get(1).get("mcp-param-region"));
    }
}
