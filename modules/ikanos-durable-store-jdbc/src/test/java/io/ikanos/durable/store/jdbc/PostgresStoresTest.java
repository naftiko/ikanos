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
package io.ikanos.durable.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.store.ConcurrentAppendException;
import io.ikanos.durable.store.Lease;
import io.ikanos.durable.store.StoreConformanceTest;
import io.ikanos.durable.store.StoreFeature;
import io.ikanos.durable.store.Stores;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

/**
 * The conformance suite on a real PostgreSQL server, one fresh schema per test, and the races
 * between replicas that only a shared store has: each replica is a separate {@link Stores} on the
 * same database, with its own connection pool.
 */
class PostgresStoresTest extends StoreConformanceTest {

    private static final int RACERS = 8;
    private static final AtomicInteger SCHEMAS = new AtomicInteger();

    private static EmbeddedPostgres server;

    private String url;
    /** Opened from several threads at once, by {@link #race} and the event log tests. */
    private final List<Stores> replicas = new java.util.concurrent.CopyOnWriteArrayList<>();

    @BeforeAll
    static void startServer() throws IOException {
        server = EmbeddedPostgres.builder().start();
    }

    @AfterAll
    static void stopServer() throws IOException {
        if (server != null) {
            server.close();
        }
    }

    @Override
    protected Stores open(Clock clock) {
        String schema = "conformance_" + SCHEMAS.incrementAndGet();
        try (Connection c = server.getPostgresDatabase().getConnection();
                Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        } catch (SQLException e) {
            throw new IllegalStateException(e);
        }
        url = server.getJdbcUrl("postgres", "postgres") + "&currentSchema=" + schema;
        return PostgresStoreProvider.openStores(url, null, null, clock);
    }

    @Override
    protected Stores reopen(Stores stores, Clock clock) {
        stores.close();
        return PostgresStoreProvider.openStores(url, null, null, clock);
    }

    /** Another replica on the same database: its own pool, the same tables. */
    private Stores replica() {
        Stores replica = PostgresStoreProvider.openStores(url, null, null, clock);
        replicas.add(replica);
        return replica;
    }

    @org.junit.jupiter.api.AfterEach
    void closeReplicas() {
        replicas.forEach(Stores::close);
    }

