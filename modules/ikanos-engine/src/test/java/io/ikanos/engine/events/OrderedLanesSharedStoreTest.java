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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.JournalEntry;
import io.ikanos.durable.store.JournalStore;
import io.ikanos.durable.store.StoreFeature;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.jdbc.H2StoreProvider;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.execution.JsonPayloadCodec;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * Ordered starts on a store that replicas share: a replica runs a new execution of a lane only
 * when no older unfinished execution of the lane runs elsewhere.
 */
class OrderedLanesSharedStoreTest {

    @Test
    void aNewExecutionShouldWaitWhileAnotherReplicaHoldsAnOlderOneOfItsLane()
            throws InterruptedException {
        Stores stores = sharedStores();
        Capturing workersA = new Capturing();
        Capturing workersB = new Capturing();
        FlowTrigger trigger = orderedTrigger();
        TriggeredExecutions replicaA = replica(stores, "a", trigger, workersA);
        TriggeredExecutions replicaB = replica(stores, "b", trigger, workersB);

        assertTrue(replicaA.start(trigger, event("e1", "IMO1"), false));
        assertEquals(1, workersA.tasks.size(), "replica a runs the first of the lane");

        // Replica b gets the next event of the same ship: replica a still holds the lane
        tick();
        assertTrue(replicaB.start(trigger, event("e2", "IMO1"), false));
        assertEquals(0, workersB.tasks.size(), "the second waits for the lane's takeover");

        // Another ship is another lane, which nobody holds
        tick();
        assertTrue(replicaB.start(trigger, event("e3", "IMO2"), false));
        assertEquals(1, workersB.tasks.size());

        // Replica a holds the oldest, but the second, older than this one, waits elsewhere: this
        // one waits too, behind it
        tick();
        assertTrue(replicaA.start(trigger, event("e4", "IMO1"), false));
        assertEquals(1, workersA.tasks.size());
    }

    @Test
    void aReplicaShouldQueueTheNextOfALaneItRunsWhole() {
        Stores stores = sharedStores();
        Capturing workers = new Capturing();
        FlowTrigger trigger = orderedTrigger();
        TriggeredExecutions replica = replica(stores, "a", trigger, workers);

        assertTrue(replica.start(trigger, event("e1", "IMO1"), false));
        assertTrue(replica.start(trigger, event("e2", "IMO1"), false));
        assertEquals(1, workers.tasks.size(), "the second waits in the lane");
        workers.tasks.get(0).run();
        assertEquals(2, workers.tasks.size(), "the next one runs once the first ended");
    }

    @Test
    void twoReplicasStartingALaneAtOnceShouldNotBothRunIt() throws InterruptedException {
        Stores stores = sharedStores();
        Capturing workersA = new Capturing();
        Capturing workersB = new Capturing();
        FlowTrigger trigger = orderedTrigger();
        TriggeredExecutions replicaA = replica(stores, "a", trigger, workersA);
        TriggeredExecutions replicaB = replica(stores, "b", trigger, workersB);
        // Replica b recorded an execution of the lane, which it has not dispatched yet
        JournaledRunner runnerB = new JournaledRunner(stores, new JsonPayloadCodec(),
                Clock.systemUTC(), "test", "b", Duration.ofSeconds(30));
        tick();
        assertTrue(runnerB.start(io.ikanos.durable.ExecutionRequest.of(
                new ExecutionId("on:voyages.track:other"),
                JsonNodeFactory.instance.objectNode()), "flow:voyages.track",
                Map.of(TriggeredExecutions.LANE, TriggeredExecutions.digest(
                        "voyages.track\nkey\nIMO1"))));

        assertTrue(replicaA.start(trigger, event("e1", "IMO1"), false));
        assertEquals(0, workersA.tasks.size());
        assertEquals(0, workersB.tasks.size());
    }

