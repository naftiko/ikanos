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

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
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
 *
 * <p>The log messages of the upstream MCP servers the call reaches are relayed too, as they sent
 * them ({@code level} and {@code data}), with the consumed namespace as their {@code logger}: at
 * most {@link #RELAY_LIMIT} per namespace and call, then one message at the end of the call that
 * says how many more were left out.</p>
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

    /** The most log messages of one upstream namespace relayed to the caller of one call. */
    static final int RELAY_LIMIT = 100;

    /**
     * A listener that sends each message of at least {@code threshold} to {@code sink}, as a
     * {@code notifications/message}, the upstreams' within {@link #RELAY_LIMIT}.
     */
    static CallLog listener(ObjectMapper mapper, ExecutionLog.Level threshold,
            Consumer<ObjectNode> sink) {
        return new CallLog(mapper, threshold, sink);
    }

    /**
     * The log of one call: the engine's messages and the upstreams', the latter counted per
     * namespace. Called on any thread that runs part of the call.
     */
    static final class CallLog implements ExecutionLog.Listener {

        private final ObjectMapper mapper;
        private final ExecutionLog.Level threshold;
        private final Consumer<ObjectNode> sink;
        /** The upstream messages of each namespace that reached the threshold. */
        private final Map<String, AtomicInteger> relayed = new ConcurrentHashMap<>();
        /** The highest level left out of each namespace, over the limit. */
        private final Map<String, AtomicReference<ExecutionLog.Level>> highestLeftOut =
                new ConcurrentHashMap<>();

        CallLog(ObjectMapper mapper, ExecutionLog.Level threshold, Consumer<ObjectNode> sink) {
            this.mapper = mapper;
            this.threshold = threshold;
            this.sink = sink;
        }

        @Override
        public void log(ExecutionLog.Level level, String logger, String message) {
            if (level.reaches(threshold)) {
                sink.accept(notification(mapper, level, logger, message));
            }
        }

        @Override
        public void relayed(ExecutionLog.Level level, String logger, JsonNode data) {
            if (!level.reaches(threshold)) {
                return;
            }
            int count = relayed.computeIfAbsent(logger, key -> new AtomicInteger())
                    .incrementAndGet();
            if (count <= RELAY_LIMIT) {
                sink.accept(notification(mapper, level, logger, data));
            } else {
                highestLeftOut.computeIfAbsent(logger, key -> new AtomicReference<>(level))
                        .accumulateAndGet(level, (a, b) -> a.compareTo(b) >= 0 ? a : b);
            }
        }

        /**
         * Says, for each namespace over the limit, how many of its messages were left out, at the
         * highest level left out, so the caller who asked for that level sees it. Called once, as
         * the call ends, before its response.
         */
        void finish() {
            highestLeftOut.forEach((logger, level) -> {
                int leftOut = relayed.get(logger).get() - RELAY_LIMIT;
                sink.accept(notification(mapper, level.get(), logger, leftOut
                        + " more log messages of '" + logger + "' were not relayed: at most "
                        + RELAY_LIMIT + " are relayed per call"));
            });
        }
    }

    /** The notification of one log message of the engine. */
    static ObjectNode notification(ObjectMapper mapper, ExecutionLog.Level level, String logger,
            String message) {
        return notification(mapper, level, logger, mapper.getNodeFactory().stringNode(message));
    }

    /** The notification of one log message, whose {@code data} is any JSON value. */
    static ObjectNode notification(ObjectMapper mapper, ExecutionLog.Level level, String logger,
            JsonNode data) {
        ObjectNode notification = mapper.createObjectNode();
        notification.put("jsonrpc", ProtocolDispatcher.JSONRPC_VERSION);
        notification.put("method", METHOD);
        ObjectNode params = notification.putObject("params");
        params.put("level", level.wireName());
        if (logger != null) {
            params.put("logger", logger);
        }
        params.set("data", data == null ? mapper.getNodeFactory().nullNode() : data);
        return notification;
    }
}