    /** Runs {@code work} on {@link #RACERS} threads released together, and returns the results. */
    private static <T> List<T> race(Callable<T> work) throws Exception {
        ExecutorService pool = Executors.newFixedThreadPool(RACERS);
        try {
            CountDownLatch start = new CountDownLatch(1);
            List<Future<T>> futures = new ArrayList<>();
            for (int i = 0; i < RACERS; i++) {
                futures.add(pool.submit(() -> {
                    start.await();
                    return work.call();
                }));
            }
            start.countDown();
            List<T> results = new ArrayList<>();
            for (Future<T> future : futures) {
                results.add(future.get());
            }
            return results;
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The failure mode the append lock prevents: a transaction that took sequence 1 and has not
     * committed must hold back every later append, so sequence 2 can never be read before 1.
     */
    @Test
    void eventLogShouldHoldBackLaterAppendsUntilAnEarlierOneCommits() throws Exception {
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (Connection slow = java.sql.DriverManager.getConnection(url)) {
            slow.setAutoCommit(false);
            try (Statement s = slow.createStatement()) {
                s.executeUpdate("UPDATE event_log_head SET last_sequence = last_sequence + 1"
                        + " WHERE id = 1");
                s.executeUpdate("INSERT INTO event_log (sequence, event_id, name, occurred_at,"
                        + " data, recorded_at) VALUES (1, 'slow', 'a', now(), '\\x00'::bytea,"
                        + " now())");
            }
            Future<List<Long>> later = pool.submit(
                    () -> replica().events().append(List.of(event("later", "a"))));

            Thread.sleep(500);
            assertTrue(!later.isDone(), "A later append waits for the earlier transaction");
            assertTrue(stores.events().read(java.util.Set.of(), 0, 10).events().isEmpty(),
                    "An uncommitted append is not read, and nothing after it is");

            slow.commit();
            assertEquals(List.of(2L), later.get(10, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(List.of("slow", "later"),
                    ids(stores.events().read(java.util.Set.of(), 0, 10)));
        } finally {
            pool.shutdownNow();
        }
    }

    /**
     * The read side of the append lock, made deterministic: an append holds sequences 1 and 2 open
     * while appends from other replicas queue behind it and a reader polls. The reader never gets
     * an event nor moves its cursor while the first append is open, so it cannot pass it; once it
     * commits, the reader gets every event exactly once, in commit order.
     */
    @Test
    void eventLogShouldKeepAPollingReaderBehindAnOpenAppendWhileOthersQueue() throws Exception {
        int queued = 4;
        ExecutorService pool = Executors.newFixedThreadPool(queued);
        try (Connection slow = java.sql.DriverManager.getConnection(url)) {
            slow.setAutoCommit(false);
            try (Statement s = slow.createStatement()) {
                s.executeUpdate("UPDATE event_log_head SET last_sequence = last_sequence + 2"
                        + " WHERE id = 1");
                s.executeUpdate("INSERT INTO event_log (sequence, event_id, name, occurred_at,"
                        + " data, recorded_at) VALUES (1, 'slow-1', 'a', now(), '\\x00'::bytea,"
                        + " now()), (2, 'slow-2', 'b', now(), '\\x00'::bytea, now())");
            }
            List<Future<List<Long>>> later = new ArrayList<>();
            for (int i = 0; i < queued; i++) {
                String id = "later-" + i;
                later.add(pool.submit(() -> replica().events().append(List.of(event(id, "a")))));
            }

            long cursor = 0;
            for (int poll = 0; poll < 10; poll++) {
                Thread.sleep(50);
                io.ikanos.durable.store.EventLog.Page page =
                        stores.events().read(java.util.Set.of(), cursor, 10);
                assertTrue(page.events().isEmpty(),
                        "No event is read while an earlier append is open: " + ids(page));
                assertEquals(0, page.cursor(), "The cursor does not pass the open append");
                cursor = page.cursor();
            }
            assertTrue(later.stream().noneMatch(Future::isDone),
                    "The later appends wait for the open one");

            slow.commit();
            List<Long> taken = new ArrayList<>();
            for (Future<List<Long>> append : later) {
                taken.addAll(append.get(10, java.util.concurrent.TimeUnit.SECONDS));
            }
            assertTrue(taken.stream().allMatch(sequence -> sequence > 2),
                    "The later appends take sequences after the open one: " + taken);
            io.ikanos.durable.store.EventLog.Page page =
                    stores.events().read(java.util.Set.of(), cursor, 100);
            List<String> read = ids(page);
            assertEquals(List.of("slow-1", "slow-2"), read.subList(0, 2));
            assertEquals(queued + 2, read.size());
            assertEquals(queued + 2, read.stream().distinct().count());
            assertEquals(queued + 2L, page.cursor());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void eventLogPruneShouldKeepAYoungerEventThatHoldsALowerSequence() throws Exception {
        // On PostgreSQL an event is recorded when its transaction starts and numbered when it
        // ends: here sequence 1 was recorded after sequence 2
        try (Connection c = java.sql.DriverManager.getConnection(url);
                Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE event_log_head SET last_sequence = 2 WHERE id = 1");
            s.executeUpdate("INSERT INTO event_log (sequence, event_id, name, occurred_at, data,"
                    + " recorded_at) VALUES (1, 'young', 'a', now(), '\\x00'::bytea,"
                    + " TIMESTAMPTZ '2026-01-01 00:10:00+00'), (2, 'old', 'a', now(),"
                    + " '\\x00'::bytea, TIMESTAMPTZ '2026-01-01 00:00:00+00')");
        }
        java.time.Instant now = java.time.Instant.parse("2026-01-01T00:12:00Z");

        long dropped = stores.events().prune(now, name -> new io.ikanos.durable.store.EventLog
                .Retention(Duration.ofMinutes(5), 0, Duration.ZERO));

        assertEquals(1, dropped);
        io.ikanos.durable.store.EventLog.Page fromStart =
                stores.events().read(java.util.Set.of("a"), 0, 10);
        assertEquals(List.of("young"), ids(fromStart), "The younger event outlives the older one");
        assertTrue(fromStart.truncated(), "A reader from 0 missed the dropped sequence 2");
        assertTrue(!stores.events().read(java.util.Set.of("a"), 2, 10).truncated(),
                "A reader past the dropped event missed nothing");
    }

    @Test
    void eventLogPruneShouldMeasureAgesToTheDatabaseTimeWhenNoClockIsGiven() {
        Stores onDatabaseTime = replicaOnDatabaseTime();
        onDatabaseTime.events().append(List.of(event("fresh", "a")));
        // A replica whose clock runs a day ahead of the database
        java.time.Instant ahead = java.time.Instant.now().plus(Duration.ofDays(1));

        long dropped = onDatabaseTime.events().prune(ahead, name -> new io.ikanos.durable.store
                .EventLog.Retention(Duration.ofHours(1), 0, Duration.ZERO));

        assertEquals(0, dropped, "The event is an hour old at most on the database's clock");
    }

    @Test
    void eventLogShouldGiveReplicasAppendingTogetherDistinctSequences() throws Exception {
        AtomicInteger next = new AtomicInteger();
        List<List<Long>> sequences = race(() -> replica().events().append(List.of(
                event("r" + next.incrementAndGet(), "a"))));

        assertEquals(RACERS, sequences.stream().flatMap(List::stream).distinct().count());
        assertEquals(RACERS, stores.events().read(java.util.Set.of(), 0, 100).events().size());
    }

    @Test
    void journalShouldDeclareTheStoreShared() {
        assertTrue(stores.journal().features().contains(StoreFeature.SHARED));
    }

    @Test
    void providerShouldBeFoundByItsType() {
        assertTrue(io.ikanos.durable.store.StoreProvider.find("postgres").isPresent());
    }

    @Test
    void indexShouldListOnlyTheExecutionsWithoutALiveLease() {
        stores.index().create(record(ID, NOW));
        stores.index().create(record(OTHER, NOW.plusSeconds(1)));
        stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();

        assertEquals(List.of(OTHER), stores.index().listUnleased(
                io.ikanos.durable.store.ExecutionStatus.RUNNING, "taskId", NOW, 1).stream()
                .map(io.ikanos.durable.store.ExecutionRecord::executionId).toList(),
                "A leased execution never takes the place of an unleased one");
        assertEquals(2, stores.index().listUnleased(
                io.ikanos.durable.store.ExecutionStatus.RUNNING, "taskId",
                NOW.plusSeconds(30), 10).size(), "An expired lease no longer counts");
    }

    @Test
    void indexShouldListOnlyTheUnleasedExecutionsWithUpdatesWaiting() {
        stores.index().create(record(ID, NOW));
        stores.index().create(record(OTHER, NOW.plusSeconds(1)));
        stores.inbox().deliver(OTHER, PATH, new byte[] {1});

        assertEquals(List.of(OTHER), stores.index().listUnleasedWithUpdates(
                io.ikanos.durable.store.ExecutionStatus.RUNNING, "taskId", NOW, 1).stream()
                .map(io.ikanos.durable.store.ExecutionRecord::executionId).toList(),
                "An execution without updates never takes the place of one with updates");
        stores.inbox().acknowledge(OTHER, PATH);
        assertTrue(stores.index().listUnleasedWithUpdates(
                io.ikanos.durable.store.ExecutionStatus.RUNNING, "taskId", NOW, 10).isEmpty());
    }

    @Test
    void acquireShouldGrantOneLeaseWhenReplicasRaceForAnExecution() throws Exception {
        Stores other = replica();
        AtomicInteger turn = new AtomicInteger();

        List<Optional<Lease>> leases = race(() -> (turn.incrementAndGet() % 2 == 0 ? stores
                : other).queue().acquire(ID, "pod-" + turn.get(), Duration.ofSeconds(30)));

        assertEquals(1, leases.stream().filter(Optional::isPresent).count());
    }

    @Test
    void claimShouldHandAQueuedExecutionToOneReplicaWhenReplicasRace() throws Exception {
        Stores other = replica();
        stores.queue().enqueue(ID, NOW);
        AtomicInteger turn = new AtomicInteger();

        List<Optional<Lease>> leases = race(() -> (turn.incrementAndGet() % 2 == 0 ? stores
                : other).queue().claim("pod-" + turn.get(), Duration.ofSeconds(30)));

        assertEquals(1, leases.stream().filter(Optional::isPresent).count());
    }

    @Test
    void indexShouldCreateAnExecutionOnceWhenReplicasRace() throws Exception {
        Stores other = replica();
        AtomicInteger turn = new AtomicInteger();

        List<Boolean> created = race(() -> (turn.incrementAndGet() % 2 == 0 ? stores : other)
                .index().create(record(ID, NOW)));

        assertEquals(1, created.stream().filter(Boolean::booleanValue).count());
        assertEquals(1, stores.index().findByLabel("taskId", "task-" + ID.value()).size());
    }

    @Test
    void schedulesShouldNeverPassAnOwnersLimitWhenReplicasRace() throws Exception {
        Stores other = replica();
        AtomicInteger turn = new AtomicInteger();

        List<Boolean> created = race(() -> {
            int mine = turn.incrementAndGet();
            return (mine % 2 == 0 ? stores : other).schedules().create(
                    schedule("s" + mine, "a.one", "owner-a", NOW), 3);
        });

        assertEquals(3, created.stream().filter(Boolean::booleanValue).count());
        assertEquals(3, stores.schedules().listOwned("owner-a", List.of("a.one")).size());
    }

    @Test
    void schedulesShouldAdvanceOnceWhenReplicasRace() throws Exception {
        Stores other = replica();
        stores.schedules().create(schedule("s1", "a.one", "owner-a", NOW), 3);
        AtomicInteger turn = new AtomicInteger();

        List<Boolean> advanced = race(() -> (turn.incrementAndGet() % 2 == 0 ? stores : other)
                .schedules().advance("s1", NOW, NOW.plusSeconds(60), NOW, "started"));

        assertEquals(1, advanced.stream().filter(Boolean::booleanValue).count());
    }

    @Test
    void inboxShouldDeliverAnUpdateOnceWhenReplicasRace() throws Exception {
        Stores other = replica();
        AtomicInteger turn = new AtomicInteger();

        List<Boolean> delivered = race(() -> (turn.incrementAndGet() % 2 == 0 ? stores : other)
                .inbox().deliver(ID, PATH, new byte[] {1}));

        assertEquals(1, delivered.stream().filter(Boolean::booleanValue).count());
        assertEquals(1, stores.inbox().pending(ID).size());
    }

    @Test
    void journalShouldAcceptOneFirstAppendWhenReplicasRace() throws Exception {
        Stores other = replica();
        AtomicInteger turn = new AtomicInteger();

        List<Boolean> appended = race(() -> {
            try {
                (turn.incrementAndGet() % 2 == 0 ? stores : other).journal()
                        .append(ID, 0, 1, List.of(entry(1)));
                return true;
            } catch (ConcurrentAppendException e) {
                return false;
            }
        });

        assertEquals(1, appended.stream().filter(Boolean::booleanValue).count());
        assertEquals(1, stores.journal().read(ID).size());
    }

    @Test
    void journalShouldAcceptOneAppendAtASequenceWhenReplicasRace() throws Exception {
        Stores other = replica();
        stores.journal().append(ID, 0, 1, List.of(entry(1)));
        AtomicInteger turn = new AtomicInteger();

        List<Boolean> appended = race(() -> {
            try {
                (turn.incrementAndGet() % 2 == 0 ? stores : other).journal()
                        .append(ID, 1, 1, List.of(entry(2)));
                return true;
            } catch (ConcurrentAppendException e) {
                return false;
            }
        });

        assertEquals(1, appended.stream().filter(Boolean::booleanValue).count());
        assertEquals(2, stores.journal().read(ID).size());
    }

    @Test
    void openShouldMigrateOnceWhenReplicasStartTogether() throws Exception {
        String schema = "startup_" + SCHEMAS.incrementAndGet();
        try (Connection c = server.getPostgresDatabase().getConnection();
                Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        }
        String shared = server.getJdbcUrl("postgres", "postgres") + "&currentSchema=" + schema;

        List<Stores> opened = race(() -> PostgresStoreProvider.openStores(shared, null, null,
                clock));
        replicas.addAll(opened);

        for (Stores replica : opened) {
            assertTrue(replica.journal().read(ID).isEmpty());
        }
    }

    @Test
    void openShouldNameTheStoreWithoutItsQueryWhenTheServerIsUnreachable() {
        IllegalStateException e = org.junit.jupiter.api.Assertions.assertThrows(
                IllegalStateException.class, () -> PostgresStoreProvider.openStores(
                        "jdbc:postgresql://127.0.0.1:1/none?password=secret", null, null, clock));

        assertTrue(e.getMessage().startsWith(
                "Cannot open the PostgreSQL store at jdbc:postgresql://127.0.0.1:1/none:"),
                e.getMessage());
        assertTrue(!e.getMessage().contains("secret"), e.getMessage());
    }

    @Test
    void appendShouldRefuseThePreviousOwnerOnceAnotherTookTheLeaseEvenBeforeItAppended()
            throws ConcurrentAppendException {
        Lease first = stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();
        stores.journal().append(ID, 0, first.fencingToken(), List.of(entry(1)));
        clock.advance(Duration.ofSeconds(31));
        Lease second = stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).orElseThrow();

        // The stalled owner returns first: the new owner has not appended yet.
        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(ID, 1, first.fencingToken(), List.of(entry(2))));

        stores.journal().append(ID, 1, second.fencingToken(), List.of(entry(2)));
        assertEquals(List.of(entry(1), entry(2)), stores.journal().read(ID));
    }

    @Test
    void appendShouldRefuseThePreviousOwnerOfAnExecutionThatHasNoJournalYet() {
        Lease first = stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();
        clock.advance(Duration.ofSeconds(31));
        stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).orElseThrow();

        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(ID, 0, first.fencingToken(), List.of(entry(1))));
    }

    @Test
    void updatedAtShouldFollowTheLastStatusChange() {
        stores.index().create(record(ID, NOW));
        assertEquals(NOW, stores.index().updatedAt(ID).orElseThrow());

        stores.index().updateStatus(ID, io.ikanos.durable.store.ExecutionStatus.COMPLETED);

        assertTrue(stores.index().updatedAt(ID).orElseThrow().isAfter(NOW));
        assertTrue(stores.index().updatedAt(OTHER).isEmpty());
    }

    @Test
    void openShouldRefuseCredentialsInTheUrl() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> PostgresStoreProvider.openStores(
                        "jdbc:postgresql://alice:s3cretA@127.0.0.1:1/db", null, null, clock));

        assertTrue(!e.getMessage().contains("s3cretA"), e.getMessage());
    }

