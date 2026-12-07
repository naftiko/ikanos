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
 * Batched input requests (#1308): consecutive {@code elicit} steps that read nothing of each
 * other are asked in one round. A retry answering some of them is asked again for the others
 * only, an unknown key is ignored, and an answer that lacks a field or has one of another type is
 * asked again under the same key. A step that reads an earlier answer is asked once that answer
 * is in. The same holds whether the call replays its steps ({@code none}) or resumes a journaled
 * execution ({@code memory}).
 */
class McpBatchedInputRequestsIntegrationTest {

    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final String SHIP = "steps/ship";
    private static final String CREW = "crew_size";
    private static final String CONFIRM = "steps/confirm";

    private final ObjectMapper yamlMapper = IkanosMappers.yaml();
    private final ObjectMapper jsonMapper = IkanosMappers.json();

    private static String capability(String mode) {
        return """
                ikanos: "%s"
                info:
                  title: "Voyage booking"
                  description: "Several questions in one round"
                capability:
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: voyage-desk
                    description: Voyage desk.
                    tools:
                      book-voyage:
                        description: Book a voyage.
                        steps:
                          - name: ship
                            type: elicit
                            message: Which ship sails?
                            fields:
                              name:
                                type: string
                          - name: crew
                            type: elicit
                            requestKey: crew_size
                            message: How many crew members sail?
                            fields:
                              count:
                                type: integer
                              rank:
                                type: string
                                enum: [officer, rating]
                          - name: confirm
                            type: elicit
                            message: "Book {{ship.name}} with {{crew.count}} crew?"
                            fields:
                              ok:
                                type: boolean
                        mappings:
                        - target: ship
                          value: $.ship.name
                        - target: crew
                          value: $.crew.count
                        - target: confirmed
                          value: $.confirm.ok
                        outputParameters:
                          ship:
                            type: string
                          crew:
                            type: integer
                          confirmed:
                            type: boolean
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                      mode: %s
                      sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), mode, SEALING_KEY);
    }

    private static McpServerAdapter mcp(Capability capability) {
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp) {
                return mcp;
            }
        }
        throw new IllegalStateException("No MCP adapter");
    }

    /** Calls {@code book-voyage}, answering with {@code responses} under the state of {@code asked}. */
    private JsonNode call(McpServerAdapter adapter, JsonNode asked, String responses)
            throws Exception {
        ObjectNode params = jsonMapper.createObjectNode();
        params.put("name", "book-voyage");
        params.putObject("arguments");
        if (asked != null) {
            params.put("requestState", asked.path("requestState").asString());
            params.set("inputResponses", jsonMapper.readTree(responses));
        }
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities").putObject("elicitation");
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

    private static String accept(String key, String content) {
        return "{\"" + key + "\":{\"action\":\"accept\",\"content\":" + content + "}}";
    }

    private Capability load(String mode) throws Exception {
        return new Capability(yamlMapper.readValue(capability(mode), IkanosSpec.class));
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void independentStepsShouldBeAskedInOneRound(String mode) throws Exception {
        Capability capability = load(mode);
        try {
            JsonNode asked = call(mcp(capability), null, null);

            assertEquals("input_required", asked.path("resultType").asString(), asked.toString());
            assertEquals(List.of(SHIP, CREW), keys(asked), asked.toString());
            assertEquals("integer", asked.path("inputRequests").path(CREW).path("params")
                    .path("requestedSchema").path("properties").path("count").path("type")
                    .asString());
        } finally {
            capability.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aPartialAnswerShouldAskAgainForTheMissingOnlyThenTheDependentStep(String mode)
            throws Exception {
        Capability capability = load(mode);
        try {
            McpServerAdapter adapter = mcp(capability);
            JsonNode asked = call(adapter, null, null);

            // One answer, and one to a key nobody asked, which is ignored.
            JsonNode partial = call(adapter, asked, "{\"" + SHIP
                    + "\":{\"action\":\"accept\",\"content\":{\"name\":\"Northern Star\"}},"
                    + "\"not_requested\":{\"action\":\"accept\",\"content\":{\"foo\":1}}}");
            assertEquals("input_required", partial.path("resultType").asString(),
                    partial.toString());
            assertEquals(List.of(CREW), keys(partial), partial.toString());

            JsonNode confirming = call(adapter, partial,
                    accept(CREW, "{\"count\":12,\"rank\":\"officer\"}"));
            assertEquals(List.of(CONFIRM), keys(confirming), confirming.toString());
            assertEquals("Book Northern Star with 12 crew?", confirming.path("inputRequests")
                    .path(CONFIRM).path("params").path("message").asString());

            JsonNode done = call(adapter, confirming, accept(CONFIRM, "{\"ok\":true}"));
            assertEquals("complete", done.path("resultType").asString(), done.toString());
            String text = done.path("content").path(0).path("text").asString();
            assertTrue(text.contains("Northern Star") && text.contains("12")
                    && text.contains("true"), done.toString());
        } finally {
            capability.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void allAnswersInOneRetryShouldMoveOnToTheDependentStep(String mode) throws Exception {
        Capability capability = load(mode);
        try {
            McpServerAdapter adapter = mcp(capability);
            JsonNode asked = call(adapter, null, null);

            JsonNode confirming = call(adapter, asked, "{\"" + SHIP
                    + "\":{\"action\":\"accept\",\"content\":{\"name\":\"Aurora\"}},\"" + CREW
                    + "\":{\"action\":\"accept\",\"content\":{\"count\":3,\"rank\":\"rating\"}}}");

            assertEquals(List.of(CONFIRM), keys(confirming), confirming.toString());
            assertEquals("Book Aurora with 3 crew?", confirming.path("inputRequests")
                    .path(CONFIRM).path("params").path("message").asString());
        } finally {
            capability.stop();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"count\":\"twelve\",\"rank\":\"officer\"}",
        "{\"count\":12}",
        "{\"count\":12,\"rank\":\"captain\"}",
        "{\"count\":1.5,\"rank\":\"officer\"}"})
    void anInvalidAnswerShouldBeAskedAgainUnderTheSameKey(String content) throws Exception {
        for (String mode : List.of("none", "memory")) {
            Capability capability = load(mode);
            try {
                McpServerAdapter adapter = mcp(capability);
                JsonNode asked = call(adapter, null, null);
                JsonNode partial = call(adapter, asked,
                        accept(SHIP, "{\"name\":\"Northern Star\"}"));

                JsonNode again = call(adapter, partial, accept(CREW, content));
                assertEquals("input_required", again.path("resultType").asString(),
                        mode + ": " + again);
                assertEquals(List.of(CREW), keys(again), mode + ": " + again);

                // The valid answer that follows is taken, and the ship's answer was kept.
                JsonNode confirming = call(adapter, again,
                        accept(CREW, "{\"count\":12,\"rank\":\"officer\"}"));
                assertEquals(List.of(CONFIRM), keys(confirming), mode + ": " + confirming);
            } finally {
                capability.stop();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{}", "{\"name\":42}", "{\"name\":null}"})
    void anInvalidAnswerToAStepKeyedByItsPathShouldBeAskedAgainUnderThatPath(String content)
            throws Exception {
        for (String mode : List.of("none", "memory")) {
            Capability capability = load(mode);
            try {
                McpServerAdapter adapter = mcp(capability);
                JsonNode asked = call(adapter, null, null);

                JsonNode again = call(adapter, asked, accept(SHIP, content));
                assertEquals("input_required", again.path("resultType").asString(),
                        mode + ": " + again);
                assertEquals(List.of(SHIP, CREW), keys(again), mode + ": " + again);

                // The valid answer that follows is taken: the dependent step reads it.
                JsonNode confirming = call(adapter, again, "{\"" + SHIP
                        + "\":{\"action\":\"accept\",\"content\":{\"name\":\"Northern Star\"}},\""
                        + CREW + "\":{\"action\":\"accept\",\"content\":"
                        + "{\"count\":12,\"rank\":\"officer\"}}}");
                assertEquals(List.of(CONFIRM), keys(confirming), mode + ": " + confirming);
                assertEquals("Book Northern Star with 12 crew?", confirming.path("inputRequests")
                        .path(CONFIRM).path("params").path("message").asString(),
                        mode + ": " + confirming);
            } finally {
                capability.stop();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"none", "memory"})
    void aDeclinedAnswerInABatchShouldEndTheCall(String mode) throws Exception {
        Capability capability = load(mode);
        try {
            McpServerAdapter adapter = mcp(capability);
            JsonNode asked = call(adapter, null, null);

            JsonNode declined = call(adapter, asked,
                    "{\"" + CREW + "\":{\"action\":\"decline\"}}");

            assertTrue(!"input_required".equals(declined.path("resultType").asString()),
                    declined.toString());
            assertTrue(declined.path("isError").asBoolean(), declined.toString());
        } finally {
            capability.stop();
        }
    }
}
