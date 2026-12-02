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
package io.ikanos.script.graalvm;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.graalvm.polyglot.Context;
import org.graalvm.polyglot.Value;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.scripting.ScriptRun;
import io.ikanos.engine.scripting.ScriptSource;
import tools.jackson.databind.JsonNode;

/**
 * The shared GraalVM runner (#748): which languages it offers, the sandbox limits, and the
 * conversion of guest values to JSON. This module ships no language, so the tests use GraalJS,
 * a test dependency, through a hook of their own.
 */
class GraalScriptRuntimeTest {

    private final GraalScriptRuntime runtime = new GraalScriptRuntime(List.of(new TestJs()));

    @Test
    void runtimeShouldDeclareNoVolatileFields() {
        // The engine convention (S3077, #424): a lazily built field is an AtomicReference
        List<String> volatileFields = Arrays
                .stream(GraalScriptRuntime.class.getDeclaredFields())
                .filter(field -> Modifier.isVolatile(field.getModifiers()))
                .map(Field::getName)
                .toList();

        assertEquals(List.of(), volatileFields);
    }

    @Test
    void installedLanguagesShouldListTheGraalvmLanguagesOnTheClassPath() {
        assertTrue(GraalScriptRuntime.installedLanguages().contains("js"));
    }

    @Test
    void languagesShouldBeEmptyWithoutAnyLanguageModule() {
        assertEquals(Set.of(), new GraalScriptRuntime().languages(),
                "this module registers no GraalLanguage of its own");
    }

    @Test
    void offeredShouldListEveryNameOfAnInstalledLanguage() {
        assertEquals(Set.of("test-js", "tjs"), runtime.offered(Set.of("js")).keySet());
    }

    @Test
    void offeredShouldSkipAHookWhoseLanguageIsNotInstalled() {
        assertEquals(Set.of(), runtime.offered(Set.of("python")).keySet());
    }

    @Test
    void runShouldBindTheContextAndReturnTheResult() {
        JsonNode result = run("var result = { doubled: context.n * 2 };", Map.of("n", 21));

        assertEquals(42, result.get("doubled").asInt());
    }

    @Test
    void runShouldEvaluateDependenciesInOrderBeforeTheMainSource() {
        JsonNode result = runtime.run(new ScriptRun("deps", "test-js",
                new ScriptSource("main.js", "var result = trail;"),
                List.of(new ScriptSource("a.js", "var trail = 'a';"),
                        new ScriptSource("b.js", "trail = trail + 'b';")),
                Map.of(), 1000, 0));

        assertEquals("ab", result.asString());
    }

    @Test
    void runShouldReturnNullWhenTheHookFindsNoResult() {
        assertEquals(null, run("var other = 1;", Map.of()));
    }

    @Test
    void runShouldRefuseALanguageItDoesNotOffer() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> runtime.run(new ScriptRun("score", "python",
                        new ScriptSource("main.py", "result = 1"), List.of(), Map.of(), 1000,
                        0)));

        assertEquals("Script step 'score' uses language 'python', which no GraalVM language on"
                + " the class path runs", ex.getMessage());
    }

    @Test
    void runShouldReportTheStatementLimit() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> runtime.run(new ScriptRun("spin", "test-js",
                        new ScriptSource("main.js", "while (true) {}"), List.of(), Map.of(),
                        10, 0)));

        assertEquals("Script step 'spin' exceeded the statement limit (10)", ex.getMessage());
    }

    @Test
    void runShouldReportTheTimeout() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> runtime.run(new ScriptRun("spin", "test-js",
                        new ScriptSource("main.js", "while (true) {}"), List.of(), Map.of(),
                        Long.MAX_VALUE, 200)));

        assertEquals("Script step 'spin' exceeded the timeout limit (200 ms)", ex.getMessage());
    }

    @Test
    void runShouldReportAGuestError() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> run("throw new Error('boom');", Map.of()));

        assertTrue(ex.getMessage().startsWith("Script step 'test' failed: "));
        assertTrue(ex.getMessage().contains("boom"));
    }

    @Test
    void runShouldDenyHostAccess() {
        assertThrows(IllegalArgumentException.class,
                () -> run("var result = Java.type('java.lang.System').getenv();", Map.of()));
    }

    @Test
    void runShouldReportBindingsThatCannotBeSerialized() {
        Map<String, Object> bindings = new HashMap<>();
        bindings.put("opaque", new Object());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> run("var result = 1;", bindings));

        assertTrue(ex.getMessage().startsWith("Script step 'test' failed to serialize bindings"));
    }

    @Test
    void convertShouldMapScalars() {
        JsonNode result = run("var result = [true, 7, 2.5, 'x', null];", Map.of());

        assertTrue(result.get(0).asBoolean());
        assertEquals(7L, result.get(1).asLong());
        assertTrue(result.get(1).isIntegralNumber());
        assertEquals(2.5, result.get(2).asDouble(), 0.0001);
        assertEquals("x", result.get(3).asString());
        assertTrue(result.get(4).isNull());
    }

    @Test
    void convertShouldMapNestedObjectsAndMaps() {
        JsonNode result = run("var m = new Map(); m.set('k', 'v');"
                + " var result = { inner: { list: [1, 2] }, map: m };", Map.of());

        assertEquals(2, result.get("inner").get("list").get(1).asInt());
        assertEquals("v", result.get("map").get("k").asString());
    }

    @Test
    void convertShouldWriteOtherValuesAsTheirStringForm() {
        JsonNode result = run("var result = Symbol('s');", Map.of());

        assertEquals("Symbol(s)", result.asString());
    }

    /** Runs without a timeout: only {@link #runShouldReportTheTimeout} depends on the clock. */
    private JsonNode run(String main, Map<String, Object> bindings) {
        return runtime.run(new ScriptRun("test", "test-js", new ScriptSource("main.js", main),
                List.of(), bindings, 10_000, 0));
    }

    /** GraalJS under names of its own, so the tests do not depend on ikanos-script-js. */
    private static final class TestJs implements GraalLanguage {

        @Override
        public String id() {
            return "js";
        }

        @Override
        public Set<String> names() {
            return Set.of("test-js", "tjs");
        }

        @Override
        public void bind(Context context, String bindingsJson) {
            context.eval("js", "var context = " + bindingsJson + ";");
        }

        @Override
        public Optional<Value> result(Context context) {
            Value bindings = context.getBindings("js");
            return bindings.hasMember("result") ? Optional.of(bindings.getMember("result"))
                    : Optional.empty();
        }
    }
}
