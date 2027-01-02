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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;

/**
 * A procedure declared with {@code rows: one} that finds no row, end to end (#1547): a REST
 * {@code call:} and a flow that does not accept it answer {@code 404}, an MCP tool an error
 * result, and a flow step that accepts {@code not-found} with {@code successCriteria} goes on
 * without output.
 */
class SqlRowCountIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private Connection keepAlive;
    private Capability capability;
    private int port;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:hsqldb:mem:" + UUID.randomUUID();
        keepAlive = DriverManager.getConnection(url, "SA", "");
        try (Statement ddl = keepAlive.createStatement()) {
            ddl.execute("create table commands (id varchar(10) primary key, name varchar(40))");
            ddl.execute("insert into commands values ('c1', 'Ship')");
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
                      namespace: rules
                      description: Rules database.
                      connection:
                        url: "%s"
                        username: SA
                        password: ""
                      procedures:
                        get-command:
                          description: One command.
                          statement: select id, name from commands where id = {{id}}
                          rows: one
                          inputParameters:
                            id: { type: string }
                  aggregates:
                    - namespace: commands
                      flows:
                        name-or-null:
                          description: The name of a command, or null.
                          inputParameters:
                            id: { type: string, description: Command id }
                          steps:
                            - name: get
                              type: call
                              what: rules.get-command
                              with:
                                id: commands.id
                              successCriteria:
                                - outcome.get == 'success'
                                - outcome.get == 'not-found'
                          mappings:
                            - target: name
                              value: $.get.rows[0].NAME
                          outputParameters:
                            name:
                              type: string
                        name:
                          description: The name of a command.
                          inputParameters:
                            id: { type: string, description: Command id }
                          steps:
                            - name: get
                              type: call
                              what: rules.get-command
                              with:
                                id: commands.id
                          mappings:
                            - target: name
                              value: $.get.rows[0].NAME
                          outputParameters:
                            name:
                              type: string
                  exposes:
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: commands-rest
                      resources:
                        command:
                          path: /commands/{id}
                          description: One command.
                          operations:
                            get-command:
                              method: GET
                              call: rules.get-command
                              inputParameters:
                                id: { in: path, type: string, description: Command id }
                              with:
                                id: "{{id}}"
                        name-or-null:
                          path: /names-or-null/{id}
                          description: The name of a command, or null.
                          operations:
                            name-or-null:
                              method: GET
                              ref: commands.name-or-null
                        name:
                          path: /names/{id}
                          description: The name of a command.
                          operations:
                            name:
                              method: GET
                              ref: commands.name
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: commands-mcp
                      description: Command tools
                      tools:
                        get-command:
                          description: One command
                          inputParameters:
                            id: { type: string, required: true, description: Command id }
                          call: rules.get-command
                          with:
                            id: "{{id}}"
                """.formatted(VersionHelper.getSchemaVersion(), url, port);
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .version(HttpClient.Version.HTTP_1_1).GET().build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void restCallShouldAnswerNotFoundWhenTheProcedureFindsNoRow() throws Exception {
        HttpResponse<String> response = get("/commands/none");

        assertEquals(404, response.statusCode(), response.body());
        assertTrue(response.body().startsWith("No row matches the request (reference: "),
                response.body());
    }

    @Test
    void restCallShouldAnswerTheRowWhenTheProcedureFindsOne() throws Exception {
        HttpResponse<String> response = get("/commands/c1");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("Ship", JSON.readTree(response.body()).path("rows").get(0).path("NAME")
                .asString(), response.body());
    }

    @Test
    void restRefShouldAnswerNotFoundWhenAFlowStepDoesNotAcceptIt() throws Exception {
        HttpResponse<String> response = get("/names/none");

        assertEquals(404, response.statusCode(), response.body());
    }

    @Test
    void flowStepShouldGoOnWithoutOutputWhenItAcceptsNotFound() throws Exception {
        HttpResponse<String> response = get("/names-or-null/none");

        assertEquals(200, response.statusCode(), response.body());
        JsonNode body = JSON.readTree(response.body());
        assertTrue(body.path("name").isNull(), response.body());
    }

    @Test
    void flowStepShouldReadTheRowWhenItIsFound() throws Exception {
        HttpResponse<String> response = get("/names-or-null/c1");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("Ship", JSON.readTree(response.body()).path("name").asString());
    }

    @Test
    void toolCallShouldAnswerAnErrorNamingTheMissingRow() throws Exception {
        McpServerAdapter mcp = capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).map(McpServerAdapter.class::cast)
                .findFirst().orElseThrow();

        McpSchema.CallToolResult result = mcp.getToolHandler()
                .handleToolCall("get-command", Map.of("id", "none"));

        assertTrue(Boolean.TRUE.equals(result.isError()), result.toString());
        assertEquals("No row matches the request (HTTP 404)",
                ((McpSchema.TextContent) result.content().get(0)).text());
    }
}
