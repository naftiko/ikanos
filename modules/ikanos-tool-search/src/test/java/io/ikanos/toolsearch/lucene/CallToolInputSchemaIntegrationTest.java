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
package io.ikanos.toolsearch.lucene;

import static io.ikanos.toolsearch.lucene.McpTestServer.JSON;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.net.httpserver.HttpServer;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * {@code call-tool} checks the arguments of each tool it runs against the tool's
 * {@code inputSchema}, as the MCP SDK does for a direct {@code tools/call} (#1651): what a direct
 * call refuses, it refuses with the same result, without calling the upstream.
 */
class CallToolInputSchemaIntegrationTest {

    private static final String DEFERRED = "toolSearch=deferred";

    /** The query of each request the upstream received. */
    private static final List<String> RECEIVED = new CopyOnWriteArrayList<>();

    private static HttpServer upstream;
    private static McpTestServer server;

    @BeforeAll
    static void startServers() throws Exception {
        upstream = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        upstream.createContext("/", exchange -> {
            RECEIVED.add(String.valueOf(exchange.getRequestURI().getQuery()));
            byte[] body = "{\"ok\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
        server = McpTestServer.start(IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                info:
                  title: "Messages"
                  description: "A tool whose inputs have constraints, and one without inputs"
                capability:
                  consumes:
                  - type: http
                    namespace: messages
                    baseUri: http://127.0.0.1:%d
                    resources:
                      messages:
                        path: /messages
                        operations:
                          list:
                            method: GET
                            inputParameters:
                              limit:
                                in: query
                                type: integer
                              order:
                                in: query
                                type: string
                              page:
                                in: query
                                type: integer
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: chat
                    description: Chat messages.
                    tools:
                      list-messages:
                        description: List the messages of a channel.
                        hints:
                          readOnly: true
                        inputParameters:
                          limit:
                            type: integer
                            required: true
                            minimum: 1
                            maximum: 100
                            description: Most messages to return.
                          order:
                            type: string
                            enum: [asc, desc]
                            description: Order of the messages.
                          page:
                            type: integer
                            default: 1
                            description: Page to return.
                        call: messages.list
                      list-recent:
                        description: List the most recent messages.
                        hints:
                          readOnly: true
                        call: messages.list
                """.formatted(VersionHelper.getSchemaVersion(), upstream.getAddress().getPort()),
                IkanosSpec.class));
    }

    @AfterAll
    static void stopServers() throws Exception {
        if (server != null) {
            server.close();
        }
        upstream.stop(0);
    }

    @BeforeEach
    void forgetRequests() {
        RECEIVED.clear();
    }

    private static void add(ObjectNode batch, String name, String arguments) {
        ObjectNode call = batch.withArray("calls").addObject().put("name", name);
        if (arguments != null) {
            call.set("arguments", JSON.readTree(arguments));
        }
    }

    /** The results of a batch, in call order. */
    private static JsonNode results(ObjectNode batch) throws Exception {
        JsonNode result = server.callTool(DEFERRED, "call-tool", batch);
        assertFalse(result.path("isError").asBoolean(), result.toString());
        return result.path("structuredContent").path("results");
    }

    @ParameterizedTest
    @ValueSource(strings = {"{\"limit\":101}", "{\"limit\":0}", "{\"limit\":\"10\"}", "{}",
        "{\"limit\":10,\"order\":\"random\"}", "{\"limit\":null}"})
    void callToolShouldRefuseWhatADirectCallRefuses(String arguments) throws Exception {
        ObjectNode direct = (ObjectNode) server.callTool(DEFERRED, "list-messages",
                (ObjectNode) JSON.readTree(arguments));
        direct.remove("_meta"); // server info added once, on the top-level result
        ObjectNode batch = JSON.createObjectNode();
        add(batch, "list-messages", arguments);

        JsonNode result = results(batch).get(0).path("result");

        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertEquals(direct, result);
        assertEquals(List.of(), RECEIVED);
    }

    @Test
    void callToolShouldCheckACallWithoutArguments() throws Exception {
        ObjectNode batch = JSON.createObjectNode();
        add(batch, "list-messages", null);

        JsonNode result = results(batch).get(0).path("result");

        assertTrue(result.path("isError").asBoolean(), result.toString());
        assertEquals(List.of(), RECEIVED);
    }

    /** A null for an optional input counts as left out, so its default applies (#1663). */
    @Test
    void nullForAnOptionalInputShouldCountAsLeftOut() throws Exception {
        String arguments = "{\"limit\":10,\"order\":null,\"page\":null}";
        ObjectNode batch = JSON.createObjectNode();
        add(batch, "list-messages", arguments);

        JsonNode direct = server.callTool(DEFERRED, "list-messages",
                (ObjectNode) JSON.readTree(arguments));
        JsonNode called = results(batch).get(0).path("result");

        assertFalse(direct.path("isError").asBoolean(), direct.toString());
        assertFalse(called.path("isError").asBoolean(), called.toString());
        assertEquals(List.of("limit=10&page=1", "limit=10&page=1"), RECEIVED);
    }

    /** The meta-tools declare optional inputs of their own. */
    @Test
    void searchToolsShouldAcceptNullForAnOptionalInput() throws Exception {
        JsonNode result = server.callTool(DEFERRED, "search-tools",
                (ObjectNode) JSON.readTree("{\"query\":\"messages\",\"limit\":null}"));

        assertFalse(result.path("isError").asBoolean(), result.toString());
    }

    @Test
    void callToolShouldRunTheOtherCallsOfABatch() throws Exception {
        ObjectNode batch = JSON.createObjectNode();
        add(batch, "list-messages", "{\"limit\":101}");
        add(batch, "list-messages", "{\"limit\":100,\"order\":\"asc\"}");
        add(batch, "list-recent", null);

        JsonNode results = results(batch);

        assertTrue(results.get(0).path("result").path("isError").asBoolean(), results.toString());
        assertFalse(results.get(1).path("result").path("isError").asBoolean(), results.toString());
        assertFalse(results.get(2).path("result").path("isError").asBoolean(), results.toString());
        assertEquals(2, RECEIVED.size(), RECEIVED.toString());
        assertTrue(RECEIVED.getFirst().contains("limit=100"), RECEIVED.toString());
    }
}