    @Test
    void aReplicaShouldGiveALaneUpWhenAnotherRunsItsExecution() throws Exception {
        Stores stores = sharedStores();
        Capturing workersA = new Capturing();
        FlowTrigger trigger = orderedTrigger();
        TriggeredExecutions replicaA = replica(stores, "a", trigger, workersA);
        assertTrue(replicaA.start(trigger, event("e1", "IMO1"), false));
        assertTrue(replicaA.start(trigger, event("e2", "IMO1"), false));
        assertEquals(1, workersA.tasks.size(), "the second waits in the lane");

        // Replica b runs the first execution, and holds its lease while it does
        JournaledRunner runnerB = new JournaledRunner(stores, new JsonPayloadCodec(),
                Clock.systemUTC(), "test", "b", Duration.ofSeconds(30));
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread other = Thread.ofVirtual().start(() -> {
            try {
                runnerB.run(io.ikanos.durable.ExecutionRequest.of(new ExecutionId(
                        TriggeredExecutions.baseId("voyages.track", "e1")), null), view -> {
                            held.countDown();
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            throw new IllegalStateException("done");
                        }, request -> null);
            } catch (RuntimeException e) {
                // Ends the run
            }
        });
        try {
            assertTrue(held.await(10, TimeUnit.SECONDS));
            workersA.tasks.get(0).run();
            assertEquals(1, workersA.tasks.size(),
                    "the second is left to replica b, not run beside it");
            // The lane is free here again, and replica a now defers to the store
            assertTrue(replicaA.start(trigger, event("e3", "IMO1"), false));
            assertEquals(1, workersA.tasks.size());
        } finally {
            release.countDown();
            other.join();
        }
    }

    @Test
    void aTakeoverShouldLeaveALaneOneOfWhoseExecutionsAnotherReplicaRuns(@TempDir Path dir)
            throws Exception {
        // A store whose index sees the leases, as a shared one does
        Stores stores = shared(H2StoreProvider.openStores(dir.resolve("durable"),
                Clock.systemUTC()));
        FlowTrigger trigger = orderedTrigger();
        JournaledRunner runnerB = new JournaledRunner(stores, new JsonPayloadCodec(),
                Clock.systemUTC(), "test", "b", Duration.ofSeconds(30));
        TriggeredExecutions replicaB = new TriggeredExecutions(runnerB, Clock.systemUTC(),
                Map.of(trigger.ref(), trigger), Map.of(),
                new DeadLetters(runnerB, Clock.systemUTC(), Set.of()), new Capturing());
        Capturing workersA = new Capturing();
        TriggeredExecutions replicaA = replica(stores, "a", trigger, workersA);
        // An older execution waits unowned while replica b runs a newer one of the same ship
        assertTrue(replicaB.start(trigger, event("d", "IMO1"), false));
        tick();
        assertTrue(replicaB.start(trigger, event("e", "IMO1"), false));
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread other = Thread.ofVirtual().start(() -> {
            try {
                runnerB.run(io.ikanos.durable.ExecutionRequest.of(new ExecutionId(
                        TriggeredExecutions.baseId("voyages.track", "e")), null), view -> {
                            held.countDown();
                            try {
                                release.await();
                            } catch (InterruptedException e) {
                                Thread.currentThread().interrupt();
                            }
                            throw new IllegalStateException("done");
                        }, request -> null);
            } catch (RuntimeException e) {
                // Ends the run, its lease released
            }
        });
        try {
            assertTrue(held.await(10, TimeUnit.SECONDS));
            assertEquals(0, replicaA.resume(), "the lane is replica b's while it runs one");
            assertEquals(0, workersA.tasks.size());
        } finally {
            release.countDown();
            other.join();
        }
        // Nobody runs the lane now: replica a takes it over whole, in order
        assertEquals(2, replicaA.resume());
        assertEquals(1, workersA.tasks.size(), "the newer one waits behind the older");
    }

    @Test
    void aLaneLongerThanTheScanShouldBeTakenOverWhole() {
        Stores stores = sharedStores();
        FlowTrigger trigger = orderedTrigger();
        TriggeredExecutions replicaB = replica(stores, "b", trigger, new Capturing());
        int count = TriggeredExecutions.LANE_SCAN * 2 + 3;
        for (int i = 0; i < count; i++) {
            assertTrue(replicaB.start(trigger, event("e" + i, "IMO1"), false));
        }
        // Replica b stopped with all of them unowned: replica a takes the lane over whole
        Capturing workersA = new Capturing();
        TriggeredExecutions replicaA = replica(stores, "a", trigger, workersA);
        assertEquals(count, replicaA.resume());
        assertEquals(1, workersA.tasks.size(), "one at a time, in their lane");
    }

