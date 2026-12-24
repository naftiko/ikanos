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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Level;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.representation.StringRepresentation;
import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.ikanos.engine.execution.ExecutionLog;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.utils.TestUtils;
import io.modelcontextprotocol.modern.McpSchema;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * The log messages of a consumed MCP upstream ({@code logging}): asked for at
 * {@code logging.level} on each request, relayed to the caller who asked for the call's log, or
 * written to the engine log, against an in-process upstream that sends them before its result.
 */
class UpstreamLogsTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.yaml();

    private Component upstream;
    private int port;
    private McpClientAdapter adapter;
    /** The {@code _meta} of the last {@code tools/call} the upstream received. */
    private volatile JsonNode lastMeta;
    /** The log messages the upstream sends before the result of a {@code tools/call}. */
    private volatile List<String> logs = List.of();
    /** The log messages the upstream sends before its answer to {@code server/discover}. */
    private volatile List<String> probeLogs = List.of();

    /**
     * What the engine logs on the {@code org.restlet} logger, which {@code Context.getCurrentLogger}
     * is off a Restlet thread, such as the Reactor thread of a log handler, and the parent of the
     * loggers it is on one.
     */
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private ch.qos.logback.classic.Logger logger;
    private ch.qos.logback.classic.Level loggerLevel;

    /** The captured messages about the {@code billing} namespace. */
    private List<ILoggingEvent> engineLog() {
        synchronized (appender) {
            return appender.list.stream()
                    .filter(event -> event.getFormattedMessage().contains("billing")).toList();
        }
    }

    @BeforeEach
    void startUpstream() throws Exception {
        port = TestUtils.freePorts(1)[0];
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attachDefault(new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                try {
                    JsonNode rpc = JSON.readTree(request.getEntity().getText());
                    String method = rpc.path("method").asString();
                    String body = switch (method) {
                        case "server/discover" -> """
                                "result":{"supportedVersions":["2026-07-28"],"capabilities":\
                                {"tools":{},"logging":{}},"serverInfo":{"name":"up",\
                                "version":"1"},"resultType":"complete","ttlMs":0,\
                                "cacheScope":"private"}""";
                        case "tools/list" -> """
                                "result":{"tools":[{"name":"get-invoice","inputSchema":\
                                {"type":"object","properties":{"invoice-id":{"type":"string"}}}}],\
                                "resultType":"complete","ttlMs":0,"cacheScope":"private"}""";
                        default -> """
                                "result":{"content":[],"structuredContent":{"total":42},\
                                "resultType":"complete"}""";
                    };
                    String message = "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ","
                            + body + "}";
                    List<String> sent = "server/discover".equals(method) ? probeLogs
                            : "tools/call".equals(method) ? logs : List.of();
                    if (!"tools/call".equals(method) && sent.isEmpty()) {
                        response.setEntity(new StringRepresentation(message,
                                MediaType.APPLICATION_JSON));
                        return;
                    }
                    if ("tools/call".equals(method)) {
                        lastMeta = rpc.path("params").path("_meta");
                    }
                    StringBuilder stream = new StringBuilder();
                    for (String log : sent) {
                        stream.append("event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":"
                                + "\"notifications/message\",\"params\":").append(log)
                                .append("}\n\n");
                    }
                    stream.append("event: message\ndata: ").append(message).append("\n\n");
                    response.setEntity(new StringRepresentation(stream,
                            MediaType.TEXT_EVENT_STREAM));
                } catch (Exception e) {
                    response.setStatus(Status.SERVER_ERROR_INTERNAL, e);
                }
            }
        });
        upstream.start();
        logger = (ch.qos.logback.classic.Logger) LoggerFactory.getLogger("org.restlet");
        loggerLevel = logger.getLevel();
        logger.setLevel(ch.qos.logback.classic.Level.ALL);
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void stopUpstream() throws Exception {
        logger.detachAppender(appender);
        appender.stop();
        logger.setLevel(loggerLevel);
        if (adapter != null) {
            adapter.stop();
        }
        upstream.stop();
    }

    private void startAdapter(String logging) throws Exception {
        adapter = new McpClientAdapter(null, (McpClientSpec) YAML.readValue("""
                type: mcp
                namespace: billing
                endpoint: http://localhost:%d/mcp
                discovery: off
                %s
                tools:
                  get-invoice:
                    description: Retrieve one invoice
                    hints: { readOnly: true }
                    inputParameters:
                      invoice-id: { type: string, description: Invoice, required: true }
                    outputParameters:
                      total: { type: number, value: $.total }
                """.formatted(port, logging), ClientSpec.class));
        adapter.start();
    }

    private Object invoke() {
        try {
            return adapter.prepare("get-invoice", Map.of("invoice-id", "1")).invoke();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String log(String level, String data) {
        return "{\"level\":\"" + level + "\",\"logger\":\"upstream-server\",\"data\":" + data
                + "}";
    }

    @Test
    void callShouldAskTheUpstreamForItsLogsAtTheDeclaredLevel() throws Exception {
        startAdapter("logging: { level: warning }");

        invoke();

        assertEquals("warning", lastMeta.path("io.modelcontextprotocol/logLevel").asString(),
                lastMeta.toString());
    }

    @Test
    void callShouldAskForNoLogsWithoutLogging() throws Exception {
        startAdapter("");

        invoke();

        assertFalse(lastMeta.has("io.modelcontextprotocol/logLevel"), lastMeta.toString());
    }

    /**
     * The caller asked for the call's log: each message at or above {@code logging.level} reaches
     * it in order, its data intact, named after the namespace, not the upstream's logger.
     */
    @Test
    void callShouldRelayTheUpstreamsLogsToTheCallersLog() throws Exception {
        startAdapter("logging: { level: warning }");
        logs = List.of(log("info", "\"below the level\""),
                log("warning", "{\"invoice\":1,\"late\":true}"), log("error", "\"failed\""));
        List<String> relayed = new CopyOnWriteArrayList<>();
        ExecutionLog.Listener caller = new ExecutionLog.Listener() {
            @Override
            public void log(ExecutionLog.Level level, String name, String message) {
            }

            @Override
            public void relayed(ExecutionLog.Level level, String name, JsonNode data) {
                relayed.add(level.wireName() + " " + name + " " + data);
            }
        };

        ExecutionLog.loggingTo(caller, this::invoke);

        assertEquals(List.of("warning billing {\"invoice\":1,\"late\":true}",
                "error billing \"failed\""), relayed);
        assertTrue(engineLog().isEmpty(), engineLog().toString());
    }

    /** Nobody asked for the call's log: the messages go to the engine log, at its levels. */
    @Test
    void callShouldWriteTheUpstreamsLogsToTheEngineLogWithoutACaller() throws Exception {
        startAdapter("logging: { level: debug }");
        logs = List.of(log("notice", "\"noticed\""), log("alert", "\"line\\nbreak\""));

        invoke();

        assertEquals(2, engineLog().size(), engineLog().toString());
        assertEquals(ch.qos.logback.classic.Level.INFO, engineLog().get(0).getLevel());
        assertEquals(ch.qos.logback.classic.Level.ERROR, engineLog().get(1).getLevel());
        // The data is written as JSON: a line break in it cannot forge a line of the log
        assertFalse(engineLog().get(1).getFormattedMessage().contains("\n"), engineLog().get(1).getFormattedMessage());
    }

    /** A line written from Restlet's thread keeps the trace ID of the call it belongs to. */
    @Test
    void callShouldWriteTheEngineLogWithTheCallersLogContext() throws Exception {
        startAdapter("logging: { level: info }");
        logs = List.of(log("info", "\"traced\""));

        org.slf4j.MDC.put("traceId", "trace-1");
        try {
            invoke();
        } finally {
            org.slf4j.MDC.remove("traceId");
        }

        assertEquals(1, engineLog().size(), engineLog().toString());
        assertEquals("trace-1", engineLog().getFirst().getMDCPropertyMap().get("traceId"));
    }

    /** A message outside any call, here on the start probe, goes to the engine log. */
    @Test
    void probeShouldWriteTheUpstreamsLogsToTheEngineLog() throws Exception {
        probeLogs = List.of(log("warning", "\"probed\""));
        startAdapter("logging: { level: info }");

        invoke();

        assertEquals(1, engineLog().size(), engineLog().toString());
        assertEquals(ch.qos.logback.classic.Level.WARN, engineLog().getFirst().getLevel());
        assertTrue(engineLog().getFirst().getFormattedMessage()
                .contains("consumes 'billing' upstream log (warning): \"probed\""),
                engineLog().getFirst().getFormattedMessage());
    }

    /** Over the limit of a request, the engine log gets one line that says what was left out. */
    @Test
    void callShouldLimitTheEngineLogPerRequest() throws Exception {
        startAdapter("logging: { level: info }");
        List<String> many = new java.util.ArrayList<>();
        for (int i = 0; i < UpstreamRelay.ENGINE_LOG_LIMIT + 3; i++) {
            many.add(log("info", String.valueOf(i)));
        }
        logs = many;

        invoke();

        assertEquals(UpstreamRelay.ENGINE_LOG_LIMIT + 1, engineLog().size());
        assertTrue(engineLog().get(engineLog().size() - 1).getFormattedMessage().contains("3 more upstream"),
                engineLog().get(engineLog().size() - 1).getFormattedMessage());
    }

    @Test
    void engineLevelShouldMapTheMcpLevelsAsFastMcpDoes() {
        assertEquals(Level.FINE, UpstreamRelay.engineLevel(ExecutionLog.Level.DEBUG));
        assertEquals(Level.INFO, UpstreamRelay.engineLevel(ExecutionLog.Level.NOTICE));
        assertEquals(Level.WARNING, UpstreamRelay.engineLevel(ExecutionLog.Level.WARNING));
        assertEquals(Level.SEVERE, UpstreamRelay.engineLevel(ExecutionLog.Level.CRITICAL));
        assertEquals(Level.SEVERE, UpstreamRelay.engineLevel(ExecutionLog.Level.EMERGENCY));
    }

    /** Outside any call, at most the limit a minute, then a line that says what was left out. */
    @Test
    void backgroundLogsShouldBeLimitedPerMinute() {
        UpstreamRelay.BackgroundLogs background =
                new UpstreamRelay.BackgroundLogs("billing", ExecutionLog.Level.INFO);
        McpSchema.LoggingMessageParams params =
                new McpSchema.LoggingMessageParams(McpSchema.LoggingLevel.INFO, "up", "tick");
        McpSchema.LoggingMessageParams debug =
                new McpSchema.LoggingMessageParams(McpSchema.LoggingLevel.DEBUG, "up", "tick");

        for (int i = 0; i < UpstreamRelay.ENGINE_LOG_LIMIT + 2; i++) {
            background.accept(params, 1_000);
        }
        background.accept(debug, 2_000);
        assertEquals(UpstreamRelay.ENGINE_LOG_LIMIT, engineLog().size());

        background.accept(params, 1_000 + UpstreamRelay.BackgroundLogs.WINDOW_MS);

        assertEquals(UpstreamRelay.ENGINE_LOG_LIMIT + 2, engineLog().size());
        assertTrue(engineLog().get(UpstreamRelay.ENGINE_LOG_LIMIT).getFormattedMessage()
                .contains("2 upstream log messages outside any call"));
    }

    /** A Unicode line separator in the data is escaped, and a long one is cut. */
    @Test
    void writeToEngineLogShouldEscapeUnicodeLineBreaksAndCutLongData() {
        UpstreamRelay.writeToEngineLog("billing", ExecutionLog.Level.WARNING,
                JSON.getNodeFactory().stringNode("a\u2028b\u0085c"));
        UpstreamRelay.writeToEngineLog("billing", ExecutionLog.Level.WARNING,
                JSON.getNodeFactory().stringNode("x".repeat(UpstreamRelay.ENGINE_LOG_MAX_CHARS)));

        String first = engineLog().get(0).getFormattedMessage();
        assertFalse(first.contains("\u2028") || first.contains("\u0085"), first);
        assertTrue(first.contains("a\\u2028b\\u0085c"), first);
        assertTrue(engineLog().get(1).getFormattedMessage().endsWith("..."));
    }
}
