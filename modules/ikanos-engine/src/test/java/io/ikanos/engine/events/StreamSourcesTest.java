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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.restlet.Request;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.Method;

import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.events.FlowTriggerSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * Stream sources (plan item 19): how a stream's messages become deliveries and checkpoints
 * ({@link StreamSource}), how a connection is made ({@link StreamConnections}), and the lanes of
 * ordered triggers (plan item 33, {@link OrderedLanes}).
 */
class StreamSourcesTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final long LIMIT = 10_000;

    private static final String STREAMED = """
            delivery:
              type: stream
              protocol: sse
              call: registry.watch
              match: "event == 'ship.moved'"
            eventId: "$.id"
            key: "data.imo"
            outputParameters:
              imo: { type: string, mapping: "$.data.imo" }
            """;

    /** What a stream source hands over. */
    private static class Recorder implements CheckSource.Sink {
        final List<EventEnvelope> delivered = Collections.synchronizedList(new ArrayList<>());
        final List<String> dead = new ArrayList<>();

        @Override
        public void deliver(EventEnvelope event) {
            delivered.add(event);
        }

        @Override
        public void deadLetter(String source, ObjectNode delivery, String message) {
            dead.add(source + ": " + message);
        }
    }

    /** A stream of the given messages, then its end; records the cursor of each opening. */
    private static StreamSource.Opener messages(List<String> opened, ObjectNode... documents) {
        return cursor -> {
            opened.add(String.valueOf(cursor.get()));
            Deque<ObjectNode> left = new ArrayDeque<>(List.of(documents));
            return new StreamSource.Messages() {
                @Override
                public ObjectNode next() {
                    return left.poll();
                }

                @Override
                public void close() {
                    left.clear();
                }
            };
        };
    }

    private static ObjectNode sse(String id, String event, String data) {
        ObjectNode document = JSON.createObjectNode();
        if (id != null) {
            document.put("id", id);
        }
        document.put("event", event);
        document.set("data", StreamConnections.parse(data));
        return document;
    }

    private static StreamSource stream(String yaml, SourceCheckpoints checkpoints,
            CheckSource.Sink sink, StreamSource.Opener opener) {
        EventSourceSpec source = IkanosMappers.yaml().readValue(yaml, EventSourceSpec.class);
        source.setName("ship-moved");
        return new StreamSource(new SourceMapping("registry.ship-moved", source,
                Clock.systemUTC(), LIMIT, StreamSource.TYPES, "data", null, null), checkpoints,
                sink, opener, LIMIT);
    }

    private static SourceCheckpoints memory() {
        return new SourceCheckpoints(null, Clock.systemUTC(), "test");
    }

    @Test
    void streamShouldDeliverTheMatchingMessagesWithTheirKeyAndCheckpointTheLastEventId()
            throws Exception {
        Recorder sink = new Recorder();
        SourceCheckpoints checkpoints = memory();
        List<String> opened = new ArrayList<>();
        StreamSource source = stream(STREAMED, checkpoints, sink, messages(opened,
                sse("1", "ship.moved", "{\"imo\":\"IMO1\"}"),
                sse("2", "heartbeat", "{}"),
                sse("3", "ship.moved", "{\"imo\":\"IMO2\"}")));

        assertEquals(StreamSource.STREAM_PAUSE, source.read(Optional.empty()));

        assertEquals(List.of("1", "3"), sink.delivered.stream().map(EventEnvelope::eventId)
                .toList());
        assertEquals(List.of("IMO1", "IMO2"), sink.delivered.stream().map(EventEnvelope::key)
                .toList());
        assertEquals("IMO1", sink.delivered.get(0).data().path("imo").asString());
        // Past the skipped heartbeat too
        assertEquals(Optional.of(Optional.of("3")), checkpoints.read("registry.ship-moved"));
        assertEquals(List.of("null"), opened);

        source.read(checkpoints.read("registry.ship-moved"));
        assertEquals(List.of("null", "3"), opened);
    }

    @Test
    void streamShouldCheckpointADeclaredCursorOverTheMessage() throws Exception {
        Recorder sink = new Recorder();
        SourceCheckpoints checkpoints = memory();
        StreamSource source = stream(STREAMED.replace("call: registry.watch",
                "call: registry.watch\n  cursor: \"$.data.seq\""), checkpoints, sink,
                messages(new ArrayList<>(), sse(null, "ship.moved", "{\"imo\":\"IMO1\","
                        + "\"seq\":41}")));
        source.read(Optional.empty());
        assertEquals(Optional.of(Optional.of("41")), checkpoints.read("registry.ship-moved"));
        // No event ID: the delivery is skipped, logged, as it cannot be deduplicated
        assertEquals(0, sink.delivered.size());
    }

    @Test
    void streamShouldNotCheckpointPastAMessageWhoseFlowsCannotBeRecorded() {
        SourceCheckpoints checkpoints = memory();
        CheckSource.Sink failing = new Recorder() {
            @Override
            public void deliver(EventEnvelope event) {
                if (event.eventId().equals("2")) {
                    throw new IllegalStateException("The store is down");
                }
                super.deliver(event);
            }
        };
        StreamSource source = stream(STREAMED, checkpoints, failing, messages(new ArrayList<>(),
                sse("1", "ship.moved", "{\"imo\":\"IMO1\"}"),
                sse("2", "ship.moved", "{\"imo\":\"IMO2\"}")));
        assertThrows(IllegalStateException.class, () -> source.read(Optional.empty()));
        assertEquals(Optional.of(Optional.of("1")), checkpoints.read("registry.ship-moved"));
    }

    @Test
    void streamShouldFailWhenTheUpstreamClosesItBeforeAnyMessage() {
        StreamSource source = stream(STREAMED, memory(), new Recorder(),
                messages(new ArrayList<>()));
        assertThrows(IllegalStateException.class, () -> source.read(Optional.empty()));
    }

    @Test
    void streamShouldSkipAMessageWhoseMatchCannotBeEvaluated() throws Exception {
        Recorder sink = new Recorder();
        StreamSource source = stream(STREAMED.replace("event == 'ship.moved'",
                "data.imo.startsWith('IMO')"), memory(), sink, messages(new ArrayList<>(),
                        sse("1", "ship.moved", "{\"imo\":42}"),
                        sse("2", "ship.moved", "{\"imo\":\"IMO2\"}")));
        source.read(Optional.empty());
        assertEquals(List.of("2"), sink.delivered.stream().map(EventEnvelope::eventId).toList());
    }

    @Test
    void streamShouldGiveEveryEventWithoutKeyTheEmptyKey() throws Exception {
        Recorder sink = new Recorder();
        StreamSource source = stream(STREAMED, memory(), sink, messages(new ArrayList<>(),
                sse("1", "ship.moved", "{\"name\":\"Ever Given\"}")));
        source.read(Optional.empty());
        assertEquals("", sink.delivered.get(0).key());
    }

    @Test
    void streamShouldStopReadingWhenStopped() throws Exception {
        CountDownLatch reading = new CountDownLatch(1);
        CountDownLatch closed = new CountDownLatch(1);
        StreamSource.Opener blocking = cursor -> new StreamSource.Messages() {
            @Override
            public ObjectNode next() throws IOException {
                reading.countDown();
                try {
                    closed.await();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                throw new IOException("Closed");
            }

            @Override
            public void close() {
                closed.countDown();
            }
        };
        StreamSource source = stream(STREAMED, memory(), new Recorder(), blocking);
        source.start();
        assertTrue(reading.await(10, TimeUnit.SECONDS));
        source.stop(Duration.ofSeconds(10));
        assertEquals(0, closed.getCount());
    }

    @Test
    void webSocketUriShouldMapTheHttpSchemes() {
        assertEquals(URI.create("ws://registry.example/api/watch?since=3"),
                StreamConnections.webSocketUri("http://registry.example/api/watch?since=3"));
        assertEquals(URI.create("wss://registry.example/watch"),
                StreamConnections.webSocketUri("https://registry.example/watch"));
        assertThrows(IllegalArgumentException.class,
                () -> StreamConnections.webSocketUri("ftp://registry.example/watch"));
    }

    @Test
    void handshakeHeadersShouldCarryTheAuthenticationAndTheDeclaredHeadersOnly() {
        Request request = new Request(Method.GET, "http://registry.example/watch");
        ChallengeResponse bearer = new ChallengeResponse(ChallengeScheme.HTTP_OAUTH_BEARER);
        bearer.setRawValue("t0ken");
        request.setChallengeResponse(bearer);
        request.getHeaders().add("X-Tenant", "shipyard");
        // No proxy is on the way of the WebSocket client: its credentials stay home
        request.setProxyChallengeResponse(
                new ChallengeResponse(ChallengeScheme.HTTP_BASIC, "proxy", "s3cret"));

        Map<String, String> headers = StreamConnections.handshakeHeaders(request);

        assertEquals("Bearer t0ken", headers.get("Authorization"));
        assertEquals("shipyard", headers.get("X-Tenant"));
        assertTrue(headers.keySet().stream().noneMatch(name -> name.equalsIgnoreCase("Host")
                || name.equalsIgnoreCase("Accept")
                || name.toLowerCase(java.util.Locale.ROOT).startsWith("proxy-")),
                headers.toString());
    }

    @Test
    void parseShouldReadJsonAndKeepOtherTextAsText() {
        assertEquals("IMO1", StreamConnections.parse("{\"imo\":\"IMO1\"}").path("imo").asString());
        assertEquals("departed", StreamConnections.parse("departed").asString());
        assertEquals("", StreamConnections.parse("").asString());
    }

    @Test
    void laneShouldBeTheFlowAndTheKeyOfAnOrderedTriggerOnly() {
        FlowTriggerSpec spec = new FlowTriggerSpec();
        spec.setEvent("registry.ship-moved");
        EventEnvelope event = new EventEnvelope("1", "registry.ship-moved", Instant.now(),
                null, Map.of(), null, "IMO1");
        AggregateFlow flow = Mockito.mock(AggregateFlow.class);
        Mockito.when(flow.getRef()).thenReturn("voyages.track");
        FlowTrigger unordered = new FlowTrigger(flow, spec, LIMIT);
        assertNull(unordered.lane(event));
        spec.setOrdered(FlowTriggerSpec.ORDERED_KEY);
        assertEquals("voyages.track\nkey\nIMO1", unordered.lane(event));
    }

    @Test
    void envelopeShouldKeepItsKeyThroughJson() {
        EventEnvelope event = new EventEnvelope("1", "registry.ship-moved", Instant.now(),
                null, Map.of(), null, "IMO1");
        assertEquals("IMO1", event.toJson().path(EventEnvelope.KEY).asString());
        assertEquals("IMO1", EventEnvelope.fromJson(event.toJson()).key());
        assertNull(EventEnvelope.fromJson(new EventEnvelope("2", "x.y", Instant.now(), null,
                Map.of()).toJson()).key());
    }

    @Test
    void lanesShouldRunTheTasksOfALaneOneAtATimeInOrderAndLanesSideBySide()
            throws Exception {
        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        try {
            OrderedLanes lanes = new OrderedLanes(workers);
            List<String> order = Collections.synchronizedList(new ArrayList<>());
            AtomicInteger inA = new AtomicInteger();
            AtomicInteger mostInA = new AtomicInteger();
            CountDownLatch bothLanes = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            List<FutureTask<Void>> tasks = new ArrayList<>();
            for (int i = 0; i < 5; i++) {
                int n = i;
                FutureTask<Void> task = new FutureTask<>(() -> {
                    int now = inA.incrementAndGet();
                    mostInA.accumulateAndGet(now, Math::max);
                    if (n == 0) {
                        bothLanes.countDown();
                        release.await();
                    }
                    order.add("a" + n);
                    inA.decrementAndGet();
                    return null;
                });
                tasks.add(task);
                lanes.execute("a", task);
            }
            FutureTask<Void> other = new FutureTask<>(() -> {
                bothLanes.countDown();
                return null;
            });
            lanes.execute("b", other);
            // Lane b ran while lane a's first task still held its lane
            assertTrue(bothLanes.await(10, TimeUnit.SECONDS));
            assertEquals(4, lanes.waitingCount());
            release.countDown();
            for (FutureTask<Void> task : tasks) {
                task.get(10, TimeUnit.SECONDS);
            }
            assertEquals(List.of("a0", "a1", "a2", "a3", "a4"), order);
            assertEquals(1, mostInA.get());
            assertEquals(0, lanes.waitingCount());
        } finally {
            workers.shutdownNow();
        }
    }

    @Test
    void lanesShouldCancelWhatWaitsOnceTheExecutorStops() throws Exception {
        ExecutorService workers = Executors.newVirtualThreadPerTaskExecutor();
        OrderedLanes lanes = new OrderedLanes(workers);
        CountDownLatch release = new CountDownLatch(1);
        FutureTask<Void> first = new FutureTask<>(() -> {
            release.await();
            return null;
        });
        FutureTask<Void> second = new FutureTask<>(() -> null);
        lanes.execute("a", first);
        lanes.execute("a", second);
        workers.shutdown();
        release.countDown();
        first.get(10, TimeUnit.SECONDS);
        long deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        while (!second.isDone() && System.nanoTime() < deadline) {
            Thread.sleep(20);
        }
        assertTrue(second.isCancelled());
        assertEquals(0, lanes.waitingCount());
    }
}
