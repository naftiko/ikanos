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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.mcp.McpToolContentSpec;
import io.modelcontextprotocol.spec.McpSchema;
import tools.jackson.databind.node.StringNode;

/**
 * Unit tests of a tool's declared {@code content} (#1214): the blocks that replace the default
 * text block of a tool result, rendered against the tool's arguments and JSON output.
 */
class ToolHandlerContentTest {

    private static final String PIXEL =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    private static final PromptHandler.ResourceReader READER = uri -> {
        if (uri.equals("test://report.json")) {
            return List.of(ResourceHandler.ResourceContent.text(uri, "application/json",
                    "{\"value\":123}"));
        }
        if (uri.equals("test://pixel.png")) {
            return List.of(ResourceHandler.ResourceContent.binary(uri, "image/png", PIXEL));
        }
        throw new IllegalArgumentException("Unknown resource: " + uri);
    };

    private static ToolHandler handler(McpToolContentSpec... content) {
        McpServerToolSpec tool = new McpServerToolSpec("report", null, "Build a report.");
        tool.setContent(List.of(content));
        return new ToolHandler(null, Map.of("report", tool), "reports", null, null, 1024, READER);
    }

    private static ToolHandler handlerWithInput(InputParameterSpec input,
            McpToolContentSpec... content) {
        McpServerToolSpec tool = new McpServerToolSpec("report", null, "Build a report.");
        tool.setInputParameters(Map.of(input.getName(), input));
        tool.setContent(List.of(content));
        return new ToolHandler(null, Map.of("report", tool), "reports", null, null, 1024, READER);
    }

    private static InputParameterSpec stringInput(String name, String defaultValue) {
        InputParameterSpec input = new InputParameterSpec();
        input.setName(name);
        input.setType("string");
        if (defaultValue != null) {
            input.setDefaultValue(StringNode.valueOf(defaultValue));
        }
        return input;
    }

    private static String text(McpSchema.CallToolResult result) {
        return ((McpSchema.TextContent) result.content().get(0)).text();
    }

    private static McpSchema.CallToolResult output(String json) {
        return ToolHandler.textResult(json, false);
    }

    @Test
    void withDeclaredContentShouldReturnBlocksInDeclaredOrder() {
        ToolHandler handler = handler(McpToolContentSpec.text("Summary"),
                McpToolContentSpec.image(PIXEL, "image/png"),
                McpToolContentSpec.audio("UklGRg==", "audio/wav"),
                McpToolContentSpec.resource("test://report.json"));

        List<McpSchema.Content> content =
                handler.withDeclaredContent("report", Map.of(), output("{}")).content();

        assertEquals(4, content.size());
        assertInstanceOf(McpSchema.TextContent.class, content.get(0));
        assertInstanceOf(McpSchema.ImageContent.class, content.get(1));
        assertInstanceOf(McpSchema.AudioContent.class, content.get(2));
        assertInstanceOf(McpSchema.EmbeddedResource.class, content.get(3));
    }

    @Test
    void withDeclaredContentShouldRenderOutputProperties() {
        ToolHandler handler = handler(McpToolContentSpec.text("{{summary}} for {{ship}}"));

        McpSchema.CallToolResult result = handler.withDeclaredContent("report",
                Map.of(), output("{\"summary\":\"Report\"}"));

        assertEquals("Report for ", ((McpSchema.TextContent) result.content().get(0)).text(),
                "A name neither the arguments nor the output carry renders empty");
    }

    @Test
    void withDeclaredContentShouldRenderDeclaredArgument() {
        ToolHandler handler = handlerWithInput(stringInput("ship", null),
                McpToolContentSpec.text("Report for {{ship}}"));

        McpSchema.CallToolResult result = handler.withDeclaredContent("report",
                Map.of("ship", "Northern Star"), output("{\"summary\":\"Report\"}"));

        assertEquals("Report for Northern Star", text(result));
    }

    @Test
    void withDeclaredContentShouldApplyInputDefault() {
        ToolHandler handler = handlerWithInput(stringInput("ship", "Unknown ship"),
                McpToolContentSpec.text("Report for {{ship}}"));

        McpSchema.CallToolResult result = handler.withDeclaredContent("report", Map.of(),
                output("{\"summary\":\"Report\"}"));

        assertEquals("Report for Unknown ship", text(result));
    }

