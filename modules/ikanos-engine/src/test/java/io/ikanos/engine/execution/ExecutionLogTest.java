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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import io.ikanos.durable.NodePath;
import io.ikanos.engine.util.OperationStepExecutor.StepFailedException;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepLookupSpec;

/** What the engine tells a listener about the steps of a call (#73). */
class ExecutionLogTest {

    private record Message(ExecutionLog.Level level, String logger, String text) {
    }

    private final List<Message> messages = new CopyOnWriteArrayList<>();
    private final ExecutionLog.Listener listener =
            (level, logger, text) -> messages.add(new Message(level, logger, text));

    private static StepNode callNode(String name, String call) {
        return new StepNode(NodePath.of("steps/" + name), StepNode.Kind.CALL,
                new OperationStepCallSpec(name, call), 0);
    }

    @Test
    void parseShouldReadEveryMcpLevelAndNothingElse() {
        for (ExecutionLog.Level level : ExecutionLog.Level.values()) {
            assertSame(level, ExecutionLog.Level.parse(level.wireName()));
        }
        assertNull(ExecutionLog.Level.parse("WARNING"));
        assertNull(ExecutionLog.Level.parse("verbose"));
        assertNull(ExecutionLog.Level.parse(null));
    }

    @Test
    void reachesShouldKeepTheThresholdAndMoreSevereLevels() {
        assertTrue(ExecutionLog.Level.WARNING.reaches(ExecutionLog.Level.WARNING));
        assertTrue(ExecutionLog.Level.ERROR.reaches(ExecutionLog.Level.INFO));
        assertFalse(ExecutionLog.Level.DEBUG.reaches(ExecutionLog.Level.INFO));
    }

    @Test
    void loggingShouldReturnTheRunnerItselfWithoutAListener() {
        NodeRunner runner = (node, run) -> "out";

        assertSame(runner, ExecutionLog.logging(runner));
    }

    @Test
    void logShouldDoNothingWithoutAListener() {
        ExecutionLog.log(ExecutionLog.Level.ERROR, ExecutionLog.CALL_LOGGER, "lost");

        assertFalse(ExecutionLog.isActive());
        assertTrue(messages.isEmpty());
    }

    @Test
    void loggingShouldReportAStepThatStartsAndFinishes() {
        NodeRunner runner = ExecutionLog.loggingTo(listener,
                () -> ExecutionLog.logging((node, run) -> "out"));

        Object output = runner.run(callNode("get-ship", "registry.get-ship"), new StepRun(null));

        assertEquals("out", output);
        assertEquals(2, messages.size(), messages.toString());
        assertEquals(new Message(ExecutionLog.Level.DEBUG, ExecutionLog.STEPS_LOGGER,
                "Step 'get-ship' (call registry.get-ship) started"), messages.get(0));
        assertEquals(ExecutionLog.Level.DEBUG, messages.get(1).level());
        assertTrue(messages.get(1).text()
                .matches("Step 'get-ship' \\(call registry\\.get-ship\\) finished in \\d+ ms"),
                messages.get(1).text());
    }

    @Test
    void describeShouldNameTheTypeOfAStepThatCallsNothing() {
        StepNode lookup = new StepNode(NodePath.of("steps/find"), StepNode.Kind.LOOKUP,
                new OperationStepLookupSpec("lookup", "find", "$.list", "id", "{{id}}",
                        List.of("name")), 0);

        assertEquals("Step 'find' (lookup)", ExecutionLog.describe(lookup));
    }

    @Test
    void aFailedCallShouldBeReportedWithItsStatusAndNotItsMessage() {
        NodeRunner runner = ExecutionLog.loggingTo(listener,
                () -> ExecutionLog.logging((node, run) -> {
                    throw new IllegalStateException("GET https://api.test/ships?key=s3cr3t",
                            StepFailedException.restored("Step 'get-ship' failed with HTTP 503"));
                }));

        assertThrows(IllegalStateException.class,
                () -> runner.run(callNode("get-ship", "registry.get-ship"), new StepRun(null)));

        Message failure = messages.get(messages.size() - 1);
        assertEquals(ExecutionLog.Level.ERROR, failure.level());
        assertTrue(failure.text().endsWith(": upstream answered HTTP 503"), failure.text());
        assertFalse(messages.toString().contains("s3cr3t"), messages.toString());
    }

