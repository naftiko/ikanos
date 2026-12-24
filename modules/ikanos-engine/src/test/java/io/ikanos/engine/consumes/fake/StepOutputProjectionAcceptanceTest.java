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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.data.Status;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.handler.PromptsGetHandler;
import io.ikanos.engine.exposes.mcp.model.HandlerFailureResult;
import io.ikanos.engine.exposes.mcp.model.HandlerResult;
import io.ikanos.engine.exposes.mcp.model.JsonRpcError;
import io.ikanos.engine.exposes.rest.ResourceRestlet;
import io.ikanos.engine.exposes.rest.RestServerAdapter;
import io.ikanos.engine.util.OutputSelectionException;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;

/**
 * A call step that shapes its own result with {@code outputParameters} (#1463): one MCP tool picks
 * its upstream call from a {@code method} input, and each guarded step projects its answer as a
 * call-mode tool would, so the tool answers a few fields per item rather than the raw lists.
 */
class StepOutputProjectionAcceptanceTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String CAPABILITY = """
            ikanos: "%s"
            capability:
              consumes:
                - type: fake
                  namespace: github
                  operations:
                    get-pull-request:
                      outputParameters: []
                    get-pull-request-files:
                      outputParameters: []
                    get-pull-request-commits:
                      outputParameters: []
                    get-user:
                      outputParameters: []
                  responses:
                    get-pull-request: '{"number":7,"user":{"login":"octocat","id":1},"url":"u"}'
                    get-pull-request-files: >-
                      [{"filename":"a.java","status":"added","patch":"@@ +1","blob_url":"b1"},
                      {"filename":"b.java","status":"removed","patch":"@@ -1","blob_url":"b2"}]
                    get-pull-request-commits: >-
                      [{"sha":"c1","commit":{"message":"fix"},"author":{"login":"octocat"},
                      "url":"u1"}]
                    get-user: '{"login":"{{login}}","name":"The Octocat","url":"u2"}'
              exposes:
                - type: mcp
                  address: localhost
                  port: 0
                  namespace: github-mcp
                  description: Pull request tools
                  definitions:
                    schemas:
                      commit:
                        type: object
                        properties:
                          sha: { type: string }
                          message: { type: string }
                    mappingSets:
                      commit:
                        sha: "$.sha"
                        message: "$.commit.message"
                  tools:
                    pull-request-read:
                      description: Read a pull request
                      inputParameters:
                        method:
                          type: string
                          description: What to read
                      steps:
                        - name: files
                          type: call
                          what: github.get-pull-request-files
                          onlyIf: "method == 'get_files'"
                          outputParameters:
                            - type: array
                              mapping: "$."
                              items:
                                type: object
                                properties:
                                  filename: { type: string, mapping: "$.filename" }
                                  status: { type: string, mapping: "$.status" }
                        - name: commits
                          type: call
                          what: github.get-pull-request-commits
                          onlyIf: "method == 'get_commits'"
                          outputParameters:
                            - type: array
                              mapping: "$."
                              items:
                                schema: commit
                                mappingSets: [commit]
                    pull-request-author:
                      description: Read the author of a pull request
                      steps:
                        - name: pull
                          type: call
                          what: github.get-pull-request
                          outputParameters:
                            - type: object
                              properties:
                                author: { type: string, mapping: "$.user.login" }
                        - name: user
                          type: call
                          what: github.get-user
                          with:
                            login: "{{pull.author}}"
                      mappings:
                        - target: author
                          value: $.pull.author
                        - target: name
                          value: $.user.name
                      outputParameters:
                        - name: author
                          type: string
                        - name: name
                          type: string
            """.formatted(IKANOS);

    @BeforeEach
    void setUp() {
        FakeClientAdapter.CALLS.clear();
    }

    private static McpServerAdapter mcp(String yaml) throws Exception {
        Capability capability = new Capability(
                IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
        return (McpServerAdapter) capability.getServerAdapters().get(0);
    }

    private static JsonNode answer(McpSchema.CallToolResult result) throws Exception {
        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        return IkanosMappers.json().readTree(
                ((McpSchema.TextContent) result.content().get(0)).text());
    }

    @Test
    void guardedStepsShouldAnswerTheirOwnProjectedListsWhenTheToolHasNoMappings()
            throws Exception {
        McpServerAdapter mcp = mcp(CAPABILITY);

        JsonNode files = answer(mcp.getToolHandler().handleToolCall("pull-request-read",
                Map.of("method", "get_files")));
        JsonNode commits = answer(mcp.getToolHandler().handleToolCall("pull-request-read",
                Map.of("method", "get_commits")));

        assertEquals(IkanosMappers.json().readTree("""
                [{"filename":"a.java","status":"added"},
                 {"filename":"b.java","status":"removed"}]"""), files);
        assertEquals(IkanosMappers.json().readTree("""
                [{"sha":"c1","message":"fix"}]"""), commits);
        assertEquals(2, FakeClientAdapter.CALLS.size(), "one guarded call per tool call");
    }

    @Test
    void laterStepShouldReadTheProjectedFieldWhenAStepShapesItsOutput() throws Exception {
        McpServerAdapter mcp = mcp(CAPABILITY);

        JsonNode payload = answer(mcp.getToolHandler().handleToolCall("pull-request-author",
                Map.of()));

        assertEquals("octocat", FakeClientAdapter.CALLS.get(1).get("login"));
        assertEquals("octocat", payload.path("author").asString());
        assertEquals("The Octocat", payload.path("name").asString());
    }

    @Test
    void loadShouldFailWhenAStepOutputNamesAnUnknownSchema() {
        String yaml = CAPABILITY.replace("schema: commit\n", "schema: commits\n");
        assertTrue(!yaml.equals(CAPABILITY), "the schema reference is replaced");

        Exception e = assertThrows(Exception.class, () -> mcp(yaml));

        assertTrue(String.valueOf(e.getMessage()).contains("step 'commits'"),
                String.valueOf(e.getMessage()));
    }

    /**
     * An MCP tool, an MCP prompt and a REST operation whose one step selects from the files of a
     * pull request:
     * {@code single} or {@code first}, as the {@code %s} placeholder says, of the renamed files,
     * which there are none of.
     */
    private static final String SELECTING = """
            ikanos: "%s"
            capability:
              consumes:
                - type: fake
                  namespace: github
                  operations:
                    get-pull-request-files:
                      outputParameters: []
                  responses:
                    get-pull-request-files: >-
                      [{"filename":"a.java","status":"added"},
                      {"filename":"b.java","status":"removed"}]
              exposes:
                - type: mcp
                  address: localhost
                  port: 0
                  namespace: github-mcp
                  description: Pull request tools
                  tools:
                    renamed-file:
                      description: The renamed file of a pull request
                      steps:
                        - name: files
                          type: call
                          what: github.get-pull-request-files
                          outputParameters:
                            - type: object
                              mapping: "$[?(@.status == 'renamed')]"
                              select: %s
                  prompts:
                    renamed-file:
                      title: Renamed file
                      description: Review the renamed file of a pull request
                      steps:
                        - name: files
                          type: call
                          what: github.get-pull-request-files
                          outputParameters:
                            - type: object
                              mapping: "$[?(@.status == 'renamed')]"
                              select: %s
                      template:
                        - role: user
                          content: "Review {{files.filename}}."
                - type: rest
                  address: localhost
                  port: 0
                  namespace: github-rest
                  resources:
                    - path: /renamed
                      name: renamed
                      operations:
                        - method: GET
                          name: renamed-file
                          steps:
                            - name: files
                              type: call
                              what: github.get-pull-request-files
                              outputParameters:
                                - type: object
                                  mapping: "$[?(@.status == 'renamed')]"
                                  select: %s
            """;

    private static Capability selecting(String select) throws Exception {
        return new Capability(IkanosMappers.lenientYaml().readValue(
                SELECTING.formatted(IKANOS, select, select, select), IkanosSpec.class));
    }

    private static Response get(Capability capability, String path) {
        RestServerAdapter adapter = (RestServerAdapter) capability.getServerAdapters().get(1);
        RestServerSpec spec = (RestServerSpec) adapter.getSpec();
        ResourceRestlet restlet = new ResourceRestlet(capability, spec,
                spec.getResources().values().stream()
                        .filter(r -> path.equals(r.getPath())).findFirst().orElseThrow());
        Request request = new Request(Method.GET, "http://localhost" + path);
        Response response = new Response(request);
        restlet.handle(request, response);
        return response;
    }

    @Test
    void toolShouldAnswerTheSelectionErrorWhenASingleStepProjectionMatchesNothing()
            throws Exception {
        McpServerAdapter mcp = (McpServerAdapter) selecting("single").getServerAdapters().get(0);

        McpSchema.CallToolResult result =
                mcp.getToolHandler().handleToolCall("renamed-file", Map.of());

        assertTrue(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertEquals(new OutputSelectionException(0).getMessage(),
                ((McpSchema.TextContent) result.content().get(0)).text());
    }

    @Test
    void promptShouldAnswerInvalidParamsWhenASingleStepProjectionMatchesNothing()
            throws Exception {
        McpServerAdapter mcp = (McpServerAdapter) selecting("single").getServerAdapters().get(0);
        PromptsGetHandler handler = new PromptsGetHandler(mcp, List.of(), List.of(), List.of());

        HandlerResult result = handler.handle(IkanosMappers.json().readTree("""
                {"jsonrpc":"2.0","id":1,"method":"prompts/get",
                 "params":{"name":"renamed-file"}}"""));

        HandlerFailureResult failure = assertInstanceOf(HandlerFailureResult.class, result);
        assertEquals(JsonRpcError.INVALID_PARAMS, failure.rpcError());
        assertTrue(failure.body().toString().contains("No result matches the request"),
                failure.body().toString());
    }

    @Test
    void operationShouldAnswerNotFoundWhenASingleStepProjectionMatchesNothing()
            throws Exception {
        Response response = get(selecting("single"), "/renamed");

        assertEquals(Status.CLIENT_ERROR_NOT_FOUND, response.getStatus());
        assertEquals(new OutputSelectionException(0).getMessage(),
                response.getEntity().getText());
    }

    @Test
    void toolShouldAnswerTheSelectionErrorWhenAStepOfACalledFlowMatchesNothing()
            throws Exception {
        McpServerAdapter mcp = mcp("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: fake
                      namespace: github
                      operations:
                        get-pull-request-files:
                          outputParameters: []
                      responses:
                        get-pull-request-files: >-
                          [{"filename":"a.java","status":"added"},
                          {"filename":"b.java","status":"removed"}]
                  aggregates:
                    - namespace: pulls
                      flows:
                        renamed-file:
                          description: The renamed file of a pull request
                          steps:
                            - name: files
                              type: call
                              what: github.get-pull-request-files
                              outputParameters:
                                - type: object
                                  mapping: "$[?(@.status == 'renamed')]"
                                  select: single
                  exposes:
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: github-mcp
                      description: Pull request tools
                      tools:
                        renamed-file:
                          description: The renamed file of a pull request
                          steps:
                            - name: renamed
                              type: call
                              what: pulls.renamed-file
                """.formatted(IKANOS));

        McpSchema.CallToolResult result =
                mcp.getToolHandler().handleToolCall("renamed-file", Map.of());

        assertTrue(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertEquals(new OutputSelectionException(0).getMessage(),
                ((McpSchema.TextContent) result.content().get(0)).text());
    }

    @Test
    void toolShouldAnswerNullWhenAStepSelectionKeepsNothing() throws Exception {
        McpServerAdapter mcp = (McpServerAdapter) selecting("first").getServerAdapters().get(0);

        McpSchema.CallToolResult result =
                mcp.getToolHandler().handleToolCall("renamed-file", Map.of());

        assertFalse(Boolean.TRUE.equals(result.isError()), String.valueOf(result));
        assertEquals(1, result.content().size(), String.valueOf(result));
        assertEquals("null", ((McpSchema.TextContent) result.content().get(0)).text());
    }

    @Test
    void operationShouldAnswerNullWhenAStepSelectionKeepsNothing() throws Exception {
        Response response = get(selecting("first"), "/renamed");

        assertEquals(Status.SUCCESS_OK, response.getStatus());
        assertEquals("null", response.getEntity().getText());
    }

    @Test
    void toolShouldFailRatherThanAnswerTheRawResponseWhenAStepProjectionIsTooLarge()
            throws Exception {
        // One large value placed under many properties passes the mapped-output bound
        String blob = "x".repeat(2 * 1024 * 1024);
        StringBuilder properties = new StringBuilder();
        for (int i = 0; i < 10; i++) {
            properties.append("                        copy").append(i)
                    .append(": { type: string, mapping: \"$.blob\" }\n");
        }
        String yaml = """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: fake
                      namespace: store
                      operations:
                        get-blob:
                          outputParameters: []
                      responses:
                        get-blob: '{"blob":"%s"}'
                  exposes:
                    - type: mcp
                      address: localhost
                      port: 0
                      namespace: store-mcp
                      description: Store tools
                      tools:
                        copies:
                          description: Copies of a blob
                          steps:
                            - name: blob
                              type: call
                              what: store.get-blob
                              outputParameters:
                                - type: object
                                  properties:
                %s""".formatted(IKANOS, blob, properties);
        McpServerAdapter mcp = mcp(yaml);

        McpSchema.CallToolResult result = mcp.getToolHandler().handleToolCall("copies", Map.of());

        assertTrue(Boolean.TRUE.equals(result.isError()), "the projection is refused");
        String text = ((McpSchema.TextContent) result.content().get(0)).text();
        assertFalse(text.contains(blob.substring(0, 1024)), "the raw response is not answered");
    }
}
