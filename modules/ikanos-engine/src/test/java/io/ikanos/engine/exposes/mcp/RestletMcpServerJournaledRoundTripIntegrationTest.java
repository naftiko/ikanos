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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Base64;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Journal-backed multi round-trip requests under the {@code memory} durability mode on the Restlet
 * MCP server ({@link RestletMcpServer}, #838) against the default one: a tool or a resource that
 * asks after a write resumes its journal on the retry, so the write is made once.
 */
class RestletMcpServerJournaledRoundTripIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String VERSION = ProtocolDispatcher.MCP_PROTOCOL_VERSION;
    private static final String KEY = "steps/confirm";
    private static final String ACCEPT =
            "{\"action\":\"accept\",\"content\":{\"confirmed\":true}}";
    private static final String NOTE = "shipyard://slots/note";
    private static final String SEALING_KEY = Base64.getEncoder().encodeToString(new byte[16]);
    private static final HttpClient CLIENT = HttpClient.newHttpClient();

    private final AtomicInteger bookings = new AtomicInteger();
    private Component upstream;
    private int upstreamPort;

    @BeforeEach
    void startUpstream() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            upstreamPort = socket.getLocalPort();
        }
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attach("/slots", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        int n = bookings.incrementAndGet();
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{\"slotId\":\"slot-" + n + "\"}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();
    }

    @AfterEach
    void stopUpstream() throws Exception {
        upstream.stop();
    }

    private String capability() {
        return """
                ikanos: "%s"
                info:
                  title: "Departure booking"
                  description: "A call that asks after a write"
                capability:
                  consumes:
                  - type: http
                    namespace: port
                    baseUri: "http://localhost:%d"
                    resources:
                      slots:
                        path: /slots
                        operations:
                          book-slot:
                            method: POST
                  aggregates:
                  - namespace: departure
                    flows:
                      book-then-confirm:
                        description: Book a slot, then ask the duty officer to confirm.
                        inputParameters:
                          voyageId:
                            type: string
                            description: Voyage to book
                        steps:
                          - name: book-slot
                            type: call
                            what: port.book-slot
                          - name: confirm
                            type: elicit
                            message: Keep the booked slot?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the duty officer keeps it
                        mappings:
                        - target: confirmed
                          value: $.confirm.confirmed
                        outputParameters:
                          confirmed:
                            type: boolean
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: shipyard-ops
                    description: Shipyard operations.
                    tools:
                      book-then-confirm:
                        description: Book a slot, then confirm it.
                        ref: departure.book-then-confirm
                    resources:
                      slot-note:
                        uri: shipyard://slots/note
                        description: Book a slot and publish its note, once confirmed.
                        steps:
                          - name: book-slot
                            type: call
                            what: port.book-slot
                          - name: confirm
                            type: elicit
                            message: Publish the slot note?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the note is published
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                      mode: memory
                      sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, SEALING_KEY);
    }

    @Test
    void aQuestionAfterAWriteShouldNotRepeatTheWriteOnEitherServer() throws Exception {
        for (boolean onRestlet : new boolean[] {true, false}) {
            bookings.set(0);
            McpServerAdapter adapter = start(onRestlet);
            try {
                ObjectNode arguments = JSON.createObjectNode().put("voyageId", "VOY-1");
                JsonNode asked = send(adapter, "tools/call", "book-then-confirm",
                        call(arguments, null));
                assertEquals("input_required", asked.path("resultType").asString(),
                        onRestlet + ": " + asked);
                assertEquals("Keep the booked slot?", asked.path("inputRequests").path(KEY)
                        .path("params").path("message").asString());
                String state = asked.path("requestState").asString();

                JsonNode done = send(adapter, "tools/call", "book-then-confirm",
                        call(arguments, state));
                assertEquals("complete", done.path("resultType").asString(),
                        onRestlet + ": " + done);
                assertTrue(done.path("structuredContent").path("confirmed").asBoolean(),
                        done.toString());
                assertEquals(1, bookings.get(), "The slot is booked once, onRestlet=" + onRestlet);

                JsonNode again = send(adapter, "tools/call", "book-then-confirm",
                        call(arguments, state));
                assertEquals(done, again, "A retry after the end gets the recorded result");
                assertEquals(1, bookings.get());
            } finally {
                adapter.stop();
            }
        }
    }

    @Test
    void aResourceThatAsksAfterAWriteShouldNotRepeatTheWriteOnEitherServer() throws Exception {
        for (boolean onRestlet : new boolean[] {true, false}) {
            bookings.set(0);
            McpServerAdapter adapter = start(onRestlet);
            try {
                JsonNode asked = send(adapter, "resources/read", NOTE, read(null));
                assertEquals("input_required", asked.path("resultType").asString(),
                        onRestlet + ": " + asked);

                JsonNode done = send(adapter, "resources/read", NOTE,
                        read(asked.path("requestState").asString()));
                assertEquals("complete", done.path("resultType").asString(),
                        onRestlet + ": " + done);
                assertEquals(NOTE, done.path("contents").get(0).path("uri").asString());
                assertEquals(1, bookings.get(), "The slot is booked once, onRestlet=" + onRestlet);
            } finally {
                adapter.stop();
            }
        }
    }

    private static ObjectNode call(ObjectNode arguments, String state) throws Exception {
        ObjectNode params = JSON.createObjectNode().put("name", "book-then-confirm");
        params.set("arguments", arguments.deepCopy());
        return withState(params, state);
    }

    private static ObjectNode read(String state) throws Exception {
        return withState(JSON.createObjectNode().put("uri", NOTE), state);
    }

    private static ObjectNode withState(ObjectNode params, String state) throws Exception {
        if (state != null) {
            params.put("requestState", state);
            params.putObject("inputResponses").set(KEY, JSON.readTree(ACCEPT));
        }
        return params;
    }

    private McpServerAdapter start(boolean onRestlet) throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(capability(), IkanosSpec.class);
        McpServerSpec serverSpec = (McpServerSpec) spec.getCapability().getExposes().getFirst();
        try (ServerSocket socket = new ServerSocket(0)) {
            serverSpec.setPort(socket.getLocalPort());
        }
        serverSpec.setAddress("127.0.0.1");
        McpServerAdapter adapter = RestletMcpServerIntegrationTest.build(spec, onRestlet);
        adapter.start();
        return adapter;
    }

    /** The result of a request, or its error, without {@code _meta}. */
    private static JsonNode send(McpServerAdapter adapter, String method, String name,
            ObjectNode params) throws Exception {
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities").putObject("elicitation");
        ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1)
                .put("method", method);
        request.set("params", params);
        HttpRequest http = HttpRequest
                .newBuilder(URI.create(
                        "http://127.0.0.1:" + adapter.getMcpServerSpec().getPort() + "/"))
                .header("Content-Type", "application/json")
                .header("Accept", "application/json, text/event-stream")
                .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", method)
                .header("Mcp-Name", name)
                .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)))
                .build();
        JsonNode response =
                JSON.readTree(CLIENT.send(http, HttpResponse.BodyHandlers.ofString()).body());
        if (response.has("error")) {
            return response.path("error");
        }
        ObjectNode result = (ObjectNode) response.path("result");
        result.remove("_meta");
        return result;
    }
}
