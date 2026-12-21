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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import io.ikanos.durable.ActionOutcome;
import io.ikanos.durable.Command;
import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.ExecutionRequest;
import io.ikanos.durable.ExecutionView;
import io.ikanos.durable.Failure;
import io.ikanos.durable.NodePath;
import io.ikanos.durable.RetryPolicy;
import io.ikanos.durable.core.JournaledRunner;
import io.ikanos.durable.store.StoreProvider;
import io.ikanos.durable.store.Stores;
import io.ikanos.durable.store.memory.MemoryStoreProvider;
import io.ikanos.engine.execution.JsonPayloadCodec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.events.OnFailureSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The check sources' cursor and lease ({@link SourceCheckpoints}), a poll source's reads
 * ({@link PollSource}), the attempts of a triggered flow, and the dead letters kept in memory.
 */
class CheckSourcesTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final long LIMIT = 10_000;

    private Stores stores;

    @AfterEach
    void close() {
        if (stores != null) {
            stores.close();
        }
    }

    private SourceCheckpoints stored(String owner) {
        if (stores == null) {
            stores = StoreProvider.find("memory").orElseThrow().open(Map.of());
        }
        return new SourceCheckpoints(stores.subscriptions(), Clock.systemUTC(), owner);
    }

    private static EventSourceSpec source(String yaml) {
        EventSourceSpec source = IkanosMappers.yaml().readValue(yaml, EventSourceSpec.class);
        source.setName("ship-changed");
        return source;
    }

    private static final String POLLED = """
            delivery:
              type: poll
              call: registry.list-changes
              with: { since: "{{cursor}}" }
              items: "$.changes"
              cursor: "$.next"
            eventId: "$.item.id"
            outputParameters:
              imo: { type: string, mapping: "$.item.imo" }
            """;

    private static final String ON_FAILURE = """
            onFailure:
              deadLetter: store
            """;

    /** What a poll source hands over and keeps as dead letters. */
    private static class Recorder implements CheckSource.Sink {
        final List<EventEnvelope> delivered = new ArrayList<>();
        final List<String> dead = new ArrayList<>();
        RuntimeException failure;

        @Override
        public void deliver(EventEnvelope event) {
            if (failure != null) {
                throw failure;
            }
            delivered.add(event);
        }

        @Override
        public void deadLetter(String source, ObjectNode delivery, String message) {
            dead.add(source + ": " + message);
        }
    }

    /** An upstream answering the given page, recording the parameters of each call. */
    private static PollSource.Caller answering(AtomicReference<String> page,
            List<Map<String, Object>> calls) {
        return (step, call, parameters) -> {
            calls.add(Map.copyOf(parameters));
            return JSON.readTree(page.get());
        };
    }

    private PollSource poll(String yaml, SourceCheckpoints checkpoints, Recorder sink,
            PollSource.Caller caller) {
        EventSourceSpec source = source(yaml);
        return new PollSource(new SourceMapping("registry.ship-changed", source,
                Clock.systemUTC(), LIMIT, PollSource.TYPES, PollSource.ITEM, null, null),
                checkpoints, sink, caller);
    }

    @Test
    void checkpointsShouldReadNothingForASourceNeverPolledThenTheCursorWritten() {
        SourceCheckpoints checkpoints = stored("a");

        assertTrue(checkpoints.claim("registry.ship-changed", Duration.ofMinutes(1)));
        assertEquals(Optional.empty(), checkpoints.read("registry.ship-changed"));
        checkpoints.write("registry.ship-changed", "c-7");
        assertEquals(Optional.of(Optional.of("c-7")), checkpoints.read("registry.ship-changed"));
        checkpoints.write("registry.ship-changed", null);
        assertEquals(Optional.of(Optional.empty()), checkpoints.read("registry.ship-changed"));
    }

    @Test
    void checkpointsShouldLeaseASourceToOneOwnerAtATime() {
        SourceCheckpoints first = stored("a");
        SourceCheckpoints second = stored("b");

        assertTrue(first.claim("registry.ship-changed", Duration.ofMinutes(1)));
        assertFalse(second.claim("registry.ship-changed", Duration.ofMinutes(1)));
        assertTrue(first.claim("registry.ship-changed", Duration.ofMinutes(1)));
    }

    @Test
    void checkpointsShouldBeNamedSoNoEventSubscriptionListsThem() {
        SourceCheckpoints checkpoints = stored("a");
        checkpoints.claim("registry.ship-changed", Duration.ofMinutes(1));

        assertEquals(1, stores.subscriptions().list(SourceCheckpoints.NAME).size());
        assertTrue(stores.subscriptions().list("registry.ship-changed").isEmpty());
    }

    @Test
    void checkpointsInMemoryShouldGrantEveryClaim() {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");

        assertFalse(checkpoints.isStored());
        assertTrue(checkpoints.claim("registry.ship-changed", Duration.ofMinutes(1)));
        assertEquals(Optional.empty(), checkpoints.read("registry.ship-changed"));
        checkpoints.write("registry.ship-changed", "c-1");
        assertEquals(Optional.of(Optional.of("c-1")), checkpoints.read("registry.ship-changed"));
    }

    @Test
    void pollShouldSkipTheFirstAnswerFromLatestThenDeliverWhatFollows() throws Exception {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        Recorder sink = new Recorder();
        AtomicReference<String> page = new AtomicReference<>(
                "{\"changes\":[{\"id\":\"c1\",\"imo\":\"IMO1\"}],\"next\":\"c1\"}");
        List<Map<String, Object>> calls = new ArrayList<>();
        PollSource source = poll(POLLED, checkpoints, sink, answering(page, calls));

        source.read(checkpoints.read(source.name()));
        assertTrue(sink.delivered.isEmpty(), sink.delivered.toString());
        page.set("{\"changes\":[{\"id\":\"c2\",\"imo\":\"IMO2\"}],\"next\":\"c2\"}");
        Duration wait = source.read(checkpoints.read(source.name()));

        assertEquals(1, sink.delivered.size());
        EventEnvelope event = sink.delivered.get(0);
        assertEquals("c2", event.eventId());
        assertEquals("registry.ship-changed", event.name());
        assertEquals("IMO2", event.data().path("imo").asString());
        // The first call had no cursor, the second the checkpointed one
        assertEquals(Map.of(), calls.get(0));
        assertEquals(Map.of(PollSource.CURSOR, "c1"), calls.get(1));
        assertEquals(Optional.of(Optional.of("c2")), checkpoints.read(source.name()));
        // The cursor moved past items: the next poll comes at once
        assertEquals(Duration.ZERO, wait);
    }

    @Test
    void pollShouldDeliverTheFirstAnswerFromEarliest() throws Exception {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        Recorder sink = new Recorder();
        AtomicReference<String> page = new AtomicReference<>(
                "{\"changes\":[{\"id\":\"c1\",\"imo\":\"IMO1\"}],\"next\":\"c1\"}");
        PollSource source = poll(POLLED.replace("cursor: \"$.next\"",
                "cursor: \"$.next\"\n  startFrom: earliest"), checkpoints, sink,
                answering(page, new ArrayList<>()));

        source.read(checkpoints.read(source.name()));

        assertEquals(1, sink.delivered.size());
    }

    @Test
    void pollShouldWaitItsIntervalWhenTheCursorDidNotMove() throws Exception {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        checkpoints.write("registry.ship-changed", "c1");
        AtomicReference<String> page = new AtomicReference<>("{\"changes\":[],\"next\":\"c1\"}");
        PollSource source = poll(POLLED.replace("cursor: \"$.next\"",
                "cursor: \"$.next\"\n  intervalMs: 5000"), checkpoints, new Recorder(),
                answering(page, new ArrayList<>()));

        assertEquals(Duration.ofSeconds(5), source.read(checkpoints.read(source.name())));
    }

    @Test
    void pollWithoutACursorShouldDeliverEveryItemOfEachAnswer() throws Exception {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        Recorder sink = new Recorder();
        AtomicReference<String> page = new AtomicReference<>(
                "[{\"id\":\"c1\",\"imo\":\"IMO1\"},{\"id\":\"c2\",\"imo\":\"IMO2\"}]");
        PollSource source = poll("""
                delivery:
                  type: poll
                  call: registry.list-changes
                eventId: "$.item.id"
                """, checkpoints, sink, answering(page, new ArrayList<>()));

        source.read(checkpoints.read(source.name()));

        assertEquals(2, sink.delivered.size());
        // With no declared field, the payload is the item
        assertEquals("IMO2", sink.delivered.get(1).data().path("imo").asString());
    }

    @Test
    void pollShouldKeepAnItemWithoutIdAsADeadLetterWhenTheSourceDeclaresOnFailure()
            throws Exception {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        checkpoints.write("registry.ship-changed", "c0");
        Recorder sink = new Recorder();
        AtomicReference<String> page = new AtomicReference<>(
                "{\"changes\":[{\"imo\":\"IMO1\"},{\"id\":\"c2\",\"imo\":\"IMO2\"}],"
                        + "\"next\":\"c2\"}");
        PollSource source = poll(POLLED + "onFailure: { deadLetter: store }\n", checkpoints,
                sink, answering(page, new ArrayList<>()));

        source.read(checkpoints.read(source.name()));

        assertEquals(1, sink.dead.size(), sink.dead.toString());
        assertTrue(sink.dead.get(0).contains("no event ID"), sink.dead.toString());
        assertEquals(1, sink.delivered.size());
    }

    @Test
    void pollShouldSkipAnItemWithoutIdWhenTheSourceDeclaresNoOnFailure() throws Exception {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        checkpoints.write("registry.ship-changed", "c0");
        Recorder sink = new Recorder();
        AtomicReference<String> page = new AtomicReference<>(
                "{\"changes\":[{\"imo\":\"IMO1\"}],\"next\":\"c1\"}");
        PollSource source = poll(POLLED, checkpoints, sink, answering(page, new ArrayList<>()));

        source.read(checkpoints.read(source.name()));

        assertTrue(sink.dead.isEmpty());
        assertTrue(sink.delivered.isEmpty());
        assertEquals(Optional.of(Optional.of("c1")), checkpoints.read(source.name()));
    }

    @Test
    void pollShouldKeepItsCursorWhenADeliveryCannotBeRecorded() {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        checkpoints.write("registry.ship-changed", "c0");
        Recorder sink = new Recorder();
        sink.failure = new IllegalStateException("in progress elsewhere");
        AtomicReference<String> page = new AtomicReference<>(
                "{\"changes\":[{\"id\":\"c1\",\"imo\":\"IMO1\"}],\"next\":\"c1\"}");
        PollSource source = poll(POLLED, checkpoints, sink, answering(page, new ArrayList<>()));

        assertThrows(IllegalStateException.class,
                () -> source.read(checkpoints.read(source.name())));

        assertEquals(Optional.of(Optional.of("c0")), checkpoints.read(source.name()));
    }

    @Test
    void backoffShouldDoubleFromOneSecondUpToFiveMinutes() {
        assertEquals(Duration.ofSeconds(1), CheckSource.backoff(1));
        assertEquals(Duration.ofSeconds(8), CheckSource.backoff(4));
        assertEquals(Duration.ofSeconds(CheckSource.MAX_BACKOFF_SECONDS),
                CheckSource.backoff(40));
    }

    @Test
    void retryPolicyShouldTakeTheDeclaredAttemptsAndDefaultDelays() {
        OnFailureSpec onFailure = IkanosMappers.yaml().readValue(
                "retry: { maxAttempts: 4 }\ndeadLetter: store\n", OnFailureSpec.class);

        RetryPolicy policy = EventsRuntime.retryPolicy(onFailure);

        assertEquals(4, policy.maxAttempts());
        assertEquals(Duration.ofSeconds(1), policy.backoffBefore(2));
        assertEquals(Duration.ofSeconds(2), policy.backoffBefore(3));
        assertEquals(RetryPolicy.NONE, EventsRuntime.retryPolicy(null));
        assertEquals(RetryPolicy.NONE, EventsRuntime.retryPolicy(IkanosMappers.yaml()
                .readValue("deadLetter: store\n", OnFailureSpec.class)));
    }

    /** A view of an execution whose attempts {@code 1..failed} failed. */
    private static ExecutionView failedAttempts(int failed) {
        return new ExecutionView() {
            @Override
            public ExecutionId executionId() {
                return new ExecutionId("on:x:y");
            }

            @Override
            public Object input() {
                return null;
            }

            @Override
            public Optional<ActionOutcome> outcome(NodePath path) {
                int attempt = TriggeredExecutions.attemptOf(path);
                return attempt <= failed
                        ? Optional.of(new ActionOutcome.Failed(new Failure("Boom", "no")))
                        : Optional.empty();
            }

            @Override
            public Optional<Object> decision(NodePath path) {
                return Optional.empty();
            }

            @Override
            public boolean timerFired(NodePath path) {
                return false;
            }

            @Override
            public Optional<Object> update(NodePath path) {
                return Optional.empty();
            }

            @Override
            public java.time.Instant now() {
                return java.time.Instant.now();
            }
        };
    }

    @Test
    void interpreterShouldScheduleTheNextAttemptUntilTheLastFails() {
        List<Command> afterOne = TriggeredExecutions.interpreter(3).next(failedAttempts(1));
        Command.ScheduleAction next = assertInstanceOf(Command.ScheduleAction.class,
                afterOne.get(0));
        assertEquals(NodePath.of("flow-2"), next.path());

        List<Command> afterThree = TriggeredExecutions.interpreter(3).next(failedAttempts(3));
        Command.Fail fail = assertInstanceOf(Command.Fail.class, afterThree.get(0));
        assertEquals("Boom", fail.failure().errorClass());
        assertTrue(fail.failure().message().startsWith("After 3 attempts"),
                fail.failure().message());
    }

    @Test
    void interpreterShouldEndWithTheFailureItselfWithASingleAttempt() {
        Command.Fail fail = assertInstanceOf(Command.Fail.class,
                TriggeredExecutions.interpreter(1).next(failedAttempts(1)).get(0));

        assertEquals("no", fail.failure().message());
    }

    @Test
    void attemptPathsShouldNameTheFirstAttemptFlow() {
        assertEquals(TriggeredExecutions.FLOW, TriggeredExecutions.attemptPath(1));
        assertEquals(1, TriggeredExecutions.attemptOf(TriggeredExecutions.FLOW));
        assertEquals(7, TriggeredExecutions.attemptOf(TriggeredExecutions.attemptPath(7)));
    }

    @Test
    void deadLettersInMemoryShouldKeepTheNewestAndListTheOldestFirst() {
        DeadLetters letters = new DeadLetters(null, Clock.systemUTC(), Set.of());
        for (int i = 0; i < DeadLetters.MAX_IN_MEMORY + 2; i++) {
            ObjectNode delivery = JSON.createObjectNode();
            delivery.putObject("item").put("n", i);
            letters.payload("registry.ship-changed", delivery, "no event ID");
        }

        List<DeadLetters.Entry> entries = letters.list(DeadLetters.MAX_IN_MEMORY + 10);

        assertEquals(DeadLetters.MAX_IN_MEMORY, entries.size());
        assertEquals(2, entries.get(0).delivery().path("item").path("n").asInt());
        DeadLetters.Entry first = entries.get(0);
        assertEquals(first, letters.get(first.id()).orElseThrow());
        JsonNode listed = first.toJson();
        assertEquals("payload", listed.path("kind").asString());
        assertEquals("registry.ship-changed", listed.path("source").asString());
        assertEquals(DeadLetters.INVALID_PAYLOAD,
                listed.path("failure").path("class").asString());
    }

    @Test
    void deadLettersInMemoryShouldKeepADeliveryReadAgainOnce() {
        DeadLetters letters = new DeadLetters(null, Clock.systemUTC(), Set.of());
        ObjectNode delivery = JSON.createObjectNode();
        delivery.putObject("item").put("n", 1);

        letters.payload("registry.ship-changed", delivery, "no event ID");
        letters.payload("registry.ship-changed", delivery.deepCopy(), "no event ID");

        assertEquals(1, letters.list(10).size());
    }

    @Test
    void deadLettersInMemoryShouldBeReplayedOnce() {
        DeadLetters letters = new DeadLetters(null, Clock.systemUTC(), Set.of());
        ObjectNode delivery = JSON.createObjectNode();
        delivery.putObject("item").put("n", 1);
        letters.payload("registry.ship-changed", delivery, "no event ID");
        String id = letters.list(10).get(0).id();

        letters.checkNotReplayed(id);
        letters.markReplayed(id);

        assertTrue(letters.list(10).isEmpty());
        assertThrows(DeadLetters.AlreadyReplayed.class, () -> letters.checkNotReplayed(id));
        assertThrows(DeadLetters.AlreadyReplayed.class, () -> letters.markReplayed(id));
    }

    @Test
    void durableDeadLettersShouldListPastFailuresThatAreNotDeadLetters() {
        JournaledRunner runner = new JournaledRunner(
                MemoryStoreProvider.openStores(Clock.systemUTC()),
                new JsonPayloadCodec(), Clock.systemUTC(), "test");
        DeadLetters letters = new DeadLetters(runner, Clock.systemUTC(),
                Set.of("registry.ship-changed"));
        // More older failures of flows that keep no dead letters than a listing reads
        for (int i = 0; i < DeadLetters.SCAN_FACTOR * 2 + 1; i++) {
            ExecutionId id = new ExecutionId("on:other:" + i);
            runner.start(ExecutionRequest.of(id, null), "event:other",
                    Map.of(TriggeredExecutions.TRIGGER, "voyages.other"));
            runner.fail(id, new Failure("x", "failed"));
        }
        ObjectNode delivery = JSON.createObjectNode();
        delivery.putObject("item").put("n", 1);
        letters.payload("registry.ship-changed", delivery, "no event ID");

        List<DeadLetters.Entry> listed = letters.list(1);

        assertEquals(1, listed.size());
        assertEquals("registry.ship-changed", listed.get(0).where());
        letters.markReplayed(listed.get(0).id());
        assertTrue(letters.list(1).isEmpty());
        assertTrue(letters.get(listed.get(0).id()).isEmpty());
    }

    @Test
    void deadLettersShouldKeepOnlyTheSourcesThatAskForThem() {
        DeadLetters letters = new DeadLetters(null, Clock.systemUTC(),
                Set.of("registry.ship-changed"));

        assertTrue(letters.keeps("registry.ship-changed"));
        assertFalse(letters.keeps("registry.other"));
        assertFalse(letters.keeps("voyages.ship-departed"));
    }

    @Test
    void offerShouldDeadLetterADeliveryWhoseEventIdCannotBeComputed() {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        Recorder sink = new Recorder();
        PollSource source = poll(POLLED.replace("eventId: \"$.item.id\"",
                "eventId: \"string(1 / int(item.zero))\"") + ON_FAILURE, checkpoints, sink,
                (step, call, params) -> null);
        ObjectNode delivery = JSON.createObjectNode();
        ObjectNode item = delivery.putObject("item").put("zero", 0).put("imo", "IMO1");

        source.offer(delivery, Map.of(PollSource.ITEM, item));

        assertTrue(sink.delivered.isEmpty());
        assertEquals(1, sink.dead.size(), sink.dead.toString());
    }

    @Test
    void offerShouldDeadLetterADeliveryWhoseEnrichmentKeepsFailing() {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        Recorder sink = new Recorder();
        sink.failure = new DirectRoute.EnrichmentFailed("ship lookup failed", null);
        PollSource source = poll(POLLED + ON_FAILURE, checkpoints, sink,
                (step, call, params) -> null);
        ObjectNode delivery = JSON.createObjectNode();
        ObjectNode item = delivery.putObject("item").put("id", "c1").put("imo", "IMO1");

        for (int read = 1; read < CheckSource.MAX_ENRICHMENT_READS; read++) {
            // Read again, as a webhook is redelivered: maybe a passing failure
            assertThrows(DirectRoute.EnrichmentFailed.class,
                    () -> source.offer(delivery, Map.of(PollSource.ITEM, item)));
            assertTrue(sink.dead.isEmpty());
        }
        source.offer(delivery, Map.of(PollSource.ITEM, item));

        assertEquals(List.of("registry.ship-changed: After "
                + CheckSource.MAX_ENRICHMENT_READS + " reads: ship lookup failed"), sink.dead);
    }

    @Test
    void offerShouldDeadLetterAnEnrichmentThatKeepsFailingAfterAnotherDeliveryOfItsPage() {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        DirectRoute.EnrichmentFailed failed = new DirectRoute.EnrichmentFailed("lookup failed",
                null);
        Recorder sink = new Recorder() {
            @Override
            public void deliver(EventEnvelope event) {
                if (event.eventId().equals("c2")) {
                    throw failed;
                }
                super.deliver(event);
            }
        };
        PollSource source = poll(POLLED + ON_FAILURE, checkpoints, sink,
                (step, call, params) -> null);
        ObjectNode first = JSON.createObjectNode();
        ObjectNode a = first.putObject("item").put("id", "c1").put("imo", "IMO1");
        ObjectNode second = JSON.createObjectNode();
        ObjectNode b = second.putObject("item").put("id", "c2").put("imo", "IMO2");

        for (int read = 1; read < CheckSource.MAX_ENRICHMENT_READS; read++) {
            // Each read of the page delivers c1 again, then fails on c2
            source.offer(first, Map.of(PollSource.ITEM, a));
            assertThrows(DirectRoute.EnrichmentFailed.class,
                    () -> source.offer(second, Map.of(PollSource.ITEM, b)));
        }
        source.offer(first, Map.of(PollSource.ITEM, a));
        source.offer(second, Map.of(PollSource.ITEM, b));

        assertEquals(1, sink.dead.size(), sink.dead.toString());
    }

    @Test
    void offerShouldDeliverAnEventWhoseEnrichmentFailedOnceAfterwards() {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        Recorder sink = new Recorder();
        sink.failure = new DirectRoute.EnrichmentFailed("upstream 503", null);
        PollSource source = poll(POLLED + ON_FAILURE, checkpoints, sink,
                (step, call, params) -> null);
        ObjectNode delivery = JSON.createObjectNode();
        ObjectNode item = delivery.putObject("item").put("id", "c1").put("imo", "IMO1");

        assertThrows(DirectRoute.EnrichmentFailed.class,
                () -> source.offer(delivery, Map.of(PollSource.ITEM, item)));
        sink.failure = null;
        source.offer(delivery, Map.of(PollSource.ITEM, item));

        assertEquals(1, sink.delivered.size());
        assertTrue(sink.dead.isEmpty());
    }

    @Test
    void offerShouldLetAStoreFailureThroughSoTheReadIsTriedAgain() {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        Recorder sink = new Recorder();
        sink.failure = new IllegalStateException("store down");
        PollSource source = poll(POLLED + ON_FAILURE, checkpoints, sink,
                (step, call, params) -> null);
        ObjectNode delivery = JSON.createObjectNode();
        ObjectNode item = delivery.putObject("item").put("id", "c1").put("imo", "IMO1");

        assertThrows(IllegalStateException.class,
                () -> source.offer(delivery, Map.of(PollSource.ITEM, item)));
        assertTrue(sink.dead.isEmpty());
    }

    @Test
    void pollFromLatestShouldKeepSkippingUntilTheUpstreamGivesACursor() throws Exception {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        Recorder sink = new Recorder();
        AtomicReference<String> page = new AtomicReference<>(
                "{\"changes\":[{\"id\":\"c1\",\"imo\":\"IMO1\"}]}");
        PollSource source = poll(POLLED, checkpoints, sink, answering(page, new ArrayList<>()));

        source.read(checkpoints.read(source.name()));
        assertEquals(Optional.empty(), checkpoints.read(source.name()));
        source.read(checkpoints.read(source.name()));

        assertTrue(sink.delivered.isEmpty(), sink.delivered.toString());
        page.set("{\"changes\":[{\"id\":\"c2\",\"imo\":\"IMO2\"}],\"next\":\"c2\"}");
        source.read(checkpoints.read(source.name()));
        assertTrue(sink.delivered.isEmpty(), sink.delivered.toString());
        assertEquals(Optional.of(Optional.of("c2")), checkpoints.read(source.name()));
    }

    @Test
    void callerShouldGetTheDeclaredCallWithItsWith() throws Exception {
        SourceCheckpoints checkpoints = new SourceCheckpoints(null, Clock.systemUTC(), "a");
        checkpoints.write("registry.ship-changed", "c0");
        List<OperationStepSpec> calls = new ArrayList<>();
        PollSource source = poll(POLLED, checkpoints, new Recorder(), (step, call, params) -> {
            calls.add(call);
            return JSON.readTree("{\"changes\":[]}");
        });

        source.read(checkpoints.read(source.name()));

        io.ikanos.spec.util.OperationStepCallSpec call = assertInstanceOf(
                io.ikanos.spec.util.OperationStepCallSpec.class, calls.get(0));
        assertEquals("registry.list-changes", call.getCall());
        assertEquals("{{cursor}}", call.getWith().get("since"));
    }
}
