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
package io.ikanos.spec.exposes.mcp;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * One content block of an MCP tool result, declared in the tool's {@code content} list (#1214).
 *
 * <p>An item carries exactly one kind of content, which becomes one MCP content block of the
 * {@code tools/call} result, in the declared order:</p>
 * <ul>
 *   <li>{@code text}: text ({@code TextContent});</li>
 *   <li>{@code image}: base64 image data and its media type ({@code ImageContent}), the shape of
 *       a prompt message's {@code image};</li>
 *   <li>{@code audio}: base64 audio data and its media type ({@code AudioContent});</li>
 *   <li>{@code resource}: the URI of a resource the same MCP adapter serves, embedded with its
 *       contents ({@code EmbeddedResource}), as a prompt message's {@code resource}.</li>
 * </ul>
 * <p>Each may contain {@code {{name}}} placeholders, resolved against the tool's arguments and
 * the top-level properties of its JSON output.</p>
 */
public class McpToolContentSpec {

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String text;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile McpPromptImageSpec image;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile McpAudioSpec audio;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String resource;

    public McpToolContentSpec() {}

    public String getText() {
        return text;
    }

    public void setText(String text) {
        this.text = text;
    }

    public McpPromptImageSpec getImage() {
        return image;
    }

    public void setImage(McpPromptImageSpec image) {
        this.image = image;
    }

    public McpAudioSpec getAudio() {
        return audio;
    }

    public void setAudio(McpAudioSpec audio) {
        this.audio = audio;
    }

    public String getResource() {
        return resource;
    }

    public void setResource(String resource) {
        this.resource = resource;
    }

    /** A text item, which renders as a text block. */
    public static McpToolContentSpec text(String text) {
        McpToolContentSpec item = new McpToolContentSpec();
        item.setText(text);
        return item;
    }

    /** An image item, which renders as an image block. */
    public static McpToolContentSpec image(String data, String mimeType) {
        McpToolContentSpec item = new McpToolContentSpec();
        item.setImage(new McpPromptImageSpec(data, mimeType));
        return item;
    }

    /** An audio item, which renders as an audio block. */
    public static McpToolContentSpec audio(String data, String mimeType) {
        McpToolContentSpec item = new McpToolContentSpec();
        item.setAudio(new McpAudioSpec(data, mimeType));
        return item;
    }

    /** An embedded-resource item, which renders as an embedded resource block. */
    public static McpToolContentSpec resource(String uri) {
        McpToolContentSpec item = new McpToolContentSpec();
        item.setResource(uri);
        return item;
    }
}
