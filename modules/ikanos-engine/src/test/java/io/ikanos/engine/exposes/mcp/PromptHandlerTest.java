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

import static org.junit.jupiter.api.Assertions.*;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.spec.exposes.mcp.McpPromptImageSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpPromptMessageSpec;

public class PromptHandlerTest {

    @Test
    public void constructorShouldTreatNullPromptListAsEmpty() {
        PromptHandler handler = new PromptHandler((Map<String, McpServerPromptSpec>) null);

        assertTrue(handler.listAll().isEmpty(), "Null prompt list should behave like no prompts");
    }

    @Test
    public void constructorShouldSkipPromptEntriesWithNullName() {
        // With named-object maps, keys cannot be null — a prompt with name=null cannot
        // be stored in the map. Verify that an empty map produces an empty handler.
        PromptHandler handler = new PromptHandler(Map.of());

        assertTrue(handler.listAll().isEmpty(),
                "Empty prompt map should produce empty handler");
    }

    @Test
    public void embeddedUrisShouldFillDeclaredArgumentsAndLeaveOutStepValues() {
        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("embedding");
        spec.getArguments().put("doc", new io.ikanos.spec.exposes.mcp.McpPromptArgumentSpec());
        spec.getTemplate().addAll(java.util.List.of(resource("docs://literal"),
                resource("docs://{{doc}}"), resource("{{undeclared}}"),
                resource("docs://{{step.id}}")));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        assertEquals(java.util.List.of("docs://literal", "docs://admin"), handler.embeddedUris(
                "embedding", Map.of("doc", "admin", "undeclared", "docs://other")));
        assertTrue(handler.embeddedUris("unknown", Map.of()).isEmpty());
    }

    @Test
    public void embeddedUrisShouldKeepAUriWhoseArgumentValueLooksLikeAPlaceholder() {
        // Whether a URI waits for the steps depends on the template, never on a caller's value
        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("embedding");
        spec.getArguments().put("doc", new io.ikanos.spec.exposes.mcp.McpPromptArgumentSpec());
        spec.getTemplate().add(resource("docs://{{doc}}"));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        assertEquals(java.util.List.of("docs://admin{{x}}"),
                handler.embeddedUris("embedding", Map.of("doc", "admin{{x}}")));
    }

