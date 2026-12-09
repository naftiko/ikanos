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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionView;
import io.ikanos.durable.NodePath;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepRootsSpec;
import io.ikanos.spec.util.OperationStepSampleSpec;
import io.ikanos.spec.util.OperationStepSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Batched input requests (#1308, #1339): which {@code elicit}, {@code sample} and {@code roots}
 * steps a round asks together, and which answers answer a step.
 */
class ElicitationBatchTest {

    private static final ObjectMapper JSON = IkanosMappers.json();

    private static OperationStepElicitSpec form(String name, String message,
            Map<String, Object> fields) {
        return new OperationStepElicitSpec(name, message, fields);
    }

    private static Map<String, Object> stringField(String name) {
        return Map.of(name, Map.of("type", "string"));
    }

    private static JsonNode json(String text) {
        return JSON.readTree(text);
    }

    @Test
    void readsShouldNameWhatTheMessageTheUrlAndTheCheckRead() {
        OperationStepElicitSpec step = new OperationStepElicitSpec("pay", "Pay for {{ship.name}}",
                null);
        step.setMode(OperationStepElicitSpec.URL);
        step.setUrl("https://pay.example.com/{{voyage}}?ref={{elicitation.id}}");
        step.setCheck(new OperationStepCallSpec("check", "payments.status",
                Map.of("ref", "{{elicitation.id}}", "nested", Map.of("crew", "{{crew.count}}"))));

        assertEquals(Set.of("ship", "voyage", "elicitation", "crew"), Elicitation.reads(step));
    }

    @Test
    void answersShouldAcceptEveryFieldOfItsType() {
        Map<String, Object> fields = new LinkedHashMap<>();
        fields.put("name", Map.of("type", "string"));
        fields.put("count", Map.of("type", "integer"));
        fields.put("weight", Map.of("type", "number"));
        fields.put("ok", Map.of("type", "boolean"));
        fields.put("rank", Map.of("type", "string", "enum", List.of("officer", "rating")));
        OperationStepElicitSpec step = form("crew", "Crew?", fields);

        assertTrue(Elicitation.answers(step, json("{\"action\":\"accept\",\"content\":{"
                + "\"name\":\"Ada\",\"count\":3.0,\"weight\":1.5,\"ok\":false,"
                + "\"rank\":\"rating\",\"extra\":1}}")));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "{\"action\":\"accept\"}",
        "{\"action\":\"accept\",\"content\":{}}",
        "{\"action\":\"accept\",\"content\":{\"name\":null}}",
        "{\"action\":\"accept\",\"content\":{\"name\":12}}",
        "{\"action\":\"accept\",\"content\":\"Ada\"}"})
    void answersShouldRefuseAnAcceptedAnswerWithoutAFieldOfItsType(String answer) {
        assertFalse(Elicitation.answers(form("ship", "Ship?", stringField("name")),
                json(answer)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"action\":\"decline\"}", "{\"action\":\"cancel\"}", "12345"})
    void answersShouldLeaveADeclineOrAnythingElseToTheStep(String answer) {
        assertTrue(Elicitation.answers(form("ship", "Ship?", stringField("name")),
                json(answer)));
    }

    @Test
    void answersShouldLeaveAUrlModeAnswerToTheCheck() {
        OperationStepElicitSpec step = new OperationStepElicitSpec("pay", "Pay", null);
        step.setMode(OperationStepElicitSpec.URL);

        assertTrue(Elicitation.answers(step, json("{\"action\":\"accept\"}")));
    }

    /** A view with the given updates and no outcome. */
    private static ExecutionView view(Map<NodePath, Object> updates) {
        return new ExecutionView() {
            @Override
            public io.ikanos.durable.ExecutionId executionId() {
                return new io.ikanos.durable.ExecutionId("test");
            }

            @Override
            public Object input() {
                return null;
            }

            @Override
            public java.time.Instant now() {
                return java.time.Instant.EPOCH;
            }

            @Override
            public Optional<ActionOutcome> outcome(NodePath path) {
                return Optional.empty();
            }

            @Override
            public Optional<Object> update(NodePath path) {
                return Optional.ofNullable(updates.get(path));
            }

            @Override
            public Optional<Object> decision(NodePath path) {
                return Optional.empty();
            }

            @Override
            public boolean timerFired(NodePath path) {
                return false;
            }
        };
    }

    private static List<NodePath> awaited(List<Command> commands) {
        List<NodePath> paths = new ArrayList<>();
        for (Command command : commands) {
            paths.add(((Command.AwaitUpdate) command).path());
        }
        return paths;
    }

    private static List<Command> next(Map<String, OperationStepSpec> steps,
            Map<NodePath, Object> updates, List<String> ran) {
        ExecutionTree tree = ExecutionTree.compile(steps, null);
        StepRun run = new StepRun(null);
        NodeRunner runner = (node, stepRun) -> {
            ran.add(node.step().getName());
            return null;
        };
        return new StepInterpreter(tree, run, runner).next(view(updates));
    }

    @Test
    void consecutiveIndependentStepsShouldBeAwaitedTogether() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("ship", form("ship", "Ship?", stringField("name")));
        steps.put("crew", form("crew", "Crew for {{voyage}}?", stringField("count")));
        steps.put("confirm", form("confirm", "Book {{ship.name}}?", stringField("ok")));

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("ship"),
                NodePath.of("steps").child("crew")), awaited(commands));
    }

    @Test
    void anAnsweredStepOfTheBatchShouldRunWhileTheOtherIsAwaited() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("ship", form("ship", "Ship?", stringField("name")));
        steps.put("crew", form("crew", "Crew?", stringField("count")));
        List<String> ran = new ArrayList<>();

        List<Command> commands = next(steps,
                Map.of(NodePath.of("steps").child("crew"), json("{\"action\":\"accept\"}")), ran);

        assertEquals(List.of(NodePath.of("steps").child("ship")), awaited(commands));
        assertEquals(List.of("crew"), ran);
    }

    @Test
    void anotherKindOfStepShouldEndTheBatch() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("ship", form("ship", "Ship?", stringField("name")));
        steps.put("book", new OperationStepCallSpec("book", "port.book-slot"));
        steps.put("crew", form("crew", "Crew?", stringField("count")));

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("ship")), awaited(commands));
    }

    private static OperationStepSampleSpec sample(String name, String text) {
        return new OperationStepSampleSpec(name,
                List.of(new OperationStepSampleSpec.Message("user", text)), 50);
    }

    @Test
    void readsShouldNameWhatTheMessagesAndTheSystemPromptOfASampleStepRead() {
        OperationStepSampleSpec step = new OperationStepSampleSpec("draft", List.of(
                new OperationStepSampleSpec.Message("user", "Summarize {{ticket.body}}"),
                new OperationStepSampleSpec.Message("assistant", "Noted."),
                new OperationStepSampleSpec.Message("user", "For {{customer}}")), 50);
        step.setSystemPrompt("You answer for {{team.name}}.");

        assertEquals(Set.of("ticket", "customer", "team"), Elicitation.reads(step));
    }

    @Test
    void readsShouldNameNothingForARootsStep() {
        assertEquals(Set.of(), Elicitation.reads(new OperationStepRootsSpec("workspace")));
    }

    @Test
    void readsShouldDispatchAnElicitStepToItsOwnTemplates() {
        OperationStepSpec step = form("crew", "Crew for {{voyage}}?", stringField("count"));

        assertEquals(Set.of("voyage"), Elicitation.reads(step));
    }

    @Test
    void consecutiveIndependentElicitSampleAndRootsStepsShouldBeAwaitedTogether() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("user-name", form("user-name", "What is your name?", stringField("name")));
        steps.put("greeting", sample("greeting", "Generate a greeting"));
        steps.put("client-roots", new OperationStepRootsSpec("client-roots"));

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("user-name"),
                NodePath.of("steps").child("greeting"),
                NodePath.of("steps").child("client-roots")), awaited(commands));
    }

    @Test
    void aSampleStepThatReadsAnAskedStepShouldEndTheBatch() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("user-name", form("user-name", "What is your name?", stringField("name")));
        steps.put("greeting", sample("greeting", "Greet {{user-name.name}}"));
        steps.put("client-roots", new OperationStepRootsSpec("client-roots"));

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("user-name")), awaited(commands));
    }

    @Test
    void anElicitStepThatReadsAnAskedRootsStepShouldEndTheBatch() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("workspace", new OperationStepRootsSpec("workspace"));
        steps.put("pick", form("pick", "Use {{workspace.roots.0.uri}}?", stringField("ok")));

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("workspace")), awaited(commands));
    }

    @Test
    void anAnsweredSampleStepOfTheBatchShouldRunWhileTheOthersAreAwaited() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("user-name", form("user-name", "What is your name?", stringField("name")));
        steps.put("greeting", sample("greeting", "Generate a greeting"));
        steps.put("client-roots", new OperationStepRootsSpec("client-roots"));
        List<String> ran = new ArrayList<>();

        List<Command> commands = next(steps, Map.of(NodePath.of("steps").child("greeting"),
                json("{\"model\":\"m\",\"content\":{\"type\":\"text\",\"text\":\"Hi\"}}")),
                ran);

        assertEquals(List.of(NodePath.of("steps").child("user-name"),
                NodePath.of("steps").child("client-roots")), awaited(commands));
        assertEquals(List.of("greeting"), ran);
    }

    @Test
    void anEndStepShouldEndTheRoundInsteadOfCompletingTheRun() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("ship", form("ship", "Ship?", stringField("name")));
        steps.put("stop", new io.ikanos.spec.util.OperationStepEndSpec("stop"));

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("ship")), awaited(commands));
    }

    @Test
    void aGuardedEndStepShouldEndTheRoundBeforeItsGuardIsDecided() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("ship", form("ship", "Ship?", stringField("name")));
        io.ikanos.spec.util.OperationStepEndSpec stop =
                new io.ikanos.spec.util.OperationStepEndSpec("stop");
        stop.setOnlyIf("ship.wants");
        steps.put("stop", stop);

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("ship")), awaited(commands));
    }

    @Test
    void anElicitStepGuardedOnAPendingAnswerShouldEndTheRound() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("a", form("a", "A?", stringField("wants")));
        OperationStepElicitSpec b = form("b", "B?", stringField("x"));
        b.setOnlyIf("a.wants");
        steps.put("b", b);
        steps.put("c", form("c", "C?", stringField("y")));

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("a")), awaited(commands));
    }

    @ParameterizedTest
    @ValueSource(strings = {"pick-ship.wants", "pick_ship.wants == 'yes'"})
    void anElicitStepGuardedOnAPendingDashedStepShouldEndTheRound(String guard) {
        // A CEL guard names a dashed step in its snake form: pick_ship reads pick-ship
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("pick-ship", form("pick-ship", "Ship?", stringField("wants")));
        OperationStepElicitSpec confirm = form("confirm", "Confirm?", stringField("ok"));
        confirm.setOnlyIf(guard);
        steps.put("confirm", confirm);
        steps.put("c", form("c", "C?", stringField("y")));

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("pick-ship")), awaited(commands));
    }

    @Test
    void aGuardedEndStepShouldEndTheRoundWhenItsGuardNamesADashedStepInItsSnakeForm() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("pick-ship", form("pick-ship", "Ship?", stringField("wants")));
        io.ikanos.spec.util.OperationStepEndSpec stop =
                new io.ikanos.spec.util.OperationStepEndSpec("stop");
        stop.setOnlyIf("pick_ship.wants == 'no'");
        steps.put("stop", stop);
        steps.put("c", form("c", "C?", stringField("y")));

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("pick-ship")), awaited(commands));
    }

    @Test
    void anElicitStepGuardedOnAnInputShouldJoinTheRound() {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        steps.put("a", form("a", "A?", stringField("wants")));
        OperationStepElicitSpec b = form("b", "B?", stringField("x"));
        b.setOnlyIf("true");
        steps.put("b", b);

        List<Command> commands = next(steps, Map.of(), new ArrayList<>());

        assertEquals(List.of(NodePath.of("steps").child("a"), NodePath.of("steps").child("b")),
                awaited(commands));
    }
}
