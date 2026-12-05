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

/**
 * The audio of an MCP tool result content item, rendered as an MCP {@code AudioContent} block.
 *
 * <p>{@code data} is the base64-encoded audio and may contain {@code {{name}}} placeholders, so a
 * tool input or output can carry it. {@code mimeType} is its media type ({@code audio/wav}).</p>
 */
public class McpAudioSpec {

    private volatile String data;
    private volatile String mimeType;

    public McpAudioSpec() {}

    public McpAudioSpec(String data, String mimeType) {
        this.data = data;
        this.mimeType = mimeType;
    }

    public String getData() {
        return data;
    }

    public void setData(String data) {
        this.data = data;
    }

    public String getMimeType() {
        return mimeType;
    }

    public void setMimeType(String mimeType) {
        this.mimeType = mimeType;
    }
}
