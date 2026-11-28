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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

/**
 * Unit tests for {@link ScriptRuntimes}: discovery by language name and the message naming the
 * modules of a missing runtime (#748).
 */
class ScriptRuntimesTest {

    @Test
    void requireShouldReturnTheRuntimeOfTheLanguage() {
        EchoScriptRuntime echo = new EchoScriptRuntime();
        ScriptRuntimes runtimes = new ScriptRuntimes(List.of(echo));

        assertSame(echo, runtimes.require("transform", "groovy"));
    }

    @Test
    void languagesShouldListEveryNameOfEveryRuntime() {
        ScriptRuntimes runtimes = new ScriptRuntimes(
                List.of(new EchoScriptRuntime(), new NamedRuntime("python")));

        assertEquals(Set.of("javascript", "groovy", "python"), runtimes.languages());
    }

    @Test
    void constructorShouldRejectTwoRuntimesForOneLanguage() {
        IllegalStateException ex = assertThrows(IllegalStateException.class,
                () -> new ScriptRuntimes(
                        List.of(new EchoScriptRuntime(), new NamedRuntime("groovy"))));

        assertTrue(ex.getMessage().startsWith("Script language 'groovy' is claimed by both"));
    }

    @Test
    void requireShouldNameTheGroovyModuleWhenGroovyIsMissing() {
        ScriptRuntimes runtimes = new ScriptRuntimes(List.of());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> runtimes.require("enrich", "groovy"));

        assertEquals("Script step 'enrich' uses language 'groovy', which needs the"
                + " ikanos-script-groovy module on the class path (in the image, /app/lib)",
                ex.getMessage());
    }

    @Test
    void requireShouldNameTheGraalvmAndJsModulesWhenJavascriptIsMissing() {
        ScriptRuntimes runtimes = new ScriptRuntimes(List.of());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> runtimes.require("transform", "javascript"));

        assertEquals("Script step 'transform' uses language 'javascript', which needs the"
                + " ikanos-script-graalvm and ikanos-script-js modules on the class path"
                + " (in the image, /app/lib)", ex.getMessage());
    }

    @Test
    void requireShouldSayNoRuntimeRunsALanguageNoModuleProvides() {
        ScriptRuntimes runtimes = new ScriptRuntimes(List.of());

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> runtimes.require("transform", "cobol"));

        assertEquals("Script step 'transform' uses language 'cobol', which no script runtime"
                + " on the class path runs", ex.getMessage());
    }

    @Test
    void getDefaultShouldFindTheRuntimesRegisteredWithServiceLoader() {
        assertTrue(ScriptRuntimes.getDefault().languages().contains("javascript"),
                "EchoScriptRuntime is registered in the engine's test META-INF/services");
    }

    /** A runtime that runs nothing, for a given language name. */
    private record NamedRuntime(String language) implements ScriptRuntime {

        @Override
        public Set<String> languages() {
            return Set.of(language);
        }

        @Override
        public JsonNode run(ScriptRun run) {
            return null;
        }
    }
}