    @Test
    void droppedTasksShouldNeverRunAndFreeTheLaneOnceTheRunningOneEnds() {
        Capturing workers = new Capturing();
        OrderedLanes lanes = new OrderedLanes(workers);
        List<String> ran = new ArrayList<>();
        lanes.execute("k", () -> ran.add("first"));
        lanes.execute("k", () -> ran.add("second"));
        lanes.execute("k", () -> ran.add("third"));

        assertEquals(2, lanes.drop("k").size());
        workers.tasks.get(0).run();
        assertEquals(List.of("first"), ran);
        assertEquals(1, workers.tasks.size());
        assertEquals(0, lanes.waitingCount());
        // The lane is free again: the next task runs at once
        lanes.execute("k", () -> ran.add("fourth"));
        assertEquals(2, workers.tasks.size());
    }

    /** So that each execution is created after the one before, even on a coarse clock. */
    private static void tick() throws InterruptedException {
        Thread.sleep(5);
    }

    private static TriggeredExecutions replica(Stores stores, String owner, FlowTrigger trigger,
            Capturing workers) {
        JournaledRunner runner = new JournaledRunner(stores, new JsonPayloadCodec(),
                Clock.systemUTC(), "test", owner, Duration.ofSeconds(30));
        return new TriggeredExecutions(runner, Clock.systemUTC(),
                Map.of(trigger.ref(), trigger), Map.of(),
                new DeadLetters(runner, Clock.systemUTC(), Set.of()), workers);
    }

    private static FlowTrigger orderedTrigger() {
        FlowTrigger trigger = Mockito.mock(FlowTrigger.class);
        Mockito.when(trigger.ref()).thenReturn("voyages.track");
        Mockito.when(trigger.isOrdered()).thenReturn(true);
        Mockito.when(trigger.keyTtl(Mockito.anyBoolean())).thenReturn(Duration.ofHours(1));
        Mockito.when(trigger.inputs(Mockito.any())).thenReturn(Map.of());
        Mockito.when(trigger.key(Mockito.any()))
                .thenAnswer(call -> ((EventEnvelope) call.getArgument(0)).eventId());
        Mockito.when(trigger.lane(Mockito.any())).thenAnswer(
                call -> "voyages.track\nkey\n" + ((EventEnvelope) call.getArgument(0)).key());
        return trigger;
    }

    private static EventEnvelope event(String id, String key) {
        return new EventEnvelope(id, "registry.ship-moved", Instant.now(),
                JsonNodeFactory.instance.objectNode(), Map.of(), null, key);
    }

    /** An executor that keeps what it is given, and runs nothing. */
    private static final class Capturing extends AbstractExecutorService {
        final List<Runnable> tasks = new ArrayList<>();

        @Override
        public void execute(Runnable task) {
            tasks.add(task);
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

    /** Memory stores whose journal declares that several replicas share them. */
    private static Stores sharedStores() {
        return shared(MemoryStoreProvider.openStores(Clock.systemUTC()));
    }

    /** The stores, with a journal that declares that several replicas share them. */
    private static Stores shared(Stores memory) {
        JournalStore journal = memory.journal();
        JournalStore shared = new JournalStore() {
            @Override
            public Set<StoreFeature> features() {
                Set<StoreFeature> features = new HashSet<>(journal.features());
                features.add(StoreFeature.SHARED);
                return features;
            }

            @Override
            public void append(ExecutionId id, long expected, long token,
                    List<JournalEntry> entries)
                    throws io.ikanos.durable.store.ConcurrentAppendException {
                journal.append(id, expected, token, entries);
            }

            @Override
            public void append(ExecutionId id, long expected, long token,
                    List<JournalEntry> entries,
                    List<io.ikanos.durable.store.EventRecord> events)
                    throws io.ikanos.durable.store.ConcurrentAppendException {
                journal.append(id, expected, token, entries, events);
            }

            @Override
            public List<JournalEntry> read(ExecutionId id) {
                return journal.read(id);
            }

            @Override
            public void truncate(ExecutionId id) {
                journal.truncate(id);
            }
        };
        return new Stores(shared, memory.index(), memory.queue(), memory.inbox(), memory.blobs(),
                memory.events(), memory.subscriptions(), memory.onClose());
    }
}
