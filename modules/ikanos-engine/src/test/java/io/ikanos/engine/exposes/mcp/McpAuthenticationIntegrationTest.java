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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Integration tests for MCP server authentication. Validates end-to-end HTTP behavior with bearer
 * and API key authentication through actual HTTP calls against a running MCP server.
 */
class McpAuthenticationIntegrationTest {

    private static final ObjectMapper YAML_MAPPER = IkanosMappers.lenientYaml();
    private static final ObjectMapper JSON = IkanosMappers.lenientJson();

    /**
     * How long a rejection may take: the Netty connector answers without reading the body and
     * discards the rest of it later, so a rejection never waits for the body (#878).
     */
    private static final long REJECTED_BODY_MAX_WAIT = 500;

    @Test
    void bearerAuthShouldRejectRequestWithoutToken() throws Exception {
        McpServerAdapter adapter = startBearerProtectedServer();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(401, response.statusCode(),
                        "Request without bearer token should be rejected");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void bearerAuthShouldRejectRequestWithWrongToken() throws Exception {
        McpServerAdapter adapter = startBearerProtectedServer();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .header("Authorization", "Bearer wrong-token")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(401, response.statusCode(),
                        "Request with wrong bearer token should be rejected");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void bearerAuthShouldAcceptRequestWithCorrectToken() throws Exception {
        McpServerAdapter adapter = startBearerProtectedServer();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .header("Authorization", "Bearer mcp-secret-token-123")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(200, response.statusCode(),
                        "Request with correct bearer token should be accepted");

                JsonNode body = JSON.readTree(response.body());
                assertNotNull(body.path("result").path("supportedVersions"),
                        "server/discover response should contain supportedVersions");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void apiKeyAuthShouldRejectRequestWithoutKey() throws Exception {
        McpServerAdapter adapter = startApiKeyProtectedServer();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(401, response.statusCode(),
                        "Request without API key should be rejected");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void apiKeyAuthShouldAcceptRequestWithCorrectKey() throws Exception {
        McpServerAdapter adapter = startApiKeyProtectedServer();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .header("X-MCP-Key", "abc-key-456")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(200, response.statusCode(),
                        "Request with correct API key should be accepted");

                JsonNode body = JSON.readTree(response.body());
                assertNotNull(body.path("result").path("supportedVersions"),
                        "server/discover response should contain supportedVersions");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void bearerAuthShouldProtectAllMethods() throws Exception {
        McpServerAdapter adapter = startBearerProtectedServer();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                // GET without token should be rejected
                HttpResponse<String> getResponse = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(401, getResponse.statusCode(),
                        "GET without token should be rejected");

                // DELETE without token should be rejected
                HttpResponse<String> deleteResponse = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .method("DELETE", HttpRequest.BodyPublishers.noBody())
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
                assertEquals(401, deleteResponse.statusCode(),
                        "DELETE without token should be rejected");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void noAuthShouldAllowAllRequests() throws Exception {
        McpServerAdapter adapter = startUnprotectedServer();
        try (HttpClient client = HttpClient.newHttpClient()) {
            String baseUrl = baseUrlFor(adapter);

            try {
                HttpResponse<String> response = client.send(
                        HttpRequest.newBuilder(URI.create(baseUrl))
                                .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                .header("Content-Type", "application/json")
                                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                .header("Mcp-Method", "server/discover")
                                .build(),
                        HttpResponse.BodyHandlers.ofString());

                assertEquals(200, response.statusCode(),
                        "Unprotected server should accept all requests");
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void bearerAuthFromFileBindingsShouldAcceptTokenFromSecretsFile() throws Exception {
        // Write a temporary secrets file simulating file:///./shared/secrets.yaml
        Path secretsFile = Files.createTempFile("ikanos-secrets-", ".yaml");
        Files.writeString(secretsFile, "mcp-server-token: \"sk-mcp-from-file\"\n");
        try {
            McpServerAdapter adapter = startBearerProtectedServerWithBinding(
                    secretsFile.toUri().toString());
            try (HttpClient client = HttpClient.newHttpClient()) {
                String baseUrl = baseUrlFor(adapter);

                try {
                    // Correct token from the file should be accepted
                    HttpResponse<String> response = client.send(
                            HttpRequest.newBuilder(URI.create(baseUrl))
                                    .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                    .header("Content-Type", "application/json")
                                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                    .header("Mcp-Method", "server/discover")
                                    .header("Authorization", "Bearer sk-mcp-from-file")
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());

                    assertEquals(200, response.statusCode(),
                            "Token resolved from file binding should be accepted");

                    // Wrong token should still be rejected
                    HttpResponse<String> rejectedResponse = client.send(
                            HttpRequest.newBuilder(URI.create(baseUrl))
                                    .POST(HttpRequest.BodyPublishers.ofString(discoverBody()))
                                    .header("Content-Type", "application/json")
                                    .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                                    .header("Mcp-Method", "server/discover")
                                    .header("Authorization", "Bearer wrong-token")
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());

                    assertEquals(401, rejectedResponse.statusCode(),
                            "Wrong token should still be rejected when using file binding");
                } finally {
                    adapter.stop();
                }
            }
        } finally {
            Files.deleteIfExists(secretsFile);
        }
    }

    /**
     * Regression test for GitHub issue #878: a request rejected with 401 before its body arrived
     * must leave the keep-alive connection usable. The server used to send the 401 and then close
     * the connection without {@code Connection: close}, so the client's next request on it read
     * EOF instead of a status line.
     */
    @Test
    void bearerAuthRejectionShouldKeepConnectionReusableWhenBodyArrivesLate() throws Exception {
        McpServerAdapter adapter = startBearerProtectedServer();
        try {
            assertConnectionReusableAfterLateBodyRejection(adapter,
                    "Bearer mcp-secret-token-123", "Bearer wrong-token");
        } finally {
            adapter.stop();
        }
    }

    /**
     * Same as {@link #bearerAuthRejectionShouldKeepConnectionReusableWhenBodyArrivesLate()} for
     * the basic challenge, where a client normally sends a first request without credentials and
     * retries on the same connection after the 401.
     */
    @Test
    void basicAuthChallengeShouldKeepConnectionReusableWhenBodyArrivesLate() throws Exception {
        McpServerAdapter adapter = startBasicProtectedServer();
        try {
            String credentials = Base64.getEncoder()
                    .encodeToString("mcp-user:mcp-pass".getBytes(StandardCharsets.UTF_8));
            assertConnectionReusableAfterLateBodyRejection(adapter, "Basic " + credentials, null);
        } finally {
            adapter.stop();
        }
    }

    /**
     * Regression test for GitHub issue #878: when the body of a rejected request never arrives,
     * the server must still answer, rather than wait for it.
     */
    @Test
    void bearerAuthRejectionShouldRespondWhenBodyNeverArrives() throws Exception {
        McpServerAdapter adapter = startBearerProtectedServer();
        try (Socket socket = new Socket(adapter.getMcpServerSpec().getAddress(),
                adapter.getMcpServerSpec().getPort())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();

            long start = System.nanoTime();
            out.write(discoverRequestHead("Bearer wrong-token", discoverBody())
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();

            assertEquals(401, readStatusCode(socket.getInputStream()),
                    "Request with wrong bearer token should be rejected without its body");
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMillis < REJECTED_BODY_MAX_WAIT + 2_000,
                    "Server should not wait for the body, waited " + elapsedMillis);
        } finally {
            adapter.stop();
        }
    }

    /**
     * Sends four requests on one connection: an accepted one, a rejected one whose body is sent
     * only after a pause, another accepted one, and a rejected one sent in one piece. The pause
     * lets the server reject before the body arrives, which is the race of issue #878. Restlet's
     * Netty connector discards a body of known length, up to 256 KiB, after the response and keeps
     * the connection usable. The last request checks that a body sent with the request is
     * discarded without waiting.
     */
    private static void assertConnectionReusableAfterLateBodyRejection(McpServerAdapter adapter,
            String acceptedAuthorization, String rejectedAuthorization) throws Exception {
        try (Socket socket = new Socket(adapter.getMcpServerSpec().getAddress(),
                adapter.getMcpServerSpec().getPort())) {
            socket.setSoTimeout(5000);
            OutputStream out = socket.getOutputStream();
            InputStream in = socket.getInputStream();
            String body = discoverBody();

            out.write((discoverRequestHead(acceptedAuthorization, body) + body)
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertEquals(200, readStatusCode(in), "Request with valid credentials should be served");

            out.write(discoverRequestHead(rejectedAuthorization, body)
                    .getBytes(StandardCharsets.US_ASCII));
            out.flush();
            Thread.sleep(100);
            out.write(body.getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertEquals(401, readStatusCode(in), "Request with invalid credentials should be rejected");

            out.write((discoverRequestHead(acceptedAuthorization, body) + body)
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertEquals(200, readStatusCode(in),
                    "Next request on the same connection should be served after a 401");

            long start = System.nanoTime();
            out.write((discoverRequestHead(rejectedAuthorization, body) + body)
                    .getBytes(StandardCharsets.UTF_8));
            out.flush();
            assertEquals(401, readStatusCode(in), "Request with invalid credentials should be rejected");
            long elapsedMillis = (System.nanoTime() - start) / 1_000_000;
            assertTrue(elapsedMillis < REJECTED_BODY_MAX_WAIT,
                    "A body sent with the request should be discarded without waiting, waited "
                            + elapsedMillis);
        }
    }

    private static String discoverRequestHead(String authorization, String body) {
        return "POST / HTTP/1.1\r\n"
                + "Host: localhost\r\n"
                + "Content-Type: application/json\r\n"
                + "MCP-Protocol-Version: " + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\r\n"
                + "Mcp-Method: server/discover\r\n"
                + (authorization != null ? "Authorization: " + authorization + "\r\n" : "")
                + "Content-Length: " + body.getBytes(StandardCharsets.UTF_8).length + "\r\n"
                + "\r\n";
    }

    /**
     * Reads one HTTP/1.1 response with a {@code Content-Length} body and returns its status code,
     * or -1 if the server closed the connection before sending a status line.
     */
    private static int readStatusCode(InputStream in) throws Exception {
        StringBuilder head = new StringBuilder();
        while (head.indexOf("\r\n\r\n") < 0) {
            int b = in.read();
            if (b < 0) {
                return -1;
            }
            head.append((char) b);
        }

        assertTrue(head.toString().startsWith("HTTP/1.1 "), "Unexpected status line: " + head);
        int contentLength = -1;
        boolean chunked = false;
        for (String line : head.toString().split("\r\n")) {
            if (line.regionMatches(true, 0, "Content-Length:", 0, 15)) {
                contentLength = Integer.parseInt(line.substring(15).trim());
            } else if (line.regionMatches(true, 0, "Transfer-Encoding:", 0, 18)
                    && line.substring(18).trim().equalsIgnoreCase("chunked")) {
                chunked = true;
            }
        }
        // Restlet streams a 200 chunked; the authentication chain's 401 has a Content-Length
        if (chunked) {
            readChunkedBody(in);
        } else {
            assertTrue(contentLength >= 0,
                    "Response should have a Content-Length or be chunked: " + head);
            in.readNBytes(contentLength);
        }

        return Integer.parseInt(head.substring(9, 12));
    }

    /** Reads a chunked body to its end, so the next response starts where it ends. */
    private static void readChunkedBody(InputStream in) throws Exception {
        while (true) {
            int size = Integer.parseInt(readLine(in).split(";", 2)[0].trim(), 16);
            if (size == 0) {
                // The trailers, if any, end with an empty line
                while (!readLine(in).isEmpty()) {
                    // a trailer
                }
                return;
            }
            in.readNBytes(size);
            readLine(in);
        }
    }

    /** One CRLF-terminated line, without its terminator. */
    private static String readLine(InputStream in) throws Exception {
        StringBuilder line = new StringBuilder();
        int b;
        while ((b = in.read()) >= 0 && b != '\n') {
            if (b != '\r') {
                line.append((char) b);
            }
        }
        return line.toString();
    }

    private static String discoverBody() {
        return "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\","
                + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
    }

    private McpServerAdapter startBearerProtectedServer() throws Exception {
        String schemaVersion = VersionHelper.getSchemaVersion();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "MCP Auth Test"
                  description: "Bearer auth integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "auth-test-mcp"
                      description: "Test MCP server with bearer auth"
                      authentication:
                        type: "bearer"
                        token: "mcp-secret-token-123"
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(schemaVersion, findFreePort());

        return startAdapter(yaml);
    }

    private McpServerAdapter startBasicProtectedServer() throws Exception {
        String schemaVersion = VersionHelper.getSchemaVersion();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "MCP Auth Test"
                  description: "Basic auth integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "auth-test-mcp"
                      description: "Test MCP server with basic auth"
                      authentication:
                        type: "basic"
                        username: "mcp-user"
                        password: "mcp-pass"
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(schemaVersion, findFreePort());

        return startAdapter(yaml);
    }

    private McpServerAdapter startApiKeyProtectedServer() throws Exception {
        String schemaVersion = VersionHelper.getSchemaVersion();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "MCP Auth Test"
                  description: "API key auth integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "auth-test-mcp"
                      description: "Test MCP server with API key auth"
                      authentication:
                        type: "apikey"
                        key: "X-MCP-Key"
                        value: "abc-key-456"
                        placement: "header"
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(schemaVersion, findFreePort());

        return startAdapter(yaml);
    }

    private McpServerAdapter startUnprotectedServer() throws Exception {
        String schemaVersion = VersionHelper.getSchemaVersion();
        String yaml = """
                ikanos: "%s"
                info:
                  title: "MCP Auth Test"
                  description: "No auth integration test"
                capability:
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "auth-test-mcp"
                      description: "Test MCP server without auth"
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(schemaVersion, findFreePort());

        return startAdapter(yaml);
    }

    private McpServerAdapter startAdapter(String yaml) throws Exception {
        IkanosSpec spec = YAML_MAPPER.readValue(yaml, IkanosSpec.class);
        Capability capability = new Capability(spec);
        McpServerAdapter adapter = (McpServerAdapter) capability.getServerAdapters().get(0);
        adapter.start();
        return adapter;
    }

    private static String baseUrlFor(McpServerAdapter adapter) {
        return "http://" + adapter.getMcpServerSpec().getAddress() + ":"
                + adapter.getMcpServerSpec().getPort() + "/";
    }

    private static int findFreePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private McpServerAdapter startBearerProtectedServerWithBinding(String secretsFileUri)
            throws Exception {
        String schemaVersion = VersionHelper.getSchemaVersion();
        String yaml = """
                ikanos: "%s"
                info:
                  label: "MCP Auth Binding Test"
                  description: "Bearer auth from file bindings integration test"
                capability:
                  binds:
                    - namespace: "mcp-secrets"
                      description: "MCP server credentials"
                      location: "%s"
                      keys:
                        MCP_SERVER_TOKEN: "mcp-server-token"
                  exposes:
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "auth-test-mcp"
                      description: "Test MCP server with bearer auth from bindings"
                      authentication:
                        type: "bearer"
                        token: "{{MCP_SERVER_TOKEN}}"
                      tools:
                        - name: "test-tool"
                          description: "A test tool"
                          outputParameters:
                            - type: "string"
                              value: "ok"
                  consumes: []
                """.formatted(schemaVersion, secretsFileUri, findFreePort());

        return startAdapter(yaml);
    }
}
