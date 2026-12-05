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
 */
final class StepProgress {

    private final Progress.Listener listener;
    private final Map<NodePath, Integer> positions = new HashMap<>();
    private final long total;
    private long reported;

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
            Object output = runner.run(node, run);
            Integer position = positions.get(node.path());
            String name = node.step() != null ? node.step().getName() : null;
            report(position != null ? position : reported, name != null ? name + " done" : null);
            return output;
        };
    }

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
}
