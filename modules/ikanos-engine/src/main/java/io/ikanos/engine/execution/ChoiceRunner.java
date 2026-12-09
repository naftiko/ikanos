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

import java.util.Map;
import java.util.concurrent.Callable;
import io.ikanos.durable.NodePath;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.engine.step.StepHandlerRegistry;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepChoiceSpec;
import io.ikanos.spec.util.OperationStepSequenceSpec;
import io.ikanos.spec.util.OperationStepSpec;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.context.Scope;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

import io.ikanos.validation.StepGuard;
/**
 * Runs the path a {@code choice} step picks (#1171): {@code then} when its {@code if} holds,
 * {@code else} otherwise, or nothing without {@code else}.
 *
 * <p>The path runs as a step run of its own, from a copy of what the run held when the step
 * started, like an item of a {@code forEach}. The step's output is the path's output (that of
 * its step, or of the last step of its {@code sequence} that has one), and its outcome is the
 * outcome of the path's last call step. The condition reads only what the run holds, so a replay
 * picks the same path; the step's journaled output names the path, and a durable path journals
 * its steps under a scope named after it.</p>
 */
public final class ChoiceRunner {

    /** Fields of a {@code choice} step's journaled output. */
    static final String PATH = "path";
    static final String OUTPUT = "output";
    static final String OUTCOME = "outcome";
    /** Present and true when the path reached an {@code end}, which ends the flow too. */
    static final String ENDED = "ended";

    private ChoiceRunner() {
    }

    /**
     * Runs the path {@code step} picks and records its output and outcome under the step's name.
     *
     * @return what to journal: the path taken, its output and its outcome
     */
    public static JsonNode run(OperationStepChoiceSpec step, int stepIndex, StepRun run,
            StepHandlerRegistry registry, NodeRunner nodeRunner) {
        // The run's last result is kept unless the path produces one of its own: a choice that
        // runs no path, or a path that ends or calls nothing, leaves it, as a skipped step does
        boolean holds = StepGuard.holdsAs("The if of step '" + step.getName() + "'",
                step.getIf(), Elicitation.parameters(run), nodeRunner.guardEvaluationLimit());
        OperationStepSpec path = holds ? step.getThen() : step.getElse();
        String taken = path == null ? "none" : holds ? "then" : "else";
        ObjectNode journaled = IkanosMappers.json().createObjectNode().put(PATH, taken);
        Span span = TelemetryBootstrap.get().startStepChoiceSpan(stepIndex, step.getName(),
                taken);
        try (Scope otel = span.makeCurrent()) {
            if (path == null) {
                return journaled;
            }
            StepRun pathRun = new StepRun(run.runtimeParameters());
            StepOutcomes.inherit(pathRun.runtimeParameters(), run.runtimeParameters());
            Map<String, JsonNode> inherited =
                    new java.util.LinkedHashMap<>(run.stepContext().getAllStepOutputs());
            inherited.forEach(pathRun.stepContext()::storeStepOutput);
            if (path instanceof OperationStepSequenceSpec sequence
                    && !StepGuard.holds(path.getName(), sequence.getOnlyIf(),
                            Elicitation.parameters(pathRun), nodeRunner.guardEvaluationLimit())) {
                TelemetryBootstrap.get().recordStepSkipped(stepIndex, path.getName());
                return journaled;
            }
            Map<String, OperationStepSpec> steps = ParallelTracks.stepsOf(path.getName(), path);
            DurableScope scope = DurableScope.current();
            DurableScope pathScope = scope != null ? scope.track(taken) : null;
            Callable<StepRun> work = () -> Executions.runSteps(
                    ExecutionTree.compile(steps, registry), pathRun, nodeRunner);
            boolean completed = false;
            try {
                ExecutionInputs.within(ExecutionInputs.capture(), NodePath.of(taken),
                        pathScope != null ? () -> DurableScope.within(pathScope, work) : work);
                completed = true;
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new IllegalStateException(e.getMessage(), e);
            } finally {
                if (!completed && pathRun.lastResult() != null) {
                    pathRun.lastResult().release();
                    pathRun.setLastResult(null);
                }
            }
            // The path's last result, if it has one, replaces the run's, as a step's own does
            // when it is the last one: a body with no JSON output (204, binary) or an accepted
            // non-2xx answer included
            if (pathRun.lastResult() != null) {
                if (run.lastResult() != null) {
                    run.lastResult().release();
                }
                run.setLastResult(pathRun.lastResult());
                pathRun.setLastResult(null);
            }
            // Only what the path wrote: not an earlier step of the same name it skipped
            JsonNode output = ParallelTracks.outputOf(steps, pathRun, inherited);
            if (output != null) {
                journaled.set(OUTPUT, output);
            }
            String outcome = ParallelTracks.outcomeOf(steps, pathRun);
            if (outcome != null) {
                journaled.put(OUTCOME, outcome);
            }
            if (pathRun.isEnded()) {
                journaled.put(ENDED, true);
            }
        } catch (RuntimeException e) {
            TelemetryBootstrap.recordError(span, e);
            throw e;
        } finally {
            TelemetryBootstrap.endSpan(span);
        }
        restore(step.getName(), journaled, run, false);
        return journaled;
    }

    /** Records the output and outcome of a {@code choice} step's journaled output in {@code run}. */
    static void restore(String stepName, JsonNode journaled, StepRun run) {
        restore(stepName, journaled, run, true);
    }

    /**
     * @param replay whether the choice is restored from the journal, which keeps its output but
     *        not the path's live last result: the output becomes the run's last result then
     */
    private static void restore(String stepName, JsonNode journaled, StepRun run,
            boolean replay) {
        if (journaled == null || !journaled.isObject() || stepName == null) {
            return;
        }
        if (journaled.hasNonNull(OUTPUT)) {
            run.putOutput(stepName, journaled.get(OUTPUT));
            if (replay) {
                // On a replay, the path's output is the run's last result, as a parallel or
                // forEach step's is: a tool ending on the choice with no mappings answers it
                run.setLastResult(new RestoredResult(journaled.get(OUTPUT)));
            }
        }
        if (journaled.hasNonNull(OUTCOME)) {
            StepOutcomes.put(run.runtimeParameters(), stepName,
                    journaled.get(OUTCOME).asString());
        }
        if (journaled.path(ENDED).asBoolean(false)) {
            // The path reached an end: the flow ends after this step, on a replay too
            run.markEnded();
        }
    }

}
