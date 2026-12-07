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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import io.modelcontextprotocol.spec.McpSchema;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * A direct {@code call:} applies the consumed operation's own {@code outputParameters} when the
 * MCP tool or resource declares none, as a step would (#1321).
 */
class McpOperationOutputParametersIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();

    private static final String USER = """
            {"user": {"id": "42", "profile": {"name": "Alice", "region": "eu"}}, "meta": {"page": 1}}
            """;

    private static Component upstream;
    private static ToolHandler tools;
    private static ResourceHandler resources;

    @BeforeAll
    static void start() throws Exception {
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, 0);
        upstream.getDefaultHost().attach("/user", answering(Status.SUCCESS_OK, USER));
        upstream.getDefaultHost().attach("/failing",
                answering(Status.SERVER_ERROR_INTERNAL, "{\"error\": \"boom\"}"));
        upstream.start();
        int port = upstream.getServers().get(0).getActualPort();

        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  aggregates:
                    - namespace: agg
                      flows:
                        get-user:
                          description: "Get the user"
                          call: up.get-user
                        user-steps:
                          description: "Get the user in steps"
                          steps:
                            - type: call
                              name: fetch
                              what: up.get-user
                        over-steps:
                          description: "A single call to a flow with steps"
                          call: agg.user-steps
                        over-single:
                          description: "A single call to a single-call flow"
                          call: agg.get-user
                  consumes:
                    - namespace: up
                      type: http
                      baseUri: "http://localhost:%d"
                      resources:
                        user:
                          path: "/user"
                          operations:
                            get-user:
                              method: GET
                              outputParameters:
                                name: { type: string, value: $.user.profile.name }
                                region: { type: string, value: $.user.profile.region }
                            get-raw-user:
                              method: GET
                        failing:
                          path: "/failing"
                          operations:
                            get-failing:
                              method: GET
                              outputParameters:
                                error: { type: string, value: $.error }
                  exposes:
                    - type: mcp
                      port: 0
                      namespace: users-mcp
                      tools:
                        operation-output:
                          description: "Operation's outputParameters"
                          call: up.get-user
                        own-output:
                          description: "Tool's own outputParameters"
                          call: up.get-user
                          outputParameters:
                            - type: string
                              mapping: $.user.id
                        raw-output:
                          description: "No outputParameters anywhere"
                          call: up.get-raw-user
                        failing-output:
                          description: "Upstream error"
                          call: up.get-failing
                        steps-output:
                          description: "Steps keep the last raw result"
                          steps:
                            - type: call
                              name: fetch
                              what: up.get-user
                        ref-output:
                          description: "Single-call flow"
                          ref: agg.get-user
                        ref-over-steps:
                          description: "Single-call flow over a flow with steps"
                          ref: agg.over-steps
                        ref-over-single:
                          description: "Single-call flow over a single-call flow"
                          ref: agg.over-single
                      resources:
                        operation-resource:
                          uri: "users://operation"
                          description: "Operation's outputParameters"
                          call: up.get-user
                        raw-resource:
                          uri: "users://raw"
                          description: "No outputParameters anywhere"
                          call: up.get-raw-user
                """.formatted(VersionHelper.getSchemaVersion(), port), IkanosSpec.class);
        Capability capability = new Capability(spec);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        tools = new ToolHandler(capability, mcp.getTools());
        resources = new ResourceHandler(capability, mcp.getResources(), mcp.getNamespace());
    }

    @AfterAll
    static void stop() throws Exception {
        upstream.stop();
    }

    @Test
    void toolWithoutOutputParametersShouldGetTheOperationOutputParameters() throws Exception {
        McpSchema.CallToolResult result = tools.handleToolCall("operation-output", Map.of());

        assertFalse(result.isError());
        assertEquals(JSON.readTree("{\"name\": \"Alice\", \"region\": \"eu\"}"),
                JSON.readTree(text(result)));
        assertNull(result.structuredContent(), "the tool declares no output schema");
    }

    @Test
    void toolOutputParametersShouldWinOverTheOperationOnes() throws Exception {
        McpSchema.CallToolResult result = tools.handleToolCall("own-output", Map.of());

        assertFalse(result.isError());
        assertEquals("\"42\"", text(result));
    }

    @Test
    void toolShouldGetTheRawDocumentWhenNoOutputParametersAreDeclared() throws Exception {
        McpSchema.CallToolResult result = tools.handleToolCall("raw-output", Map.of());

        assertFalse(result.isError());
        assertEquals(JSON.readTree(USER), JSON.readTree(text(result)));
    }

    @Test
    void toolShouldGetTheRawErrorBodyWhenTheUpstreamFails() throws Exception {
        McpSchema.CallToolResult result = tools.handleToolCall("failing-output", Map.of());

        assertTrue(result.isError());
        assertEquals(JSON.readTree("{\"error\": \"boom\"}"), JSON.readTree(text(result)));
    }

    @Test
    void toolWithStepsShouldStillGetTheLastRawResult() throws Exception {
        McpSchema.CallToolResult result = tools.handleToolCall("steps-output", Map.of());

        assertFalse(result.isError());
        assertEquals(JSON.readTree(USER), JSON.readTree(text(result)));
    }

    @Test
    void toolReferencingASingleCallFlowShouldGetTheOperationOutputParameters()
            throws Exception {
        McpSchema.CallToolResult result = tools.handleToolCall("ref-output", Map.of());

        assertFalse(result.isError());
        assertEquals(JSON.readTree("{\"name\": \"Alice\", \"region\": \"eu\"}"),
                JSON.readTree(text(result)));
    }

    @Test
    void toolReferencingAFlowThatCallsAStepsFlowShouldGetTheRawDocument() throws Exception {
        McpSchema.CallToolResult result = tools.handleToolCall("ref-over-steps", Map.of());

        assertFalse(result.isError());
        assertEquals(JSON.readTree(USER), JSON.readTree(text(result)));
    }

    @Test
    void toolReferencingAFlowThatCallsASingleCallFlowShouldGetTheOperationOutputParameters()
            throws Exception {
        McpSchema.CallToolResult result = tools.handleToolCall("ref-over-single", Map.of());

        assertFalse(result.isError());
        assertEquals(JSON.readTree("{\"name\": \"Alice\", \"region\": \"eu\"}"),
                JSON.readTree(text(result)));
    }

    @Test
    void resourceWithoutOutputParametersShouldGetTheOperationOutputParameters()
            throws Exception {
        List<ResourceHandler.ResourceContent> contents = resources.read("users://operation");

        assertEquals(1, contents.size());
        assertEquals(JSON.readTree("{\"name\": \"Alice\", \"region\": \"eu\"}"),
                JSON.readTree(contents.get(0).text));
    }

    @Test
    void resourceShouldGetTheRawDocumentWhenNoOutputParametersAreDeclared() throws Exception {
        List<ResourceHandler.ResourceContent> contents = resources.read("users://raw");

        assertEquals(1, contents.size());
        JsonNode document = JSON.readTree(contents.get(0).text);
        assertEquals(JSON.readTree(USER), document);
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private static Restlet answering(Status status, String body) {
        return new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                response.setStatus(status);
                response.setEntity(body, MediaType.APPLICATION_JSON);
            }
        };
    }
}
