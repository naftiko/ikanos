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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.ikanos.engine.util.FileLocations;
import io.ikanos.spec.exposes.mcp.McpPromptImageSpec;
import io.ikanos.spec.exposes.mcp.McpPromptMessageSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;

/**
 * Handles MCP {@code prompts/get} requests by rendering prompt templates.
 *
 * <p><b>Inline prompts</b> substitute {@code {{arg}}} placeholders in the declared message list.
 * Argument values are treated as literal text — nested {@code {{...}}} in values are NOT
 * re-interpolated (prevents prompt injection). A message renders as text, as an image (base64
 * data checked after substitution) or as an embedded resource, read through the adapter's
 * {@link ResourceReader} as {@code resources/read} would read it.</p>
 *
 * <p><b>File-based prompts</b> load the file at the {@code location} URI, substitute arguments,
 * and return the content as a single {@code user} role message.</p>
 */
public class PromptHandler {

    /**
     * Matches {{name}} placeholders: an argument name (letters, digits, underscores and hyphens,
     * so {@code {{ship-id}}} is filled in like {@code {{ship_id}}}, #1347), or the dotted path of
     * a value a step produced ({{step-name.field}}, see {@link PromptSteps}). The unescaped
     * Mustache forms {{{name}}} and {{&name}} are filled in like {{name}}, as wherever JMustache
     * renders (#1536): Ikanos never HTML-escapes a value, so the three forms give the same text.
     */
    private static final String NAME = "[a-zA-Z0-9_-]+(?:\\.[a-zA-Z0-9_-]+)*";

    private static final Pattern PLACEHOLDER = Pattern.compile(
            "\\{\\{(?:\\{(?<triple>" + NAME + ")\\}|&\\s*(?<amp>" + NAME + ")|(?<plain>" + NAME
                    + "))\\}\\}");

    private final Map<String, McpServerPromptSpec> promptSpecs;

    /** Reads the resources that prompt messages embed; {@code null} when none can be read. */
    private final ResourceReader resourceReader;

    /**
     * Reads a resource of the same MCP adapter, for a prompt message that embeds it.
     */
    @FunctionalInterface
    public interface ResourceReader {

        /**
         * Read the resource at {@code uri}.
         *
         * @throws IllegalArgumentException when the adapter serves no resource at {@code uri}
         * @throws Exception                when the read fails
         */
        List<ResourceHandler.ResourceContent> read(String uri) throws Exception;
    }

    public PromptHandler(Map<String, McpServerPromptSpec> prompts) {
        this(prompts, null);
    }

    public PromptHandler(Map<String, McpServerPromptSpec> prompts, ResourceReader resourceReader) {
        this.resourceReader = resourceReader;
        this.promptSpecs = new ConcurrentHashMap<>();
        if (prompts == null) {
            return;
        }
        for (McpServerPromptSpec prompt : prompts.values()) {
            if (prompt != null && prompt.getName() != null && !prompt.getName().isBlank()) {
                promptSpecs.put(prompt.getName(), prompt);
            }
        }
    }

    /**
     * A rendered prompt message returned by {@link #render(String, Map)}: text, an image, or an
     * embedded resource. Exactly one of {@code text}, {@code imageData} and {@code resource} is
     * set.
     */
    public static class RenderedMessage {
        public final String role;
        /** The text of a text message, or {@code null}. */
        public final String text;
        /** The base64 data of an image message, or {@code null}. */
        public final String imageData;
        /** The media type of an image message, or {@code null}. */
        public final String imageMimeType;
        /** The contents of an embedded-resource message, or {@code null}. */
        public final ResourceHandler.ResourceContent resource;

        public RenderedMessage(String role, String text) {
            this(role, text, null, null, null);
        }

        private RenderedMessage(String role, String text, String imageData, String imageMimeType,
                ResourceHandler.ResourceContent resource) {
            this.role = role;
            this.text = text;
            this.imageData = imageData;
            this.imageMimeType = imageMimeType;
            this.resource = resource;
        }

        /** An image message. */
        public static RenderedMessage image(String role, String data, String mimeType) {
            return new RenderedMessage(role, null, data, mimeType, null);
        }

