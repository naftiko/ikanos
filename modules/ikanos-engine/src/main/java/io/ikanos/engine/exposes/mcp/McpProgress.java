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

import io.ikanos.engine.exposes.mcp.handler.ToolsCallHandler;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The {@code notifications/progress} of a {@code tools/call} whose client passed a
 * {@code progressToken} in {@code params._meta} (#1213). Each transport sends them before the
 * call's response: stdio as lines, Streamable HTTP as events of an SSE response.
 */
final class McpProgress {

    static final String METHOD = "notifications/progress";

    private McpProgress() {
    }

    /**
     * The progress token of {@code request}, or {@code null} when it is no {@code tools/call}, has
     * no token, or has one that is neither a string nor an integer, as MCP requires.
     */
    static JsonNode tokenOf(JsonNode request) {
        if (request == null
                || !ToolsCallHandler.METHOD_NAME.equals(request.path("method").asString(""))) {
            return null;
        }
        JsonNode token = request.path("params").path("_meta").get("progressToken");
        return token != null && (token.isString() || token.isIntegralNumber()) ? token : null;
    }

    /** The notification of {@code progress} of {@code total}, with an optional message. */
    static ObjectNode notification(ObjectMapper mapper, JsonNode token, long progress, long total,
            String message) {
        ObjectNode notification = mapper.createObjectNode();
        notification.put("jsonrpc", "2.0");
        notification.put("method", METHOD);
        ObjectNode params = notification.putObject("params");
        params.set("progressToken", token);
        params.put("progress", progress);
        params.put("total", total);
        if (message != null) {
            params.put("message", message);
        }
        return notification;
    }

    /**
     * The notification of a progress relayed from an upstream: {@code progress}, of {@code total}
     * when it is known, which MCP lets be fractional. A whole value is written as an integer.
     */
    static ObjectNode relayed(ObjectMapper mapper, JsonNode token, double progress, Double total,
            String message) {
        ObjectNode notification = mapper.createObjectNode();
        notification.put("jsonrpc", "2.0");
        notification.put("method", METHOD);
        ObjectNode params = notification.putObject("params");
        params.set("progressToken", token);
        putNumber(params, "progress", progress);
        if (total != null) {
            putNumber(params, "total", total);
        }
        if (message != null) {
            params.put("message", message);
        }
        return notification;
    }

    private static void putNumber(ObjectNode node, String field, double value) {
        if (value == Math.rint(value) && Math.abs(value) < 1e15) {
            node.put(field, (long) value);
        } else {
            node.put(field, value);
        }
    }
}
