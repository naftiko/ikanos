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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.Failure;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionIndex;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.FaultInjectingStores;
import io.ikanos.durable.store.JournalStore;
import io.ikanos.durable.store.SignalInbox;
import io.ikanos.durable.store.StoreFeature;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.jdbc.H2StoreProvider;
import io.ikanos.durable.store.jdbc.PostgresStoreProvider;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * The generations of a trigger's key (#1587): a key that comes back after its lifetime starts the
 * flow again however often it did, once per generation, whatever replica, crash or retention
 * comes in between.
 */
class KeyGenerationsTest {

    private static final String REF = "customers.sync";
    private static final Duration TTL = Duration.ofMinutes(1);
    private static final String BASE = TriggeredExecutions.baseId(REF, "c-1");
    private static final AtomicInteger SCHEMAS = new AtomicInteger();

    /** Started by the first test that needs it. */
    private static EmbeddedPostgres server;

    enum Store {
        MEMORY, H2, POSTGRES
    }

    @TempDir
    Path folder;

    private final MutableClock clock = new MutableClock(Instant.parse("2026-12-29T10:00:00Z"));
    private final List<Stores> opened = new ArrayList<>();
    private final List<JournaledRunner> runners = new CopyOnWriteArrayList<>();
    private final FlowTrigger trigger = trigger();

    @AfterEach
    void close() {
        runners.forEach(JournaledRunner::close);
        opened.forEach(Stores::close);
    }

    @AfterAll
    static void stopServer() throws IOException {
        if (server != null) {
            server.close();
            server = null;
        }
    }

    // The count

    @ParameterizedTest
    @EnumSource(Store.class)
    void aKeyShouldStartItsFlowMoreThanAThousandTimesAtAConstantCost(Store store)
            throws Exception {
        Stores stores = open(store);
        AtomicInteger lookups = new AtomicInteger();
        TriggeredExecutions executions = replica(watchIndex(stores, method -> {
            if (method.equals("find")) {
                lookups.incrementAndGet();
            }
        }), "a");

        int most = 0;
        for (int start = 1; start <= 1_005; start++) {
            lookups.set(0);
            assertTrue(executions.start(trigger, event("e" + start), false), "start " + start);
            most = Math.max(most, lookups.get());
            if (start % 100 == 0 || start > 1_000) {
                assertFalse(executions.start(trigger, event("again" + start), false),
                        "repeat " + start);
            }
            clock.advance(TTL);
        }

        assertTrue(most <= 5, "a start looked " + most + " executions up");
        assertEquals(1_005, generations(stores));
        assertTrue(stores.index().find(id(1_005)).isPresent());
        assertEquals(1_005, new KeyGenerations(stores.inbox(), clock).latest(BASE));
        SignalInbox.Summary kept = stores.inbox().summaries(KeyGenerations.PREFIX, null, 1)
                .get(0);
        assertEquals(1, kept.pending());
        assertTrue(kept.acknowledged() <= 10, "the key removes its numbers itself: " + kept);
    }

    @Test
    void aKeyStartedOnceShouldKeepNoNumber() {
        Stores stores = MemoryStoreProvider.openStores(clock);
        TriggeredExecutions executions = replica(stores, "a");
        assertTrue(executions.start(trigger, event("e1"), false));
        assertFalse(executions.start(trigger, event("e2"), false));
        assertEquals(List.of(), stores.inbox().summaries(KeyGenerations.PREFIX, null, 10));
    }

    @Test
    void theGenerationsShouldBeCountedFromAStoreWithoutNumbers() {
        // As recorded before the numbers were kept
        Stores stores = MemoryStoreProvider.openStores(clock);
        TriggeredExecutions executions = replica(stores, "a");
        startTimes(executions, 5);
        stores.inbox().clear(entries());

        assertTrue(executions.start(trigger, event("e6"), false));
        assertTrue(stores.index().find(id(6)).isPresent());
        assertEquals(6, new KeyGenerations(stores.inbox(), clock).latest(BASE));
    }

    @Test
    void theLatestNumberShouldWinWhateverOrderTheNumbersAreWrittenIn() {
        SignalInbox inbox = MemoryStoreProvider.openStores(clock).inbox();
        KeyGenerations generations = new KeyGenerations(inbox, clock);
        assertEquals(0, generations.latest(BASE));
        generations.record(BASE, 10);
        // A replica that was slow to write the one before
        generations.record(BASE, 9);
        assertEquals(10, generations.latest(BASE));
        generations.record(BASE, 11);
        assertEquals(1, inbox.pending(entries()).size());

        clock.advance(Duration.ofSeconds(1));
        assertEquals(2, generations.purge(clock.instant()));
        assertEquals(11, generations.latest(BASE));
        // A purged number written again changes nothing
        generations.record(BASE, 9);
        assertEquals(11, generations.latest(BASE));
    }

