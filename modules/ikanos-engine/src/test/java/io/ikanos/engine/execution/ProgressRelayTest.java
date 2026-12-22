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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.spec.util.OperationStepSpec;

/** The progress an upstream relays while a step, or a single call, runs. */
class ProgressRelayTest {

    private record Notification(double progress, Double total, String message) {
    }

    /** Records what is reported, the progress of steps and what upstreams relay alike. */
    private static final class Recorder implements Progress.Listener {
        final List<Notification> notifications = new ArrayList<>();

        @Override
        public void progress(long progress, long total, String message) {
            notifications.add(new Notification(progress, (double) total, message));
        }

        @Override
        public void relayed(double progress, Double total, String message) {
            notifications.add(new Notification(progress, total, message));
        }
    }

    private static ExecutionTree tree(String... names) {
        Map<String, OperationStepSpec> steps = new LinkedHashMap<>();
        for (String name : names) {
            steps.put(name, new OperationStepCallSpec(name, "registry.get-" + name));
        }
        return ExecutionTree.compile(steps, null);
    }

    private static List<Notification> run(ExecutionTree tree, NodeRunner runner) {
        Recorder recorder = new Recorder();
        Progress.reportingTo(recorder,
                () -> Executions.runSteps(tree, new StepRun(null), runner));
        return recorder.notifications;
    }

    @Test
    void relayShouldMoveTheBarWithinTheSliceOfTheRunningStep() {
        List<Notification> notifications = run(tree("first", "second"), (node, run) -> {
            if (node.path().value().endsWith("second")) {
                Progress.relayTarget().relay(1, 2.0, "half");
            }
            return null;
        });

        assertEquals(List.of(new Notification(0, 2.0, null),
                new Notification(1, 2.0, "first done"),
                new Notification(1 + 0.5 * StepProgress.SLICE_CEILING, 2.0, "half"),
                new Notification(2, 2.0, "second done")), notifications);
    }

    @Test
    void relayShouldMoveNothingWhenTheUpstreamGivesNoTotal() {
        List<Notification> notifications = run(tree("only"), (node, run) -> {
            Progress.relayTarget().relay(5, null, "somewhere");
            return null;
        });

        assertEquals(List.of(new Notification(0, 1.0, null),
                new Notification(1, 1.0, "only done")), notifications);
    }

    @Test
    void relayShouldNeverMoveTheBarBack() {
        List<Notification> notifications = run(tree("only"), (node, run) -> {
            Progress.Relay relay = Progress.relayTarget();
            relay.relay(3, 4.0, "three");
            relay.relay(1, 4.0, "one");
            return null;
        });

        assertEquals(3, notifications.size(), notifications.toString());
        assertEquals(0.75 * StepProgress.SLICE_CEILING, notifications.get(1).progress());
    }

    @Test
    void relayShouldPassProgressUnscaledWhenNoStepRuns() {
        Recorder recorder = new Recorder();

        Progress.reportingTo(recorder, () -> {
            Progress.relayTarget().relay(3, 10.0, "upstream");
            return null;
        });

        assertEquals(List.of(new Notification(3, 10.0, "upstream")), recorder.notifications);
    }

    @Test
    void relayTargetShouldBeAbsentWithoutAListener() {
        assertNull(Progress.relayTarget());
    }
}
