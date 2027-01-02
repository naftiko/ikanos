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
import java.nio.file.Path;
import java.sql.Connection;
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
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.Mockito;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.jdbc.H2StoreProvider;
import io.ikanos.durable.store.jdbc.PostgresStoreProvider;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * The unfinished runs of one version of a capability once another version runs on their store
 * (#1629): a store of one process fails them at once; on a shared store they are left to the
 * replicas of their version until none ran them for an hour. Failed, a run leaves one dead
 * letter to replay, and holds neither its schedule nor its lane any more.
 */
class RunsAcrossRedeployTest {

    private static final String REF = "voyages.follow";
    private static final String EVENT = "registry.ship-moved";
    private static final AtomicInteger SCHEMAS = new AtomicInteger();

    /** Started by the first test that needs it. */
    private static EmbeddedPostgres postgres;

    /** The stores of one process: no other replica can run what is left on them. */
    enum Mode {
        MEMORY, LOCAL
    }

    @TempDir
    Path folder;

    private final List<Stores> opened = new ArrayList<>();
    private final List<Replica> replicas = new ArrayList<>();
    /** {@code <version> <event>} of each time a flow ran, in order. */
    private final List<String> ran = new CopyOnWriteArrayList<>();
    /** The time the runs of another version are watched by. */
    private final TestClock clock = new TestClock();

    @AfterEach
    void close() {
        replicas.forEach(replica -> replica.executions.drain(Duration.ofSeconds(10)));
        replicas.forEach(replica -> replica.runner.close());
        opened.forEach(Stores::close);
    }

    @AfterAll
    static void stopServer() throws IOException {
        if (postgres != null) {
            postgres.close();
            postgres = null;
        }
    }

    // A store of one process

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aRunCutShortShouldLeaveADeadLetterWhenTheCapabilityChanged(Mode mode) {
        Stores stores = open(mode);
        ExecutionId id = stranded(new Replica(stores, "v1", flow(false)), "e1");

        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();

        assertEquals(ExecutionStatus.FAILED, next.status(id));
        List<DeadLetters.Entry> letters = next.letters.list(10);
        assertEquals(1, letters.size(), letters.toString());
        assertEquals(REF, letters.get(0).where());
        assertEquals("spec-changed", letters.get(0).failure().errorClass());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void aParkedRunShouldNotHoldItsFlowWhenTheCapabilityChanged(Mode mode) throws Exception {
        Stores stores = open(mode);
        ExecutionId id = parked(new Replica(stores, "v1", flow(true)), "e1");

        Replica next = new Replica(stores, "v2", flow(false));
        assertTrue(next.executions.isRunning(REF));
        next.executions.resume();

        assertEquals(ExecutionStatus.FAILED, next.status(id));
        assertFalse(next.executions.isRunning(REF), "what overlap: skip and queue look at");
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void everyRunOfAnotherVersionShouldFailAtTheStartHoweverManyRunsWait(Mode mode) {
        Stores stores = open(mode);
        // Older runs of the version that starts, parked and fine
        for (int i = 0; i < 1_100; i++) {
            stores.index().create(new ExecutionRecord(new ExecutionId("parked-" + i), "v2",
                    "event:" + REF, ExecutionStatus.SUSPENDED, Instant.EPOCH.plusSeconds(i), null,
                    Map.of(TriggeredExecutions.TRIGGER, REF)));
        }
        Replica old = new Replica(stores, "v1", flow(true));
        for (int i = 0; i <= OtherVersionRuns.PAGE; i++) {
            ExecutionId id = stranded(old, "e" + i);
            stores.index().updateStatus(id, ExecutionStatus.SUSPENDED);
        }

        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();

        assertEquals(OtherVersionRuns.PAGE + 1, next.letters.list(2_000).size());
        assertEquals(1_100, next.runner.listLabelled(ExecutionStatus.SUSPENDED,
                TriggeredExecutions.TRIGGER, REF, null, 10_000).size());
    }

    @Test
    void anEventShouldFailAParkedRunNoOtherProcessCanWake() throws Exception {
        Stores stores = open(Mode.LOCAL);
        ExecutionId id = parked(new Replica(stores, "v1", flow(true)), "e1");
        Replica next = new Replica(stores, "v2", flow(true));

        arrive(next, id);
        assertFalse(next.executions.wake(id));

        assertEquals(ExecutionStatus.FAILED, next.status(id));
        assertEquals(1, next.letters.list(10).size());
    }

    // The dead letter

    @Test
    void aReplayShouldStartTheFlowAgainOnceWithTheSameInputs() throws Exception {
        Stores stores = open(Mode.LOCAL);
        stranded(new Replica(stores, "v1", flow(false)), "e1");
        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();
        assertEquals(List.of(), ran, "nothing is replayed unasked");

        DeadLetters.Entry letter = next.letters.list(10).get(0);
        assertEquals(DeadLetters.FLOW, letter.kind());
        assertEquals(event("e1").toJson(), letter.event());
        assertTrue(letter.failure().message().contains("repeats the calls"),
                letter.failure().message());
        ExecutionId replay = new ExecutionId(next.executions.replay(letter));

        await(() -> next.status(replay) == ExecutionStatus.COMPLETED, "the replay ends");
        assertEquals(List.of("v2 e1"), ran);
        assertEquals(List.of(), next.letters.list(10));
        assertTrue(next.letters.get(letter.id()).isEmpty());
        assertThrows(DeadLetters.AlreadyReplayed.class, () -> next.executions.replay(letter));
    }

    @Test
    void aReplayShouldBeRefusedWhileNoFlowOfThatNameIsTriggered() {
        Stores stores = open(Mode.LOCAL);
        stranded(new Replica(stores, "v1", flow(false)), "e1");
        Replica without = new Replica(stores, "v2", null);
        without.executions.resume();

        DeadLetters.Entry letter = without.letters.list(10).get(0);
        IllegalArgumentException refused = assertThrows(IllegalArgumentException.class,
                () -> without.executions.replay(letter));

        assertEquals("Flow '" + REF + "' is not started by events any more",
                refused.getMessage());
        assertEquals(1, without.letters.list(10).size(), "kept for a version that has it");
    }

    @Test
    void aRunOfASourceThatKeepsDeadLettersShouldBeItsOwn() {
        Stores stores = open(Mode.LOCAL);
        ExecutionId id = stranded(new Replica(stores, "v1", flow(false), Set.of(EVENT)), "e1");
        // The new version's source keeps none any more
        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();

        assertEquals(List.of(id.value()),
                next.letters.list(10).stream().map(DeadLetters.Entry::id).toList());
        assertTrue(next.letters.get(id.value()).isPresent());
    }

    @Test
    void aDeadLetterShouldShowOnlyOnceItsRunFailed() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(true));
        ExecutionId id = parked(old, "e1");
        Replica next = new Replica(stores, "v2", flow(true));
        ExecutionRecord run = next.runner.record(id).orElseThrow();

        // A process that stopped once it had recorded the dead letter, before it failed the run
        next.letters.ofRun(run, (JsonNode) next.runner.input(id).orElseThrow(),
                OtherVersionRuns.CHANGED);
        assertEquals(List.of(), next.letters.list(10));

        next.executions.resume();
        clock.pass(OtherVersionRuns.GRACE);
        next.executions.resume();
        assertEquals(1, next.letters.list(10).size());
    }

    @Test
    void aDeadLetterCutShortShouldBeRecordedAgainWithItsEvent() throws Exception {
        Stores stores = open(Mode.LOCAL);
        ExecutionId id = stranded(new Replica(stores, "v1", flow(false)), "e1");
        Replica next = new Replica(stores, "v2", flow(false));
        // A process that stopped between the letter's entry in the index and its input
        assertTrue(next.runner.create(ExecutionRequest.of(new ExecutionId("dead-letter:run:"
                + TriggeredExecutions.digest(id.value())), null), "dead-letter:run"));

        next.executions.resume();

        List<DeadLetters.Entry> letters = next.letters.list(10);
        assertEquals(1, letters.size());
        assertEquals("e1", letters.get(0).event().path("eventId").asString());
    }

    @Test
    void aRunThatWentOnShouldHaveNoDeadLetter() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(true));
        ExecutionId id = parked(old, "e1");
        Replica next = new Replica(stores, "v2", flow(true));
        next.letters.ofRun(next.runner.record(id).orElseThrow(),
                (JsonNode) next.runner.input(id).orElseThrow(), OtherVersionRuns.CHANGED);

        arrive(old, id);
        assertTrue(old.executions.wake(id));
        await(() -> old.status(id) == ExecutionStatus.COMPLETED, "the run ends");

        assertEquals(List.of(), next.letters.list(10));
    }

    @Test
    void aRunCutShortWhileItWasRecordedShouldFailAtOnceWithNothingToReplay() throws Exception {
        Stores stores = shared();
        ExecutionId id = new ExecutionId("on:" + REF + ":cut");
        stores.index().create(new ExecutionRecord(id, "v1", "event:" + REF,
                ExecutionStatus.RUNNING, Instant.now(), null,
                Map.of(TriggeredExecutions.TRIGGER, REF)));

        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();

        assertEquals(ExecutionStatus.FAILED, next.status(id));
        assertEquals(List.of(), next.letters.list(10));
    }

    @Test
    void aRunWhoseEndIsJournaledShouldKeepIt() throws Exception {
        Stores stores = open(Mode.LOCAL);
        Replica old = new Replica(stores, "v1", flow(false));
        assertTrue(old.executions.start(old.trigger, event("e1"), false));
        ExecutionId id = new ExecutionId(TriggeredExecutions.baseId(REF, "e1"));
        await(() -> old.status(id) == ExecutionStatus.COMPLETED, "the run ends");
        // Stopped between the journal's last entry and the status
        stores.index().updateStatus(id, ExecutionStatus.RUNNING);

        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();

        assertEquals(ExecutionStatus.COMPLETED, next.status(id));
        assertEquals(List.of(), next.letters.list(10));
    }

    // A store that replicas share

    @Test
    void runsOfAnotherVersionShouldFailOnceNoReplicaRanThemForAnHour() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(true));
        ExecutionId waits = parked(old, "e1");
        ExecutionId cut = stranded(old, "e2");
        Replica next = new Replica(stores, "v2", flow(false));

        // Counted from the first sight: when they started or parked is no matter
        clock.pass(Duration.ofDays(10));
        next.executions.resume();
        clock.pass(OtherVersionRuns.GRACE.minusSeconds(1));
        next.executions.resume();
        assertEquals(ExecutionStatus.SUSPENDED, next.status(waits));
        assertEquals(ExecutionStatus.RUNNING, next.status(cut));
        assertTrue(next.executions.isRunning(REF));

        clock.pass(Duration.ofSeconds(1));
        next.executions.resume();
        assertEquals(ExecutionStatus.FAILED, next.status(waits));
        assertEquals(ExecutionStatus.FAILED, next.status(cut));
        assertFalse(next.executions.isRunning(REF));
        assertEquals(2, next.letters.list(10).size());
    }

    @Test
    void aRunAReplicaOfItsVersionRanMeanwhileShouldBeLeftAnotherHour() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(true));
        ExecutionId id = parked(old, "e1");
        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();

        // Woken, then parked again between two sweeps, which see it parked both times
        assertTrue(old.executions.wake(id));
        await(() -> ran.size() == 2 && old.status(id) == ExecutionStatus.SUSPENDED,
                "the run parks again");
        clock.pass(OtherVersionRuns.GRACE);
        next.executions.resume();
        assertEquals(ExecutionStatus.SUSPENDED, next.status(id));

        next.executions.resume();
        clock.pass(OtherVersionRuns.GRACE);
        next.executions.resume();
        assertEquals(ExecutionStatus.FAILED, next.status(id));
    }

    @Test
    void aRollbackWithinTheHourShouldGoOnWithTheRuns() throws Exception {
        Stores stores = shared();
        ExecutionId id = stranded(new Replica(stores, "v1", flow(false)), "e1");
        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();
        clock.pass(OtherVersionRuns.GRACE.minusSeconds(1));
        next.executions.resume();

        Replica back = new Replica(stores, "v1", flow(false));
        assertEquals(1, back.executions.resume());
        await(() -> back.status(id) == ExecutionStatus.COMPLETED, "the run goes on");
        assertEquals(List.of("v1 e1"), ran);
    }

    @Test
    void replicasThatFailTheSameRunAtOnceShouldLeaveOneDeadLetter() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(true));
        for (int i = 0; i < 10; i++) {
            parked(old, "e" + i);
        }
        Replica a = new Replica(stores, "v2", flow(false));
        Replica b = new Replica(stores, "v2", flow(false));
        a.executions.resume();
        b.executions.resume();
        clock.pass(OtherVersionRuns.GRACE);

        Thread other = Thread.ofVirtual().start(b.executions::resume);
        a.executions.resume();
        other.join();

        assertEquals(10, a.letters.list(100).size());
        assertEquals(List.of(), a.runner.listLabelled(ExecutionStatus.SUSPENDED,
                TriggeredExecutions.TRIGGER, REF, null, 10));
    }

    @Test
    void aRunWokenAsItIsFailedShouldEitherGoOnOrLeaveADeadLetter() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(true));
        Replica next = new Replica(stores, "v2", flow(false));
        List<ExecutionId> runs = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            runs.add(parked(old, "e" + i));
        }
        next.executions.resume();
        runs.forEach(id -> arrive(old, id));
        clock.pass(OtherVersionRuns.GRACE);
        // Left to be woken until then, so this sweep fails them
        next.executions.resume();
        clock.pass(next.runner.leaseFor().multipliedBy(OtherVersionRuns.WAKE_SWEEPS));

        Thread sweep = Thread.ofVirtual().start(next.executions::resume);
        for (int i = runs.size() - 1; i >= 0; i--) {
            old.executions.wake(runs.get(i));
        }
        sweep.join();
        await(() -> {
            // One woken while the other replica held its lease is taken over at the next sweep
            old.executions.resume();
            return runs.stream().allMatch(id -> old.status(id).isTerminal());
        }, "every run ends");

        long failed = runs.stream().filter(id -> old.status(id) == ExecutionStatus.FAILED)
                .count();
        assertEquals(failed, next.letters.list(100).size());
        assertEquals(20 + 20 - failed, ran.size(), "one that failed did not run again");
    }

    /** The wake comes once the failure is decided and before the parked run is taken from it. */
    @Test
    void aRunWokenAfterItsDeadLetterWasRecordedShouldGoOn() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(true));
        ExecutionId id = parked(old, "e1");
        Replica next = new Replica(stores, "v2", flow(false));
        DeadLetters letters = Mockito.spy(next.letters);
        Mockito.doAnswer(call -> {
            call.callRealMethod();
            arrive(old, id);
            old.executions.wake(id);
            return null;
        }).when(letters).ofRun(Mockito.any(), Mockito.any(), Mockito.any());
        TriggeredExecutions executions = new TriggeredExecutions(next.runner, clock,
                Map.of(REF, next.trigger), Map.of(), letters, new Idle());
        executions.resume();
        clock.pass(OtherVersionRuns.GRACE);
        executions.resume();

        Mockito.verify(letters).ofRun(Mockito.any(), Mockito.any(), Mockito.any());
        await(() -> {
            old.executions.resume();
            return old.status(id).isTerminal();
        }, "the run ends");
        assertEquals(ExecutionStatus.COMPLETED, old.status(id));
        assertEquals(List.of(), next.letters.list(10));
    }

    @Test
    void aSweepShouldGoOnFromWhereTheLastOneStopped() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(false));
        for (int i = 0; i <= OtherVersionRuns.PAGE; i++) {
            stranded(old, "e" + i);
        }
        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();
        next.executions.resume();
        clock.pass(OtherVersionRuns.GRACE);

        next.executions.resume();
        assertEquals(OtherVersionRuns.PAGE, next.letters.list(2_000).size());
        next.executions.resume();
        assertEquals(OtherVersionRuns.PAGE + 1, next.letters.list(2_000).size());
    }

    // Ordered lanes, on a shared store

    @Test
    void aLaneShouldWaitForARunOfAnotherVersionThenGoOn() throws Exception {
        Stores stores = shared();
        ExecutionId first = stranded(new Replica(stores, "v1", ordered()), "e1");
        Replica next = new Replica(stores, "v2", ordered());
        ExecutionId second = stranded(next, "e2");

        assertEquals(0, next.executions.resume());
        assertTrue(next.executions.start(next.trigger, event("e3"), false));
        clock.pass(OtherVersionRuns.GRACE.minusSeconds(1));
        assertEquals(0, next.executions.resume());
        assertEquals(List.of(), ran);

        clock.pass(Duration.ofSeconds(1));
        assertEquals(2, next.executions.resume());
        assertEquals(ExecutionStatus.FAILED, next.status(first));
        await(() -> ran.size() == 2, "the lane goes on");
        await(() -> next.status(second) == ExecutionStatus.COMPLETED, "the second run ends");
        assertEquals(List.of("v2 e2", "v2 e3"), ran);
    }

    @Test
    void aLaneShouldRunWhatComesBeforeTheRunOfAnotherVersion() throws Exception {
        Stores stores = shared();
        Replica next = new Replica(stores, "v2", ordered());
        ExecutionId first = stranded(next, "e1");
        Replica old = new Replica(stores, "v1", ordered());
        ExecutionId second = stranded(old, "e2");
        ExecutionId third = stranded(next, "e3");

        assertEquals(0, old.executions.resume(), "e1 comes first");
        assertEquals(1, next.executions.resume());
        await(() -> next.status(first) == ExecutionStatus.COMPLETED, "the first run ends");
        assertEquals(0, next.executions.resume(), "e2 comes first");
        assertEquals(1, old.executions.resume());
        await(() -> old.status(second) == ExecutionStatus.COMPLETED, "the second run ends");
        assertEquals(1, next.executions.resume());
        await(() -> next.status(third) == ExecutionStatus.COMPLETED, "the third run ends");
        assertEquals(List.of("v2 e1", "v1 e2", "v2 e3"), ran);
    }

    @Test
    void aRunSomethingJustArrivedForShouldBeLeftToBeWoken() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(true));
        ExecutionId woken = parked(old, "e1");
        ExecutionId left = parked(old, "e2");
        Replica next = new Replica(stores, "v2", flow(false));
        next.executions.resume();
        clock.pass(OtherVersionRuns.GRACE);
        arrive(next, woken);
        arrive(next, left);
        next.executions.resume();
        assertEquals(ExecutionStatus.SUSPENDED, next.status(woken));
        assertEquals(ExecutionStatus.SUSPENDED, next.status(left));

        assertTrue(old.executions.wake(woken));
        await(() -> old.status(woken) == ExecutionStatus.COMPLETED, "its version reads it");
        clock.pass(next.runner.leaseFor().multipliedBy(OtherVersionRuns.WAKE_SWEEPS));
        next.executions.resume();
        assertEquals(ExecutionStatus.FAILED, next.status(left));
        assertEquals(1, next.letters.list(10).size());
    }

    @Test
    void aRunThatCouldNotBeFailedAtTheStartShouldBeTriedAgain() throws Exception {
        Stores stores = open(Mode.LOCAL);
        ExecutionId id = stranded(new Replica(stores, "v1", flow(false)), "e1");
        Replica next = new Replica(stores, "v2", flow(false));
        DeadLetters broken = Mockito.spy(next.letters);
        Mockito.doThrow(new IllegalStateException("the store is down")).doCallRealMethod()
                .when(broken).ofRun(Mockito.any(), Mockito.any(), Mockito.any());
        TriggeredExecutions executions = new TriggeredExecutions(next.runner, clock,
                Map.of(REF, next.trigger), Map.of(), broken, new Idle());
        executions.resume();
        assertEquals(ExecutionStatus.RUNNING, next.status(id));

        executions.retryOtherVersions();
        assertEquals(ExecutionStatus.FAILED, next.status(id));
        assertEquals(1, next.letters.list(10).size());
        executions.retryOtherVersions();
        Mockito.verify(broken, Mockito.times(2)).ofRun(Mockito.any(), Mockito.any(),
                Mockito.any());
    }

    @Test
    void theRunsLeftInALaneShouldAllFailAfterTheSameHour() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", ordered());
        for (int i = 0; i < 3; i++) {
            stranded(old, "e" + i);
        }
        Replica next = new Replica(stores, "v2", ordered());
        next.executions.resume();
        clock.pass(OtherVersionRuns.GRACE);
        next.executions.resume();

        assertEquals(3, next.letters.list(10).size());
    }

    @Test
    void aLaneThatMovesOnShouldBeLeftToTheReplicaThatRunsIt() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", ordered());
        ExecutionId first = stranded(old, "e1");
        ExecutionId second = stranded(old, "e2");
        Replica next = new Replica(stores, "v2", ordered());
        next.executions.resume();
        // The first ended between two sweeps, neither of which saw it run
        old.runner.cancel(first);
        clock.pass(OtherVersionRuns.GRACE);
        next.executions.resume();
        assertEquals(ExecutionStatus.RUNNING, next.status(second));

        clock.pass(OtherVersionRuns.GRACE);
        next.executions.resume();
        assertEquals(ExecutionStatus.FAILED, next.status(second));
    }

    @Test
    void aRunThatWaitsBehindThisVersionShouldNotLoseItsHour() throws Exception {
        Stores stores = shared();
        Replica next = new Replica(stores, "v2", ordered());
        ExecutionId first = stranded(next, "e1");
        ExecutionId second = stranded(new Replica(stores, "v1", ordered()), "e2");
        TriggeredExecutions busy = new TriggeredExecutions(next.runner, clock,
                Map.of(REF, next.trigger), Map.of(), next.letters, new Idle());
        busy.resume();
        clock.pass(OtherVersionRuns.GRACE);
        busy.resume();
        assertEquals(ExecutionStatus.RUNNING, next.status(second));

        next.runner.cancel(first);
        busy.resume();
        assertEquals(ExecutionStatus.RUNNING, next.status(second), "its turn has just come");
    }

    @Test
    void aReplicaShouldLeaveAnUnownedRunOfAnotherVersionAlone() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(false));
        ExecutionId id = stranded(new Replica(stores, "v2", flow(false)), "e1");

        old.executions.resume();
        assertEquals(ExecutionStatus.RUNNING, old.status(id));

        Replica next = new Replica(stores, "v2", flow(false));
        assertEquals(1, next.executions.resume());
        await(() -> next.status(id) == ExecutionStatus.COMPLETED, "the run ends on its version");
        assertEquals(List.of("v2 e1"), ran);
    }

    @Test
    void anEventShouldWaitForAReplicaOfTheVersionOfTheRunItWakes() throws Exception {
        Stores stores = shared();
        Replica old = new Replica(stores, "v1", flow(true));
        ExecutionId id = parked(old, "e1");
        Replica next = new Replica(stores, "v2", flow(true));

        arrive(next, id);
        assertFalse(next.executions.wake(id));
        assertEquals(0, next.executions.wakeArrived());
        assertEquals(ExecutionStatus.SUSPENDED, next.status(id));
        assertTrue(next.runner.hasPendingUpdates(id), "still to be read");

        old.executions.resume();
        await(() -> old.status(id) == ExecutionStatus.COMPLETED, "its version reads the event");
        assertEquals(List.of("v1 e1", "v1 e1"), ran);
    }

    // What the tests run

    /** A replica, or the only process, of one version of the capability. */
    private final class Replica {
        final String version;
        final JournaledRunner runner;
        final DeadLetters letters;
        final TriggeredExecutions executions;
        final FlowTrigger trigger;

        Replica(Stores stores, String version, FlowTrigger trigger) {
            this(stores, version, trigger, Set.of());
        }

        /** @param kept the sources that declare {@code deadLetter: store} */
        Replica(Stores stores, String version, FlowTrigger trigger, Set<String> kept) {
            this.version = version;
            this.trigger = trigger;
            this.runner = new JournaledRunner(stores, new JsonPayloadCodec(), Clock.systemUTC(),
                    version);
            this.letters = new DeadLetters(runner, Clock.systemUTC(), kept);
            this.executions = new TriggeredExecutions(runner, clock,
                    trigger == null ? Map.of() : Map.of(REF, trigger), Map.of(), letters,
                    Executors.newVirtualThreadPerTaskExecutor());
            if (trigger != null) {
                behave(this);
            }
            replicas.add(this);
        }

        ExecutionStatus status(ExecutionId id) {
            return runner.status(id).orElseThrow();
        }
    }

    /** Whether the flow of a trigger waits for an event before it ends. */
    private final Map<FlowTrigger, Boolean> waiting = new java.util.IdentityHashMap<>();

    /** A trigger whose flow ends at once, or parks until something arrived for its steps. */
    private FlowTrigger flow(boolean parks) {
        FlowTrigger trigger = Mockito.mock(FlowTrigger.class);
        AggregateFlow flow = Mockito.mock(AggregateFlow.class);
        Mockito.when(trigger.ref()).thenReturn(REF);
        Mockito.when(trigger.flow()).thenReturn(flow);
        Mockito.when(trigger.key(Mockito.any()))
                .thenAnswer(call -> ((EventEnvelope) call.getArgument(0)).eventId());
        Mockito.when(trigger.keyTtl(Mockito.anyBoolean())).thenReturn(Duration.ofDays(365));
        Mockito.when(trigger.inputs(Mockito.any())).thenAnswer(
                call -> Map.of("id", ((EventEnvelope) call.getArgument(0)).eventId()));
        waiting.put(trigger, parks);
        return trigger;
    }

    /** A trigger whose runs go one at a time, all in one lane. */
    private FlowTrigger ordered() {
        FlowTrigger trigger = flow(false);
        Mockito.when(trigger.isOrdered()).thenReturn(true);
        Mockito.when(trigger.lane(Mockito.any())).thenReturn(REF + "\nkey\nIMO1");
        return trigger;
    }

    private void behave(Replica replica) {
        try {
            Mockito.when(replica.trigger.flow().execute(Mockito.any())).thenAnswer(call -> {
                Map<String, Object> inputs = call.getArgument(0);
                ran.add(replica.version + " " + inputs.get("id"));
                ExecutionId steps = DurableScope.steps(
                        DurableScope.rootExecution().orElseThrow(), 1);
                if (waiting.get(replica.trigger) && !replica.runner.hasPendingUpdates(steps)) {
                    throw new DurableScope.Parked(steps);
                }
                return null;
            });
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** A run its process recorded and never ran, as one that stopped at once. */
    private static ExecutionId stranded(Replica replica, String event) {
        TriggeredExecutions stopped = new TriggeredExecutions(replica.runner,
                Clock.systemUTC(), Map.of(REF, replica.trigger), Map.of(), replica.letters,
                new Idle());
        assertTrue(stopped.start(replica.trigger, event(event), false));
        try {
            // So that each is created after the one before, even on a coarse clock
            Thread.sleep(2);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        return new ExecutionId(TriggeredExecutions.baseId(REF, event));
    }

    private static ExecutionId parked(Replica replica, String event) throws Exception {
        assertTrue(replica.executions.start(replica.trigger, event(event), false));
        ExecutionId id = new ExecutionId(TriggeredExecutions.baseId(REF, event));
        await(() -> replica.status(id) == ExecutionStatus.SUSPENDED, "the run parks");
        return id;
    }

    /** What an event that ends a wait of the run delivers, short of the wake. */
    private static void arrive(Replica replica, ExecutionId id) {
        assertTrue(replica.runner.deliver(id, NodePath.of("awaited").child("wait"), true));
        assertTrue(replica.runner.deliver(DurableScope.steps(id, 1),
                NodePath.of("wait").child("arrival"), true));
    }

    private static EventEnvelope event(String id) {
        return new EventEnvelope(id, EVENT, Instant.EPOCH,
                JsonNodeFactory.instance.objectNode(), Map.of(), null, null);
    }

    private Stores open(Mode mode) {
        Stores stores = mode == Mode.MEMORY ? MemoryStoreProvider.openStores(Clock.systemUTC())
                : H2StoreProvider.openStores(folder.resolve("store"), Clock.systemUTC());
        opened.add(stores);
        return stores;
    }

    /** PostgreSQL stores in a schema of their own. */
    private Stores shared() throws Exception {
        Stores stores = PostgresStoreProvider.openStores(schema(), null, null,
                Clock.systemUTC());
        opened.add(stores);
        return stores;
    }

    private static synchronized String schema() throws Exception {
        if (postgres == null) {
            postgres = EmbeddedPostgres.builder().start();
        }
        String schema = "redeploy_" + SCHEMAS.incrementAndGet();
        try (Connection c = postgres.getPostgresDatabase().getConnection();
                Statement s = c.createStatement()) {
            s.execute("CREATE SCHEMA " + schema);
        }
        return postgres.getJdbcUrl("postgres", "postgres") + "&currentSchema=" + schema;
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    /** A clock that stands still until a test moves it. */
    private static final class TestClock extends Clock {
        private volatile Instant now = Instant.now();

        void pass(Duration time) {
            now = now.plus(time);
        }

        @Override
        public Instant instant() {
            return now;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }
    }

    /** An executor that runs nothing, as one of a process that stopped. */
    private static final class Idle extends AbstractExecutorService {

        @Override
        public void execute(Runnable task) {
            // Never run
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
}
