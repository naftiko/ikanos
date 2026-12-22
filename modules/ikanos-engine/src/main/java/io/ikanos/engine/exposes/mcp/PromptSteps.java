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
import io.ikanos.engine.consumes.mcp.McpReadResult;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.spec.exposes.ServerCallSpec;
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
     * The arguments the prompt is rendered with: the caller's values for the arguments the prompt
     * declares, then the values its steps produced. An undeclared argument is dropped, and a
     * declared one never shares a step's name ({@link #requireDistinctNames}) nor has a dot,
     * while every step value's path starts with a step name. So a caller cannot forge what a step
     * reads from an upstream or asks of the user, not even a value the step left out
     * ({@code null}, a field its output lacks, or a step that stored no output at all), nor a
     * {@code {{auth.claims...}}} placeholder.
     *
     * @param spec      the prompt; may be {@code null}
     * @param arguments the caller's arguments; may be {@code null}
     * @return the arguments to render with
     * @throws io.ikanos.engine.execution.InputRequiredException when a step asks for input
     */
    public Map<String, Object> run(McpServerPromptSpec spec, Map<String, Object> arguments) {
        Map<String, Object> rendered = declaredArguments(spec, arguments);
        if (spec == null || spec.getSteps().isEmpty()) {
            return rendered;
        }
        Map<String, Object> parameters = new HashMap<>(rendered);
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
     * The messages of the consumed MCP prompt a prompt's {@code call} names, got with the
     * caller's values for the arguments the prompt declares, as the upstream gave them.
     *
     * @throws IllegalArgumentException when {@code call} names no consumed MCP prompt
     */
    public JsonNode get(McpServerPromptSpec spec, Map<String, Object> arguments)
            throws Exception {
        Map<String, Object> parameters = new HashMap<>(declaredArguments(spec, arguments));
        CallerClaims.putInto(parameters, CallerClaims.current());
        ConsumedResult found = stepExecutor.execute(new ServerCallSpec(spec.getCall()), null,
                parameters, "Prompt '" + spec.getName() + "'");
        if (!(found instanceof McpReadResult read) || read.isResource()) {
            throw new IllegalArgumentException("Prompt '" + spec.getName() + "' calls "
                    + spec.getCall() + ", which is not a consumed MCP prompt");
        }
        OperationStepExecutor.failIfUnsuccessful(spec.getName(), found);
        if (!read.contents().isArray()) {
            throw new IllegalStateException("Prompt '" + spec.getName() + "' calls "
                    + spec.getCall() + ", whose upstream answered no messages array");
        }
        return read.contents();
    }

    /**
     * The caller's values for the arguments {@code spec} declares; every other argument is
     * dropped, so only the engine fills a placeholder that names a step, a step value or a claim.
     */
    static Map<String, Object> declaredArguments(McpServerPromptSpec spec,
            Map<String, Object> arguments) {
        Map<String, Object> kept = new LinkedHashMap<>();
        if (spec != null && arguments != null) {
            arguments.forEach((key, value) -> {
                if (key != null && spec.getArguments().containsKey(key)) {
                    kept.put(key, value);
                }
            });
        }
        return kept;
    }

    /**
     * Refuse a prompt that declares an argument named like one of its steps: the caller's value
     * would fill the step's placeholder whenever the step stores no output.
     *
     * @throws IllegalArgumentException naming the prompt and the name
     */
    public static void requireDistinctNames(Iterable<McpServerPromptSpec> prompts) {
        for (McpServerPromptSpec prompt : prompts) {
            if (prompt == null) {
                continue;
            }
            for (String step : prompt.getSteps().keySet()) {
                if (prompt.getArguments().containsKey(step)) {
                    throw new IllegalArgumentException("MCP prompt '" + prompt.getName()
                            + "' declares the argument '" + step + "' and a step of the same"
                            + " name; rename one, so that the caller cannot fill what the step"
                            + " produces");
                }
            }
        }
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
