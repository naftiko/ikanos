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
package io.ikanos.engine.exposes.mcp;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.JsonNode;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;

/**
 * Runs the {@code steps} a prompt declares before its messages are rendered (#1307), with the
 * same executor a dynamic resource uses, so a step may call a consumed operation or a flow, or
 * ask the caller for input with an {@code elicit} step. Asking throws the executor's
 * {@code InputRequiredException}, which {@code prompts/get} turns into an
 * {@code InputRequiredResult} through the rounds tools and resources share
 * ({@code McpCallHandler.inRounds}).
 *
 * <p>What the steps produce is handed to the template as text values, keyed by the path of each
 * value in the step's output: {@code step-name.field}, {@code step-name.field.nested}, and
 * {@code step-name} itself, as JSON when it is an object or an array. Values are substituted
 * literally, as arguments are.</p>
 */
public class PromptSteps {

    private final OperationStepExecutor stepExecutor;

    public PromptSteps(Capability capability, String namespace) {
        this.stepExecutor = new OperationStepExecutor(capability, namespace);
    }

    /**
     * The arguments the prompt is rendered with: the caller's arguments whose names have no dot,
     * then the values its steps produced. A declared argument name never has a dot, while every
     * step value's path does, so a caller cannot forge what a step reads from an upstream or asks
     * of the user, not even a value the step left out ({@code null}, or a field its output lacks),
     * nor a {@code {{auth.claims...}}} placeholder.
     *
     * @param spec      the prompt; may be {@code null}
     * @param arguments the caller's arguments; may be {@code null}
     * @return the arguments to render with
     * @throws io.ikanos.engine.execution.InputRequiredException when a step asks for input
     */
    public Map<String, Object> run(McpServerPromptSpec spec, Map<String, Object> arguments) {
        Map<String, Object> rendered = callerArguments(arguments);
        if (spec == null || spec.getSteps().isEmpty()) {
            return rendered;
        }
        Map<String, Object> parameters = new HashMap<>();
        if (arguments != null) {
            parameters.putAll(arguments);
        }
        // The caller's validated claims, for {{auth.claims...}} templates (#998)
        CallerClaims.putInto(parameters, CallerClaims.current());
        OperationStepExecutor.StepExecutionResult result =
                stepExecutor.executeSteps(spec.getSteps(), parameters);
        ConsumedResult last = result.lastResult;
        if (last != null) {
            last.release();
        }
        result.stepContext.getAllStepOutputs()
                .forEach((step, output) -> flatten(step, output, rendered));
        return rendered;
    }

    /**
     * The caller's arguments without those whose name has a dot: no declared argument has one
     * (the schema allows {@code [a-zA-Z0-9-_*]}), and a dotted placeholder names a step value or
     * a claim, which only the engine may fill.
     */
    static Map<String, Object> callerArguments(Map<String, Object> arguments) {
        Map<String, Object> kept = new LinkedHashMap<>();
        if (arguments != null) {
            arguments.forEach((key, value) -> {
                if (key != null && key.indexOf('.') < 0) {
                    kept.put(key, value);
                }
            });
        }
        return kept;
    }

    /**
     * Put {@code value} under {@code path}, and each field of an object under
     * {@code path.field}, at any depth. A JSON {@code null} is left out, so its placeholder stays
     * as written, as a missing argument's does.
     */
    static void flatten(String path, JsonNode value, Map<String, Object> into) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return;
        }
        if (value.isObject()) {
            into.put(path, value.toString());
            value.properties().forEach(e -> flatten(path + "." + e.getKey(), e.getValue(), into));
        } else if (value.isArray()) {
            into.put(path, value.toString());
        } else {
            into.put(path, value.asString());
        }
    }
}
