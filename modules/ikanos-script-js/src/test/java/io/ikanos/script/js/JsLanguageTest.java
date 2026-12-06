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
package io.ikanos.script.js;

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
import io.ikanos.script.graalvm.GraalScriptRuntime;
import io.ikanos.spec.exposes.control.ScriptingManagementSpec;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;

/**
 * JavaScript script steps, run end to end through {@link ScriptStepExecutor} with the GraalVM
 * runtime and the {@link JsLanguage} this module registers (#748).
 */
class JsLanguageTest {

    private static String scriptsLocationUri;

    private final ScriptStepExecutor executor = new ScriptStepExecutor();
    private final ObjectMapper mapper = IkanosMappers.json();

    @BeforeAll
    static void resolveScriptsLocation() {
        scriptsLocationUri = new File("src/test/resources/scripts").toURI().toString()
                .replaceFirst("^file:/(?!//)", "file:///");
    }

    @Test
    void getDefaultShouldOfferJavascriptUnderBothItsNames() {
        ScriptRuntimes runtimes = ScriptRuntimes.getDefault();

        assertTrue(runtimes.require("transform", "javascript") instanceof GraalScriptRuntime);
        assertTrue(runtimes.require("transform", "js") instanceof GraalScriptRuntime);
    }

    @Test
    void executeShouldRunJavaScriptAndReturnResult() {
        JsonNode result = executor.execute(step("transform", "simple-transform.js"),
                new HashMap<>(), new StepExecutionContext());

        assertNotNull(result);
        assertTrue(result.isObject());
        assertEquals("hello", result.get("greeting").asString());
        assertEquals(42, result.get("count").asInt());
        assertTrue(result.get("flag").asBoolean());
    }

    @Test
    void executeShouldFilterArrayFromStepContext() {
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("list-members", members());

        JsonNode result = executor.execute(step("filter-active", "filter-active.js"),
                new HashMap<>(), stepContext);

        assertTrue(result.isArray());
        assertEquals(2, result.size());
        assertEquals("alice", result.get(0).get("login").asString());
        assertEquals("bob", result.get(1).get("login").asString());
    }

    @Test
    void executeShouldComputeDerivedValues() {
        StepExecutionContext stepContext = new StepExecutionContext();
        ArrayNode orders = mapper.createArrayNode();
        orders.add(mapper.createObjectNode().put("amount", 10.5));
        orders.add(mapper.createObjectNode().put("amount", 20.0));
        orders.add(mapper.createObjectNode().put("amount", 30.0));
        stepContext.storeStepOutput("get-orders", orders);

        JsonNode result = executor.execute(step("compute-totals", "compute-totals.js"),
                new HashMap<>(), stepContext);

        assertEquals(60.5, result.get("totalAmount").asDouble(), 0.001);
        assertEquals(3, result.get("orderCount").asInt());
    }

    @Test
    void executeShouldInjectWithParameters() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "filter-by-threshold", "javascript", scriptsLocationUri,
                "filter-by-threshold.js", null, Map.of("threshold", "{{minStock}}"));
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("fetch-items", items());
        Map<String, Object> runtimeParams = new HashMap<>();
        runtimeParams.put("minStock", 10);

        JsonNode result = executor.execute(step, runtimeParams, stepContext);

        assertTrue(result.isArray());
        assertEquals(2, result.size());
        assertEquals("Widget", result.get(0).get("name").asString());
        assertEquals("Gizmo", result.get(1).get("name").asString());
    }

    @Test
    void executeShouldReturnNullWhenResultNotAssigned() {
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("some-step", mapper.createObjectNode().put("key", "value"));

        assertNull(executor.execute(step("no-result", "no-result.js"), new HashMap<>(),
                stepContext));
    }

    @Test
    void runShouldTellANullResultFromNoResult() {
        JsonNode result = new GraalScriptRuntime().run(new ScriptRun("null-result", "javascript",
                new ScriptSource("main.js", "var result = null;"), List.of(), Map.of(), 1000,
                0));

        assertTrue(result.isNull());
    }

    @Test
    void executeShouldPreEvaluateDependencies() {
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "filter-with-deps", "javascript", scriptsLocationUri,
                "active-members.js", List.of("lib/array-utils.js"), null);
        StepExecutionContext stepContext = new StepExecutionContext();
        stepContext.storeStepOutput("list-members", members());

        JsonNode result = executor.execute(step, new HashMap<>(), stepContext);

        assertEquals(2, result.size());
        assertEquals("alice", result.get(0).get("login").asString());
        assertEquals(1, result.get(0).get("id").asInt());
        assertEquals("bob", result.get(1).get("login").asString());
    }

    // ── Sandbox and limits ───────────────────────────────────────

    @Test
    void executeShouldEnforceStatementLimit() {
        assertThrows(IllegalArgumentException.class, () -> executor.execute(
                step("infinite", "infinite-loop.js"), new HashMap<>(),
                new StepExecutionContext()));
    }

    @Test
    void executeShouldUseConfiguredStatementLimit() {
        ScriptingManagementSpec spec = new ScriptingManagementSpec();
        spec.setEnabled(true);
        spec.setStatementLimit(10);
        executor.setScriptingSpec(spec);

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> executor.execute(step("infinite", "infinite-loop.js"), new HashMap<>(),
                        new StepExecutionContext()));
        assertEquals("Script step 'infinite' exceeded the statement limit (10)",
                ex.getMessage());
    }

    @Test
    void runShouldStopAScriptAtItsTimeout() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> new GraalScriptRuntime().run(new ScriptRun("spin", "javascript",
                        new ScriptSource("main.js", "while (true) {}"), List.of(), Map.of(),
                        Long.MAX_VALUE, 200)));

        assertEquals("Script step 'spin' exceeded the timeout limit (200 ms)", ex.getMessage());
    }

    @Test
    void executeShouldDenyHostAccess() {
        assertThrows(IllegalArgumentException.class, () -> executor.execute(
                step("host-access", "host-access.js"), new HashMap<>(),
                new StepExecutionContext()));
    }

    private OperationStepScriptSpec step(String name, String file) {
        return new OperationStepScriptSpec(name, "javascript", scriptsLocationUri, file);
    }

    private ArrayNode members() {
        ArrayNode members = mapper.createArrayNode();
        members.add(mapper.createObjectNode().put("login", "alice").put("id", 1)
                .put("type", "User"));
        members.add(mapper.createObjectNode().put("login", "bot-ci").put("id", 2)
                .put("type", "Bot"));
        members.add(mapper.createObjectNode().put("login", "bob").put("id", 3)
                .put("type", "User"));
        return members;
    }

    private ArrayNode items() {
        ArrayNode items = mapper.createArrayNode();
        items.add(mapper.createObjectNode().put("name", "Widget").put("stock", 5));
        items.add(mapper.createObjectNode().put("name", "Gadget").put("stock", 15));
        items.add(mapper.createObjectNode().put("name", "Gizmo").put("stock", 3));
        return items;
    }
}
