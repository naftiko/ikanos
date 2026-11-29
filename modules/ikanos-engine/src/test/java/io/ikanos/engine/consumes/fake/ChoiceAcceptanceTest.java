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
package io.ikanos.engine.consumes.fake;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;

/**
 * The memo's Issue triage case through a whole capability: a bug becomes an incident page, a
 * feature a roadmap row, anything else a request for details; three paths, by nesting a choice
 * in else.
 */
class ChoiceAcceptanceTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String CAPABILITY = """
            ikanos: "%s"
            capability:
              consumes:
                - type: fake
                  namespace: triage
                  operations:
                    create-incident-page:
                      outputParameters: []
                    add-roadmap-row:
                      outputParameters: []
                    ask-for-details:
                      outputParameters: []
                  responses:
                    create-incident-page: '{"routed":"incident"}'
                    add-roadmap-row: '{"routed":"roadmap"}'
                    ask-for-details: '{"routed":"details"}'
              aggregates:
                - namespace: issues
                  flows:
                    route:
                      description: Route a new issue
                      inputParameters:
                        issue:
                          type: object
                          description: The issue
                      steps:
                        - name: route
                          type: choice
                          if: "issue.label == 'bug'"
                          then:
                            type: call
                            what: triage.create-incident-page
                          else:
                            type: choice
                            if: "issue.label == 'feature'"
                            then:
                              type: call
                              what: triage.add-roadmap-row
                            else:
                              type: call
                              what: triage.ask-for-details
                      mappings:
                        - target: routed
                          value: $.route.routed
                      outputParameters:
                        routed:
                          type: string
              exposes:
                - type: mcp
                  address: localhost
                  port: 0
                  namespace: issues-mcp
                  description: Issue tools
                  tools:
                    route:
                      description: Route a new issue
                      ref: issues.route
            """.formatted(IKANOS);

    @BeforeEach
    void setUp() {
        FakeClientAdapter.CALLS.clear();
    }

    @ParameterizedTest
    @CsvSource({"bug, incident", "feature, roadmap", "question, details"})
    void aChoiceShouldRunExactlyOnePath(String label, String routed) throws Exception {
        Capability capability = new Capability(
                IkanosMappers.lenientYaml().readValue(CAPABILITY, IkanosSpec.class));
        McpServerAdapter mcp = (McpServerAdapter) capability.getServerAdapters().get(0);

        McpSchema.CallToolResult result = mcp.getToolHandler().handleToolCall("route",
                Map.of("issue", Map.of("label", label)));

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        JsonNode payload = IkanosMappers.json().readTree(
                ((McpSchema.TextContent) result.content().get(0)).text());
        assertEquals(routed, payload.path("routed").asString());
        assertEquals(1, FakeClientAdapter.CALLS.size(), "one path, one call");
    }

    /**
     * An MCP tool whose last step is a choice and that has no mappings answers the output of the
     * path it took, rather than failing with no response.
     */
    @Test
    void aToolEndingOnAChoiceWithoutMappingsShouldAnswerThePathOutput() throws Exception {
        String mappings = """
                      mappings:
                        - target: routed
                          value: $.route.routed
                      outputParameters:
                        routed:
                          type: string
            """;
        assertTrue(CAPABILITY.contains(mappings), CAPABILITY);
        Capability capability = new Capability(IkanosMappers.lenientYaml().readValue(
                CAPABILITY.replace(mappings, ""), IkanosSpec.class));
        McpServerAdapter mcp = (McpServerAdapter) capability.getServerAdapters().get(0);

        McpSchema.CallToolResult result = mcp.getToolHandler().handleToolCall("route",
                Map.of("issue", Map.of("label", "bug")));

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        JsonNode payload = IkanosMappers.json().readTree(
                ((McpSchema.TextContent) result.content().get(0)).text());
        assertEquals("incident", payload.path("routed").asString());
    }

    /** A flow that reads a ticket, then runs a call with a plain-text answer for a bug only. */
    private static final String PLAIN_TEXT_PATH = """
            ikanos: "%s"
            capability:
              consumes:
                - type: fake
                  namespace: triage
                  operations:
                    read-ticket:
                      outputParameters: []
                    page-on-call:
                      outputParameters: []
                  responses:
                    read-ticket: '{"ticket":"t-1"}'
                    page-on-call: 'paged'
                  mediaTypes:
                    page-on-call: text/plain
              aggregates:
                - namespace: issues
                  flows:
                    page:
                      description: Page the on-call engineer for a bug
                      inputParameters:
                        issue:
                          type: object
                          description: The issue
                      steps:
                        - name: ticket
                          type: call
                          what: triage.read-ticket
                        - name: route
                          type: choice
                          if: "issue.label == 'bug'"
                          then:
                            type: call
                            what: triage.page-on-call
              exposes:
                - type: mcp
                  address: localhost
                  port: 0
                  namespace: issues-mcp
                  description: Issue tools
                  tools:
                    page:
                      description: Page the on-call engineer for a bug
                      ref: issues.page
            """.formatted(IKANOS);

    private static McpSchema.CallToolResult page(String label) throws Exception {
        Capability capability = new Capability(
                IkanosMappers.lenientYaml().readValue(PLAIN_TEXT_PATH, IkanosSpec.class));
        McpServerAdapter mcp = (McpServerAdapter) capability.getServerAdapters().get(0);
        return mcp.getToolHandler().handleToolCall("page", Map.of("issue", Map.of("label", label)));
    }

    /**
     * A tool ending on a choice whose path answers a body with no JSON output answers that
     * body, as when the call is the tool's last step itself.
     */
    @Test
    void aToolEndingOnAChoiceShouldAnswerAPathBodyWithNoJsonOutput() throws Exception {
        McpSchema.CallToolResult result = page("bug");

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertEquals("paged", ((McpSchema.TextContent) result.content().get(0)).text());
    }

    /**
     * A tool ending on a choice that runs no path answers the step before it, as when the
     * choice's step were skipped by its onlyIf.
     */
    @Test
    void aToolEndingOnAChoiceThatRunsNoPathShouldAnswerTheStepBefore() throws Exception {
        McpSchema.CallToolResult result = page("question");

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertTrue(((McpSchema.TextContent) result.content().get(0)).text().contains("t-1"),
                String.valueOf(result));
    }

    private static McpSchema.CallToolResult page(String yaml, String label) throws Exception {
        Capability capability = new Capability(
                IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        McpServerAdapter mcp = (McpServerAdapter) capability.getServerAdapters().get(0);
        return mcp.getToolHandler().handleToolCall("page", Map.of("issue", Map.of("label", label)));
    }

    private static final String THEN_CALL = """
                          then:
                            type: call
                            what: triage.page-on-call
            """;

    @Test
    void aToolEndingOnAChoiceWhosePathEndsShouldAnswerTheStepBefore() throws Exception {
        assertTrue(PLAIN_TEXT_PATH.contains(THEN_CALL), PLAIN_TEXT_PATH);
        McpSchema.CallToolResult result = page(PLAIN_TEXT_PATH.replace(THEN_CALL, """
                          then:
                            type: end
            """), "bug");

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertTrue(((McpSchema.TextContent) result.content().get(0)).text().contains("t-1"),
                String.valueOf(result));
    }

    @Test
    void aToolEndingOnAChoiceWhosePathStepIsSkippedShouldAnswerTheStepBefore()
            throws Exception {
        McpSchema.CallToolResult result = page(PLAIN_TEXT_PATH.replace(THEN_CALL, """
                          then:
                            type: call
                            what: triage.page-on-call
                            onlyIf: "issue.urgent == true"
            """), "bug");

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertTrue(((McpSchema.TextContent) result.content().get(0)).text().contains("t-1"),
                String.valueOf(result));
    }

    @Test
    void theIfOfAChoiceShouldBeBoundByTheControlPortLimit() throws Exception {
        String costly = "[1, 2, 3, 4, 5, 6, 7, 8, 9, 10].exists(a,"
                + " [1, 2, 3, 4, 5, 6, 7, 8, 9, 10].exists(b, a * b == 1000))";
        assertTrue(CAPABILITY.contains("if: \"issue.label == 'bug'\""), CAPABILITY);
        String yaml = CAPABILITY.replace("if: \"issue.label == 'bug'\"",
                "if: \"" + costly + "\"") + """
                    - type: control
                      address: localhost
                      port: 0
                      management:
                        guards:
                          evaluationLimit: 50
                """;
        Capability capability = new Capability(
                IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        McpServerAdapter mcp = (McpServerAdapter) capability.getServerAdapters().get(0);

        String failure;
        try {
            McpSchema.CallToolResult result = mcp.getToolHandler().handleToolCall("route",
                    Map.of("issue", Map.of("label", "bug")));
            failure = Boolean.TRUE.equals(result.isError()) ? String.valueOf(result.content())
                    : "no failure";
        } catch (Exception e) {
            StringBuilder messages = new StringBuilder();
            for (Throwable t = e; t != null; t = t.getCause()) {
                messages.append(t.getMessage()).append(" | ");
            }
            failure = messages.toString();
        }

        assertTrue(failure.contains("evaluated more than 50 sub-expressions"), failure);
    }
}
