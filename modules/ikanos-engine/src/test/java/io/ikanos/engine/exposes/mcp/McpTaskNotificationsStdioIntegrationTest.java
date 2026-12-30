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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.ikanos.Capability;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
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
        session = new McpStdioSession(adapter);
    }

    @AfterEach
    void stop() throws Exception {
        session.close();
    }

    @Test
    void aSubscriptionShouldCarryItsIdAndEndWithTheRequestsResponse() throws Exception {
        String taskId = createTask();
        int listenId = send("subscriptions/listen",
                "{\"notifications\":{\"taskIds\":[\"" + taskId + "\"]}}");

        JsonNode ack = take(message -> message.path("method").asString("")
                .equals("notifications/subscriptions/acknowledged"));
        assertEquals(listenId, ack.path("params").path("_meta").path(KEY).asInt());
        assertEquals(taskId, ack.path("params").path("notifications").path("taskIds").path(0)
                .asString());
        take(status("input_required"));

        int updateId = send("tasks/update", "{\"taskId\":\"" + taskId
                + "\",\"inputResponses\":{\"steps/confirm\":{\"action\":\"accept\","
                + "\"content\":{\"confirmed\":true}}}}");

        // The update's response and the subscription's messages share stdout, in any order.
        JsonNode completed = null;
        JsonNode updated = null;
        JsonNode end = null;
        while (completed == null || updated == null || end == null) {
            JsonNode message = take(any -> true);
            if (status("completed").test(message)) {
                completed = message;
            } else if (message.path("id").asInt(-1) == updateId) {
                updated = message;
            } else if (message.path("id").asInt(-1) == listenId) {
                assertNotNull(completed, "The request is answered after the last notification");
                end = message;
            }
        }
        assertEquals(listenId, completed.path("params").path("_meta").path(KEY).asInt());
        assertTrue(end.has("result"), "Every task ended: the request is answered");
        assertEquals("complete", end.path("result").path("resultType").asString());
        awaitNoStream();
        assertToldTheStreamEnded(listenId);
    }

    @Test
    void aSubscriptionToNoTaskShouldBeToldEndedAfterItsResponse() throws Exception {
        int listenId = send("subscriptions/listen",
                "{\"notifications\":{\"taskIds\":[\"no-such-task\"]}}");

        JsonNode end = take(message -> message.path("id").asInt(-1) == listenId);

        assertEquals("complete", end.path("result").path("resultType").asString());
        assertToldTheStreamEnded(listenId);
    }

    @Test
    void aSubscriptionShouldBeToldEndedWhenTheServerStopsIt() throws Exception {
        String taskId = createTask();
        int listenId = send("subscriptions/listen",
                "{\"notifications\":{\"taskIds\":[\"" + taskId + "\"]}}");
        take(status("input_required"));

        adapter.getTaskNotifications().endAll(java.time.Duration.ofSeconds(5));

        take(message -> message.path("id").asInt(-1) == listenId);
        assertToldTheStreamEnded(listenId);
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
     * listen request when it ends the stream, after the closing result. Restlet's stdio connector
     * sends it (restlet-framework-java#1811), with a reason of its own wording.
     */
    private void assertToldTheStreamEnded(int listenId) throws Exception {
        JsonNode cancelled = take(message -> "notifications/cancelled"
                .equals(message.path("method").asString("")));
        assertEquals(listenId, cancelled.path("params").path("requestId").asInt(-1));
        assertFalse(cancelled.path("params").path("reason").asString("").isBlank(),
                cancelled.toString());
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
