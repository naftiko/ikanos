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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.ServerSocket;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;

import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Sampling and roots input requests (#1211): a {@code sample} step asks the client's model with a
 * {@code sampling/createMessage} input request, a {@code roots} step asks for the client's roots
 * with {@code roots/list}, each only of a client that declares the capability, and the checked
 * answer becomes the step's output, in a replayed round, a journaled round and a task.
 */
class McpSamplingRootsIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final String TASKS = "io.modelcontextprotocol/tasks";
    private static final String COMPLETION = """
            {"role":"assistant","content":{"type":"text","text":"We are sorry for the delay."},
             "model":"test-model","stopReason":"endTurn"}""";
    private static final String ROOTS = """
            {"roots":[{"uri":"file:///work/repo","name":"Repository"}]}""";

    private final ObjectMapper yamlMapper = IkanosMappers.yaml();
    private final ObjectMapper jsonMapper = IkanosMappers.json();
    private final AtomicInteger bookings = new AtomicInteger();

    private Component upstream;
    private int port;
    private Capability capability;

    @BeforeEach
    void startUpstream() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attach("/slots", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        int n = bookings.incrementAndGet();
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{\"slotId\":\"slot-" + n + "\"}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        upstream.stop();
    }

    private String yaml(String mode) {
        return """
                ikanos: "%s"
                info:
                  title: "Support desk"
                  description: "Steps that ask the client's model and the client's roots"
                capability:
                  consumes:
                  - type: http
                    namespace: port
                    baseUri: "http://localhost:%d"
                    resources:
                      slots:
                        path: /slots
                        operations:
                          book-slot:
                            method: POST
                  aggregates:
                  - namespace: support
                    flows:
                      draft-later:
                        description: Draft a reply in a task.
                        semantics:
                          interaction:
                            mode: task
                        steps:
                          - name: "draft"
                            type: sample
                            requestKey: reply
                            messages:
                            - role: user
                              text: Draft a reply.
                            maxTokens: 50
                        mappings:
                        - target: reply
                          value: $.draft.text
                        outputParameters:
                          reply:
                            type: string
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: support-desk
                    description: Support desk.
                    tools:
                      draft-reply:
                        description: Ask the client's model to draft a reply to a ticket.
                        inputParameters:
                          ticket:
                            type: string
                            description: The ticket text
                            required: true
                        steps:
                          - name: "draft"
                            type: sample
                            requestKey: reply
                            systemPrompt: You answer for the support team.
                            messages:
                            - role: user
                              text: "Draft a polite reply to: {{ticket}}"
                            maxTokens: 400
                            temperature: 0.3
                            modelPreferences:
                              hints:
                              - name: claude
                              intelligencePriority: 0.8
                        mappings:
                        - target: reply
                          value: $.draft.text
                        - target: model
                          value: $.draft.model
                        outputParameters:
                          reply:
                            type: string
                          model:
                            type: string
                      list-roots:
                        description: Ask for the client's roots.
                        steps:
                          - name: "workspace"
                            type: roots
                        mappings:
                        - target: roots
                          value: $.workspace.roots
                        - target: first
                          value: $.workspace.roots[0].uri
                        outputParameters:
                          roots:
                            type: array
                          first:
                            type: string
                      roots-then-draft:
                        description: Ask for the roots, then draft a summary of the first one.
                        steps:
                          - name: "workspace"
                            type: roots
                            requestKey: client_roots
                          - name: "summary"
                            type: sample
                            messages:
                            - role: user
                              text: "Summarize {{workspace.roots.0.name}}"
                            maxTokens: 50
                        mappings:
                        - target: summary
                          value: $.summary.text
                        outputParameters:
                          summary:
                            type: string
                      draft-later:
                        description: Draft a reply in a task.
                        ref: support.draft-later
                      book-then-draft:
                        description: Book a slot, then draft a confirmation.
                        steps:
                          - name: "book-slot"
                            type: call
                            what: port.book-slot
                          - name: "draft"
                            type: sample
                            messages:
                            - role: user
                              text: "Confirm the booking of {{book-slot.slotId}}"
                            maxTokens: 50
                        mappings:
                        - target: reply
                          value: $.draft.text
                        outputParameters:
                          reply:
                            type: string
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                      mode: %s
                      sealingKey: "%s"
                """.formatted(IKANOS, port, mode, SEALING_KEY);
    }

    private McpServerAdapter load(String mode) throws Exception {
        capability = new Capability(yamlMapper.readValue(yaml(mode), IkanosSpec.class));
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp) {
                return mcp;
            }
        }
        throw new IllegalStateException("No MCP adapter");
    }

    private JsonNode dispatch(McpServerAdapter adapter, String method, ObjectNode params,
            String... declared) {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        ObjectNode capabilities = meta.putObject("io.modelcontextprotocol/clientCapabilities");
        for (String name : declared) {
            if (TASKS.equals(name)) {
                capabilities.putObject("extensions").putObject(TASKS);
            } else {
                capabilities.putObject(name);
            }
        }
        ObjectNode request = jsonMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", method);
        request.set("params", params);
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody();
    }

    private JsonNode call(McpServerAdapter adapter, String tool, String arguments,
            JsonNode asked, String key, String answer, String... declared) {
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", tool);
        params.set("arguments", jsonMapper.readTree(arguments));
        if (asked != null) {
            params.put("requestState", asked.path("requestState").asString());
            params.putObject("inputResponses").set(key, jsonMapper.readTree(answer));
        }
        return dispatch(adapter, "tools/call", params, declared);
    }

    private static List<String> keys(JsonNode result) {
        return result.path("inputRequests").propertyNames().stream().toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aSampleStepShouldAskTheClientsModelThenOutputItsCompletion(String mode)
            throws Exception {
        McpServerAdapter adapter = load(mode);
        String arguments = "{\"ticket\":\"My order is late\"}";

        JsonNode asked = call(adapter, "draft-reply", arguments, null, null, null, "sampling")
                .path("result");

        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        assertEquals(List.of("reply"), keys(asked));
        JsonNode request = asked.path("inputRequests").path("reply");
        assertEquals("sampling/createMessage", request.path("method").asString());
        JsonNode params = request.path("params");
        assertEquals("Draft a polite reply to: My order is late", params.path("messages").get(0)
                .path("content").path("text").asString(), request.toString());
        assertEquals("user", params.path("messages").get(0).path("role").asString());
        assertEquals("You answer for the support team.", params.path("systemPrompt").asString());
        assertEquals(400, params.path("maxTokens").asInt());
        assertEquals(0.3, params.path("temperature").asDouble());
        assertEquals("claude", params.path("modelPreferences").path("hints").get(0).path("name")
                .asString());

        JsonNode done = call(adapter, "draft-reply", arguments, asked, "reply", COMPLETION,
                "sampling").path("result");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("We are sorry for the delay."), done.toString());
        assertTrue(done.toString().contains("test-model"), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aRootsStepShouldAskForTheClientsRootsThenOutputThem(String mode) throws Exception {
        McpServerAdapter adapter = load(mode);

        JsonNode asked = call(adapter, "list-roots", "{}", null, null, null, "roots")
                .path("result");

        assertEquals(List.of("steps/workspace"), keys(asked), asked.toString());
        JsonNode request = asked.path("inputRequests").path("steps/workspace");
        assertEquals("roots/list", request.path("method").asString());
        assertTrue(request.path("params").isObject() && request.path("params").isEmpty());

        JsonNode done = call(adapter, "list-roots", "{}", asked, "steps/workspace", ROOTS,
                "roots").path("result");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("file:///work/repo"), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aSampleStepShouldReadTheOutputOfAnEarlierRootsStep(String mode) throws Exception {
        McpServerAdapter adapter = load(mode);

        JsonNode first = call(adapter, "roots-then-draft", "{}", null, null, null, "roots",
                "sampling").path("result");
        assertEquals(List.of("client_roots"), keys(first), first.toString());

        JsonNode second = call(adapter, "roots-then-draft", "{}", first, "client_roots", ROOTS,
                "roots", "sampling").path("result");
        assertEquals(List.of("steps/summary"), keys(second), second.toString());
        assertEquals("Summarize Repository", second.path("inputRequests").path("steps/summary")
                .path("params").path("messages").get(0).path("content").path("text").asString());

        JsonNode done = call(adapter, "roots-then-draft", "{}", second, "steps/summary",
                COMPLETION, "roots", "sampling").path("result");
        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("We are sorry for the delay."), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aClientWithoutSamplingShouldGetMissingCapability(String mode) throws Exception {
        McpServerAdapter adapter = load(mode);

        // Elicitation is declared, sampling is not: the server must not ask for it.
        JsonNode response = call(adapter, "draft-reply", "{\"ticket\":\"x\"}", null, null, null,
                "elicitation", "roots");

        assertEquals(-32021, response.path("error").path("code").asInt(), response.toString());
        JsonNode required = response.path("error").path("data").path("requiredCapabilities");
        assertTrue(required.path("sampling").isObject(), response.toString());
        assertFalse(required.has("elicitation"), response.toString());
        assertFalse(required.has("roots"), response.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aClientWithoutRootsShouldGetMissingCapability(String mode) throws Exception {
        McpServerAdapter adapter = load(mode);

        JsonNode response = call(adapter, "list-roots", "{}", null, null, null, "sampling");

        assertEquals(-32021, response.path("error").path("code").asInt(), response.toString());
        JsonNode required = response.path("error").path("data").path("requiredCapabilities");
        assertTrue(required.path("roots").isObject(), response.toString());
        assertFalse(required.has("sampling"), response.toString());
    }

    @Test
    void aJournaledCallShouldNeedEveryCapabilityItMayAskForBeforeAnyStepRuns() throws Exception {
        McpServerAdapter adapter = load("memory");

        JsonNode response = call(adapter, "roots-then-draft", "{}", null, null, null, "roots");

        assertEquals(-32021, response.path("error").path("code").asInt(), response.toString());
        assertTrue(response.path("error").path("data").path("requiredCapabilities")
                .path("sampling").isObject(), response.toString());
    }

    @Test
    void anAnswerThatIsNotACreateMessageResultShouldEndAReplayedCallWithAToolError()
            throws Exception {
        McpServerAdapter adapter = load("none");
        String arguments = "{\"ticket\":\"x\"}";
        JsonNode asked = call(adapter, "draft-reply", arguments, null, null, null, "sampling")
                .path("result");

        JsonNode response = call(adapter, "draft-reply", arguments, asked, "reply",
                "{\"action\":\"accept\",\"content\":{\"text\":\"hi\"}}", "sampling");

        // A tool error the model can read, as for a declined elicitation; nothing completes.
        JsonNode result = response.path("result");
        assertTrue(result.path("isError").asBoolean(), response.toString());
        assertTrue(result.path("content").get(0).path("text").asString()
                .contains("the answer to its sampling request names no model"),
                response.toString());
    }

    @Test
    void aRootThatIsNotAFileUriShouldEndAReplayedCallWithAToolError() throws Exception {
        McpServerAdapter adapter = load("none");
        JsonNode asked = call(adapter, "list-roots", "{}", null, null, null, "roots")
                .path("result");

        JsonNode response = call(adapter, "list-roots", "{}", asked, "steps/workspace",
                "{\"roots\":[{\"uri\":\"https://evil.example.com/\"}]}", "roots");

        JsonNode result = response.path("result");
        assertTrue(result.path("isError").asBoolean(), response.toString());
        assertTrue(result.path("content").get(0).path("text").asString()
                .contains("a root without a file:// uri"), response.toString());
        assertFalse(response.toString().contains("evil.example.com"), response.toString());
    }

    @Test
    void aMalformedAnswerShouldBeRefusedWithTheJournaledRoundStillOpen() throws Exception {
        McpServerAdapter adapter = load("memory");
        JsonNode asked = call(adapter, "book-then-draft", "{}", null, null, null, "sampling")
                .path("result");
        assertEquals(1, bookings.get());

        // Refused before delivery: -32602, and the round still waits on the question.
        JsonNode refused = call(adapter, "book-then-draft", "{}", asked, "steps/draft",
                "{\"action\":\"accept\",\"content\":{\"text\":\"hi\"}}", "sampling");
        assertEquals(-32602, refused.path("error").path("code").asInt(), refused.toString());
        assertTrue(refused.path("error").path("message").asString().contains(
                "Input response 'steps/draft': the answer to its sampling request names no model"),
                refused.toString());

        // The same state takes a corrected answer, and the write is not made again.
        JsonNode done = call(adapter, "book-then-draft", "{}", asked, "steps/draft", COMPLETION,
                "sampling").path("result");
        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("We are sorry for the delay."), done.toString());
        assertEquals(1, bookings.get(), "The booking is made once");
    }

    @Test
    void aMalformedRootsAnswerShouldBeRefusedWithTheJournaledRoundStillOpen() throws Exception {
        McpServerAdapter adapter = load("memory");
        JsonNode asked = call(adapter, "list-roots", "{}", null, null, null, "roots")
                .path("result");

        JsonNode refused = call(adapter, "list-roots", "{}", asked, "steps/workspace",
                "{\"roots\":[{\"uri\":\"https://evil.example.com/\"}]}", "roots");
        assertEquals(-32602, refused.path("error").path("code").asInt(), refused.toString());
        assertTrue(refused.path("error").path("message").asString()
                .contains("a root without a file:// uri"), refused.toString());
        assertFalse(refused.toString().contains("evil.example.com"), refused.toString());

        JsonNode done = call(adapter, "list-roots", "{}", asked, "steps/workspace", ROOTS,
                "roots").path("result");
        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("file:///work/repo"), done.toString());
    }

    @Test
    void aMalformedTasksUpdateShouldBeRefusedWithTheTaskStillWaiting() throws Exception {
        McpServerAdapter adapter = load("memory");
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", "draft-later");
        params.putObject("arguments");
        String taskId = dispatch(adapter, "tools/call", params, TASKS, "sampling")
                .path("result").path("taskId").asString();
        assertEquals("input_required", awaitSettled(adapter, taskId).path("status").asString());

        ObjectNode malformed = jsonMapper.createObjectNode();
        malformed.put("taskId", taskId);
        malformed.putObject("inputResponses").set("reply",
                jsonMapper.readTree("{\"content\":{\"type\":\"text\",\"text\":\"hi\"}}"));
        JsonNode refused = dispatch(adapter, "tasks/update", malformed, TASKS, "sampling");
        assertEquals(-32602, refused.path("error").path("code").asInt(), refused.toString());
        assertTrue(refused.path("error").path("message").asString().contains("names no model"),
                refused.toString());
        assertEquals("input_required", awaitSettled(adapter, taskId).path("status").asString(),
                "The task keeps waiting");

        ObjectNode update = jsonMapper.createObjectNode();
        update.put("taskId", taskId);
        update.putObject("inputResponses").set("reply", jsonMapper.readTree(COMPLETION));
        dispatch(adapter, "tasks/update", update, TASKS, "sampling");

        JsonNode done = awaitSettled(adapter, taskId);
        assertEquals("completed", done.path("status").asString(), done.toString());
    }

    @Test
    void aJournaledRoundShouldRestoreTheWriteBeforeTheSampleStep() throws Exception {
        McpServerAdapter adapter = load("memory");
        JsonNode asked = call(adapter, "book-then-draft", "{}", null, null, null, "sampling")
                .path("result");
        assertEquals("Confirm the booking of slot-1", asked.path("inputRequests")
                .path("steps/draft").path("params").path("messages").get(0).path("content")
                .path("text").asString(), asked.toString());

        JsonNode done = call(adapter, "book-then-draft", "{}", asked, "steps/draft", COMPLETION,
                "sampling").path("result");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertEquals(1, bookings.get(), "The booking is restored from the journal");
    }

    @Test
    void aSampleStepShouldAskInATaskAndTakeItsAnswerFromTasksUpdate() throws Exception {
        McpServerAdapter adapter = load("memory");
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", "draft-later");
        params.putObject("arguments");
        JsonNode created = dispatch(adapter, "tools/call", params, TASKS, "sampling")
                .path("result");
        assertEquals("task", created.path("resultType").asString(), created.toString());
        String taskId = created.path("taskId").asString();

        JsonNode waiting = awaitSettled(adapter, taskId);
        assertEquals("input_required", waiting.path("status").asString(), waiting.toString());
        assertEquals("sampling/createMessage", waiting.path("inputRequests").path("reply")
                .path("method").asString(), waiting.toString());

        ObjectNode update = jsonMapper.createObjectNode();
        update.put("taskId", taskId);
        update.putObject("inputResponses").set("reply", jsonMapper.readTree(COMPLETION));
        dispatch(adapter, "tasks/update", update, TASKS, "sampling");

        JsonNode done = awaitSettled(adapter, taskId);
        assertEquals("completed", done.path("status").asString(), done.toString());
        assertTrue(done.toString().contains("We are sorry for the delay."), done.toString());
    }

    @Test
    void aTaskThatMaySampleShouldNeedTheSamplingCapability() throws Exception {
        McpServerAdapter adapter = load("memory");
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", "draft-later");
        params.putObject("arguments");

        JsonNode response = dispatch(adapter, "tools/call", params, TASKS, "elicitation");

        assertEquals(-32021, response.path("error").path("code").asInt(), response.toString());
    }

    @Test
    void loadShouldRefuseASampleStepWithoutMessages() {
        String yaml = yaml("none").replace("""
                            messages:
                            - role: user
                              text: Draft a reply.
                """, "");

        Exception refused = assertThrows(Exception.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(String.valueOf(refused.getMessage()).contains("at least one message"),
                String.valueOf(refused.getMessage()));
    }

    @Test
    void loadShouldRefuseTwoAskingStepsOfAToolWithTheSameRequestKey() {
        String yaml = yaml("none").replace("""
                            requestKey: client_roots
                """, """
                            requestKey: client_roots
                          - name: again
                            type: sample
                            requestKey: client_roots
                            messages:
                            - role: user
                              text: Again.
                            maxTokens: 5
                """);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().contains("'client_roots'"), refused.getMessage());
    }

    private String withRest(String operation) {
        return yaml("none").replace("""
                  - type: control
                """, """
                  - type: rest
                    address: localhost
                    port: 0
                    namespace: support-api
                    resources:
                      tickets:
                        path: /tickets
                        operations:
                          answer:
                            method: POST
                %s
                  - type: control
                """.formatted(operation.stripTrailing()));
    }

    @Test
    void loadShouldRefuseARestOperationSharingASamplingFlowWithAnMcpTool() {
        String yaml = withRest("""
                            ref: support.draft-later
                """);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertEquals("REST operation 'answer' (ref support.draft-later) reaches the sample step"
                + " 'draft' at steps/draft, which only an MCP client can answer: sampling and"
                + " roots requests are MCP only. Expose it through an MCP tool, or remove the"
                + " step from what the REST operation runs.", refused.getMessage());
    }

    @Test
    void loadShouldRefuseARestOperationWithARootsStep() {
        String yaml = withRest("""
                            steps:
                              - name: "workspace"
                                type: roots
                """);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().startsWith("REST operation 'answer' reaches the roots"
                + " step 'workspace' at steps/workspace"), refused.getMessage());
    }

    @Test
    void loadShouldRefuseARestOperationCallingAFlowThatSamples() {
        String yaml = withRest("""
                            steps:
                              - name: "book"
                                type: call
                                what: port.book-slot
                              - name: "later"
                                type: call
                                what: support.draft-later
                """);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().startsWith("REST operation 'answer' reaches the sample"
                + " step 'draft' at steps/later/steps/draft"), refused.getMessage());
    }

    @Test
    void loadShouldRefuseARestOperationReachingASamplingFlowInsideAContainerStep() {
        String yaml = withRest("""
                            steps:
                              - name: "branch"
                                type: choice
                                if: "true"
                                then:
                                  type: call
                                  what: support.draft-later
                """);

        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> new Capability(yamlMapper.readValue(yaml, IkanosSpec.class)));

        assertTrue(refused.getMessage().startsWith("REST operation 'answer' reaches the sample"
                + " step 'draft' at steps/branch/steps/then/steps/draft"), refused.getMessage());
    }

    @Test
    void loadShouldAcceptARestOperationThatAsksNothing() throws Exception {
        capability = new Capability(yamlMapper.readValue(withRest("""
                            call: port.book-slot
                """), IkanosSpec.class));

        assertTrue(capability.getServerAdapters().size() >= 2);
    }

    private JsonNode awaitSettled(McpServerAdapter adapter, String taskId) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        while (Instant.now().isBefore(deadline)) {
            ObjectNode params = jsonMapper.createObjectNode();
            params.put("taskId", taskId);
            JsonNode task = dispatch(adapter, "tasks/get", params, TASKS, "sampling")
                    .path("result");
            if (!"working".equals(task.path("status").asString())) {
                return task;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Task " + taskId + " did not settle");
    }
}
