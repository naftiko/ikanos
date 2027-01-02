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
package io.ikanos.engine.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.sun.net.httpserver.HttpServer;

import io.ikanos.Capability;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.RetryPolicy;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.JournalEntry;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.jdbc.H2StoreProvider;
import io.ikanos.durable.store.jdbc.PostgresStoreProvider;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.fake.FakeClientAdapter;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * A triggered flow that is a single {@code call} fails when its upstream answers with an error
 * (#1625), as a flow with {@code steps} does: no adapter is there to answer the error, so it is
 * tried again as {@code onFailure} allows, then failed and kept as a dead letter, under every
 * durability mode and for each kind of consumed adapter.
 */
class SingleCallFailureTest {

    private static final String EVENT = "crm.customer-updated";
    /** In the body of each upstream error: no dead letter or log line may carry it. */
    private static final String SECRET = "sk-upstream-secret";
    private static final AtomicInteger SCHEMAS = new AtomicInteger();

    /** Started by the first test that needs it. */
    private static EmbeddedPostgres postgres;

    enum Mode {
        NONE, MEMORY, LOCAL, DISTRIBUTED
    }

    @TempDir
    Path folder;

    private final List<Stores> opened = new ArrayList<>();
    private final List<JournaledRunner> runners = new ArrayList<>();
    /** The statuses the upstream answers with, in order, then 200. */
    private final Queue<Integer> statuses = new ConcurrentLinkedQueue<>();
    private final AtomicInteger calls = new AtomicInteger();
    /** {@code <flow> <outcome>} of each run that ended. */
    private final List<String> runs = new CopyOnWriteArrayList<>();
    private final List<LogRecord> logged = new CopyOnWriteArrayList<>();
    private final Handler handler = new Handler() {
        @Override
        public void publish(LogRecord entry) {
            logged.add(entry);
        }

        @Override
        public void flush() {
            // Nothing is buffered
        }

        @Override
        public void close() {
            // Nothing to close
        }
    };

    private HttpServer upstream;
    private Connection database;
    private Capability capability;
    private DeadLetters deadLetters;
    private JournaledRunner runner;

    @BeforeEach
    void setUp() throws Exception {
        FakeClientAdapter.RELEASED.clear();
        upstream = upstream();
        String url = "jdbc:hsqldb:mem:" + UUID.randomUUID();
        database = DriverManager.getConnection(url, "SA", "");
        try (Statement ddl = database.createStatement()) {
            ddl.execute("create table ledger (id varchar(4) primary key)");
            ddl.execute("insert into ledger values ('l1')");
        }
        capability = new Capability(IkanosMappers.lenientYaml().readValue(
                yaml(upstream.getAddress().getPort(), url), IkanosSpec.class));
        for (ClientAdapter adapter : capability.getClientAdapters()) {
            adapter.start();
        }
        Logger.getLogger(TriggeredExecutions.class.getName()).addHandler(handler);
        Logger.getLogger(DeadLetters.class.getName()).addHandler(handler);
    }

    @AfterEach
    void tearDown() throws Exception {
        Logger.getLogger(TriggeredExecutions.class.getName()).removeHandler(handler);
        Logger.getLogger(DeadLetters.class.getName()).removeHandler(handler);
        for (ClientAdapter adapter : capability.getClientAdapters()) {
            adapter.stop();
        }
        runners.forEach(JournaledRunner::close);
        opened.forEach(Stores::close);
        database.close();
        upstream.stop(0);
    }

    @AfterAll
    static void stopServer() throws IOException {
        if (postgres != null) {
            postgres.close();
            postgres = null;
        }
    }

    // The failure, under every mode

    @ParameterizedTest
    @EnumSource(Mode.class)
    void anUpstreamErrorShouldBeTriedAgainThenKeptAsADeadLetter(Mode mode) throws Exception {
        statuses.addAll(List.of(500, 503));

        run(mode, "jobs.sync", 2);

        assertEquals(List.of("jobs.sync failed"), runs);
        assertEquals(2, calls.get());
        DeadLetters.Entry letter = onlyDeadLetter();
        assertEquals("jobs.sync", letter.where());
        assertEquals("StepFailedException", letter.failure().errorClass());
        assertEquals("After 2 attempts: Call to 'crm.sync' failed with HTTP 503",
                letter.failure().message());
        assertNothingLeaked(letter);
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aRetryThatSucceedsShouldCompleteTheFlow(Mode mode) throws Exception {
        statuses.add(500);

        run(mode, "jobs.sync", 2);

        assertEquals(List.of("jobs.sync completed"), runs);
        assertEquals(2, calls.get());
        assertEquals(List.of(), deadLetters.list(10));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aFlowWithOutputParametersShouldFailTheSameWay(Mode mode) throws Exception {
        statuses.add(422);

        run(mode, "jobs.sync-mapped", 1);

        assertEquals(List.of("jobs.sync-mapped failed"), runs);
        assertTrue(onlyDeadLetter().failure().message()
                .endsWith("Call to 'crm.sync' failed with HTTP 422"), runs.toString());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aReplayThatFailsShouldBeADeadLetterOfItsOwn(Mode mode) throws Exception {
        statuses.addAll(List.of(500, 500));
        TriggeredExecutions executions = run(mode, "jobs.sync", 1);
        DeadLetters.Entry first = onlyDeadLetter();

        executions.replay(first);
        await(() -> runs.size() == 2, "the replay ends");
        await(() -> executions.runningCount() == 0, "nothing runs");

        assertEquals(List.of("jobs.sync failed", "jobs.sync failed"), runs);
        assertFalse(onlyDeadLetter().id().equals(first.id()));
    }

    // Each kind of consumed adapter

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            // The status of each: HTTP and contract adapters (gRPC, GraphQL, Smithy) as answered
            "jobs.sync-down  | Call to 'canned.down' failed with HTTP 502",
            "jobs.sync-moved | Call to 'canned.moved' failed with HTTP 304",
            "jobs.sync-mute  | Call to 'canned.mute' failed: no response received",
            // SQL: a value too long for its column, a data exception
            "jobs.write      | Call to 'erp.add-ledger' failed with HTTP 400",
            // MCP: the adapter throws, so the outcome is what it reports
            "jobs.tool       | Call to 'billing.charge' failed (outcome: failure)",
            // A flow that calls a flow fails on the same result
            "jobs.nested     | Call to 'jobs.sync-down' failed with HTTP 502",
            "jobs.nested-tool | Call to 'jobs.tool' failed (outcome: failure)",
            // One with steps fails as its step does, whose outcome is not the flow's
            "jobs.nested-steps | Error while handling a consumed call"})
    void eachAdapterErrorShouldFailTheFlow(String flow, String message) throws Exception {
        for (Mode mode : List.of(Mode.NONE, Mode.MEMORY)) {
            runs.clear();

            run(mode, flow, 1);

            assertEquals(List.of(flow + " failed"), runs, mode.toString());
            DeadLetters.Entry letter = onlyDeadLetter();
            assertTrue(letter.failure().message().endsWith(message),
                    mode + ": " + letter.failure());
            assertFalse(letter.toJson().toString().contains(SECRET), letter.toString());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"jobs.sync-down", "jobs.sync-up", "jobs.sync-up-mapped",
            "jobs.nested"})
    void theResultShouldBeReleasedWhateverItIs(String flow) throws Exception {
        run(Mode.MEMORY, flow, 1);

        assertEquals(1, FakeClientAdapter.RELEASED.size(),
                FakeClientAdapter.RELEASED.toString());
    }

    // Restarts

    @Test
    void aRestartShouldNotSendAFailedCallAgain() throws Exception {
        statuses.add(500);
        run(Mode.LOCAL, "jobs.sync", 1);
        close();

        TriggeredExecutions second = executions(Mode.LOCAL, "jobs.sync", 1, Duration.ZERO);

        assertEquals(0, second.resume());
        assertEquals(1, calls.get());
        assertEquals(1, deadLetters.list(10).size());
    }

    @Test
    void aRestartBeforeTheRetryShouldSendTheCallOnlyOnceMore() throws Exception {
        statuses.add(500);
        TriggeredExecutions first = executions(Mode.LOCAL, "jobs.sync", 2,
                Duration.ofSeconds(2));
        assertTrue(first.start(trigger("jobs.sync"), event(), false));
        ExecutionId id = new ExecutionId(TriggeredExecutions.baseId("jobs.sync", "e1"));
        Stores stores = opened.get(opened.size() - 1);
        await(() -> retryPending(stores, id), "the second attempt is pending");
        assertEquals(0, first.drain(Duration.ofSeconds(20)));
        assertEquals(ExecutionStatus.RUNNING, runner.status(id).orElseThrow());
        close();

        TriggeredExecutions second = executions(Mode.LOCAL, "jobs.sync", 2,
                Duration.ofSeconds(2));
        assertEquals(1, second.resume());
        await(() -> runs.size() == 1, "the second attempt ends");

        assertEquals(List.of("jobs.sync completed"), runs);
        assertEquals(2, calls.get());
    }

    // Runs

    /** Starts the flow for one event and waits for the end of its last attempt. */
    private TriggeredExecutions run(Mode mode, String flow, int attempts) throws Exception {
        TriggeredExecutions executions = executions(mode, flow, attempts, Duration.ZERO);
        assertTrue(executions.start(trigger(flow), event(), false));
        await(() -> !runs.isEmpty(), "the run of " + flow + " ends");
        await(() -> executions.runningCount() == 0, "nothing runs");
        return executions;
    }

    private TriggeredExecutions executions(Mode mode, String flow, int attempts, Duration delay)
            throws Exception {
        runner = null;
        if (mode != Mode.NONE) {
            Stores stores = switch (mode) {
                case MEMORY -> MemoryStoreProvider.openStores(Clock.systemUTC());
                case LOCAL -> H2StoreProvider.openStores(folder.resolve("store"),
                        Clock.systemUTC());
                default -> PostgresStoreProvider.openStores(schema(), null, null,
                        Clock.systemUTC());
            };
            opened.add(stores);
            runner = new JournaledRunner(stores, new JsonPayloadCodec(), Clock.systemUTC(),
                    "test");
            runners.add(runner);
        }
        deadLetters = new DeadLetters(runner, Clock.systemUTC(), Set.of(EVENT));
        TriggeredExecutions executions = new TriggeredExecutions(runner, Clock.systemUTC(),
                Map.of(flow, trigger(flow)),
                Map.of(EVENT, new RetryPolicy(attempts, delay, 1.0, delay)), deadLetters);
        executions.onRun((ref, outcome) -> runs.add(ref + " " + outcome));
        return executions;
    }

    /** Stops the process: its runner and its store. */
    private void close() {
        runners.forEach(JournaledRunner::close);
        runners.clear();
        opened.forEach(Stores::close);
        opened.clear();
    }

    private static synchronized String schema() throws Exception {
        if (postgres == null) {
            postgres = EmbeddedPostgres.builder().start();
        }
        String schema = "single_call_" + SCHEMAS.incrementAndGet();
        try (Connection c = postgres.getPostgresDatabase().getConnection();
                Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        }
        return postgres.getJdbcUrl("postgres", "postgres") + "&currentSchema=" + schema;
    }

    private FlowTrigger trigger(String flow) {
        FlowTrigger trigger = Mockito.mock(FlowTrigger.class);
        Mockito.when(trigger.ref()).thenReturn(flow);
        Mockito.when(trigger.flow()).thenReturn(capability.lookupFlow(flow));
        Mockito.when(trigger.key(Mockito.any())).thenReturn("e1");
        Mockito.when(trigger.keyTtl(Mockito.anyBoolean())).thenReturn(Duration.ofHours(1));
        Mockito.when(trigger.inputs(Mockito.any())).thenReturn(Map.of());
        return trigger;
    }

    private static EventEnvelope event() {
        return new EventEnvelope("e1", EVENT, Instant.EPOCH,
                JsonNodeFactory.instance.objectNode(), Map.of(), null, null);
    }

    private static boolean retryPending(Stores stores, ExecutionId id) {
        List<JournalEntry> journal = stores.journal().read(id);
        JournalEntry last = journal.get(journal.size() - 1);
        return last.kind() == JournalEntry.Kind.ACTION_SCHEDULED
                && last.path().equals(TriggeredExecutions.attemptPath(2));
    }

    private DeadLetters.Entry onlyDeadLetter() {
        List<DeadLetters.Entry> letters = deadLetters.list(10);
        assertEquals(1, letters.size(), letters.toString());
        return letters.get(0);
    }

    /** Neither the dead letter nor a log line, with its exception and causes, has the body. */
    private void assertNothingLeaked(DeadLetters.Entry letter) {
        assertFalse(letter.toJson().toString().contains(SECRET), letter.toString());
        for (LogRecord entry : logged) {
            assertFalse(String.valueOf(entry.getMessage()).contains(SECRET), entry.getMessage());
            for (Throwable cause = entry.getThrown(); cause != null; cause = cause.getCause()) {
                assertFalse(String.valueOf(cause).contains(SECRET), cause.toString());
            }
        }
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    // Upstreams

    /**
     * {@code /api/sync} answers the next of {@link #statuses}, then 200; {@code /mcp} is an MCP
     * server whose tool reports an error.
     */
    private HttpServer upstream() throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/sync", exchange -> {
            calls.incrementAndGet();
            Integer status = statuses.poll();
            send(exchange, status == null ? 200 : status,
                    "{\"status\":\"" + (status == null ? "done" : SECRET) + "\"}");
        });
        server.createContext("/mcp", exchange -> {
            JsonNode rpc = IkanosMappers.json().readTree(exchange.getRequestBody());
            String result = switch (rpc.path("method").asString()) {
                case "tools/call" -> """
                        {"content":[{"type":"text","text":"%s"}],"isError":true,\
                        "resultType":"complete"}""".formatted(SECRET);
                case "tools/list" -> """
                        {"tools":[{"name":"charge","inputSchema":{"type":"object"}}],\
                        "resultType":"complete","ttlMs":0,"cacheScope":"private"}""";
                default -> """
                        {"supportedVersions":["2026-07-28"],"capabilities":{"tools":{}},\
                        "serverInfo":{"name":"billing","version":"1"},\
                        "resultType":"complete","ttlMs":0,"cacheScope":"private"}""";
            };
            send(exchange, 200, "{\"jsonrpc\":\"2.0\",\"id\":" + rpc.path("id") + ",\"result\":"
                    + result + "}");
        });
        server.start();
        return server;
    }

    private static void send(com.sun.net.httpserver.HttpExchange exchange, int status,
            String text) throws IOException {
        byte[] body = text.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, body.length);
        try (OutputStream out = exchange.getResponseBody()) {
            out.write(body);
        }
    }

    private static String yaml(int port, String database) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: crm
                      baseUri: "http://127.0.0.1:%d/api"
                      resources:
                        sync:
                          path: /sync
                          operations:
                            sync:
                              method: POST
                    - type: mcp
                      namespace: billing
                      description: Billing tools
                      endpoint: "http://127.0.0.1:%d/mcp"
                      discovery: "off"
                      tools:
                        charge:
                          description: Charges the customer
                    - type: sql
                      namespace: erp
                      description: Ledger database
                      connection:
                        url: "%s"
                        username: SA
                        password: ""
                      procedures:
                        add-ledger:
                          description: Adds a ledger
                          readOnly: false
                          statement: insert into ledger values ('longer than four')
                    - type: fake
                      namespace: canned
                      operations:
                        up: { outputParameters: [] }
                        down: { outputParameters: [] }
                        moved: { outputParameters: [] }
                        mute: { outputParameters: [] }
                      responses:
                        up: '{"status":"done"}'
                        down: '{"error":"%s"}'
                      statuses:
                        down: 502
                        moved: 304
                        mute: 0
                  aggregates:
                    - namespace: jobs
                      flows:
                        sync: { description: Syncs, call: crm.sync }
                        sync-mapped:
                          description: Syncs and answers the status
                          call: crm.sync
                          outputParameters:
                            - type: object
                              properties:
                                status: { type: string, mapping: $.status }
                        sync-up: { description: Succeeds, call: canned.up }
                        sync-up-mapped:
                          description: Succeeds and answers the status
                          call: canned.up
                          outputParameters:
                            - type: object
                              properties:
                                status: { type: string, mapping: $.status }
                        sync-down: { description: Fails, call: canned.down }
                        sync-moved: { description: Not modified, call: canned.moved }
                        sync-mute: { description: No answer, call: canned.mute }
                        write: { description: Writes, call: erp.add-ledger }
                        tool: { description: Calls a tool, call: billing.charge }
                        nested: { description: Calls a flow, call: jobs.sync-down }
                        nested-tool: { description: Calls a flow, call: jobs.tool }
                        nested-steps: { description: Calls a flow, call: jobs.steps }
                        steps:
                          description: Calls a tool in a step
                          steps:
                            - { name: charge, type: call, what: billing.charge }
                  exposes:
                    - type: control
                      address: localhost
                      port: 0
                """.formatted(VersionHelper.getSchemaVersion(), port, port, database, SECRET);
    }
}
