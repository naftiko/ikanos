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
package io.ikanos.script.groovy;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.scripting.ScriptRun;
import io.ikanos.engine.scripting.ScriptRuntimes;
import io.ikanos.engine.scripting.ScriptSource;
import io.ikanos.engine.scripting.ScriptStepExecutor;
import io.ikanos.engine.util.StepExecutionContext;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * Groovy script steps, run end to end through {@link ScriptStepExecutor} with the
 * {@link GroovyScriptRuntime} this module registers for {@link java.util.ServiceLoader}: results,
 * dependencies, the timeout and the sandbox (#748).
 */
class GroovyScriptRuntimeTest {

    private static String scriptsLocationUri;

    private final ScriptStepExecutor executor = new ScriptStepExecutor();

    @BeforeAll
    static void resolveScriptsLocation() {
        scriptsLocationUri = new File("src/test/resources/scripts").toURI().toString()
                .replaceFirst("^file:/(?!//)", "file:///");
    }

    @Test
    void getDefaultShouldFindTheGroovyRuntime() {
        assertTrue(ScriptRuntimes.getDefault().require("enrich", "groovy")
                instanceof GroovyScriptRuntime);
    }

    @Test
    void executeShouldRunGroovyScript() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "enrich", "groovy", scriptsLocationUri, "enrich-products.groovy");

        StepExecutionContext stepContext = new StepExecutionContext();
        ObjectMapper mapper = IkanosMappers.json();
        ArrayNode products = mapper.createArrayNode();
        products.add(mapper.createObjectNode().put("name", "Widget").put("price", 100.0));
        products.add(mapper.createObjectNode().put("name", "Gadget").put("price", 50.0));
        stepContext.storeStepOutput("fetch-products", products);

        JsonNode result = executor.execute(step, new HashMap<>(), stepContext);

        assertNotNull(result);
        assertTrue(result.isArray());
        assertEquals(2, result.size());
        assertEquals("Widget", result.get(0).get("name").asString());
        assertEquals(90.0, result.get(0).get("discounted").asDouble(), 0.001);
    }

    @Test
    void runShouldEvaluateDependenciesBeforeTheMainScript() {
        JsonNode result = new GroovyScriptRuntime().run(new ScriptRun("deps", "groovy",
                new ScriptSource("main.groovy", "result = [total: discount(100)]"),
                List.of(new ScriptSource("lib.groovy",
                        "discount = { price -> price * 0.9 }")),
                Map.of(), 1000, 5_000));

        assertEquals(90.0, result.get("total").asDouble(), 0.001);
    }

    @Test
    void runShouldReturnNullWhenNoResultIsAssigned() {
        assertNull(new GroovyScriptRuntime().run(new ScriptRun("silent", "groovy",
                new ScriptSource("main.groovy", "def x = 1"), List.of(), Map.of(), 1000, 0)));
    }

    @Test
    void runShouldStopAScriptAtItsTimeout() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new GroovyScriptRuntime().run(new ScriptRun("spin", "groovy",
                        new ScriptSource("main.groovy", "while (true) { }"), List.of(),
                        Map.of(), 1000, 200)));

        assertEquals("Script step 'spin' exceeded the timeout limit (200 ms)", ex.getMessage());
    }

    @Test
    void runShouldReportACompilationError() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new GroovyScriptRuntime().run(new ScriptRun("broken", "groovy",
                        new ScriptSource("main.groovy", "result = ("), List.of(), Map.of(),
                        1000, 0)));

        assertTrue(ex.getMessage().startsWith("Script step 'broken' failed: "));
    }

    // ── Sandbox ──────────────────────────────────────────────────

    @Test
    void executeShouldDenyGroovyInvokeMethod() {
        assertDenied("invoke-method", "groovy-invokemethod.groovy");
    }

    @Test
    void executeShouldDenyGroovyGetMetaClass() {
        assertDenied("get-metaclass", "groovy-getmetaclass.groovy");
    }

    @Test
    void executeShouldDenyGroovySetMetaClass() {
        assertDenied("set-metaclass", "groovy-setmetaclass.groovy");
    }

    @Test
    void executeShouldDenyGroovySystemExit() {
        assertDenied("system-exit", "groovy-system-exit.groovy");
    }

    @Test
    void executeShouldDenyGroovyRuntimeExec() {
        assertDenied("runtime-exec", "groovy-runtime-exec.groovy");
    }

    @Test
    void executeShouldDenyGroovyProcessBuilder() {
        assertDenied("process-builder", "groovy-process-builder.groovy");
    }

    @Test
    void executeShouldDenyGroovyReflection() {
        assertDenied("reflection", "groovy-reflection.groovy");
    }

    @Test
    void executeShouldDenyGroovyThreadCreation() {
        assertDenied("thread-create", "groovy-thread.groovy");
    }

    @Test
    void executeShouldDenyGroovyClassLoader() {
        assertDenied("classloader", "groovy-classloader.groovy");
    }

    @Test
    void executeShouldDenyGroovyStringExecute() {
        assertDenied("string-exec", "groovy-string-execute.groovy");
    }

    @Test
    void executeShouldDenyGroovyGetClass() {
        assertDenied("get-class", "groovy-getclass.groovy");
    }

    @Test
    void executeShouldDenyGroovyDotClassProperty() {
        assertDenied("dot-class", "groovy-dot-class.groovy");
    }

    private void assertDenied(String stepName, String file) {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                stepName, "groovy", scriptsLocationUri, file);

        assertThrows(IllegalArgumentException.class, () ->
                executor.execute(step, new HashMap<>(), new StepExecutionContext()));
    }
}
