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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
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
 * Input responses sent before their input request (SEP-2322, #1320): a first call, without a
 * {@code requestState}, may carry {@code inputResponses}. A step it reaches is answered by an
 * accepted form under its key, and every other entry is ignored, so the call completes without
 * a round, or asks only what is left. In every round strategy: replayed under {@code none},
 * journaled in {@code memory}.
 */
class McpEarlyInputResponsesIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final String ALICE =
            "{\"action\":\"accept\",\"content\":{\"name\":\"Alice\"}}";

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
                  title: "Crew greeting"
                  description: "Input responses sent before their input request"
                capability:
                  consumes:
                    - type: fake
                      namespace: payments
                      operations:
                        get-setup-status:
                          outputParameters: []
                      responses:
                        get-setup-status: '{"status":"done","paymentMethodId":"pm_123"}'
                  aggregates:
                    - namespace: desk
                      flows:
                        ask-confirm:
                          description: Ask to confirm.
                          steps:
                            - name: confirm
                              type: elicit
                              message: Confirm?
                              fields:
                                ok: { type: boolean }
                          mappings:
                            - { target: ok, value: $.confirm.ok }
                          outputParameters:
                            ok: { type: boolean }
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: crew-desk
                    description: Crew desk.
                    tools:
                      greet:
                        description: Ask for a name, under the key user_name.
                        steps:
                          - name: user-name
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                        mappings:
                        - target: greeting
                          value: $.user-name.name
                        outputParameters:
                          greeting:
                            type: string
                      greet-by-path:
                        description: Ask for a name, under the step's path.
                        steps:
                          - name: user-name
                            type: elicit
                            message: What is your name?
                            fields:
                              name:
                                type: string
                        mappings:
                        - target: greeting
                          value: $.user-name.name
                        outputParameters:
                          greeting:
                            type: string
                      greet-then-confirm:
                        description: Ask for a name, then for a confirmation.
                        steps:
                          - name: user-name
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                          - name: confirm
                            type: elicit
                            message: "Please confirm, {{user-name.name}}"
                            fields:
                              ok:
                                type: boolean
                        mappings:
                        - target: greeting
                          value: $.user-name.name
                        - target: confirmed
                          value: $.confirm.ok
                        outputParameters:
                          greeting:
                            type: string
                          confirmed:
                            type: boolean
                      greet-then-flow:
                        description: Ask for a name, then confirm in a flow.
                        steps:
                          - name: user-name
                            type: elicit
                            requestKey: user_name
                            message: What is your name?
                            fields:
                              name:
                                type: string
                          - name: crew
                            type: call
                            what: desk.ask-confirm
                        mappings:
                        - target: greeting
                          value: $.user-name.name
                        outputParameters:
                          greeting:
                            type: string
                      add-payment-method:
                        description: Add a payment method on the payment page.
                        steps:
                          - name: payment
                            type: elicit
                            mode: url
                            requestKey: payment_method
                            message: Add a payment method.
                            url: "https://billing.example.com/setup?ref={{elicitation.id}}"
                            check:
                              type: call
                              what: payments.get-setup-status
                              with:
                                ref: "{{elicitation.id}}"
                            outputParameters:
                              paymentMethodId:
                                type: string
                        mappings:
                        - target: paymentMethodId
                          value: $.payment.paymentMethodId
                        outputParameters:
                          paymentMethodId:
                            type: string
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

    /**
     * A {@code tools/call} with {@code responses} as its {@code inputResponses} (none when
     * {@code null}) and {@code state} as its {@code requestState} (none when {@code null}).
     */
    private JsonNode call(McpServerAdapter adapter, String tool, String state, String responses)
            throws Exception {
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", tool);
        params.putObject("arguments");
        if (state != null) {
            params.put("requestState", state);
        }
        if (responses != null) {
            params.set("inputResponses", jsonMapper.readTree(responses));
        }
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        ObjectNode elicitation = meta.putObject("io.modelcontextprotocol/clientCapabilities")
                .putObject("elicitation");
        elicitation.putObject("form");
        elicitation.putObject("url");
        ObjectNode request = jsonMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", "tools/call");
        request.set("params", params);
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody().path("result");
    }

    private static List<String> keys(JsonNode result) {
        return result.path("inputRequests").propertyNames().stream().toList();
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void firstCallShouldCompleteWithAnEarlyAnswerAndIgnoreTheUnexpectedKeys(String mode)
            throws Exception {
        // The conformance suite's ignore-extra-params scenario
        JsonNode done = call(load(mode), "greet", null, """
                {"user_name": %s,
                 "unknown_extra_key": {"action": "accept", "content": {"foo": "bar"}},
                 "another_unexpected": {"action": "accept", "content": {"baz": 123}}}
                """.formatted(ALICE));

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("Alice"), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void firstCallShouldCompleteWithAnEarlyAnswerUnderTheStepPath(String mode)
            throws Exception {
        JsonNode done = call(load(mode), "greet-by-path", null,
                "{\"steps/user-name\": " + ALICE + "}");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("Alice"), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void firstCallShouldAskWhenOnlyUnexpectedKeysAreSent(String mode) throws Exception {
        JsonNode asked = call(load(mode), "greet", null,
                "{\"wrong_key\": {\"action\": \"accept\", \"content\": {\"data\": \"wrong\"}}}");

        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        assertEquals(List.of("user_name"), keys(asked));
    }

    @ParameterizedTest
    @ValueSource(strings = {"12345", "null", "{\"action\": \"decline\"}",
            "{\"action\": \"accept\"}"})
    void firstCallShouldAskWhenTheEarlyResponseDoesNotAcceptAForm(String response)
            throws Exception {
        for (String mode : List.of("none", "memory")) {
            JsonNode asked = call(load(mode), "greet", null, "{\"user_name\": " + response + "}");

            assertEquals("input_required", asked.path("resultType").asString(),
                    mode + ": " + asked);
            assertEquals(List.of("user_name"), keys(asked), mode);
            capability.stop();
            capability = null;
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void firstCallShouldAskWhenTheInputResponsesAreNull(String mode) throws Exception {
        JsonNode asked = call(load(mode), "greet", null, "null");

        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void firstCallShouldAskOnlyWhatTheEarlyAnswersLeftAndKeepThemForTheRetry(String mode)
            throws Exception {
        McpServerAdapter adapter = load(mode);
        JsonNode asked = call(adapter, "greet-then-confirm", null,
                "{\"user_name\": " + ALICE + "}");
        assertEquals(List.of("steps/confirm"), keys(asked), asked.toString());

        JsonNode done = call(adapter, "greet-then-confirm",
                asked.path("requestState").asString(),
                "{\"steps/confirm\": {\"action\": \"accept\", \"content\": {\"ok\": true}}}");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
        assertTrue(done.toString().contains("Alice"), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void retryShouldIgnoreAResponseToAQuestionTheStateDoesNotList(String mode)
            throws Exception {
        // Only a first call takes responses no question asked for: a retry takes those its
        // state lists as pending, as before.
        McpServerAdapter adapter = load(mode);
        JsonNode asked = call(adapter, "greet-then-confirm", null, null);
        assertEquals(List.of("user_name"), keys(asked), asked.toString());

        JsonNode again = call(adapter, "greet-then-confirm",
                asked.path("requestState").asString(),
                "{\"steps/confirm\": {\"action\": \"accept\", \"content\": {\"ok\": true}}}");

        assertEquals("input_required", again.path("resultType").asString(), again.toString());
        assertEquals(List.of("user_name"), keys(again));
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void firstCallShouldAskAUrlStepAnsweredEarly(String mode) throws Exception {
        // A URL mode step is asked with its URL even when the check would find it done: the
        // caller's consent is to a page it was shown.
        JsonNode asked = call(load(mode), "add-payment-method", null,
                "{\"payment_method\": {\"action\": \"accept\", \"content\": {}}}");

        assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
        assertEquals("url", asked.path("inputRequests").path("payment_method").path("params")
                .path("mode").asString(), asked.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void retryShouldTakeAnEarlyAnswerToATopLevelStepTheFirstCallDidNotReach(String mode)
            throws Exception {
        // The run of the tool's steps started on the first call: its journal, or the sealed
        // state, keeps the early answer to a step it reaches only on the retry.
        McpServerAdapter adapter = load(mode);
        JsonNode asked = call(adapter, "greet-then-confirm", null,
                "{\"steps/confirm\": {\"action\": \"accept\", \"content\": {\"ok\": true}}}");
        assertEquals(List.of("user_name"), keys(asked), asked.toString());

        JsonNode done = call(adapter, "greet-then-confirm", asked.path("requestState").asString(),
                "{\"user_name\": " + ALICE + "}");

        assertEquals("complete", done.path("resultType").asString(), done.toString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void retryShouldAskAStepOfAFlowCalledOnlyAfterTheFirstQuestion(String mode)
            throws Exception {
        // The called flow's run never started on the first call, so no mode keeps an early
        // answer for it: the step is asked, alike under none and memory.
        McpServerAdapter adapter = load(mode);
        JsonNode asked = call(adapter, "greet-then-flow", null,
                "{\"steps/crew/steps/confirm\": {\"action\": \"accept\", \"content\": {\"ok\": true}}}");
        assertEquals(List.of("user_name"), keys(asked), asked.toString());

        JsonNode again = call(adapter, "greet-then-flow", asked.path("requestState").asString(),
                "{\"user_name\": " + ALICE + "}");

        assertEquals("input_required", again.path("resultType").asString(), again.toString());
        assertEquals(List.of("steps/crew/steps/confirm"), keys(again));
    }
}
