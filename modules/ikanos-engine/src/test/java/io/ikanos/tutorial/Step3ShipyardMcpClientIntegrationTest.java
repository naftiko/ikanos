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
package io.ikanos.tutorial;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;

import io.ikanos.spec.IkanosSpec;

/**
 * End-to-end integration test for {@code step-3-shipyard-auth-and-binds.yml} exercised
 * from a remote MCP client perspective.
 *
 * <p>Step 3 introduces three new mechanics on top of step 2:</p>
 * <ul>
 *   <li><strong>Binds</strong> — {@code REGISTRY_TOKEN} and {@code REGISTRY_VERSION} are
 *       loaded from {@code shared/secrets.yaml} at startup via the root-level {@code binds}
 *       block.</li>
 *   <li><strong>Bearer authentication</strong> — every outbound request to the registry
 *       carries {@code Authorization: Bearer <token>} resolved from the bind, so the full
 *       authenticated data surface is available.</li>
 *   <li><strong>Consumes-level version header</strong> — every outbound request carries
 *       {@code Registry-Version} resolved from the bind; this is applied at the consumes
 *       level so it is automatic across all operations.</li>
 * </ul>
 *
 * <p>Tool signatures are identical to step 2 ({@code list-ships} + {@code get-ship}, same
 * optional {@code status}, same required {@code imo}). Tests verify that the full auth
 * pipeline is operational: binds resolve → token injected → mock responds correctly.</p>
 *
 * <p>Two overrides are applied before the Jetty server starts:</p>
 * <ul>
 *   <li>The bind {@code location} is set to an absolute file URI pointing to the
 *       test-local {@code secrets.yaml}, avoiding the relative {@code file:///./shared/…}
 *       resolution against the Maven working directory.</li>
 *   <li>The consumes {@code baseUri} is redirected from the tutorial's
 *       {@code http://localhost:8080} placeholder to the real
 *       {@code https://mocks.ikanos.net/…} mock endpoint.</li>
 * </ul>
 */
