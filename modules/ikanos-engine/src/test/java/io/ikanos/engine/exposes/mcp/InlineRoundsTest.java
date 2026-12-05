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

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The responses a first call may send before any question (SEP-2322, #1320). */
class InlineRoundsTest {

    private final ObjectMapper json = IkanosMappers.json();

    @Test
    void earlyAnswersShouldKeepAnAcceptedFormUnderEveryKey() throws Exception {
        JsonNode responses = json.readTree("""
                {"user_name": {"action": "accept", "content": {"name": "Alice"}},
                 "unknown_extra_key": {"action": "accept", "content": {"foo": "bar"}}}
                """);

        JsonNode answers = InlineRounds.earlyAnswers(responses);

        assertEquals(List.of("user_name", "unknown_extra_key"),
                answers.propertyNames().stream().toList());
        assertEquals("Alice", answers.path("user_name").path("content").path("name").asString());
    }

    @ParameterizedTest
    @ValueSource(strings = {"12345", "null", "\"accept\"", "{\"action\": \"decline\"}",
            "{\"action\": \"cancel\"}", "{\"action\": \"accept\"}",
            "{\"action\": \"accept\", \"content\": \"Alice\"}", "{\"content\": {\"name\": \"A\"}}"})
    void earlyAnswersShouldIgnoreAResponseThatDoesNotAcceptAForm(String response)
            throws Exception {
        JsonNode responses = json.readTree("{\"user_name\": " + response + "}");

        assertTrue(InlineRounds.earlyAnswers(responses).isEmpty());
    }

    @ParameterizedTest
    @ValueSource(strings = {"null", "[]", "\"user_name\""})
    void earlyAnswersShouldBeEmptyWhenTheResponsesAreNotAnObject(String responses)
            throws Exception {
        assertTrue(InlineRounds.earlyAnswers(json.readTree(responses)).isEmpty());
    }

    @Test
    void earlyAnswersShouldBeEmptyWithoutResponses() {
        assertTrue(InlineRounds.earlyAnswers(null).isEmpty());
    }
}
