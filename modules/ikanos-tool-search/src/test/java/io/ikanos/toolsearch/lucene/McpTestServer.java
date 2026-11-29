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
package io.ikanos.toolsearch.lucene;

import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Starts the MCP adapter of a fixture on a free local port, with this module on the classpath,
 * and sends it 2026-07-28 JSON-RPC requests over HTTP. Close it to stop the adapter.
 */
final class McpTestServer implements AutoCloseable {

    static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private final McpServerAdapter adapter;
    private final String baseUrl;
    private final HttpClient http = HttpClient.newHttpClient();
    private int nextId = 1;

    private McpTestServer(McpServerAdapter adapter, String baseUrl) {
        this.adapter = adapter;
        this.baseUrl = baseUrl;
    }

    static McpTestServer start(String fixture) throws Exception {
        return start(YAML.readValue(new File(fixture), IkanosSpec.class));
    }

    static McpTestServer start(IkanosSpec spec) throws Exception {
        return start(spec, false);
    }

    /** As {@link #start(String)}, on the Restlet MCP server when {@code onRestlet} (#838). */
    static McpTestServer start(String fixture, boolean onRestlet) throws Exception {
        return start(YAML.readValue(new File(fixture), IkanosSpec.class), onRestlet);
    }

    static McpTestServer start(IkanosSpec spec, boolean onRestlet) throws Exception {
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().stream()
                .filter(McpServerSpec.class::isInstance).findFirst().orElseThrow();
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        serverSpec.setPort(port);
        serverSpec.setAddress("127.0.0.1");
        McpServerAdapter adapter = adapterOf(new Capability(spec), onRestlet);
        adapter.start();
        return new McpTestServer(adapter, "http://127.0.0.1:" + port + "/");
    }

    /** The MCP adapter of a capability, built on the Restlet MCP server or the default one. */
    static McpServerAdapter adapterOf(Capability capability, boolean onRestlet) {
        // The property is read when the adapter is built, so it is set only around that
        String previous = System.getProperty(McpServerAdapter.SERVER_PROPERTY);
        try {
            if (onRestlet) {
                System.setProperty(McpServerAdapter.SERVER_PROPERTY,
                        McpServerAdapter.RESTLET_SERVER);
            } else {
                System.clearProperty(McpServerAdapter.SERVER_PROPERTY);
            }
            return adapterOf(capability);
        } finally {
            if (previous == null) {
                System.clearProperty(McpServerAdapter.SERVER_PROPERTY);
            } else {
                System.setProperty(McpServerAdapter.SERVER_PROPERTY, previous);
            }
        }
    }

    static McpServerAdapter adapterOf(Capability capability) {
        return (McpServerAdapter) capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).findFirst().orElseThrow();
    }

    McpServerAdapter adapter() {
        return adapter;
    }

    /** Sends tools/list and returns the whole HTTP response. */
    HttpResponse<String> listTools(String query) throws Exception {
        return send(query, "tools/list", null, JSON.createObjectNode());
    }

    /** Sends tools/call and returns its JSON-RPC {@code result}. */
    JsonNode callTool(String query, String name, ObjectNode arguments) throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", arguments);
        HttpResponse<String> response = send(query, "tools/call", name, params);
        return JSON.readTree(response.body()).path("result");
    }

    /** Sends tools/call and returns its whole JSON-RPC response, an error included. */
    JsonNode callToolResponse(String query, String name, ObjectNode arguments) throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", name);
        params.set("arguments", arguments);
        return JSON.readTree(send(query, "tools/call", name, params).body());
    }

    /** Returns the tools of a tools/list result. */
    static JsonNode tools(HttpResponse<String> response) throws Exception {
        return JSON.readTree(response.body()).path("result").path("tools");
    }

    private HttpResponse<String> send(String query, String method, String name,
            ObjectNode params) throws Exception {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        // Every 2026-07-28 request names its client capabilities, which the Restlet MCP server
        // requires
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", nextId++);
        body.put("method", method);
        body.set("params", params);

        HttpRequest.Builder request = HttpRequest.newBuilder(
                URI.create(query == null ? baseUrl : baseUrl + "?" + query))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", method);
        if (name != null) {
            request.header("Mcp-Name", name);
        }
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Override
    public void close() throws Exception {
        http.close();
        adapter.stop();
    }
}
