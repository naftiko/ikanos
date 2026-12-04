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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.model.McpRequestContext;
import io.ikanos.engine.exposes.mcp.search.ToolSearchMode;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Integration tests for MCP Apps (SEP-1865) support on an exposed MCP server: a capability is
 * loaded end-to-end and the {@code _meta.ui} emissions are asserted on the JSON-RPC wire through
 * {@link ProtocolDispatcher}. No upstream is called.
 */
class McpAppsIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final String VIEW_URI = "ui://weather/forecast/index.html";
    private static final String VIEW_HTML = "<!doctype html><html><body>forecast</body></html>";
    /** The capabilities of a host that renders MCP Apps views, as it declares them per request. */
    private static final String UI_CLIENT = "{\"extensions\":{\"io.modelcontextprotocol/ui\":"
            + "{\"mimeTypes\":[\"text/html;profile=mcp-app\"]}}}";

    private final ObjectMapper yamlMapper = IkanosMappers.yaml();
    private final ObjectMapper jsonMapper = IkanosMappers.json();

    @TempDir
    Path tempDir;

    private String viewLocation;

    @BeforeEach
    void writeView() throws Exception {
        Path dir = tempDir.resolve("forecast");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("index.html"), VIEW_HTML);
        viewLocation = dir.toUri().toString();
    }

    // ── server/discover ──────────────────────────────────────────────────────────────────────────

    @Test
    void serverDiscoverShouldAdvertiseUiExtensionWhenToolDeclaresUi() throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode capabilities = dispatch(adapter, "server/discover", "{}")
                .path("result").path("capabilities");

        assertTrue(capabilities.path("extensions").has(McpAppsMetadata.EXTENSION_ID),
                "extensions.io.modelcontextprotocol/ui should be advertised: " + capabilities);
        assertTrue(capabilities.has("resources"));
    }

    @Test
    void serverDiscoverShouldNotAdvertiseExtensionsWhenNoToolDeclaresUi() throws Exception {
        McpServerAdapter adapter = load(plainCapability());

        JsonNode capabilities = dispatch(adapter, "server/discover", "{}")
                .path("result").path("capabilities");

        assertFalse(capabilities.has("extensions"), "No extensions expected: " + capabilities);
    }

    // ── tools/list ───────────────────────────────────────────────────────────────────────────────

    @Test
    void toolsListShouldEmitMetaUiResourceUriAndVisibility() throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode tools = dispatch(adapter, "tools/list", "{}", UI_CLIENT)
                .path("result").path("tools");

        JsonNode getForecast = toolNamed(tools, "get-forecast");
        assertEquals(VIEW_URI, getForecast.path("_meta").path("ui").path("resourceUri").asString());
        assertTrue(getForecast.path("_meta").path("ui").path("visibility").isMissingNode(),
                "Unauthored visibility must not be emitted");

        JsonNode refresh = toolNamed(tools, "refresh-forecast");
        assertEquals("app", refresh.path("_meta").path("ui").path("visibility").get(0).asString());
    }

    @Test
    void toolsListShouldLeaveOutAppOnlyToolsWhenTheClientRendersNoViews() throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode tools = dispatch(adapter, "tools/list", "{}").path("result").path("tools");

        assertEquals(1, tools.size(), "Only the model-visible tool is listed: " + tools);
        assertEquals("get-forecast", tools.get(0).path("name").asString());
    }

    @Test
    void toolsListShouldLeaveOutAppOnlyToolsWhenTheClientViewTypesLackMcpApp() throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode tools = dispatch(adapter, "tools/list", "{}",
                "{\"extensions\":{\"io.modelcontextprotocol/ui\":{\"mimeTypes\":[\"text/html\"]}}}")
                .path("result").path("tools");

        assertEquals(1, tools.size(), "Only the model-visible tool is listed: " + tools);
    }

    // ── tools/call ───────────────────────────────────────────────────────────────────────────────

    @Test
    void toolsCallShouldRunAnAppOnlyToolForAClientThatDeclaresNoViews() throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode result = dispatch(adapter, "tools/call",
                "{\"name\":\"refresh-forecast\",\"arguments\":{}}").path("result");

        assertFalse(result.isMissingNode(), "The server cannot tell an app from another caller");
        assertFalse(result.path("isError").asBoolean(), "The call succeeds: " + result);
    }

    @Test
    void toolsCallShouldRunAnAppOnlyToolWhenTheClientRendersViews() throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode result = dispatch(adapter, "tools/call",
                "{\"name\":\"refresh-forecast\",\"arguments\":{}}", UI_CLIENT).path("result");

        assertFalse(result.isMissingNode(), "The view's call is answered");
        assertFalse(result.path("isError").asBoolean(), "The view's call succeeds: " + result);
    }

    // ── deferred mode and cache scope ────────────────────────────────────────────────────────────

    @Test
    void deferredToolsListShouldPinTheAppOnlyToolOnlyForAClientThatRendersViews()
            throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode withViews = names(dispatchDeferred(adapter, UI_CLIENT).path("result").path("tools"));
        JsonNode withoutViews = names(dispatchDeferred(adapter, null).path("result").path("tools"));

        assertTrue(withViews.toString().contains("refresh-forecast"),
                "A pinned app-only tool is listed for a client that renders views: " + withViews);
        assertFalse(withoutViews.toString().contains("refresh-forecast"),
                "and left out for any other client: " + withoutViews);
        assertTrue(withoutViews.toString().contains("search-tools"),
                "The meta-tools are never filtered: " + withoutViews);
    }

    @Test
    void toolsListShouldBePrivateWhateverTheAdapterDeclaresWhenItHasAnAppOnlyTool()
            throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI)
                .replace("namespace: \"weather\"",
                        "namespace: \"weather\"\n      cacheScope: public"));

        for (String clientCapabilities : new String[] {null, UI_CLIENT}) {
            JsonNode result = dispatch(adapter, "tools/list", "{}", clientCapabilities)
                    .path("result");

            assertEquals("private", result.path("cacheScope").asString(),
                    "A list that depends on the client is never shared: " + result);
        }
    }

    @Test
    void toolsListShouldKeepTheAdapterCacheScopeWhenNoToolIsAppOnly() throws Exception {
        McpServerAdapter adapter = load(plainCapability().replace("namespace: \"plain\"",
                "namespace: \"plain\"\n      cacheScope: public"));

        assertEquals("public", dispatch(adapter, "tools/list", "{}")
                .path("result").path("cacheScope").asString());
    }

    @Test
    void toolsCallShouldRunAModelVisibleUiToolForAClientThatRendersNoViews() throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode result = dispatch(adapter, "tools/call",
                "{\"name\":\"get-forecast\",\"arguments\":{}}").path("result");

        assertFalse(result.isMissingNode(), "A tool the model may call keeps working");
        assertFalse(result.path("isError").asBoolean(), "The call succeeds: " + result);
    }

    @Test
    void toolsListShouldOmitMetaWhenToolDeclaresNoUi() throws Exception {
        McpServerAdapter adapter = load(plainCapability());

        JsonNode tools = dispatch(adapter, "tools/list", "{}").path("result").path("tools");

        assertTrue(tools.get(0).path("_meta").isMissingNode());
    }

    // ── resources/list and resources/read ────────────────────────────────────────────────────────

    @Test
    void resourcesListShouldEmitMetaUiOnExpandedViewEntry() throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode resources = dispatch(adapter, "resources/list", "{}")
                .path("result").path("resources");

        assertEquals(1, resources.size());
        JsonNode entry = resources.get(0);
        assertEquals(VIEW_URI, entry.path("uri").asString());
        assertEquals("text/html;profile=mcp-app", entry.path("mimeType").asString());
        assertTrue(entry.path("_meta").path("ui").path("prefersBorder").asBoolean());
        assertTrue(entry.path("_meta").path("ui").path("permissions").path("clipboardWrite")
                .isObject(), "Requested permission is an empty-object presence flag");
    }

    @Test
    void resourcesReadShouldServeHtmlAsTextWithMetaUi() throws Exception {
        McpServerAdapter adapter = load(appsCapability("text/html;profile=mcp-app", VIEW_URI));

        JsonNode content = dispatch(adapter, "resources/read",
                "{\"uri\":\"" + VIEW_URI + "\"}").path("result").path("contents").get(0);

        assertEquals(VIEW_HTML, content.path("text").asString());
        assertTrue(content.path("blob").isMissingNode());
        assertEquals("text/html;profile=mcp-app", content.path("mimeType").asString());
        assertTrue(content.path("_meta").path("ui").path("prefersBorder").asBoolean());
    }

    // ── load-time validation ─────────────────────────────────────────────────────────────────────

    @Test
    void capabilityLoadShouldFailWhenViewIsNotDeclared() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> load(appsCapability("text/html;profile=mcp-app",
                        "ui://weather/forecast/typo.html")));
        assertTrue(error.getMessage().contains("ui://weather/forecast/typo.html"));
    }

    @Test
    void capabilityLoadShouldFailWhenViewMimeTypeIsPlainHtml() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> load(appsCapability("text/html", VIEW_URI)));
        assertTrue(error.getMessage().contains("text/html;profile=mcp-app"));
    }

    // ── helpers ──────────────────────────────────────────────────────────────────────────────────

    private String appsCapability(String mimeType, String resourceUri) {
        return """
                ikanos: "%s"
                info:
                  title: "MCP Apps"
                  description: "MCP Apps integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "localhost"
                      port: 0
                      namespace: "weather"
                      resources:
                        forecast-view:
                          title: "Forecast view"
                          description: "Interactive forecast chart."
                          uri: "ui://weather/forecast"
                          location: "%s"
                          mimeType: "%s"
                          meta:
                            ui:
                              prefersBorder: true
                              permissions:
                                clipboardWrite: true
                      tools:
                        get-forecast:
                          description: "Seven-day forecast."
                          meta:
                            ui:
                              resourceUri: "%s"
                          outputParameters:
                            - type: "string"
                              value: "sunny"
                        refresh-forecast:
                          description: "Re-fetch the forecast shown in the view."
                          meta:
                            ui:
                              resourceUri: "%s"
                              visibility: ["app"]
                          outputParameters:
                            - type: "string"
                              value: "sunny"
                  consumes: []
                """.formatted(IKANOS, viewLocation, mimeType, resourceUri, resourceUri);
    }

    private static String plainCapability() {
        return """
                ikanos: "%s"
                info:
                  title: "Plain MCP"
                  description: "No MCP Apps"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "localhost"
                      port: 0
                      namespace: "plain"
                      tools:
                        ping:
                          description: "Ping."
                          outputParameters:
                            - type: "string"
                              value: "pong"
                  consumes: []
                """.formatted(IKANOS);
    }

    private McpServerAdapter load(String yaml) throws Exception {
        IkanosSpec spec = yamlMapper.readValue(yaml, IkanosSpec.class);
        return (McpServerAdapter) new Capability(spec).getServerAdapters().get(0);
    }

    private ObjectNode dispatch(McpServerAdapter adapter, String method, String paramsJson)
            throws Exception {
        return dispatch(adapter, method, paramsJson, null);
    }

    /** Dispatches a request whose client declares {@code clientCapabilities}, when not null. */
    private ObjectNode dispatch(McpServerAdapter adapter, String method, String paramsJson,
            String clientCapabilities) throws Exception {
        ObjectNode request = jsonMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", method);
        ObjectNode params = (ObjectNode) jsonMapper.readTree(paramsJson);
        ObjectNode meta = params.putObject("_meta");
        meta.putIfAbsent("io.modelcontextprotocol/clientCapabilities", meta.objectNode());
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        if (clientCapabilities != null) {
            meta.set("io.modelcontextprotocol/clientCapabilities",
                    jsonMapper.readTree(clientCapabilities));
        }
        request.set("params", params);
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody();
    }

    /** Dispatches {@code tools/list} in deferred tool search mode. */
    private ObjectNode dispatchDeferred(McpServerAdapter adapter, String clientCapabilities)
            throws Exception {
        ObjectNode request = jsonMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/list");
        ObjectNode meta = request.putObject("params").putObject("_meta");
        meta.putIfAbsent("io.modelcontextprotocol/clientCapabilities", meta.objectNode());
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        if (clientCapabilities != null) {
            meta.set("io.modelcontextprotocol/clientCapabilities",
                    jsonMapper.readTree(clientCapabilities));
        }
        return new ProtocolDispatcher(adapter)
                .dispatch(request, new McpRequestContext(Set.of(), ToolSearchMode.DEFERRED))
                .responseBody();
    }

    private JsonNode names(JsonNode tools) {
        ArrayNode names = jsonMapper.createArrayNode();
        tools.forEach(tool -> names.add(tool.path("name").asString()));
        return names;
    }

    private static JsonNode toolNamed(JsonNode tools, String name) {
        for (JsonNode tool : tools) {
            if (name.equals(tool.path("name").asString())) {
                return tool;
            }
        }
        throw new AssertionError("Tool not found: " + name + " in " + tools);
    }
}
