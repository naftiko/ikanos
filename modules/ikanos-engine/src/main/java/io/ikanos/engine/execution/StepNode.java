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

import java.util.Objects;
import io.ikanos.durable.NodePath;
import io.ikanos.spec.util.OperationStepSpec;

/**
 * One node of an {@link ExecutionTree}: a step at a stable path.
 *
 * @param path the node's path, {@code steps/<step-name>}
 * @param kind how the node runs
 * @param step the step specification
 * @param index the step index reported to telemetry, as before the execution tree
 */
public record StepNode(NodePath path, Kind kind, OperationStepSpec step, int index) {

    /** How a node runs. */
    public enum Kind {
        /** A {@code call} step: an outbound call through the consumed invocation carrier. */
        CALL,
        /** A {@code script} step: may read the clock or randomness, so it is an action. */
        SCRIPT,
        /** A step replaced by an embedder's {@code StepHandler}. */
        HANDLER,
        /** A {@code lookup} step: reads earlier outputs only, so it is recomputed, not recorded. */
        LOOKUP,
        /** An {@code elicit} step: a pause on the caller, resumed by an update at its path. */
        ELICIT,
        /** A {@code parallel} step: runs its tracks at the same time, as one action. */
        PARALLEL,
        /** A {@code forEach} step: runs its {@code do} for each item, in order, as one action. */
        FOREACH,
        /** A {@code choice} step: runs the path its {@code if} picks, as one action. */
        CHOICE,
        /** An {@code end} step: completes the run, as a success, without the steps after it. */
        END,
        /** A {@code sample} step: a pause on the caller's model, resumed like an elicit step. */
        SAMPLE,
        /** A {@code roots} step: a pause on the caller's roots, resumed like an elicit step. */
        ROOTS,
        /**
         * An {@code emit} step: publishes an event, as an action, so a durable mode appends the
         * event with the step's outcome and a replay never publishes it twice.
         */
        EMIT,
        /**
         * An {@code await} step: registers its wait as an action, then pauses until an event,
         * or its timeout, is delivered at its arrival path ({@code <path>/arrival}).
         */
        AWAIT,
        /** A step type the engine does not run; ignored, as before. */
        SKIP;

        /** Whether the node is an action, whose outcome a durable mode records. */
        public boolean isAction() {
            return this == CALL || this == SCRIPT || this == HANDLER || this == PARALLEL
                    || this == FOREACH || this == CHOICE || this == EMIT;
        }

        /**
         * Whether the node asks the caller and awaits its answer: an {@code elicit},
         * {@code sample} or {@code roots} step.
         */
        public boolean awaitsCaller() {
            return this == ELICIT || this == SAMPLE || this == ROOTS;
        }
    }

    public StepNode {
        Objects.requireNonNull(path, "path");
        Objects.requireNonNull(kind, "kind");
    }
}
