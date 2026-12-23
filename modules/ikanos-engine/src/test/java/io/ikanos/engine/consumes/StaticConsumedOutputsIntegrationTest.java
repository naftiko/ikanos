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
package io.ikanos.engine.consumes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.data.Reference;
import org.restlet.data.Status;
import com.sun.net.httpserver.HttpServer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.LogCapture;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.engine.exposes.rest.ResourceRestlet;
import io.ikanos.engine.exposes.rest.RestServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Static consumed outputs (#1543), end to end: an MCP tool and a REST operation that {@code ref} a
 * flow whose steps call a mocked consumed operation (every output static) answer its outputs
 * through the real mappings, with nothing listening upstream and a credential that cannot be
 * resolved; a mocked consumed MCP tool and a mocked SQL procedure answer the same way, with no
 * session opened and no connection borrowed; an operation with JSONPath and static outputs is
 * called, and answers its live and constant outputs together.
 */
class StaticConsumedOutputsIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final ObjectMapper JSON = IkanosMappers.lenientJson();

    private final List<String> upstreamRequests = new CopyOnWriteArrayList<>();
    private HttpServer upstream;
    /** Listens where the mocked MCP and SQL consumes point, and counts any connection. */
    private ServerSocket crmListener;
    private ServerSocket erpListener;
    private final AtomicInteger mockedConnections = new AtomicInteger();
    private Capability capability;
    private final List<String> loadLogs = new CopyOnWriteArrayList<>();

    @BeforeEach
    void load() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress("localhost", 0), 0);
        upstream.createContext("/", exchange -> {
            upstreamRequests.add(exchange.getRequestURI().getPath());
            byte[] body = "{\"id\":\"R-1\"}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
        crmListener = countingListener();
        erpListener = countingListener();
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - namespace: registry
                      type: http
                      # Nothing listens here, and the token names a variable no binds entry has
                      baseUri: "http://localhost:%d"
                      authentication:
                        type: bearer
                        token: "{{REGISTRY_TOKEN}}"
                      resources:
                        ship:
                          path: "/ships/{{imo_number}}"
                          operations:
                            get-ship:
                              method: GET
                              inputParameters:
                                imo_number:
                                  in: path
                              outputParameters:
                                imo_number: { type: string, value: "{{imo_number}}" }
                                vessel_name: { type: string, value: "Northern Star" }
                                tonnage: { type: number, value: 51200 }
                                crew:
                                  type: array
                                  value:
                                    - { name: "Ana Silva", role: master }
                                    - { name: "Joe Park", role: engineer }
                    - namespace: ledger
                      type: http
                      baseUri: "http://localhost:%d"
                      resources:
                        registrations:
                          path: "/registrations"
                          operations:
                            register:
                              method: POST
                              outputParameters:
                                id: { type: string, value: "$.id" }
                                source: { type: string, value: "ledger" }
                                version: { type: number, value: 2 }
                    - namespace: crm
                      type: mcp
                      # Something listens here, and counts the connections it sees
                      endpoint: "http://localhost:%d/mcp"
                      authentication: { type: bearer, token: "{{CRM_TOKEN}}" }
                      discovery: off
                      tools:
                        get-owner:
                          description: The owner of a ship.
                          outputParameters:
                            owner: { type: string, value: "Nordic Lines" }
                            fleet_size: { type: number, value: 14 }
                    - namespace: erp
                      type: sql
                      # Same here: no database server, a listener that counts connections
                      connection:
                        url: "jdbc:hsqldb:hsql://localhost:%d/none"
                        username: SA
                        password: ""
                      procedures:
                        get-charter:
                          description: The charter of a ship.
                          statement: select rate from charters where imo = {{imo}}
                          inputParameters:
                            imo: { type: string }
                          outputParameters:
                            imo: { type: string, value: "{{imo}}" }
                            rate: { type: number, value: 18500 }
                  aggregates:
                    - namespace: fleet
                      title: Fleet
                      flows:
                        ship-card:
                          description: A ship's card.
                          inputParameters:
                            imo:
                              type: string
                              required: true
                              description: IMO number
                          steps:
                            - name: ship
                              type: call
                              what: registry.get-ship
                              with:
                                imo_number: fleet.imo
                          mappings:
                            - target: imo
                              value: $.ship.imo_number
                            - target: name
                              value: $.ship.vessel_name
                            - target: tonnage
                              value: $.ship.tonnage
                            - target: crew
                              value: $.ship.crew
                          outputParameters:
                            imo: { type: string }
                            name: { type: string }
                            tonnage: { type: number }
                            crew: { type: array }
                  exposes:
                    - type: mcp
                      address: localhost
                      port: %d
                      namespace: tools
                      description: Tools
                      tools:
                        ship-card:
                          description: A ship's card.
                          ref: fleet.ship-card
                        register:
                          description: Register a ship.
                          call: ledger.register
                        owner:
                          description: The owner of a ship.
                          call: crm.get-owner
                        charter:
                          description: The charter of a ship.
                          inputParameters:
                            imo: { type: string, required: true, description: IMO number }
                          call: erp.get-charter
                          with:
                            imo: tools.imo
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: api
                      resources:
                        cards:
                          path: /cards
                          operations:
                            get-card:
                              method: GET
                              ref: fleet.ship-card
                """.formatted(IKANOS, freePort(), upstream.getAddress().getPort(),
                crmListener.getLocalPort(), erpListener.getLocalPort(), freePort(), freePort());
        try (LogCapture logs = new LogCapture()) {
            capability = new Capability(IkanosMappers.lenientYaml().readValue(yaml,
                    IkanosSpec.class));
            loadLogs.addAll(logs.messages());
        }
    }

    @AfterEach
    void stop() throws Exception {
        upstream.stop(0);
        crmListener.close();
        erpListener.close();
    }

    @Test
    void mcpToolShouldAnswerAMockedOperationThroughTheFlowMappings() throws Exception {
        JsonNode card = callTool("ship-card", "{\"imo\":\"9321483\"}");

        assertCard(card);
    }

    @Test
    void restOperationShouldAnswerAMockedOperationThroughTheFlowMappings() throws Exception {
        RestServerAdapter adapter = (RestServerAdapter) capability.getServerAdapters().get(1);
        RestServerSpec spec = (RestServerSpec) adapter.getSpec();
        ResourceRestlet restlet = new ResourceRestlet(capability, spec,
                spec.getResources().get("cards"));
        Request request = new Request(Method.GET,
                new Reference("http://localhost/cards?imo=9321483"));
        Response response = new Response(request);
        restlet.handle(request, response);

        assertEquals(Status.SUCCESS_OK, response.getStatus(), response.getEntityAsText());
        assertCard(JSON.readTree(response.getEntity().getText()));
    }

    @Test
    void mixedOperationShouldAnswerLiveAndConstantOutputsTogether() throws Exception {
        JsonNode registration = callTool("register", "{}");

        assertEquals("R-1", registration.path("id").asString(), "the JSONPath reads the answer");
        assertEquals("ledger", registration.path("source").asString());
        assertTrue(registration.path("version").isNumber(), "a constant keeps its type");
        assertEquals(List.of("/registrations"), upstreamRequests, "a mixed operation is called");
    }

    @Test
    void mcpToolShouldAnswerAMockedConsumedMcpTool() throws Exception {
        JsonNode owner = callTool("owner", "{}");

        assertEquals("Nordic Lines", owner.path("owner").asString());
        assertTrue(owner.path("fleet_size").isNumber());
        assertEquals(0, mockedConnections.get(), "no MCP session is opened");
    }

    @Test
    void mcpToolShouldAnswerAMockedSqlProcedure() throws Exception {
        JsonNode charter = callTool("charter", "{\"imo\":\"9321483\"}");

        assertEquals("9321483", charter.path("imo").asString());
        assertEquals(18500, charter.path("rate").asInt());
        assertEquals(0, mockedConnections.get(), "no connection is opened to the database");
    }

    @Test
    void loadShouldWarnOnceForEachMockedOperation() {
        long warnings = loadLogs.stream()
                .filter(m -> m.contains("Consumed operation 'registry.get-ship' is mocked"))
                .count();

        assertEquals(1, warnings, String.valueOf(loadLogs));
        assertTrue(loadLogs.stream().anyMatch(m -> m.contains("'crm.get-owner' is mocked")),
                String.valueOf(loadLogs));
        assertTrue(loadLogs.stream().anyMatch(m -> m.contains("'erp.get-charter' is mocked")),
                String.valueOf(loadLogs));
        assertFalse(loadLogs.stream().anyMatch(m -> m.contains("'ledger.register' is mocked")),
                "an operation with a JSONPath output is not mocked");
    }

    private void assertCard(JsonNode card) throws Exception {
        assertEquals("9321483", card.path("imo").asString(),
                "Mustache in a static value reads the call's inputs");
        assertEquals("Northern Star", card.path("name").asString());
        assertTrue(card.path("tonnage").isNumber());
        assertEquals(2, card.path("crew").size());
        assertEquals(List.of(), upstreamRequests, "nothing was sent upstream");
    }

    private JsonNode callTool(String name, String arguments) throws Exception {
        McpServerAdapter adapter = (McpServerAdapter) capability.getServerAdapters().get(0);
        JsonNode response = new ProtocolDispatcher(adapter).dispatch(JSON.readTree(
                "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\""
                        + name + "\",\"arguments\":" + arguments
                        + ",\"_meta\":{\"io.modelcontextprotocol/clientCapabilities\":{},"
                        + "\"io.modelcontextprotocol/protocolVersion\":\""
                        + ProtocolDispatcher.MCP_PROTOCOL_VERSION + "\"}}}"))
                .responseBody();
        assertFalse(response.path("result").path("isError").asBoolean(), response.toString());
        return JSON.readTree(response.path("result").path("content").get(0).path("text")
                .asString());
    }

    private ServerSocket countingListener() throws Exception {
        ServerSocket listener = new ServerSocket(0);
        Thread acceptor = new Thread(() -> {
            while (!listener.isClosed()) {
                try (java.net.Socket ignored = listener.accept()) {
                    mockedConnections.incrementAndGet();
                } catch (java.io.IOException closed) {
                    return;
                }
            }
        }, "mocked-upstream-listener");
        acceptor.setDaemon(true);
        acceptor.start();
        return listener;
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
