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
package io.ikanos.engine.consumes.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * A SQL failure the adapter classified reaches a REST caller with its status, in {@code call:},
 * {@code steps:} and {@code ref:} mode, and an MCP agent with the adapter's generic reason
 * (#1546). The answer carries the engine's error body: never the driver message, the SQLState or
 * a constraint name. Any other SQL failure stays {@code 502}.
 */
class SqlStatusPassThroughIntegrationTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private Connection keepAlive;
    private Capability capability;
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:hsqldb:mem:" + UUID.randomUUID();
        keepAlive = DriverManager.getConnection(url, "SA", "");
        try (Statement ddl = keepAlive.createStatement()) {
            ddl.execute("create table orders (id varchar(10) constraint orders_secret_pk"
                    + " primary key)");
            ddl.execute("insert into orders values ('o1')");
        }
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        capability = new Capability(YAML.readValue(yaml(url, port), IkanosSpec.class));
        capability.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        try (Statement shutdown = keepAlive.createStatement()) {
            shutdown.execute("shutdown");
        }
        keepAlive.close();
    }

    private static String yaml(String url, int port) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: sql
                      namespace: shop
                      description: Shop database.
                      discovery: "off"
                      connection:
                        url: "%s"
                        username: SA
                        password: ""
                      procedures:
                        add-order:
                          description: Adds one order.
                          readOnly: false
                          statement: insert into orders (id) values ({{id}})
                          inputParameters:
                            id: { type: string }
                        count-order:
                          description: Reads a quantity.
                          statement: select cast({{quantity}} as integer) as n from orders
                          inputParameters:
                            quantity: { type: string }
                        broken:
                          description: Reads a table that does not exist.
                          statement: select secret_column from missing_secret_table
                  aggregates:
                    - namespace: orders
                      flows:
                        add-order:
                          description: Adds one order, through a step.
                          inputParameters:
                            id: { type: string, description: Order id }
                          steps:
                            - name: add
                              type: call
                              what: shop.add-order
                              with:
                                id: orders.id
                        add-order-call:
                          description: Adds one order, with a single call.
                          inputParameters:
                            id: { type: string, description: Order id }
                          call: shop.add-order
                          with:
                            id: "{{id}}"
                        add-order-nested:
                          description: Adds one order, through a single-call flow.
                          inputParameters:
                            id: { type: string, description: Order id }
                          steps:
                            - name: add
                              type: call
                              what: orders.add-order-call
                              with:
                                id: orders.id
                  exposes:
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: shop-rest
                      resources:
                        order:
                          path: /orders/{id}
                          description: One order.
                          operations:
                            add-order:
                              method: POST
                              call: shop.add-order
                              inputParameters:
                                id: { in: path, type: string, description: Order id }
                              with:
                                id: "{{id}}"
                        step-order:
                          path: /step-orders/{id}
                          description: One order, through a step.
                          operations:
                            add-order:
                              method: POST
                              inputParameters:
                                id: { in: path, type: string, description: Order id }
                              steps:
                                - name: add
                                  type: call
                                  what: shop.add-order
                                  with:
                                    id: "{{id}}"
                        flow-order:
                          path: /flow-orders/{id}
                          description: One order, through a flow.
                          operations:
                            add-order:
                              method: POST
                              ref: orders.add-order
                        nested-order:
                          path: /nested-orders/{id}
                          description: One order, through a step calling a single-call flow.
                          operations:
                            add-order:
                              method: POST
                              ref: orders.add-order-nested
                        quantity:
                          path: /quantities/{quantity}
                          description: A quantity.
                          operations:
                            count-order:
                              method: GET
                              call: shop.count-order
                              inputParameters:
                                quantity: { in: path, type: string, description: Quantity }
                              with:
                                quantity: "{{quantity}}"
                        broken:
                          path: /broken
                          description: A broken read.
                          operations:
                            broken:
                              method: GET
                              call: shop.broken
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: shop-mcp
                      description: Shop tools
                      tools:
                        add-order:
                          description: Adds one order
                          hints: { readOnly: false }
                          inputParameters:
                            id: { type: string, required: true, description: Order id }
                          call: shop.add-order
                          with:
                            id: "{{id}}"
                        add-order-flow:
                          description: Adds one order, through a flow
                          hints: { readOnly: false }
                          ref: orders.add-order
                        add-order-nested:
                          description: Adds one order, through a step calling a flow
                          hints: { readOnly: false }
                          ref: orders.add-order-nested
                """.formatted(VersionHelper.getSchemaVersion(), url, port);
    }

    private HttpResponse<String> send(String method, String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .version(HttpClient.Version.HTTP_1_1)
                .method(method, HttpRequest.BodyPublishers.noBody()).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    private McpSchema.CallToolResult callTool(String tool, String id) throws Exception {
        McpServerAdapter mcp = capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).map(McpServerAdapter.class::cast)
                .findFirst().orElseThrow();
        return mcp.getToolHandler().handleToolCall(tool, Map.of("id", id));
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    /** The answer names no SQL, SQLState, table, column or constraint. */
    private static void assertNoDatabaseDetail(String body) {
        String lower = body.toLowerCase(Locale.ROOT);
        for (String detail : new String[] {"secret", "orders", "insert", "select", "sqlstate",
                "23505", "22018", "42501", "integrity", "data exception", "cast"}) {
            assertFalse(lower.contains(detail), "'" + detail + "' leaked: " + body);
        }
    }

    @Test
    void restCallShouldAnswerConflictWhenAWriteBreaksAConstraint() throws Exception {
        HttpResponse<String> response = send("POST", "/orders/o1");

        assertEquals(409, response.statusCode(), response.body());
        assertTrue(response.body().startsWith("The call conflicts with a database constraint"),
                response.body());
        assertTrue(response.body().contains("reference"), response.body());
        assertNoDatabaseDetail(response.body());
    }

    @Test
    void restStepsShouldAnswerConflictWhenAWriteBreaksAConstraint() throws Exception {
        HttpResponse<String> response = send("POST", "/step-orders/o1");

        assertEquals(409, response.statusCode(), response.body());
        assertNoDatabaseDetail(response.body());
    }

    @Test
    void restRefShouldAnswerConflictWhenAWriteInAFlowBreaksAConstraint() throws Exception {
        HttpResponse<String> response = send("POST", "/flow-orders/o1");

        assertEquals(409, response.statusCode(), response.body());
        assertNoDatabaseDetail(response.body());
    }

    @Test
    void restRefShouldAnswerConflictWhenAStepCallsASingleCallFlowThatBreaksAConstraint()
            throws Exception {
        HttpResponse<String> response = send("POST", "/nested-orders/o1");

        assertEquals(409, response.statusCode(), response.body());
        assertNoDatabaseDetail(response.body());
    }

    @Test
    void toolRefShouldAnswerTheAdaptersReasonWhenAStepCallsASingleCallFlowThatFails()
            throws Exception {
        McpSchema.CallToolResult result = callTool("add-order-nested", "o1");

        assertTrue(Boolean.TRUE.equals(result.isError()), text(result));
        assertEquals("The call conflicts with a database constraint (HTTP 409)", text(result));
    }

    @Test
    void restCallShouldStillSucceedWhenTheWriteBreaksNothing() throws Exception {
        HttpResponse<String> response = send("POST", "/orders/o2");

        assertEquals(200, response.statusCode(), response.body());
    }

    @Test
    void restCallShouldAnswerBadRequestWhenTheDatabaseRejectsAnInputValue() throws Exception {
        HttpResponse<String> response = send("GET", "/quantities/abc");

        assertEquals(400, response.statusCode(), response.body());
        assertTrue(response.body().startsWith("The database rejected an input value"),
                response.body());
        assertNoDatabaseDetail(response.body());
    }

    @Test
    void restCallShouldAnswerBadGatewayForAFailureThatIsNotTheCallers() throws Exception {
        HttpResponse<String> response = send("GET", "/broken");

        assertEquals(502, response.statusCode(), response.body());
        assertTrue(response.body().startsWith("An upstream call failed"), response.body());
        assertNoDatabaseDetail(response.body());
    }

    @Test
    void toolCallShouldAnswerTheAdaptersReasonWhenAWriteBreaksAConstraint() throws Exception {
        McpSchema.CallToolResult result = callTool("add-order", "o1");

        assertTrue(Boolean.TRUE.equals(result.isError()), text(result));
        assertEquals("The call conflicts with a database constraint (HTTP 409)", text(result));
    }

    @Test
    void toolRefShouldAnswerTheAdaptersReasonWhenAWriteInAFlowBreaksAConstraint()
            throws Exception {
        McpSchema.CallToolResult result = callTool("add-order-flow", "o1");

        assertTrue(Boolean.TRUE.equals(result.isError()), text(result));
        assertEquals("The call conflicts with a database constraint (HTTP 409)", text(result));
    }
}
