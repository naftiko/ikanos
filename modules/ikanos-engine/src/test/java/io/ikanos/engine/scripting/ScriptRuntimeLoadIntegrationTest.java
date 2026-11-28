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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Integration tests: a capability whose script step uses a language no runtime on the class path
 * runs is refused when it loads, not on its first call (#748). The engine test class path has
 * {@link EchoScriptRuntime} for {@code javascript} and {@code groovy}, and no {@code python}.
 */
class ScriptRuntimeLoadIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String PYTHON_STEP = """
                    score:
                      type: script
                      language: python
                      location: "file:///app/scripts"
                      file: "score.py"
            """;

    @Test
    void loadShouldRefuseAnMcpToolScriptStepWhoseRuntimeIsMissing() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(mcpTool(PYTHON_STEP), ""));

        assertEquals("Script step 'score' uses language 'python', which needs the"
                + " ikanos-script-graalvm and ikanos-script-python modules on the class path"
                + " (in the image, /app/lib)", ex.getMessage());
    }

    @Test
    void loadShouldAcceptAScriptStepWhoseRuntimeIsPresent() {
        assertDoesNotThrow(() -> load(mcpTool(PYTHON_STEP.replace("python", "javascript")), ""));
    }

    @Test
    void loadShouldRefuseARestOperationScriptStepWhoseRuntimeIsMissing() {
        String rest = """
                  - type: rest
                    port: 13105
                    namespace: scoring-api
                    resources:
                      scores:
                        path: /scores
                        operations:
                          compute:
                            method: POST
                            steps:
                %s
                """.formatted(indent(PYTHON_STEP, 6));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(rest, ""));

        assertEquals("Script step 'score' uses language 'python', which needs the"
                + " ikanos-script-graalvm and ikanos-script-python modules on the class path"
                + " (in the image, /app/lib)", ex.getMessage());
    }

    @Test
    void loadShouldCheckAStepWithoutLanguageAgainstTheControlAdapterDefault() {
        String step = """
                    score:
                      type: script
                      file: "score.py"
            """;

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(mcpTool(step), control("enabled: true", "python")));

        assertEquals("Script step 'score' uses language 'python', which needs the"
                + " ikanos-script-graalvm and ikanos-script-python modules on the class path"
                + " (in the image, /app/lib)", ex.getMessage());
    }

    @Test
    void loadShouldSkipTheCheckWhileScriptingIsDisabled() {
        assertDoesNotThrow(() -> load(mcpTool(PYTHON_STEP), control("enabled: false",
                "javascript")));
    }

    private static Capability load(String exposes, String control) throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                %s%s
                """.formatted(IKANOS, exposes, control);
        return new Capability(IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class));
    }

    private static String mcpTool(String steps) {
        return """
                  - type: mcp
                    port: 13104
                    namespace: scoring
                    description: Scores orders
                    tools:
                      score-order:
                        description: Score one order
                        steps:
                %s
                """.formatted(indent(steps, 2));
    }

    private static String control(String enabled, String defaultLanguage) {
        return """
                  - type: control
                    address: localhost
                    port: 13106
                    management:
                      scripting:
                        %s
                        defaultLocation: "file:///app/scripts"
                        defaultLanguage: "%s"
                """.formatted(enabled, defaultLanguage);
    }

    private static String indent(String text, int spaces) {
        return text.indent(spaces).stripTrailing();
    }
}
