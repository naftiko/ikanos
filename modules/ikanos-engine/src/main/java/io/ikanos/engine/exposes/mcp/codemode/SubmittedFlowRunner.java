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
package io.ikanos.engine.exposes.mcp.codemode;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.execution.NodeRunner;
import io.ikanos.engine.execution.StepNode;
import io.ikanos.engine.execution.StepRun;
import io.ikanos.engine.step.StepHandlerRegistry;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.StepExecutionContext;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepCallSpec;
import io.ikanos.validation.LinearRegex;
import io.ikanos.validation.SubmittedFlow;

/**
 * Runs an accepted submitted flow over the exposed tools of its endpoint, as the caller.
 *
 * <p>The runner is a step executor without a capability: no step handler can replace a submitted
 * step, and nothing consumed, no aggregate and no flow of the capability is reachable. Its call
 * steps name exposed tools, called through the {@link SubmittedFlowToolInvoker} with their
 * {@code with} values only: a tool sees no input or step output the flow did not pass it. Each
 * step, tool call and tool result is charged to the run's {@link RunBudget}, which also stops
 * the run when the kill switch turns code mode off.</p>
 */
final class SubmittedFlowRunner extends OperationStepExecutor {

    private static final ObjectMapper JSON = IkanosMappers.json();

    /** The most sub-expressions one guard of a submitted flow may evaluate. */
    static final long GUARD_EVALUATION_LIMIT = 10_000;

    /**
     * The work, in characters times instructions, all the regular expression matches of one
     * run may take ({@code LinearRegex}): half what one evaluation of an authored mapping may.
     */
    static final long REGEX_WORK = 10_000_000L;

    private final String namespace;
    private final SubmittedFlowToolInvoker invoker;
    private final RunBudget budget;
    private final long maxResultBytes;
    private final Map<String, String> toolErrors = new ConcurrentHashMap<>();

    SubmittedFlowRunner(String namespace, SubmittedFlowToolInvoker invoker, RunBudget budget,
            long maxResultBytes) {
        super(null, null);
        this.namespace = namespace;
        this.invoker = invoker;
        this.budget = budget;
        this.maxResultBytes = maxResultBytes;
    }

    /**
     * Runs the flow.
     *
     * @param flow the accepted flow
     * @param inputs its inputs, already checked against its input parameters; may be null
     * @return the mapped result, or {@code null} when the flow maps nothing
     * @throws RunStoppedException when the budget, the kill switch or the result size stops it
     * @throws RunFailedException when a step fails
     */
    JsonNode run(SubmittedFlow flow, JsonNode inputs) {
        // The regular expression matches of the whole run, parallel tracks included, share one
        // budget, smaller than an authored mapping's per evaluation (#1462)
        try (LinearRegex.Budget regex = LinearRegex.budget(REGEX_WORK)) {
            return runWithin(flow, inputs);
        }
    }

    private JsonNode runWithin(SubmittedFlow flow, JsonNode inputs) {
        McpServerToolSpec unit = flow.unit();
        Map<String, Object> parameters = new LinkedHashMap<>();
        if (inputs != null && inputs.isObject()) {
            for (Map.Entry<String, JsonNode> input : inputs.properties()) {
                parameters.put(input.getKey(), JSON.convertValue(input.getValue(), Object.class));
            }
        }
        StepExecutionContext context;
        try {
            context = executeSteps(unit.getSteps(), parameters, namespace).stepContext;
        } catch (RuntimeException e) {
            RunStoppedException stopped = RunStoppedException.find(e);
            if (stopped != null) {
                throw stopped;
            }
            throw RunFailedException.of(e, toolErrors);
        }
        String mapped;
        try {
            mapped = resolveStepMappings(unit.getMappings(), context);
        } catch (IOException | RuntimeException e) {
            RunStoppedException stopped = RunStoppedException.find(e);
            if (stopped != null) {
                throw stopped;
            }
            throw new RunFailedException(null, "The flow's mappings failed: "
                    + e.getMessage());
        }
        if (mapped == null) {
            return null;
        }
        long size = mapped.getBytes(StandardCharsets.UTF_8).length;
        if (size > maxResultBytes) {
            throw new RunStoppedException(RunStoppedException.RESULT_TOO_LARGE,
                    "The flow's result is " + size + " bytes; at most " + maxResultBytes
                            + " are returned. Map fewer or smaller values.");
        }
        return JSON.readTree(mapped);
    }

