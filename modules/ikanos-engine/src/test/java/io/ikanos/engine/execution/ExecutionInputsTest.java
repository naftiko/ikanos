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

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;

import io.ikanos.durable.NodePath;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepSpec;

/**
 * Answers to {@code elicit} steps, addressed by the full path of calling steps so that two called
 * flows whose elicit steps share a name are asked, and answered, apart.
 */
class ExecutionInputsTest {

    private static final NodePath CREW = new NodePath("steps/crew");
    private static final NodePath CARGO = new NodePath("steps/cargo");
    private static final NodePath CONFIRM = new NodePath("steps/confirm");

    @Test
    void aCalledFlowShouldSeeOnlyTheAnswersAddressedUnderItsCallingStep() throws Exception {
        Map<NodePath, Object> answers = Map.of(
                new NodePath("steps/crew/steps/confirm"), "crew-answer",
                new NodePath("steps/cargo/steps/confirm"), "cargo-answer");

        Map<NodePath, Object> seen = ExecutionInputs.with(answers,
                () -> ExecutionInputs.within(ExecutionInputs.capture(), CARGO,
                        ExecutionInputs::current));

        assertEquals(Map.of(CONFIRM, "cargo-answer"), seen);
    }

    @Test
    void aQuestionShouldBeKeyedByTheFullPathOfItsCallingSteps() throws Exception {
        NodePath key = ExecutionInputs.with(Map.of(),
                () -> ExecutionInputs.within(ExecutionInputs.capture(), CREW,
                        () -> ExecutionInputs.within(ExecutionInputs.capture(),
                                new NodePath("steps/inspect"),
                                () -> ExecutionInputs.qualify(CONFIRM))));

        assertEquals(new NodePath("steps/crew/steps/inspect/steps/confirm"), key);
    }

    @Test
    void aTopLevelQuestionShouldKeepItsOwnPath() {
        assertEquals(CONFIRM, ExecutionInputs.qualify(CONFIRM));
    }

    private static ExecutionTree keyed(String requestKey) {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        OperationStepElicitSpec step = new OperationStepElicitSpec("confirm", null,
                Map.of("ok", Map.of("type", "boolean")));
        step.setRequestKey(requestKey);
        steps.put("confirm", step);
        return ExecutionTree.compile(steps, null);
    }

    @Test
    void keyOfShouldBeTheRequestKeyAsWrittenAtAnyDepth() throws Exception {
        StepNode node = keyed("user_name").nodes().get(0);

        NodePath key = ExecutionInputs.with(Map.of(),
                () -> ExecutionInputs.within(ExecutionInputs.capture(), CREW,
                        () -> ExecutionInputs.keyOf(node, node.path())));

        assertEquals(new NodePath("user_name"), key);
    }

    @Test
    void keyOfShouldBeTheQualifiedPathWithoutARequestKey() throws Exception {
        StepNode node = keyed(null).nodes().get(0);

        NodePath key = ExecutionInputs.with(Map.of(),
                () -> ExecutionInputs.within(ExecutionInputs.capture(), CREW,
                        () -> ExecutionInputs.keyOf(node, node.path())));

        assertEquals(new NodePath("steps/crew/steps/confirm"), key);
    }

    @Test
    void currentShouldHandAnAnswerUnderTheRequestKeyToTheStepPath() throws Exception {
        Map<NodePath, Object> answers = Map.of(new NodePath("user_name"), "yes",
                new NodePath("steps/crew/steps/confirm"), "by-path");

        Map<NodePath, Object> seen = ExecutionInputs.with(answers,
                () -> ExecutionInputs.within(ExecutionInputs.capture(), CREW,
                        () -> ExecutionInputs.current(keyed("user_name"), null)));

        assertEquals(Map.of(CONFIRM, "yes"), seen);
    }

    @Test
    void currentShouldIgnoreAnAnswerUnderThePathOfAStepWithARequestKey() throws Exception {
        Map<NodePath, Object> seen = ExecutionInputs.with(Map.of(CONFIRM, "by-path"),
                () -> ExecutionInputs.current(keyed("user_name"), null));

        assertEquals(Map.of(), seen);
    }

    @Test
    void capturedAnswersShouldReachAnActionRunOnAnotherThread() throws Exception {
        Map<NodePath, Object> answers = Map.of(new NodePath("steps/crew/steps/confirm"), "yes");
        AtomicReference<Map<NodePath, Object>> seen = new AtomicReference<>();

        ExecutionInputs.with(answers, () -> {
            ExecutionInputs.Snapshot snapshot = ExecutionInputs.capture();
            // Parallel actions run on threads of their own, which inherit no thread-local.
            Thread thread = Thread.ofVirtual().start(() -> {
                try {
                    seen.set(ExecutionInputs.within(snapshot, CREW, ExecutionInputs::current));
                } catch (Exception e) {
                    throw new IllegalStateException(e);
                }
            });
            thread.join();
            return null;
        });

        assertEquals(Map.of(CONFIRM, "yes"), seen.get());
    }

    @Test
    void recordAddressedShouldKeepOnlyTheKeysAnElicitStepOfTheRunCouldTake() throws Exception {
        // #1320: a call that replays seals only the early answers a journal would keep.
        Set<String> addressed = ConcurrentHashMap.newKeySet();
        ExecutionTree tree = keyed(null);
        Map<NodePath, Object> answers = Map.of(
                new NodePath("steps/crew/steps/confirm"), "answer",
                new NodePath("steps/crew/steps/confirm@2"), "second",
                new NodePath("steps/crew/steps/other"), "stray",
                new NodePath("wrong_key"), "stray");

        ExecutionInputs.replaying(answers, Map.of(), addressed,
                () -> ExecutionInputs.within(ExecutionInputs.capture(), CREW, () -> {
                    ExecutionInputs.recordAddressed(tree, ExecutionInputs.current(tree, null));
                    return null;
                }));

        assertEquals(Set.of("steps/crew/steps/confirm", "steps/crew/steps/confirm@2"),
                addressed);
    }

    @Test
    void recordAddressedShouldRecordTheRequestKeyOfAStepThatDeclaresOne() throws Exception {
        Set<String> addressed = ConcurrentHashMap.newKeySet();
        ExecutionTree tree = keyed("user_name");

        ExecutionInputs.replaying(Map.of(new NodePath("user_name"), "Alice"), Map.of(),
                addressed, () -> {
                    ExecutionInputs.recordAddressed(tree, ExecutionInputs.current(tree, null));
                    return null;
                });

        assertEquals(Set.of("user_name"), addressed);
    }
}
