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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * DNS rebinding protection of the HTTP MCP adapter (issue #1209), over real HTTP. Requests are
 * written on a raw socket so that each test controls the {@code Host} and {@code Origin} headers,
 * as the conformance suite's {@code dns-rebinding-protection} scenario does.
 */
class DnsRebindingIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private Capability capability;
    private int port;

    @AfterEach
    void stopCapability() throws Exception {
        if (capability != null) {
            capability.stop();
        }
    }

    @Test
    void loopbackAdapterShouldAcceptLocalhostHostWithoutOrigin() throws Exception {
        start("address: \"localhost\"");

        Reply reply = discover("localhost:" + port, null, null);

        assertEquals(200, reply.status(), reply.body());
    }

    @Test
    void loopbackAdapterShouldAcceptEveryLoopbackNameAndOrigin() throws Exception {
        start("address: \"127.0.0.1\"");

        assertEquals(200, discover("127.0.0.1:" + port, "http://127.0.0.1:" + port, null)
                .status());
        assertEquals(200, discover("[::1]:" + port, "http://[::1]:" + port, null).status());
        assertEquals(200, discover("localhost", "http://localhost:6274", null).status());
    }

    @Test
    void loopbackAdapterShouldRefuseForeignHostWithAJsonRpcError() throws Exception {
        start("address: \"localhost\"");

        Reply reply = discover("evil.example.com", "http://evil.example.com", null);

        assertEquals(403, reply.status(), reply.body());
        JsonNode body = JSON.readTree(reply.body());
        assertEquals("2.0", body.path("jsonrpc").asString());
        assertTrue(body.get("id").isNull(), reply.body());
        assertEquals(DnsRebindingFilter.SERVER_ERROR, body.path("error").path("code").asInt());
    }

    @Test
    void loopbackAdapterShouldRefuseForeignOriginOnALocalhostHost() throws Exception {
        start("address: \"localhost\"");

        Reply reply = discover("localhost:" + port, "http://evil.example.com", null);

        assertEquals(403, reply.status(), reply.body());
    }

    @Test
    void adapterWithoutAddressShouldGetTheLoopbackDefault() throws Exception {
        start("");

        assertEquals(403, discover("evil.example.com", null, null).status());
    }

    @Test
    void refusalShouldComeBeforeAuthenticationWithoutAChallenge() throws Exception {
        start("""
                address: "localhost"
                authentication:
                  type: "bearer"
                  token: "mcp-token"
                """);

        Reply refused = discover("evil.example.com", null, null);
        assertEquals(403, refused.status(), refused.body());
        assertFalse(refused.headers().contains("www-authenticate"), refused.headers());

        assertEquals(401, discover("localhost:" + port, null, null).status());
        assertEquals(200, discover("localhost:" + port, null, "mcp-token").status());
    }

    @Test
    void protectedResourceMetadataShouldBeCheckedToo() throws Exception {
        port = freePort();
        start("""
                address: "localhost"
                path: "/mcp"
                authentication:
                  type: "oauth2"
                  authorizationServerUri: "http://127.0.0.1:1"
                  resource: "http://localhost:%d/mcp"
                """.formatted(port));

        String path = "/.well-known/oauth-protected-resource/mcp";
        assertEquals(200, get("localhost:" + port, path).status());
        assertEquals(403, get("evil.example.com", path).status());
    }

    @Test
    void declaredHostsShouldJoinTheLoopbackDefault() throws Exception {
        start("""
                address: "localhost"
                hosts: ["mcp.example.test"]
                """);

        assertEquals(200, discover("mcp.example.test", "https://mcp.example.test", null)
                .status());
    }

    @Test
    void allowedHostsShouldReplaceTheLoopbackDefault() throws Exception {
        start("""
                address: "localhost"
                allowedHosts: ["mcp.example.org"]
                """);

        assertEquals(200, discover("mcp.example.org", null, null).status());
        assertEquals(403, discover("localhost:" + port, null, null).status());
        // Origin keeps its own loopback default.
        assertEquals(403, discover("mcp.example.org", "https://mcp.example.org", null).status());
    }

    @Test
    void hostWithoutPortShouldMatchAnHttpsEntryBehindATlsProxy() throws Exception {
        // A TLS proxy forwards "Host: mcp.example.org" to the plain HTTP connector.
        start("""
                address: "localhost"
                allowedHosts: ["mcp.example.org:443"]
                """);

        assertEquals(200, discover("mcp.example.org", null, null).status());
        assertEquals(403, discover("mcp.example.org:8443", null, null).status());
    }

    @Test
    void allowedOriginsShouldReplaceTheLoopbackDefault() throws Exception {
        start("""
                address: "localhost"
                allowedOrigins: ["https://claude.ai"]
                """);

        assertEquals(200, discover("localhost:" + port, "https://claude.ai", null).status());
        assertEquals(403, discover("localhost:" + port, "http://localhost:" + port, null)
                .status());
    }

    @Test
    void adapterBoundBeyondLoopbackShouldAcceptAnyHostWithoutOrigin() throws Exception {
        start("address: \"0.0.0.0\"");

        Reply reply = discover("ikanos-mcp:" + port, null, null);

        assertEquals(200, reply.status(), reply.body());
    }

    @Test
    void adapterBoundBeyondLoopbackShouldRefuseAForeignOrigin() throws Exception {
        start("address: \"0.0.0.0\"");

        Reply reply = discover("ikanos-mcp:" + port, "http://evil.example.com", null);

        assertEquals(403, reply.status(), reply.body());
        assertEquals(DnsRebindingFilter.SERVER_ERROR,
                JSON.readTree(reply.body()).path("error").path("code").asInt());
    }

    @Test
    void adapterBoundBeyondLoopbackShouldAcceptALoopbackOrigin() throws Exception {
        start("address: \"0.0.0.0\"");

        assertEquals(200, discover("ikanos-mcp:" + port, "http://localhost:6274", null)
                .status());
    }

    @Test
    void adapterBoundBeyondLoopbackShouldCheckADeclaredList() throws Exception {
        start("""
                address: "0.0.0.0"
                allowedHosts: ["mcp.example.org"]
                """);

        assertEquals(200, discover("mcp.example.org", null, null).status());
        assertEquals(403, discover("evil.example.com", null, null).status());
        assertEquals(403, discover("mcp.example.org", "http://evil.example.com", null)
                .status());
    }

    @Test
    void serverCardShouldBeRefusedOnAForeignHost() throws Exception {
        start("""
                address: "localhost"
                path: "/mcp"
                card:
                  name: "io.example/rebinding"
                  version: "1.0.0"
                  description: "DNS rebinding test server."
                """);

        assertEquals(200, get("localhost:" + port, "/mcp/server-card").status());
        Reply refused = get("evil.example.com", "/mcp/server-card");
        assertEquals(403, refused.status(), refused.body());
        assertEquals(DnsRebindingFilter.SERVER_ERROR,
                JSON.readTree(refused.body()).path("error").path("code").asInt());
    }

    @Test
    void serverCardShouldBeServedToAnyOriginOnAnAllowedHost() throws Exception {
        // The card is public to every origin (Access-Control-Allow-Origin: *), so Origin is not
        // checked on its path; the MCP endpoint keeps its Origin check.
        start("""
                address: "localhost"
                path: "/mcp"
                card:
                  name: "io.example/rebinding"
                  version: "1.0.0"
                  description: "DNS rebinding test server."
                """);

        assertEquals(200, send("GET /mcp/server-card HTTP/1.1\r\nHost: localhost:" + port
                + "\r\nOrigin: https://agent.example.com\r\nConnection: close\r\n\r\n")
                .status());
    }

    @Test
    void twoOriginHeadersShouldBeRefusedWithAJsonRpcError() throws Exception {
        start("address: \"localhost\"");

        Reply reply = discoverWith("Host: localhost:" + port + "\r\n"
                + "Origin: http://localhost:" + port + "\r\n"
                + "Origin: http://evil.example.com\r\n");

        assertEquals(403, reply.status(), reply.body());
        assertEquals(DnsRebindingFilter.SERVER_ERROR,
                JSON.readTree(reply.body()).path("error").path("code").asInt());
    }

    @Test
    void twoHostHeadersShouldBeRefusedWithAJsonRpcError() throws Exception {
        start("address: \"localhost\"");

        Reply reply = discoverWith("Host: localhost:" + port + "\r\n"
                + "Host: evil.example.com\r\n");

        assertEquals(403, reply.status(), reply.body());
        assertEquals(DnsRebindingFilter.SERVER_ERROR,
                JSON.readTree(reply.body()).path("error").path("code").asInt());
    }

    // ── capability ──

    private void start(String adapter) throws Exception {
        if (port == 0) {
            port = freePort();
        }
        StringBuilder lines = new StringBuilder();
        for (String line : adapter.split("\n")) {
            if (!line.isBlank()) {
                lines.append("      ").append(line).append('\n');
            }
        }
        String yaml = """
                ikanos: "%s"
                info:
                  title: "DNS Rebinding Test"
                capability:
                  exposes:
                    - type: "mcp"
                      port: %d
                      namespace: "rebinding"
                %s      tools:
                        hello:
                          description: "Say hello."
                          outputParameters:
                            msg:
                              type: "string"
                              value: "hi"
                """.formatted(VersionHelper.getSchemaVersion(), port, lines);
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        capability = new Capability(spec);
        capability.start();
    }

    // ── raw HTTP ──

    private record Reply(int status, String headers, String body) {
    }

    private Reply get(String host, String path) throws IOException {
        return send("GET " + path + " HTTP/1.1\r\nHost: " + host + "\r\n"
                + "Content-Length: 0\r\nConnection: close\r\n\r\n");
    }

    private Reply discover(String host, String origin, String token) throws IOException {
        return discoverWith("Host: " + host + "\r\n"
                + (origin == null ? "" : "Origin: " + origin + "\r\n")
                + (token == null ? "" : "Authorization: Bearer " + token + "\r\n"));
    }

    private Reply discoverWith(String headers) throws IOException {
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"server/discover\","
                + "\"params\":{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\""
                + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\","
                + "\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        return send("POST / HTTP/1.1\r\n" + headers
                + "Content-Type: application/json\r\n"
                + "Accept: application/json, text/event-stream\r\n"
                + "MCP-Protocol-Version: " + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\r\n"
                + "Mcp-Method: server/discover\r\n"
                + "Content-Length: " + bytes.length + "\r\n"
                + "Connection: close\r\n\r\n" + body);
    }

    private Reply send(String request) throws IOException {
        try (Socket socket = new Socket("localhost", port)) {
            socket.setSoTimeout(10_000);
            OutputStream out = socket.getOutputStream();
            out.write(request.getBytes(StandardCharsets.UTF_8));
            out.flush();
            InputStream in = socket.getInputStream();
            String response = new String(in.readAllBytes(), StandardCharsets.UTF_8);
            int status = Integer.parseInt(response.substring(9, 12));
            int bodyStart = response.indexOf("\r\n\r\n");
            String headers = bodyStart >= 0 ? response.substring(0, bodyStart) : response;
            String body = bodyStart >= 0 ? response.substring(bodyStart + 4) : "";
            return new Reply(status, headers.toLowerCase(Locale.ROOT), body);
        }
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