    @Override
    protected ConsumedInvocation executeCallStep(OperationStepCallSpec callStep,
            Map<String, Object> baseParameters, String namespace) {
        String toolName = callStep.getCall();
        budget.beforeToolCall(callStep.getName(), toolName);
        // Resolved against the inputs and earlier outputs, then only the 'with' keys are kept
        Map<String, Object> resolved = new LinkedHashMap<>(baseParameters);
        mergeWithParameters(callStep.getWith(), resolved, null);
        Map<String, Object> arguments = new LinkedHashMap<>();
        if (callStep.getWith() != null) {
            for (String key : callStep.getWith().keySet()) {
                if (resolved.containsKey(key)) {
                    arguments.put(key, resolved.get(key));
                }
            }
        }
        return new ToolCallInvocation(this.namespace, callStep.getName(), toolName, arguments,
                invoker, budget, toolErrors);
    }

    @Override
    protected NodeRunner nodeRunner(String namespace, StepHandlerRegistry registry) {
        NodeRunner steps = super.nodeRunner(namespace, null);
        return new NodeRunner() {
            @Override
            public Object run(StepNode node, StepRun run) {
                budget.beforeStep(node.step().getName());
                return steps.run(node, run);
            }

            @Override
            public long guardEvaluationLimit() {
                return Math.min(steps.guardEvaluationLimit(), GUARD_EVALUATION_LIMIT);
            }
        };
    }

    /** Guards and success criteria alike: at most {@value #GUARD_EVALUATION_LIMIT}. */
    @Override
    protected long guardEvaluationLimit() {
        return Math.min(super.guardEvaluationLimit(), GUARD_EVALUATION_LIMIT);
    }

    /** A step of a submitted flow failed: the run answers which, and why. */
    static final class RunFailedException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        private final String stepName;

        RunFailedException(String stepName, String message) {
            super(message);
            this.stepName = stepName;
        }

        String stepName() {
            return stepName;
        }

        /**
         * The failure of a step, named: the step, and whether its tool answered an error. Neither
         * that error's text, which for a tool that calls an API is the upstream's answer, nor
         * anything else of the cause chain reaches the agent.
         */
        static RunFailedException of(RuntimeException e, Map<String, String> toolErrors) {
            OperationStepExecutor.StepFailedException failed = find(e);
            if (failed != null) {
                String step = failed.getStepName();
                String toolError = step != null ? toolErrors.get(step) : null;
                String message = "Step '" + step + "' failed"
                        + (toolError != null && !toolError.isBlank()
                                ? ": its tool answered an error"
                                : failed.getStatusCode() > 0
                                        ? " with status " + failed.getStatusCode()
                                        : "");
                return new RunFailedException(step, message);
            }
            if (e instanceof IllegalArgumentException) {
                return new RunFailedException(null, "The flow could not run: "
                        + String.valueOf(e.getMessage()).replace(GUARD_LIMIT_SETTING,
                                GUARD_LIMIT_OF_CODE_MODE));
            }
            return new RunFailedException(null, "The flow failed: "
                    + rootMessage(e).replace(GUARD_LIMIT_SETTING, GUARD_LIMIT_OF_CODE_MODE));
        }

        /** How a guard's limit is named outside code mode, where an author can raise it. */
        static final String GUARD_LIMIT_SETTING =
                "the limit set by management.guards.evaluationLimit on the control port";

        /** The same limit, as an agent reads it: one it cannot change. */
        static final String GUARD_LIMIT_OF_CODE_MODE = "the limit of code mode ("
                + GUARD_EVALUATION_LIMIT + ")";

        private static OperationStepExecutor.StepFailedException find(Throwable e) {
            for (Throwable t = e; t != null; t = t.getCause()) {
                if (t instanceof OperationStepExecutor.StepFailedException failed) {
                    return failed;
                }
                if (t.getCause() == t) {
                    break;
                }
            }
            return null;
        }

        private static String rootMessage(Throwable e) {
            Throwable root = e;
            while (root.getCause() != null && root.getCause() != root) {
                root = root.getCause();
            }
            return root.getMessage() != null ? root.getMessage()
                    : root.getClass().getSimpleName();
        }
    }
}
