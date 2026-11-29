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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.File;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Unit tests for the Restlet-based MCP Streamable HTTP transport (protocol revision
 * {@code 2026-07-28}).
 *
 * <p>Validates POST dispatch, GET/DELETE rejection (protocol-level sessions and the GET stream
 * endpoint were removed in this revision), empty body handling, malformed JSON handling, and the
 * new mandatory request-metadata headers ({@code MCP-Protocol-Version}, {@code Mcp-Method},
 * {@code Mcp-Name}) through actual HTTP calls.</p>
 */
class McpServerResourceTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String LEGACY_INITIALIZE = """
            {"jsonrpc":"2.0","id":0,"method":"initialize","params":{
              "protocolVersion":"2025-11-25","capabilities":{},
              "clientInfo":{"name":"legacy-client","version":"1.0.0"}}}
            """;

    @Test
    void getShouldReturn405WithNotSupportedMessage() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(405, response.statusCode());
                assertEquals("GET not supported", response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void deleteShouldReturn405RegardlessOfSessionHeader() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> withoutHeader = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .method("DELETE", HttpRequest.BodyPublishers.noBody())
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(405, withoutHeader.statusCode());

                HttpResponse<String> withStaleSessionHeader = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .method("DELETE", HttpRequest.BodyPublishers.noBody())
                                .header("Mcp-Session-Id", "some-legacy-session-id")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(405, withStaleSessionHeader.statusCode(),
                        "A stale Mcp-Session-Id header from a pre-2026-07-28 client must be ignored");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void postWithEmptyBodyShouldReturnParseError() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(""))
                                .header("Content-Type", "application/json")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(400, response.statusCode());
                JsonNode body = JSON.readTree(response.body());
                assertEquals(-32700, body.path("error").path("code").asInt());
                assertTrue(body.path("error").path("message").asString().contains("empty body"));
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void postWithMalformedJsonShouldReturnParseError() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString("{"))
                                .header("Content-Type", "application/json")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(400, response.statusCode());
                JsonNode body = JSON.readTree(response.body());
                assertEquals(-32700, body.path("error").path("code").asInt());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void postShouldReturnMethodNotFoundForUnknownRpcMethod() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"unknown/method\"}"))
                                .header("Content-Type", "application/json")
                                .header("Mcp-Method", "unknown/method")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(404, response.statusCode());
                JsonNode body = JSON.readTree(response.body());
                assertEquals(-32601, body.path("error").path("code").asInt());
                assertFalse(body.path("error").path("message").asString().isBlank());
            } finally {
                adapter.stop();
            }
        }
    }

    /**
     * The first request a pre-2026-07-28 client sends, in the three shapes reported in #732. The
     * MCP Inspector in its default "legacy" mode sends no MCP headers; passing a modern
     * Mcp-Method header to such a client still sends an initialize body.
     */
    static Stream<Arguments> legacyInitializeHeaders() {
        return Stream.of(
                Arguments.of("no MCP headers", new String[] {
                        "Content-Type", "application/json",
                        "Accept", "application/json, text/event-stream"}),
                Arguments.of("Mcp-Method: initialize", new String[] {
                        "Content-Type", "application/json",
                        "Mcp-Method", "initialize"}),
                Arguments.of("mismatched Mcp-Method: tools/list", new String[] {
                        "Content-Type", "application/json",
                        "Mcp-Method", "tools/list"}));
    }

    @ParameterizedTest(name = "legacy initialize with {0}")
    @MethodSource("legacyInitializeHeaders")
    void postShouldAnswerLegacyInitializeWithoutSession(String scenario,
            String[] headers) throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(LEGACY_INITIALIZE))
                                .headers(headers)
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertLegacyInitializeAnswered(scenario, response);
            } finally {
                adapter.stop();
            }
        }
    }

    @ParameterizedTest(name = "legacy tools/call with MCP-Protocol-Version {0}")
    @ValueSource(strings = {"2025-06-18", "2025-11-25"})
    void postShouldServeALegacyRequestRecognizedByItsProtocolVersionHeader(String version)
            throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            try {
                HttpResponse<String> response = postLegacy(client, baseUrlFor(adapter), version,
                        "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\","
                                + "\"params\":{\"name\":\"query-database\",\"arguments\":{}}}");

                assertEquals(200, response.statusCode(),
                        "#747: no Mcp-Method or Mcp-Name is needed, got: " + response.body());
                JsonNode body = JSON.readTree(response.body());
                assertTrue(body.path("error").isMissingNode(), response.body());
                assertTrue(body.path("result").path("content").isArray(), response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void postShouldAcceptTheLegacyInitializedNotification() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrlFor(adapter)))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/initialized\"}"))
                                .header("Content-Type", "application/json")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(202, response.statusCode(),
                        "#747: the handshake's notification needs no header, got: " + response.body());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void postShouldNameTheServedVersionsForAnUnservedProtocolVersionHeader() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            try {
                HttpResponse<String> response = postLegacy(client, baseUrlFor(adapter),
                        "2025-03-26", "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/list\"}");

                assertEquals(400, response.statusCode());
                String message = JSON.readTree(response.body()).path("error").path("message")
                        .asString();
                assertTrue(message.contains("'2025-03-26'") && message.contains("2025-11-25")
                        && message.contains(ProtocolDispatcher.MCP_PROTOCOL_VERSION),
                        "#747: name the versions served, not a missing header, got: " + message);
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void postShouldReturnHeaderMismatchWhenMcpMethodHeaderIsMissing() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"2.0\",\"id\":9,\"method\":\"tools/list\",\"params\":{}}"))
                                .header("Content-Type", "application/json")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(400, response.statusCode());
                JsonNode body = JSON.readTree(response.body());
                assertEquals(-32020, body.path("error").path("code").asInt());
                assertTrue(body.path("error").path("message").asString().contains("Mcp-Method"));
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void postShouldReturnInvalidRequestForBadJsonRpcVersion() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"1.0\",\"id\":1,\"method\":\"tools/list\","
                                                + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                                                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"}}}"))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "tools/list")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(400, response.statusCode());
                JsonNode body = JSON.readTree(response.body());
                assertEquals(-32600, body.path("error").path("code").asInt());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void postShouldReturn202WithoutBodyWhenMessageHasNoId() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"2.0\",\"method\":\"notifications/cancelled\","
                                                + "\"params\":{\"requestId\":1,\"_meta\":{"
                                                + "\"io.modelcontextprotocol/protocolVersion\":\""
                                                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"}}}"))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "notifications/cancelled")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(202, response.statusCode(), "#949: MCP 2026-07-28 answers a"
                        + " notification with 202 Accepted, but got " + response.body());
                assertTrue(response.body().isEmpty(),
                        "#949: a notification gets no JSON-RPC response");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void serverDiscoverShouldSucceedWithValidHeaders() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\","
                                                + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                                                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"}}}"))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(200, response.statusCode());
                assertFalse(response.headers().firstValue("Mcp-Session-Id").isPresent(),
                        "This revision no longer mints session IDs");

                JsonNode body = JSON.readTree(response.body());
                assertEquals("2.0", body.path("jsonrpc").asString());
                assertEquals(1, body.path("id").asInt());

                JsonNode supportedVersions = body.path("result").path("supportedVersions");
                assertTrue(supportedVersions.isArray() && !supportedVersions.isEmpty());
                assertEquals(ProtocolDispatcher.MCP_PROTOCOL_VERSION, supportedVersions.get(0).asString());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void toolsCallShouldSucceedWithValidHeaders() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                                                + "\"params\":{\"name\":\"query-database\",\"arguments\":{},"
                                                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                                                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"}}}"))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "tools/call")
                                .header("Mcp-Name", "=?base64?cXVlcnktZGF0YWJhc2U=?=")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(200, response.statusCode());
                JsonNode body = JSON.readTree(response.body());
                assertNotNull(body.path("result"));
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void toolsCallShouldReturnHeaderMismatchWhenMcpNameHeaderDoesNotMatchBody() throws Exception {
        McpServerAdapter adapter = startAdapterOnFreePort();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(
                                        "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                                                + "\"params\":{\"name\":\"query-database\",\"arguments\":{},"
                                                + "\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                                                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"}}}"))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "tools/call")
                                .header("Mcp-Name", "does-not-match")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(400, response.statusCode());
                JsonNode body = JSON.readTree(response.body());
                assertEquals(-32020, body.path("error").path("code").asInt());
            } finally {
                adapter.stop();
            }
        }
    }

    private static String baseUrlFor(McpServerAdapter adapter) {
        return "http://" + adapter.getMcpServerSpec().getAddress() + ":"
                + adapter.getMcpServerSpec().getPort() + "/";
    }

    private static void assertLegacyInitializeAnswered(String scenario,
            HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(),
                "#747 (" + scenario + "): a legacy initialize is served, got: " + response.body());
        assertFalse(response.headers().firstValue("Mcp-Session-Id").isPresent(),
                "#747 (" + scenario + "): served statelessly, so no session is assigned");
        JsonNode body = JSON.readTree(response.body());
        assertEquals(0, body.path("id").asInt());
        assertEquals("2025-11-25", body.path("result").path("protocolVersion").asString());
        assertEquals("test-mcp", body.path("result").path("serverInfo").path("name").asString());
    }

    /** A request of a legacy client after initialize: no 2026-07-28 header, no {@code _meta}. */
    private static HttpResponse<String> postLegacy(HttpClient client, String baseUrl,
            String version, String body) throws Exception {
        return client.send(HttpRequest.newBuilder(URI.create(baseUrl))
                .POST(HttpRequest.BodyPublishers.ofString(body))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", version)
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    private static McpServerAdapter startAdapterOnFreePort() throws Exception {
        String resourcePath = "src/test/resources/mcp/mcp-capability.yaml";
        IkanosSpec spec = YAML.readValue(new File(resourcePath), IkanosSpec.class);
        McpServerSpec mcpServerSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        mcpServerSpec.setPort(findFreePort());
        mcpServerSpec.setAddress("127.0.0.1");

        Capability capability = new Capability(spec);
        McpServerAdapter adapter = (McpServerAdapter) capability.getServerAdapters().getFirst();
        adapter.start();
        return adapter;
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
