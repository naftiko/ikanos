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
package io.ikanos.engine.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepRootsSpec;
import io.ikanos.spec.util.OperationStepSampleSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link ClientRequests}: the requests of {@code sample} and {@code roots} steps
 * (#1211), and the checks on the answers that become their outputs.
 */
class ClientRequestsTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private static OperationStepSampleSpec sample() {
        OperationStepSampleSpec step = new OperationStepSampleSpec("draft-reply", List.of(
                new OperationStepSampleSpec.Message("user", "Draft a reply to: {{ticket.body}}"),
                new OperationStepSampleSpec.Message("assistant", "Sure.")), 400);
        step.setSystemPrompt("You answer for {{team}}.");
        return step;
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    @Test
    void sampleRequestShouldRenderTheMessagesAndTheSystemPrompt() {
        JsonNode request = ClientRequests.sampleRequest(sample(),
                Map.of("ticket", Map.of("body", "My order is late"), "team", "Support"));

        assertEquals("sampling/createMessage", request.path("method").asString());
        JsonNode params = request.path("params");
        assertEquals("user", params.path("messages").get(0).path("role").asString());
        assertEquals("text", params.path("messages").get(0).path("content").path("type")
                .asString());
        assertEquals("Draft a reply to: My order is late",
                params.path("messages").get(0).path("content").path("text").asString());
        assertEquals("assistant", params.path("messages").get(1).path("role").asString());
        assertEquals("You answer for Support.", params.path("systemPrompt").asString());
        assertEquals(400, params.path("maxTokens").asInt());
        assertFalse(params.has("temperature"));
        assertFalse(params.has("modelPreferences"));
    }

    @Test
    void sampleRequestShouldSendTheOptionalSettingsAsWritten() {
        OperationStepSampleSpec step = sample();
        step.setTemperature(0.2);
        step.setStopSequences(List.of("END"));
        step.setModelPreferences(Map.of("hints", List.of(Map.of("name", "claude")),
                "speedPriority", 0.5));

        JsonNode params = ClientRequests.sampleRequest(step,
                Map.of("ticket", Map.of("body", "x"), "team", "y")).path("params");

        assertEquals(0.2, params.path("temperature").asDouble());
        assertEquals("END", params.path("stopSequences").get(0).asString());
        assertEquals("claude", params.path("modelPreferences").path("hints").get(0)
                .path("name").asString());
        assertEquals(0.5, params.path("modelPreferences").path("speedPriority").asDouble());
    }

    @Test
    void sampleRequestShouldFailNamingTheVariableNothingProvides() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> ClientRequests.sampleRequest(sample(), Map.of("team", "Support")));

        assertTrue(e.getMessage().contains("ticket.body"), e.getMessage());
        assertTrue(e.getMessage().contains("draft-reply"), e.getMessage());
    }

    @Test
    void rootsRequestShouldBeAnEmptyRootsList() {
        JsonNode request = ClientRequests.rootsRequest();

        assertEquals("roots/list", request.path("method").asString());
        assertTrue(request.path("params").isObject() && request.path("params").isEmpty());
    }

    @Test
    void requirementOfShouldNameTheCapabilityOfEachMethod() {
        assertEquals("sampling", ClientRequests.requirementOf(
                json("{\"method\":\"sampling/createMessage\",\"params\":{}}")));
        assertEquals("roots", ClientRequests.requirementOf(
                json("{\"method\":\"roots/list\",\"params\":{}}")));
        assertEquals("url", ClientRequests.requirementOf(
                json("{\"method\":\"elicitation/create\",\"params\":{\"mode\":\"url\"}}")));
        assertEquals("form", ClientRequests.requirementOf(
                json("{\"method\":\"elicitation/create\",\"params\":{}}")));
    }

    @Test
    void sampleOutputShouldKeepTheTextAndTheMembersOfACreateMessageResult() {
        JsonNode output = ClientRequests.sampleOutput(sample(), json("""
                {"role":"assistant","content":{"type":"text","text":"Paris."},
                 "model":"test-model","stopReason":"endTurn","_meta":{"x":1},"extra":true}
                """));

        assertEquals("Paris.", output.path("text").asString());
        assertEquals("test-model", output.path("model").asString());
        assertEquals("endTurn", output.path("stopReason").asString());
        assertEquals("assistant", output.path("role").asString());
        assertEquals("text", output.path("content").path("type").asString());
        assertFalse(output.has("_meta"));
        assertFalse(output.has("extra"));
    }

    @Test
    void sampleOutputShouldJoinTheTextBlocksOfAContentList() {
        JsonNode output = ClientRequests.sampleOutput(sample(), json("""
                {"content":[{"type":"text","text":"Hello, "},
                            {"type":"image","data":"AA==","mimeType":"image/png"},
                            {"type":"text","text":"world"}],
                 "model":"m"}
                """));

        assertEquals("Hello, world", output.path("text").asString());
        assertEquals(3, output.path("content").size());
    }

    @Test
    void sampleOutputShouldHaveNoTextWhenTheContentHasNone() {
        JsonNode output = ClientRequests.sampleOutput(sample(), json("""
                {"content":{"type":"image","data":"AA==","mimeType":"image/png"},"model":"m"}
                """));

        assertFalse(output.has("text"));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "\"Paris\"",
        "{\"action\":\"accept\",\"content\":{\"name\":\"Ada\"}}",
        "{\"content\":{\"type\":\"text\",\"text\":\"Paris\"}}",
        "{\"content\":{\"type\":\"text\",\"text\":\"Paris\"},\"model\":42}",
        "{\"model\":\"m\"}",
        "{\"content\":[],\"model\":\"m\"}",
        "{\"content\":{\"text\":\"Paris\"},\"model\":\"m\"}",
        "{\"content\":{\"type\":\"text\"},\"model\":\"m\"}",
        "{\"role\":\"user\",\"content\":{\"type\":\"text\",\"text\":\"Paris\"},\"model\":\"m\"}"
    })
    void sampleOutputShouldRefuseAnAnswerThatIsNotACreateMessageResult(String answer) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClientRequests.sampleOutput(sample(), json(answer)));

        assertTrue(e.getMessage().contains("draft-reply"), e.getMessage());
    }

    @Test
    void sampleOutputShouldRefuseNoAnswer() {
        assertThrows(IllegalArgumentException.class,
                () -> ClientRequests.sampleOutput(sample(), null));
    }

    @Test
    void rootsOutputShouldKeepTheUriAndNameOfEachRoot() {
        JsonNode output = ClientRequests.rootsOutput(new OperationStepRootsSpec("workspace"),
                json("""
                        {"roots":[{"uri":"file:///test/root","name":"Test Root","_meta":{}},
                                  {"uri":"file:///other"}],"extra":1}
                        """));

        assertEquals(2, output.path("roots").size());
        assertEquals("file:///test/root", output.path("roots").get(0).path("uri").asString());
        assertEquals("Test Root", output.path("roots").get(0).path("name").asString());
        assertFalse(output.path("roots").get(0).has("_meta"));
        assertFalse(output.path("roots").get(1).has("name"));
        assertFalse(output.has("extra"));
    }

    @Test
    void rootsOutputShouldAcceptAnEmptyList() {
        JsonNode output = ClientRequests.rootsOutput(new OperationStepRootsSpec("workspace"),
                Map.of("roots", List.of()));

        assertTrue(output.path("roots").isArray() && output.path("roots").isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "[]",
        "{}",
        "{\"roots\":{}}",
        "{\"roots\":[\"file:///a\"]}",
        "{\"roots\":[{\"name\":\"a\"}]}",
        "{\"roots\":[{\"uri\":\"https://example.com/repo\"}]}",
        "{\"roots\":[{\"uri\":\"not a uri\"}]}",
        "{\"roots\":[{\"uri\":\"file:///a\",\"name\":7}]}"
    })
    void rootsOutputShouldRefuseAnAnswerThatIsNotAListRootsResult(String answer) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClientRequests.rootsOutput(new OperationStepRootsSpec("workspace"),
                        json(answer)));

        assertTrue(e.getMessage().contains("workspace"), e.getMessage());
    }

    @Test
    void checkAnswerShouldRefuseAMalformedSamplingAnswerNamingItsKey() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> ClientRequests.checkAnswer("reply",
                        json("{\"method\":\"sampling/createMessage\"}"),
                        json("{\"content\":{\"type\":\"text\",\"text\":\"hi\"}}")));

        assertEquals("Input response 'reply': the answer to its sampling request names no model",
                refused.getMessage());
    }

    @Test
    void checkAnswerShouldRefuseAMalformedRootsAnswer() {
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> ClientRequests.checkAnswer("steps/workspace",
                        json("{\"method\":\"roots/list\"}"), json("{\"roots\":\"x\"}")));

        assertTrue(refused.getMessage().startsWith("Input response 'steps/workspace'"),
                refused.getMessage());
    }

    @Test
    void checkAnswerShouldAcceptWellFormedAnswersAndLeaveElicitationToItsStep() {
        ClientRequests.checkAnswer("reply", json("{\"method\":\"sampling/createMessage\"}"),
                json("{\"role\":\"assistant\",\"model\":\"m\","
                        + "\"content\":{\"type\":\"text\",\"text\":\"hi\"}}"));
        ClientRequests.checkAnswer("roots", json("{\"method\":\"roots/list\"}"),
                json("{\"roots\":[{\"uri\":\"file:///work\"}]}"));
        ClientRequests.checkAnswer("confirm", json("{\"method\":\"elicitation/create\"}"),
                json("\"anything\""));
        ClientRequests.checkAnswer("unknown", null, json("{}"));
    }
}
