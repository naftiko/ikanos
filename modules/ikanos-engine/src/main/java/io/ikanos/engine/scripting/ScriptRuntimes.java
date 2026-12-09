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
package io.ikanos.engine.scripting;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import io.ikanos.Capability;
import io.ikanos.engine.aggregates.Aggregate;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.step.StepHandlerRegistry;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.control.ScriptingManagementSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.util.OperationStepChoiceSpec;
import io.ikanos.spec.util.OperationStepForEachSpec;
import io.ikanos.spec.util.OperationStepParallelSpec;
import io.ikanos.spec.util.OperationStepSequenceSpec;
import io.ikanos.spec.util.OperationStepSpec;

/**
 * The script runtimes on the class path, by the language names they run (#748). The default
 * instance is built with {@link ServiceLoader} the first time a script step needs it, so a
 * capability without script steps never loads a scripting library.
 */
public final class ScriptRuntimes {

    private static final String GRAALVM = "ikanos-script-graalvm";

    /** The modules that run each language of the schema, for the message of a missing one. */
    static final Map<String, List<String>> MODULES = Map.of(
            "groovy", List.of("ikanos-script-groovy"),
            "javascript", List.of(GRAALVM, "ikanos-script-js"),
            "js", List.of(GRAALVM, "ikanos-script-js"),
            "python", List.of(GRAALVM, "ikanos-script-python"));

    private static final AtomicReference<ScriptRuntimes> DEFAULT_RUNTIMES =
            new AtomicReference<>();

    private final Map<String, ScriptRuntime> byLanguage;

    /**
     * @param runtimes the runtimes, in discovery order
     * @throws IllegalStateException when two runtimes claim the same language name
     */
    public ScriptRuntimes(Iterable<ScriptRuntime> runtimes) {
        Map<String, ScriptRuntime> map = new LinkedHashMap<>();
        for (ScriptRuntime runtime : runtimes) {
            for (String language : runtime.languages()) {
                ScriptRuntime other = map.putIfAbsent(language, runtime);
                if (other != null) {
                    throw new IllegalStateException("Script language '" + language
                            + "' is claimed by both " + other.getClass().getName() + " and "
                            + runtime.getClass().getName());
                }
            }
        }
        this.byLanguage = Collections.unmodifiableMap(map);
    }

    /** @return the runtimes found with {@link ServiceLoader}, loaded on the first call */
    public static ScriptRuntimes getDefault() {
        ScriptRuntimes current = DEFAULT_RUNTIMES.get();
        if (current == null) {
            // Under a lock, so that the runtimes are loaded once
            synchronized (DEFAULT_RUNTIMES) {
                current = DEFAULT_RUNTIMES.get();
                if (current == null) {
                    current = new ScriptRuntimes(ServiceLoader.load(ScriptRuntime.class,
                            ScriptRuntime.class.getClassLoader()));
                    DEFAULT_RUNTIMES.set(current);
                }
            }
        }
        return current;
    }

    /** @return the language names some runtime runs */
    public Set<String> languages() {
        return byLanguage.keySet();
    }

    /**
     * @param stepName the step, for the message
     * @param language the step's language
     * @return the runtime of the language
     * @throws IllegalArgumentException naming the modules to add when no runtime runs it
     */
    public ScriptRuntime require(String stepName, String language) {
        ScriptRuntime runtime = byLanguage.get(language);
        if (runtime == null) {
            throw new IllegalArgumentException(missingMessage(stepName, language));
        }
        return runtime;
    }

    static String missingMessage(String stepName, String language) {
        List<String> modules = MODULES.get(language);
        if (modules == null) {
            return "Script step '" + stepName + "' uses language '" + language
                    + "', which no script runtime on the class path runs";
        }
        return "Script step '" + stepName + "' uses language '" + language + "', which needs the "
                + String.join(" and ", modules) + (modules.size() > 1 ? " modules" : " module")
                + " on the class path (in the image, /app/lib)";
    }