    // Replicas

    @ParameterizedTest
    @EnumSource(value = Store.class, names = {"MEMORY", "POSTGRES"})
    void replicasRacingAtTheTurnOfAGenerationShouldStartItOnce(Store store) throws Exception {
        Stores first = shared(open(store));
        Stores second = store == Store.POSTGRES ? another() : first;
        TriggeredExecutions a = replica(first, "a");
        TriggeredExecutions b = replica(second, "b");
        ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            for (int turn = 1; turn <= 50; turn++) {
                CyclicBarrier together = new CyclicBarrier(4);
                List<Future<Boolean>> starts = new ArrayList<>();
                for (int racer = 0; racer < 4; racer++) {
                    TriggeredExecutions replica = racer % 2 == 0 ? a : b;
                    EventEnvelope event = event("t" + turn + "-" + racer);
                    starts.add(pool.submit(() -> {
                        together.await();
                        try {
                            return replica.start(trigger, event, false);
                        } catch (IllegalStateException e) {
                            // In progress on the other replica: the upstream delivers it again
                            assertTrue(e.getMessage().contains("in progress"), e.toString());
                            return false;
                        }
                    }));
                }
                int started = 0;
                for (Future<Boolean> start : starts) {
                    started += start.get(30, TimeUnit.SECONDS) ? 1 : 0;
                }
                assertEquals(1, started, "starts of generation " + turn);
                assertFalse(a.start(trigger, event("redelivered"), false));
                assertFalse(b.start(trigger, event("redelivered"), false));
                assertEquals(turn, generations(first));
                clock.advance(TTL);
            }
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void aReplicaThatReadTheNumberBeforeAnotherStartedShouldStartNothing() {
        Stores stores = shared(MemoryStoreProvider.openStores(clock));
        TriggeredExecutions a = replica(stores, "a");
        startTimes(a, 3);
        List<Boolean> other = new ArrayList<>();
        AtomicInteger reads = new AtomicInteger();
        // Replica b reads 3; before it goes on, replica a starts generation 4
        TriggeredExecutions b = replica(watchInbox(stores, null, method -> {
            if (method.equals("pending") && reads.incrementAndGet() == 1) {
                other.add(a.start(trigger, event("a"), false));
            }
        }), "b");

        assertFalse(b.start(trigger, event("b"), false));
        assertEquals(List.of(true), other);
        assertEquals(4, generations(stores));
    }

    @Test
    void theNumbersShouldSortBeforeTheBuffersTheGaugesList() {
        assertTrue(KeyGenerations.PREFIX.compareTo(StatefulTriggers.BUFFER_PREFIX) < 0);
    }

    // Crashes

    @ParameterizedTest
    @EnumSource(value = Store.class, names = {"MEMORY", "H2"})
    void aCrashBeforeTheNumberIsRecordedShouldNeitherLoseNorRepeatAStart(Store store)
            throws Exception {
        Stores stores = open(store);
        startTimes(replica(stores, "a"), 3);
        TriggeredExecutions crashing = replica(watchInbox(stores, crashAt("deliver"), null), "a");
        assertThrows(Killed.class, () -> crashing.start(trigger, event("e4"), false));
        assertEquals(3, new KeyGenerations(stores.inbox(), clock).latest(BASE));

        // The next process: the redelivery is a repeat, and repairs the number
        TriggeredExecutions next = replica(stores, "a");
        assertFalse(next.start(trigger, event("e4"), false));
        assertEquals(4, generations(stores));
        assertEquals(4, new KeyGenerations(stores.inbox(), clock).latest(BASE));
        clock.advance(TTL);
        assertTrue(next.start(trigger, event("e5"), false));
        assertTrue(stores.index().find(id(5)).isPresent());
    }

    @Test
    void aCrashBeforeTheNumberIsRecordedShouldNotStopTheNextGeneration() {
        Stores stores = MemoryStoreProvider.openStores(clock);
        startTimes(replica(stores, "a"), 3);
        TriggeredExecutions crashing = replica(watchInbox(stores, crashAt("deliver"), null), "a");
        assertThrows(Killed.class, () -> crashing.start(trigger, event("e4"), false));

        clock.advance(TTL);
        assertTrue(replica(stores, "a").start(trigger, event("e5"), false));
        assertEquals(5, generations(stores));
        assertEquals(5, new KeyGenerations(stores.inbox(), clock).latest(BASE));
    }

    @Test
    void aCrashBeforeTheReplacedNumberIsAcknowledgedShouldKeepTheLatest() {
        Stores stores = MemoryStoreProvider.openStores(clock);
        startTimes(replica(stores, "a"), 3);
        TriggeredExecutions crashing = replica(
                watchInbox(stores, crashAt("acknowledge"), null), "a");
        assertThrows(Killed.class, () -> crashing.start(trigger, event("e4"), false));
        assertEquals(2, stores.inbox().pending(entries()).size());

        TriggeredExecutions next = replica(stores, "a");
        assertFalse(next.start(trigger, event("e4"), false));
        clock.advance(TTL);
        assertTrue(next.start(trigger, event("e5"), false));
        assertEquals(5, generations(stores));
        assertEquals(1, stores.inbox().pending(entries()).size());
    }

    @Test
    void aStartCutShortBeforeItsEnvelopeShouldLeaveItsPlaceToTheNext() {
        Stores stores = MemoryStoreProvider.openStores(clock);
        startTimes(replica(stores, "a"), 3);
        TriggeredExecutions crashing = replica(FaultInjectingStores.wrap(stores,
                FaultInjectingStores.Boundary.BEFORE_STARTED, 1), "a");
        assertThrows(FaultInjectingStores.Crash.class,
                () -> crashing.start(trigger, event("e4"), false));

        TriggeredExecutions next = replica(stores, "a");
        // It may still be in progress elsewhere: refused until its lease would have expired
        assertThrows(IllegalStateException.class, () -> next.start(trigger, event("e4"), false));
        clock.advance(JournaledRunner.DEFAULT_LEASE);
        assertTrue(next.start(trigger, event("e4"), false));
        assertTrue(stores.index().find(id(5)).isPresent());
        assertFalse(next.start(trigger, event("e4"), false));
        assertEquals(5, new KeyGenerations(stores.inbox(), clock).latest(BASE));
    }

    @Test
    void aStoreThatRefusesTheNumberShouldNotFailTheStart() {
        Stores stores = MemoryStoreProvider.openStores(clock);
        startTimes(replica(stores, "a"), 3);
        TriggeredExecutions refused = replica(watchInbox(stores, method -> {
            if (method.equals("deliver")) {
                throw new IllegalStateException("unreachable");
            }
        }, null), "a");
        assertTrue(refused.start(trigger, event("e4"), false));
        assertFalse(refused.start(trigger, event("e4"), false));
        assertEquals(4, generations(stores));
    }

    // Retention

    @ParameterizedTest
    @EnumSource(Store.class)
    void removedGenerationsShouldNeitherStartTheKeyAgainNorRestartTheCount(Store store)
            throws Exception {
        Stores stores = open(store);
        TriggeredExecutions executions = replica(stores, "a");
        for (int start = 1; start <= 6; start++) {
            clock.advance(TTL);
            assertTrue(executions.start(trigger, event("e" + start), false));
        }
        remove(1, 5);

        // The sixth is still inside the key's lifetime
        assertFalse(executions.start(trigger, event("repeat"), false));
        clock.advance(TTL);
        assertTrue(executions.start(trigger, event("e7"), false));
        assertTrue(stores.index().find(id(7)).isPresent());

        // Every generation gone: the count goes on, and no ID is used again
        remove(6, 7);
        clock.advance(TTL);
        assertTrue(executions.start(trigger, event("e8"), false));
        assertTrue(stores.index().find(id(8)).isPresent());
        assertEquals(1, generations(stores));
        assertFalse(executions.start(trigger, event("repeat"), false));
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 3, 7})
    void aNumberLostBeforeARemovalShouldNotStartTheKeyAgain(int lost) {
        Stores stores = MemoryStoreProvider.openStores(clock);
        startTimes(replica(stores, "a"), lost - 1);
        TriggeredExecutions crashing = replica(watchInbox(stores, method -> {
            // The number of the generation itself, not the one of the generation before it
            if (method.equals("deliver") && stores.index().find(id(lost)).isPresent()) {
                throw new Killed();
            }
        }, null), "a");
        assertThrows(Killed.class, () -> crashing.start(trigger, event("lost"), false));
        assertTrue(stores.index().find(id(lost)).isPresent());

        TriggeredExecutions next = replica(stores, "a");
        remove(1, lost - 1);
        assertFalse(next.start(trigger, event("repeat"), false));
        clock.advance(TTL);
        assertTrue(next.start(trigger, event("next"), false));
        assertTrue(stores.index().find(id(lost + 1)).isPresent());
        assertEquals(2, generations(stores));
    }

