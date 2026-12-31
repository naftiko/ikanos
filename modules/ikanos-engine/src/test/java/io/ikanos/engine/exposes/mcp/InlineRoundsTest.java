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

import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.execution.InputRequiredException;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/** The rounds of an inline call: its early answers (SEP-2322, #1320), and its binding (#1631). */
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

    private static final String ENTRY = "mrtr:ops/tools/call/ask";
    private static final String NARROW = "[\"alice\"]\n[\"app\",\"read\"]";
    private static final String WIDE = "[\"alice\"]\n[\"app\",\"read\",\"write\"]";
    private static final String OTHER = "[\"alice\"]\n[\"app\",\"other\",\"read\"]";

    private final JournaledRunner runner = new JournaledRunner(
            MemoryStoreProvider.openStores(Clock.systemUTC()), new JsonPayloadCodec(),
            Clock.systemUTC(), "test");
    private final InlineRounds rounds =
            new InlineRounds(runner, Clock.systemUTC(), () -> false);
    private final AtomicInteger runs = new AtomicInteger();

    private InlineRounds.Round asked() {
        return rounds.run(ENTRY, NARROW, NARROW, null, null, 0, null, () -> {
            throw new InputRequiredException(List.of(new InputRequiredException.Question(
                    "steps/confirm", new OperationStepElicitSpec("confirm", "Confirm?",
                            Map.of("ok", Map.of("type", "boolean"))))));
        });
    }

    private InlineRounds.Round answer(InlineRounds.Round asked, String presented,
            Callable<JsonNode> work) {
        return rounds.run(ENTRY, NARROW, presented, null, asked.executionId(), asked.round(),
                json.readTree("{\"steps/confirm\":{\"action\":\"accept\",\"content\":{}}}"),
                () -> {
                    runs.incrementAndGet();
                    return work.call();
                });
    }

    /** What a process leaves when it stops once an answer is accepted, before the steps run. */
    @Test
    void anAcceptedAnswerShouldRaiseTheBindingBeforeAnyStepRuns() {
        InlineRounds.Round asked = asked();
        runner.deliver(asked.executionId(), InputRounds.ANSWERS.visit(1), json.readTree(
                "{\"steps/confirm\":{\"action\":\"accept\",\"content\":{}},"
                        + "\"ikanos:scopes\":[\"read\",\"write\"]}"));

        assertTrue(rounds.waiting(asked.executionId(), NARROW, NARROW).isEmpty());
        assertThrows(InlineRounds.NotAdmittedException.class,
                () -> answer(asked, NARROW, json::createObjectNode));
        assertEquals(0, runs.get(), "no step ran");

        assertEquals(WIDE, answer(asked, WIDE, json::createObjectNode).binding());
        assertEquals(1, runs.get());
    }

    /** An answer of the first token, whose steps the request of a wider one runs. */
    @Test
    void aWiderTokenThatRunsTheStepsOfAnotherAnswerShouldRaiseTheBindingFirst() {
        InlineRounds.Round asked = asked();
        runner.deliver(asked.executionId(), InputRounds.ANSWERS.visit(1),
                json.readTree("{\"steps/confirm\":{\"action\":\"accept\",\"content\":{}}}"));
        AtomicBoolean narrowAdmitted = new AtomicBoolean(true);

        InlineRounds.Round done = answer(asked, WIDE, () -> {
            narrowAdmitted.set(rounds.admitted(asked.executionId(), NARROW, NARROW).isPresent());
            return json.createObjectNode();
        });

        assertEquals(WIDE, done.binding());
        assertFalse(narrowAdmitted.get(), "raised in the journal before the steps ran");
        assertThrows(InlineRounds.NotAdmittedException.class,
                () -> answer(asked, NARROW, json::createObjectNode));
        assertThrows(InlineRounds.NotAdmittedException.class,
                () -> answer(asked, OTHER, json::createObjectNode));
        assertEquals(1, runs.get());
    }

    @Test
    void anAnswerWithTheSameScopesShouldLeaveTheBinding() {
        InlineRounds.Round asked = asked();

        assertEquals(NARROW, answer(asked, NARROW, json::createObjectNode).binding());
        assertTrue(rounds.admitted(asked.executionId(), NARROW, WIDE).isPresent());
    }

    @Test
    void earlyAnswersShouldBeEmptyWithoutResponses() {
        assertTrue(InlineRounds.earlyAnswers(null).isEmpty());
    }
}