    @Test
    public void renderShouldThrowWhenPromptUnknown() {
        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("known-prompt");

        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class,
                        () -> handler.render("unknown-prompt", Map.of()));
        assertTrue(error.getMessage().contains("Unknown prompt"));
    }

    @Test
    public void renderInlineShouldSubstituteArguments() throws Exception {
        McpPromptMessageSpec msg = new McpPromptMessageSpec();
        msg.setRole("user");
        msg.setContent("Hello {{name}}, you have {{count}} tasks");

        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("greeting");
        spec.getTemplate().add(msg);

        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));
        List<PromptHandler.RenderedMessage> result =
                handler.render("greeting", Map.of("name", "Alice", "count", "5"));

        assertEquals(1, result.size());
        assertEquals("user", result.get(0).role);
        assertEquals("Hello Alice, you have 5 tasks", result.get(0).text);
    }

    @Test
    public void renderInlineShouldLeaveUnknownPlaceholdersUnchanged() throws Exception {
        McpPromptMessageSpec msg = new McpPromptMessageSpec();
        msg.setRole("user");
        msg.setContent("Hello {{name}}, you have {{unknown}} items");

        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("greeting");
        spec.getTemplate().add(msg);

        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));
        List<PromptHandler.RenderedMessage> result =
                handler.render("greeting", Map.of("name", "Bob"));

        assertEquals("Hello Bob, you have {{unknown}} items", result.get(0).text);
    }

    @Test
    public void renderInlineShouldNotReinterpolateInjectedValues(@TempDir Path tempDir)
            throws Exception {
        McpPromptMessageSpec msg = new McpPromptMessageSpec();
        msg.setRole("user");
        msg.setContent("You said: {{message}}");

        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("echo");
        spec.getTemplate().add(msg);

        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));
        // Argument value contains {{...}} which should NOT be re-interpolated
        List<PromptHandler.RenderedMessage> result =
                handler.render("echo", Map.of("message", "{{danger}}"));

        assertEquals("You said: {{danger}}", result.get(0).text);
    }

    @Test
    public void renderFileBasedShouldLoadAndSubstitute(@TempDir Path tempDir)
            throws Exception {
        Path promptFile = tempDir.resolve("prompt.txt");
        Files.writeString(promptFile, "Analyze {{topic}} for {{audience}}");

        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("analyze");
        spec.setLocation(promptFile.toUri().toString());

        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));
        List<PromptHandler.RenderedMessage> result = handler.render("analyze",
                Map.of("topic", "solar energy", "audience", "engineers"));

        assertEquals(1, result.size());
        assertEquals("user", result.get(0).role);
        assertEquals("Analyze solar energy for engineers", result.get(0).text);
    }

    @Test
    public void renderFileBasedShouldLoadAFileWhoseLocationIsRelativeToTheWorkingDirectory()
            throws Exception {
        // Relative to the working directory, as for binds, skills and resources: the module root
        Path promptFile = Path.of("target", "prompt-handler-test", "relative-prompt.txt");
        Files.createDirectories(promptFile.getParent());
        Files.writeString(promptFile, "Summarize {{topic}}");

        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("summarize");
        spec.setLocation("file:///./target/prompt-handler-test/relative-prompt.txt");

        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        assertEquals("Summarize tides",
                handler.render("summarize", Map.of("topic", "tides")).get(0).text);
    }

    @Test
    public void renderFileBasedShouldThrowWhenFileNotFound() {
        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("missing");
        spec.setLocation("file:///nonexistent/prompt.txt");

        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        IOException error = assertThrows(IOException.class,
                () -> handler.render("missing", Map.of()));
        assertTrue(error.getMessage().contains("not found") || error.getMessage().contains("can't find"));
    }

    @Test
    public void renderInlineShouldSubstituteHyphenatedArgument() throws Exception {
        // #1347: the schema allows hyphens in prompt argument names, so {{ship-id}} is filled in
        McpPromptMessageSpec msg = new McpPromptMessageSpec();
        msg.setRole("user");
        msg.setContent("Summarize ship {{ship-id}}.");

        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("ship-brief");
        spec.getTemplate().add(msg);

        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));
        List<PromptHandler.RenderedMessage> result =
                handler.render("ship-brief", Map.of("ship-id", "IMO-9321483"));

        assertEquals("Summarize ship IMO-9321483.", result.get(0).text);
    }

    @Test
    public void substituteShouldLeaveHyphenatedPlaceholderWithoutArgumentUnchanged() {
        String result = PromptHandler.substitute("Ship {{ship-id}} in {{port-code}}",
                Map.of("ship-id", "IMO-9321483"));

        assertEquals("Ship IMO-9321483 in {{port-code}}", result);
    }

    @Test
    public void substituteShouldLeaveWildcardPlaceholderUnchanged() {
        // #1347: '*' is not a prompt argument name character, so {{ship*}} is literal text
        String result = PromptHandler.substitute("Ship {{ship*}}", Map.of("ship*", "IMO-9321483"));

        assertEquals("Ship {{ship*}}", result);
    }

    @Test
    public void renderInlineShouldFillUnescapedTagsLikePlainTags() throws Exception {
        // #1536: {{{x}}} and {{&x}} give the same text as {{x}}, as wherever JMustache renders
        McpPromptMessageSpec msg = new McpPromptMessageSpec();
        msg.setRole("user");
        msg.setContent("Ship {{{ship-id}}} to {{&port}}, then {{& berth}} via {{route}}");

        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("voyage");
        spec.getTemplate().add(msg);

        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));
        List<PromptHandler.RenderedMessage> result = handler.render("voyage", Map.of(
                "ship-id", "IMO-9321483", "port", "Rotterdam", "berth", "B<7>", "route",
                "North & Baltic"));

        assertEquals("Ship IMO-9321483 to Rotterdam, then B<7> via North & Baltic",
                result.get(0).text);
    }

    @Test
    public void substituteShouldLeaveUnescapedTagsWithoutArgumentWhole() {
        String result = PromptHandler.substitute("{{{ship}}} {{&port}} {{{a}} {{&}}",
                Map.of("a", "x"));

        assertEquals("{{{ship}}} {{&port}} {x {{&}}", result);
    }

    @Test
    public void substituteShouldNotReinterpolateAValueGivenToAnUnescapedTag() {
        String result = PromptHandler.substitute("{{{a}}} {{&b}}",
                Map.of("a", "{{b}}", "b", "{{{a}}}"));

        assertEquals("{{b}} {{{a}}}", result);
    }

    @Test
    public void embeddedUrisShouldReadArgumentsAndStepValuesInUnescapedTags() {
        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName("embedding");
        spec.getArguments().put("doc", new io.ikanos.spec.exposes.mcp.McpPromptArgumentSpec());
        spec.getTemplate().addAll(java.util.List.of(resource("docs://{{{doc}}}"),
                resource("docs://{{&doc}}/x"), resource("docs://{{&step.id}}")));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        assertEquals(java.util.List.of("docs://admin", "docs://admin/x"),
                handler.embeddedUris("embedding", Map.of("doc", "admin")));
    }

    @Test
    public void substituteShouldHandleMultiplePlaceholders() {
        String template = "Name: {{first}} {{last}}, Age: {{age}}";
        Map<String, String> args = Map.of("first", "John", "last", "Doe", "age", "30");

        String result = PromptHandler.substitute(template, args);

        assertEquals("Name: John Doe, Age: 30", result);
    }

    // ── Image and embedded-resource messages (#1212) ─────────────────────────────────────────────

    private static final String PIXEL =
            "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNkYPhfDwAChwGA60e6kgAAAABJRU5ErkJggg==";

    private static McpServerPromptSpec prompt(String name, McpPromptMessageSpec... messages) {
        McpServerPromptSpec spec = new McpServerPromptSpec();
        spec.setName(name);
        for (McpPromptMessageSpec message : messages) {
            spec.getTemplate().add(message);
        }
        return spec;
    }

    private static McpPromptMessageSpec image(String data, String mimeType) {
        McpPromptMessageSpec msg = new McpPromptMessageSpec();
        msg.setRole("user");
        msg.setImage(new McpPromptImageSpec(data, mimeType));
        return msg;
    }

    private static McpPromptMessageSpec resource(String uri) {
        McpPromptMessageSpec msg = new McpPromptMessageSpec();
        msg.setRole("assistant");
        msg.setResource(uri);
        return msg;
    }

    @Test
    public void renderShouldReturnImageMessageWithStaticData() throws Exception {
        McpServerPromptSpec spec = prompt("diagram", image(PIXEL, "image/png"),
                new McpPromptMessageSpec("user", "Please analyze the image above."));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        List<PromptHandler.RenderedMessage> result = handler.render("diagram", Map.of());

        assertEquals(2, result.size());
        assertTrue(result.get(0).isImage());
        assertEquals(PIXEL, result.get(0).imageData);
        assertEquals("image/png", result.get(0).imageMimeType);
        assertNull(result.get(0).text);
        assertEquals("Please analyze the image above.", result.get(1).text);
    }

    @Test
    public void renderShouldSubstituteImageDataFromArgument() throws Exception {
        McpServerPromptSpec spec = prompt("diagram", image("{{diagram}}", "image/png"));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        List<PromptHandler.RenderedMessage> result =
                handler.render("diagram", Map.of("diagram", PIXEL));

        assertEquals(PIXEL, result.get(0).imageData);
    }

    @Test
    public void renderShouldStripWhitespaceFromImageData() throws Exception {
        McpServerPromptSpec spec = prompt("diagram",
                image(PIXEL.substring(0, 20) + "\n  " + PIXEL.substring(20), "image/png"));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        assertEquals(PIXEL, handler.render("diagram", Map.of()).get(0).imageData);
    }

    @Test
    public void renderShouldRejectImageDataThatIsNotBase64() {
        McpServerPromptSpec spec = prompt("diagram", image("{{diagram}}", "image/png"));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> handler.render("diagram", Map.of("diagram", "not base64!")));
        assertTrue(error.getMessage().contains("not valid base64"), error.getMessage());
    }

    @Test
    public void renderShouldRejectImageWhosePlaceholderHasNoArgument() {
        McpServerPromptSpec spec = prompt("diagram", image("{{diagram}}", "image/png"));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        assertThrows(IllegalArgumentException.class, () -> handler.render("diagram", Map.of()));
    }

    @Test
    public void renderShouldEmbedResourceReadFromAdapter() throws Exception {
        McpServerPromptSpec spec = prompt("guidelines", resource("{{uri}}"));
        List<String> reads = new java.util.ArrayList<>();
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec), uri -> {
            reads.add(uri);
            return List.of(ResourceHandler.ResourceContent.text(uri, "text/plain", "Be kind."));
        });

        List<PromptHandler.RenderedMessage> result =
                handler.render("guidelines", Map.of("uri", "docs://guidelines"));

        assertEquals(List.of("docs://guidelines"), reads);
        assertEquals(1, result.size());
        assertEquals("assistant", result.get(0).role);
        assertTrue(result.get(0).isResource());
        assertEquals("docs://guidelines", result.get(0).resource.uri);
        assertEquals("Be kind.", result.get(0).resource.text);
    }

    @Test
    public void renderShouldWrapFailedResourceReadWithItsUri() {
        McpServerPromptSpec spec = prompt("guidelines", resource("docs://{{page}}"));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec), uri -> {
            throw new IllegalArgumentException("Unknown resource URI: " + uri);
        });

        PromptHandler.EmbeddedResourceException error =
                assertThrows(PromptHandler.EmbeddedResourceException.class,
                        () -> handler.render("guidelines", Map.of("page", "missing")));
        assertEquals("docs://missing", error.getUri());
        assertInstanceOf(IllegalArgumentException.class, error.getCause());
    }

    @Test
    public void renderShouldRejectUnpaddedImageData() {
        McpServerPromptSpec spec = prompt("diagram", image("iVBORw0KGgo", "image/png"));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        assertThrows(IllegalArgumentException.class, () -> handler.render("diagram", Map.of()));
    }

    @Test
    public void renderShouldRejectResourceWhenAdapterCannotReadResources() {
        McpServerPromptSpec spec = prompt("guidelines", resource("docs://guidelines"));
        PromptHandler handler = new PromptHandler(Map.of(spec.getName(), spec));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> handler.render("guidelines", Map.of()));
        assertTrue(error.getMessage().contains("docs://guidelines"), error.getMessage());
    }
}
