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
package io.ikanos.script.python;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.scripting.ScriptRun;
import io.ikanos.engine.scripting.ScriptRuntimes;
import io.ikanos.engine.scripting.ScriptSource;
import io.ikanos.engine.scripting.ScriptStepExecutor;
import io.ikanos.engine.util.StepExecutionContext;
import io.ikanos.script.graalvm.GraalScriptRuntime;
import io.ikanos.spec.exposes.control.ScriptingManagementSpec;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * Python script steps, run end to end through {@link ScriptStepExecutor} with the GraalVM runtime
 * and the {@link PythonLanguage} this module registers (#748).
 */
class PythonLanguageTest {

    private static String scriptsLocationUri;

    private final ScriptStepExecutor executor = new ScriptStepExecutor();
    private final ObjectMapper mapper = IkanosMappers.json();

    @BeforeAll
    static void resolveScriptsLocation() {
        scriptsLocationUri = new File("src/test/resources/scripts").toURI().toString()
                .replaceFirst("^file:/(?!//)", "file:///");
    }

    /**
     * GraalPy can take more than the default 60 s to start on a loaded build machine: these
     * tests are about results and the sandbox, not the clock.
     */
    @BeforeEach
    void allowSlowStarts() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setTimeout(600_000);
        executor.setScriptingSpec(spec);
    }

    @Test
    void getDefaultShouldOfferPython() {
        assertTrue(ScriptRuntimes.getDefault().require("analyze", "python")
                instanceof GraalScriptRuntime);
    }

    @Test
    void getDefaultShouldNotOfferJavascriptWithoutItsModule() {
        assertTrue(!ScriptRuntimes.getDefault().languages().contains("javascript"),
                "this module depends on ikanos-script-graalvm, never on ikanos-script-js");
    }

    @Test
    void executeShouldRunPythonAndReturnResult() {
        JsonNode result = executor.execute(step("transform", "simple-transform.py"),
                new HashMap<>(), new StepExecutionContext());

        assertTrue(result.isObject());
        assertEquals("hello", result.get("greeting").asString());
        assertEquals(42, result.get("count").asInt());
        assertTrue(result.get("flag").asBoolean());
    }

    @Test
    void executeShouldFilterArrayWithPython() {
        StepExecutionContext stepContext = new StepExecutionContext();
        ArrayNode members = mapper.createArrayNode();
        members.add(mapper.createObjectNode().put("login", "alice").put("id", 1)
                .put("type", "User"));
        members.add(mapper.createObjectNode().put("login", "bot-ci").put("id", 2)
                .put("type", "Bot"));
        members.add(mapper.createObjectNode().put("login", "bob").put("id", 3)
                .put("type", "User"));
        stepContext.storeStepOutput("list-members", members);

        JsonNode result = executor.execute(step("filter-active", "filter-active.py"),
                new HashMap<>(), stepContext);

        assertEquals(2, result.size());
        assertEquals("alice", result.get(0).get("login").asString());
        assertEquals("bob", result.get(1).get("login").asString());
    }

    @Test
    void executeShouldComputeStatisticsWithPython() {
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("fetch-readings", readings());

        JsonNode result = executor.execute(step("analyze", "analyze-readings.py"),
                new HashMap<>(), stepContext);

        assertEquals(25.0, result.get("average").asDouble(), 0.001);
        assertEquals(20.0, result.get("min").asDouble(), 0.001);
        assertEquals(30.0, result.get("max").asDouble(), 0.001);
        assertEquals(3, result.get("count").asInt());
    }

    @Test
    void executeShouldInjectWithParametersInPython() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "filter-by-threshold", "python", scriptsLocationUri,
                "filter-by-threshold.py", null, Map.of("threshold", "{{minStock}}"));
        StepExecutionContext stepContext = new StepExecutionContext();
        ArrayNode items = mapper.createArrayNode();
        items.add(mapper.createObjectNode().put("name", "Widget").put("stock", 5));
        items.add(mapper.createObjectNode().put("name", "Gadget").put("stock", 15));
        items.add(mapper.createObjectNode().put("name", "Gizmo").put("stock", 3));
        stepContext.storeStepOutput("fetch-items", items);
        Map<String, Object> runtimeParams = new HashMap<>();
        runtimeParams.put("minStock", 10);

        JsonNode result = executor.execute(step, runtimeParams, stepContext);

        assertEquals(2, result.size());
        assertEquals("Widget", result.get(0).get("name").asString());
        assertEquals("Gizmo", result.get(1).get("name").asString());
    }

    @Test
    void executeShouldReturnNullWhenPythonResultNotAssigned() {
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("some-step", mapper.createObjectNode().put("key", "value"));

        assertNull(executor.execute(step("no-result", "no-result.py"), new HashMap<>(),
                stepContext));
    }

    @Test
    void runShouldTellANullResultFromNoResult() {
        JsonNode result = new GraalScriptRuntime().run(new ScriptRun("none-result", "python",
                new ScriptSource("main.py", "result = None"), List.of(), Map.of(), 1000, 0));

        assertTrue(result.isNull(), () -> "expected JSON null, got " + result);
    }

    @Test
    void executeShouldPreEvaluatePythonDependencies() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "analyze-with-deps", "python", scriptsLocationUri,
                "analyze-with-deps.py", List.of("lib/stats.py"), null);
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("fetch-readings", readings());

        JsonNode result = executor.execute(step, new HashMap<>(), stepContext);

        assertEquals(25.0, result.get("average").asDouble(), 0.001);
        assertEquals(3, result.get("count").asInt());
    }

    // ── Sandbox and limits ───────────────────────────────────────

    @Test
    void executeShouldDenyHostAccessInPython() {
        assertThrows(IllegalArgumentException.class, () -> executor.execute(
                step("host-access", "host-access.py"), new HashMap<>(),
                new StepExecutionContext()));
    }

    @Test
    void executeShouldEnforceStatementLimitInPython() {
        assertThrows(IllegalArgumentException.class, () -> executor.execute(
                step("infinite", "infinite-loop.py"), new HashMap<>(),
                new StepExecutionContext()));
    }

    private OperationStepScriptSpec step(String name, String file) {
        return new OperationStepScriptSpec(name, "python", scriptsLocationUri, file);
    }

    private ArrayNode readings() {
        ArrayNode readings = mapper.createArrayNode();
        readings.add(mapper.createObjectNode().put("temperature", 20.0));
        readings.add(mapper.createObjectNode().put("temperature", 25.0));
        readings.add(mapper.createObjectNode().put("temperature", 30.0));
        return readings;
    }
}
