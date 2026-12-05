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

/**
 * No resource is served at the requested URI: no static, dynamic or template resource matches
 * it, the file under a resource's {@code location} is missing or outside it, or no served skill
 * publishes it. The MCP adapter answers with the SEP-2164 error: {@code -32602} (Invalid Params)
 * and {@code data: {"uri": "<requested uri>"}}.
 *
 * <p>It extends {@link IllegalArgumentException} so that code catching the earlier, untyped
 * failure keeps working.</p>
 */
public class ResourceNotFoundException extends IllegalArgumentException {

    private static final long serialVersionUID = 1L;

    private final String uri;

    /**
     * @param uri     the URI the caller asked for, as it asked for it
     * @param message the error message
     */
    public ResourceNotFoundException(String uri, String message) {
        super(message);
        this.uri = uri;
    }

    /** @return the URI the caller asked for. */
    public String getUri() {
        return uri;
    }
}