    @Test
    void anotherFailureShouldBeReportedByItsKindOnly() {
        assertEquals("IllegalArgumentException",
                ExecutionLog.failureOf(new IllegalArgumentException("token=abc")));
        assertEquals("no response from the upstream",
                ExecutionLog.failureOf(StepFailedException.restored(
                        "Step 'book' failed: no response received")));
        assertEquals("connector error 1001", ExecutionLog.failureOf(
                StepFailedException.restored("Step 'book' failed: connector error 1001")));
    }

    @Test
    void aStepThatAsksForInputShouldNotBeReportedAsFailed() {
        NodeRunner runner = ExecutionLog.loggingTo(listener,
                () -> ExecutionLog.logging((node, run) -> {
                    throw new InputRequiredException(List.of(), java.util.Map.of());
                }));

        assertThrows(InputRequiredException.class,
                () -> runner.run(callNode("confirm", "shop.confirm"), new StepRun(null)));

        assertEquals(ExecutionLog.Level.INFO, messages.get(messages.size() - 1).level());
        assertTrue(messages.stream().noneMatch(m -> m.level() == ExecutionLog.Level.ERROR));
    }

    @Test
    void aUrlElicitTheUserHasNotFinishedShouldNotBeReportedAsFailed() {
        StepNode elicit = new StepNode(NodePath.of("steps/sign-in"), StepNode.Kind.ELICIT,
                new OperationStepElicitSpec("sign-in", "Sign in to the registry", null), 0);
        NodeRunner runner = ExecutionLog.loggingTo(listener,
                () -> ExecutionLog.logging((node, run) -> {
                    throw new InteractionPendingException("Step 'sign-in' waits for the user");
                }));

        assertThrows(InteractionPendingException.class, () -> runner.run(elicit, new StepRun(null)));

        Message last = messages.get(messages.size() - 1);
        assertEquals(ExecutionLog.Level.INFO, last.level());
        assertEquals("Step 'sign-in' (elicit) waits for input from the client", last.text());
        assertTrue(messages.stream().noneMatch(m -> m.level() == ExecutionLog.Level.ERROR),
                messages.toString());
    }

    @Test
    void theListenerShouldGoWithAStepRunOnAnotherThread() throws Exception {
        NodeRunner runner = ExecutionLog.loggingTo(listener,
                () -> ExecutionLog.logging((node, run) -> {
                    // A nested flow's step reports to the same listener
                    ExecutionLog.log(ExecutionLog.Level.INFO, ExecutionLog.STEPS_LOGGER, "nested");
                    return null;
                }));
        AtomicReference<Throwable> failure = new AtomicReference<>();

        Thread thread = Thread.ofVirtual().start(() -> {
            try {
                runner.run(callNode("get-ship", "registry.get-ship"), new StepRun(null));
            } catch (Throwable e) {
                failure.set(e);
            }
        });
        thread.join();

        assertNull(failure.get());
        assertTrue(messages.stream().anyMatch(m -> m.text().equals("nested")),
                messages.toString());
    }

    @Test
    void loggingToShouldRestoreTheOuterListener() {
        ExecutionLog.Listener outer = (level, logger, text) -> messages.add(
                new Message(level, logger, "outer: " + text));

        ExecutionLog.loggingTo(outer, () -> {
            ExecutionLog.loggingTo(listener, () -> {
                ExecutionLog.log(ExecutionLog.Level.INFO, ExecutionLog.CALL_LOGGER, "inner");
                return null;
            });
            ExecutionLog.log(ExecutionLog.Level.INFO, ExecutionLog.CALL_LOGGER, "after");
            return null;
        });

        assertEquals("inner", messages.get(0).text());
        assertEquals("outer: after", messages.get(1).text());
        assertFalse(ExecutionLog.isActive());
    }
}