    @Test
    void aStartShouldWaitForTheNumberOfTheGenerationBeforeIt() {
        Stores stores = MemoryStoreProvider.openStores(clock);
        startTimes(replica(stores, "a"), 1);
        TriggeredExecutions refused = replica(watchInbox(stores, method -> {
            if (method.equals("deliver")) {
                throw new IllegalStateException("unreachable");
            }
        }, null), "a");
        assertThrows(IllegalStateException.class,
                () -> refused.start(trigger, event("e2"), false));
        assertEquals(1, generations(stores));
        assertTrue(replica(stores, "a").start(trigger, event("e2"), false));
    }

    // The event log

    @Test
    void anEventDroppedAsARepeatShouldStayOneWhenTheLogIsReadAgain() {
        Stores stores = MemoryStoreProvider.openStores(clock);
        TriggeredExecutions executions = replica(stores, "a");
        Instant first = clock.instant();
        assertTrue(executions.startLogged(trigger, event("e1"), first));
        clock.advance(Duration.ofSeconds(50));
        Instant second = clock.instant();
        assertFalse(executions.startLogged(trigger, event("e2"), second));
        clock.advance(Duration.ofSeconds(15));
        Instant third = clock.instant();

        // Read from the start by the next process, the key's first lifetime over
        TriggeredExecutions next = replica(stores, "a");
        assertFalse(next.startLogged(trigger, event("e1"), first));
        assertFalse(next.startLogged(trigger, event("e2"), second));
        assertEquals(1, generations(stores));
        assertTrue(next.startLogged(trigger, event("e3"), third));
        // And again, with a second generation
        assertFalse(next.startLogged(trigger, event("e2"), second));
        assertFalse(next.startLogged(trigger, event("e3"), third));
        assertEquals(2, generations(stores));
    }

