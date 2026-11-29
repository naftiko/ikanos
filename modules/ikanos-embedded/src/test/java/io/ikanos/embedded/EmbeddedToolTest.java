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
package io.ikanos.embedded;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import io.ikanos.approval.ToolHints;
import io.modelcontextprotocol.spec.McpSchema;

class EmbeddedToolTest {

    private static final McpSchema.CallToolResult OK = new McpSchema.CallToolResult(
            List.of(new McpSchema.TextContent("done")), false, null, null);

    @AfterEach
    void clearInterrupt() {
        Thread.interrupted();
    }

    private static McpSchema.Tool tool(McpSchema.ToolAnnotations annotations) {
        return McpSchema.Tool.builder().name("list-ships").description("List ships")
                .annotations(annotations).build();
    }

    private static EmbeddedTool embedded(ToolInvoker invoker) {
        return new EmbeddedTool("fleet", tool(null), "fleet_list-ships", invoker);
    }

    @Test
    void callShouldInvokeTheEngineWithTheDeclaredNameNotTheExposedOne() {
        AtomicReference<String> called = new AtomicReference<>();
        embedded((name, arguments) -> {
            called.set(name);
            return OK;
        }).call(Map.of());

        assertEquals("list-ships", called.get());
    }

    @Test
    void callShouldPassEmptyArgumentsWhenGivenNone() {
        AtomicReference<Map<String, Object>> passed = new AtomicReference<>();
        embedded((name, arguments) -> {
            passed.set(arguments);
            return OK;
        }).call(null);

        assertEquals(Map.of(), passed.get());
    }

    @Test
    void callShouldReturnSuccessWithTheResultWhenTheToolSucceeds() {
        ToolOutcome outcome = embedded((name, arguments) -> OK).call(Map.of());

        assertSame(OK, assertInstanceOf(ToolOutcome.Success.class, outcome).result());
    }

    @Test
    void callShouldReturnVisibleErrorWhenTheResultIsAnError() {
        McpSchema.CallToolResult error = new McpSchema.CallToolResult(
                List.of(new McpSchema.TextContent("Ship registry unavailable")), true, null, null);

        ToolOutcome outcome = embedded((name, arguments) -> error).call(Map.of());

        assertSame(error, assertInstanceOf(ToolOutcome.VisibleError.class, outcome).result());
    }

    @Test
    void callShouldNameOnlyTheToolWhenTheEngineThrows() {
        ToolOutcome outcome = embedded((name, arguments) -> {
            throw new IllegalStateException("http://registry.internal.example/secret refused");
        }).call(Map.of());

        assertEquals("Tool 'list-ships' failed",
                assertInstanceOf(ToolOutcome.Failure.class, outcome).message());
    }

    @Test
    void callShouldReportFailureWhenTheEngineReturnsNoResult() {
        ToolOutcome outcome = embedded((name, arguments) -> null).call(Map.of());

        assertEquals("Tool 'list-ships' returned no result",
                assertInstanceOf(ToolOutcome.Failure.class, outcome).message());
    }

    @Test
    void callShouldRestoreTheInterruptFlagWhenInterrupted() {
        ToolOutcome outcome = embedded((name, arguments) -> {
            throw new InterruptedException();
        }).call(Map.of());

        assertInstanceOf(ToolOutcome.Failure.class, outcome);
        assertTrue(Thread.currentThread().isInterrupted());
    }

    @Test
    void hintsShouldBeNoneWhenTheToolHasNoAnnotations() {
        assertEquals(ToolHints.NONE, embedded((name, arguments) -> OK).hints());
    }

    @Test
    void hintsShouldCarryTheAuthoredReadOnlyAndDestructiveHints() {
        McpSchema.ToolAnnotations annotations =
                new McpSchema.ToolAnnotations(null, false, true, null, null, null);
        EmbeddedTool tool = new EmbeddedTool("fleet", tool(annotations), "decommission",
                (name, arguments) -> OK);

        assertEquals(new ToolHints(false, true), tool.hints());
    }

    @Test
    void accessorsShouldExposeNamespaceAndBothNames() {
        EmbeddedTool tool = embedded((name, arguments) -> OK);

        assertEquals("fleet", tool.namespace());
        assertEquals("list-ships", tool.name());
        assertEquals("fleet_list-ships", tool.exposedName());
        assertEquals("List ships", tool.mcpTool().description());
        assertEquals("EmbeddedTool[fleet_list-ships -> fleet/list-ships]", tool.toString());
    }

    @Test
    void constructorShouldRefuseABlankExposedName() {
        assertThrows(IllegalArgumentException.class,
                () -> new EmbeddedTool("fleet", tool(null), " ", (name, arguments) -> OK));
    }

    @Test
    void failureShouldNotCarryTheExceptionMessage() {
        ToolOutcome outcome = embedded((name, arguments) -> {
            throw new RuntimeException("secret");
        }).call(Map.of());

        assertFalse(((ToolOutcome.Failure) outcome).message().contains("secret"));
    }
}
