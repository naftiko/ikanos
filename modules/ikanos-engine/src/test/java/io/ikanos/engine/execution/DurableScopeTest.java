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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import java.time.Clock;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.jdbc.H2StoreProvider;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Step runs inside a {@link DurableScope}: journaled step by step, restored rather than run again,
 * and keyed by execution IDs that follow the call structure.
 */
public class DurableScopeTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ExecutionId ROOT = new ExecutionId("task-1");

    private final JournaledRunner runner = new JournaledRunner(
            MemoryStoreProvider.openStores(Clock.systemUTC()), new JsonPayloadCodec(),
            Clock.systemUTC(), "test");

    /** Simulates a process dying mid-step: an Error is not an action failure, nothing journals it. */
    private static final class Crash extends Error {
        private static final long serialVersionUID = 1L;
    }

    private static ExecutionTree tree(String... names) {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        for (String name : names) {
            steps.put(name, new OperationStepCallSpec(name, "port." + name));
        }
        return ExecutionTree.compile(steps, null);
    }

    /** A node runner recording each step's output as the real one does, and counting calls. */
    private static final class CountingRunner implements NodeRunner {
        final List<String> invoked = new ArrayList<>();
        final Set<String> crashOn = new HashSet<>();
        final Set<String> failOn = new HashSet<>();
        final Map<String, ExecutionTree> calls = new LinkedHashMap<>();
        final Map<String, Boolean> resumed = new LinkedHashMap<>();

        @Override
        public Object run(StepNode node, StepRun run) {
            String name = node.step().getName();
            invoked.add(name);
            resumed.put(name, DurableScope.isResumedAction());
            if (crashOn.remove(name)) {
                throw new Crash();
            }
            if (failOn.contains(name)) {
                throw new IllegalArgumentException("Port refused " + name);
            }
            if (calls.containsKey(name)) {
                // A step calling a flow: its steps run as a nested step run.
                Executions.runSteps(calls.get(name), new StepRun(null), this);
            }
            JsonNode output = JSON.createObjectNode().put("step", name);
            run.stepContext().storeStepOutput(name, output);
            run.runtimeParameters().put(name, JSON.convertValue(output, Object.class));
            return output;
        }
    }

    private StepRun runInScope(ExecutionTree tree, CountingRunner nodes) throws Exception {
        return DurableScope.with(runner, ROOT,
                () -> Executions.runSteps(tree, new StepRun(null), nodes));
    }

    /** Memory stores whose journal declares that several replicas share them. */
    private static Stores sharedStores() {
        Stores memory = MemoryStoreProvider.openStores(Clock.systemUTC());
        io.ikanos.durable.store.JournalStore journal = memory.journal();
        io.ikanos.durable.store.JournalStore shared = new io.ikanos.durable.store.JournalStore() {
            @Override
            public Set<io.ikanos.durable.store.StoreFeature> features() {
                Set<io.ikanos.durable.store.StoreFeature> features =
                        new HashSet<>(journal.features());
                features.add(io.ikanos.durable.store.StoreFeature.SHARED);
                return features;
            }

            @Override
            public void append(ExecutionId id, long expected, long token,
                    List<io.ikanos.durable.store.JournalEntry> entries)
                    throws io.ikanos.durable.store.ConcurrentAppendException {
                journal.append(id, expected, token, entries);
            }

            @Override
            public List<io.ikanos.durable.store.JournalEntry> read(ExecutionId id) {
                return journal.read(id);
            }

            @Override
            public void truncate(ExecutionId id) {
                journal.truncate(id);
            }
        };
        return new Stores(shared, memory.index(), memory.queue(), memory.inbox(), memory.blobs(),
                memory.clients());
    }

    @Test
    void stepsShouldEndWithoutAFailureWhenAnotherReplicaOwnsTheirRun() {
        // Another replica took the task over while this one stalled: it owns the steps' run.
        Stores stores = sharedStores();
        JournaledRunner replica = new JournaledRunner(stores, new JsonPayloadCodec(),
                Clock.systemUTC(), "test");
        ExecutionId steps = new ExecutionId(ROOT.value() + "/steps");
        stores.queue().acquire(steps, "another-replica", java.time.Duration.ofSeconds(30))
                .orElseThrow();
        CountingRunner nodes = new CountingRunner();

        try {
            assertThrows(DurableScope.Superseded.class, () -> DurableScope.with(replica, ROOT,
                    () -> Executions.runSteps(tree("book-slot"), new StepRun(null), nodes)));
        } finally {
            replica.close();
        }

        assertTrue(nodes.invoked.isEmpty());
        assertTrue(stores.journal().read(steps).isEmpty(),
                "Nothing is recorded that would fail the task the other replica carries on");
    }

    @Test
    void aJournaledRunShouldEndWithoutAFailureWhenAnotherReplicaOwnsIt() {
        // The run of an MCP call that waits on an upstream task, taken over the same way.
        Stores stores = sharedStores();
        JournaledRunner replica = new JournaledRunner(stores, new JsonPayloadCodec(),
                Clock.systemUTC(), "test");
        ExecutionId nested = new ExecutionId(ROOT.value() + "/steps");
        stores.queue().acquire(nested, "another-replica", java.time.Duration.ofSeconds(30))
                .orElseThrow();
        List<String> invoked = new ArrayList<>();

        try {
            assertThrows(DurableScope.Superseded.class, () -> DurableScope.with(replica, ROOT,
                    () -> DurableScope.runJournaled(view -> List.of(
                            new io.ikanos.durable.Command.ScheduleAction(
                                    new NodePath("poll"), "poll", null)),
                            request -> invoked.add("poll"))));
        } finally {
            replica.close();
        }

        assertTrue(invoked.isEmpty());
        assertTrue(stores.journal().read(nested).isEmpty());
    }

    @Test
    void stepsShouldRunDirectlyOutsideAScope() {
        CountingRunner nodes = new CountingRunner();

        StepRun run = Executions.runSteps(tree("book-slot"), new StepRun(null), nodes);

        assertEquals(List.of("book-slot"), nodes.invoked);
        assertNull(DurableScope.current());
        assertTrue(runner.status(new ExecutionId("task-1/steps")).isEmpty());
        assertEquals("book-slot", run.stepContext().getStepOutput("book-slot").path("step")
                .asString());
    }

    @Test
    void aCompletedRunShouldRestoreEveryOutputWithoutRunningAStep() throws Exception {
        CountingRunner first = new CountingRunner();
        runInScope(tree("book-slot", "declare"), first);

        CountingRunner second = new CountingRunner();
        StepRun replayed = runInScope(tree("book-slot", "declare"), second);

        assertEquals(List.of("book-slot", "declare"), first.invoked);
        assertTrue(second.invoked.isEmpty(), "Completed steps must not run again");
        assertEquals(ExecutionStatus.COMPLETED,
                runner.status(new ExecutionId("task-1/steps")).orElseThrow());
        assertEquals("declare", replayed.stepContext().getStepOutput("declare").path("step")
                .asString());
        assertEquals(Map.of("step", "book-slot"), replayed.runtimeParameters().get("book-slot"));
    }

    @Test
    void aRunCutShortShouldResumeAfterItsLastRecordedStep() throws Exception {
        CountingRunner first = new CountingRunner();
        first.crashOn.add("declare");
        assertThrows(Crash.class, () -> runInScope(tree("book-slot", "declare", "clear"), first));

        CountingRunner second = new CountingRunner();
        StepRun resumed = runInScope(tree("book-slot", "declare", "clear"), second);

        assertEquals(List.of("book-slot", "declare"), first.invoked);
        assertEquals(List.of("declare", "clear"), second.invoked,
                "The booking already recorded must not run again");
        assertEquals("book-slot", resumed.stepContext().getStepOutput("book-slot").path("step")
                .asString());
    }

    @Test
    void onlyTheStepCutShortShouldRunAgainAsResumed() throws Exception {
        CountingRunner first = new CountingRunner();
        first.crashOn.add("declare");
        assertThrows(Crash.class, () -> runInScope(tree("book-slot", "declare", "clear"), first));

        CountingRunner second = new CountingRunner();
        runInScope(tree("book-slot", "declare", "clear"), second);

        assertEquals(Map.of("book-slot", false, "declare", false), first.resumed);
        assertEquals(Map.of("declare", true, "clear", false), second.resumed,
                "The step cut short may have reached its target; the next one never started");
        assertFalse(DurableScope.isResumedAction(), "The flag ends with the action");
    }

    @Test
    void aFlowCalledByAResumedStepShouldNotInheritItsFlag() throws Exception {
        CountingRunner first = new CountingRunner();
        first.calls.put("clear", tree("inspect"));
        first.crashOn.add("clear");
        assertThrows(Crash.class, () -> runInScope(tree("clear"), first));

        CountingRunner second = new CountingRunner();
        second.calls.put("clear", tree("inspect"));
        runInScope(tree("clear"), second);

        assertEquals(Map.of("clear", true, "inspect", false), second.resumed,
                "The called flow's step never started before");
    }

    @Test
    void aStoppingScopeShouldStopBeforeTheNextStepIsJournaledAsStarted() throws Exception {
        CountingRunner first = new CountingRunner();
        java.util.concurrent.atomic.AtomicBoolean stopping =
                new java.util.concurrent.atomic.AtomicBoolean();
        assertThrows(DurableScope.Stopped.class, () -> DurableScope.with(runner, ROOT,
                stopping::get, () -> Executions.runSteps(tree("book-slot", "declare"),
                        new StepRun(null), new NodeRunner() {
                            @Override
                            public Object run(StepNode node, StepRun run) {
                                Object output = first.run(node, run);
                                // Shutting down while this step runs: it finishes, the next
                                // one never starts
                                stopping.set(true);
                                return output;
                            }
                        })));

        CountingRunner second = new CountingRunner();
        runInScope(tree("book-slot", "declare"), second);

        assertEquals(List.of("declare"), second.invoked);
        assertEquals(Map.of("declare", false), second.resumed,
                "A step stopped before it started is not taken for one cut off");
    }

    @Test
    void nestedRunsShouldKeepTheirIdsWhenAnEarlierCallIsRestored() throws Exception {
        CountingRunner first = new CountingRunner();
        first.calls.put("screen", tree("check-goods"));
        first.calls.put("customs", tree("file-declaration", "poll-declaration"));
        first.crashOn.add("poll-declaration");
        assertThrows(Crash.class, () -> runInScope(tree("screen", "customs"), first));

        CountingRunner second = new CountingRunner();
        second.calls.putAll(first.calls);
        runInScope(tree("screen", "customs"), second);

        assertEquals(List.of("customs", "poll-declaration"), second.invoked,
                "Only the step cut short and its caller run again; the filed declaration does not");
        assertEquals(ExecutionStatus.COMPLETED,
                runner.status(new ExecutionId("task-1/steps/steps/screen")).orElseThrow());
        assertEquals(ExecutionStatus.COMPLETED,
                runner.status(new ExecutionId("task-1/steps/steps/customs")).orElseThrow());
    }

    @Test
    void aRecordedFailureShouldReplayWithoutRunningTheStepAgain() throws Exception {
        CountingRunner first = new CountingRunner();
        first.failOn.add("declare");
        IllegalArgumentException original = assertThrows(IllegalArgumentException.class,
                () -> runInScope(tree("book-slot", "declare"), first));

        CountingRunner second = new CountingRunner();
        second.failOn.add("declare");
        IllegalStateException replayed = assertThrows(IllegalStateException.class,
                () -> runInScope(tree("book-slot", "declare"), second));

        assertTrue(second.invoked.isEmpty());
        assertEquals(original.getMessage(), replayed.getMessage());
    }

    @Test
    void aRestoredCallShouldKeepTheResponseApartFromItsProjectedOutput() throws Exception {
        JsonNode raw = JSON.createObjectNode().put("rawId", 7).put("extra", true);
        JsonNode projected = JSON.createObjectNode().put("id", 7);
        NodeRunner projecting = (node, run) -> {
            // As output parameters do: the step output is a projection of the response body.
            run.setLastResult(new RestoredResult(201, "application/vnd.port+json", raw));
            run.stepContext().storeStepOutput(node.step().getName(), projected);
            return projected;
        };
        DurableScope.with(runner, ROOT,
                () -> Executions.runSteps(tree("book-slot"), new StepRun(null), projecting));

        StepRun restored = DurableScope.with(runner, ROOT, () -> Executions.runSteps(
                tree("book-slot"), new StepRun(null), (node, run) -> {
                    throw new AssertionError("restored, not run");
                }));

        assertEquals(projected, restored.stepContext().getStepOutput("book-slot"));
        assertEquals(201, restored.lastResult().status());
        assertEquals("application/vnd.port+json", restored.lastResult().mediaType());
        assertEquals(raw, restored.lastResult().document());
    }

    @Test
    void aRestoredCallWhoseOutputIsItsBodyShouldJournalTheBodyOnce() throws Exception {
        JsonNode body = JSON.createObjectNode().put("id", 7);
        NodeRunner plain = (node, run) -> {
            run.setLastResult(new RestoredResult(body));
            return body;
        };
        DurableScope.with(runner, ROOT,
                () -> Executions.runSteps(tree("book-slot"), new StepRun(null), plain));

        JsonNode journaled = (JsonNode) ((ActionOutcome.Succeeded) runner
                .view(new ExecutionId("task-1/steps"))
                .outcome(ExecutionTree.STEPS.child("book-slot")).orElseThrow()).value();
        assertFalse(journaled.has(RestoredResult.BODY), journaled.toString());
        assertEquals(body, RestoredResult.responseOf(journaled).document());
    }

    @Test
    void aCallWithABodyButNoJsonOutputShouldFailInsideAScopeOnly() throws Exception {
        NodeRunner binary = (node, run) -> {
            // A call whose body is not JSON: the step records its last result, but no output.
            run.setLastResult(new RestoredResult(JSON.createObjectNode().put("raw", "bytes")));
            return null;
        };

        Executions.runSteps(tree("download-manifest"), new StepRun(null), binary);
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> DurableScope.with(runner, ROOT, () -> Executions.runSteps(
                        tree("download-manifest"), new StepRun(null), binary)));

        assertTrue(e.getMessage().contains("not JSON"), e.getMessage());
        assertEquals(ExecutionStatus.FAILED,
                runner.status(new ExecutionId("task-1/steps")).orElseThrow());
    }

    /** A tree whose names starting with {@code ?} are elicit steps, the others call steps. */
    private static ExecutionTree asking(String... names) {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        for (String name : names) {
            if (name.startsWith("?")) {
                String step = name.substring(1);
                steps.put(step, new OperationStepElicitSpec(step, "Confirm " + step + "?",
                        Map.of("confirmed", Map.of("type", "boolean"))));
            } else {
                steps.put(name, new OperationStepCallSpec(name, "port." + name));
            }
        }
        return ExecutionTree.compile(steps, null);
    }

    private static final JsonNode ACCEPT = JSON.createObjectNode().put("action", "accept")
            .set("content", JSON.createObjectNode().put("confirmed", true));

    @Test
    void aNestedQuestionShouldBeKeyedByTheStepThatCalledItsFlow() {
        CountingRunner nodes = new CountingRunner();
        nodes.calls.put("customs", asking("?confirm"));

        InputRequiredException e = assertThrows(InputRequiredException.class,
                () -> Executions.runSteps(asking("customs"), new StepRun(null), nodes));

        assertEquals(List.of("steps/customs/steps/confirm"),
                e.questions().stream().map(InputRequiredException.Question::key).toList());
    }

    @Test
    void anAnswerShouldReachOnlyTheRunItIsKeyedFor() throws Exception {
        CountingRunner nodes = new CountingRunner();
        nodes.calls.put("customs", asking("?confirm"));
        ExecutionTree tree = asking("?confirm", "customs");

        // The top-level answer does not answer the nested question of the same name.
        InputRequiredException e = assertThrows(InputRequiredException.class,
                () -> ExecutionInputs.with(Map.of(new NodePath("steps/confirm"), ACCEPT),
                        () -> Executions.runSteps(tree, new StepRun(null), nodes)));
        assertEquals(List.of("steps/customs/steps/confirm"),
                e.questions().stream().map(InputRequiredException.Question::key).toList());

        StepRun done = ExecutionInputs.with(Map.of(new NodePath("steps/confirm"), ACCEPT,
                new NodePath("steps/customs/steps/confirm"), ACCEPT),
                () -> Executions.runSteps(tree, new StepRun(null), nodes));
        assertEquals("customs", done.stepContext().getStepOutput("customs").path("step")
                .asString());
    }

    @Test
    void aNestedQuestionShouldNotRunTheStepsBeforeItAgainOnceAnswered() throws Exception {
        CountingRunner first = new CountingRunner();
        first.calls.put("customs", asking("file-declaration", "?confirm"));
        assertThrows(InputRequiredException.class,
                () -> runInScope(asking("customs"), first));

        CountingRunner second = new CountingRunner();
        second.calls.putAll(first.calls);
        ExecutionInputs.with(Map.of(new NodePath("steps/customs/steps/confirm"), ACCEPT),
                () -> runInScope(asking("customs"), second));

        assertEquals(List.of("customs", "file-declaration"), first.invoked);
        assertEquals(List.of("customs", "confirm"), second.invoked,
                "The declaration filed before the question is restored, not filed again");
        assertEquals(ExecutionStatus.COMPLETED,
                runner.status(new ExecutionId("task-1/steps")).orElseThrow());
    }

    @Test
    void aSecondRunStartedByOneActionShouldGetANumberedId() throws Exception {
        CountingRunner nodes = new CountingRunner();
        DurableScope.with(runner, ROOT, () -> {
            Executions.runSteps(tree("a"), new StepRun(null), nodes);
            return Executions.runSteps(tree("b"), new StepRun(null), nodes);
        });

        assertEquals(ExecutionStatus.COMPLETED,
                runner.status(new ExecutionId("task-1/steps")).orElseThrow());
        assertEquals(ExecutionStatus.COMPLETED,
                runner.status(new ExecutionId("task-1/steps#2")).orElseThrow());
    }

    @Test
    void aLongNestedIdShouldBeBoundedStableAndDistinct() {
        String deep = "task-1/steps" + "/steps/".concat("x".repeat(60)).repeat(4);
        ExecutionId bounded = DurableScope.bounded(ROOT, deep);

        assertEquals(new ExecutionId("task-1/steps/steps/screen"),
                DurableScope.bounded(ROOT, "task-1/steps/steps/screen"));
        assertTrue(bounded.value().length() <= DurableScope.MAX_ID_LENGTH, bounded.value());
        assertTrue(bounded.value().startsWith("task-1/~"), bounded.value());
        assertEquals(bounded, DurableScope.bounded(ROOT, deep));
        assertFalse(bounded.equals(DurableScope.bounded(ROOT, deep + "/steps/other")));
    }

    @Test
    void deeplyNestedRunsShouldResumeOnH2WhateverTheLengthOfTheirStepNames(@TempDir Path dir)
            throws Exception {
        // Four nested calls with 60-character step names: the deepest run's call path is longer
        // than the 255 characters an H2 execution ID column holds.
        String[] names = new String[6];
        for (int i = 0; i < names.length; i++) {
            names[i] = ("level-" + i + "-").concat("x".repeat(52));
        }
        Stores stores = H2StoreProvider.openStores(dir.resolve("durable"), Clock.systemUTC());
        try {
            JournaledRunner h2 = new JournaledRunner(stores, new JsonPayloadCodec(),
                    Clock.systemUTC(), "test");
            CountingRunner first = new CountingRunner();
            for (int i = 0; i < 3; i++) {
                first.calls.put(names[i], tree(names[i + 1]));
            }
            first.calls.put(names[3], tree(names[4], names[5]));
            first.crashOn.add(names[5]);
            assertThrows(Crash.class, () -> DurableScope.with(h2, ROOT,
                    () -> Executions.runSteps(tree(names[0]), new StepRun(null), first)));

            CountingRunner second = new CountingRunner();
            second.calls.putAll(first.calls);
            DurableScope.with(h2, ROOT,
                    () -> Executions.runSteps(tree(names[0]), new StepRun(null), second));

            assertEquals(List.of(names[0], names[1], names[2], names[3], names[5]),
                    second.invoked, "The deepest step already recorded must not run again");
        } finally {
            stores.close();
        }
    }

    /** Memory stores counting the journal reads of each execution. */
    private static Stores countingStores(Map<ExecutionId, Integer> reads) {
        Stores memory = MemoryStoreProvider.openStores(Clock.systemUTC());
        io.ikanos.durable.store.JournalStore journal = memory.journal();
        io.ikanos.durable.store.JournalStore counting = new io.ikanos.durable.store.JournalStore() {
            @Override
            public Set<io.ikanos.durable.store.StoreFeature> features() {
                return journal.features();
            }

            @Override
            public void append(ExecutionId id, long expected, long token,
                    List<io.ikanos.durable.store.JournalEntry> entries)
                    throws io.ikanos.durable.store.ConcurrentAppendException {
                journal.append(id, expected, token, entries);
            }

            @Override
            public List<io.ikanos.durable.store.JournalEntry> read(ExecutionId id) {
                reads.merge(id, 1, Integer::sum);
                return journal.read(id);
            }

            @Override
            public void truncate(ExecutionId id) {
                journal.truncate(id);
            }
        };
        return new Stores(counting, memory.index(), memory.queue(), memory.inbox(),
                memory.blobs(), memory.clients());
    }

    @Test
    void runStepsShouldNotReadTheJournalForAnswersWhenNoStepHasARequestKey() throws Exception {
        Map<ExecutionId, Integer> reads = new LinkedHashMap<>();
        JournaledRunner counted = new JournaledRunner(countingStores(reads),
                new JsonPayloadCodec(), Clock.systemUTC(), "test");
        try {
            DurableScope.with(counted, ROOT, () -> Executions.runSteps(
                    tree("book-slot", "notify"), new StepRun(null), new CountingRunner()));
        } finally {
            counted.close();
        }

        // The run reads its journal three times on its own (to replay it, and for its result).
        // A view decoded to place answers under a requestKey would make it four.
        assertEquals(3, reads.get(new ExecutionId(ROOT.value() + "/steps")),
                "No view of the journal is decoded when no step has a requestKey");
    }

    @Test
    void answeredShouldNotReadTheJournalUntilAsked() {
        int[] views = {0};
        java.util.function.Predicate<NodePath> answered = Executions.answered(() -> {
            views[0]++;
            return runner.view(ROOT);
        });

        assertEquals(0, views[0]);
        assertFalse(answered.test(NodePath.of("steps").child("confirm")));
        assertFalse(answered.test(NodePath.of("steps").child("confirm").visit(2)));
        assertEquals(1, views[0], "The journal is read once, on the first question");
    }
}
