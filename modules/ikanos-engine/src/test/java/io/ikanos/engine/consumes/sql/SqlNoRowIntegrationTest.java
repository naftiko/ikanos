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
 * A statement that finds no row, exposed with a mapping that reads its first row (#1547): REST
 * and MCP answer {@code null}, never the adapter's raw {@code {"rows":[],"rowCount":0}}; with
 * {@code select: single} on {@code $.rows[*]}, REST answers {@code 404} and MCP an error result.
 */
class SqlNoRowIntegrationTest {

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
                          inputParameters:
                            id: { type: string }
                  aggregates:
                    - namespace: commands
                      flows:
                        get-command:
                          description: One command, through a flow.
                          inputParameters:
                            id: { type: string, description: Command id }
                          call: rules.get-command
                          with:
                            id: "{{id}}"
                          outputParameters:
                            - type: object
                              mapping: $.rows[0]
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
                              outputParameters:
                                - type: object
                                  mapping: $.rows[0]
                        single-command:
                          path: /single-commands/{id}
                          description: One command, or 404.
                          operations:
                            find-command:
                              method: GET
                              call: rules.get-command
                              inputParameters:
                                id: { in: path, type: string, description: Command id }
                              with:
                                id: "{{id}}"
                              outputParameters:
                                - type: object
                                  mapping: $.rows[*]
                                  select: single
                        step-command:
                          path: /step-commands/{id}
                          description: One command, through a step.
                          operations:
                            get-command:
                              method: GET
                              inputParameters:
                                id: { in: path, type: string, description: Command id }
                              steps:
                                - name: get
                                  type: call
                                  what: rules.get-command
                                  with:
                                    id: "{{id}}"
                              outputParameters:
                                name: { type: string }
                        flow-command:
                          path: /flow-commands/{id}
                          description: One command, through a flow.
                          operations:
                            get-command:
                              method: GET
                              ref: commands.get-command
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: commands-mcp
                      description: Command tools
                      tools:
                        get-command:
                          description: One command, or null
                          inputParameters:
                            id: { type: string, required: true, description: Command id }
                          call: rules.get-command
                          with:
                            id: "{{id}}"
                          outputParameters:
                            - type: object
                              mapping: $.rows[0]
                        step-command:
                          description: One command, through a step
                          inputParameters:
                            id: { type: string, required: true, description: Command id }
                          steps:
                            - name: get
                              type: call
                              what: rules.get-command
                              with:
                                id: "{{id}}"
                          outputParameters:
                            name: { type: string }
                        find-command:
                          description: One command, or an error
                          inputParameters:
                            id: { type: string, required: true, description: Command id }
                          call: rules.get-command
                          with:
                            id: "{{id}}"
                          outputParameters:
                            - type: object
                              mapping: $.rows[*]
                              select: single
                """.formatted(VersionHelper.getSchemaVersion(), url, port);
    }

    private HttpResponse<String> get(String path) throws Exception {
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .version(HttpClient.Version.HTTP_1_1).GET().build();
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

    @Test
    void restCallShouldAnswerTheFirstRowWhenTheStatementFindsOne() throws Exception {
        HttpResponse<String> response = get("/commands/c1");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("Ship", JSON.readTree(response.body()).path("NAME").asString(),
                response.body());
    }

    @Test
    void restCallShouldAnswerNullNotTheRawRowDocumentWhenTheStatementFindsNoRow()
            throws Exception {
        HttpResponse<String> response = get("/commands/none");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("null", response.body());
    }

    @Test
    void restRefShouldAnswerNullNotTheRawRowDocumentWhenTheStatementFindsNoRow()
            throws Exception {
        HttpResponse<String> response = get("/flow-commands/none");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("null", response.body());
    }

    @Test
    void restCallShouldAnswerNotFoundWhenASelectSingleOnTheRowsFindsNone() throws Exception {
        HttpResponse<String> response = get("/single-commands/none");

        assertEquals(404, response.statusCode(), response.body());
        assertFalse(response.body().contains("rowCount"), response.body());
    }

    @Test
    void restCallShouldAnswerTheOneRowASelectSingleKeeps() throws Exception {
        HttpResponse<String> response = get("/single-commands/c1");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("c1", JSON.readTree(response.body()).path("ID").asString(),
                response.body());
    }

    @Test
    void toolCallShouldAnswerNullNotTheRawRowDocumentWhenTheStatementFindsNoRow()
            throws Exception {
        McpSchema.CallToolResult result = callTool("get-command", "none");

        assertFalse(Boolean.TRUE.equals(result.isError()), text(result));
        assertEquals("null", text(result));
    }

    @Test
    void restStepsWithoutMappingsShouldStillAnswerTheLastResult() throws Exception {
        HttpResponse<String> response = get("/step-commands/c1");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("Ship", JSON.readTree(response.body()).path("rows").get(0).path("NAME")
                .asString(), "a named output without a mapping maps nothing: " + response.body());
    }

    @Test
    void toolStepsWithoutMappingsShouldStillAnswerTheLastResult() throws Exception {
        McpSchema.CallToolResult result = callTool("step-command", "c1");

        assertFalse(Boolean.TRUE.equals(result.isError()), text(result));
        assertTrue(text(result).contains("Ship"), text(result));
    }

    @Test
    void toolCallShouldAnswerAnErrorWhenASelectSingleOnTheRowsFindsNone() throws Exception {
        McpSchema.CallToolResult result = callTool("find-command", "none");

        assertTrue(Boolean.TRUE.equals(result.isError()), text(result));
        assertEquals("No result matches the request", text(result));
    }
}