        /** An embedded-resource message. */
        public static RenderedMessage resource(String role,
                ResourceHandler.ResourceContent resource) {
            return new RenderedMessage(role, null, null, null, resource);
        }

        public boolean isImage() {
            return imageData != null;
        }

        public boolean isResource() {
            return resource != null;
        }
    }

    /**
     * Render a prompt by name with the provided arguments.
     *
     * @param name      the prompt name
     * @param arguments key-value argument map (values are always treated as strings)
     * @return ordered list of rendered messages
     * @throws IllegalArgumentException  when the prompt is unknown, or when a rendered image is
     *                                   not valid base64
     * @throws EmbeddedResourceException when an embedded resource cannot be read (an unknown
     *                                   URI included), with the read's failure as its cause
     * @throws IOException               when a file-based prompt cannot be read
     */
    public List<RenderedMessage> render(String name, Map<String, Object> arguments)
            throws Exception {

        McpServerPromptSpec spec = promptSpecs.get(name);
        if (spec == null) {
            throw new IllegalArgumentException("Unknown prompt: " + name);
        }

        Map<String, String> args = toStringMap(arguments);

        if (spec.isFileBased()) {
            return renderFileBased(spec, args);
        } else {
            return renderInline(spec, args);
        }
    }

    /**
     * The URIs of the resources the messages of an inline prompt embed, with each {@code {{arg}}}
     * placeholder filled from the declared ones among {@code arguments}, as a {@code prompts/get}
     * fills it: a URI with a placeholder that names no argument the caller gave (a prompt step's
     * output, only known once the steps have run) is left out:
     * {@code McpServerAdapter#readEmbeddedResource} checks it when it reads it. Whether a URI is
     * left out depends on the template only, never on the values: an argument value that holds
     * what looks like a placeholder does not take the URI out of the check. Empty for an unknown
     * prompt, or one read from a file.
     */
    public List<String> embeddedUris(String name, Map<String, Object> arguments) {
        McpServerPromptSpec spec = find(name);
        if (spec == null || spec.isFileBased()) {
            return List.of();
        }
        // Only the arguments the prompt declares fill a placeholder (PromptSteps.declaredArguments)
        Map<String, String> args = toStringMap(
                PromptSteps.declaredArguments(spec, arguments));
        List<String> uris = new ArrayList<>();
        for (McpPromptMessageSpec msg : spec.getTemplate()) {
            // A placeholder that no argument fills is a step's output: known once the steps
            // have run. Decided from the template, so a value cannot hide its URI
            if (msg.hasResource() && PLACEHOLDER.matcher(msg.getResource()).results()
                    .allMatch(placeholder -> args.containsKey(placeholderName(placeholder)))) {
                uris.add(substitute(msg.getResource(), args));
            }
        }
        return uris;
    }

    /**
     * @return the prompt named {@code name}, or {@code null} when there is none
     */
    public McpServerPromptSpec find(String name) {
        return name != null ? promptSpecs.get(name) : null;
    }

    /**
     * Return all prompt specs (for {@code prompts/list}).
     */
    public List<McpServerPromptSpec> listAll() {
        return new ArrayList<>(promptSpecs.values());
    }

    // ── Inline rendering ─────────────────────────────────────────────────────────────────────────

    private List<RenderedMessage> renderInline(McpServerPromptSpec spec,
            Map<String, String> args) throws Exception {
        List<RenderedMessage> messages = new ArrayList<>();
        for (McpPromptMessageSpec msg : spec.getTemplate()) {
            if (msg.hasImage()) {
                messages.add(renderImage(spec.getName(), msg.getRole(), msg.getImage(), args));
            } else if (msg.hasResource()) {
                messages.addAll(renderResource(spec.getName(), msg.getRole(),
                        substitute(msg.getResource(), args)));
            } else {
                messages.add(new RenderedMessage(msg.getRole(), substitute(msg.getContent(), args)));
            }
        }
        return messages;
    }

    /**
     * Render an image message. The data is checked once substituted, since an argument may carry
     * it: MCP requires base64, and a client must not receive anything else as image data.
     */
    static RenderedMessage renderImage(String promptName, String role, McpPromptImageSpec image,
            Map<String, String> args) {
        String data = substitute(image.getData(), args).replaceAll("\\s", "");
        if (data.isEmpty() || !isBase64(data)) {
            throw new IllegalArgumentException(
                    "Image data of prompt '" + promptName + "' is not valid base64");
        }
        return RenderedMessage.image(role, data, image.getMimeType());
    }

