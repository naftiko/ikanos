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
package io.ikanos.engine.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.scripting.OperationStepScriptSpec;
import tools.jackson.databind.JsonNode;

/**
 * A script step runs with the engine defaults when no control adapter declares
 * {@code management.scripting} (#1148).
 */
class OperationStepExecutorScriptDefaultsTest {

    private static String scriptsLocationUri;

    @BeforeAll
    static void locateScripts() {
        scriptsLocationUri = new File("src/test/resources/scripts").toURI().toString();
        if (!scriptsLocationUri.startsWith("file:///")) {
            scriptsLocationUri = scriptsLocationUri.replace("file:/", "file:///");
        }
    }

    private static Capability capabilityWithoutControlPort() {
        Capability capability = Capability.builder()
                .loadFromClasspath("/embedding/embedding-capability.yaml")
                .build();
        assertNull(capability.getScriptingSpec(),
                "the fixture must not declare management.scripting");
        return capability;
    }

    @Test
    void scriptStepShouldRunWhenNoControlPortDeclaresScripting() {
        OperationStepExecutor executor = new OperationStepExecutor(capabilityWithoutControlPort());
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri, "simple-transform.js");

        OperationStepExecutor.StepExecutionResult result =
                executor.executeSteps(Map.of(step.getName(), step), new HashMap<>());

        JsonNode output = result.stepContext.getStepOutput("transform");
        assertNotNull(output);
        assertEquals("hello", output.get("greeting").asString());
        assertEquals(42, output.get("count").asInt());
    }

    @Test
    void scriptStepShouldRunWhenExecutorHasNoCapability() {
        OperationStepExecutor executor = new OperationStepExecutor(null);
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "transform", "javascript", scriptsLocationUri, "simple-transform.js");

        OperationStepExecutor.StepExecutionResult result =
                executor.executeSteps(Map.of(step.getName(), step), new HashMap<>());

        assertEquals("hello", result.stepContext.getStepOutput("transform")
                .get("greeting").asString());
    }

    @Test
    void scriptStepShouldApplyTheDefaultStatementLimitWhenNoControlPortDeclaresScripting() {
        OperationStepExecutor executor = new OperationStepExecutor(capabilityWithoutControlPort());
        OperationStepScriptSpec step = new OperationStepScriptSpec(
                "loop", "javascript", scriptsLocationUri, "infinite-loop.js");

        RuntimeException error = assertThrows(RuntimeException.class,
                () -> executor.executeSteps(Map.of(step.getName(), step), new HashMap<>()));

        assertTrue(messages(error).contains("exceeded the statement limit (100000)"),
                "the step fails on the default statement limit: " + messages(error));
    }

    private static String messages(Throwable error) {
        StringBuilder messages = new StringBuilder();
        for (Throwable cause = error; cause != null; cause = cause.getCause()) {
            messages.append(cause.getMessage()).append(" | ");
            if (cause.getCause() == cause) {
                break;
            }
        }
        return messages.toString();
    }
}
