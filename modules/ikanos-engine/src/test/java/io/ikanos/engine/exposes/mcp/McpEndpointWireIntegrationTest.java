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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The protocol edge of the MCP endpoint over HTTP, as the 2026-07-28 Streamable HTTP transport
 * defines it: the statuses and JSON-RPC errors of malformed, mismatched or unknown requests, and
 * the answer to a legacy {@code initialize}. Restlet serves this edge, so these cases pin what a
 * Restlet upgrade must keep; they are the cases {@code McpServerResourceTest} checked on the
 * server Ikanos had before.
 */
class McpEndpointWireIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String CAPABILITY =
            "src/test/resources/mcp/mcp-untyped-input-capability.yaml";
    private static final String VERSION = ProtocolDispatcher.MCP_PROTOCOL_VERSION;
    private static final String META = "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
            + VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}";

    private static McpServerAdapter adapter;
    private static HttpClient client;

    @BeforeAll
    static void startServer() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                Files.readString(Path.of(CAPABILITY)), IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        serverSpec.setAddress("127.0.0.1");
        try (ServerSocket socket = new ServerSocket(0)) {
            serverSpec.setPort(socket.getLocalPort());
        }
        adapter = (McpServerAdapter) new Capability(spec).getServerAdapters().getFirst();
        adapter.start();
        client = HttpClient.newHttpClient();
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        if (client != null) {
            client.close();
        }
    }

    @Test
    void getShouldBeMethodNotAllowed() throws Exception {
        HttpResponse<String> response = send(request().GET());

        assertEquals(405, response.statusCode(), response.body());
    }

    @Test
    void deleteShouldBeMethodNotAllowed() throws Exception {
        HttpResponse<String> response = send(request().DELETE());

        assertEquals(405, response.statusCode(), response.body());
    }

    @Test
    void postWithAnEmptyBodyShouldGetAParseError() throws Exception {
        HttpResponse<String> response = post("", "tools/list", null);

        assertError(response, 400, -32700);
    }

    @Test
    void postWithMalformedJsonShouldGetAParseError() throws Exception {
        HttpResponse<String> response = post("{not json", "tools/list", null);

        assertError(response, 400, -32700);
    }

    @Test
    void postWithoutAnMcpMethodHeaderShouldGetHeaderMismatch() throws Exception {
        HttpResponse<String> response = post(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{" + META
                        + "}}", null, null);

        assertError(response, 400, -32020);
    }

    @Test
    void postWithAnMcpMethodHeaderOtherThanTheBodyShouldGetHeaderMismatch() throws Exception {
        HttpResponse<String> response = post(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{" + META
                        + "}}", "prompts/list", null);

        assertError(response, 400, -32020);
    }

    @Test
    void toolsCallWithoutAnMcpNameHeaderShouldGetHeaderMismatch() throws Exception {
        HttpResponse<String> response = post(helloCall(), "tools/call", null);

        assertError(response, 400, -32020);
    }

    @Test
    void toolsCallWithAnMcpNameHeaderOtherThanTheToolShouldGetHeaderMismatch() throws Exception {
        HttpResponse<String> response = post(helloCall(), "tools/call", "echo-owner");

        assertError(response, 400, -32020);
    }

    @Test
    void toolsCallWithMatchingHeadersShouldBeServed() throws Exception {
        HttpResponse<String> response = post(helloCall(), "tools/call", "hello");

        assertEquals(200, response.statusCode(), response.body());
        JsonNode text = JSON.readTree(response.body()).path("result").path("content").path(0)
                .path("text");
        assertEquals("Hello, Ada!", JSON.readTree(text.asString()).path("message").asString(),
                response.body());
    }

    @Test
    void postWithAJsonRpcVersionOtherThanTwoShouldGetInvalidRequest() throws Exception {
        HttpResponse<String> response = post(
                "{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"tools/list\",\"params\":{" + META
                        + "}}", "tools/list", null);

        assertEquals(-32600, JSON.readTree(response.body()).path("error").path("code").asInt(),
                response.statusCode() + " " + response.body());
    }

    /** Restlet answers an unknown method with 404, the status of a JSON-RPC method not found. */
    @Test
    void postOfAnUnknownMethodShouldGetMethodNotFound() throws Exception {
        HttpResponse<String> response = post(
                "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"unknown/method\",\"params\":{" + META
                        + "}}", "unknown/method", null);

        assertError(response, 404, -32601);
    }

    /**
     * A pre-2026-07-28 client opens with {@code initialize} and no MCP headers: Restlet's
     * stateless legacy edge answers it (#747), so such a client can still connect.
     */
    @Test
    void legacyInitializeShouldBeAnswered() throws Exception {
        HttpResponse<String> response = send(request()
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .POST(HttpRequest.BodyPublishers.ofString("""
                        {"jsonrpc":"2.0","id":0,"method":"initialize","params":{
                          "protocolVersion":"2025-11-25","capabilities":{},
                          "clientInfo":{"name":"legacy-client","version":"1.0.0"}}}
                        """)));

        assertEquals(200, response.statusCode(), response.body());
        JsonNode result = JSON.readTree(body(response)).path("result");
        assertEquals("2025-11-25", result.path("protocolVersion").asString(), response.body());
    }

    /** The JSON-RPC message of a response, also when it comes as one event of a stream. */
    private static String body(HttpResponse<String> response) {
        String text = response.body().strip();
        if (text.startsWith("{")) {
            return text;
        }
        for (String line : text.split("\n")) {
            if (line.startsWith("data:")) {
                return line.substring(5).strip();
            }
        }
        return text;
    }

    private static void assertError(HttpResponse<String> response, int status, int code)
            throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        JsonNode error = JSON.readTree(response.body()).path("error");
        assertEquals(code, error.path("code").asInt(), response.body());
        assertTrue(!error.path("message").asString().isBlank(), response.body());
    }

    private static String helloCall() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{"
                + "\"name\":\"hello\",\"arguments\":{\"name\":\"Ada\"}," + META + "}}";
    }

    private static HttpRequest.Builder request() {
        return HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                + adapter.getMcpServerSpec().getPort() + "/"));
    }

    private static HttpResponse<String> post(String body, String method, String name)
            throws Exception {
        HttpRequest.Builder request = request()
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", VERSION)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (method != null) {
            request.header("Mcp-Method", method);
        }
        if (name != null) {
            request.header("Mcp-Name", name);
        }
        return send(request);
    }

    private static HttpResponse<String> send(HttpRequest.Builder request) throws Exception {
        return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }
}
