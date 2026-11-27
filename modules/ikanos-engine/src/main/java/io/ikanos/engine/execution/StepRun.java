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
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import io.ikanos.durable.NodePath;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.util.StepExecutionContext;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * State of one run of an {@link ExecutionTree} in the {@code none} mode: the parameters templates
 * resolve against, the step outputs, the last call result, and the exception that ended the run.
 * It lives for one request and is never shared.
 */
public final class StepRun {

    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private final Map<String, Object> runtimeParameters = new HashMap<>();
    private final StepExecutionContext stepContext = new StepExecutionContext();
    private final Set<NodePath> evaluated = new HashSet<>();
    private final Set<NodePath> skipped = new HashSet<>();
    private final Map<NodePath, Object> answers = new HashMap<>();
    private final Map<String, JsonNode> finished = new java.util.LinkedHashMap<>();
    private ConsumedResult lastResult;
    private Exception failure;

    public StepRun(Map<String, Object> baseParameters) {
        if (baseParameters != null) {
            runtimeParameters.putAll(baseParameters);
        }
        // Outcomes are the run's own: a called flow does not read its caller's.
        StepOutcomes.forget(runtimeParameters);
    }

    /** Parameters for template resolution, extended with each step's output. */
    public Map<String, Object> runtimeParameters() {
        return runtimeParameters;
    }

    /** Step outputs, for lookups and output mappings. */
    public StepExecutionContext stepContext() {
        return stepContext;
    }

    /** The result of the last call step, or {@code null}. */
    public ConsumedResult lastResult() {
        return lastResult;
    }

    public void setLastResult(ConsumedResult lastResult) {
        this.lastResult = lastResult;
    }

    /**
     * Whether an {@code end} step completed the run, or a {@code choice} whose path reached one:
     * the run completes there, and the steps after do not run.
     */
    private volatile boolean ended;

    /** Marks the run as ended by an {@code end} step. */
    public void markEnded() {
        this.ended = true;
    }

    /** @return whether an {@code end} step ended the run */
    public boolean isEnded() {
        return ended;
    }

    /** The exception that ended the run, or {@code null}. */
    public Exception failure() {
        return failure;
    }

    void fail(Exception failure) {
        this.failure = failure;
    }

    /** The caller's answer to the {@code elicit} step at {@code path}, or {@code null}. */
    public Object answer(NodePath path) {
        return answers.get(path);
    }

    void setAnswer(NodePath path, Object answer) {
        answers.put(path, answer);
    }

    /**
     * Records the output of a step restored from the journal, as running it recorded it: in the
     * step context, and as a runtime parameter named after the step. A {@code null} or JSON
     * {@code null} output records nothing, like a step that produced no JSON output. A restored
     * call step journaled its output with the response it read: the response becomes the last
     * result, as the live call's did, since a flow without output mappings returns it.
     */
    void restoreOutput(String stepName, Object journaled, boolean call) {
        Object output = journaled;
        if (call) {
            JsonNode outcome = journaled instanceof JsonNode json ? json : null;
            lastResult = RestoredResult.responseOf(outcome);
            output = RestoredResult.outputOf(outcome);
            // The outcome journaled with the call, or else the one its status maps to, so a
            // replay reads the same one.
            StepOutcomes.put(runtimeParameters, stepName,
                    outcome != null && outcome.hasNonNull(RestoredResult.OUTCOME)
                            ? outcome.get(RestoredResult.OUTCOME).asString()
                            : StepOutcomes.of(lastResult));
        }
        if (stepName == null || !(output instanceof JsonNode json) || json.isNull()
                || json.isMissingNode()) {
            return;
        }
        stepContext.storeStepOutput(stepName, json);
        runtimeParameters.put(stepName, MAPPER.convertValue(json, Object.class));
    }

    /**
     * Records the output of a URL mode {@code elicit} step whose check found the interaction
     * done, under its key in the state a replay carries, so later rounds restore it instead of
     * deciding again.
     */
    void recordFinished(String carryKey, JsonNode output) {
        finished.put(carryKey, output);
    }

    /** The outputs of the URL mode steps finished in this run, by their key in the carry. */
    Map<String, JsonNode> finished() {
        return finished;
    }

    /** Records {@code output} as the output of {@code stepName}, for templates and lookups. */
    void putOutput(String stepName, JsonNode output) {
        if (stepName == null || output == null || output.isNull() || output.isMissingNode()) {
            return;
        }
        stepContext.storeStepOutput(stepName, output);
        runtimeParameters.put(stepName, MAPPER.convertValue(output, Object.class));
    }

    boolean isEvaluated(NodePath path) {
        return evaluated.contains(path);
    }

    void markEvaluated(NodePath path) {
        evaluated.add(path);
    }

    /** Whether the step at {@code path} was skipped by its {@code onlyIf} guard. */
    boolean isSkipped(NodePath path) {
        return skipped.contains(path);
    }

    void markSkipped(NodePath path) {
        skipped.add(path);
        evaluated.add(path);
    }
}
