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

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import io.ikanos.durable.NodePath;

/**
 * The progress of one run of an {@link ExecutionTree}, sent to a {@link Progress.Listener}.
 *
 * <p>The progress is the position of the last step that finished, out of the steps of the tree:
 * {@code 0} when the run starts, {@code n} of {@code n} when it completes. A step that does not
 * run, such as one restored from a task's journal or of a type the engine skips, moves the
 * progress on with the next step that does. Each notification has a higher progress than the one
 * before, as MCP requires.</p>
 *
 * <p>While a step runs, an upstream it calls may relay its own progress
 * ({@link Progress#relayTarget()}): {@code p} of {@code t} moves the bar into the step's slice, from
 * the step before it to the step itself, so {@code n} upstream calls share the range and the bar
 * still only moves forward. An upstream that reports no total moves nothing, as there is no share
 * to give it.</p>
 */
final class StepProgress {

    private final Progress.Listener listener;
    private final Map<NodePath, Integer> positions = new HashMap<>();
    private final long total;
    private double reported;

    private StepProgress(Progress.Listener listener, ExecutionTree tree) {
        this.listener = listener;
        List<StepNode> nodes = tree.nodes();
        for (int i = 0; i < nodes.size(); i++) {
            positions.put(nodes.get(i).path(), i + 1);
        }
        this.total = nodes.size();
    }

    /**
     * Starts reporting the run of {@code tree} to {@code listener}, with a first notification of
     * {@code 0}, or returns {@code null} when there is no listener.
     */
    static StepProgress start(Progress.Listener listener, ExecutionTree tree) {
        if (listener == null) {
            return null;
        }
        StepProgress progress = new StepProgress(listener, tree);
        listener.progress(0, progress.total, null);
        return progress;
    }

    /** {@code runner}, reporting each step it finishes. A step that fails reports nothing. */
    NodeRunner reporting(NodeRunner runner) {
        return (node, run) -> {
            Integer position = positions.get(node.path());
            Object output = position == null ? runner.run(node, run)
                    : Progress.inSlice(slice(position), () -> runner.run(node, run));
            String name = node.step() != null ? node.step().getName() : null;
            if (position != null) {
                report(position, name != null ? name + " done" : null);
            }
            return output;
        };
    }

    /**
     * The slice of the step at {@code position}: an upstream's {@code progress} of {@code total}
     * moves the bar from {@code position - 1} towards {@code position}, never reaching it, which
     * the step's end reports.
     */
    Progress.Relay slice(int position) {
        return (progress, upstreamTotal, message) -> {
            if (upstreamTotal == null || !(upstreamTotal > 0) || !(progress >= 0)) {
                return;
            }
            double share = Math.min(progress / upstreamTotal, 1.0);
            relay(position - 1 + share * SLICE_CEILING, message);
        };
    }

    /** How far into its slice an upstream may move the bar, short of the step's end. */
    static final double SLICE_CEILING = 0.99;

    /** Reports the run complete, unless its last step already did. */
    void complete() {
        report(total, null);
    }

    private synchronized void report(long progress, String message) {
        if (progress <= reported) {
            return;
        }
        reported = progress;
        listener.progress(progress, total, message);
    }

    private synchronized void relay(double progress, String message) {
        if (progress <= reported) {
            return;
        }
        reported = progress;
        listener.relayed(progress, (double) total, message);
    }
}