public class Step3ShipyardMcpClientIntegrationTest
        extends AbstractShipyardMcpClientIntegrationTest {

    private static final String CAPABILITY_FILE =
        "src/test/resources/tutorial/step-3-shipyard-auth.yml";
    private static final String SECRETS_FILE =
            "src/test/resources/tutorial/shared/secrets.yaml";

    @BeforeEach
    public void startServer() throws Exception {
        IkanosSpec spec = loadSpec(CAPABILITY_FILE);
        useMcpServerToken(SECRETS_FILE);

        startServerFromSpec(spec);
    }

    // ── server/discover — proves binds resolved and auth pipeline is live ────

    @Test
    public void serverDiscoverShouldSucceedWithBindsAndAuth() throws Exception {
        // server/discover call returning 200 proves binds were resolved
        // and the bearer auth pipeline accepted the request.
        try (HttpClient http = HttpClient.newHttpClient()) {

            String discoverBody = """
                    {"jsonrpc":"2.0","id":1,"method":"server/discover","params":{}}
                    """;

            HttpResponse<String> response = http.send(buildPost(discoverBody), string());
            assertThat(response.statusCode()).isEqualTo(200);
        }
    }

    // ── tools/list ───────────────────────────────────────────────────────────

    @Test
    public void toolsListShouldAdvertiseBothTools() throws Exception {
        HttpClient http = HttpClient.newHttpClient();

        JsonNode tools = callToolsList(http);

        assertEquals(2, tools.size(), "step-3 exposes exactly two tools");
        assertEquals("list-ships", tools.get(0).path("name").asString());
        assertEquals("get-ship",   tools.get(1).path("name").asString());
    }

    @Test
    public void listShipsInputSchemaShouldDeclareOptionalStatusParameter() throws Exception {
        HttpClient http = HttpClient.newHttpClient();

        JsonNode tools = callToolsList(http);
        JsonNode listShips = tools.get(0);

        JsonNode props = listShips.path("inputSchema").path("properties");
        assertTrue(props.has("status"), "list-ships inputSchema must declare 'status'");
        assertEquals("string", props.path("status").path("type").asString());

        // status is optional — must not appear in the required array
        JsonNode required = listShips.path("inputSchema").path("required");
        boolean statusRequired = false;
        for (JsonNode r : required) {
            if ("status".equals(r.asString())) {
                statusRequired = true;
                break;
            }
        }
        assertFalse(statusRequired, "'status' must not appear in the required array");
    }

    @Test
    public void getShipInputSchemaShouldDeclareRequiredImoParameter() throws Exception {
        HttpClient http = HttpClient.newHttpClient();

        JsonNode tools = callToolsList(http);
        JsonNode getShip = tools.get(1);

        JsonNode props = getShip.path("inputSchema").path("properties");
        assertTrue(props.has("imo"), "get-ship inputSchema must declare 'imo'");
        assertEquals("string", props.path("imo").path("type").asString());

        JsonNode required = getShip.path("inputSchema").path("required");
        boolean imoRequired = false;
        for (JsonNode r : required) {
            if ("imo".equals(r.asString())) {
                imoRequired = true;
                break;
            }
        }
        assertTrue(imoRequired, "'imo' must appear in the required array");
    }

    // ── list-ships — outbound call with bearer auth + version header ──────────

    @Test
    public void listShipsWithBearerAuthShouldReturnMappedShipArray() throws Exception {
        HttpClient http = HttpClient.newHttpClient();

        JsonNode ships = callTool(http, """
                {"jsonrpc":"2.0","id":3,"method":"tools/call",
                 "params":{"name":"list-ships","arguments":{}}}
                """);

        assertTrue(ships.isArray(), "list-ships must return an array");
        assertFalse(ships.isEmpty(), "Ship list must not be empty");

        // Verify the output mapping is correctly applied (imo_number → imo, vessel_name → name …)
        JsonNode first = ships.get(0);
        assertTrue(first.has("imo"),    "Must have 'imo'");
        assertTrue(first.has("name"),   "Must have 'name'");
        assertTrue(first.has("type"),   "Must have 'type'");
        assertTrue(first.has("flag"),   "Must have 'flag'");
        assertTrue(first.has("status"), "Must have 'status'");
        assertFalse(first.path("imo").asString().isBlank(),  "imo must not be blank");
        assertFalse(first.path("name").asString().isBlank(), "name must not be blank");
    }

    // ── get-ship — with-resolved path param + bearer auth ────────────────────

    @Test
    public void getShipWithBearerAuthShouldResolveMustacheAndReturnSingleShip() throws Exception {
        try (HttpClient http = HttpClient.newHttpClient()) {

            JsonNode ship = callTool(http, """
                    {"jsonrpc":"2.0","id":3,"method":"tools/call",
                     "params":{"name":"get-ship","arguments":{"imo":"IMO-9321483"}}}
                    """);
            assertTrue(ship.isObject(), "get-ship must return a JSON object");
            assertTrue(ship.has("imo"),    "Must have 'imo'");
            assertTrue(ship.has("name"),   "Must have 'name'");
            assertTrue(ship.has("type"),   "Must have 'type'");
            assertTrue(ship.has("flag"),   "Must have 'flag'");
            assertTrue(ship.has("status"), "Must have 'status'");
            assertEquals("IMO-9321483", ship.path("imo").asString(),
                    "Returned imo must match the requested IMO number");
        }
    }

    // ── authentication pipeline — validates fix for issue #482 ───────────────

    /**
     * Regression test for GitHub issue #482: bearer auth must work when the token is
     * resolved from a file-based binding ({{MCP_SERVER_TOKEN}} → secrets.yaml).
     *
     * <p>Starts the server with authentication ENABLED and verifies that requests
     * carrying the correct token (loaded from the secrets file) are accepted, while
     * requests with wrong or missing tokens are rejected with HTTP 401.</p>
     */
    @Test
    public void bearerAuthFromFileBindingShouldAcceptCorrectTokenAndRejectWrong() throws Exception {
        // Start a fresh server with auth ENABLED (not disabled)
        if (adapter != null) {
            adapter.stop();
        }
        IkanosSpec spec = loadSpec(CAPABILITY_FILE);
        useMcpServerToken(SECRETS_FILE);
        startServerFromSpecWithAuth(spec);

        HttpResponse<String> noToken;
        // TODO(restlet-framework-java#1782): back to the default version with Restlet 3.0.0-m5.
        // Its h2c upgrade offer makes m4 stop reading a connection when it answers before the
        // request's body has arrived.
        try (HttpClient http = HttpClient.newBuilder()
                .version(HttpClient.Version.HTTP_1_1).build()) {
            String discoverBody = """
                    {"jsonrpc":"2.0","id":1,"method":"server/discover",
                     "params":{"_meta":{"io.modelcontextprotocol/protocolVersion":"%s",
                                        "io.modelcontextprotocol/clientCapabilities":{}}}}
                    """.formatted(io.ikanos.engine.exposes.mcp.ProtocolDispatcher.MCP_PROTOCOL_VERSION);

            // Correct token from secrets.yaml should be accepted (issue #482 fix)
            HttpResponse<String> accepted = http.send(
                    HttpRequest.newBuilder(URI.create(serverUrl))
                            .POST(HttpRequest.BodyPublishers.ofString(discoverBody.strip()))
                            .header("Content-Type", "application/json")
                            .header("MCP-Protocol-Version", io.ikanos.engine.exposes.mcp.ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                            .header("Mcp-Method", "server/discover")
                            .header("Authorization", "Bearer " + mcpServerToken)
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(200, accepted.statusCode(),
                    "Correct token resolved from file binding must be accepted (issue #482)");

            // Wrong token must be rejected
            HttpResponse<String> rejected = http.send(
                    HttpRequest.newBuilder(URI.create(serverUrl))
                            .POST(HttpRequest.BodyPublishers.ofString(discoverBody.strip()))
                            .header("Content-Type", "application/json")
                            .header("MCP-Protocol-Version", io.ikanos.engine.exposes.mcp.ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                            .header("Mcp-Method", "server/discover")
                            .header("Authorization", "Bearer wrong-token")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());

            assertEquals(401, rejected.statusCode(),
                    "Wrong token must be rejected");

            // Missing token must be rejected
            noToken = http.send(
                    HttpRequest.newBuilder(URI.create(serverUrl))
                            .POST(HttpRequest.BodyPublishers.ofString(discoverBody.strip()))
                            .header("Content-Type", "application/json")
                            .header("MCP-Protocol-Version", io.ikanos.engine.exposes.mcp.ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                            .header("Mcp-Method", "server/discover")
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        assertEquals(401, noToken.statusCode(),
                "Request without token must be rejected");
    }

}