    @Test
    void aRemovedOnlyGenerationShouldLetTheKeyStartAnew() {
        TriggeredExecutions executions = replica(MemoryStoreProvider.openStores(clock), "a");
        assertTrue(executions.start(trigger, event("e1"), false));
        remove(1, 1);
        assertTrue(executions.start(trigger, event("e2"), false));
        assertFalse(executions.start(trigger, event("e2"), false));
    }

    /** Ends then removes generations, as a retention does, through the last runner made. */
    private void remove(int from, int to) {
        JournaledRunner runner = runners.get(runners.size() - 1);
        for (int generation = from; generation <= to; generation++) {
            runner.fail(id(generation), new Failure("ended", ""));
            assertTrue(runner.purge(id(generation)), "generation " + generation);
        }
    }

    private void startTimes(TriggeredExecutions executions, int times) {
        for (int start = 1; start <= times; start++) {
            assertTrue(executions.start(trigger, event("e" + start), false));
            clock.advance(TTL);
        }
    }

    /** The executions of the key the store keeps. */
    private static int generations(Stores stores) {
        return stores.index().listLabelled(ExecutionStatus.RUNNING, TriggeredExecutions.TRIGGER,
                REF, null, 10_000).size();
    }

    private static ExecutionId id(int generation) {
        return new ExecutionId(generation == 1 ? BASE : BASE + "~" + generation);
    }

    private static ExecutionId entries() {
        return new ExecutionId(KeyGenerations.PREFIX + BASE);
    }

    private static EventEnvelope event(String id) {
        return new EventEnvelope(id, "crm.customer-updated", Instant.EPOCH,
                JsonNodeFactory.instance.objectNode(), Map.of(), null, "c-1");
    }

    private static FlowTrigger trigger() {
        FlowTrigger trigger = Mockito.mock(FlowTrigger.class,
                Mockito.withSettings().stubOnly());
        Mockito.when(trigger.ref()).thenReturn(REF);
        Mockito.when(trigger.keyTtl(Mockito.anyBoolean())).thenReturn(TTL);
        Mockito.when(trigger.inputs(Mockito.any())).thenReturn(Map.of());
        Mockito.when(trigger.key(Mockito.any())).thenReturn("c-1");
        return trigger;
    }

