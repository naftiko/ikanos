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

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import io.ikanos.engine.util.StepExecutionContext;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.exposes.control.ScriptingManagementSpec;
import static org.junit.jupiter.api.Assertions.*;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Unit tests for ScriptStepExecutor: what it decides and resolves before a runtime runs the
 * script (permission, defaults, allowed languages, limits, sources, bindings, stats). The engine
 * has no scripting library (#748), so the scripts run on {@link EchoScriptRuntime}, which
 * returns what it was handed. Each language is tested end to end in its ikanos-script-* module.
 */
class ScriptStepExecutorTest {

    private static String scriptsLocationUri;

    private final ScriptStepExecutor executor =
            new ScriptStepExecutor(() -> new ScriptRuntimes(List.of(new EchoScriptRuntime())));

    @BeforeAll
    static void resolveScriptsLocation() {
        File scriptsDir = new File("src/test/resources/scripts");
        scriptsLocationUri = scriptsDir.toURI().toString();
        // Normalize to file:/// format
        if (!scriptsLocationUri.startsWith("file:///")) {
            scriptsLocationUri = scriptsLocationUri.replace("file:/", "file:///");
        }
    }

    // ── Running through a runtime ────────────────────────────────

    @Test
    void executeShouldHandTheStepToTheRuntimeOfItsLanguage() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri, "simple-transform.js");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());

        assertEquals("javascript", result.get("language").asString());
        assertEquals("simple-transform.js", result.get("main").asString());
    }

    @Test
    void executeShouldReadDependenciesInTheirOrder() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "filter-with-deps", "javascript", scriptsLocationUri,
                "filter-active.js", List.of("lib/array-utils.js", "simple-transform.js"), null);

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());

        assertEquals("lib/array-utils.js", result.get("dependencies").get(0).asString());
        assertEquals("simple-transform.js", result.get("dependencies").get(1).asString());
    }

    @Test
    void executeShouldBindRuntimeParamsStepOutputsAndWithValues() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "filter-by-threshold", "javascript", scriptsLocationUri,
                "simple-transform.js", null, Map.of("threshold", "{{minStock}}"));
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("fetch-items",
                IkanosMappers.json().createArrayNode().add("Widget"));
        Map<String, Object> runtimeParams = new HashMap<>();
        runtimeParams.put("minStock", 10);

        JsonNode context = executor.execute(step, runtimeParams, stepContext).get("context");

        assertEquals(10, context.get("minStock").asInt());
        assertEquals("Widget", context.get("fetch-items").get(0).asString());
        assertEquals(10, context.get("threshold").asInt());
    }

    @Test
    void executeShouldReturnNullWhenTheRuntimeReturnsNoResult() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "no-result", "javascript", scriptsLocationUri, "silent.js");

        assertNull(executor.execute(step, new HashMap<>(), new StepExecutionContext()));
    }

    @Test
    void executeShouldUseTheDefaultLimitsWithoutAControlAdapter() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri, "simple-transform.js");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());

        assertEquals(100_000, result.get("statementLimit").asLong());
        assertEquals(60_000, result.get("timeoutMs").asInt());
    }

    @Test
    void executeShouldNameTheModulesWhenNoRuntimeRunsTheLanguage() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "analyze", "python", scriptsLocationUri, "simple-transform.js");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
        assertEquals("Script step 'analyze' uses language 'python', which needs the"
                + " ikanos-script-graalvm and ikanos-script-python modules on the class path"
                + " (in the image, /app/lib)", ex.getMessage());
    }

    @Test
    void executeShouldNotLoadTheRuntimesBeforeAScriptStepRuns() {
        int[] loads = {0};
        ScriptStepExecutor lazy = new ScriptStepExecutor(() -> {
            loads[0]++;
            return new ScriptRuntimes(List.of(new EchoScriptRuntime()));
        });
        assertEquals(0, loads[0]);

        lazy.execute(new OperationStepScriptSpec("transform", "javascript", scriptsLocationUri,
                "simple-transform.js"), new HashMap<>(), new StepExecutionContext());

        assertEquals(1, loads[0]);
    }

    // ── File resolution ──────────────────────────────────────────

    @Test
    void executeShouldRejectPathTraversal() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "traversal", "javascript", scriptsLocationUri, "../../etc/passwd");

        assertThrows(SecurityException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
    }

    @Test
    void executeShouldFailOnMissingFile() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "missing", "javascript", scriptsLocationUri, "nonexistent.js");

        assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
    }

    @Test
    void executeShouldFailOnMissingDependency() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "missing-dep", "javascript", scriptsLocationUri,
                "simple-transform.js", List.of("nonexistent-dep.js"), null);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
        assertTrue(ex.getMessage().contains("cannot read file 'nonexistent-dep.js'"));
    }

    // ── Validation ───────────────────────────────────────────────

    @Test
    void executeShouldFailWhenLocationIsMissing() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "no-loc", "javascript", null, "script.js");

        assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
    }

    @Test
    void executeShouldFailWhenLanguageIsMissing() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "no-lang", null, scriptsLocationUri, "simple-transform.js");

        assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
    }

    // ── Bindings ─────────────────────────────────────────────────

    @Test
    void buildBindingsShouldMergeRuntimeParamsAndStepOutputs() {
        StepExecutionContext stepContext = new StepExecutionContext();
        tools.jackson.databind.ObjectMapper mapper =
                IkanosMappers.json();
        stepContext.storeStepOutput("step-a",
                mapper.createObjectNode().put("field", "value"));

        Map<String, Object> runtimeParams = new HashMap<>();
        runtimeParams.put("param1", "val1");

        Map<String, Object> bindings =
                executor.buildBindings(runtimeParams, stepContext, null);

        assertEquals("val1", bindings.get("param1"));
        assertNotNull(bindings.get("step-a"));
    }

    @Test
    void buildBindingsShouldKeepListAndNumberForWholeValuePlaceholder() {
        Map<String, Object> runtimeParams = new HashMap<>();
        runtimeParams.put("statuses", List.of("active", "pending"));
        runtimeParams.put("minStock", 10);

        Map<String, Object> bindings = executor.buildBindings(runtimeParams,
                new StepExecutionContext(),
                Map.of("status", "{{statuses}}", "threshold", "{{minStock}}"));

        assertEquals(List.of("active", "pending"), bindings.get("status"),
                "#880: {{statuses}} alone should bind the list, not its JSON text");
        assertEquals(10, bindings.get("threshold"));
    }

    @Test
    void buildBindingsShouldBindEmptyTextWhenWholeValueVariableIsAbsent() {
        Map<String, Object> runtimeParams = new HashMap<>();
        runtimeParams.put("other", "x");

        Map<String, Object> bindings = executor.buildBindings(runtimeParams,
                new StepExecutionContext(), Map.of("status", "{{statuses}}"));

        assertEquals("", bindings.get("status"),
                "a script still sees every with: key when its value is absent");
    }

    // ── Governance: defaults resolution ──────────────────────────

    @Test
    void executeShouldResolveLocationFromDefault() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        spec.setDefaultLanguage("javascript");
        executor.setScriptingSpec(spec);

        // Step omits location — should resolve from default
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", null, "simple-transform.js");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());

        assertEquals("simple-transform.js", result.get("main").asString());
    }

    @Test
    void executeShouldResolveLanguageFromDefault() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        spec.setDefaultLanguage("groovy");
        executor.setScriptingSpec(spec);

        // Step omits language — should resolve from default
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", null, scriptsLocationUri, "simple-transform.js");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());

        assertEquals("groovy", result.get("language").asString());
    }

    @Test
    void executeShouldResolveBothDefaultsWhenOmitted() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        spec.setDefaultLanguage("javascript");
        executor.setScriptingSpec(spec);

        // Step omits both location and language
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", null, null, "simple-transform.js");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());

        assertEquals("javascript", result.get("language").asString());
        assertEquals("simple-transform.js", result.get("main").asString());
    }

    @Test
    void executeShouldPreferStepLocationOverDefault() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation("file:///nonexistent/path");
        spec.setDefaultLanguage("javascript");
        executor.setScriptingSpec(spec);

        // Step has explicit location — should use it, not the default
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri, "simple-transform.js");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());

        assertEquals("simple-transform.js", result.get("main").asString());
    }

    @Test
    void executeShouldFailWhenNoDefaultLocationAndStepOmitsIt() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLanguage("javascript");
        executor.setScriptingSpec(spec);

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "no-loc", null, null, "script.js");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
        assertTrue(ex.getMessage().contains("no 'location'"));
    }

    @Test
    void executeShouldFailWhenNoDefaultLanguageAndStepOmitsIt() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        executor.setScriptingSpec(spec);

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "no-lang", null, null, "simple-transform.js");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
        assertTrue(ex.getMessage().contains("no 'language'"));
    }

    // ── Governance: allowed languages ────────────────────────────

    @Test
    void executeShouldRejectLanguageNotInAllowedList() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        spec.getAllowedLanguages().add("javascript");
        executor.setScriptingSpec(spec);

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "enrich", "groovy", scriptsLocationUri, "enrich-products.groovy");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
        assertTrue(ex.getMessage().contains("not in the allowed languages"));
    }

    @Test
    void executeShouldCheckAllowedLanguagesBeforeLookingForARuntime() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.getAllowedLanguages().add("javascript");
        executor.setScriptingSpec(spec);

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "analyze", "python", scriptsLocationUri, "simple-transform.js");

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
        assertTrue(ex.getMessage().contains("not in the allowed languages"),
                "a refused language is reported as refused, not as a missing module");
    }

    @Test
    void executeShouldAllowLanguageInAllowedList() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        spec.getAllowedLanguages().add("javascript");
        executor.setScriptingSpec(spec);

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri, "simple-transform.js");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());
        assertNotNull(result);
    }

    @Test
    void executeShouldAllowAnyLanguageWhenAllowedListEmpty() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        // allowedLanguages is empty — all languages allowed
        executor.setScriptingSpec(spec);

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "enrich", "groovy", scriptsLocationUri, "enrich-products.groovy");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());
        assertEquals("groovy", result.get("language").asString());
    }

    // ── Governance: limits ───────────────────────────────────────

    @Test
    void executeShouldUseConfiguredStatementLimit() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        spec.setStatementLimit(10);
        executor.setScriptingSpec(spec);

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri, "simple-transform.js");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());
        assertEquals(10, result.get("statementLimit").asLong());
    }

    @Test
    void executeShouldUseConfiguredTimeout() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setTimeout(250);
        executor.setScriptingSpec(spec);

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri, "simple-transform.js");

        JsonNode result = executor.execute(step, new HashMap<>(), new StepExecutionContext());
        assertEquals(250, result.get("timeoutMs").asInt());
    }

    // ── Governance: execution stats ──────────────────────────────

    @Test
    void executeShouldRecordExecutionStats() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        spec.setDefaultLanguage("javascript");
        executor.setScriptingSpec(spec);

        assertEquals(0, spec.getTotalExecutions());

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri, "simple-transform.js");

        executor.execute(step, new HashMap<>(), new StepExecutionContext());

        assertEquals(1, spec.getTotalExecutions());
        assertEquals(0, spec.getTotalErrors());
        assertTrue(spec.getAverageDurationMs() >= 0);
        assertNotNull(spec.getLastExecutionAt());
    }

    @Test
    void executeShouldRecordErrorStats() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setDefaultLocation(scriptsLocationUri);
        executor.setScriptingSpec(spec);

        assertEquals(0, spec.getTotalErrors());

        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "failing", "javascript", scriptsLocationUri, "failing.js");

        assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));

        assertEquals(1, spec.getTotalExecutions());
        assertEquals(1, spec.getTotalErrors());
    }

    // ── Governance: activation precedence ────────────────────────

    @Test
    void requireScriptingPermittedShouldUseSpecWhenPresent() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);

        // Should not throw when spec says enabled
        assertDoesNotThrow(() ->
                ScriptStepExecutor.requireScriptingPermitted("test-step", spec));
    }

    @Test
    void requireScriptingPermittedShouldRejectWhenSpecDisabled() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(false);

        IllegalStateException ex = assertThrows(IllegalStateException.class, () ->
                ScriptStepExecutor.requireScriptingPermitted("test-step", spec));
        assertTrue(ex.getMessage().contains("management.scripting.enabled=false"));
    }

    @Test
    void requireScriptingPermittedShouldFallBackToEnvVarWhenSpecNull() {
        // When spec is null, falls back to IKANOS_SCRIPTING env var
        // In test env, IKANOS_SCRIPTING is not set to "false", so it should be permitted
        assertDoesNotThrow(() ->
                ScriptStepExecutor.requireScriptingPermitted("test-step", null));
    }

}
