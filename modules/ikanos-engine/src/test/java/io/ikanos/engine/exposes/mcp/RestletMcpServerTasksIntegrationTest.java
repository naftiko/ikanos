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
 * Tasks (SEP-2663) on the Restlet MCP server ({@link RestletMcpServer}, #838), under the {@code
 * memory} durability mode: a task tool answers with a task when the request declares the
 * extension, {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel} follow it, and a task
 * that asks for input waits in {@code input_required}.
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
                  description: "Tasks test"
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
    void aTaskToolShouldAnswerWithATask() throws Exception {
        try (Server server = new Server(capability(MEMORY))) {
            JsonNode created = server.send("tools/call", "clear-for-departure", clear(), true);

            assertEquals("task", created.path("resultType").asString(), created.toString());
            assertEquals("working", created.path("status").asString());
            assertEquals(32, created.path("taskId").asString().length());
            assertTrue(created.path("ttlMs").isNull(), created.toString());
            assertTrue(created.path("pollIntervalMs").asLong() > 0, created.toString());
        }
    }

    @Test
    void tasksGetShouldReturnTheResultOnceTheTaskEnds() throws Exception {
        try (Server server = new Server(capability(MEMORY))) {
            String taskId = server.send("tools/call", "clear-for-departure", clear(), true)
                    .path("taskId").asString();
            JsonNode ended = server.awaitEnd(taskId);

            assertEquals("completed", ended.path("status").asString(), ended.toString());
            assertEquals("complete", ended.path("resultType").asString());
            assertTrue(ended.path("result").toString().contains("cleared"), ended.toString());
            assertFalse(ended.has("pollIntervalMs"));
        }
    }

    @Test
    void aCallThatDoesNotDeclareTasksShouldAnswerSynchronously() throws Exception {
        try (Server server = new Server(capability(MEMORY))) {
            JsonNode answer = server.send("tools/call", "clear-for-departure", clear(), false);

            assertEquals("complete", answer.path("resultType").asString(), answer.toString());
            assertFalse(answer.has("taskId"));
        }
    }

    @Test
    void anUnknownTaskShouldGetAnInvalidParamsError() throws Exception {
        try (Server server = new Server(capability(MEMORY))) {
            for (String method : new String[] {"tasks/get", "tasks/update", "tasks/cancel"}) {
                ObjectNode params = task("unknown");
                if ("tasks/update".equals(method)) {
                    // Restlet checks that the answers are an object before it looks for the task
                    params.putObject("inputResponses");
                }
                JsonNode error = server.send(method, null, params, true);

                assertEquals(-32602, error.path("code").asInt(), method + error);
            }
        }
    }

    @Test
    void aTaskShouldBeCancelled() throws Exception {
        try (Server server = new Server(capability(MEMORY))) {
            // a task that waits for an answer is not over, so it can be cancelled
            String taskId = server.send("tools/call", "book-and-confirm", book(), true)
                    .path("taskId").asString();
            server.awaitStatus(taskId, "input_required");
            JsonNode ack = server.send("tasks/cancel", null, task(taskId), true);
            assertEquals("complete", ack.path("resultType").asString(), ack.toString());

            JsonNode cancelled = server.awaitStatus(taskId, "cancelled");

            assertEquals("cancelled", cancelled.path("status").asString(), cancelled.toString());
        }
    }

    @Test
    void aTaskThatAsksShouldWaitForItsAnswerAndBookOnce() throws Exception {
        try (Server server = new Server(capability(MEMORY))) {
            bookings.set(0);
            String taskId = server.send("tools/call", "book-and-confirm", book(), true)
                    .path("taskId").asString();
            JsonNode waiting = server.awaitStatus(taskId, "input_required");
            assertEquals("Keep the booked slot?", waiting.path("inputRequests")
                    .path(KEY).path("params").path("message").asString(), waiting.toString());

            ObjectNode update = task(taskId);
            update.putObject("inputResponses").set(KEY, JSON.readTree(ACCEPT));
            JsonNode ack = server.send("tasks/update", null, update, true);
            assertEquals("complete", ack.path("resultType").asString(), ack.toString());
            JsonNode done = server.awaitEnd(taskId);

            assertEquals(1, bookings.get(), "The slot is booked once");
            assertEquals("completed", done.path("status").asString(), done.toString());
        }
    }

    /**
     * {@code tasks/get}, {@code tasks/update} and {@code tasks/cancel} need the tasks extension in
     * the request's {@code clientCapabilities}: without it, -32021 names the extension (ext-tasks,
     * Protocol Errors), and the task is not shown.
     */
    @Test
    void taskMethodsShouldNeedTheTasksExtension() throws Exception {
        try (Server server = new Server(capability(MEMORY))) {
            String taskId = server.send("tools/call", "clear-for-departure", clear(), true)
                    .path("taskId").asString();
            for (String method : new String[] {"tasks/get", "tasks/update", "tasks/cancel"}) {
                ObjectNode params = task(taskId);
                if ("tasks/update".equals(method)) {
                    params.putObject("inputResponses");
                }

                JsonNode error = server.send(method, null, params, false);

                assertEquals(-32021, error.path("code").asInt(), method + error);
                assertTrue(error.path("data").path("requiredCapabilities").path("extensions")
                        .has(TASKS), method + error);
            }
        }
    }

    /**
     * Under {@code local}, with a {@code retention}, a task carries that {@code ttlMs}, and a task
     * that asks resumes with its answer.
     */
    @Test
    void aTaskShouldCarryTheRetentionAndResumeUnderLocal(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) throws Exception {
        try (Server server = new Server(capability(local(dir.resolve("restlet"))))) {
            bookings.set(0);
            JsonNode started = server.send("tools/call", "book-and-confirm", book(), true);
            String taskId = started.path("taskId").asString();
            server.awaitStatus(taskId, "input_required");
            ObjectNode update = task(taskId);
            update.putObject("inputResponses").set(KEY, JSON.readTree(ACCEPT));
            server.send("tasks/update", null, update, true);
            JsonNode done = server.awaitEnd(taskId);

            assertEquals(3_600_000L, started.path("ttlMs").asLong(), started.toString());
            assertEquals("completed", done.path("status").asString(), done.toString());
        }
    }

    /** The control adapter's durability under {@code local}, kept in the given file. */
    private static String local(java.nio.file.Path path) {
        return "    durability:\n      mode: local\n      retention: PT1H\n      store:\n"
                + "        path: \"" + path.toString().replace(java.io.File.separatorChar, '/') + "\"\n";
    }

    @Test
    void serverDiscoverShouldAdvertiseTasksOnlyWhenTheyCanBeServed() throws Exception {
        try (Server durable = new Server(capability(MEMORY));
                Server none = new Server(capability(""))) {
            JsonNode withDurability = durable.send("server/discover", null,
                    JSON.createObjectNode(), false).path("capabilities").path("extensions");
            JsonNode without = none.send("server/discover", null,
                    JSON.createObjectNode(), false).path("capabilities").path("extensions");

            assertTrue(withDurability.has(TASKS), withDurability.toString());
            assertFalse(without.has(TASKS), without.toString());
        }
    }

    @Test
    void aTaskShouldBelongToTheCallerThatStartedIt() throws Exception {
        try (Server server = new Server(capability(MEMORY))) {
            String taskId = server.send("tools/call", "book-and-confirm", book(), true,
                    "agent-a").path("taskId").asString();
            // its creator finds it, whatever is asked
            JsonNode own = server.send("tasks/get", null, task(taskId), true, "agent-a");
            assertEquals(taskId, own.path("taskId").asString(), own.toString());
            // another caller does not, and cannot answer or cancel it
            ObjectNode answer = task(taskId);
            answer.putObject("inputResponses").set(KEY, JSON.readTree(ACCEPT));
            for (JsonNode refused : new JsonNode[] {
                    server.send("tasks/get", null, task(taskId), true, "agent-b"),
                    server.send("tasks/update", null, answer, true, "agent-b"),
                    server.send("tasks/cancel", null, task(taskId), true, "agent-b")}) {
                assertEquals(-32602, refused.path("code").asInt(), refused.toString());
                assertEquals("Task not found", refused.path("message").asString());
            }
            // and it still waits for the answer of its owner
            assertEquals("input_required", server.awaitStatus(taskId, "input_required")
                    .path("status").asString());
        }
    }

    /** A started adapter and its requests. */
    private static final class Server implements AutoCloseable {
        final McpServerAdapter adapter;
        final int port;

        Server(String yaml) throws Exception {
            IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
            McpServerSpec serverSpec =
                    (McpServerSpec) spec.getCapability().getExposes().getFirst();
            try (ServerSocket socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            serverSpec.setPort(port);
            serverSpec.setAddress("127.0.0.1");
            adapter = RestletMcpServerIntegrationTest.build(spec);
            adapter.start();
        }

        @Override
        public void close() throws Exception {
            adapter.stop();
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
