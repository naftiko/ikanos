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
package io.ikanos.engine.consumes.mcp;

import java.util.Map;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * How a consumed MCP adapter reaches its upstream: one MCP request in, its {@code result} out. The
 * default is {@link McpStreamableHttpTransport}; with {@code -Dikanos.mcp.client=restlet} it is
 * {@link RestletUpstreamTransport}, on Restlet's {@code org.restlet.ext.mcp} client (#1256).
 */
public interface UpstreamTransport {

    /** The upstream's endpoint, as resolved when the adapter was built. */
    String getEndpoint();

    /**
     * Sends one MCP request and returns its {@code result}.
     *
     * @param method the MCP method, e.g. {@code tools/call}
     * @param name the value for {@code Mcp-Name}, or {@code null}
     * @param params the request params (a {@code _meta} object is added)
     * @param templates parameters for credential templates (already merged with bindings)
     * @param withCredential {@code false} to send the request with no authentication
     * @return the JSON-RPC {@code result}
     * @throws McpClientException on transport, HTTP or JSON-RPC failure
     */
    JsonNode call(String method, String name, ObjectNode params, Map<String, Object> templates,
            boolean withCredential);

    /** {@link #call(String, String, ObjectNode, Map, boolean)} with the credential. */
    default JsonNode call(String method, String name, ObjectNode params,
            Map<String, Object> templates) {
        return call(method, name, params, templates, true);
    }
}
