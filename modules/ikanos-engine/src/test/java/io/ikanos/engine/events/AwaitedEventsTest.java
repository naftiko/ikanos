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

import java.time.Duration;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.spec.util.OperationStepAwaitSpec;

/** The waits of a run that ended without them (#1629). */
class AwaitedEventsTest {

    private static final String REF = "voyages.follow";

    private final MovingClock clock = new MovingClock();
    private Stores stores;
    private JournaledRunner runner;
    private AwaitedEvents waits;

    @BeforeEach
    void open() {
        stores = MemoryStoreProvider.openStores(clock);
        runner = new JournaledRunner(stores, new JsonPayloadCodec(), clock, "v1");
        waits = new AwaitedEvents(runner, stores.index(), stores.queue(), clock, List.of(),
                10_000, id -> {
                });
        waits.useTimers(new DurableTimers(stores.queue(), "a", Map.of()));
    }

    @AfterEach
    void close() {
        runner.close();
        stores.close();
    }

    @Test
    void endShouldEndTheWaitOfTheRunAloneAndItsTimer() {
        ExecutionId ended = waiting("ended");
        ExecutionId other = waiting("other");

        assertEquals(1, waits.end(ended));
        assertEquals(0, waits.end(ended));

        assertEquals(List.of(other.value()),
                waits.list(10).stream().map(wait -> wait.path("execution").asString()).toList());
        clock.pass(Duration.ofHours(1));
        ExecutionId timer = stores.queue().claim("a", Duration.ofMinutes(1)).orElseThrow()
                .executionId();
        assertTrue(timer.value().endsWith(AwaitedEvents.waitId(steps(other), arrival()).value()),
                timer.value());
        assertTrue(stores.queue().claim("a", Duration.ofMinutes(1)).isEmpty(),
                "the timer of the ended wait is gone");
        assertEquals(ExecutionStatus.COMPLETED,
                runner.status(AwaitedEvents.waitId(steps(ended), arrival())).orElseThrow());
    }

    /** Claimed by a replica that then ends the run: its due time is not the deadline any more. */
    @Test
    void aTimerClaimedBeforeItsRunEndedShouldFireOnceMoreForNothing() {
        ExecutionId ended = waiting("ended");
        clock.pass(Duration.ofHours(1));
        assertTrue(stores.queue().claim("b", DurableTimers.LEASE).isPresent());
        assertEquals(1, waits.end(ended));
        assertFalse(waits.anyOpen());

        clock.pass(DurableTimers.LEASE);
        DurableTimers timers = new DurableTimers(stores.queue(), "a",
                Map.of(AwaitedEvents.TIMER_KIND, waits::fire));
        assertEquals(1, timers.fireDue());
        clock.pass(Duration.ofHours(1));
        assertEquals(0, timers.fireDue());
        assertFalse(runner.hasPendingUpdates(ended), "no timeout for a run that ended");
    }

    @Test
    void aPassOverTheTimersShouldEndEvenWhenTheyComeDueAgainAtOnce() {
        waiting("a");
        waiting("b");
        clock.pass(Duration.ofHours(1));
        DurableTimers timers = new DurableTimers(stores.queue(), "a", Map.of(
                AwaitedEvents.TIMER_KIND, name -> java.util.Optional.of(clock.instant())));
        assertEquals(5, timers.fireDue(5));
    }

    private ExecutionId waiting(String run) {
        ExecutionId root = new ExecutionId(run);
        assertTrue(runner.start(ExecutionRequest.of(root, null), "event:" + REF,
                Map.of(TriggeredExecutions.TRIGGER, REF)));
        OperationStepAwaitSpec step = new OperationStepAwaitSpec("wait");
        step.setEvent("registry.ship-moved");
        step.setMatch("event.data.imo == imo");
        step.setTimeoutMs(60_000L);
        waits.register(step, root, steps(root), arrival(), Map.of("imo", "IMO1"));
        return root;
    }

    private static ExecutionId steps(ExecutionId root) {
        return new ExecutionId(root.value() + "/steps");
    }

    private static NodePath arrival() {
        return NodePath.of("wait").child("arrival");
    }

    /** A clock that stands still until a test moves it. */
    private static final class MovingClock extends java.time.Clock {
        private java.time.Instant now = java.time.Instant.parse("2026-12-31T10:00:00Z");

        void pass(Duration time) {
            now = now.plus(time);
        }

        @Override
        public java.time.Instant instant() {
            return now;
        }

        @Override
        public java.time.ZoneId getZone() {
            return java.time.ZoneOffset.UTC;
        }

        @Override
        public java.time.Clock withZone(java.time.ZoneId zone) {
            return this;
        }
    }
}
