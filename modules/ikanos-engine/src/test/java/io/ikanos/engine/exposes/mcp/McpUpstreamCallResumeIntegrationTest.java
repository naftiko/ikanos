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

import java.io.IOException;
import java.net.ServerSocket;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;

import io.ikanos.Capability;
import io.ikanos.durable.ExecutionId;
import io.ikanos.engine.exposes.ServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Upstream calls of an MCP task cut off by a crash (#1520), on a store that outlives the
 * process: {@code local} (H2), where a second capability on the same file stands for the process
 * after a restart, and {@code distributed} (PostgreSQL), where a second replica takes the task
 * over once the first one's lease expired. In both, the first one stays stuck in the call, as a
 * process that died there would never answer.
 *
 * <p>A call cut off after it was sent is sent again only when it is idempotent; otherwise the tool
 * answers an error result naming the call ({@code interrupted-call}). A task that waited on an upstream MCP task polls that task
 * again and fetches its result, without calling the tool a second time.</p>
 */
public class McpUpstreamCallResumeIntegrationTest {

    private static final String TASKS = "io.modelcontextprotocol/tasks";
    /** A test key of 128 zero bits, shared by both replicas as the distributed mode requires. */
    private static final String SEALING_KEY =
            java.util.Base64.getEncoder().encodeToString(new byte[16]);
    private static final AtomicInteger SCHEMAS = new AtomicInteger();

    /** Where the task survives the first process. */
    enum Store {
        LOCAL, DISTRIBUTED
    }

    private static EmbeddedPostgres server;

    private final ObjectMapper yamlMapper = IkanosMappers.yaml();
    private final ObjectMapper jsonMapper = IkanosMappers.json();
    private final List<Capability> started = new ArrayList<>();

    private final AtomicInteger bookings = new AtomicInteger();
    private final AtomicInteger toolCalls = new AtomicInteger();
    private final AtomicInteger polls = new AtomicInteger();
    /** Counted down when the first call to hold is in flight. */
    private final CountDownLatch inFlight = new CountDownLatch(1);
    /** Releases the held call, once the test is over. */
    private final CountDownLatch release = new CountDownLatch(1);
    /** Hold the first booking open. */
    private volatile boolean holdBooking;
    /** Hold the first {@code tools/call} open. */
    private volatile boolean holdToolCall;
    /** Hold the first {@code tasks/get} open. */
    private volatile boolean holdPoll;
    /** The upstream answers {@code tools/call} with a task, which ends once this is set. */
    private volatile boolean taskDone;
    /** The tool's annotations in the upstream's {@code tools/list}. */
    private volatile String annotations = "{}";

    @TempDir
    Path directory;

    private Component upstream;
    private int port;
    private String url;

    @BeforeAll
    static void startDatabase() throws IOException {
        server = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopDatabase() throws IOException {
        if (server != null) {
            server.close();
        }
    }

    @BeforeEach
    void setUp() throws Exception {
        String schema = "resume_" + SCHEMAS.incrementAndGet();
        try (Connection c = server.getPostgresDatabase().getConnection();
                Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        }
        url = server.getJdbcUrl("postgres", "postgres") + "&currentSchema=" + schema;

        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, port);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attach("/slots", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        int n = bookings.incrementAndGet();
                        if (n == 1 && holdBooking) {
                            hold();
                        }
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{\"slotId\":\"slot-" + n + "\"}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                router.attach("/mcp", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        try {
                            JsonNode call = jsonMapper.readTree(request.getEntity().getText());
                            ObjectNode reply = jsonMapper.createObjectNode();
                            reply.put("jsonrpc", "2.0");
                            reply.set("id", call.get("id"));
                            reply.set("result", jsonMapper.readTree(
                                    answer(call.path("method").asString())));
                            response.setStatus(Status.SUCCESS_OK);
                            response.setEntity(reply.toString(), MediaType.APPLICATION_JSON);
                        } catch (IOException e) {
                            response.setStatus(Status.SERVER_ERROR_INTERNAL);
                        }
                    }
                });
                return router;
            }
        });
        upstream.start();
    }

    /** The upstream MCP server: one tool, answered with a task. */
    private String answer(String method) {
        return switch (method) {
            case "server/discover" -> "{\"supportedVersions\":[\"2026-07-28\"],"
                    + "\"capabilities\":{\"tools\":{}},\"serverInfo\":{\"name\":\"customs\","
                    + "\"version\":\"1\"},\"resultType\":\"complete\",\"ttlMs\":0,"
                    + "\"cacheScope\":\"private\"}";
            case "tools/list" -> "{\"tools\":[{\"name\":\"inspect\",\"inputSchema\":"
                    + "{\"type\":\"object\"},\"annotations\":" + annotations + "}],"
                    + "\"resultType\":\"complete\",\"ttlMs\":0,\"cacheScope\":\"private\"}";
            case "tools/call" -> {
                if (toolCalls.incrementAndGet() == 1 && holdToolCall) {
                    hold();
                }
                yield "{\"resultType\":\"task\"," + task("working") + "}";
            }
            case "tasks/get" -> {
                if (polls.incrementAndGet() == 1 && holdPoll) {
                    hold();
                }
                yield taskDone
                        ? "{" + task("completed") + ",\"result\":{\"content\":"
                                + "[{\"type\":\"text\",\"text\":\"inspected\"}],"
                                + "\"structuredContent\":{\"inspected\":true}}}"
                        : "{" + task("working") + "}";
            }
            default -> "{}";
        };
    }

    /** The fields of the upstream task in {@code status}. */
    private static String task(String status) {
        return "\"taskId\":\"t1\",\"status\":\"" + status + "\",\"createdAt\":"
                + "\"2026-01-01T00:00:00Z\",\"lastUpdatedAt\":\"2026-01-01T00:00:00Z\","
                + "\"ttlMs\":600000,\"pollIntervalMs\":250";
    }

    /** Holds the call open, as a process that died during it would never answer. */
    private void hold() {
        inFlight.countDown();
        try {
            release.await(120, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        release.countDown();
        for (Capability capability : started) {
            capability.stop();
        }
        upstream.stop();
    }

    private Capability capability(Store store, String bookSlotExtra) throws Exception {
        String durability = store == Store.LOCAL ? """
                      mode: local
                      store:
                        path: "%s"
                      sealingKey: "%s"
                """.formatted(directory.resolve("durable").toString().replace('\\', '/'),
                SEALING_KEY) : """
                      mode: distributed
                      store:
                        type: postgres
                        url: "%s"
                      sealingKey: "%s"
                """.formatted(url, SEALING_KEY);
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Departure clearance"
                  description: "Upstream calls cut off by a crash"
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
                %s
                  - type: mcp
                    namespace: customs
                    endpoint: "http://localhost:%d/mcp"
                    discovery: off
                    tools:
                      inspect:
                        description: Inspect the cargo.
                  aggregates:
                  - namespace: departure
                    flows:
                      book:
                        description: Book a departure slot.
                        semantics:
                          interaction:
                            mode: task
                        steps:
                          - name: book-slot
                            type: call
                            what: port.book-slot
                      inspect:
                        description: Have customs inspect the cargo.
                        semantics:
                          interaction:
                            mode: task
                        steps:
                          - name: inspect
                            type: call
                            what: customs.inspect
                        mappings:
                        - target: inspected
                          value: $.inspect.inspected
                        outputParameters:
                          inspected:
                            type: boolean
                  exposes:
                  - type: mcp
                    address: localhost
                    port: 0
                    namespace: shipyard-ops
                    description: Shipyard operations.
                    tools:
                      book:
                        description: Book a departure slot.
                        ref: departure.book
                      inspect:
                        description: Have customs inspect the cargo.
                        ref: departure.inspect
                  - type: control
                    address: localhost
                    port: 0
                    durability:
                %s
                """.formatted(VersionHelper.getSchemaVersion(), port, bookSlotExtra, port,
                durability);
        Capability capability = new Capability(yamlMapper.readValue(yaml, IkanosSpec.class));
        capability.start();
        started.add(capability);
        return capability;
    }

    private static McpServerAdapter mcp(Capability capability) {
        for (ServerAdapter adapter : capability.getServerAdapters()) {
            if (adapter instanceof McpServerAdapter mcp) {
                return mcp;
            }
        }
        throw new IllegalStateException("No MCP adapter");
    }

    private ObjectNode dispatch(McpServerAdapter adapter, String method, String paramsJson)
            throws Exception {
        ObjectNode request = jsonMapper.createObjectNode();
        request.put("jsonrpc", "2.0");
        request.put("id", 1);
        request.put("method", method);
        ObjectNode params = (ObjectNode) jsonMapper.readTree(paramsJson);
        ObjectNode meta = params.putObject("_meta");
        meta.put("io.modelcontextprotocol/protocolVersion",
                ProtocolDispatcher.MCP_PROTOCOL_VERSION);
        meta.putObject("io.modelcontextprotocol/clientCapabilities").putObject("extensions")
                .putObject(TASKS);
        request.set("params", params);
        return new ProtocolDispatcher(adapter).dispatch(request).responseBody();
    }

    private String startTask(McpServerAdapter adapter, String tool) throws Exception {
        JsonNode created = dispatch(adapter, "tools/call",
                "{\"name\":\"" + tool + "\",\"arguments\":{}}").path("result");
        assertEquals("task", created.path("resultType").asString(), created.toString());
        return created.path("taskId").asString();
    }

    private JsonNode awaitSettled(McpServerAdapter adapter, String taskId) throws Exception {
        Instant deadline = Instant.now().plus(Duration.ofSeconds(30));
        while (Instant.now().isBefore(deadline)) {
            JsonNode task = dispatch(adapter, "tasks/get", "{\"taskId\":\"" + taskId + "\"}")
                    .path("result");
            if (!"working".equals(task.path("status").asString())) {
                return task;
            }
            Thread.sleep(25);
        }
        throw new AssertionError("Task " + taskId + " did not settle");
    }

    /** The task ended with the tool's error result, naming {@code operation}. */
    private static void assertCallRefused(JsonNode task, String operation) {
        assertEquals("completed", task.path("status").asString(), task.toString());
        assertTrue(task.path("result").path("isError").asBoolean(false), task.toString());
        String text = task.path("result").path("content").path(0).path("text").asString();
        assertTrue(text.contains(operation) && text.contains("not idempotent"), text);
    }

    /** The task ended with the tool's result, not an error. */
    private static void assertSucceeded(JsonNode task) {
        assertEquals("completed", task.path("status").asString(), task.toString());
        assertTrue(!task.path("result").path("isError").asBoolean(false), task.toString());
    }

    /**
     * The first process dies during the call it holds: under {@code local}, a second process
     * starts on the same file and resumes the task; under {@code distributed}, the first
     * replica's lease runs out and the second takes the task over.
     *
     * @return the MCP adapter of the process that carries the task on
     */
    private McpServerAdapter crashAndResume(Store store, Capability first, String taskId,
            String bookSlotExtra) throws Exception {
        assertTrue(inFlight.await(30, TimeUnit.SECONDS), "The call is in flight");
        if (store == Store.LOCAL) {
            // Started, the restarted process resumes the task
            return mcp(capability(store, bookSlotExtra));
        }
        McpServerAdapter other = mcp(capability(store, bookSlotExtra));
        // The first replica stops renewing, as a dead one does; its lease then runs out
        first.getDurability().runner().close();
        ExecutionId id = first.getDurability().runner()
                .findByLabel(McpTaskService.TASK_ID, taskId).get(0).executionId();
        try (Connection c = java.sql.DriverManager.getConnection(url);
                PreparedStatement expire = c.prepareStatement("UPDATE leases SET expires_at ="
                        + " now() - interval '10 seconds' WHERE execution_id = ?")) {
            expire.setString(1, id.value());
            assertEquals(1, expire.executeUpdate(), "The first replica held the task's lease");
        }
        assertEquals(1, other.getTaskService().takeOver(other.taskWork()),
                "The other replica takes the task over");
        return other;
    }

    @ParameterizedTest
    @EnumSource(Store.class)
    void aPostCutOffMidCallShouldFailTheTaskRatherThanBookTwice(Store store) throws Exception {
        holdBooking = true;
        Capability first = capability(store, "");
        String taskId = startTask(mcp(first), "book");

        McpServerAdapter after = crashAndResume(store, first, taskId, "");

        assertCallRefused(awaitSettled(after, taskId), "port.book-slot");
        assertEquals(1, bookings.get(), "The booking is not sent again");
    }

    @ParameterizedTest
    @EnumSource(Store.class)
    void aPostDeclaredIdempotentShouldBeSentAgainAfterACrash(Store store) throws Exception {
        holdBooking = true;
        String idempotent = "            idempotent: true";
        Capability first = capability(store, idempotent);
        String taskId = startTask(mcp(first), "book");

        McpServerAdapter after = crashAndResume(store, first, taskId, idempotent);

        JsonNode task = awaitSettled(after, taskId);
        assertSucceeded(task);
        assertEquals(2, bookings.get(), "The booking cut off is sent again");
    }

    @ParameterizedTest
    @EnumSource(Store.class)
    void aWaitOnAnUpstreamTaskShouldResumeWithoutCallingTheToolAgain(Store store)
            throws Exception {
        holdPoll = true;
        Capability first = capability(store, "");
        String taskId = startTask(mcp(first), "inspect");

        McpServerAdapter after = crashAndResume(store, first, taskId, "");
        taskDone = true;

        JsonNode task = awaitSettled(after, taskId);
        assertSucceeded(task);
        assertTrue(task.path("result").toString().contains("\"inspected\":true"),
                task.toString());
        assertEquals(1, toolCalls.get(), "The tool is called once, its task polled again");
        assertTrue(polls.get() > 1, "The upstream task is polled again");
    }

    @ParameterizedTest
    @EnumSource(Store.class)
    void aToolCallCutOffShouldFailTheTaskUnlessTheUpstreamSaysItIsReadOnly(Store store)
            throws Exception {
        holdToolCall = true;
        Capability first = capability(store, "");
        String taskId = startTask(mcp(first), "inspect");

        McpServerAdapter after = crashAndResume(store, first, taskId, "");

        assertCallRefused(awaitSettled(after, taskId), "customs.inspect");
        assertEquals(1, toolCalls.get(), "The tool is not called again");
    }

    @ParameterizedTest
    @EnumSource(Store.class)
    void aReadOnlyToolCallCutOffShouldBeSentAgain(Store store) throws Exception {
        holdToolCall = true;
        annotations = "{\"readOnlyHint\":true}";
        taskDone = true;
        Capability first = capability(store, "");
        String taskId = startTask(mcp(first), "inspect");

        McpServerAdapter after = crashAndResume(store, first, taskId, "");

        JsonNode task = awaitSettled(after, taskId);
        assertSucceeded(task);
        assertEquals(2, toolCalls.get(), "The read-only tool is called again");
    }
}
