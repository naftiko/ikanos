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
package io.ikanos.engine.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.ExecutionResult;
import io.ikanos.durable.Interpreter;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.JournalEntry;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.jdbc.PostgresStoreProvider;
import io.ikanos.engine.exposes.mcp.McpRequestState;
import io.ikanos.spec.util.IkanosMappers;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import tools.jackson.databind.JsonNode;

/**
 * Slow writes of client state ({@link ClientState#writeLater}) never take the connections the
 * journal needs, on the {@code distributed} store, whatever the size of its connection pool.
 *
 * <p>The store is made slow by a table lock another session holds on {@code client_state}: a write
 * there waits in the database, with its pooled connection, until the lock is released. The journal
 * has its own tables, so only a missing connection can hold it up. The test asserts an order: the
 * execution completes while every slow write is still waiting. Were the pool exhausted, its next
 * journal write would get a connection only once a slow write gave its own back.</p>
 *
 * <p>A slow write gives up after 5 seconds without an answer
 * ({@code JdbcDatabase.CLIENT_STATE_READ_TIMEOUT}), so the execution has that long to journal its
 * few steps, which normally takes milliseconds.</p>
 */
class ClientStateSlowStoreIntegrationTest {

    private static final ExecutionId EXECUTION = new ExecutionId("task-1");
    private static final List<NodePath> STEPS = List.of(new NodePath("steps/screen"),
            new NodePath("steps/book-slot"), new NodePath("steps/notify"));

    /** Runs the {@link #STEPS} in order, then completes. */
    private static final Interpreter IN_ORDER = view -> {
        for (NodePath step : STEPS) {
            if (view.outcome(step).isEmpty()) {
                return List.of(new Command.ScheduleAction(step, step.value(), null));
            }
        }
        return List.of(new Command.Complete("done"));
    };

    private EmbeddedPostgres server;
    private Stores stores;

    @BeforeEach
    void startServer() throws Exception {
        server = EmbeddedPostgres.builder().setPGStartupWait(Duration.ofSeconds(60)).start();
    }

    /** Opens the stores with {@code poolSize} connections, or the default when it is blank. */
    private Stores open(String poolSize) {
        return new PostgresStoreProvider().open(Map.of(
                PostgresStoreProvider.URL, server.getJdbcUrl("postgres", "postgres"),
                PostgresStoreProvider.POOL_SIZE, poolSize));
    }

    @AfterEach
    void closeStore() throws Exception {
        try {
            if (stores != null) {
                stores.close();
            }
        } finally {
            if (server != null) {
                server.close();
            }
        }
    }

    /**
     * For the {@code durability.store.poolSize} declared, the connections it gives and the writes
     * that may then be in flight.
     */
    @ParameterizedTest(name = "poolSize [{0}]: {2} writes in flight")
    @CsvSource({"'', 10, 4", "4, 4, 2", "2, 2, 1", "1, 1, 0"})
    void writeLaterShouldLeaveConnectionsToTheJournalWhenTheStoreIsSlow(String declared,
            int poolSize, int allowed) throws Exception {
        stores = open(declared);
        CountDownLatch running = new CountDownLatch(1);
        CountDownLatch saturated = new CountDownLatch(1);
        List<CompletableFuture<Boolean>> slow;
        JournaledRunner runner = new JournaledRunner(stores, new JsonPayloadCodec(),
                Clock.systemUTC(), "spec");
        try (Connection blocker = server.getPostgresDatabase().getConnection()) {
            blocker.setAutoCommit(false);
            openEveryConnection(blocker, poolSize);
            // Its first step runs until the store is saturated: it journals the rest after that
            CompletableFuture<ExecutionResult> execution = CompletableFuture.supplyAsync(
                    () -> runner.run(ExecutionRequest.of(EXECUTION, null), IN_ORDER, action -> {
                        running.countDown();
                        saturated.await();
                        return action.action();
                    }));
            try {
                assertTrue(running.await(30, TimeUnit.SECONDS));
                lock(blocker, "client_state");
                slow = saturate(poolSize);
            } finally {
                saturated.countDown();
            }

            assertInstanceOf(ExecutionResult.Completed.class, execution.get(30, TimeUnit.SECONDS));
            assertTrue(slow.stream().noneMatch(CompletableFuture::isDone),
                    "a slow write of client state ended before the execution did: the journal"
                            + " waited for its connection, or this machine stalled for 5 seconds");
            blocker.rollback();
            // Ended, so none outlives the test
            CompletableFuture.allOf(slow.toArray(CompletableFuture[]::new))
                    .get(30, TimeUnit.SECONDS);
        } finally {
            runner.close();
        }

        assertEquals(allowed, slow.size(), "writes in flight");
        assertEquals(STEPS, stores.journal().read(EXECUTION).stream()
                .filter(entry -> entry.kind() == JournalEntry.Kind.ACTION_SUCCEEDED)
                .map(JournalEntry::path).toList());
    }

    /**
     * Makes the pool open all its connections, which it otherwise does on demand: opening one can
     * take longer than client state waits for it, and the pool must be there to be exhausted.
     */
    private void openEveryConnection(Connection blocker, int poolSize)
            throws Exception {
        lock(blocker, "journal");
        List<CompletableFuture<?>> reads = new ArrayList<>();
        try (ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < poolSize; i++) {
                reads.add(CompletableFuture.runAsync(() -> stores.journal().read(EXECUTION),
                        threads));
            }
            try {
                awaitWaiting("journal", poolSize);
            } finally {
                blocker.rollback();
            }
        }
        CompletableFuture.allOf(reads.toArray(CompletableFuture[]::new)).get();
    }

    private static void lock(Connection blocker, String table) throws SQLException {
        try (Statement lock = blocker.createStatement()) {
            lock.execute("LOCK TABLE " + table + " IN ACCESS EXCLUSIVE MODE");
        }
    }

    /**
     * Writes until {@code writeLater} has all it allows in flight, and each of them, or as many as
     * the pool has connections, waits in the database.
     *
     * @return the writes in flight; those it dropped are left out
     */
    private List<CompletableFuture<Boolean>> saturate(int poolSize) throws Exception {
        ClientState state = ClientState.over(stores.clients(), "exposes/harbor",
                McpRequestState.randomKey(), "pod-a");
        JsonNode answer = IkanosMappers.json().createObjectNode().put("answer", "ports");
        List<CompletableFuture<Boolean>> inFlight = new ArrayList<>();
        // Twice the pool, so nothing but the limit of writeLater spares it
        for (int i = 0; i < 2 * poolSize; i++) {
            CompletableFuture<Boolean> write =
                    state.writeLater("response/" + i, answer, Duration.ofMinutes(5));
            if (!write.isDone()) {
                inFlight.add(write);
            }
        }
        awaitWaiting("client_state", Math.min(inFlight.size(), poolSize));
        return inFlight;
    }

    /** Waits until {@code count} connections wait for the lock on {@code table}. */
    private void awaitWaiting(String table, int count) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        int waiting = waitingFor(table);
        while (waiting < count) {
            assertTrue(System.nanoTime() < deadline, waiting + " waiting, not " + count);
            Thread.sleep(10);
            waiting = waitingFor(table);
        }
    }

    private int waitingFor(String table) throws SQLException {
        try (Connection c = server.getPostgresDatabase().getConnection();
                Statement s = c.createStatement();
                ResultSet found = s.executeQuery("SELECT COUNT(*) FROM pg_locks WHERE relation = '"
                        + table + "'::regclass AND NOT granted")) {
            found.next();
            return found.getInt(1);
        }
    }
}
