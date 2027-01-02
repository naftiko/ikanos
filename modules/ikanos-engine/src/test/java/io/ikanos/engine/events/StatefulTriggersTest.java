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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.ExecutionRecord;
import io.ikanos.durable.store.ExecutionStatus;
import io.ikanos.durable.store.Lease;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.events.StatefulTriggers.Offer;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.spec.events.FlowTriggerSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;

/**
 * The stateful triggers (plan items 20 and 21): correlations, windows, debounce and throttle,
 * their buffers in the store, their durable timers and their bounds (B7).
 */
class StatefulTriggersTest {

    private static final String REF = "voyages.track";
    private static final Instant START = Instant.parse("2026-12-21T10:00:00.100Z");

    private final MutableClock clock = new MutableClock(START);
    private final Stores stores = MemoryStoreProvider.openStores(clock);
    private final JournaledRunner runner = new JournaledRunner(stores, new JsonPayloadCodec(),
            clock, "test");

    /** One process's triggers on the shared {@link #stores}. */
    private final class Process {
        final TriggeredExecutions executions;
        final StatefulTriggers stateful;
        final DurableTimers timers;

        Process(FlowTrigger trigger) {
            executions = new TriggeredExecutions(runner, clock, Map.of(REF, trigger), Map.of(),
                    new DeadLetters(runner, clock, Set.of()), new Capturing());
            stateful = new StatefulTriggers(stores.inbox(), clock, executions, List.of(trigger),
                    10_000);
            timers = new DurableTimers(stores.queue(), "a",
                    Map.of(StatefulTriggers.TIMER_KIND, stateful::fire));
            stateful.useTimers(timers);
        }
    }

    private static FlowTrigger trigger(String on) {
        AggregateFlow flow = Mockito.mock(AggregateFlow.class);
        Mockito.when(flow.getRef()).thenReturn(REF);
        FlowTriggerSpec spec = IkanosMappers.yaml().readValue(on, FlowTriggerSpec.class);
        return new FlowTrigger(flow, spec, 10_000);
    }

    private EventEnvelope event(String id, String name, String imo) {
        return new EventEnvelope(id, name, clock.instant(),
                JsonNodeFactory.instance.objectNode().put("imo", imo), Map.of());
    }

    /** The inputs of the executions started so far, oldest first. */
    private List<JsonNode> started() {
        List<JsonNode> inputs = new ArrayList<>();
        for (ExecutionRecord record : runner.listLabelled(ExecutionStatus.RUNNING,
                TriggeredExecutions.TRIGGER, REF, null, 100)) {
            inputs.add(((JsonNode) runner.input(record.executionId()).orElseThrow())
                    .path(TriggeredExecutions.INPUTS));
        }
        return inputs;
    }

    private int buffered(FlowTrigger trigger, Process process, String key) {
        return process.stateful.events(StatefulTriggers.bufferId(trigger, key)).size();
    }

    // Correlation

