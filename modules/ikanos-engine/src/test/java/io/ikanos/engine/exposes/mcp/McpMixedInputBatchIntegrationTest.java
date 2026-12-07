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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Mixed input batches (#1339): consecutive {@code elicit}, {@code sample} and {@code roots} steps
 * that read nothing of each other are asked in one round, as the conformance scenario
 * {@code input-required-result-multiple-input-requests} expects. A retry answering some of them
 * is asked again for the others only, under the same keys; a step that reads an earlier answer
 * is asked once that answer is in; a client that lacks a capability one of them needs gets
 * {@code -32021}; and a malformed sampling answer is refused before anything of the round is
 * delivered. The same holds whether the call replays its steps ({@code none}), resumes a
 * journaled execution ({@code memory}) or runs as a task.
 */
class McpMixedInputBatchIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final String TASKS = "io.modelcontextprotocol/tasks";
    private static final String USER_NAME = "user_name";
    private static final String GREETING = "greeting";
    private static final String CLIENT_ROOTS = "client_roots";
    private static final String NAME = "{\"action\":\"accept\",\"content\":{\"name\":\"Alice\"}}";
    private static final String COMPLETION = "{\"role\":\"assistant\",\"content\":{\"type\":"
            + "\"text\",\"text\":\"Hello there!\"},\"model\":\"test-model\","
            + "\"stopReason\":\"endTurn\"}";
    private static final String ROOTS =
            "{\"roots\":[{\"uri\":\"file:///test/root\",\"name\":\"Test Root\"}]}";
    private static final String[] ALL = {"elicitation", "sampling", "roots"};
    private static final String[] TASK_ALL = {TASKS, "elicitation", "sampling", "roots"};

    private final ObjectMapper yamlMapper = IkanosMappers.yaml();
    private final ObjectMapper jsonMapper = IkanosMappers.json();

    private Capability capability;

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
    }

    private static String yaml(String mode) {
        return """
                ikanos: "%s"
                info:
                  title: "Welcome desk"
                  description: "Elicitation, sampling and roots requests in one round"
                capability:
                  aggregates:
                  - namespace: welcome
                    flows:
                      welcome-later:
                        description: Welcome the caller in a task.
                        semantics:
                          interaction:
                            mode: task
                        steps:
                          - name: "user-name"
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                          - name: "greeting"
                            type: sample
                            requestKey: greeting
                            messages:
                            - role: user
                              text: Generate a greeting
                            maxTokens: 50
                          - name: "client-roots"
                            type: roots
                            requestKey: client_roots
                        mappings:
                        - target: message
                          value: $.greeting.text
                        - target: name
                          value: $.user-name.name
                        - target: root
                          value: $.client-roots.roots[0].uri
                        outputParameters:
                          message:
                            type: string
                          name:
                            type: string
                          root:
                            type: string
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: welcome-desk
                    description: Welcome desk.
                    tools:
                      welcome:
                        description: Ask the caller's name, the client's model and roots at once.
                        steps:
                          - name: "user-name"
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                          - name: "greeting"
                            type: sample
                            requestKey: greeting
                            systemPrompt: "You greet visitors of {{desk}}."
                            messages:
                            - role: user
                              text: Generate a greeting
                            maxTokens: 50
                          - name: "client-roots"
                            type: roots
                            requestKey: client_roots
                        inputParameters:
                          desk:
                            type: string
                            description: The desk's name
                        mappings:
                        - target: message
                          value: $.greeting.text
                        - target: name
                          value: $.user-name.name
                        - target: root
                          value: $.client-roots.roots[0].uri
                        outputParameters:
                          message:
                            type: string
                          name:
                            type: string
                          root:
                            type: string
                      welcome-by-name:
                        description: Ask the caller's name, then greet them by it.
                        steps:
                          - name: "user-name"
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                          - name: "greeting"
                            type: sample
                            requestKey: greeting
                            messages:
                            - role: user
                              text: "Generate a greeting for {{user-name.name}}"
                            maxTokens: 50
                          - name: "client-roots"
                            type: roots
                            requestKey: client_roots
                        mappings:
                        - target: message
                          value: $.greeting.text
                        - target: root
                          value: $.client-roots.roots[0].uri
                        outputParameters:
                          message:
                            type: string
                          root:
                            type: string
                      welcome-later:
                        description: Welcome the caller in a task.
                        ref: welcome.welcome-later
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                      mode: %s
                      sealingKey: "%s"
                """.formatted(IKANOS, mode, SEALING_KEY);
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

    /**
     * Calls {@code tool}, answering with {@code responses}, a JSON object, under the state of
     * {@code asked} when it is not {@code null}.
     */
    private JsonNode call(McpServerAdapter adapter, String tool, JsonNode asked, String responses,
            String... declared) {
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", tool);
        params.putObject("arguments").put("desk", "the harbour office");
        if (asked != null) {
            params.put("requestState", asked.path("requestState").asString());
            params.set("inputResponses", jsonMapper.readTree(responses));
        }
        return dispatch(adapter, "tools/call", params, declared);
    }

    private static String answers(String... keysAndAnswers) {
        StringBuilder json = new StringBuilder("{");
        for (int i = 0; i < keysAndAnswers.length; i += 2) {
            if (i > 0) {
                json.append(',');
            }
            json.append('"').append(keysAndAnswers[i]).append("\":").append(keysAndAnswers[i + 1]);
        }
        return json.append('}').toString();
    }

    private static List<String> keys(JsonNode result) {
        return result.path("inputRequests").propertyNames().stream().toList();
    }

    private static String method(JsonNode result, String key) {
        return result.path("inputRequests").path(key).path("method").asString();
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void independentElicitSampleAndRootsStepsShouldBeAskedInOneRound(String mode)
            throws Exception {
        McpServerAdapter adapter = load(mode);

        JsonNode asked = call(adapter, "welcome", null, null, ALL).path("result");

        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        assertEquals(List.of(USER_NAME, GREETING, CLIENT_ROOTS), keys(asked), asked.toString());
        assertEquals("elicitation/create", method(asked, USER_NAME));
        assertEquals("sampling/createMessage", method(asked, GREETING));
        assertEquals("roots/list", method(asked, CLIENT_ROOTS));
        assertEquals("You greet visitors of the harbour office.", asked.path("inputRequests")
                .path(GREETING).path("params").path("systemPrompt").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void everyAnswerInOneRetryShouldCompleteTheCall(String mode) throws Exception {
        McpServerAdapter adapter = load(mode);
        JsonNode asked = call(adapter, "welcome", null, null, ALL).path("result");

        JsonNode done = call(adapter, "welcome", asked,
                answers(USER_NAME, NAME, GREETING, COMPLETION, CLIENT_ROOTS, ROOTS), ALL)
                .path("result");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        String text = done.path("content").path(0).path("text").asString();
        assertTrue(text.contains("Alice") && text.contains("Hello there!")
                && text.contains("file:///test/root"), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aPartialAnswerShouldAskAgainForTheOthersOnlyUnderTheSameKeys(String mode)
            throws Exception {
        McpServerAdapter adapter = load(mode);
        JsonNode asked = call(adapter, "welcome", null, null, ALL).path("result");

        JsonNode rest = call(adapter, "welcome", asked, answers(GREETING, COMPLETION), ALL)
                .path("result");
        assertEquals("input_required", rest.path("resultType").asString(), rest.toString());
        assertEquals(List.of(USER_NAME, CLIENT_ROOTS), keys(rest), rest.toString());
        assertEquals("roots/list", method(rest, CLIENT_ROOTS));

        JsonNode last = call(adapter, "welcome", rest, answers(CLIENT_ROOTS, ROOTS), ALL)
                .path("result");
        assertEquals(List.of(USER_NAME), keys(last), last.toString());

        JsonNode done = call(adapter, "welcome", last, answers(USER_NAME, NAME), ALL)
                .path("result");
        assertEquals("complete", done.path("resultType").asString(), done.toString());
        String text = done.path("content").path(0).path("text").asString();
        assertTrue(text.contains("Alice") && text.contains("Hello there!")
                && text.contains("file:///test/root"), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aSampleStepThatReadsAnEarlierAnswerShouldEndTheRound(String mode) throws Exception {
        McpServerAdapter adapter = load(mode);

        JsonNode asked = call(adapter, "welcome-by-name", null, null, ALL).path("result");
        assertEquals(List.of(USER_NAME), keys(asked), asked.toString());

        // The roots step reads nothing, but comes after the step that ended the round.
        JsonNode next = call(adapter, "welcome-by-name", asked, answers(USER_NAME, NAME), ALL)
                .path("result");
        assertEquals(List.of(GREETING, CLIENT_ROOTS), keys(next), next.toString());
        assertEquals("Generate a greeting for Alice", next.path("inputRequests").path(GREETING)
                .path("params").path("messages").path(0).path("content").path("text")
                .asString());

        JsonNode done = call(adapter, "welcome-by-name", next,
                answers(GREETING, COMPLETION, CLIENT_ROOTS, ROOTS), ALL).path("result");
        assertEquals("complete", done.path("resultType").asString(), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aClientWithoutSamplingShouldGetMissingCapabilityForTheBatch(String mode)
            throws Exception {
        McpServerAdapter adapter = load(mode);

        JsonNode response = call(adapter, "welcome", null, null, "elicitation", "roots");

        assertEquals(-32021, response.path("error").path("code").asInt(), response.toString());
        JsonNode required = response.path("error").path("data").path("requiredCapabilities");
        assertTrue(required.path("sampling").isObject(), response.toString());
        assertFalse(required.has("roots"), response.toString());
        assertFalse(required.has("elicitation"), response.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aClientWithoutRootsShouldGetMissingCapabilityForTheBatch(String mode)
            throws Exception {
        McpServerAdapter adapter = load(mode);

        JsonNode response = call(adapter, "welcome", null, null, "elicitation", "sampling");

        assertEquals(-32021, response.path("error").path("code").asInt(), response.toString());
        JsonNode required = response.path("error").path("data").path("requiredCapabilities");
        assertTrue(required.path("roots").isObject(), response.toString());
        assertFalse(required.has("sampling"), response.toString());
    }

    @Test
    void aMalformedSamplingAnswerShouldRefuseTheWholeJournaledRound() throws Exception {
        McpServerAdapter adapter = load("memory");
        JsonNode asked = call(adapter, "welcome", null, null, ALL).path("result");

        JsonNode refused = call(adapter, "welcome", asked, answers(USER_NAME, NAME, GREETING,
                "{\"action\":\"accept\",\"content\":{\"text\":\"hi\"}}"), ALL);
        assertEquals(-32602, refused.path("error").path("code").asInt(), refused.toString());

        // Nothing of the round was delivered: the same state still takes every answer.
        JsonNode done = call(adapter, "welcome", asked,
                answers(USER_NAME, NAME, GREETING, COMPLETION, CLIENT_ROOTS, ROOTS), ALL)
                .path("result");
        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("Alice"), done.toString());
    }

    @Test
    void aTaskShouldWaitOnTheMixedBatchThenOnTheRestUnderTheSameKeys() throws Exception {
        McpServerAdapter adapter = load("memory");
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", "welcome-later");
        params.putObject("arguments");
        String taskId = dispatch(adapter, "tools/call", params, TASK_ALL).path("result").path("taskId").asString();

        JsonNode waiting = awaitInputRequests(adapter, taskId, 3);
        assertEquals(List.of(USER_NAME, GREETING, CLIENT_ROOTS), keys(waiting),
                waiting.toString());

        update(adapter, taskId, answers(GREETING, COMPLETION));
        JsonNode rest = awaitInputRequests(adapter, taskId, 2);
        assertEquals(List.of(USER_NAME, CLIENT_ROOTS), keys(rest), rest.toString());

        update(adapter, taskId, answers(USER_NAME, NAME, CLIENT_ROOTS, ROOTS));
        JsonNode done = awaitStatus(adapter, taskId, "completed");
        String result = done.path("result").toString();
        assertTrue(result.contains("Alice") && result.contains("Hello there!")
                && result.contains("file:///test/root"), done.toString());
    }

    private void update(McpServerAdapter adapter, String taskId, String responses) {
        ObjectNode update = jsonMapper.createObjectNode();
        update.put("taskId", taskId);
        update.set("inputResponses", jsonMapper.readTree(responses));
        JsonNode response = dispatch(adapter, "tasks/update", update, TASK_ALL);
        assertFalse(response.has("error"), response.toString());
    }

    private JsonNode task(McpServerAdapter adapter, String taskId) {
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("taskId", taskId);
        return dispatch(adapter, "tasks/get", params, TASK_ALL).path("result");
    }

    /** Polls until the task waits on exactly {@code count} input requests. */
    private JsonNode awaitInputRequests(McpServerAdapter adapter, String taskId, int count)
            throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        JsonNode task = null;
        while (Instant.now().isBefore(deadline)) {
            task = task(adapter, taskId);
            if ("input_required".equals(task.path("status").asString())
                    && task.path("inputRequests").size() == count) {
                return task;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Task " + taskId + " did not wait on " + count
                + " input requests: " + task);
    }

    /** Polls until the task reaches {@code status}. */
    private JsonNode awaitStatus(McpServerAdapter adapter, String taskId, String status)
            throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
        JsonNode task = null;
        while (Instant.now().isBefore(deadline)) {
            task = task(adapter, taskId);
            if (status.equals(task.path("status").asString())) {
                return task;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("Task " + taskId + " did not reach " + status + ": " + task);
    }
}
