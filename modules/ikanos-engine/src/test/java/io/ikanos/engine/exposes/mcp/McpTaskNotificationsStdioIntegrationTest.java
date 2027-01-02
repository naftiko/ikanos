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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import java.io.ByteArrayOutputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;
import java.util.function.Predicate;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Task status notifications (SEP-2663) on a {@code subscriptions/listen} subscription (MCP
 * 2026-07-28) over stdio, served by Restlet's stdio connector, where every subscription shares
 * stdout with the responses: messages are told apart by their subscription ID, and a client ends
 * a subscription with {@code notifications/cancelled}.
 */
class McpTaskNotificationsStdioIntegrationTest {

    private static final String TASKS = "io.modelcontextprotocol/tasks";
    private static final String KEY = "io.modelcontextprotocol/subscriptionId";
    private static final ObjectMapper JSON = IkanosMappers.json();

    private McpServerAdapter adapter;
    private McpStdioSession session;
    private LateResponse output;
    private int nextId = 1000;

    @BeforeEach
    void start() throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Departure clearance"
                  description: "Task notifications over stdio"
                capability:
                  aggregates:
                  - namespace: departure
                    flows:
                      clear-for-departure:
                        description: Ask the duty officer to clear a voyage for departure.
                        semantics:
                          interaction:
                            mode: task
                        inputParameters:
                          voyageId:
                            type: string
                            description: Voyage to clear
                        steps:
                          - name: "confirm"
                            type: elicit
                            message: Clear the voyage for departure?
                            fields:
                              confirmed:
                                type: boolean
                                description: Whether the duty officer clears it
                        mappings:
                        - target: confirmed
                          value: $.confirm.confirmed
                        outputParameters:
                          confirmed:
                            type: boolean
                  exposes:
                  - type: mcp
                    transport: stdio
                    namespace: shipyard-ops
                    description: Shipyard operations.
                    tools:
                      clear-for-departure:
                        description: Clear a voyage for departure.
                        ref: departure.clear-for-departure
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                      mode: memory
                """.formatted(VersionHelper.getSchemaVersion());
        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
        for (ServerAdapter server : new Capability(spec).getServerAdapters()) {
            if (server instanceof McpServerAdapter mcp) {
                adapter = mcp;
            }
        }
        session = new McpStdioSession(adapter, stream -> output = new LateResponse(stream));
    }

    @AfterEach
    void stop() throws Exception {
        session.close();
    }

    @Test
    void aSubscriptionShouldCarryItsIdAndEndWithTheRequestsResponse() throws Exception {
        completeTheTaskOfASubscription(false);
    }

    /** The response to {@code tasks/update} may come after everything the subscription sends. */
    @Test
    void aSubscriptionShouldEndTheSameWhenTheUpdateIsAnsweredLast() throws Exception {
        completeTheTaskOfASubscription(true);
    }

    private void completeTheTaskOfASubscription(boolean updateAnsweredLast) throws Exception {
        String taskId = createTask();
        int listenId = send("subscriptions/listen",
                "{\"notifications\":{\"taskIds\":[\"" + taskId + "\"]}}");

        JsonNode ack = take(message -> message.path("method").asString("")
                .equals("notifications/subscriptions/acknowledged"));
        assertEquals(listenId, ack.path("params").path("_meta").path(KEY).asInt());
        assertEquals(taskId, ack.path("params").path("notifications").path("taskIds").path(0)
                .asString());
        take(status("input_required"));

        if (updateAnsweredLast) {
            output.holdUntilToldTheStreamEnded(nextId);
        }
        int updateId = send("tasks/update", "{\"taskId\":\"" + taskId
                + "\",\"inputResponses\":{\"steps/confirm\":{\"action\":\"accept\","
                + "\"content\":{\"confirmed\":true}}}}");

        // The update's response and the subscription's messages share stdout, in any order.
        JsonNode completed = null;
        JsonNode updated = null;
        JsonNode end = null;
        JsonNode cancelled = null;
        while (completed == null || updated == null || end == null) {
            JsonNode message = take(any -> true);
            if (status("completed").test(message)) {
                completed = message;
            } else if (message.path("id").asInt(-1) == updateId) {
                updated = message;
            } else if (message.path("id").asInt(-1) == listenId) {
                assertNotNull(completed, "The request is answered after the last notification");
                end = message;
            } else if (isCancelled(message)) {
                assertNotNull(end, "The client is told after the request is answered");
                assertNull(cancelled, "Once only");
                cancelled = message;
            }
        }
        assertEquals(listenId, completed.path("params").path("_meta").path(KEY).asInt());
        assertTrue(end.has("result"), "Every task ended: the request is answered");
        assertEquals("complete", end.path("result").path("resultType").asString());
        awaitNoStream();
        if (cancelled == null) {
            cancelled = take(McpTaskNotificationsStdioIntegrationTest::isCancelled);
        }
        assertToldTheStreamEnded(cancelled, listenId, "Every task of the subscription has ended");
    }

    @Test
    void aSubscriptionToNoTaskShouldBeToldEndedAfterItsResponse() throws Exception {
        int listenId = send("subscriptions/listen",
                "{\"notifications\":{\"taskIds\":[\"no-such-task\"]}}");

        JsonNode end = take(message -> message.path("id").asInt(-1) == listenId);

        assertEquals("complete", end.path("result").path("resultType").asString());
        assertToldTheStreamEnded(listenId, "The subscription names no task of this caller");
    }

    @Test
    void aSubscriptionShouldBeToldEndedWhenTheServerStopsIt() throws Exception {
        String taskId = createTask();
        int listenId = send("subscriptions/listen",
                "{\"notifications\":{\"taskIds\":[\"" + taskId + "\"]}}");
        take(status("input_required"));

        adapter.getTaskNotifications().endAll(java.time.Duration.ofSeconds(5));

        take(message -> message.path("id").asInt(-1) == listenId);
        assertToldTheStreamEnded(listenId, "The server is stopping");
    }

    @Test
    void aCancelledSubscriptionShouldSendNothingMore() throws Exception {
        String taskId = createTask();
        int listenId = send("subscriptions/listen",
                "{\"notifications\":{\"taskIds\":[\"" + taskId + "\"]}}");
        take(status("input_required"));

        notify("notifications/cancelled", "{\"requestId\":" + listenId + "}");
        awaitNoStream();
        int updateId = send("tasks/update", "{\"taskId\":\"" + taskId
                + "\",\"inputResponses\":{\"steps/confirm\":{\"action\":\"accept\","
                + "\"content\":{\"confirmed\":true}}}}");
        take(message -> message.path("id").asInt(-1) == updateId);

        String late = session.poll(500);
        assertTrue(late == null || !JSON.readTree(late).path("params").path("_meta").has(KEY),
                "No notification after the client cancelled: " + late);
        assertTrue(late == null || !late.contains("notifications/cancelled"),
                "The client ended it: there is nothing to tell it: " + late);
    }

    /**
     * MCP 2026-07-28: the server sends exactly one {@code notifications/cancelled} naming the
     * listen request when it ends the stream, after the closing result, which Restlet's stdio
     * connector does not.
     */
    private void assertToldTheStreamEnded(int listenId, String reason) throws Exception {
        assertToldTheStreamEnded(take(McpTaskNotificationsStdioIntegrationTest::isCancelled),
                listenId, reason);
    }

    private void assertToldTheStreamEnded(JsonNode cancelled, int listenId, String reason)
            throws Exception {
        assertEquals(listenId, cancelled.path("params").path("requestId").asInt(-1));
        assertEquals(reason, cancelled.path("params").path("reason").asString());
        String more = session.poll(500);
        assertTrue(more == null || !more.contains("notifications/cancelled"),
                "Once only: " + more);
    }

    private String createTask() throws Exception {
        int id = send("tools/call",
                "{\"name\":\"clear-for-departure\",\"arguments\":{\"voyageId\":\"VOY-2026-052\"}}");
        String taskId = take(message -> message.path("id").asInt(-1) == id)
                .path("result").path("taskId").asString(null);
        assertNotNull(taskId);
        return taskId;
    }

    private int send(String method, String paramsJson) throws Exception {
        int id = nextId++;
        write(method, paramsJson, id);
        return id;
    }

    private void notify(String method, String paramsJson) throws Exception {
        write(method, paramsJson, null);
    }

    private void write(String method, String paramsJson, Integer id) throws Exception {
        ObjectNode params = (ObjectNode) JSON.readTree(paramsJson);
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion", ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        ObjectNode capabilities = meta.putObject("io.modelcontextprotocol/clientCapabilities");
        capabilities.putObject("elicitation");
        capabilities.putObject("extensions").putObject(TASKS);
        ObjectNode message = JSON.createObjectNode();
        message.put("jsonrpc", "2.0");
        if (id != null) {
            message.put("id", id);
        }
        message.put("method", method);
        message.set("params", params);
        session.send(JSON.writeValueAsString(message));
    }

    /** The next message that matches, skipping the others. */
    private JsonNode take(Predicate<JsonNode> matches) throws Exception {
        while (true) {
            JsonNode message = session.next();
            if (matches.test(message)) {
                return message;
            }
        }
    }

    /**
     * The server's output, which can hold one response back until the client was told that a stream
     * ended: the server answers from several threads, so that order happens, but rarely. When the
     * server writes in that order by itself, the response is passed on as it comes.
     */
    private static final class LateResponse extends FilterOutputStream {
        private final ByteArrayOutputStream line = new ByteArrayOutputStream();
        private int heldId = -1;
        private byte[] held;
        private boolean told;

        LateResponse(OutputStream out) {
            super(out);
        }

        synchronized void holdUntilToldTheStreamEnded(int id) {
            heldId = id;
            told = false;
        }

        @Override
        public synchronized void write(int b) throws IOException {
            line.write(b);
            if (b != '\n') {
                return;
            }
            byte[] bytes = line.toByteArray();
            line.reset();
            JsonNode message = JSON.readTree(new String(bytes, StandardCharsets.UTF_8));
            told |= isCancelled(message);
            if (!told && heldId >= 0 && message.path("id").asInt(-1) == heldId) {
                held = bytes;
                heldId = -1;
                return;
            }
            out.write(bytes);
            if (held != null && told) {
                out.write(held);
                held = null;
            }
        }

        @Override
        public synchronized void write(byte[] bytes, int offset, int length) throws IOException {
            for (int i = offset; i < offset + length; i++) {
                write(bytes[i]);
            }
        }
    }

    private static boolean isCancelled(JsonNode message) {
        return "notifications/cancelled".equals(message.path("method").asString(""));
    }

    private static Predicate<JsonNode> status(String status) {
        return message -> "notifications/tasks".equals(message.path("method").asString(""))
                && status.equals(message.path("params").path("status").asString(""));
    }

    private void awaitNoStream() throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (adapter.getTaskNotifications().openStreams() > 0
                && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertEquals(0, adapter.getTaskNotifications().openStreams());
    }
}
