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

import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import java.util.logging.Level;
import org.restlet.Context;
import org.slf4j.MDC;
import io.ikanos.engine.execution.ExecutionLog;
import io.ikanos.engine.execution.Progress;
import io.ikanos.spec.util.IkanosMappers;
import io.modelcontextprotocol.json.McpJsonDefaults;
import io.modelcontextprotocol.modern.McpSchema;
import reactor.core.publisher.Mono;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The bridge from what an upstream MCP server sends during a request to the exposed-side request
 * that caused it. It carries the upstream's progress ({@code notifications/progress}) and its log
 * messages ({@code notifications/message}, {@link Logs}).
 *
 * <p>Nothing is relayed to a caller that did not ask: an upstream request asks for progress (the
 * SDK sends a {@code progressToken} and listens) only when the caller of the exposed request sent
 * one ({@link Progress#relayTarget()}). The progress is the caller's: inside a flow, each upstream
 * call moves the bar within its step's slice; a single re-exposed tool passes it on as the upstream
 * reported it. A relayed message names the consumed namespace, never the upstream's own server
 * name, as upstream text is untrusted.</p>
 */
final class UpstreamRelay {

    /** The Reactor context key of the {@link Logs} of an upstream request. */
    static final String LOGS = "io.ikanos.mcp.logs";

    /** The most log messages of one upstream request written to the engine log. */
    static final int ENGINE_LOG_LIMIT = 100;

    /** The most characters of an upstream log message's data written to the engine log. */
    static final int ENGINE_LOG_MAX_CHARS = 2000;

    /**
     * Largest data of an upstream message relayed as it is, in characters of its JSON: larger
     * data is relayed as a string of its JSON, cut, so 100 messages of a call stay bounded.
     */
    static final int RELAY_MAX_CHARS = 64 * 1024;

    private static final ObjectMapper JSON = IkanosMappers.json();

    private UpstreamRelay() {
    }

    /**
     * The log messages of one upstream request, read on the caller's thread when the request is
     * sent, with the caller's logger and log context (trace ID) for what it writes to the engine
     * log from Restlet's thread: relayed to the caller of the exposed request when it asked for
     * the call's log ({@link ExecutionLog#relayTarget()}), which counts them per namespace for the whole call;
     * otherwise written to the engine log, at most {@link #ENGINE_LOG_LIMIT} per request, then
     * one line at its end ({@link #finish()}) that says how many more were left out. Either way,
     * messages below the consumed adapter's {@code logging.level} are dropped, as an upstream may
     * send them anyway.
     */
    static final class Logs {

        private final String namespace;
        private final ExecutionLog.Level floor;
        private final ExecutionLog.Listener caller;
        /** The caller's logger and log context (trace ID), for the lines written off its thread. */
        private final java.util.logging.Logger logger = Context.getCurrentLogger();
        private final Map<String, String> logContext = MDC.getCopyOfContextMap();
        private final AtomicInteger written = new AtomicInteger();
        private final AtomicReference<ExecutionLog.Level> highestLeftOut = new AtomicReference<>();

        Logs(String namespace, ExecutionLog.Level floor, ExecutionLog.Listener caller) {
            this.namespace = namespace;
            this.floor = floor;
            this.caller = caller;
        }

        /** One message of the upstream. */
        void accept(McpSchema.LoggingMessageParams params) {
            ExecutionLog.Level level = levelOf(params.level());
            if (!level.reaches(floor)) {
                return;
            }
            JsonNode data = dataOf(params.data());
            if (caller != null) {
                caller.relayed(level, namespace, data);
            } else if (written.incrementAndGet() <= ENGINE_LOG_LIMIT) {
                Map<String, String> previous = MDC.getCopyOfContextMap();
                setLogContext(logContext);
                try {
                    writeToEngineLog(logger, namespace, level, data);
                } finally {
                    setLogContext(previous);
                }
            } else {
                highestLeftOut.accumulateAndGet(level,
                        (a, b) -> a == null || b.compareTo(a) > 0 ? b : a);
            }
        }

        /** Says how many messages the engine log's limit left out, once the request ended. */
        void finish() {
            ExecutionLog.Level level = highestLeftOut.get();
            if (level != null) {
                logger.log(engineLevel(level), "consumes '" + namespace
                        + "': " + (written.get() - ENGINE_LOG_LIMIT) + " more upstream log"
                        + " messages of one request were not logged: at most "
                        + ENGINE_LOG_LIMIT + " are logged per request");
            }
        }
    }

    /**
     * The log messages an upstream sends outside any call, such as on its listen stream: written
     * to the engine log, at most {@link #ENGINE_LOG_LIMIT} a minute, then one line, with the next
     * message after the minute, that says how many were left out.
     */
    static final class BackgroundLogs {

        static final long WINDOW_MS = 60_000;

        private final String namespace;
        private final ExecutionLog.Level floor;
        private long windowStart;
        private int written;
        private int leftOut;

        BackgroundLogs(String namespace, ExecutionLog.Level floor) {
            this.namespace = namespace;
            this.floor = floor;
        }

        /** One message of the upstream, received at {@code nowMs}. */
        void accept(McpSchema.LoggingMessageParams params, long nowMs) {
            ExecutionLog.Level level = levelOf(params.level());
            if (!level.reaches(floor)) {
                return;
            }
            int skipped = 0;
            synchronized (this) {
                if (nowMs - windowStart >= WINDOW_MS) {
                    skipped = leftOut;
                    windowStart = nowMs;
                    written = 0;
                    leftOut = 0;
                }
                if (written >= ENGINE_LOG_LIMIT) {
                    leftOut++;
                    return;
                }
                written++;
            }
            if (skipped > 0) {
                Context.getCurrentLogger().warning("consumes '" + namespace + "': " + skipped
                        + " upstream log messages outside any call were not logged: at most "
                        + ENGINE_LOG_LIMIT + " are logged a minute");
            }
            writeToEngineLog(namespace, level, dataOf(params.data()));
        }
    }

    /**
     * The {@link Logs} of an upstream request sent now, on the caller's thread.
     *
     * @param namespace the consumed namespace, the logger name of what is relayed
     * @param floor the lowest level passed on, the consumed adapter's {@code logging.level}
     */
    static Logs logs(String namespace, ExecutionLog.Level floor) {
        return new Logs(namespace, floor, ExecutionLog.relayTarget());
    }

    /**
     * Writes a message of the upstream that belongs to no call, or to a call nobody asked the log
     * of, to the engine log: at its level ({@code notice} as info, {@code error} and above as
     * severe, as FastMCP maps them), its data as JSON with the Unicode line separators escaped
     * too, so a line break in it cannot forge a line, cut to {@link #ENGINE_LOG_MAX_CHARS}
     * without splitting a surrogate pair.
     */
    static void writeToEngineLog(String namespace, ExecutionLog.Level level, JsonNode data) {
        writeToEngineLog(Context.getCurrentLogger(), namespace, level, data);
    }

    /** {@link #writeToEngineLog(String, ExecutionLog.Level, JsonNode)} on a given logger. */
    static void writeToEngineLog(java.util.logging.Logger logger, String namespace,
            ExecutionLog.Level level, JsonNode data) {
        Level engine = engineLevel(level);
        if (!logger.isLoggable(engine)) {
            return;
        }
        String text = data.toString().replace("\u0085", "\\u0085")
                .replace("\u2028", "\\u2028").replace("\u2029", "\\u2029");
        if (text.length() > ENGINE_LOG_MAX_CHARS) {
            int end = Character.isHighSurrogate(text.charAt(ENGINE_LOG_MAX_CHARS - 1))
                    ? ENGINE_LOG_MAX_CHARS - 1 : ENGINE_LOG_MAX_CHARS;
            text = text.substring(0, end) + "...";
        }
        logger.log(engine, "consumes '" + namespace + "' upstream log (" + level.wireName()
                + "): " + text);
    }

    /** Sets the log context of this thread, or clears it for {@code null}. */
    private static void setLogContext(Map<String, String> context) {
        if (context == null) {
            MDC.clear();
        } else {
            MDC.setContextMap(context);
        }
    }

    /** The engine log level of an MCP log level. */
    static Level engineLevel(ExecutionLog.Level level) {
        return switch (level) {
            case DEBUG -> Level.FINE;
            case INFO, NOTICE -> Level.INFO;
            case WARNING -> Level.WARNING;
            default -> Level.SEVERE;
        };
    }

    /** The level of an upstream message; one without a level reads as {@code info}. */
    static ExecutionLog.Level levelOf(McpSchema.LoggingLevel level) {
        ExecutionLog.Level parsed = level == null ? null
                : ExecutionLog.Level.parse(level.name().toLowerCase(Locale.ROOT));
        return parsed == null ? ExecutionLog.Level.INFO : parsed;
    }

    /**
     * The data of an upstream message as JSON, written by the SDK's mapper, read by Ikanos's; data
     * whose JSON is longer than {@link #RELAY_MAX_CHARS} becomes a string of its JSON, cut.
     */
    static JsonNode dataOf(Object data) {
        if (data == null) {
            return JSON.nullNode();
        }
        try {
            String json = McpJsonDefaults.getMapper().writeValueAsString(data);
            if (json.length() > RELAY_MAX_CHARS) {
                int end = Character.isHighSurrogate(json.charAt(RELAY_MAX_CHARS - 1))
                        ? RELAY_MAX_CHARS - 1 : RELAY_MAX_CHARS;
                return JSON.getNodeFactory().stringNode(json.substring(0, end) + "...");
            }
            return JSON.readTree(json);
        } catch (IOException | IllegalArgumentException | JacksonException e) {
            return JSON.getNodeFactory().stringNode(String.valueOf(data));
        }
    }

    /**
     * The SDK progress listener of an upstream request sent now, on the caller's thread, or
     * {@code null} when the caller does not listen.
     *
     * @param namespace the consumed namespace, which prefixes the upstream's message, or
     *        {@code null}
     */
    static Function<McpSchema.ProgressParams, Mono<Void>> progress(String namespace) {
        Progress.Relay target = Progress.relayTarget();
        if (target == null) {
            return null;
        }
        return params -> {
            if (params.progress() != null) {
                target.relay(params.progress(), params.total(),
                        message(namespace, params.message()));
            }
            return Mono.empty();
        };
    }

    /** The upstream's message, named after the consumed namespace, or {@code null}. */
    static String message(String namespace, String message) {
        if (message == null || message.isBlank()) {
            return null;
        }
        return namespace == null ? message : namespace + ": " + message;
    }
}