    /**
     * Refuse a capability whose script steps use a language no runtime on the class path runs,
     * so a missing module fails the load rather than the first call. Skipped while scripting is
     * disabled: an operator who turns scripting off installs no runtime. A step whose language
     * is resolved from the control adapter's default is checked against that default.
     *
     * @param spec the capability section
     * @param capability the capability, for its aggregates and its scripting settings
     * @throws IllegalArgumentException naming the first step and the modules it needs
     */
    public void validate(CapabilitySpec spec, Capability capability) {
        ScriptingManagementSpec scripting = capability != null ? capability.getScriptingSpec()
                : null;
        if (!ScriptStepExecutor.isScriptingPermitted(scripting)) {
            return;
        }
        String defaultLanguage = scripting != null ? scripting.getDefaultLanguage() : null;
        for (OperationStepScriptSpec step : scriptSteps(spec, capability)) {
            String language = step.getLanguage();
            if (language == null || language.isBlank()) {
                language = defaultLanguage;
            }
            if (language != null && !language.isBlank()) {
                require(step.getName(), language);
            }
        }
    }

    /**
     * {@link #validate} against the default runtimes, which are loaded only when the capability
     * has a script step and scripting is permitted: a capability without script steps never
     * loads a scripting library.
     *
     * @param spec the capability section
     * @param capability the capability
     * @throws IllegalArgumentException naming the first step and the modules it needs
     */
    public static void validateDefault(CapabilitySpec spec, Capability capability) {
        ScriptingManagementSpec scripting = capability != null ? capability.getScriptingSpec()
                : null;
        if (ScriptStepExecutor.isScriptingPermitted(scripting)
                && !scriptSteps(spec, capability).isEmpty()) {
            getDefault().validate(spec, capability);
        }
    }

    /**
     * @return the script steps of the capability's MCP tools, resources and prompts, REST
     *         operations and aggregate flows, except those a registered {@code StepHandler}
     *         replaces: they never reach a script runtime
     */
    static List<OperationStepScriptSpec> scriptSteps(CapabilitySpec spec, Capability capability) {
        List<OperationStepScriptSpec> found = new ArrayList<>();
        collectAll(spec, capability, found);
        StepHandlerRegistry handlers = capability != null ? capability.getStepHandlerRegistry()
                : null;
        if (handlers != null) {
            // A step built in Java may have no name (only the YAML reader sets it from the map
            // key); the registry, a ConcurrentHashMap, refuses a null key. Same guard as
            // ExecutionTree.compile.
            found.removeIf(step -> step.getName() != null && handlers.has(step.getName()));
        }
        return found;
    }

    private static void collectAll(CapabilitySpec spec, Capability capability,
            List<OperationStepScriptSpec> found) {
        if (capability != null && capability.getAggregates() != null) {
            for (Aggregate aggregate : capability.getAggregates()) {
                for (AggregateFlow flow : aggregate.getFlows()) {
                    collect(flow.getSteps(), found);
                }
            }
        }
        if (spec == null || spec.getExposes() == null) {
            return;
        }
        for (ServerSpec server : spec.getExposes()) {
            if (server instanceof McpServerSpec mcp) {
                for (McpServerToolSpec tool : mcp.getTools().values()) {
                    collect(tool.getSteps(), found);
                }
                for (McpServerResourceSpec resource : mcp.getResources().values()) {
                    collect(resource.getSteps(), found);
                }
                for (McpServerPromptSpec prompt : mcp.getPrompts().values()) {
                    collect(prompt.getSteps(), found);
                }
            } else if (server instanceof RestServerSpec rest) {
                for (RestServerResourceSpec resource : rest.getResources().values()) {
                    for (RestServerOperationSpec operation : resource.getOperations().values()) {
                        collect(operation.getSteps(), found);
                    }
                }
            }
        }
    }

    private static void collect(Map<String, OperationStepSpec> steps,
            List<OperationStepScriptSpec> found) {
        if (steps == null) {
            return;
        }
        for (OperationStepSpec step : steps.values()) {
            collect(step, found);
        }
    }

    /** A script step, or the script steps inside a sequence, parallel track, forEach or choice. */
    private static void collect(OperationStepSpec step, List<OperationStepScriptSpec> found) {
        switch (step) {
            case OperationStepScriptSpec script -> found.add(script);
            case OperationStepSequenceSpec sequence -> collect(sequence.getSteps(), found);
            case OperationStepParallelSpec parallel -> collect(parallel.getTracks(), found);
            case OperationStepForEachSpec forEach -> collect(forEach.getDo(), found);
            case OperationStepChoiceSpec choice -> {
                collect(choice.getThen(), found);
                collect(choice.getElse(), found);
            }
            case null -> { }
            default -> { }
        }
    }
}
