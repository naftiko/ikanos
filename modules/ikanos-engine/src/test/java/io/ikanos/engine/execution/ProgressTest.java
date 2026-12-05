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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepSpec;

/** The progress of a sequence of steps, reported to the listener of the call (#1213). */
public class ProgressTest {

    private record Notification(long progress, long total, String message) {
    }

    private static ExecutionTree tree(String... names) {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        for (String name : names) {
            steps.put(name, new OperationStepCallSpec(name, "registry.get-" + name));
        }
        return ExecutionTree.compile(steps, null);
    }

    private static List<Notification> run(ExecutionTree tree, NodeRunner runner) {
        List<Notification> notifications = new ArrayList<>();
        Progress.reportingTo((progress, total, message) -> notifications
                .add(new Notification(progress, total, message)),
                () -> Executions.runSteps(tree, new StepRun(null), runner));
        return notifications;
    }

    @Test
    void runStepsShouldReportTheStartThenEachFinishedStep() {
        List<Notification> notifications = run(tree("get-voyage", "list-crew"),
                (node, run) -> null);

        assertEquals(List.of(new Notification(0, 2, null),
                new Notification(1, 2, "get-voyage done"),
                new Notification(2, 2, "list-crew done")), notifications);
    }

    @Test
    void runStepsShouldReportNothingWithoutAListener() {
        List<String> ran = new ArrayList<>();
        Executions.runSteps(tree("get-voyage"), new StepRun(null),
                (node, run) -> ran.add(node.path().value()));

        assertEquals(List.of("steps/get-voyage"), ran);
        assertNull(Progress.take());
    }

    @Test
    void nestedRunsShouldNotReportTheirSteps() {
        ExecutionTree nested = tree("inner-one", "inner-two", "inner-three");
        List<Notification> notifications = run(tree("call-flow"), (node, run) -> {
            // A step that calls a flow: the flow's steps run in a run of their own
            Executions.runSteps(nested, new StepRun(null), (inner, innerRun) -> null);
            return null;
        });

        assertEquals(List.of(new Notification(0, 1, null),
                new Notification(1, 1, "call-flow done")), notifications);
    }

    @Test
    void aFailedStepShouldEndTheProgressWhereItWas() {
        List<Notification> notifications = new ArrayList<>();
        assertThrows(IllegalStateException.class, () -> Progress.reportingTo(
                (progress, total, message) -> notifications
                        .add(new Notification(progress, total, message)),
                () -> Executions.runSteps(tree("get-voyage", "list-crew"), new StepRun(null),
                        (node, run) -> {
                            if (node.path().value().endsWith("list-crew")) {
                                throw new IllegalStateException("upstream down");
                            }
                            return null;
                        })));

        assertEquals(List.of(new Notification(0, 2, null),
                new Notification(1, 2, "get-voyage done")), notifications);
    }

    @Test
    void theListenerShouldBeTakenOnceAndRestoredAfterTheCall() {
        Progress.Listener outer = (progress, total, message) -> { };
        Progress.reportingTo(outer, () -> {
            List<Notification> inner = run(tree("get-voyage"), (node, run) -> null);
            assertEquals(2, inner.size());
            // The inner call took its own listener; the outer one is back
            assertTrue(Progress.take() == outer);
            return null;
        });
        assertNull(Progress.take());
    }

    @Test
    void progressShouldIncreaseFromOneNotificationToTheNext() {
        List<Notification> notifications = run(tree("a", "b", "c", "d"), (node, run) -> null);

        for (int i = 1; i < notifications.size(); i++) {
            assertTrue(notifications.get(i).progress() > notifications.get(i - 1).progress());
        }
        assertEquals(4, notifications.get(notifications.size() - 1).progress());
    }
}
