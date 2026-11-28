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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.io.File;
import java.nio.file.Files;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.ToolHandler;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.JsonNode;

/**
 * Regression test for #1148: an MCP tool whose script step runs in a capability with no control
 * adapter declaring {@code management.scripting} answers with the script's output, instead of
 * failing with a NullPointerException.
 */
class ScriptStepWithoutControlIntegrationTest {

    @Test
    void toolWithScriptStepShouldAnswerWhenNoControlAdapterDeclaresScripting() throws Exception {
        Capability capability = loadFixture();
        assertNull(capability.getScriptingSpec(),
                "the fixture must not declare management.scripting");
        McpServerSpec mcpSpec =
                (McpServerSpec) capability.getSpec().getCapability().getExposes().get(0);
        ToolHandler handler = new ToolHandler(capability, mcpSpec.getTools());

        McpSchema.CallToolResult result =
                handler.handleToolCall("estimate-arrival", Map.of("distance", 420, "speed", 14));

        assertFalse(result.isError(), "the tool call should succeed: " + result.content());
        String text = ((McpSchema.TextContent) result.content().get(0)).text();
        JsonNode output = IkanosMappers.lenientJson().readTree(text);
        assertEquals(30.0, output.path("hours").asDouble(), 0.0001);
    }

    private static Capability loadFixture() throws Exception {
        String scriptsLocation = new File("src/test/resources/scripts").toURI().toString();
        if (!scriptsLocation.startsWith("file:///")) {
            scriptsLocation = scriptsLocation.replace("file:/", "file:///");
        }
        String yaml = Files.readString(new File(
                "src/test/resources/mcp/mcp-script-step-without-control-capability.yaml")
                .toPath())
                .replace("file:///SCRIPTS_LOCATION", "\"" + scriptsLocation + "\"");
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        return new Capability(spec);
    }
}