    @Test
    void withDeclaredContentShouldNotReadUndeclaredArgument() {
        ToolHandler handler = handlerWithInput(stringInput("ship", null),
                McpToolContentSpec.text("{{ship}}|{{secret}}"));

        McpSchema.CallToolResult result = handler.withDeclaredContent("report",
                Map.of("ship", "Northern Star", "secret", "injected"),
                output("{\"summary\":\"Report\"}"));

        assertEquals("Northern Star|", text(result));
    }

    @Test
    void withDeclaredContentShouldPreferOutputPropertyOverArgumentOfSameName() {
        ToolHandler handler = handlerWithInput(stringInput("ship", null),
                McpToolContentSpec.text("Report for {{ship}}"));

        McpSchema.CallToolResult result = handler.withDeclaredContent("report",
                Map.of("ship", "IMO-1"), output("{\"ship\":\"Northern Star\"}"));

        assertEquals("Report for Northern Star", text(result));
    }

    @Test
    void withDeclaredContentShouldRenderNestedOutputPropertyAsImageData() {
        ToolHandler handler = handler(McpToolContentSpec.image("{{chart.base64}}", "image/png"));

        McpSchema.CallToolResult result = handler.withDeclaredContent("report", Map.of(),
                output("{\"chart\":{\"base64\":\"" + PIXEL + "\"}}"));

        McpSchema.ImageContent image = (McpSchema.ImageContent) result.content().get(0);
        assertEquals(PIXEL, image.data());
        assertEquals("image/png", image.mimeType());
    }

    @Test
    void withDeclaredContentShouldEmbedTextResourceRead() {
        ToolHandler handler = handler(McpToolContentSpec.resource("test://report.json"));

        McpSchema.EmbeddedResource embedded = (McpSchema.EmbeddedResource) handler
                .withDeclaredContent("report", Map.of(), output("{}")).content().get(0);

        McpSchema.TextResourceContents text =
                assertInstanceOf(McpSchema.TextResourceContents.class, embedded.resource());
        assertEquals("test://report.json", text.uri());
        assertEquals("application/json", text.mimeType());
        assertEquals("{\"value\":123}", text.text());
    }

    @Test
    void withDeclaredContentShouldEmbedBinaryResourceAsBlob() {
        ToolHandler handler = handler(McpToolContentSpec.resource("test://pixel.png"));

        McpSchema.EmbeddedResource embedded = (McpSchema.EmbeddedResource) handler
                .withDeclaredContent("report", Map.of(), output("{}")).content().get(0);

        McpSchema.BlobResourceContents blob =
                assertInstanceOf(McpSchema.BlobResourceContents.class, embedded.resource());
        assertEquals(PIXEL, blob.blob());
        assertEquals("image/png", blob.mimeType());
    }

    @Test
    void withDeclaredContentShouldReturnErrorResultWhenImageDataIsNotBase64() {
        ToolHandler handler = handler(McpToolContentSpec.text("Summary"),
                McpToolContentSpec.image("{{chart}}", "image/png"));

        McpSchema.CallToolResult result = handler.withDeclaredContent("report", Map.of(),
                output("{\"chart\":\"not an image!\"}"));

        assertTrue(result.isError());
        assertEquals(1, result.content().size(), "Never a partial result");
        assertTrue(((McpSchema.TextContent) result.content().get(0)).text()
                .contains("Image data of tool 'report' is not valid base64"));
    }

    @Test
    void withDeclaredContentShouldReturnErrorResultWhenAudioDataIsUnpadded() {
        ToolHandler handler = handler(McpToolContentSpec.audio("UklGRg", "audio/wav"));

        McpSchema.CallToolResult result =
                handler.withDeclaredContent("report", Map.of(), output("{}"));

        assertTrue(result.isError());
        assertTrue(((McpSchema.TextContent) result.content().get(0)).text()
                .contains("Audio data of tool 'report' is not valid base64"));
    }

    @Test
    void withDeclaredContentShouldReturnErrorResultForResourceTheAdapterDoesNotServe() {
        ToolHandler handler = handler(McpToolContentSpec.resource("test://{{name}}"));

        McpSchema.CallToolResult result = handler.withDeclaredContent("report", Map.of(),
                output("{\"name\":\"elsewhere\"}"));

        assertTrue(result.isError());
        assertTrue(((McpSchema.TextContent) result.content().get(0)).text()
                .contains("could not embed resource 'test://elsewhere'"));
    }

