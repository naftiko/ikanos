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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.modelcontextprotocol.spec.McpSchema;

/** The {@code errorWhen} of an MCP tool (#1546), on results built by hand and on mock tools. */
class ToolHandlerErrorWhenTest {

    private static McpServerToolSpec tool(String errorWhen) {
        McpServerToolSpec tool = new McpServerToolSpec();
        tool.setName("apply");
        tool.setErrorWhen(errorWhen);
        return tool;
    }

    private static ToolHandler handler(McpServerToolSpec tool) {
        return new ToolHandler(null, Map.of(tool.getName(), tool));
    }

    private static McpSchema.CallToolResult success(String text) {
        return new McpSchema.CallToolResult(List.of(ToolHandler.textContent(text)), false,
                Map.of("ok", false), null);
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    @Test
    void aToolWithoutErrorWhenShouldKeepItsResult() {
        McpServerToolSpec tool = tool(null);
        McpSchema.CallToolResult result = success("{\"ok\":false}");

        assertSame(result, handler(tool).applyErrorWhen(tool, result, () -> {
            throw new AssertionError("no variables without errorWhen");
        }));
    }

    @Test
    void aGuardThatHoldsShouldAnswerTheOutputAsAnErrorWithoutStructuredContent() {
        McpServerToolSpec tool = tool("output.ok == false");

        McpSchema.CallToolResult result = handler(tool).applyErrorWhen(tool,
                success("{\"ok\":false,\"errors\":[\"unknown sku\"]}"), Map::of);

        assertTrue(result.isError());
        assertNull(result.structuredContent());
        assertEquals("{\"ok\":false,\"errors\":[\"unknown sku\"]}", text(result));
    }

    @Test
    void aGuardThatDoesNotHoldShouldKeepTheResult() {
        McpServerToolSpec tool = tool("output.ok == false");
        McpSchema.CallToolResult result = success("{\"ok\":true}");

        assertSame(result, handler(tool).applyErrorWhen(tool, result, Map::of));
    }

    @Test
    void aFieldOfANullOutputShouldBeAbsent() {
        McpServerToolSpec tool = tool("output.ok == false");
        McpSchema.CallToolResult result = success("null");

        assertSame(result, handler(tool).applyErrorWhen(tool, result, Map::of));
    }

    @Test
    void noOutputShouldAnswerTheRefusalText() {
        McpServerToolSpec tool = tool("output == null");
        for (McpSchema.CallToolResult empty : List.of(success("null"), success(""),
                new McpSchema.CallToolResult(List.of(), false, null, null))) {
            McpSchema.CallToolResult result = handler(tool).applyErrorWhen(tool, empty, Map::of);

            assertTrue(result.isError());
            assertNull(result.structuredContent());
            assertEquals(ToolHandler.REFUSED_WITHOUT_OUTPUT, text(result));
        }
    }

    @Test
    void aTextThatIsNotJsonShouldBeReadAsAString() {
        McpServerToolSpec tool = tool("output.startsWith('REFUSED')");

        McpSchema.CallToolResult result = handler(tool).applyErrorWhen(tool,
                success("REFUSED: unknown sku"), Map::of);

        assertTrue(result.isError());
        assertEquals("REFUSED: unknown sku", text(result));
    }

    @Test
    void aTextWithTrailingWordsShouldBeReadAsAString() {
        for (String text : List.of("2 rows deleted", "false - account locked", "null pointer",
                "{\"ok\":false} trailing")) {
            McpServerToolSpec isText = tool("output == '" + text + "'");
            McpSchema.CallToolResult result =
                    handler(isText).applyErrorWhen(isText, success(text), Map::of);
            assertTrue(result.isError(), text);
            assertEquals(text, text(result), "the guard held on the text, not a guard error");
        }

        McpServerToolSpec noOutput = tool("output == null");
        McpSchema.CallToolResult nullPointer = success("null pointer");
        assertSame(nullPointer, handler(noOutput).applyErrorWhen(noOutput, nullPointer, Map::of));
    }

    @Test
    void theGuardShouldReadTheInputsAndOutputShouldWinOverOne() {
        McpServerToolSpec tool = tool("command == 'refuse' && output.ok == false");

        assertTrue(handler(tool).applyErrorWhen(tool, success("{\"ok\":false}"),
                () -> Map.of("command", "refuse")).isError());
        assertFalse(Boolean.TRUE.equals(handler(tool).applyErrorWhen(tool,
                success("{\"ok\":false}"), () -> Map.of("command", "ship")).isError()));

        McpServerToolSpec named = tool("output.ok == false");
        assertTrue(handler(named).applyErrorWhen(named, success("{\"ok\":false}"),
                () -> Map.of("output", Map.of("ok", true))).isError());
    }

    @Test
    void aBareNameShouldTestThatAValueIsPresent() {
        McpServerToolSpec tool = tool("output.refused");

        assertTrue(handler(tool).applyErrorWhen(tool, success("{\"refused\":\"stock\"}"),
                Map::of).isError());
        assertFalse(Boolean.TRUE.equals(handler(tool).applyErrorWhen(tool,
                success("{\"refused\":null}"), Map::of).isError()));
    }

    @Test
    void anErrorResultShouldNeverBeChecked() {
        McpServerToolSpec tool = tool("int(output) > 0");
        McpSchema.CallToolResult failed = ToolHandler.textResult("upstream error", true);

        assertSame(failed, handler(tool).applyErrorWhen(tool, failed, Map::of));
    }

    @Test
    void aBinaryResultShouldBeAnsweredAsIs() {
        McpServerToolSpec tool = tool("output == null");
        McpSchema.CallToolResult image = new McpSchema.CallToolResult(
                List.of(McpSchema.ImageContent.builder("AAAA", "image/png").build()), false,
                null, null);

        assertSame(image, handler(tool).applyErrorWhen(tool, image, Map::of));
    }

    @Test
    void aGuardThatFailsShouldAnswerAGenericErrorWithAReference() {
        McpServerToolSpec tool = tool("int(output.name) > 0");

        McpSchema.CallToolResult result = handler(tool).applyErrorWhen(tool,
                success("{\"name\":\"Ship\"}"), Map::of);

        assertTrue(result.isError());
        assertNull(result.structuredContent());
        assertTrue(text(result).startsWith(ToolHandler.ERROR_WHEN_FAILED + " (reference: "),
                text(result));
        assertFalse(text(result).contains("Ship"), text(result));
    }

    @Test
    void aMockToolShouldReadItsStaticOutput() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                      port: 0
                      namespace: rules-mcp
                      tools:
                        apply:
                          description: Refuses a command, statically
                          inputParameters:
                            command: { type: string, description: The command }
                          errorWhen: "output.status == 'refused' && command == 'refuse'"
                          outputParameters:
                            status: { type: string, value: refused }
                            command: { type: string, value: "{{command}}" }
                """.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class);
        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        ToolHandler handler = new ToolHandler(null, mcp.getTools());

        McpSchema.CallToolResult refused =
                handler.handleToolCall("apply", Map.of("command", "refuse"));
        assertTrue(refused.isError(), text(refused));
        assertTrue(text(refused).contains("\"status\":\"refused\""), text(refused));

        McpSchema.CallToolResult kept = handler.handleToolCall("apply", Map.of("command", "x"));
        assertFalse(Boolean.TRUE.equals(kept.isError()), text(kept));
    }
}
