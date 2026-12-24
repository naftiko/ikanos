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
import java.util.function.Supplier;
import io.ikanos.engine.execution.ExecutionLog;
import io.ikanos.engine.execution.Progress;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The notifications a request asked for in its {@code _meta}, sent before its response on the
 * request's own stream, as MCP 2026-07-28 allows without a session: lines before the response on
 * stdio, events of an SSE response on Streamable HTTP, both written by Restlet's notifier
 * ({@code RestletMcpServer#toolCall}).
 *
 * <p>This is the one place that reads what a request asked to be notified of and sets the engine
 * listeners that produce the notifications, for every transport: the log messages of
 * {@code io.modelcontextprotocol/logLevel} ({@link McpLogging}, #73) and the progress of a
 * {@code tools/call} {@code progressToken} ({@link McpProgress}, #1213). Another kind adds its
 * listener here and nowhere else.</p>
 */
final class McpNotifications {

    private McpNotifications() {
    }

    /** Whether {@code request} asks for any notification before its response. */
    static boolean requested(JsonNode request) {
        return McpLogging.requestedLevel(request) != null || McpProgress.tokenOf(request) != null;
    }

    /**
     * Runs {@code work}, which dispatches {@code request}, with each notification the request
     * asked for sent to {@code sink} as it happens. {@code sink} may be called on any thread that
     * runs part of the request, so it must be safe to call concurrently.
     */
    static <T> T sendingTo(ObjectMapper mapper, JsonNode request, Consumer<ObjectNode> sink,
            Supplier<T> work) {
        Supplier<T> notified = work;
        JsonNode token = McpProgress.tokenOf(request);
        if (token != null) {
            Supplier<T> inner = notified;
            Progress.Listener listener = new Progress.Listener() {
                @Override
                public void progress(long progress, long total, String message) {
                    sink.accept(McpProgress.notification(mapper, token, progress, total, message));
                }

                @Override
                public void relayed(double progress, Double total, String message) {
                    // An upstream's progress, as it reported it, or scaled into a step's slice
                    sink.accept(McpProgress.relayed(mapper, token, progress, total, message));
                }
            };
            notified = () -> Progress.reportingTo(listener, inner);
        }
        ExecutionLog.Level level = McpLogging.requestedLevel(request);
        if (level != null) {
            Supplier<T> inner = notified;
            notified = () -> {
                McpLogging.CallLog log = McpLogging.listener(mapper, level, sink);
                try {
                    return ExecutionLog.loggingTo(log, inner);
                } finally {
                    // What the upstreams' limit left out, before the response
                    log.finish();
                }
            };
        }
        return notified.get();
    }
}