    private TriggeredExecutions replica(Stores stores, String owner) {
        JournaledRunner runner = new JournaledRunner(stores, new JsonPayloadCodec(), clock,
                "test", owner, JournaledRunner.DEFAULT_LEASE);
        runners.add(runner);
        return new TriggeredExecutions(runner, clock, Map.of(REF, trigger), Map.of(),
                new DeadLetters(runner, clock, Set.of()), new Idle());
    }

    // Stores

    private String url;

    private Stores open(Store store) throws Exception {
        Stores stores = switch (store) {
            case MEMORY -> MemoryStoreProvider.openStores(clock);
            case H2 -> H2StoreProvider.openStores(folder.resolve("store"), clock);
            case POSTGRES -> {
                url = schema();
                yield PostgresStoreProvider.openStores(url, null, null, clock);
            }
        };
        opened.add(stores);
        return stores;
    }

    /** The PostgreSQL database again, as another replica opens it. */
    private Stores another() {
        Stores stores = PostgresStoreProvider.openStores(url, null, null, clock);
        opened.add(stores);
        return stores;
    }

    private static synchronized String schema() throws IOException, SQLException {
        if (server == null) {
            server = EmbeddedPostgres.builder().start();
        }
        String schema = "generations_" + SCHEMAS.incrementAndGet();
        try (Connection c = server.getPostgresDatabase().getConnection();
                Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        }
        return server.getJdbcUrl("postgres", "postgres") + "&currentSchema=" + schema;
    }

    /** The stores, with a journal that declares that several replicas share them. */
    private static Stores shared(Stores stores) {
        JournalStore journal = proxy(JournalStore.class, stores.journal(),
                method -> method.equals("features") ? Set.of(StoreFeature.SHARED) : null, null);
        return new Stores(journal, stores.index(), stores.queue(), stores.inbox(),
                stores.blobs(), stores.events(), stores.subscriptions(), stores.onClose());
    }

    private static Stores watchIndex(Stores stores, Consumer<String> before) {
        ExecutionIndex index = proxy(ExecutionIndex.class, stores.index(), method -> {
            before.accept(method);
            return null;
        }, null);
        return new Stores(stores.journal(), index, stores.queue(), stores.inbox(),
                stores.blobs(), stores.events(), stores.subscriptions(), stores.onClose());
    }

    private static Stores watchInbox(Stores stores, Consumer<String> before,
            Consumer<String> after) {
        SignalInbox inbox = proxy(SignalInbox.class, stores.inbox(), method -> {
            if (before != null) {
                before.accept(method);
            }
            return null;
        }, after);
        return new Stores(stores.journal(), stores.index(), stores.queue(), inbox,
                stores.blobs(), stores.events(), stores.subscriptions(), stores.onClose());
    }

    private static Consumer<String> crashAt(String call) {
        return method -> {
            if (method.equals(call)) {
                throw new Killed();
            }
        };
    }

    /**
     * @param instead what answers a call, by its method's name, or gives {@code null} to pass it on
     * @param after what is told a call once it returned
     */
    private static <T> T proxy(Class<T> type, T target,
            java.util.function.Function<String, Object> instead, Consumer<String> after) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[] {type},
                (self, method, args) -> {
                    Object answer = instead.apply(method.getName());
                    if (answer != null) {
                        return answer;
                    }
                    Object result;
                    try {
                        result = method.invoke(target, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                    if (after != null) {
                        after.accept(method.getName());
                    }
                    return result;
                }));
    }

    /** The process stopped: an error that no handler catches. */
    private static final class Killed extends Error {
        private static final long serialVersionUID = 1L;
    }

    /** An executor that runs nothing. */
    private static final class Idle extends AbstractExecutorService {

        @Override
        public void execute(Runnable task) {
            // The executions stay as they were started
        }

        @Override
        public void shutdown() {
            // Nothing runs
        }

        @Override
        public List<Runnable> shutdownNow() {
            return List.of();
        }

        @Override
        public boolean isShutdown() {
            return false;
        }

        @Override
        public boolean isTerminated() {
            return false;
        }

        @Override
        public boolean awaitTermination(long timeout, TimeUnit unit) {
            return true;
        }
    }

    private static final class MutableClock extends Clock {
        private volatile Instant now;

        MutableClock(Instant now) {
            this.now = now;
        }

        void advance(Duration duration) {
            now = now.plus(duration);
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return now;
        }
    }
}
