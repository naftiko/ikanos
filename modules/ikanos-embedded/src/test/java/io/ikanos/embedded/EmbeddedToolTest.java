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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.approval.ToolHints;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.core.type.TypeReference;

class EmbeddedToolTest {

    private static final McpSchema.CallToolResult OK = new McpSchema.CallToolResult(
            List.of(new McpSchema.TextContent("done")), false, null, null);

    private final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private final Logger toolLogger = Logger.getLogger(EmbeddedTool.class.getName());
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            logged.add(record);
        }

        @Override
        public void flush() {}

        @Override
        public void close() {}
    };

    @BeforeEach
    void captureLogs() {
        toolLogger.addHandler(capture);
    }

    @AfterEach
    void clearInterrupt() {
        toolLogger.removeHandler(capture);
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

    @ParameterizedTest
    @ValueSource(strings = {"{\"limit\":101}", "{\"limit\":\"10\"}", "{}", "{\"limit\":null}",
        "{\"limit\":10,\"order\":\"random\"}"})
    void callShouldRefuseArgumentsThatBreakTheInputSchemaWithoutRunningTheTool(String json) {
        List<Map<String, Object>> passed = new CopyOnWriteArrayList<>();

        ToolOutcome outcome = pagedTool(passed).call(arguments(json));

        McpSchema.CallToolResult result =
                assertInstanceOf(ToolOutcome.VisibleError.class, outcome).result();
        assertEquals(Boolean.TRUE, result.isError());
        McpSchema.TextContent text =
                assertInstanceOf(McpSchema.TextContent.class, result.content().get(0));
        assertTrue(text.text().startsWith("Invalid arguments"), text.text());
        assertEquals(List.of(), passed);
    }

    @Test
    void callShouldCheckMissingArgumentsToo() {
        List<Map<String, Object>> passed = new CopyOnWriteArrayList<>();

        assertInstanceOf(ToolOutcome.VisibleError.class, pagedTool(passed).call(null));
        assertEquals(List.of(), passed);
    }

    @Test
    void callShouldLeaveOutANullForAnOptionalInput() {
        List<Map<String, Object>> passed = new CopyOnWriteArrayList<>();

        ToolOutcome outcome =
                pagedTool(passed).call(arguments("{\"limit\":10,\"order\":null}"));

        assertInstanceOf(ToolOutcome.Success.class, outcome);
        assertEquals(List.of(Map.of("limit", 10)), passed);
    }

    /** A tool with a required bounded {@code limit} and an optional {@code order}. */
    private static EmbeddedTool pagedTool(List<Map<String, Object>> passed) {
        McpSchema.Tool tool = McpSchema.Tool.builder("list-ships", Map.of(
                "type", "object",
                "properties", Map.of(
                        "limit", Map.of("type", "integer", "minimum", 1, "maximum", 100),
                        "order", Map.of("type", "string", "enum", List.of("asc", "desc"))),
                "required", List.of("limit"))).build();
        return new EmbeddedTool("fleet", tool, "list-ships", (name, arguments) -> {
            passed.add(arguments);
            return OK;
        });
    }

    private static Map<String, Object> arguments(String json) {
        return IkanosMappers.json().readValue(json, new TypeReference<Map<String, Object>>() {});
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
    void callShouldLogTheFullExceptionWhenTheEngineThrows() {
        IllegalStateException cause =
                new IllegalStateException("http://registry.internal.example/secret refused");

        embedded((name, arguments) -> {
            throw cause;
        }).call(Map.of());

        assertEquals(1, logged.size(), logged.toString());
        LogRecord record = logged.get(0);
        assertEquals(Level.WARNING, record.getLevel());
        assertTrue(record.getMessage().contains("'list-ships'"), record.getMessage());
        assertSame(cause, record.getThrown());
    }

    @Test
    void callShouldReportFailureWhenTheEngineReturnsNoResult() {
        ToolOutcome outcome = embedded((name, arguments) -> null).call(Map.of());

        assertEquals("Tool 'list-ships' returned no result",
                assertInstanceOf(ToolOutcome.Failure.class, outcome).message());
        assertEquals(1, logged.size(), logged.toString());
        assertEquals(Level.WARNING, logged.get(0).getLevel());
        assertTrue(logged.get(0).getMessage().contains("returned no result"),
                logged.get(0).getMessage());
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
    void authorizationShouldBeNoneWhenNotGiven() {
        assertNull(embedded((name, arguments) -> OK).authorization());
    }

    @Test
    void constructorShouldRefuseABlankExposedName() {
        assertThrows(IllegalArgumentException.class,
                () -> new EmbeddedTool("fleet", tool(null), " ", (name, arguments) -> OK));
    }
}
