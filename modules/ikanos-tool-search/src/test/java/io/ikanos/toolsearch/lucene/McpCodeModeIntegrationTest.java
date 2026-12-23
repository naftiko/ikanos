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
package io.ikanos.toolsearch.lucene;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Method;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.representation.StringRepresentation;
import org.restlet.resource.Finder;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.exposes.control.ControlServerAdapter;
import io.ikanos.engine.exposes.control.CodeModeResource;
import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.engine.exposes.mcp.codemode.CodeMode;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpCodeModeSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Declarative code mode end to end: an agent finds tools with {@code search-tools}, reads their
 * schemas with {@code get-schema}, and runs a flow over them with {@code run-flow}, which is
 * validated, approved up front when it needs it, and run as the caller.
 */
class McpCodeModeIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private Component upstream;
    private final AtomicInteger notifications = new AtomicInteger();
    private final AtomicInteger upstreamCalls = new AtomicInteger();
    /** Counted down when the upstream receives the call for the ship {@code slow}. */
    private final CountDownLatch slowEntered = new CountDownLatch(1);
    /** Holds the answer to the ship {@code slow} until counted down. */
    private final CountDownLatch slowReleased = new CountDownLatch(1);
    private final List<String> notified = new ArrayList<>();
    private int upstreamPort;

    @BeforeEach
    void startUpstream() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            upstreamPort = socket.getLocalPort();
        }
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                return new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        String path = request.getResourceRef().getPath();
                        upstreamCalls.incrementAndGet();
                        if (path.equals("/v1/ships/slow")) {
                            slowEntered.countDown();
                            try {
                                slowReleased.await(30, TimeUnit.SECONDS);
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                        }
                        if (Method.POST.equals(request.getMethod())) {
                            notifications.incrementAndGet();
                            synchronized (notified) {
                                notified.add(request.getEntityAsText());
                            }
                            response.setEntity("{\"sent\": true}", MediaType.APPLICATION_JSON);
                        } else if (path.equals("/v1/ships")) {
                            response.setEntity("""
                                    {"ships": [
                                      {"id": "s1", "name": "Aurora", "status": "docked"},
                                      {"id": "s2", "name": "Boreal", "status": "at-sea"}
                                    ]}""", MediaType.APPLICATION_JSON);
                        } else if (path.startsWith("/v1/ships/")) {
                            String id = path.substring("/v1/ships/".length());
                            response.setEntity("{\"id\": \"" + id + "\", \"crew\": "
                                    + ("s1".equals(id) ? 12 : 30) + "}",
                                    MediaType.APPLICATION_JSON);
                        } else {
                            response.setStatus(Status.SERVER_ERROR_INTERNAL);
                            response.setEntity("{\"error\": \"upstream detail\"}",
                                    MediaType.APPLICATION_JSON);
                        }
                    }
                };
            }
        });
        upstream.start();
    }

    @AfterEach
    void stopUpstream() throws Exception {
        slowReleased.countDown();
        upstream.stop();
    }

    private String yaml(String mode, String control, String extra) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: fleet-api
                      baseUri: "http://localhost:%d"
                      resources:
                        ships:
                          path: /v1/ships
                          operations:
                            list-ships:
                              method: GET
                        ship:
                          path: "/v1/ships/{{id}}"
                          operations:
                            get-ship:
                              method: GET
                        notifications:
                          path: /v1/notifications
                          operations:
                            send-notification:
                              method: POST
                              body: { type: json, data: { text: "{{text}}" } }
                        broken:
                          path: /v1/broken
                          operations:
                            break:
                              method: GET
                  exposes:
                    - type: mcp
                      namespace: fleet
                      port: 0
                      description: "Fleet registry tools."
                      authentication:
                        type: bearer
                        token: "mcp-token"
                      codeMode:
                        mode: %s
                        maxToolCalls: 10
                        maxLoopItems: 5
                %s
                      tools:
                        list-ships:
                          description: "List the ships of the fleet with their status."
                          hints: { readOnly: true }
                          codeMode: { dataFlow: source }
                          call: fleet-api.list-ships
                        get-ship:
                          description: "Get the crew of one ship."
                          hints: { readOnly: true }
                          codeMode: { dataFlow: none }
                          inputParameters:
                            id: { type: string, required: true, description: "Ship id." }
                          call: fleet-api.get-ship
                          with:
                            id: "{{id}}"
                        send-notification:
                          description: "Send a notification to the operations channel."
                          hints: { readOnly: false, destructive: false }
                          codeMode: { dataFlow: sink }
                          inputParameters:
                            text: { type: string, required: true, description: "Message." }
                          call: fleet-api.send-notification
                          with:
                            text: "{{text}}"
                        broken:
                          description: "A tool whose upstream always fails."
                          hints: { readOnly: true }
                          codeMode: { dataFlow: none }
                          call: fleet-api.break
                %s
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, mode, extra,
                control);
    }

    private static final String CONTROL = """
                    - type: control
                      port: 0
                      authentication:
                        type: bearer
                        token: "control-token"
                      management:
                        codeMode:
                          enabled: true
                """;

    private Capability capabilityIn(String mode) throws Exception {
        return capability(yaml(mode, CONTROL, ""));
    }

    private static Capability capability(String yaml) throws Exception {
        return new Capability(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
    }

    private static McpServerAdapter mcp(Capability capability) {
        return McpTestServer.adapterOf(capability);
    }

    private static JsonNode request(Capability capability, String method, ObjectNode params,
            boolean elicitation) {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        ObjectNode capabilities = meta.putObject("io.modelcontextprotocol/clientCapabilities");
        if (elicitation) {
            capabilities.putObject("elicitation").putObject("form");
        }
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", 1);
        body.put("method", method);
        body.set("params", params);
        return new ProtocolDispatcher(mcp(capability)).dispatch(body).responseBody();
    }

    private static JsonNode call(Capability capability, String tool, ObjectNode arguments) {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", tool);
        params.set("arguments", arguments);
        return request(capability, "tools/call", params, false).path("result");
    }

    private static ObjectNode run(String flow) {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.put("flow", flow);
        return arguments;
    }

    private static List<String> listedNames(Capability capability) {
        List<String> names = new ArrayList<>();
        request(capability, "tools/list", JSON.createObjectNode(), false).path("result")
                .path("tools").forEach(tool -> names.add(tool.path("name").asString()));
        return names;
    }

    private static final String CREW_FLOW = """
            steps:
              - {name: fleet, type: call, what: list-ships}
              - name: crews
                type: forEach
                items: fleet.ships
                as: ship
                do: {name: crew, type: call, what: get-ship, with: {id: "{{ship.id}}"}}
            mappings:
              - {target: names, value: "$.fleet.ships[*].name"}
              - {target: crews, value: $.crews}
            """;

    private static final String NOTIFY_FLOW = """
            steps:
              - {name: fleet, type: call, what: list-ships}
              - name: send
                type: call
                what: send-notification
                with: {text: "First ship: {{fleet.ships}}"}
            mappings:
              - {target: sent, value: $.send.sent}
            """;

    @Test
    void toolsListShouldListOnlyTheMetaToolsInCodeMode() throws Exception {
        assertEquals(List.of("search-tools", "get-schema", "run-flow"),
                listedNames(capabilityIn("code")));
    }

    @Test
    void toolsListShouldListTheMetaToolsThenTheToolsInHybridMode() throws Exception {
        List<String> names = listedNames(capabilityIn("hybrid"));
        assertEquals(List.of("search-tools", "get-schema", "run-flow"), names.subList(0, 3));
        assertTrue(names.containsAll(List.of("list-ships", "get-ship", "send-notification")),
                names::toString);
    }

    @Test
    void runFlowShouldAdvertiseTheMostRestrictiveHintsOfTheCallableTools() throws Exception {
        JsonNode runFlow = null;
        for (JsonNode tool : request(capabilityIn("code"), "tools/list", JSON.createObjectNode(),
                false).path("result").path("tools")) {
            if ("run-flow".equals(tool.path("name").asString())) {
                runFlow = tool;
            }
        }
        assertNotNull(runFlow);
        JsonNode annotations = runFlow.path("annotations");
        assertFalse(annotations.path("readOnlyHint").asBoolean(true), runFlow::toString);
        assertTrue(annotations.path("openWorldHint").asBoolean(false), runFlow::toString);
    }

    @Test
    void searchToolsShouldFindACallableTool() throws Exception {
        ObjectNode arguments = JSON.createObjectNode().put("query", "ships fleet status");
        JsonNode result = call(capabilityIn("code"), "search-tools", arguments);
        assertFalse(result.path("isError").asBoolean(), result::toString);
        List<String> names = new ArrayList<>();
        result.path("structuredContent").path("tools")
                .forEach(tool -> names.add(tool.path("name").asString()));
        assertTrue(names.contains("list-ships"), result::toString);
        assertFalse(names.contains("run-flow"), result::toString);
    }

    @Test
    void getSchemaShouldDescribeKnownToolsAndTreatOthersAsUnknown() throws Exception {
        ObjectNode arguments = JSON.createObjectNode();
        arguments.putArray("tools").add("get-ship").add("run-flow").add("nope");
        arguments.put("grammar", true);
        JsonNode structured = call(capabilityIn("code"), "get-schema", arguments)
                .path("structuredContent");
        assertEquals(1, structured.path("tools").size(), structured::toString);
        JsonNode getShip = structured.path("tools").get(0);
        assertEquals("get-ship", getShip.path("name").asString());
        assertTrue(getShip.path("inputSchema").path("properties").has("id"));
        assertEquals("none", getShip.path("dataFlow").asString());
        assertEquals(2, structured.path("unknown").size(), structured::toString);
        assertTrue(structured.path("grammar").asString().contains("forEach"));
    }

    @Test
    void runFlowShouldRunAFlowOverSeveralToolsAndReturnOnlyItsMappedResult()
            throws Exception {
        JsonNode result = call(capabilityIn("code"), "run-flow", run(CREW_FLOW));
        assertFalse(result.path("isError").asBoolean(), result::toString);
        JsonNode mapped = result.path("structuredContent").path("result");
        assertEquals("Aurora", mapped.path("names").get(0).asString(), result::toString);
        assertEquals(2, mapped.path("crews").size(), result::toString);
    }

    @Test
    void runFlowShouldFailAFlowWhoseMappingReturnsPastTheJsonPathLimitOfCodeMode()
            throws Exception {
        Capability capability = capability(yaml("code\n        maxJsonPathResults: 1", CONTROL,
                ""));
        assertEquals(1, mcp(capability).getCodeMode().jsonPathLimits().maxResults());
        JsonNode result = call(capability, "run-flow", run(CREW_FLOW));
        assertTrue(result.path("isError").asBoolean(), result::toString);
        assertTrue(result.toString().contains("more than 1 values"), result::toString);
    }

    @Test
    void runFlowShouldLetTheToolsItCallsMapWithinTheEnginesJsonPathLimits() throws Exception {
        // list-ships maps both names (two values), past code mode's limit of one value
        Capability capability = capability(yaml("code\n        maxJsonPathResults: 1", CONTROL,
                "").replace("""
                          call: fleet-api.list-ships
                """, """
                          call: fleet-api.list-ships
                          outputParameters:
                            - type: object
                              properties:
                                names:
                                  type: array
                                  mapping: "$.ships[*].name"
                                  items: { type: string }
                """));
        JsonNode result = call(capability, "run-flow", run("""
                steps:
                  - {name: fleet, type: call, what: list-ships}
                mappings:
                  - {target: first, value: "$.fleet.names[0]"}
                """));
        assertFalse(result.path("isError").asBoolean(), result::toString);
        assertEquals("Aurora", result.path("structuredContent").path("result").path("first")
                .asString(), result::toString);

        // The flow's own mapping of both names runs within code mode's limit
        JsonNode both = call(capability, "run-flow", run("""
                steps:
                  - {name: fleet, type: call, what: list-ships}
                mappings:
                  - {target: names, value: "$.fleet.names[*]"}
                """));
        assertTrue(both.path("isError").asBoolean(), both::toString);
        assertTrue(both.toString().contains("more than 1 values"), both::toString);
    }

    @Test
    void codeModeShouldLowerItsJsonPathLimitsToTheEnginesWhereTheEnginesAreLower()
            throws Exception {
        Capability capability = capability(yaml("code", CONTROL.replace("""
                          enabled: true
                """, """
                          enabled: true
                        jsonPath: { maxNodes: 2000000, maxResults: 1 }
                """), ""));
        CodeMode codeMode = mcp(capability).getCodeMode();
        assertEquals(1, codeMode.jsonPathLimits().maxResults());
        assertEquals(McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_NODES,
                codeMode.jsonPathLimits().maxNodes(), "the lower of the two");
        JsonNode result = call(capability, "run-flow", run(CREW_FLOW));
        assertTrue(result.path("isError").asBoolean(), result::toString);
        // The control port shows the limits runs apply
        JsonNode limits = JSON.readTree(control(capability, Method.GET, null).getEntity()
                .getText()).path("endpoints").path(0).path("limits");
        assertEquals(1, limits.path("maxJsonPathResults").asInt(), limits::toString);
        assertEquals(McpCodeModeSpec.DEFAULT_MAX_JSON_PATH_NODES,
                limits.path("maxJsonPathNodes").asInt(), limits::toString);
    }

    @Test
    void runFlowShouldRunTheGrammarExample() throws Exception {
        // The flow the grammar reference shows, with this endpoint's tools
        ObjectNode arguments = run("""
                inputParameters: [{name: status, type: string, required: true}]
                steps:
                  - {name: fleet, type: call, what: list-ships}
                  - name: crews
                    type: forEach
                    items: fleet.ships
                    as: ship
                    limit: 5
                    do: {name: crew, type: call, what: get-ship, with: {id: "{{ship.id}}"}}
                mappings:
                  - {target: names, value: "$.fleet.ships[*].name"}
                  - {target: crews, value: $.crews}
                """);
        arguments.putObject("inputs").put("status", "docked");
        JsonNode result = call(capabilityIn("code"), "run-flow", arguments);
        assertFalse(result.path("isError").asBoolean(), result::toString);
    }

    @Test
    void runFlowShouldAnswerThePlanOfADryRunWithoutCallingAnyTool() throws Exception {
        ObjectNode arguments = run(NOTIFY_FLOW);
        arguments.put("dryRun", true);
        JsonNode result = call(capabilityIn("code"), "run-flow", arguments);
        JsonNode plan = result.path("structuredContent");
        assertEquals(64, plan.path("hash").asString().length(), result::toString);
        assertEquals(2, plan.path("worstCaseToolCalls").asInt());
        assertEquals(1, plan.path("approvals").size(), result::toString);
        assertEquals(0, notifications.get());
    }

    @Test
    void runFlowShouldAnswerTheProblemsOfARefusedFlow() throws Exception {
        JsonNode result = call(capabilityIn("code"), "run-flow",
                run("steps:\n  - {name: s, type: script, language: javascript}\n"));
        assertTrue(result.path("isError").asBoolean(), result::toString);
        assertEquals("not-allowed", result.path("structuredContent").path("problems").get(0)
                .path("code").asString(), result::toString);
    }

    @Test
    void runFlowShouldRefuseAToolOfAnotherNamespace() throws Exception {
        JsonNode result = call(capabilityIn("code"), "run-flow",
                run("steps:\n  - {name: s, type: call, what: fleet-api.list-ships}\n"));
        assertTrue(result.path("isError").asBoolean(), result::toString);
        // A call names a tool of this endpoint, never {namespace}.{name}
        boolean refusedName = false;
        for (JsonNode problem : result.path("structuredContent").path("problems")) {
            refusedName |= "steps[0].what".equals(problem.path("path").asString())
                    && "not-allowed".equals(problem.path("code").asString());
        }
        assertTrue(refusedName, result::toString);
        assertEquals(0, upstreamCalls.get());
    }

    @Test
    void runFlowShouldPointItsFlowDescriptionAtARenamedSchemaTool() throws Exception {
        Capability capability = capability(
                yaml("code\n        schemaToolName: describe-tools", CONTROL, ""));
        JsonNode runFlow = null;
        for (JsonNode tool : request(capability, "tools/list", JSON.createObjectNode(), false)
                .path("result").path("tools")) {
            if ("run-flow".equals(tool.path("name").asString())) {
                runFlow = tool;
            }
        }
        assertNotNull(runFlow);
        String description = runFlow.path("inputSchema").path("properties").path("flow")
                .path("description").asString();
        assertTrue(description.contains("describe-tools"), description);
        assertFalse(description.contains("get-schema"), description);
    }

    @Test
    void runFlowShouldNameTheFailingStepWithoutUpstreamDetails() throws Exception {
        JsonNode result = call(capabilityIn("code"), "run-flow",
                run("steps:\n  - {name: oops, type: call, what: broken}\n"));
        assertTrue(result.path("isError").asBoolean(), result::toString);
        JsonNode structured = result.path("structuredContent");
        assertEquals("step-failed", structured.path("code").asString(), result::toString);
        assertEquals("oops", structured.path("step").asString(), result::toString);
        assertFalse(result.toString().contains("upstream detail"), result::toString);
    }

    @Test
    void runFlowShouldAskForTheClientCapabilityWhenAFlowNeedsApproval() throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", "run-flow");
        params.set("arguments", run(NOTIFY_FLOW));
        JsonNode response = request(capabilityIn("code"), "tools/call", params, false);
        assertEquals(-32021, response.path("error").path("code").asInt(), response::toString);
        assertEquals(0, notifications.get());
    }

    @Test
    void runFlowShouldRunAnApprovedFlowOnceOnly() throws Exception {
        Capability capability = capabilityIn("code");
        ObjectNode first = JSON.createObjectNode();
        first.put("name", "run-flow");
        first.set("arguments", run(NOTIFY_FLOW));
        JsonNode round = request(capability, "tools/call", first, true).path("result");
        assertEquals("input_required", round.path("resultType").asString(), round::toString);
        assertTrue(round.path("inputRequests").has("approve-flow"), round::toString);
        assertEquals(0, notifications.get());

        ObjectNode retry = JSON.createObjectNode();
        retry.put("name", "run-flow");
        retry.set("arguments", run(NOTIFY_FLOW));
        retry.put("requestState", round.path("requestState").asString());
        retry.putObject("inputResponses").putObject("approve-flow").put("action", "accept")
                .putObject("content").put("approve", true);
        JsonNode result = request(capability, "tools/call", retry.deepCopy(), true)
                .path("result");
        assertFalse(result.path("isError").asBoolean(), result::toString);
        assertEquals(1, notifications.get());

        JsonNode again = request(capability, "tools/call", retry.deepCopy(), true);
        assertEquals(-32602, again.path("error").path("code").asInt(), again::toString);
        assertEquals(1, notifications.get());
    }

    @Test
    void runFlowShouldNotRunADeclinedFlow() throws Exception {
        Capability capability = capabilityIn("code");
        ObjectNode first = JSON.createObjectNode();
        first.put("name", "run-flow");
        first.set("arguments", run(NOTIFY_FLOW));
        JsonNode round = request(capability, "tools/call", first, true).path("result");

        ObjectNode retry = JSON.createObjectNode();
        retry.put("name", "run-flow");
        retry.set("arguments", run(NOTIFY_FLOW));
        retry.put("requestState", round.path("requestState").asString());
        retry.putObject("inputResponses").putObject("approve-flow").put("action", "decline");
        JsonNode result = request(capability, "tools/call", retry, true).path("result");
        assertEquals("declined", result.path("structuredContent").path("code").asString(),
                result::toString);
        assertEquals(0, notifications.get());
    }

    @Test
    void runFlowShouldRefuseAnAcceptWhenTheSameApprovalWasDeclined() throws Exception {
        Capability capability = capabilityIn("code");
        ObjectNode first = JSON.createObjectNode();
        first.put("name", "run-flow");
        first.set("arguments", run(NOTIFY_FLOW));
        String state = request(capability, "tools/call", first, true).path("result")
                .path("requestState").asString();
        for (String action : List.of("decline", "accept")) {
            ObjectNode retry = JSON.createObjectNode();
            retry.put("name", "run-flow");
            retry.set("arguments", run(NOTIFY_FLOW));
            retry.put("requestState", state);
            ObjectNode response = retry.putObject("inputResponses").putObject("approve-flow");
            response.put("action", action);
            response.putObject("content").put("approve", true);
            JsonNode answer = request(capability, "tools/call", retry, true);
            if (action.equals("accept")) {
                assertFalse(answer.path("error").isMissingNode(), answer::toString);
            }
        }
        assertEquals(0, notifications.get());
    }

    @Test
    void runFlowShouldCountTheReplayOfAUsedApprovalAgainstTheHourlyLimit() throws Exception {
        Capability capability = capability(yaml("code\n        maxRunsPerHour: 2", CONTROL, ""));
        ObjectNode first = JSON.createObjectNode();
        first.put("name", "run-flow");
        first.set("arguments", run(NOTIFY_FLOW));
        String state = request(capability, "tools/call", first, true).path("result")
                .path("requestState").asString();
        for (int i = 0; i < 2; i++) {
            // A decline uses the state; its replay is refused, and counted
            ObjectNode retry = JSON.createObjectNode();
            retry.put("name", "run-flow");
            retry.set("arguments", run(NOTIFY_FLOW));
            retry.put("requestState", state);
            retry.putObject("inputResponses").putObject("approve-flow").put("action", "decline");
            request(capability, "tools/call", retry, true);
        }

        JsonNode result = call(capability, "run-flow", run(CREW_FLOW));
        assertEquals("too-many-runs", result.path("structuredContent").path("code").asString(),
                result::toString);
    }

    @Test
    void runFlowShouldCountAnAcceptRefusedForTooManyRunsAgainstTheHourlyLimit()
            throws Exception {
        Capability capability = capability(
                yaml("code\n        maxRunsPerHour: 4\n        maxRunsInProgress: 1", CONTROL, ""));
        ObjectNode first = JSON.createObjectNode();
        first.put("name", "run-flow");
        first.set("arguments", run(NOTIFY_FLOW));
        String state = request(capability, "tools/call", first, true).path("result")
                .path("requestState").asString();
        // The caller's one slot is taken by a run that waits on its upstream
        CompletableFuture<JsonNode> slow = CompletableFuture.supplyAsync(() -> call(capability,
                "run-flow", run("steps:\n  - {name: s, type: call, what: get-ship,"
                        + " with: {id: slow}}\n")));
        assertTrue(slowEntered.await(30, TimeUnit.SECONDS), "the slow run never started");
        try {
            for (int i = 0; i < 2; i++) {
                // An accept is refused for too many runs in progress, and counted
                ObjectNode retry = JSON.createObjectNode();
                retry.put("name", "run-flow");
                retry.set("arguments", run(NOTIFY_FLOW));
                retry.put("requestState", state);
                retry.putObject("inputResponses").putObject("approve-flow")
                        .put("action", "accept").putObject("content").put("approve", true);
                JsonNode refused = request(capability, "tools/call", retry, true)
                        .path("result");
                assertTrue(refused.path("structuredContent").path("message").asString()
                        .contains("already runs"), refused::toString);
            }
        } finally {
            slowReleased.countDown();
        }
        JsonNode slowResult = slow.get(30, TimeUnit.SECONDS);
        assertFalse(slowResult.path("isError").asBoolean(), slowResult::toString);

        // The round, the slow run and the two refused accepts used the four runs of the hour
        JsonNode result = call(capability, "run-flow", run(CREW_FLOW));
        assertTrue(result.path("structuredContent").path("message").asString()
                .contains("in the last hour"), result::toString);
        assertEquals(0, notifications.get());
    }

    @Test
    void codeModeShouldLetABearerCallerMeetAnAuthorizationOfAccessAlone() throws Exception {
        // A bearer token carries no validated claims: 'access' alone is met by the credential
        Capability capability = capability(yaml("code", CONTROL,
                "        authorization: { access: authenticated }").replace("""
                          hints: { readOnly: true }
                          codeMode: { dataFlow: source }
                """, """
                          hints: { readOnly: true }
                          authorization: { access: authenticated }
                          codeMode: { dataFlow: source }
                """));
        ObjectNode schema = JSON.createObjectNode();
        schema.putArray("tools").add("list-ships");

        JsonNode described = call(capability, "get-schema", schema);
        JsonNode result = call(capability, "run-flow", run(CREW_FLOW));

        assertTrue(described.toString().contains("List the ships"), described::toString);
        assertFalse(result.path("isError").asBoolean(), result::toString);
    }

    @Test
    void codeModeShouldMeetAScopedAuthorizationWithTheCallersValidatedClaims()
            throws Exception {
        // Scopes need a token whose claims the adapter validates: oauth2
        Capability capability = capability(yaml("code", CONTROL,
                "        authorization: { scopes: [\"fleet:read\"] }").replace("""
                      authentication:
                        type: bearer
                        token: "mcp-token"
                """, """
                      authentication:
                        type: oauth2
                        authorizationServerUri: "https://auth.example.com"
                        resource: "https://fleet.example.com/mcp"
                        scopes: ["fleet:read"]
                """));
        ObjectNode schema = JSON.createObjectNode();
        schema.putArray("tools").add("list-ships");

        JsonNode granted = CallerClaims.runAs(
                CallerClaims.of(Map.of("sub", "alice", "scope", "fleet:read")), false,
                () -> call(capability, "get-schema", schema.deepCopy()));
        JsonNode refused = CallerClaims.runAs(
                CallerClaims.of(Map.of("sub", "bob", "scope", "fleet:write")), false,
                () -> call(capability, "get-schema", schema.deepCopy()));
        JsonNode result = CallerClaims.runAs(
                CallerClaims.of(Map.of("sub", "alice", "scope", "fleet:read")), false,
                () -> call(capability, "run-flow", run(CREW_FLOW)));

        assertTrue(granted.toString().contains("List the ships"), granted::toString);
        assertFalse(refused.toString().contains("List the ships"), refused::toString);
        assertFalse(result.path("isError").asBoolean(), result::toString);
    }

    @Test
    void runFlowShouldUseUpAnApprovalWhoseRetryTheChecksRefuse() throws Exception {
        // The sink needs a scope the caller holds at the round and lacks at the retry
        Capability capability = capability(yaml("code\n        maxRunsPerHour: 3", CONTROL, "")
                .replace("""
                      authentication:
                        type: bearer
                        token: "mcp-token"
                """, """
                      authentication:
                        type: oauth2
                        authorizationServerUri: "https://auth.example.com"
                        resource: "https://fleet.example.com/mcp"
                        scopes: ["notify"]
                """).replace("""
                          codeMode: { dataFlow: sink }
                """, """
                          codeMode: { dataFlow: sink }
                          authorization: { scopes: ["notify"] }
                """));
        Map<String, Object> granted = CallerClaims.of(Map.of("sub", "alice", "scope", "notify"));
        Map<String, Object> narrowed = CallerClaims.of(Map.of("sub", "alice", "scope", "read"));
        ObjectNode first = JSON.createObjectNode();
        first.put("name", "run-flow");
        first.set("arguments", run(NOTIFY_FLOW));
        String state = CallerClaims.runAs(granted, false,
                () -> request(capability, "tools/call", first, true)).path("result")
                .path("requestState").asString();
        List<JsonNode> answers = new ArrayList<>();
        for (int i = 0; i < 2; i++) {
            ObjectNode retry = JSON.createObjectNode();
            retry.put("name", "run-flow");
            retry.set("arguments", run(NOTIFY_FLOW));
            retry.put("requestState", state);
            retry.putObject("inputResponses").putObject("approve-flow").put("action", "accept")
                    .putObject("content").put("approve", true);
            answers.add(CallerClaims.runAs(narrowed, false,
                    () -> request(capability, "tools/call", retry, true)));
        }

        assertTrue(answers.get(0).toString().contains("unknown-tool"), answers.get(0)::toString);
        assertTrue(answers.get(1).toString().contains("requestState was already used"),
                answers.get(1)::toString);
        JsonNode limited = CallerClaims.runAs(granted, false,
                () -> call(capability, "run-flow", run(CREW_FLOW)));
        assertEquals("too-many-runs", limited.path("structuredContent").path("code").asString(),
                limited::toString);
        assertEquals(0, notifications.get());
    }

    @Test
    void runFlowShouldCountARequestStateThatDoesNotOpenAgainstTheHourlyLimit()
            throws Exception {
        Capability capability = capability(yaml("code\n        maxRunsPerHour: 1", CONTROL, ""));
        ObjectNode bogus = JSON.createObjectNode();
        bogus.put("name", "run-flow");
        bogus.set("arguments", run(CREW_FLOW));
        bogus.put("requestState", "bogus");
        assertFalse(request(capability, "tools/call", bogus, true).path("error").isMissingNode());

        JsonNode result = call(capability, "run-flow", run(CREW_FLOW));
        assertEquals("too-many-runs", result.path("structuredContent").path("code").asString(),
                result::toString);
    }

    @Test
    void runFlowShouldRefuseAnApprovalStateOfAnotherFlow() throws Exception {
        Capability capability = capabilityIn("code");
        ObjectNode first = JSON.createObjectNode();
        first.put("name", "run-flow");
        first.set("arguments", run(NOTIFY_FLOW));
        JsonNode round = request(capability, "tools/call", first, true).path("result");

        ObjectNode retry = JSON.createObjectNode();
        retry.put("name", "run-flow");
        retry.set("arguments", run(NOTIFY_FLOW.replace("First ship", "Ships")));
        retry.put("requestState", round.path("requestState").asString());
        retry.putObject("inputResponses").putObject("approve-flow").put("action", "accept")
                .putObject("content").put("approve", true);
        JsonNode response = request(capability, "tools/call", retry, true);
        assertEquals(-32602, response.path("error").path("code").asInt(), response::toString);
        assertEquals(0, notifications.get());
    }

    @Test
    void runFlowShouldRefuseEveryFlowWhileTheFlagIsOff() throws Exception {
        Capability capability = capabilityIn("code");
        capability.getCodeModeFlag().set(false, "test");
        JsonNode result = call(capability, "run-flow", run(CREW_FLOW));
        assertEquals("code-mode-disabled", result.path("structuredContent").path("code")
                .asString(), result::toString);

        capability.getCodeModeFlag().set(true, "test");
        assertFalse(call(capability, "run-flow", run(CREW_FLOW)).path("isError").asBoolean());
    }

    @Test
    void codeModeResourceShouldDescribeTheFlagAndTheEndpoints() throws Exception {
        Capability capability = capabilityIn("hybrid");
        Response response = control(capability, Method.GET, null);
        assertEquals(Status.SUCCESS_OK, response.getStatus());
        JsonNode body = JSON.readTree(response.getEntity().getText());
        assertTrue(body.path("enabled").asBoolean(), body::toString);
        assertEquals("fleet", body.path("endpoints").path(0).path("namespace").asString(),
                body::toString);
        assertEquals("hybrid", body.path("endpoints").path(0).path("mode").asString());
    }

    @Test
    void codeModeResourceShouldTurnTheFlagOffAndBackOn() throws Exception {
        Capability capability = capabilityIn("code");
        Response off = control(capability, Method.PUT, "{\"enabled\": false}");
        assertEquals(Status.SUCCESS_OK, off.getStatus());
        assertFalse(capability.getCodeModeFlag().isEnabled());
        assertEquals("code-mode-disabled", call(capability, "run-flow", run(CREW_FLOW))
                .path("structuredContent").path("code").asString());

        control(capability, Method.PUT, "{\"enabled\": true}");
        assertTrue(capability.getCodeModeFlag().isEnabled());
        assertFalse(call(capability, "run-flow", run(CREW_FLOW)).path("isError").asBoolean());
    }

    @Test
    void codeModeResourceShouldRefuseABodyWhenItIsNotOnlyTheEnabledFlag() throws Exception {
        Capability capability = capabilityIn("code");
        for (String body : List.of("{\"enabled\": \"no\"}", "{\"enabled\": false, \"x\": 1}",
                "[false]", "not json")) {
            assertEquals(Status.CLIENT_ERROR_BAD_REQUEST,
                    control(capability, Method.PUT, body).getStatus(), body);
        }
        assertTrue(capability.getCodeModeFlag().isEnabled());
    }

    @Test
    void codeModeFlowsResourceShouldListTheDistinctFlowsRunAndAnswerOne() throws Exception {
        Capability capability = capabilityIn("code");
        // Apart only in a literal: one flow, named by the hash of its parameterized form
        call(capability, "run-flow", run(CREW_FLOW.replace("{{ship.id}}", "a{{ship.id}}")));
        call(capability, "run-flow", run(CREW_FLOW.replace("{{ship.id}}", "b{{ship.id}}")));

        Response list = flows(capability, null);
        assertEquals(Status.SUCCESS_OK, list.getStatus());
        JsonNode flows = JSON.readTree(list.getEntity().getText()).path("flows");
        assertEquals(1, flows.size(), flows::toString);
        JsonNode flow = flows.path(0);
        assertEquals("fleet", flow.path("namespace").asString());
        assertEquals(2, flow.path("runs").asInt(), flow::toString);
        assertEquals(1, flow.path("callers").asInt(), flow::toString);
        assertEquals("[\"list-ships\",\"get-ship\"]", flow.path("tools").toString());
        assertTrue(flow.path("flow").isMissingNode(), "a list holds no flow");

        Response one = flows(capability, flow.path("hash").asString());
        JsonNode body = JSON.readTree(one.getEntity().getText());
        assertEquals("crews", body.path("flow").path("steps").path(1).path("name").asString(),
                body::toString);
        assertEquals(Status.CLIENT_ERROR_NOT_FOUND, flows(capability, "0".repeat(64)).getStatus());
    }

    /** GETs the flows, or one, through the routes the control port attaches. */
    private static Response flows(Capability capability, String hash) {
        ControlServerAdapter control = capability.getServerAdapters().stream()
                .filter(ControlServerAdapter.class::isInstance)
                .map(ControlServerAdapter.class::cast).findFirst().orElseThrow();
        Request request = new Request(Method.GET,
                "http://localhost/code-mode/flows" + (hash != null ? "/" + hash : ""));
        request.getResourceRef().setBaseRef("http://localhost");
        Response response = new Response(request);
        control.getRouter().handle(request, response);
        return response;
    }

    private static Response control(Capability capability, Method method, String body) {
        Context context = new Context();
        context.getAttributes().put("capability", capability);
        Request request = new Request(method, "http://localhost/code-mode");
        if (body != null) {
            request.setEntity(new StringRepresentation(body, MediaType.APPLICATION_JSON));
        }
        Response response = new Response(request);
        new Finder(context, CodeModeResource.class).handle(request, response);
        return response;
    }

    @Test
    void capabilityShouldFailToLoadCodeModeWithoutTheFlag() {
        String noFlag = yaml("code", CONTROL.replace("""
                      management:
                        codeMode:
                          enabled: true
                """, "      management: { health: true }\n"), "");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> capability(noFlag));
        assertTrue(e.getMessage().contains("management.codeMode"), e::getMessage);
    }

    @Test
    void capabilityShouldFailToLoadCodeModeWithoutControlPortAuthentication() {
        String yaml = yaml("code", CONTROL.replace("""
                      authentication:
                        type: bearer
                        token: "control-token"
                """, ""), "");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> capability(yaml));
        assertTrue(e.getMessage().contains("control port"), e::getMessage);
    }

    @Test
    void capabilityShouldFailToLoadCodeModeWithDeferredToolSearch() {
        String yaml = yaml("code", CONTROL, "      toolSearch: { mode: deferred }");
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> capability(yaml));
        assertTrue(e.getMessage().contains("deferred"), e::getMessage);
    }

    @Test
    void capabilityShouldFailToLoadCodeModeWithAnonymousAccess() {
        String yaml = yaml("code", CONTROL, "        authorization: { access: anonymous }");
        assertThrows(IllegalArgumentException.class, () -> capability(yaml));
    }
}