    @Test
    void withDeclaredContentShouldReturnErrorReferenceWhenResourceReadFails() {
        McpServerToolSpec tool = new McpServerToolSpec("report", null, "Build a report.");
        tool.setContent(List.of(McpToolContentSpec.resource("test://down")));
        ToolHandler handler = new ToolHandler(null, Map.of("report", tool), "reports", null, null,
                1024, uri -> {
                    throw new IllegalStateException("connection refused to 10.0.0.7");
                });

        McpSchema.CallToolResult result =
                handler.withDeclaredContent("report", Map.of(), output("{}"));

        assertTrue(result.isError());
        String text = ((McpSchema.TextContent) result.content().get(0)).text();
        assertTrue(text.contains("reference"), text);
        assertTrue(!text.contains("10.0.0.7"), "No internal detail: " + text);
    }

    @Test
    void withDeclaredContentShouldKeepStructuredContent() {
        ToolHandler handler = handler(McpToolContentSpec.text("{{summary}}"));
        McpSchema.CallToolResult mapped = new McpSchema.CallToolResult(
                List.of(ToolHandler.textContent("{\"summary\":\"Report\"}")), false,
                Map.of("summary", "Report"), null);

        McpSchema.CallToolResult result = handler.withDeclaredContent("report", Map.of(), mapped);

        assertEquals(Map.of("summary", "Report"), result.structuredContent());
        assertEquals("Report", ((McpSchema.TextContent) result.content().get(0)).text());
        // MCP: a tool that returns structured content also returns its JSON as a text block
        assertEquals(2, result.content().size());
        assertEquals("{\"summary\":\"Report\"}",
                ((McpSchema.TextContent) result.content().get(1)).text());
    }

    @Test
    void withDeclaredContentShouldNotAddTextBlockWithoutStructuredContent() {
        ToolHandler handler = handler(McpToolContentSpec.text("{{summary}}"));
        McpSchema.CallToolResult mapped = new McpSchema.CallToolResult(
                List.of(ToolHandler.textContent("{\"summary\":\"Report\"}")), false, null, null);

        McpSchema.CallToolResult result = handler.withDeclaredContent("report", Map.of(), mapped);

        assertEquals(1, result.content().size());
    }

    @Test
    void withDeclaredContentShouldLeaveErrorResultAsItIs() {
        ToolHandler handler = handler(McpToolContentSpec.text("Summary"));
        McpSchema.CallToolResult error = ToolHandler.textResult("Upstream failed", true);

        assertSame(error, handler.withDeclaredContent("report", Map.of(), error));
    }

    @Test
    void withDeclaredContentShouldLeaveBinaryResultAsItIs() {
        ToolHandler handler = handler(McpToolContentSpec.text("Summary"));
        McpSchema.CallToolResult binary = new McpSchema.CallToolResult(
                List.of(McpSchema.ImageContent.builder(PIXEL, "image/png").build()), false, null,
                null);

        assertSame(binary, handler.withDeclaredContent("report", Map.of(), binary));
    }

    @Test
    void withDeclaredContentShouldLeaveDownloadTargetAsItIs() {
        ToolHandler handler = handler(McpToolContentSpec.text("Summary"));
        McpSchema.CallToolResult download = new McpSchema.CallToolResult(
                List.of(ToolHandler.textContent("The file (application/pdf)")), false, null,
                Map.of("io.modelcontextprotocol/files", Map.of()));

        assertSame(download, handler.withDeclaredContent("report", Map.of(), download));
    }

    @Test
    void withDeclaredContentShouldLeaveToolWithoutContentAsItIs() {
        McpServerToolSpec tool = new McpServerToolSpec("plain", null, "Plain.");
        ToolHandler handler = new ToolHandler(null, Map.of("plain", tool));
        McpSchema.CallToolResult result = output("{\"a\":1}");

        assertSame(result, handler.withDeclaredContent("plain", Map.of(), result));
    }

    @Test
    void withDeclaredContentShouldRenderWithoutOutputWhenAnswerIsEmpty() {
        ToolHandler handler = handler(McpToolContentSpec.text("Done"));
        McpSchema.CallToolResult empty =
                new McpSchema.CallToolResult(List.of(), false, null, null);

        McpSchema.CallToolResult result = handler.withDeclaredContent("report", Map.of(), empty);

        assertEquals("Done", ((McpSchema.TextContent) result.content().get(0)).text());
        assertEquals(Boolean.FALSE, result.isError());
    }

    @Test
    void outputPropertiesShouldBeEmptyWhenOutputIsNotAJsonObject() {
        assertEquals(Map.of(), ToolHandler.outputProperties(
                List.of(ToolHandler.textContent("[1,2]"))));
        assertEquals(Map.of(), ToolHandler.outputProperties(
                List.of(ToolHandler.textContent("plain text"))));
    }
}