    @Test
    void aCorrelationShouldStartOnceEverySourceArrivedForItsKey() {
        FlowTrigger trigger = trigger("""
                events: [customs.cleared, port.berth-assigned]
                correlate: "$.data.imo"
                complete: all
                withinMs: 60000
                maxEvents: 10
                with: { imo: "$.correlation.key", berth: "$.correlation.berth-assigned.data.imo",
                        count: "$.correlation.count", late: "$.timedOut" }
                """);
        Process process = new Process(trigger);

        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("c1", "customs.cleared", "IMO1")));
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("c2", "customs.cleared", "IMO2")));
        assertEquals(Offer.REPEATED,
                process.stateful.offer(trigger, event("c1", "customs.cleared", "IMO1")),
                "a repeat of an event the buffer holds is dropped");
        assertEquals(List.of(), started());

        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("b1", "port.berth-assigned", "IMO1")));
        List<JsonNode> started = started();
        assertEquals(1, started.size());
        assertEquals("IMO1", started.get(0).path("imo").asString());
        assertEquals("IMO1", started.get(0).path("berth").asString());
        assertEquals(2, started.get(0).path("count").asInt());
        assertFalse(started.get(0).path("late").asBoolean());
        assertEquals(0, buffered(trigger, process, "IMO1"));
        assertEquals(1, buffered(trigger, process, "IMO2"), "another key correlates apart");
    }

    @Test
    void aCorrelationShouldCompleteOnACountOrACondition() {
        FlowTrigger byCount = trigger("""
                event: customs.cleared
                correlate: "$.data.imo"
                complete: { count: 2 }
                withinMs: 60000
                maxEvents: 10
                with: { count: "$.correlation.count" }
                """);
        Process counting = new Process(byCount);
        counting.stateful.offer(byCount, event("c1", "customs.cleared", "IMO1"));
        assertEquals(0, started().size());
        counting.stateful.offer(byCount, event("c2", "customs.cleared", "IMO1"));
        assertEquals(1, started().size());
        assertEquals(2, started().get(0).path("count").asInt());

        FlowTrigger byCondition = trigger("""
                event: customs.cleared
                correlate: "$.data.imo"
                complete: "correlation.count >= 3"
                withinMs: 60000
                maxEvents: 10
                """);
        Process conditional = new Process(byCondition);
        conditional.stateful.offer(byCondition, event("d1", "customs.cleared", "IMO9"));
        conditional.stateful.offer(byCondition, event("d2", "customs.cleared", "IMO9"));
        assertEquals(1, started().size());
        conditional.stateful.offer(byCondition, event("d3", "customs.cleared", "IMO9"));
        assertEquals(2, started().size());
    }

    @Test
    void anExpiredCorrelationShouldBeDiscardedByDefault() {
        FlowTrigger trigger = trigger("""
                events: [customs.cleared, port.berth-assigned]
                correlate: "$.data.imo"
                complete: all
                withinMs: 1000
                maxEvents: 10
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("c1", "customs.cleared", "IMO1"));

        clock.advance(Duration.ofMillis(999));
        assertEquals(0, process.timers.fireDue());
        clock.advance(Duration.ofMillis(1));
        assertEquals(1, process.timers.fireDue());

        assertEquals(List.of(), started());
        assertEquals(0, buffered(trigger, process, "IMO1"));
        // The next event of the key opens a new correlation
        process.stateful.offer(trigger, event("b1", "port.berth-assigned", "IMO1"));
        assertEquals(1, buffered(trigger, process, "IMO1"));
    }

    @Test
    void anExpiredCorrelationShouldStartTimedOutWithOnTimeoutStart() {
        FlowTrigger trigger = trigger("""
                events: [customs.cleared, port.berth-assigned]
                correlate: "$.data.imo"
                complete: all
                withinMs: 1000
                onTimeout: start
                maxEvents: 10
                with: { late: "$.timedOut", count: "$.correlation.count" }
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("c1", "customs.cleared", "IMO1"));
        clock.advance(Duration.ofMillis(600));
        process.stateful.offer(trigger, event("c2", "customs.cleared", "IMO1"));
        clock.advance(Duration.ofMillis(400));
        // Past the deadline, an event belongs to the next correlation
        process.stateful.offer(trigger, event("c3", "customs.cleared", "IMO1"));

        List<JsonNode> started = started();
        assertEquals(1, started.size());
        assertTrue(started.get(0).path("late").asBoolean());
        assertEquals(2, started.get(0).path("count").asInt());
        assertEquals(1, buffered(trigger, process, "IMO1"));
    }

    @Test
    void aCorrelationShouldSurviveARestartOfTheProcess() {
        FlowTrigger trigger = trigger("""
                events: [customs.cleared, port.berth-assigned]
                correlate: "$.data.imo"
                complete: all
                withinMs: 60000
                maxEvents: 10
                """);
        new Process(trigger).stateful.offer(trigger, event("c1", "customs.cleared", "IMO1"));

        // Another process on the same store: the buffer is the store's
        Process next = new Process(trigger);
        next.stateful.offer(trigger, event("b1", "port.berth-assigned", "IMO1"));
        assertEquals(1, started().size());
    }

    @Test
    void aStartAskedAgainShouldBeARepeatThatTakesWhatTheFirstTook() {
        FlowTrigger trigger = trigger("""
                event: customs.cleared
                correlate: "$.data.imo"
                complete: { count: 2 }
                withinMs: 60000
                maxEvents: 10
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("c1", "customs.cleared", "IMO1"));
        process.stateful.offer(trigger, event("c2", "customs.cleared", "IMO1"));
        assertEquals(1, started().size());

        String key = "correlate\nIMO1\n" + StatefulTriggers.EVENT_PATH
                + TriggeredExecutions.digest("c1");
        assertEquals(List.of(StatefulTriggers.EVENT_PATH + TriggeredExecutions.digest("c1"),
                StatefulTriggers.EVENT_PATH + TriggeredExecutions.digest("c2")),
                process.executions.collected(trigger, key));
    }

    // Bounds

    @Test
    void aFullBufferShouldDropTheNewestEventByDefault() {
        FlowTrigger trigger = trigger("""
                event: customs.cleared
                correlate: "$.data.imo"
                complete: { count: 3 }
                withinMs: 60000
                maxEvents: 2
                """);
        Process process = new Process(trigger);
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("c1", "customs.cleared", "IMO1")));
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("c2", "customs.cleared", "IMO1")));
        assertEquals(Offer.DROPPED,
                process.stateful.offer(trigger, event("c3", "customs.cleared", "IMO1")));
        assertEquals(2, buffered(trigger, process, "IMO1"));
    }

    @Test
    void aFullBufferShouldDropTheOldestEventWithDropOldest() {
        FlowTrigger trigger = trigger("""
                event: customs.cleared
                correlate: "$.data.imo"
                complete: "correlation.events.exists(e, e.eventId == 'c9')"
                withinMs: 60000
                maxEvents: 2
                onOverflow: drop-oldest
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("c1", "customs.cleared", "IMO1"));
        clock.advance(Duration.ofMillis(1));
        process.stateful.offer(trigger, event("c2", "customs.cleared", "IMO1"));
        clock.advance(Duration.ofMillis(1));
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("c3", "customs.cleared", "IMO1")));

        List<String> kept = process.stateful.events(StatefulTriggers.bufferId(trigger, "IMO1"))
                .stream().map(each -> each.event().eventId()).toList();
        assertEquals(List.of("c2", "c3"), kept);
    }

    @Test
    void anEventWithoutItsKeyShouldBeDropped() {
        FlowTrigger trigger = trigger("""
                event: customs.cleared
                correlate: "$.data.berth"
                complete: all
                withinMs: 60000
                maxEvents: 2
                """);
        Process process = new Process(trigger);
        assertEquals(Offer.DROPPED,
                process.stateful.offer(trigger, event("c1", "customs.cleared", "IMO1")));
    }

    // Windows

    @Test
    void aTumblingWindowShouldStartOnceItClosesWithItsEvents() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: tumbling, sizeMs: 1000 }
                groupBy: "$.data.imo"
                maxEvents: 10
                with: { count: "$.window.count", start: "$.window.start", key: "$.window.key" }
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(300));
        process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(599));
        process.timers.fireDue();
        assertEquals(0, started().size(), "the window is still open");

        clock.advance(Duration.ofMillis(1));
        process.stateful.offer(trigger, event("p3", "ais.positions", "IMO1"));
        assertEquals(1, process.timers.fireDue());
        List<JsonNode> started = started();
        assertEquals(1, started.size());
        assertEquals(2, started.get(0).path("count").asInt());
        assertEquals("2026-12-21T10:00:00Z", started.get(0).path("start").asString());
        assertEquals("IMO1", started.get(0).path("key").asString());
        assertEquals(1, buffered(trigger, process, "IMO1"), "p3 opened the next window");

        clock.advance(Duration.ofMillis(1000));
        process.timers.fireDue();
        assertEquals(2, started().size());
        assertEquals(1, started().get(1).path("count").asInt());
    }

    @Test
    void anEventThatJoinedAWindowThatStartedShouldBeTakenByTheNextWindow() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: tumbling, sizeMs: 1000 }
                maxEvents: 10
                with: { count: "$.window.count", start: "$.window.start" }
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(900));
        process.timers.fireDue();
        assertEquals(1, started().size());

        // Another replica's clock, or an offer that waited: it joins the window that started
        clock.advance(Duration.ofMillis(-1));
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1")));
        clock.advance(Duration.ofMillis(1));
        process.timers.fireDue();
        assertEquals(1, started().size(), "the window started once");
        assertEquals(1, buffered(trigger, process, ""));

        clock.advance(Duration.ofMillis(1000));
        process.timers.fireDue();
        List<JsonNode> started = started();
        assertEquals(2, started.size(), "the next window takes it, with no event of its own");
        assertEquals(1, started.get(1).path("count").asInt());
        assertEquals("2026-12-21T10:00:01Z", started.get(1).path("start").asString());
        assertEquals(0, buffered(trigger, process, ""));
    }

    @Test
    void aReplicaWithoutTheTriggerShouldLeaveItsTimersToTheOthersForAWhile() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: tumbling, sizeMs: 1000 }
                maxEvents: 10
                """);
        Process process = new Process(trigger);
        // A replica running a version of the capability without this flow
        StatefulTriggers other = new StatefulTriggers(stores.inbox(), clock, process.executions,
                List.of(), 10_000);
        DurableTimers otherTimers = new DurableTimers(stores.queue(), "b",
                Map.of(StatefulTriggers.TIMER_KIND, other::fire));
        other.useTimers(otherTimers);

        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(900));
        assertEquals(1, otherTimers.fireDue());
        assertEquals(0, started().size());
        clock.advance(StatefulTriggers.UNKNOWN_RETRY);
        process.timers.fireDue();
        assertEquals(1, started().size(), "the replica that has the flow closes the window");

        // Its key quiet for longer than the grace when the other replica first sees the timer
        process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1"));
        clock.advance(StatefulTriggers.UNKNOWN_GRACE.plusSeconds(1));
        assertEquals(1, otherTimers.fireDue());
        clock.advance(StatefulTriggers.UNKNOWN_RETRY);
        process.timers.fireDue();
        assertEquals(2, started().size(), "still there for the replica that has the flow");

        process.stateful.offer(trigger, event("p3", "ais.positions", "IMO1"));
        clock.advance(Duration.ofSeconds(1));
        assertEquals(1, otherTimers.fireDue());
        clock.advance(StatefulTriggers.UNKNOWN_GRACE);
        assertEquals(1, otherTimers.fireDue());
        assertEquals(0, process.timers.fireDue(), "past the grace, the timer is dropped");
        assertEquals(1, buffered(trigger, process, ""));
    }

    @Test
    void aWindowWhoseTimerComesDueLateShouldStillStartWithItsOwnEvents() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: tumbling, sizeMs: 1000 }
                maxEvents: 10
                with: { count: "$.window.count", start: "$.window.start" }
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(900));
        // Its replica stops while firing it: due again when the lease expires, 10 s later
        stores.queue().claim("gone", Duration.ofSeconds(10)).orElseThrow();
        clock.advance(Duration.ofMillis(100));
        process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(900));

        process.timers.fireDue();
        List<JsonNode> started = started().stream()
                .sorted(Comparator.comparing(input -> input.path("start").asString())).toList();
        assertEquals(2, started.size(), "the earlier window starts first, with its own event");
        assertEquals("2026-12-21T10:00:00Z", started.get(0).path("start").asString());
        assertEquals(1, started.get(0).path("count").asInt());
        assertEquals(1, started.get(1).path("count").asInt());

        clock.advance(Duration.ofSeconds(10));
        process.timers.fireDue();
        assertEquals(2, started().size());
    }

    @Test
    void anEventSentAgainShouldArmTheTimerItsFirstOfferLost() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: tumbling, sizeMs: 1000 }
                maxEvents: 10
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(900));
        // A crash between keeping the event and arming its timer
        Lease lost = stores.queue().claim("gone", Duration.ofSeconds(10)).orElseThrow();
        stores.queue().dequeue(lost.executionId(), lost.expiresAt());
        stores.queue().release(lost);
        assertEquals(0, process.timers.fireDue());

        assertEquals(Offer.REPEATED,
                process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1")));
        process.timers.fireDue();
        assertEquals(1, started().size());
        assertEquals(0, buffered(trigger, process, ""));
    }

    @Test
    void aSlidingWindowShouldEmptyItsBufferOnceItsKeyIsQuiet() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: sliding, sizeMs: 1000 }
                maxEvents: 5
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(500));
        process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(999));
        process.timers.fireDue();
        assertEquals(2, buffered(trigger, process, ""), "p2 is still in a window");

        clock.advance(Duration.ofMillis(1));
        process.timers.fireDue();
        assertEquals(0, buffered(trigger, process, ""), "the timer follows the newest event");
        assertEquals(2, started().size());
    }

    @Test
    void aFullSlidingWindowShouldTakeEventsAgainOnceItsOldestExpired() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: sliding, sizeMs: 1000 }
                maxEvents: 2
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1"));
        assertEquals(Offer.DROPPED,
                process.stateful.offer(trigger, event("p3", "ais.positions", "IMO1")));

        clock.advance(Duration.ofMillis(1000));
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("p4", "ais.positions", "IMO1")));
        assertEquals(3, started().size());
        assertEquals(1, buffered(trigger, process, ""));
    }

    @Test
    void aHoppingWindowShouldStartEachWindowAnEventFallsIn() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: hopping, sizeMs: 1000, advanceMs: 500 }
                maxEvents: 10
                with: { count: "$.window.count", start: "$.window.start" }
                """);
        Process process = new Process(trigger);
        // At 10:00:00.100, in [09:59:59.500, 10:00:00.500) and [10:00:00, 10:00:01)
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(400));
        process.timers.fireDue();
        assertEquals(1, started().size());
        assertEquals(1, buffered(trigger, process, ""), "the later window holds it still");

        clock.advance(Duration.ofMillis(500));
        process.timers.fireDue();
        assertEquals(2, started().size());
        assertEquals("2026-12-21T10:00:00Z", started().get(1).path("start").asString());
        assertEquals(0, buffered(trigger, process, ""));
    }

    @Test
    void aSlidingWindowShouldStartOnEachEventWithTheEventsBeforeIt() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: sliding, sizeMs: 1000 }
                groupBy: "$.data.imo"
                maxEvents: 10
                with: { count: "$.window.count" }
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(600));
        process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(600));
        process.stateful.offer(trigger, event("p3", "ais.positions", "IMO1"));

        assertEquals(List.of(1, 2, 2), started().stream()
                .map(input -> input.path("count").asInt()).toList());
        assertEquals(2, buffered(trigger, process, "IMO1"), "p1 left the last window");
    }

    @Test
    void aSessionWindowShouldStartOnceItsKeyIsQuietOrItIsFull() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                window: { kind: session, sizeMs: 1000 }
                groupBy: "$.data.imo"
                maxEvents: 3
                with: { count: "$.window.count" }
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(900));
        process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(900));
        process.timers.fireDue();
        assertEquals(0, started().size(), "a session goes on while events keep coming");
        clock.advance(Duration.ofMillis(100));
        process.timers.fireDue();
        assertEquals(1, started().size());
        assertEquals(2, started().get(0).path("count").asInt());

        // Later than the start before, which the list of starts goes by
        clock.advance(Duration.ofMillis(1));
        process.stateful.offer(trigger, event("q1", "ais.positions", "IMO2"));
        process.stateful.offer(trigger, event("q2", "ais.positions", "IMO2"));
        process.stateful.offer(trigger, event("q3", "ais.positions", "IMO2"));
        assertEquals(2, started().size(), "a full session closes at once");
        assertEquals(3, started().get(1).path("count").asInt());
    }

    // Debounce and throttle

    @Test
    void aDebounceShouldStartWithTheLastEventOnceItsKeyIsQuiet() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                groupBy: "$.data.imo"
                debounce: 1000
                with: { id: "$.eventId" }
                """);
        Process process = new Process(trigger);
        process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1"));
        clock.advance(Duration.ofMillis(800));
        process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1"));
        assertEquals(1, buffered(trigger, process, "IMO1"), "only the latest is kept");
        clock.advance(Duration.ofMillis(800));
        process.timers.fireDue();
        assertEquals(0, started().size());

        clock.advance(Duration.ofMillis(200));
        process.timers.fireDue();
        assertEquals(1, started().size());
        assertEquals("p2", started().get(0).path("id").asString());
        assertEquals(0, buffered(trigger, process, "IMO1"));
    }

    @Test
    void aThrottleShouldStartOnTheFirstEventOfEachPeriod() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                groupBy: "$.data.imo"
                throttle: 1000
                with: { id: "$.eventId" }
                """);
        Process process = new Process(trigger);
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1")));
        assertEquals(Offer.DROPPED,
                process.stateful.offer(trigger, event("p2", "ais.positions", "IMO1")));
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("q1", "ais.positions", "IMO2")));
        clock.advance(Duration.ofMillis(900));
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("p3", "ais.positions", "IMO1")),
                "the next period of the epoch");

        assertEquals(List.of("p1", "p3", "q1"), started().stream()
                .map(input -> input.path("id").asString()).sorted().toList());
    }

    // Timers

    @Test
    void aThrottleShouldNotStartAgainOnAnEventSentAgainInALaterPeriod() {
        FlowTrigger trigger = trigger("""
                event: ais.positions
                throttle: 1000
                """);
        Process process = new Process(trigger);
        assertEquals(Offer.TAKEN,
                process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1")));
        clock.advance(Duration.ofMillis(1000));

        assertEquals(Offer.REPEATED,
                process.stateful.offer(trigger, event("p1", "ais.positions", "IMO1")));
        assertEquals(1, started().size());
    }

    @Test
    void aTimerShouldFireAgainWhenItsHandlerFailsOrItsReplicaStops() {
        List<String> fired = new ArrayList<>();
        boolean[] failing = {true};
        DurableTimers timers = new DurableTimers(stores.queue(), "a", Map.of("t", name -> {
            fired.add(name);
            if (failing[0]) {
                throw new IllegalStateException("store down");
            }
            return java.util.Optional.empty();
        }));
        timers.schedule("t", "one", clock.instant());

        assertEquals(1, timers.fireDue());
        assertEquals(0, timers.fireDue(), "held until the claim's lease expires");
        clock.advance(DurableTimers.LEASE);
        failing[0] = false;
        assertEquals(1, timers.fireDue());
        clock.advance(DurableTimers.LEASE);
        assertEquals(0, timers.fireDue(), "done: dequeued");
        assertEquals(List.of("one", "one"), fired);
    }

    @Test
    void aTimerShouldFireAgainWhenItsHandlerAsks() {
        List<Instant> fired = new ArrayList<>();
        DurableTimers timers = new DurableTimers(stores.queue(), "a", Map.of("t", name -> {
            fired.add(clock.instant());
            return fired.size() == 1 ? java.util.Optional.of(clock.instant().plusSeconds(5))
                    : java.util.Optional.empty();
        }));
        timers.schedule("t", "one", clock.instant());
        timers.fireDue();
        clock.advance(Duration.ofSeconds(4));
        assertEquals(0, timers.fireDue());
        clock.advance(Duration.ofSeconds(1));
        assertEquals(1, timers.fireDue());
        assertEquals(2, fired.size());
    }

    /** A clock the tests move forward by hand. */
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
}
