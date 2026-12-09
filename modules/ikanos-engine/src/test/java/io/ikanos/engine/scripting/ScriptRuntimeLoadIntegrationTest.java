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
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Integration tests: a capability whose script step uses a language no runtime on the class path
 * runs is refused when it loads, not on its first call (#748). The engine test class path has
 * {@link EchoScriptRuntime} for {@code javascript} and {@code groovy}, and no {@code python}.
 */
class ScriptRuntimeLoadIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static final String MISSING_PYTHON = "Script step 'score' uses language 'python',"
            + " which needs the ikanos-script-graalvm and ikanos-script-python modules on the"
            + " class path (in the image, /app/lib)";

    private static final String PYTHON_STEP = """
                    - name: score
                      type: script
                      language: python
                      location: "file:///app/scripts"
                      file: "score.py"
            """;

    @Test
    void loadShouldRefuseAnMcpToolScriptStepWhoseRuntimeIsMissing() {
        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(mcpTool(PYTHON_STEP), ""));

        assertEquals(MISSING_PYTHON, ex.getMessage());
    }

    @Test
    void loadShouldRefuseAScriptStepInAForEachWhoseRuntimeIsMissing() {
        String steps = """
                    - name: each
                      type: forEach
                      items: orders
                      as: order
                      limit: 5
                      do:
                        type: script
                        language: python
                        location: "file:///app/scripts"
                        file: "score.py"
            """;

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(mcpTool(steps), ""));

        assertTrue(ex.getMessage().contains("uses language 'python'"), ex.getMessage());
    }

    @Test
    void loadShouldRefuseAScriptStepInASequenceWhoseRuntimeIsMissing() {
        // A sequence is only allowed nested, here as the do of a forEach
        String steps = """
                    - name: each
                      type: forEach
                      items: orders
                      as: order
                      limit: 5
                      do:
                        type: sequence
                        steps:
                          - name: score
                            type: script
                            language: python
                            location: "file:///app/scripts"
                            file: "score.py"
            """;

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(mcpTool(steps), ""));

        assertEquals(MISSING_PYTHON, ex.getMessage());
    }

    @Test
    void loadShouldRefuseAScriptStepInAParallelTrackWhoseRuntimeIsMissing() {
        String steps = """
                    - name: both
                      type: parallel
                      tracks:
                        - name: score
                          type: script
                          language: python
                          location: "file:///app/scripts"
                          file: "score.py"
            """;

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(mcpTool(steps), ""));

        assertEquals(MISSING_PYTHON, ex.getMessage());
    }

    @Test
    void loadShouldRefuseAScriptStepInAChoiceBranchWhoseRuntimeIsMissing() {
        String steps = """
                    - name: route
                      type: choice
                      if: "order != null"
                      then:
                        type: script
                        language: python
                        location: "file:///app/scripts"
                        file: "score.py"
            """;

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(mcpTool(steps), ""));

        assertTrue(ex.getMessage().contains("uses language 'python'"), ex.getMessage());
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

        assertEquals(MISSING_PYTHON, ex.getMessage());
    }

    @Test
    void loadShouldCheckAStepWithoutLanguageAgainstTheControlAdapterDefault() {
        String step = """
                    - name: score
                      type: script
                      file: "score.py"
            """;

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(mcpTool(step), control("enabled: true", "python")));

        assertEquals(MISSING_PYTHON, ex.getMessage());
    }

    @Test
    void loadShouldSkipTheCheckWhileScriptingIsDisabled() {
        assertDoesNotThrow(() -> load(mcpTool(PYTHON_STEP), control("enabled: false",
                "javascript")));
    }

    @Test
    void buildShouldAcceptAScriptStepAStepHandlerReplaces() throws Exception {
        IkanosSpec spec = parse(mcpTool(PYTHON_STEP), "");

        assertDoesNotThrow(() -> Capability.builder().spec(spec).telemetry(false)
                .stepHandler("score", context -> null).build(),
                "a step a Java handler replaces never runs a script, so it needs no runtime");
    }

    @Test
    void buildShouldAcceptAScriptStepWithoutAName() throws Exception {
        IkanosSpec spec = parse(mcpTool(PYTHON_STEP.replace("python", "javascript")), "");
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        // Only the YAML reader names a step after its key: a step built in Java may have none
        mcp.getTools().get("score-order").getSteps().get("score").setName(null);

        assertDoesNotThrow(() -> Capability.builder().spec(spec).telemetry(false).build(),
                "a nameless step must not break the handler lookup of the load-time check");
    }

    @Test
    void loadShouldRefuseAnAggregateFlowScriptStepWhoseRuntimeIsMissing() {
        String exposes = """
                  - type: mcp
                    port: 13107
                    namespace: scoring-tools
                    description: Scores orders
                    tools:
                      score-order:
                        description: Score one order
                        ref: scoring.score-order
                """;
        String aggregates = """
                  aggregates:
                  - namespace: scoring
                    flows:
                      score-order:
                        description: Score one order
                        steps:
                %s
                """.formatted(indent(PYTHON_STEP, 2));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(exposes, "", aggregates));

        assertEquals(MISSING_PYTHON, ex.getMessage());
    }

    @Test
    void loadShouldRefuseAnMcpResourceScriptStepWhoseRuntimeIsMissing() {
        String exposes = """
                  - type: mcp
                    port: 13108
                    namespace: scoring
                    description: Scores orders
                    resources:
                      scores:
                        uri: data://scores
                        description: The scores
                        mimeType: application/json
                        steps:
                %s
                """.formatted(indent(PYTHON_STEP, 2));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(exposes, ""));

        assertEquals(MISSING_PYTHON, ex.getMessage());
    }

    @Test
    void loadShouldRefuseAnMcpPromptScriptStepWhoseRuntimeIsMissing() {
        String exposes = """
                  - type: mcp
                    port: 13110
                    namespace: scoring
                    description: Scores orders
                    prompts:
                      score-summary:
                        description: Summarize the score
                        steps:
                %s
                        template:
                          - role: user
                            content: "Score: {{score}}"
                """.formatted(indent(PYTHON_STEP, 2));

        IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> load(exposes, ""));

        assertEquals(MISSING_PYTHON, ex.getMessage());
    }

    private static Capability load(String exposes, String control) throws Exception {
        return load(exposes, control, "");
    }

    private static Capability load(String exposes, String control, String aggregates)
            throws Exception {
        return new Capability(parse(exposes, control, aggregates));
    }

    private static IkanosSpec parse(String exposes, String control) throws Exception {
        return parse(exposes, control, "");
    }

    private static IkanosSpec parse(String exposes, String control, String aggregates)
            throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                %s
                  exposes:
                %s%s
                """.formatted(IKANOS, aggregates.stripTrailing(), exposes, control);
        return IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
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
