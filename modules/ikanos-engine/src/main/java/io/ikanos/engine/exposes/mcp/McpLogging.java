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

import java.util.function.Consumer;
import io.ikanos.engine.execution.ExecutionLog;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * MCP logging (#73): the {@code notifications/message} a request gets when it sets
 * {@code io.modelcontextprotocol/logLevel} in its {@code _meta}.
 *
 * <p>MCP 2026-07-28 is stateless: the {@code logging/setLevel} method is gone, and each request
 * that wants log messages names the lowest level it wants. A request without a level gets none,
 * as the specification requires. The messages go before the request's response, on its own
 * stream ({@link McpNotifications}): what they say is decided by {@link ExecutionLog}, which keeps
 * secrets out of them.</p>
 */
public final class McpLogging {

    /** The {@code _meta} key of the lowest level a request wants log messages of. */
    public static final String LOG_LEVEL_META_KEY = "io.modelcontextprotocol/logLevel";

    /** The method of a log message notification. */
    public static final String METHOD = "notifications/message";

    private McpLogging() {
    }

    /**
     * The lowest level of the log messages {@code request} asks for.
     *
     * @return the level, or {@code null} when the request sets none
     * @throws IllegalArgumentException when the request sets a value that is no MCP log level
     */
    public static ExecutionLog.Level levelOf(JsonNode request) {
        JsonNode value = request == null ? null
                : request.path("params").path("_meta").get(LOG_LEVEL_META_KEY);
        if (value == null || value.isNull()) {
            return null;
        }
        ExecutionLog.Level level = value.isString() ? ExecutionLog.Level.parse(value.asString())
                : null;
        if (level == null) {
            throw new IllegalArgumentException(LOG_LEVEL_META_KEY
                    + " must be one of debug, info, notice, warning, error, critical, alert,"
                    + " emergency");
        }
        return level;
    }

    /**
     * The level {@code request} asks for, or {@code null} when it sets none or an invalid one,
     * which its handler then refuses.
     */
    static ExecutionLog.Level requestedLevel(JsonNode request) {
        try {
            return levelOf(request);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * A listener that sends each message of at least {@code threshold} to {@code sink}, as a
     * {@code notifications/message}.
     */
    static ExecutionLog.Listener listener(ObjectMapper mapper, ExecutionLog.Level threshold,
            Consumer<ObjectNode> sink) {
        return (level, logger, message) -> {
            if (level.reaches(threshold)) {
                sink.accept(notification(mapper, level, logger, message));
            }
        };
    }

    /** The notification of one log message. */
    static ObjectNode notification(ObjectMapper mapper, ExecutionLog.Level level, String logger,
            String message) {
        ObjectNode notification = mapper.createObjectNode();
        notification.put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION);
        notification.put("method", METHOD);
        ObjectNode params = notification.putObject("params");
        params.put("level", level.wireName());
        if (logger != null) {
            params.put("logger", logger);
        }
        params.put("data", message);
        return notification;
    }
}
