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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.SafePathResolver;
import io.ikanos.engine.util.StepExecutionContext;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.exposes.control.ScriptingManagementSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Executor for script operation steps.
 *
 * <p>Decides whether a script step may run, resolves its language, location, limits and sources,
 * builds its bindings, and hands the run to the {@link ScriptRuntime} of its language, found in
 * {@link ScriptRuntimes} (#748). The runtimes, and the scripting libraries behind them, are
 * loaded on the first script step that runs. Scripts are loaded from external files referenced
 * by a {@code file:///} URI directory and a relative file path.</p>
 *
 * <p>The executor injects previous step outputs and runtime parameters into the script context as
 * a {@code context} binding. The script must assign its output to a {@code result} variable.</p>
 *
 * <p>When a {@link ScriptingManagementSpec} is configured via the Control Port, the executor
 * uses its settings for defaults, limits, allowed languages, and the enabled toggle. The Control
 * Port settings override the {@code IKANOS_SCRIPTING} environment variable.</p>
 */
public class ScriptStepExecutor {

    private static final long DEFAULT_STATEMENT_LIMIT = 100_000;

    private static final int DEFAULT_TIMEOUT_MS = 60_000;

    public static boolean isScriptingPermitted(ScriptingManagementSpec scriptingSpec) {
        if (scriptingSpec == null || scriptingSpec.getEnabled() == null) {
            return SCRIPTING_PERMITTED;
        }
        return scriptingSpec.getEnabled();
    }

    public static String scriptingDisabledReason(ScriptingManagementSpec scriptingSpec) {
        if (scriptingSpec != null && scriptingSpec.getEnabled() != null) {
            return " via management.scripting.enabled=false on the control adapter.";
        }
        return " via IKANOS_SCRIPTING=false.";
    }

    private static final boolean SCRIPTING_PERMITTED =
            !"false".equalsIgnoreCase(System.getenv("IKANOS_SCRIPTING"));

    /** Used by {@link #putStepOutputs}: a mapper is costly to build, so one is shared. */
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private final AtomicReference<ScriptingManagementSpec> scriptingSpec = new AtomicReference<>();
    private final Supplier<ScriptRuntimes> runtimes;

    /** An executor that runs scripts through the runtimes on the class path. */
    public ScriptStepExecutor() {
        this(ScriptRuntimes::getDefault);
    }

    /**
     * @param runtimes the runtimes to run scripts with, asked for on each run so that they are
     *        loaded only when a script step runs
     */
    public ScriptStepExecutor(Supplier<ScriptRuntimes> runtimes) {
        this.runtimes = runtimes;
    }

    /**
     * Called by the operation step executor each time a script step runs, so that toggling
     * scripting at runtime through the Control Port takes effect immediately. The Control Port
     * {@code scripting.enabled} overrides the environment variable when set.
     */
    public static void requireScriptingPermitted(String stepName,
            ScriptingManagementSpec scriptingSpec) {
        if (!isScriptingPermitted(scriptingSpec)) {
            throw new IllegalStateException(
                    "Script step '" + stepName
                            + "' requires scripting support. Scripting is disabled"
                            + scriptingDisabledReason(scriptingSpec)
                            + " Enable it to use script steps.");
        }
    }

    public void setScriptingSpec(ScriptingManagementSpec scriptingSpec) {
        this.scriptingSpec.set(scriptingSpec);
    }

    public ScriptingManagementSpec getScriptingSpec() {
        return scriptingSpec.get();
    }

    public JsonNode execute(OperationStepScriptSpec scriptStep, Map<String, Object> runtimeParameters,
            StepExecutionContext stepContext) {

        // Snapshot the spec once so we observe a consistent view for the duration of this call,
        // even if a future hot-reload swaps the AtomicReference mid-execution.
        ScriptingManagementSpec scriptingSpec = this.scriptingSpec.get();

        // Resolve language — step-level overrides default
        String language = scriptStep.getLanguage();
        if ((language == null || language.isBlank()) && scriptingSpec != null) {
            language = scriptingSpec.getDefaultLanguage();
        }

        // Resolve location — step-level overrides default
        String locationUri = scriptStep.getLocation();
        if ((locationUri == null || locationUri.isBlank()) && scriptingSpec != null) {
            locationUri = scriptingSpec.getDefaultLocation();
        }

        String file = scriptStep.getFile();

        if (locationUri == null || locationUri.isBlank()) {
            throw new IllegalArgumentException(
                    "Script step '" + scriptStep.getName()
                            + "' has no 'location'. Set 'location' on the step or configure "
                            + "'management.scripting.defaultLocation' on the control adapter.");
        }
        if (file == null || file.isBlank()) {
            throw new IllegalArgumentException(
                    "Script step '" + scriptStep.getName()
                            + "' has no 'file'. Every script step must specify the script file to execute.");
        }
        if (language == null || language.isBlank()) {
            throw new IllegalArgumentException(
                    "Script step '" + scriptStep.getName()
                            + "' has no 'language'. Set 'language' on the step or configure "
                            + "'management.scripting.defaultLanguage' on the control adapter.");
        }

        // Check allowed languages
        if (scriptingSpec != null && !scriptingSpec.getAllowedLanguages().isEmpty()
                && !scriptingSpec.getAllowedLanguages().contains(language)) {
            throw new IllegalArgumentException(
                    "Script step '" + scriptStep.getName()
                            + "' uses language '" + language
                            + "' which is not in the allowed languages: "
                            + scriptingSpec.getAllowedLanguages());
        }

        ScriptRuntime runtime = runtimes.get().require(scriptStep.getName(), language);

        // Resolve statement limit from governance
        long statementLimit = DEFAULT_STATEMENT_LIMIT;
        if (scriptingSpec != null && scriptingSpec.getStatementLimit() > 0) {
            statementLimit = scriptingSpec.getStatementLimit();
        }

        // Resolve timeout from governance, falling back to the documented engine default
        // when governance is not configured or does not provide a positive timeout.
        int timeoutMs = DEFAULT_TIMEOUT_MS;
        if (scriptingSpec != null && scriptingSpec.getTimeout() > 0) {
            timeoutMs = scriptingSpec.getTimeout();
        }

        ScriptSource main = readScript(locationUri, file, scriptStep.getName());
        List<ScriptSource> dependencies = new ArrayList<>();
        if (scriptStep.getDependencies() != null) {
            for (String dependency : scriptStep.getDependencies()) {
                dependencies.add(readScript(locationUri, dependency, scriptStep.getName()));
            }
        }

        Map<String, Object> bindings =
                buildBindings(runtimeParameters, stepContext, scriptStep.getWith());

        long startNanos = System.nanoTime();
        boolean error = false;
        try {
            return runtime.run(new ScriptRun(scriptStep.getName(), language, main, dependencies,
                    bindings, statementLimit, timeoutMs));
        } catch (RuntimeException e) {
            error = true;
            throw e;
        } finally {
            if (scriptingSpec != null) {
                scriptingSpec.recordExecution(System.nanoTime() - startNanos, error);
            }
        }
    }

    public Map<String, Object> buildBindings(Map<String, Object> runtimeParameters,
            StepExecutionContext stepContext, Map<String, Object> with) {

        Map<String, Object> bindings = new LinkedHashMap<>();

        // Add all runtime parameters
        if (runtimeParameters != null) {
            bindings.putAll(runtimeParameters);
        }

        putStepOutputs(bindings, stepContext);
        applyWith(with, bindings);
        return bindings;
    }

    /**
     * Binds the output of every earlier step, lookups included, by step name, converted to plain
     * Java objects.
     *
     * @param bindings    the values to write into
     * @param stepContext the execution context holding the step outputs; may be null (no-op)
     */
    public static void putStepOutputs(Map<String, Object> bindings,
            StepExecutionContext stepContext) {
        if (stepContext == null) {
            return;
        }
        for (Map.Entry<String, JsonNode> entry : stepContext.getAllStepOutputs().entrySet()) {
            bindings.put(entry.getKey(), MAPPER.convertValue(entry.getValue(), Object.class));
        }
    }

    /**
     * Applies a script step's {@code with} values over {@code bindings}: Mustache-resolved
     * against {@code bindings}, a whole-value placeholder keeping its type. An absent value is
     * still bound as rendered text, so a script can read every key.
     *
     * @param with     the step's {@code with} block; may be null (no-op)
     * @param bindings the values to resolve against and to write into
     */
    public static void applyWith(Map<String, Object> with, Map<String, Object> bindings) {
        if (with == null) {
            return;
        }
        for (Map.Entry<String, Object> entry : with.entrySet()) {
            Object rawValue = entry.getValue();
            if (rawValue instanceof String rawStringValue) {
                Object resolved = Resolver.resolveValue(rawStringValue, bindings);
                bindings.put(entry.getKey(), resolved != null ? resolved
                        : Resolver.resolveMustacheTemplate(rawStringValue, bindings));
            } else {
                bindings.put(entry.getKey(), rawValue);
            }
        }
    }

    ScriptSource readScript(String locationUri, String relativePath, String stepName) {
        Path resolved = SafePathResolver.resolveAndValidate(locationUri, relativePath);
        try {
            return new ScriptSource(relativePath, Files.readString(resolved, StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalArgumentException(
                    "Script step '" + stepName + "' cannot read file '"
                            + relativePath + "' from location '" + locationUri
                            + "': " + e.getMessage(),
                    e);
        }
    }
}
