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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
 * An MCP tool answers an error result from its output with {@code errorWhen} (#1546), on an
 * in-process HSQLDB database. The rules-engine case of {@link SqlResponseSelectionIntegrationTest}:
 * a database function that answers a refusal as a row, {@code {ok: false, errors: [...]}}, which
 * the engine reads as a successful SQL call, gives {@code isError: true} with that output as
 * text and no {@code structuredContent}, in {@code call:}, {@code steps:} and {@code ref:} mode.
 * Also {@code output == null} with no row, a guard that fails, and a tool without
 * {@code errorWhen}.
 */
class SqlToolErrorWhenIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private Connection keepAlive;
    private Capability capability;

    @BeforeEach
    void setUp() throws Exception {
        String url = "jdbc:hsqldb:mem:" + UUID.randomUUID();
        keepAlive = DriverManager.getConnection(url, "SA", "");
        try (Statement ddl = keepAlive.createStatement()) {
            ddl.execute(SqlResponseSelectionIntegrationTest.APPLY_COMMAND);
            ddl.execute("create table commands (id varchar(10) primary key, name varchar(40))");
            ddl.execute("insert into commands values ('c1', 'Ship')");
        }
        capability = new Capability(YAML.readValue(yaml(url), IkanosSpec.class));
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

    private static String yaml(String url) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: sql
                      namespace: rules
                      description: Rules database.
                      discovery: "off"
                      connection:
                        url: "%s"
                        username: SA
                        password: ""
                      procedures:
                        apply-command:
                          description: Applies a command; a refusal is a row too.
                          statement: select * from table(apply_command({{command}}))
                          inputParameters:
                            command: { type: string }
                        get-command:
                          description: One command.
                          statement: >-
                            select id as "id", name as "name" from commands where id = {{id}}
                          inputParameters:
                            id: { type: string }
                  aggregates:
                    - namespace: commands
                      flows:
                        apply-command:
                          description: Applies a command, through a flow.
                          inputParameters:
                            command: { type: string, description: The command }
                          call: rules.apply-command
                          with:
                            command: "{{command}}"
                          outputParameters:
                            - type: object
                              mapping: $.rows[0]
                  exposes:
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: rules-mcp
                      description: Rules tools
                      tools:
                        apply-command:
                          description: Applies a command, or answers why a rule refused it
                          inputParameters:
                            command: { type: string, required: true, description: The command }
                          call: rules.apply-command
                          with:
                            command: "{{command}}"
                          errorWhen: "output.ok == false"
                          outputParameters:
                            - type: object
                              properties:
                                ok: { type: boolean, mapping: "$.rows[0].ok" }
                                errors: { type: array, mapping: "$.rows[0].errors" }
                                result: { type: string, mapping: "$.rows[0].result" }
                        apply-command-as-is:
                          description: Applies a command, a refusal answered as a success
                          inputParameters:
                            command: { type: string, required: true, description: The command }
                          call: rules.apply-command
                          with:
                            command: "{{command}}"
                          outputParameters:
                            - type: object
                              properties:
                                ok: { type: boolean, mapping: "$.rows[0].ok" }
                                errors: { type: array, mapping: "$.rows[0].errors" }
                                result: { type: string, mapping: "$.rows[0].result" }
                        get-command:
                          description: One command, or an error when there is none
                          inputParameters:
                            id: { type: string, required: true, description: Command id }
                          call: rules.get-command
                          with:
                            id: "{{id}}"
                          errorWhen: "output == null"
                          outputParameters:
                            - type: object
                              mapping: $.rows[0]
                        step-raw:
                          description: Applies a command through a step, mapping nothing
                          inputParameters:
                            command: { type: string, required: true, description: The command }
                          steps:
                            - name: apply
                              type: call
                              what: rules.apply-command
                              with:
                                command: "{{command}}"
                          errorWhen: "outcome.apply == 'success' && output.rows[0].ok == false"
                        step-command:
                          description: Applies a command, then reads it, unless refused
                          inputParameters:
                            command: { type: string, required: true, description: The command }
                          steps:
                            - name: apply
                              type: call
                              what: rules.apply-command
                              with:
                                command: "{{command}}"
                            - name: check
                              type: choice
                              if: "apply.rows[0].ok == false"
                              then:
                                type: end
                            - name: lookup
                              type: call
                              what: rules.get-command
                              with:
                                id: c1
                          errorWhen: "outcome.apply == 'success' && apply.rows[0].ok == false"
                          mappings:
                            - target: errors
                              value: $.apply.rows[0].errors
                            - target: result
                              value: $.apply.rows[0].result
                            - target: name
                              value: $.lookup.rows[0].name
                          outputParameters:
                            errors: { type: array }
                            result: { type: string }
                            name: { type: string }
                        flow-command:
                          description: Applies a command, through a flow
                          ref: commands.apply-command
                          errorWhen: "output.ok == false && command == 'refuse'"
                        failing-guard:
                          description: Applies a command, with a guard that cannot be evaluated
                          inputParameters:
                            command: { type: string, required: true, description: The command }
                          call: rules.apply-command
                          with:
                            command: "{{command}}"
                          errorWhen: "int(output.result) > 0"
                          outputParameters:
                            - type: object
                              mapping: $.rows[0]
                """.formatted(VersionHelper.getSchemaVersion(), url);
    }

    private McpSchema.CallToolResult callTool(String tool, Map<String, Object> arguments)
            throws Exception {
        McpServerAdapter mcp = capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).map(McpServerAdapter.class::cast)
                .findFirst().orElseThrow();
        return mcp.getToolHandler().handleToolCall(tool, arguments);
    }

    private static String text(McpSchema.CallToolResult result) {
        assertEquals(1, result.content().size(), result.content().toString());
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private static boolean isError(McpSchema.CallToolResult result) {
        return Boolean.TRUE.equals(result.isError());
    }

    @Test
    void callToolShouldAnswerARefusalRowAsAnErrorResultWithItsOutput() throws Exception {
        McpSchema.CallToolResult result = callTool("apply-command", Map.of("command", "refuse"));

        assertTrue(isError(result), text(result));
        assertNull(result.structuredContent());
        JsonNode output = JSON.readTree(text(result));
        assertFalse(output.get("ok").asBoolean());
        assertEquals("quantity must be positive", output.get("errors").get(0).asString());
        assertEquals("unknown sku", output.get("errors").get(1).asString());
    }

    @Test
    void callToolShouldAnswerAnAcceptedCommandAsASuccess() throws Exception {
        McpSchema.CallToolResult result = callTool("apply-command", Map.of("command", "ship"));

        assertFalse(isError(result), text(result));
        assertNotNull(result.structuredContent(), "the tool advertises an outputSchema");
        JsonNode output = JSON.readTree(text(result));
        assertTrue(output.get("ok").asBoolean());
        assertEquals("applied ship", output.get("result").asString());
    }

    @Test
    void callToolWithoutErrorWhenShouldAnswerARefusalRowAsASuccess() throws Exception {
        McpSchema.CallToolResult result =
                callTool("apply-command-as-is", Map.of("command", "refuse"));

        assertFalse(isError(result), text(result));
        assertNotNull(result.structuredContent());
        assertFalse(JSON.readTree(text(result)).get("ok").asBoolean());
    }

    @Test
    void callToolShouldAnswerNoRowAsAnErrorResultWithTheRefusalText() throws Exception {
        McpSchema.CallToolResult result = callTool("get-command", Map.of("id", "none"));

        assertTrue(isError(result), text(result));
        assertEquals("The tool's result was refused", text(result));
        assertNull(result.structuredContent());
    }

    @Test
    void callToolShouldAnswerARowWhenThereIsOne() throws Exception {
        McpSchema.CallToolResult result = callTool("get-command", Map.of("id", "c1"));

        assertFalse(isError(result), text(result));
        assertEquals("Ship", JSON.readTree(text(result)).get("name").asString());
    }

    @Test
    void stepsToolShouldReadTheStepOutputsAndOutcomes() throws Exception {
        McpSchema.CallToolResult refused =
                callTool("step-command", Map.of("command", "refuse"));
        assertTrue(isError(refused), text(refused));
        assertNull(refused.structuredContent());
        JsonNode output = JSON.readTree(text(refused));
        assertEquals("unknown sku", output.get("errors").get(1).asString());
        assertTrue(output.get("name").isNull(), "the flow ended before the lookup");

        McpSchema.CallToolResult applied = callTool("step-command", Map.of("command", "ship"));
        assertFalse(isError(applied), text(applied));
        JsonNode body = JSON.readTree(text(applied));
        assertEquals("applied ship", body.get("result").asString());
        assertEquals("Ship", body.get("name").asString());
    }

    @Test
    void stepsToolWithoutMappingsShouldReadTheLastStepDocument() throws Exception {
        McpSchema.CallToolResult refused = callTool("step-raw", Map.of("command", "refuse"));
        assertTrue(isError(refused), text(refused));
        assertNull(refused.structuredContent());
        assertEquals("unknown sku", JSON.readTree(text(refused)).get("rows").get(0)
                .get("errors").get(1).asString());

        McpSchema.CallToolResult applied = callTool("step-raw", Map.of("command", "ship"));
        assertFalse(isError(applied), text(applied));
        assertEquals("applied ship", JSON.readTree(text(applied)).get("rows").get(0)
                .get("result").asString());
    }

    @Test
    void refToolShouldReadTheFlowOutputAndTheInputs() throws Exception {
        McpSchema.CallToolResult refused = callTool("flow-command", Map.of("command", "refuse"));
        assertTrue(isError(refused), text(refused));
        assertNull(refused.structuredContent());
        assertEquals("unknown sku",
                JSON.readTree(text(refused)).get("errors").get(1).asString());

        McpSchema.CallToolResult applied = callTool("flow-command", Map.of("command", "ship"));
        assertFalse(isError(applied), text(applied));
        assertEquals("applied ship", JSON.readTree(text(applied)).get("result").asString());
    }

    @Test
    void aGuardThatCannotBeEvaluatedShouldAnswerAGenericErrorWithAReference()
            throws Exception {
        McpSchema.CallToolResult result = callTool("failing-guard", Map.of("command", "ship"));

        assertTrue(isError(result), text(result));
        assertTrue(text(result).startsWith("Failed to evaluate the tool's errorWhen"),
                text(result));
        assertTrue(text(result).contains("reference"), text(result));
        assertFalse(text(result).contains("applied ship"), "no output in the error");
        assertFalse(text(result).contains("int("), "no guard detail in the error");
        assertNull(result.structuredContent());
    }
}
