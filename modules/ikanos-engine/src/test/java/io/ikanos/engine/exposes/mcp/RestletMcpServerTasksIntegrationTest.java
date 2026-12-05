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
import java.time.Duration;
import java.time.Instant;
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
 * Tasks (SEP-2663) on the Restlet MCP server ({@link RestletMcpServer}, #838) against the default
 * one, under the {@code memory} durability mode: a task tool answers with a task when the request
 * declares the extension, {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel} follow
 * it, and a task that asks for input waits in {@code input_required}. The task ID and the times
 * are the only fields that differ between the two servers.
 */
class RestletMcpServerTasksIntegrationTest {

    private static final ObjectMapper JSON = IkanosMappers.lenientJson();
    private static final String VERSION = ProtocolDispatcher.MCP_PROTOCOL_VERSION;
    private static final String TASKS = "io.modelcontextprotocol/tasks";
    private static final String KEY = "steps/confirm";
    private static final String ACCEPT =
            "{\"action\":\"accept\",\"content\":{\"confirmed\":true}}";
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

    private String capability(String durability) {
        return """
                ikanos: "%s"
                info:
                  title: "Departure clearance"
                  description: "Tasks parity test"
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
                      clear-for-departure:
                        description: Clear a voyage for departure.
                        semantics:
                          interaction:
                            mode: task
                        inputParameters:
                          voyageId:
                            type: string
                            description: Voyage to clear
                        outputParameters:
                          voyageId:
                            type: string
                            value: "{{voyageId}}"
                          status:
                            type: string
                            value: cleared
                      book-and-confirm:
                        description: Book a slot, then ask the duty officer to confirm.
                        semantics:
                          interaction:
                            mode: task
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
                    trust:
                      mode: forwarded
                      agentIdentityHeader: X-Agent-Id
                      trustedNetworks: ["127.0.0.0/8", "::1/128"]
                    tools:
                      clear-for-departure:
                        description: Clear a voyage for departure.
                        ref: departure.clear-for-departure
                      book-and-confirm:
                        description: Book a slot, then confirm it.
                        ref: departure.book-and-confirm
                  - type: control
                    address: localhost
                    port: 0
                %s
                """.formatted(VersionHelper.getSchemaVersion(), upstreamPort, durability);
    }

    private static final String MEMORY = "    durability:\n      mode: memory\n";

    private static ObjectNode clear() {
        return JSON.createObjectNode().put("name", "clear-for-departure")
                .set("arguments", JSON.createObjectNode().put("voyageId", "VOY-1"));
    }

    private static ObjectNode book() {
        return JSON.createObjectNode().put("name", "book-and-confirm")
                .set("arguments", JSON.createObjectNode());
    }

    private static ObjectNode task(String taskId) {
        return JSON.createObjectNode().put("taskId", taskId);
    }

    @Test
    void aTaskToolShouldAnswerWithATaskLikeTheDefaultServer() throws Exception {
        try (Servers servers = new Servers(capability(MEMORY))) {
            JsonNode onRestlet = servers.restlet.send("tools/call", "clear-for-departure",
                    clear(), true);
            JsonNode onDefault = servers.standard.send("tools/call", "clear-for-departure",
                    clear(), true);

            assertEquals("task", onRestlet.path("resultType").asString(), onRestlet.toString());
            assertEquals("working", onRestlet.path("status").asString());
            assertEquals(32, onRestlet.path("taskId").asString().length());
            assertTrue(onRestlet.path("ttlMs").isNull(), onRestlet.toString());
            assertTrue(onRestlet.path("pollIntervalMs").asLong() > 0, onRestlet.toString());
            assertEquals(masked(onDefault), masked(onRestlet));
        }
    }

    @Test
    void tasksGetShouldReturnTheSameResultOnceTheTaskEnds() throws Exception {
        try (Servers servers = new Servers(capability(MEMORY))) {
            JsonNode[] ended = new JsonNode[2];
            Server[] both = {servers.restlet, servers.standard};
            for (int i = 0; i < 2; i++) {
                String taskId = both[i].send("tools/call", "clear-for-departure", clear(), true)
                        .path("taskId").asString();
                ended[i] = both[i].awaitEnd(taskId);
            }

            assertEquals("completed", ended[0].path("status").asString(), ended[0].toString());
            assertEquals("complete", ended[0].path("resultType").asString());
            assertTrue(ended[0].path("result").toString().contains("cleared"),
                    ended[0].toString());
            assertFalse(ended[0].has("pollIntervalMs"));
            assertEquals(masked(ended[1]), masked(ended[0]));
        }
    }

    @Test
    void aCallThatDoesNotDeclareTasksShouldAnswerSynchronously() throws Exception {
        try (Servers servers = new Servers(capability(MEMORY))) {
            JsonNode onRestlet = servers.restlet.send("tools/call", "clear-for-departure",
                    clear(), false);
            JsonNode onDefault = servers.standard.send("tools/call", "clear-for-departure",
                    clear(), false);

            assertEquals("complete", onRestlet.path("resultType").asString(),
                    onRestlet.toString());
            assertFalse(onRestlet.has("taskId"));
            assertEquals(onDefault, onRestlet);
        }
    }

    @Test
    void anUnknownTaskShouldGetTheSameError() throws Exception {
        try (Servers servers = new Servers(capability(MEMORY))) {
            for (String method : new String[] {"tasks/get", "tasks/update", "tasks/cancel"}) {
                ObjectNode params = task("unknown");
                if ("tasks/update".equals(method)) {
                    // Restlet checks that the answers are an object before it looks for the task
                    params.putObject("inputResponses");
                }
                JsonNode onRestlet = servers.restlet.send(method, null, params.deepCopy(), true);
                JsonNode onDefault = servers.standard.send(method, null, params, true);

                assertEquals(-32602, onRestlet.path("code").asInt(), method + onRestlet);
                assertEquals(onDefault, onRestlet, method);
            }
        }
    }

    @Test
    void aTaskShouldBeCancelledLikeOnTheDefaultServer() throws Exception {
        try (Servers servers = new Servers(capability(MEMORY))) {
            JsonNode[] cancelled = new JsonNode[2];
            Server[] both = {servers.restlet, servers.standard};
            for (int i = 0; i < 2; i++) {
                // a task that waits for an answer is not over, so it can be cancelled
                String taskId = both[i].send("tools/call", "book-and-confirm", book(), true)
                        .path("taskId").asString();
                both[i].awaitStatus(taskId, "input_required");
                JsonNode ack = both[i].send("tasks/cancel", null, task(taskId), true);
                assertEquals("complete", ack.path("resultType").asString(), ack.toString());
                cancelled[i] = both[i].awaitStatus(taskId, "cancelled");
            }

            assertEquals(masked(cancelled[1]), masked(cancelled[0]));
        }
    }

    @Test
    void aTaskThatAsksShouldWaitForItsAnswerAndBookOnce() throws Exception {
        try (Servers servers = new Servers(capability(MEMORY))) {
            JsonNode[] done = new JsonNode[2];
            JsonNode[] waiting = new JsonNode[2];
            Server[] both = {servers.restlet, servers.standard};
            for (int i = 0; i < 2; i++) {
                bookings.set(0);
                String taskId = both[i].send("tools/call", "book-and-confirm", book(), true)
                        .path("taskId").asString();
                waiting[i] = both[i].awaitStatus(taskId, "input_required");
                assertEquals("Keep the booked slot?", waiting[i].path("inputRequests")
                        .path(KEY).path("params").path("message").asString(),
                        waiting[i].toString());

                ObjectNode update = task(taskId);
                update.putObject("inputResponses").set(KEY, JSON.readTree(ACCEPT));
                JsonNode ack = both[i].send("tasks/update", null, update, true);
                assertEquals("complete", ack.path("resultType").asString(), ack.toString());
                done[i] = both[i].awaitEnd(taskId);
                assertEquals(1, bookings.get(), "The slot is booked once, server " + i);
            }

            assertEquals("completed", done[0].path("status").asString(), done[0].toString());
            assertEquals(masked(waiting[1]), masked(waiting[0]));
            assertEquals(masked(done[1]), masked(done[0]));
        }
    }

    /**
     * {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel} need the tasks extension in
     * the request's {@code clientCapabilities}: without it, -32021 names the extension (ext-tasks,
     * Protocol Errors), and the task is not shown.
     */
    @Test
    void taskMethodsShouldNeedTheTasksExtensionOnTheRestletServer() throws Exception {
        try (Servers servers = new Servers(capability(MEMORY))) {
            String taskId = servers.restlet.send("tools/call", "clear-for-departure", clear(),
                    true).path("taskId").asString();
            for (String method : new String[] {"tasks/get", "tasks/update", "tasks/cancel"}) {
                ObjectNode params = task(taskId);
                if ("tasks/update".equals(method)) {
                    params.putObject("inputResponses");
                }

                JsonNode error = servers.restlet.send(method, null, params, false);

                assertEquals(-32021, error.path("code").asInt(), method + error);
                assertTrue(error.path("data").path("requiredCapabilities").path("extensions")
                        .has(TASKS), method + error);
            }
        }
    }

    /**
     * Under {@code local}, with a {@code retention}, a task carries the same {@code ttlMs} on both
     * servers, and a task that asks resumes with its answer the same way.
     */
    @Test
    void aTaskShouldMatchTheDefaultServerUnderLocalWithARetention(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        Server[] both = {new Server(capability(local(dir.resolve("restlet"))), true), null};
        try {
            both[1] = new Server(capability(local(dir.resolve("standard"))), false);
            JsonNode[] started = new JsonNode[2];
            JsonNode[] done = new JsonNode[2];
            for (int i = 0; i < 2; i++) {
                bookings.set(0);
                started[i] = both[i].send("tools/call", "book-and-confirm", book(), true);
                String taskId = started[i].path("taskId").asString();
                both[i].awaitStatus(taskId, "input_required");
                ObjectNode update = task(taskId);
                update.putObject("inputResponses").set(KEY, JSON.readTree(ACCEPT));
                both[i].send("tasks/update", null, update, true);
                done[i] = both[i].awaitEnd(taskId);
            }

            assertEquals(3_600_000L, started[0].path("ttlMs").asLong(), started[0].toString());
            assertEquals(masked(started[1]), masked(started[0]));
            assertEquals("completed", done[0].path("status").asString(), done[0].toString());
            assertEquals(masked(done[1]), masked(done[0]));
        } finally {
            both[0].adapter.stop();
            if (both[1] != null) {
                both[1].adapter.stop();
            }
        }
    }

    /** The control adapter's durability under {@code local}, kept in the given file. */
    private static String local(java.nio.file.Path path) {
        return "    durability:\n      mode: local\n      retention: PT1H\n      store:\n"
                + "        path: \"" + path.toString().replace(java.io.File.separatorChar, '/') + "\"\n";
    }

    @Test
    void serverDiscoverShouldAdvertiseTasksOnlyWhenTheyCanBeServed() throws Exception {
        try (Servers durable = new Servers(capability(MEMORY));
                Servers none = new Servers(capability(""))) {
            JsonNode onRestlet = durable.restlet.send("server/discover", null,
                    JSON.createObjectNode(), false).path("capabilities").path("extensions");
            JsonNode onDefault = durable.standard.send("server/discover", null,
                    JSON.createObjectNode(), false).path("capabilities").path("extensions");
            JsonNode without = none.restlet.send("server/discover", null,
                    JSON.createObjectNode(), false).path("capabilities").path("extensions");

            assertTrue(onRestlet.has(TASKS), onRestlet.toString());
            assertEquals(onDefault, onRestlet);
            assertFalse(without.has(TASKS), without.toString());
        }
    }

    @Test
    void aTaskShouldBelongToTheCallerThatStartedItOnBothServers() throws Exception {
        try (Servers servers = new Servers(capability(MEMORY))) {
            Server[] both = {servers.restlet, servers.standard};
            for (int i = 0; i < 2; i++) {
                String taskId = both[i].send("tools/call", "book-and-confirm", book(), true,
                        "agent-a").path("taskId").asString();
                // its creator finds it, whatever is asked
                JsonNode own = both[i].send("tasks/get", null, task(taskId), true, "agent-a");
                assertEquals(taskId, own.path("taskId").asString(), "server " + i + own);
                // another caller does not, and cannot answer or cancel it
                ObjectNode answer = task(taskId);
                answer.putObject("inputResponses").set(KEY, JSON.readTree(ACCEPT));
                for (JsonNode refused : new JsonNode[] {
                        both[i].send("tasks/get", null, task(taskId), true, "agent-b"),
                        both[i].send("tasks/update", null, answer, true, "agent-b"),
                        both[i].send("tasks/cancel", null, task(taskId), true, "agent-b")}) {
                    assertEquals(-32602, refused.path("code").asInt(), "server " + i + refused);
                    assertEquals("Task not found", refused.path("message").asString());
                }
                // and it still waits for the answer of its owner
                assertEquals("input_required", both[i].awaitStatus(taskId, "input_required")
                        .path("status").asString());
            }
        }
    }

    /** A task's result without the ID and the times, which differ from one task to the next. */
    private static JsonNode masked(JsonNode result) {
        ObjectNode copy = (ObjectNode) result.deepCopy();
        for (String field : new String[] {"taskId", "createdAt", "lastUpdatedAt"}) {
            if (copy.has(field)) {
                copy.put(field, "masked");
            }
        }
        return copy;
    }

    /** Both servers on the same capability. */
    private static final class Servers implements AutoCloseable {
        final Server restlet;
        final Server standard;

        Servers(String yaml) throws Exception {
            restlet = new Server(yaml, true);
            try {
                standard = new Server(yaml, false);
            } catch (Exception | Error e) {
                restlet.adapter.stop();
                throw e;
            }
        }

        @Override
        public void close() throws Exception {
            try {
                restlet.adapter.stop();
            } finally {
                standard.adapter.stop();
            }
        }
    }

    /** A started adapter and its requests. */
    private static final class Server {
        final McpServerAdapter adapter;
        final int port;

        Server(String yaml, boolean onRestlet) throws Exception {
            IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
            McpServerSpec serverSpec =
                    (McpServerSpec) spec.getCapability().getExposes().getFirst();
            try (ServerSocket socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            serverSpec.setPort(port);
            serverSpec.setAddress("127.0.0.1");
            adapter = RestletMcpServerIntegrationTest.build(spec, onRestlet);
            adapter.start();
        }

        /** The task now, once its status is the one expected. */
        JsonNode awaitStatus(String taskId, String status) throws Exception {
            return await(taskId, task -> status.equals(task.path("status").asString()));
        }

        /** The task once it has ended. */
        JsonNode awaitEnd(String taskId) throws Exception {
            return await(taskId, task -> {
                String status = task.path("status").asString();
                return !"working".equals(status) && !"input_required".equals(status);
            });
        }

        private JsonNode await(String taskId, java.util.function.Predicate<JsonNode> reached)
                throws Exception {
            Instant deadline = Instant.now().plus(Duration.ofSeconds(10));
            JsonNode task = null;
            while (Instant.now().isBefore(deadline)) {
                task = send("tasks/get", null, task(taskId), true);
                if (reached.test(task)) {
                    return task;
                }
                Thread.sleep(20);
            }
            throw new AssertionError("Task " + taskId + " did not get there: " + task);
        }

        /** The result of a request, or its error, without {@code _meta}. */
        JsonNode send(String method, String name, ObjectNode params, boolean declareTasks)
                throws Exception {
            return send(method, name, params, declareTasks, "agent-a");
        }

        /** As {@code agent}, the identity a trusted gateway forwards. */
        JsonNode send(String method, String name, ObjectNode params, boolean declareTasks,
                String agent) throws Exception {
            ObjectNode meta = params.putObject("_meta");
            meta.put("io.modelcontextprotocol/protocolVersion", VERSION);
            ObjectNode capabilities =
                    meta.putObject("io.modelcontextprotocol/clientCapabilities");
            capabilities.putObject("elicitation");
            if (declareTasks) {
                capabilities.putObject("extensions").putObject(TASKS);
            }
            ObjectNode request = JSON.createObjectNode().put("jsonrpc", "2.0").put("id", 1)
                    .put("method", method);
            request.set("params", params);
            HttpRequest.Builder http = HttpRequest
                    .newBuilder(URI.create("http://127.0.0.1:" + port + "/"))
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json, text/event-stream")
                    .header("MCP-Protocol-Version", VERSION).header("Mcp-Method", method)
                    .header("X-Agent-Id", agent)
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(request)));
            String named = name != null ? name : params.path("taskId").asString(null);
            if (named != null) {
                http.header("Mcp-Name", named);
            }
            JsonNode response = JSON.readTree(
                    CLIENT.send(http.build(), HttpResponse.BodyHandlers.ofString()).body());
            if (response.has("error")) {
                return response.path("error");
            }
            ObjectNode result = (ObjectNode) response.path("result");
            result.remove("_meta");
            return result;
        }

        private static ObjectNode task(String taskId) {
            return JSON.createObjectNode().put("taskId", taskId);
        }
    }
}