    @Test
    void openShouldRefuseCredentialsWhoseSecretHoldsASlash() {
        for (String url : List.of("jdbc:postgresql://alice:s3/cretC@127.0.0.1:1/db",
                "jdbc:postgresql://alice:s3/cr+etD@127.0.0.1:1/db?ssl=true")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> PostgresStoreProvider.openStores(url, null, null, clock));

            assertTrue(!e.getMessage().contains("cretC") && !e.getMessage().contains("etD"),
                    e.getMessage());
        }
    }

    @Test
    void openShouldRefuseCredentialsWhoseSecretHoldsAQuestionMark() {
        for (String url : List.of("jdbc:postgresql://alice:s3?cr3tE@127.0.0.1:1/db",
                "jdbc:postgresql://alice:s3?cr/3tF@127.0.0.1:1/db?ssl=true")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> PostgresStoreProvider.openStores(url, null, null, clock));

            assertTrue(!e.getMessage().contains("s3?") && !e.getMessage().contains("cr3tE")
                    && !e.getMessage().contains("3tF"), e.getMessage());
        }
    }

    @Test
    void openShouldRefuseAPoolSizeOutsideOneTo200() {
        for (String poolSize : List.of("0", "201", "-1", "ten")) {
            IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                    () -> new PostgresStoreProvider().open(java.util.Map.of("url", url,
                            "poolSize", poolSize)), poolSize);

            assertTrue(e.getMessage().contains("durability.store.poolSize"), e.getMessage());
        }
    }

    @Test
    void openShouldAcceptAPoolSizeOf200() {
        Stores replica = new PostgresStoreProvider().open(java.util.Map.of("url", url,
                "poolSize", "200"));
        replicas.add(replica);

        assertTrue(replica.journal().read(ID).isEmpty());
    }

    @Test
    void openShouldNotRepeatAPasswordOfTheQueryOrTheHostInItsFailure() {
        IllegalStateException e = assertThrows(IllegalStateException.class,
                () -> PostgresStoreProvider.openStores(
                        "jdbc:postgresql://127.0.0.1:1/none?password=s3cretB", null, null, clock));

        assertTrue(!e.getMessage().contains("s3cretB"), e.getMessage());
        assertTrue(e.getCause() == null, "the pool failure is not chained");
    }

    @Test
    void openShouldKeepAQueryPasswordOutOfTheDriverLogs() {
        // pgjdbc logs a URL it cannot parse whole at WARNING, and every URL at FINE.
        java.util.logging.Logger driver = java.util.logging.Logger.getLogger("org.postgresql");
        List<java.util.logging.LogRecord> records =
                java.util.Collections.synchronizedList(new ArrayList<>());
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                records.add(record);
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        handler.setLevel(java.util.logging.Level.ALL);
        java.util.logging.Level level = driver.getLevel();
        driver.setLevel(java.util.logging.Level.ALL);
        driver.addHandler(handler);
        try {
            for (String url : List.of("jdbc:postgresql://127.0.0.1:1?user=ikanos&password=s3cretG",
                    "jdbc:postgresql://127.0.0.1:1/ikanos/?password=s3cretG")) {
                RuntimeException e = assertThrows(RuntimeException.class,
                        () -> PostgresStoreProvider.openStores(url, null, null, clock), url);

                assertTrue(!e.getMessage().contains("s3cretG"), e.getMessage());
            }
        } finally {
            driver.removeHandler(handler);
            driver.setLevel(level);
        }

        java.util.logging.SimpleFormatter formatter = new java.util.logging.SimpleFormatter();
        synchronized (records) {
            assertTrue(!records.isEmpty(), "the driver logs nothing, so this test proves nothing");
            for (java.util.logging.LogRecord record : records) {
                String text = formatter.format(record);
                assertTrue(!text.contains("s3cretG"), text);
            }
        }
    }

    @Test
    void openShouldPassTheQueryOfTheUrlToTheDriver() {
        // The query moves to driver properties: a user given there still reaches the server.
        Stores replica = PostgresStoreProvider.openStores(url, null, null, clock);
        replicas.add(replica);

        assertTrue(replica.journal().read(ID).isEmpty());
    }

    @Test
    void queryParametersShouldBeDecodedAsTheDriverDecodesThem() {
        assertEquals(java.util.Map.of("user", "u@x", "ssl", "", "password", "a b/c"),
                JdbcDatabase.queryParameters(
                        "jdbc:postgresql://host/db?user=u%40x&ssl&password=a+b%2Fc&"));
        assertTrue(JdbcDatabase.queryParameters("jdbc:postgresql://host/db").isEmpty());
    }

    @Test
    void queryParametersShouldNotQuoteAValueWithAMalformedEscape() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> JdbcDatabase.queryParameters("jdbc:postgresql://host/db?password=s3%zzH"));

        assertTrue(e.getMessage().contains("'password'") && !e.getMessage().contains("zzH"),
                e.getMessage());
    }

    @Test
    void openShouldConnectWhereTheQueryOfTheUrlRoutesIt() {
        // In the query, port and dbname replace the URL's own: they stay in the URL, as
        // properties pgjdbc would ignore them and try localhost:1/nosuchdb.
        Stores replica = PostgresStoreProvider.openStores("jdbc:postgresql://localhost:1/nosuchdb"
                + "?port=" + server.getPort() + "&dbname=postgres&user=postgres", null, null,
                clock);
        replicas.add(replica);

        assertTrue(replica.journal().read(ID).isEmpty());
    }

    @Test
    void urlShouldKeepOnlyTheQueryKeysPgjdbcReadsFromTheUrlAlone() {
        String url = "jdbc:postgresql://db:5432/erp?host=other&password=s3cret&PGDBNAME=zz&ssl";

        assertEquals("jdbc:postgresql://db:5432/erp?host=other&PGDBNAME=zz",
                JdbcDatabase.withQueryKeysOnly(url));
        assertEquals(java.util.Map.of("password", "s3cret", "ssl", ""),
                JdbcDatabase.queryParameters(url));
        assertEquals("jdbc:postgresql://db/erp",
                JdbcDatabase.withQueryKeysOnly("jdbc:postgresql://db/erp?password=s3cret"));
    }

    @Test
    void queryParametersShouldKeepTheLastValueOfARepeatedKey() {
        assertEquals(java.util.Map.of("sslmode", "verify-full"), JdbcDatabase.queryParameters(
                "jdbc:postgresql://db/erp?sslmode=require&sslmode=verify-full"));
    }

    @Test
    void urlOnlyKeysShouldBeTheKeysPgjdbcReadsDifferentlyInTheQueryAndAsProperties() {
        assertEquals(JdbcDatabase.PGJDBC_URL_ONLY_KEYS, PgjdbcUrlOnlyKeys.read());
    }

    @Test
    void userInfoShouldBeAssumedWhereverTheUrlHoldsAnAt() {
        assertTrue(JdbcDatabase.hasUserInfo("jdbc:postgresql://u:p@host/db"));
        assertTrue(JdbcDatabase.hasUserInfo("jdbc:postgresql://u@host:5432/db?x=1"));
        assertTrue(JdbcDatabase.hasUserInfo("jdbc:postgresql://u:s3/cr+et@host/db"));
        assertTrue(JdbcDatabase.hasUserInfo("jdbc:postgresql://u:s3?cr3t@host/db"));
        assertTrue(JdbcDatabase.hasUserInfo("jdbc:postgresql://u:s3?cr/3t@host/db?ssl=true"));
        // A query value never needs a raw @: pgjdbc decodes %40.
        assertTrue(JdbcDatabase.hasUserInfo("jdbc:postgresql://host/db?user=u@x"));
        assertTrue(JdbcDatabase.hasUserInfo("jdbc:postgresql://host/db?password=p/q@r"));
        assertTrue(!JdbcDatabase.hasUserInfo("jdbc:postgresql://host/db?user=u%40x"));
        assertTrue(!JdbcDatabase.hasUserInfo("jdbc:postgresql://host:5432/db"));
        assertTrue(!JdbcDatabase.hasUserInfo("jdbc:postgresql:db"));
    }

    @Test
    void leasesShouldBeJudgedByTheDatabaseClockWhenNoClockIsGiven() throws Exception {
        Stores a = replicaOnDatabaseTime();
        Stores b = replicaOnDatabaseTime();

        Lease lease = a.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();

        assertTrue(lease.expiresAt().isAfter(java.time.Instant.now().plusSeconds(20)));
        assertTrue(b.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).isEmpty());
    }

    @Test
    void appendShouldRefusePreviousOwnerOnNestedJournalsAfterTakeover()
            throws ConcurrentAppendException {
        ExecutionId nested = new ExecutionId(ID.value() + "/steps");
        ExecutionId sibling = new ExecutionId(ID.value() + "0/steps");
        Lease first = stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();
        stores.journal().append(nested, 0, first.fencingToken(), List.of(entry(1)));
        stores.journal().append(sibling, 0, first.fencingToken(), List.of(entry(1)));
        clock.advance(Duration.ofSeconds(31));
        Lease second = stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).orElseThrow();

        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(nested, 1, first.fencingToken(), List.of(entry(2))));
        // A journal whose ID only starts like the execution's is not nested in it.
        stores.journal().append(sibling, 1, first.fencingToken(), List.of(entry(2)));
        stores.journal().append(nested, 1, second.fencingToken(), List.of(entry(2)));
    }

    @Test
    void appendShouldRefuseThePreviousOwnerOnANestedJournalItStartsAfterTakeover()
            throws ConcurrentAppendException {
        ExecutionId steps = new ExecutionId(ID.value() + "/steps");
        ExecutionId called = new ExecutionId(ID.value() + "/steps/call-flow");
        ExecutionId sibling = new ExecutionId(ID.value() + "0/steps/call-flow");
        Lease first = stores.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();
        stores.journal().append(steps, 0, first.fencingToken(), List.of(entry(1)));
        clock.advance(Duration.ofSeconds(31));
        Lease second = stores.queue().acquire(ID, "pod-b", Duration.ofSeconds(30)).orElseThrow();

        // The stalled owner starts the journal of the flow its step calls, after the takeover.
        assertThrows(ConcurrentAppendException.class,
                () -> stores.journal().append(called, 0, first.fencingToken(), List.of(entry(1))));
        assertTrue(stores.journal().read(called).isEmpty());
        // A journal whose ID only starts like the execution's is not nested in it.
        stores.journal().append(sibling, 0, first.fencingToken(), List.of(entry(1)));
        stores.journal().append(called, 0, second.fencingToken(), List.of(entry(1)));
    }

    @Test
    void journalHeadsShouldBeComparedByteWiseSoPrefixRangesUseTheirIndex() throws SQLException {
        try (Connection c = java.sql.DriverManager.getConnection(url);
                Statement s = c.createStatement()) {
            try (java.sql.ResultSet rs = s.executeQuery("SELECT collation_name FROM "
                    + "information_schema.columns WHERE table_schema = current_schema() AND "
                    + "table_name = 'journal_heads' AND column_name = 'execution_id'")) {
                assertTrue(rs.next());
                assertEquals("C", rs.getString(1));
            }
            s.execute("SET enable_seqscan = off");
            s.execute("SET plan_cache_mode = force_generic_plan");
            String sql = JdbcWorkQueue.FENCE_NESTED;
            for (int i = 1; sql.contains("?"); i++) {
                sql = sql.replaceFirst("\\?", "\\$" + i);
            }
            s.execute("PREPARE fence_nested AS " + sql);
            StringBuilder plan = new StringBuilder();
            try (java.sql.ResultSet rs = s.executeQuery(
                    "EXPLAIN EXECUTE fence_nested(2, 'a/', 'a0', 2)")) {
                while (rs.next()) {
                    plan.append(rs.getString(1)).append('\n');
                }
            }

            // A generic plan, as a pooled prepared statement gets: no sequential scan.
            assertTrue(plan.toString().contains("journal_heads_pkey"), plan.toString());
        }
    }

    @Test
    void timeShouldBeTheStartOfTheDatabaseTransactionWhenNoClockIsGiven() {
        JdbcDatabase database = JdbcDatabase.openPostgres(url, null, null, 2);
        try {
            java.time.Instant seen = database.call(c -> {
                try (Statement s = c.createStatement()) {
                    s.execute("SELECT pg_sleep(2)");
                }
                return JdbcDatabase.timeOf(c, null);
            });

            // now() is the start of the transaction, before the sleep: the JVM's clock is later.
            assertTrue(!seen.isAfter(java.time.Instant.now().minusSeconds(2)), seen.toString());
        } finally {
            database.close();
        }
    }

    @Test
    void unleasedListingShouldJudgeLeasesByTheDatabaseTimeWhenNoClockIsGiven() {
        Stores a = replicaOnDatabaseTime();
        a.index().create(record(ID, NOW));
        a.queue().acquire(ID, "pod-a", Duration.ofSeconds(30)).orElseThrow();

        // The caller's time is far in the future: only the database's time is read.
        assertTrue(a.index().listUnleased(io.ikanos.durable.store.ExecutionStatus.RUNNING, "taskId",
                java.time.Instant.now().plus(Duration.ofDays(1)), 10).isEmpty());
    }

    @Test
    void openShouldWarnWhenNoSynchronousStandbyIsConfigured() {
        java.util.logging.Logger logger = java.util.logging.Logger.getLogger(
                JdbcDatabase.class.getName());
        List<String> messages = new ArrayList<>();
        java.util.logging.Handler handler = new java.util.logging.Handler() {
            @Override
            public void publish(java.util.logging.LogRecord record) {
                messages.add(record.getMessage());
            }

            @Override
            public void flush() {
            }

            @Override
            public void close() {
            }
        };
        logger.addHandler(handler);
        try {
            replicaOnDatabaseTime();
        } finally {
            logger.removeHandler(handler);
        }

        assertTrue(messages.stream().anyMatch(m -> m.contains("no synchronous standby is configured")),
                messages.toString());
    }

    private Stores replicaOnDatabaseTime() {
        Stores replica = new PostgresStoreProvider().open(java.util.Map.of("url", url,
                "poolSize", "3"));
        replicas.add(replica);
        return replica;
    }
}
