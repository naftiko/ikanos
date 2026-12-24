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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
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
import io.ikanos.Capability;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The log relay end to end: an upstream MCP server sends log messages before its result; an
 * Ikanos consumer declares {@code logging} on it and re-exposes its tool; a caller that asks the
 * consumer for the call's log gets the upstream's messages at or above both levels, named after
 * the namespace, at most 100 of them, then one message that says how many more were left out.
 * Everything runs in-process on free ports.
 */
class McpClientLoggingIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();
    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private final HttpClient http = HttpClient.newHttpClient();
    private Component upstream;
    private Capability consumer;
    private int upstreamPort;
    private int consumerPort;
    /** The log messages the upstream sends before the result of a {@code tools/call}. */
    private volatile List<String> logs = List.of();

    @BeforeEach
    void setUp() throws Exception {
        int[] ports = TestUtils.freePorts(2);
        upstreamPort = ports[0];
        consumerPort = ports[1];
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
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
                                {"type":"object","properties":{"invoice-id":\
                                {"type":"string"}}}}],"resultType":"complete","ttlMs":0,\
                                "cacheScope":"private"}""";
                        // No listen stream: the consumer's listener stops at once
                        case "subscriptions/listen" -> """
                                "error":{"code":-32601,"message":"Method not found"}""";
                        default -> """
                                "result":{"content":[],"structuredContent":{"total":42},\
                                "resultType":"complete"}""";
                    };
                    String message = "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ","
                            + body + "}";
                    StringBuilder stream = new StringBuilder();
                    if ("tools/call".equals(method)) {
                        for (String log : logs) {
                            stream.append("event: message\ndata: {\"jsonrpc\":\"2.0\",\"method\":"
                                    + "\"notifications/message\",\"params\":").append(log)
                                    .append("}\n\n");
                        }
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
        consumer = new Capability(YAML.readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: mcp
                      namespace: billing
                      endpoint: http://localhost:%d/mcp
                      discovery: off
                      logging:
                        level: info
                      tools:
                        get-invoice:
                          description: Retrieve one invoice
                          hints: { readOnly: true }
                          inputParameters:
                            invoice-id: { type: string, description: Invoice }
                  exposes:
                    - type: mcp
                      transport: http
                      address: localhost
                      port: %d
                      namespace: front-desk
                      tools:
                        invoice:
                          description: One invoice
                          hints: { readOnly: true }
                          inputParameters:
                            id: { type: string, description: The invoice, required: true }
                          call: billing.get-invoice
                          with:
                            invoice-id: "{{id}}"
                """.formatted(IKANOS, upstreamPort, consumerPort), IkanosSpec.class));
        consumer.start();
    }

    @AfterEach
    void tearDown() throws Exception {
        consumer.stop();
        upstream.stop();
        http.close();
    }

    private static String log(String level, String data) {
        return "{\"level\":\"" + level + "\",\"logger\":\"upstream-server\",\"data\":" + data
                + "}";
    }

    /** Calls the consumer's tool asking for its log at {@code level}: the messages, in order. */
    private List<JsonNode> callWithLog(String level) throws Exception {
        ObjectNode params = JSON.createObjectNode();
        params.put("name", "invoice");
        params.putObject("arguments").put("id", "7");
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities");
        meta.put("io.modelcontextprotocol/logLevel", level);
        ObjectNode body = JSON.createObjectNode();
        body.put("jsonrpc", "2.0");
        body.put("id", 1);
        body.put("method", "tools/call");
        body.set("params", params);
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + consumerPort + "/"))
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", ProtocolDispatcher.MCP_PROTOCOL_VERSION)
                .header("Mcp-Method", "tools/call")
                .header("Mcp-Name", "invoice")
                .build();
        String stream = http.send(request, HttpResponse.BodyHandlers.ofString()).body();
        List<JsonNode> messages = new ArrayList<>();
        for (String line : stream.split("\n")) {
            if (line.startsWith("data:")) {
                messages.add(JSON.readTree(line.substring(5).trim()));
            }
        }
        return messages;
    }

    /** The relayed messages: those whose logger is the consumed namespace. */
    private static List<JsonNode> relayed(List<JsonNode> messages) {
        return messages.stream()
                .filter(message -> "notifications/message".equals(message.path("method")
                        .asString()))
                .map(message -> message.path("params"))
                .filter(params -> "billing".equals(params.path("logger").asString()))
                .toList();
    }

    @Test
    void callerShouldGetTheUpstreamsLogsAtOrAboveBothLevelsBeforeTheResult() throws Exception {
        logs = List.of(log("debug", "\"below logging.level\""),
                log("info", "\"below the caller's level\""),
                log("warning", "{\"invoice\":7,\"late\":true}"));

        List<JsonNode> messages = callWithLog("notice");

        List<JsonNode> relayed = relayed(messages);
        assertEquals(1, relayed.size(), messages.toString());
        assertEquals("warning", relayed.get(0).path("level").asString());
        assertTrue(relayed.get(0).path("data").path("late").asBoolean(), relayed.toString());
        JsonNode last = messages.get(messages.size() - 1);
        assertTrue(last.path("result").path("content").path(0).path("text").asString()
                .contains("42"), "The result comes after the messages: " + messages);
    }

    @Test
    void callerShouldGetAtMostTheLimitThenOneSummary() throws Exception {
        List<String> many = new ArrayList<>();
        for (int i = 0; i < 105; i++) {
            many.add(log("info", String.valueOf(i)));
        }
        logs = many;

        List<JsonNode> relayed = relayed(callWithLog("info"));

        assertEquals(101, relayed.size());
        assertEquals(99, relayed.get(99).path("data").asInt());
        assertTrue(relayed.get(100).path("data").asString()
                .startsWith("5 more log messages of 'billing'"), relayed.get(100).toString());
    }
}