    /**
     * Render an embedded-resource message: one message per content item the read returns (a
     * read returns one).
     */
    List<RenderedMessage> renderResource(String promptName, String role, String uri)
            throws Exception {
        if (resourceReader == null) {
            throw new IllegalArgumentException("Prompt '" + promptName
                    + "' embeds resource '" + uri + "', but this adapter serves no resources");
        }
        List<ResourceHandler.ResourceContent> contents;
        try {
            contents = resourceReader.read(uri);
        } catch (Exception e) {
            throw new EmbeddedResourceException(promptName, uri, e);
        }
        List<RenderedMessage> messages = new ArrayList<>();
        for (ResourceHandler.ResourceContent content : contents) {
            messages.add(RenderedMessage.resource(role, content));
        }
        return messages;
    }

    /**
     * The read of a resource a prompt message embeds failed. It carries the URI that was read,
     * so {@code prompts/get} reports the failure as {@code resources/read} reports a failed read
     * of that URI.
     */
    public static class EmbeddedResourceException extends Exception {

        private static final long serialVersionUID = 1L;

        private final String uri;

        public EmbeddedResourceException(String promptName, String uri, Throwable cause) {
            super("Prompt '" + promptName + "' could not embed resource '" + uri + "'", cause);
            this.uri = uri;
        }

        /** The URI of the embedded resource whose read failed. */
        public String getUri() {
            return uri;
        }
    }

    static boolean isBase64(String data) {
        // Padded base64 only: some clients decode strictly, and Polychro checks the same
        if (data.length() % 4 != 0) {
            return false;
        }
        try {
            Base64.getDecoder().decode(data);
            return true;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    // ── File-based rendering ─────────────────────────────────────────────────────────────────────

    private List<RenderedMessage> renderFileBased(McpServerPromptSpec spec,
            Map<String, String> args) throws IOException {
        // An absolute file:/// URI, or file:///./<path> relative to the working directory
        Path file = FileLocations.toPath(spec.getLocation());
        if (!Files.isRegularFile(file)) {
            throw new IOException(
                    "Prompt file not found for '" + spec.getName() + "': " + spec.getLocation());
        }
        String content = Files.readString(file, StandardCharsets.UTF_8);
        String rendered = substitute(content, args);
        return List.of(new RenderedMessage("user", rendered));
    }

    // ── Argument substitution ────────────────────────────────────────────────────────────────────

    /**
     * Replace all {@code {{argName}}} occurrences in {@code template}, and their unescaped forms
     * {@code {{{argName}}}} and {@code {{&argName}}}, with the corresponding value from
     * {@code args}. Unrecognised placeholders are left as-is. The template is read in one pass and
     * each value is inserted as literal text, so any {@code {{...}}} sequences a value contains
     * are NOT treated as additional placeholders (prevents prompt injection).
     */
    public static String substitute(String template, Map<String, String> args) {
        if (template == null) {
            return "";
        }
        Matcher m = PLACEHOLDER.matcher(template);
        StringBuilder sb = new StringBuilder();
        while (m.find()) {
            String argName = placeholderName(m);
            String value = args.getOrDefault(argName, m.group(0)); // leave placeholder if missing
            // Escape literal backslashes and dollar signs for Matcher.appendReplacement
            m.appendReplacement(sb, Matcher.quoteReplacement(value));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    /** @return the argument name or step path of a {@link #PLACEHOLDER} match, in any form */
    private static String placeholderName(MatchResult placeholder) {
        if (placeholder.group("triple") != null) {
            return placeholder.group("triple");
        }
        return placeholder.group("amp") != null ? placeholder.group("amp")
                : placeholder.group("plain");
    }

    private static Map<String, String> toStringMap(Map<String, Object> arguments) {
        Map<String, String> result = new ConcurrentHashMap<>();
        if (arguments != null) {
            for (Map.Entry<String, Object> entry : arguments.entrySet()) {
                if (entry.getValue() != null) {
                    result.put(entry.getKey(), String.valueOf(entry.getValue()));
                }
            }
        }
        return result;
    }
}
