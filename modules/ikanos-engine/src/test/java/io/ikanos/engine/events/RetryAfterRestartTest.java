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

import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.BooleanSupplier;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.RetryPolicy;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.JournalEntry;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.jdbc.H2StoreProvider;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.execution.JsonPayloadCodec;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * The delay of {@code onFailure.retry} across a restart (#1586): it is not kept in the store, so
 * a pending attempt waits it again in full, however long the process was stopped.
 */
class RetryAfterRestartTest {

    private static final String REF = "customers.sync";
    private static final String EVENT = "crm.customer-updated";
    private static final ExecutionId ID =
            new ExecutionId(TriggeredExecutions.baseId(REF, "e1"));
    /** Also the time the first process has to stop once the retry is pending. */
    private static final Duration DELAY = Duration.ofSeconds(3);

    @TempDir
    Path folder;

    /** When each attempt of the flow ran, on the monotonic clock. */
    private final List<Long> attempts = new CopyOnWriteArrayList<>();

    @Test
    void aRetryPendingAtARestartShouldWaitItsDelayAgainInFull() throws Exception {
        FlowTrigger trigger = failingOnce();

        try (Stores stores = open()) {
            JournaledRunner runner = runner(stores);
            TriggeredExecutions first = executions(runner, trigger);
            assertTrue(first.start(trigger, event(), false));
            await(() -> retryPending(stores), "the second attempt is pending");
            assertEquals(0, first.drain(Duration.ofSeconds(20)));
            assertEquals(1, attempts.size(), "stopped before the second attempt");
            assertEquals(ExecutionStatus.RUNNING, runner.status(ID).orElseThrow());
        }

        // Stopped for the whole delay: one counted from the failure would be over
        Thread.sleep(DELAY);

        try (Stores stores = open()) {
            JournaledRunner runner = runner(stores);
            TriggeredExecutions second = executions(runner, trigger);
            long resumedAt = System.nanoTime();
            assertEquals(1, second.resume());
            await(() -> runner.status(ID).orElseThrow() == ExecutionStatus.COMPLETED,
                    "the second attempt completes the execution");
            assertEquals(0, second.drain(Duration.ofSeconds(20)));

            assertEquals(2, attempts.size());
            // A lower bound only: a slow machine makes the wait longer, never shorter
            Duration waited = Duration.ofNanos(attempts.get(1) - resumedAt);
            assertTrue(waited.compareTo(DELAY) >= 0, "waited " + waited + " of " + DELAY);
        }
    }

    /** Whether the first attempt failed and the second is scheduled, with no outcome. */
    private static boolean retryPending(Stores stores) {
        List<JournalEntry> journal = stores.journal().read(ID);
        JournalEntry last = journal.get(journal.size() - 1);
        return last.kind() == JournalEntry.Kind.ACTION_SCHEDULED
                && last.path().equals(TriggeredExecutions.attemptPath(2));
    }

    private Stores open() {
        return H2StoreProvider.openStores(folder.resolve("store"), Clock.systemUTC());
    }

    private static JournaledRunner runner(Stores stores) {
        return new JournaledRunner(stores, new JsonPayloadCodec(), Clock.systemUTC(), "test");
    }

    private static TriggeredExecutions executions(JournaledRunner runner, FlowTrigger trigger) {
        return new TriggeredExecutions(runner, Clock.systemUTC(), Map.of(REF, trigger),
                Map.of(EVENT, new RetryPolicy(2, DELAY, 1.0, DELAY)),
                new DeadLetters(runner, Clock.systemUTC(), Set.of()));
    }

    private static EventEnvelope event() {
        return new EventEnvelope("e1", EVENT, Instant.EPOCH,
                JsonNodeFactory.instance.objectNode(), Map.of(), null, null);
    }

    /** A trigger whose flow fails the first time it runs. */
    private FlowTrigger failingOnce() throws Exception {
        AggregateFlow flow = Mockito.mock(AggregateFlow.class);
        Mockito.when(flow.execute(Mockito.any())).thenAnswer(call -> {
            attempts.add(System.nanoTime());
            if (attempts.size() == 1) {
                throw new IllegalStateException("The upstream is down");
            }
            return null;
        });
        FlowTrigger trigger = Mockito.mock(FlowTrigger.class);
        Mockito.when(trigger.ref()).thenReturn(REF);
        Mockito.when(trigger.flow()).thenReturn(flow);
        Mockito.when(trigger.key(Mockito.any())).thenReturn("e1");
        Mockito.when(trigger.keyTtl(Mockito.anyBoolean())).thenReturn(Duration.ofHours(1));
        Mockito.when(trigger.inputs(Mockito.any())).thenReturn(Map.of());
        return trigger;
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), what);
    }
}
