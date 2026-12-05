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
 * A single message in an inline MCP prompt template.
 *
 * <p>The {@code role} must be {@code "user"} or {@code "assistant"}. A message carries exactly one
 * kind of content, which becomes the MCP content block of the rendered message:</p>
 * <ul>
 *   <li>{@code content}: text ({@code TextContent});</li>
 *   <li>{@code image}: base64 image data and its media type ({@code ImageContent});</li>
 *   <li>{@code resource}: the URI of a resource the same MCP adapter serves, embedded with its
 *       contents ({@code EmbeddedResource}).</li>
 * </ul>
 * <p>Each may contain {@code {{arg}}} placeholders that are substituted when the prompt is
 * rendered via {@code prompts/get}.</p>
 */
public class McpPromptMessageSpec {

    private volatile String role;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String content;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile McpPromptImageSpec image;

    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String resource;

    public McpPromptMessageSpec() {}

    public McpPromptMessageSpec(String role, String content) {
        this.role = role;
        this.content = content;
    }

    public String getRole() {
        return role;
    }

    public void setRole(String role) {
        this.role = role;
    }

    public String getContent() {
        return content;
    }

    public void setContent(String content) {
        this.content = content;
    }

    public McpPromptImageSpec getImage() {
        return image;
    }

    public void setImage(McpPromptImageSpec image) {
        this.image = image;
    }

    public String getResource() {
        return resource;
    }

    public void setResource(String resource) {
        this.resource = resource;
    }

    /**
     * Whether this message carries an image rather than text. Not named {@code isImage}: Jackson
     * would take it for the accessor of {@code image}.
     */
    public boolean hasImage() {
        return image != null;
    }

    /** Whether this message embeds a resource rather than text. */
    public boolean hasResource() {
        return resource != null;
    }
}
