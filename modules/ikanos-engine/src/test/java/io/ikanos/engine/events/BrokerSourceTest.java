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

import java.nio.charset.StandardCharsets;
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

import org.junit.jupiter.api.Test;

import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.node.ObjectNode;

/** Kafka sources (plan item 34): how the records of a broker consumer become deliveries. */
class BrokerSourceTest {

    private static final long LIMIT = 10_000;
    private static final Instant AT = Instant.parse("2026-12-21T10:00:00Z");

    private static final String ORDERS = """
            delivery:
              type: kafka
              topic: orders
              match: "!has(data.status) || data.status != 'test'"
            outputParameters:
              order: { type: string, mapping: "$.data.order" }
            """;

    /** What a broker source hands over. */
    private static class Recorder implements CheckSource.Sink {
        final List<EventEnvelope> delivered = Collections.synchronizedList(new ArrayList<>());
        final List<ObjectNode> dead = new ArrayList<>();
        final List<String> messages = new ArrayList<>();
        RuntimeException failOn;
        String failingOrder;

        @Override
        public void deliver(EventEnvelope event) {
            if (failOn != null && failingOrder.equals(event.data().path("order").asString())) {
                throw failOn;
            }
            delivered.add(event);
        }

        @Override
        public void deadLetter(String source, ObjectNode delivery, String message) {
            dead.add(delivery);
            messages.add(message);
        }
    }

    /** A consumer that returns its batches in turn, and records what it commits. */
    private static class Batches implements BrokerConsumer {
        final Deque<List<BrokerRecord>> batches = new ArrayDeque<>();
        final List<BrokerRecord> committed = new ArrayList<>();
        boolean woken;
        boolean closed;
        boolean interruptedOnCommit;

        @Override
        public List<BrokerRecord> poll(Duration timeout) {
            List<BrokerRecord> batch = batches.poll();
            return batch == null ? List.of() : batch;
        }

        @Override
        public void commit(List<BrokerRecord> processed) {
            interruptedOnCommit |= Thread.currentThread().isInterrupted();
            committed.addAll(processed);
        }

        @Override
        public void wakeup() {
            woken = true;
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static BrokerRecord record(int partition, long offset, String key, String value,
            Map<String, String> headers) {
        return new BrokerRecord("orders", partition, offset, key,
                value == null ? null : value.getBytes(StandardCharsets.UTF_8), headers, AT);
    }

    private static BrokerSource source(String yaml, CheckSource.Sink sink,
            BrokerSource.Opener opener) {
        EventSourceSpec source = IkanosMappers.yaml().readValue(yaml, EventSourceSpec.class);
        source.setName("placed");
        return new BrokerSource(new SourceMapping("shop.placed", source, Clock.systemUTC(), LIMIT,
                BrokerSource.TYPES, "data", BrokerSource.defaultEventId("shop.placed"),
                BrokerSource.DEFAULT_TIMESTAMP, BrokerSource.DEFAULT_KEY),
                new SourceCheckpoints(null, Clock.systemUTC(), "test"), sink, opener, LIMIT);
    }

    @Test
    void recordsShouldBeDeliveredWithTheirPlaceKeyPartitionAndTraceThenCommitted()
            throws Exception {
        Recorder sink = new Recorder();
        Batches consumer = new Batches();
        consumer.batches.add(List.of(
                record(0, 4, "c1", "{\"order\":\"o1\"}", Map.of("traceparent",
                        "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")),
                record(1, 9, "c2", "{\"order\":\"o2\",\"status\":\"test\"}", Map.of()),
                record(0, 5, "c1", null, Map.of()),
                record(1, 10, null, "{\"order\":\"o3\"}", Map.of())));
        BrokerSource source = source(ORDERS, sink, () -> consumer);

        assertFalse(source.leased());
        assertEquals(Duration.ZERO, source.read(Optional.empty()));

        // The test order fails match, the tombstone is skipped
        assertEquals(2, sink.delivered.size());
        EventEnvelope first = sink.delivered.get(0);
        assertEquals("shop.placed:orders-0-4", first.eventId());
        assertEquals("shop.placed", first.name());
        assertEquals("c1", first.key());
        assertEquals("orders-0", first.partition());
        assertEquals(AT, first.timestamp());
        assertEquals("o1", first.data().path("order").asString());
        assertEquals("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01",
                first.trace().get("traceparent"));
        EventEnvelope keyless = sink.delivered.get(1);
        assertEquals("shop.placed:orders-1-10", keyless.eventId());
        assertEquals("orders-1", keyless.partition());
        // Every record polled is committed, those skipped too
        assertEquals(4, consumer.committed.size());
        assertFalse(consumer.closed);

        // The consumer stays open from one read to the next
        assertEquals(Duration.ZERO, source.read(Optional.empty()));
        assertFalse(consumer.closed);
        source.closeReader();
        assertTrue(consumer.closed);
    }

    @Test
    void tombstonesShouldBeEmittedAsDeletedWhenAsked() throws Exception {
        Recorder sink = new Recorder();
        Batches consumer = new Batches();
        consumer.batches.add(List.of(record(0, 1, "c1", null, Map.of())));
        BrokerSource source = source("""
                delivery:
                  type: kafka
                  topic: orders
                  tombstones: emit
                  match: "deleted"
                outputParameters:
                  customer: { type: string, mapping: "$.key" }
                """, sink, () -> consumer);

        source.read(Optional.empty());

        assertEquals(1, sink.delivered.size());
        assertEquals("shop.placed:orders-0-1", sink.delivered.get(0).eventId());
        assertEquals("c1", sink.delivered.get(0).key());
    }

    @Test
    void aValueThatIsNotJsonShouldGoToTheDeadLettersAndATextValueShouldBeKept()
            throws Exception {
        Recorder sink = new Recorder();
        Batches consumer = new Batches();
        consumer.batches.add(List.of(record(0, 1, "c1", "not json", Map.of()),
                record(0, 2, "c1", "{\"order\":\"o2\"}", Map.of())));
        BrokerSource source = source("""
                delivery:
                  type: kafka
                  topic: orders
                outputParameters:
                  order: { type: string, mapping: "$.data.order" }
                onFailure:
                  deadLetter: store
                """, sink, () -> consumer);

        source.read(Optional.empty());

        assertEquals(1, sink.dead.size());
        assertEquals("not json", sink.dead.get(0).path("data").asString());
        assertTrue(sink.messages.get(0).contains("orders-0-1"), sink.messages.get(0));
        assertEquals(1, sink.delivered.size());
        assertEquals(2, consumer.committed.size());

        Recorder texts = new Recorder();
        Batches lines = new Batches();
        lines.batches.add(List.of(record(0, 1, "c1", "not json", Map.of())));
        BrokerSource text = source("""
                delivery:
                  type: kafka
                  topic: orders
                  valueFormat: string
                outputParameters:
                  line: { type: string, mapping: "$.data" }
                """, texts, () -> lines);
        text.read(Optional.empty());
        assertEquals("not json", texts.delivered.get(0).data().path("line").asString());
    }

    @Test
    void aFailureShouldCommitTheRecordsBeforeItAndReopenTheConsumer() throws Exception {
        Recorder sink = new Recorder();
        sink.failOn = new IllegalStateException("store down");
        sink.failingOrder = "o2";
        List<Batches> opened = new ArrayList<>();
        BrokerSource source = source(ORDERS, sink, () -> {
            Batches consumer = new Batches();
            consumer.batches.add(List.of(record(0, 1, "c1", "{\"order\":\"o1\"}", Map.of()),
                    record(0, 2, "c1", "{\"order\":\"o2\"}", Map.of()),
                    record(0, 3, "c1", "{\"order\":\"o3\"}", Map.of())));
            opened.add(consumer);
            return consumer;
        });

        assertThrows(IllegalStateException.class, () -> source.read(Optional.empty()));

        Batches first = opened.get(0);
        assertEquals(List.of(1L), first.committed.stream().map(BrokerRecord::offset).toList());
        assertTrue(first.closed);

        // The next read opens a new consumer, which reads on from the committed offsets
        sink.failOn = null;
        source.read(Optional.empty());
        assertEquals(2, opened.size());
        assertFalse(opened.get(1).closed);
    }

    @Test
    void stoppingDuringABatchShouldCommitWhatWasProcessedWithoutWakingTheConsumerUp()
            throws Exception {
        Batches consumer = new Batches();
        consumer.batches.add(List.of(record(0, 1, "c1", "{\"order\":\"o1\"}", Map.of()),
                record(0, 2, "c1", "{\"order\":\"o2\"}", Map.of())));
        BrokerSource[] holder = new BrokerSource[1];
        CheckSource.Sink stopping = new Recorder() {
            @Override
            public void deliver(EventEnvelope event) {
                super.deliver(event);
                // A stop while the batch is offered: the reader's thread is interrupted too
                holder[0].requestStop();
                Thread.currentThread().interrupt();
            }
        };
        holder[0] = source(ORDERS, stopping, () -> consumer);

        holder[0].read(Optional.empty());

        // The interrupt is set again once the commit is done
        assertTrue(Thread.interrupted());
        assertEquals(List.of(1L), consumer.committed.stream().map(BrokerRecord::offset).toList());
        assertFalse(consumer.interruptedOnCommit);
        // No poll was waiting, so no wakeup is left pending for the commit
        assertFalse(consumer.woken);
    }

    @Test
    void theDocumentShouldCarryTheRecordAndItsRootsAsCelReadsThem() {
        ObjectNode document = BrokerSource.document(record(3, 7, null, null,
                Map.of("source", "shop")));
        assertTrue(document.path("key").isNull());
        assertTrue(document.path("deleted").asBoolean());
        assertEquals("shop", document.path("headers").path("source").asString());
        assertEquals(AT.toString(), document.path("timestamp").asString());

        Map<String, Object> roots = BrokerSource.documentRoots(document);
        assertEquals("orders", roots.get("topic"));
        assertEquals(3L, roots.get("partition"));
        assertEquals(7L, roots.get("offset"));
        assertEquals("", roots.get("key"));
        assertEquals(Boolean.TRUE, roots.get("deleted"));
        assertEquals(Map.of("source", "shop"), roots.get("headers"));
    }

    @Test
    void aReplayedDeadLetterShouldBeMappedAsTheLiveDeliveryWas() throws Exception {
        BrokerSource source = source("""
                delivery:
                  type: kafka
                  topic: orders
                key: "key + '/' + string(deleted)"
                outputParameters:
                  order: { type: string, mapping: "$.data.order" }
                """, new Recorder(), Batches::new);
        ObjectNode live = BrokerSource.document(record(2, 9, null, "{}", Map.of("traceparent",
                "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01")));
        live.set("data", IkanosMappers.json().readTree("{\"order\":\"o9\"}"));
        // As the dead letters keep it, then read it back
        ObjectNode stored = (ObjectNode) IkanosMappers.json().readTree(live.toString());

        EventEnvelope replayed = source.envelope(stored, source.replayRoots(stored));

        assertEquals("shop.placed:orders-2-9", replayed.eventId());
        assertEquals("orders-2", replayed.partition());
        assertEquals("/false", replayed.key());
        assertEquals("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01",
                replayed.trace().get("traceparent"));
    }

    @Test
    void theEnvelopeShouldKeepItsPartitionThroughJson() {
        EventEnvelope event = new EventEnvelope("orders-0-4", "shop.placed", AT, null, Map.of(),
                null, "c1").withPartition("orders-0");
        EventEnvelope read = EventEnvelope.fromJson(event.toJson());
        assertEquals("orders-0", read.partition());
        assertEquals("c1", read.key());
        assertEquals(null, EventEnvelope.fromJson(new EventEnvelope("e", "shop.placed", AT,
                null, Map.of()).toJson()).partition());
    }

    @Test
    void aValueThatIsNotJsonShouldBeSkippedWhenMatchLeavesItOut() throws Exception {
        Recorder sink = new Recorder();
        Batches consumer = new Batches();
        consumer.batches.add(List.of(
                record(0, 1, "c1", "binary", Map.of("type", "avro")),
                record(0, 2, "c1", "{\"order\":\"o2\"}", Map.of("type", "order"))));
        BrokerSource source = source("""
                delivery:
                  type: kafka
                  topic: orders
                  match: "headers['type'] == 'order'"
                outputParameters:
                  order: { type: string, mapping: "$.data.order" }
                onFailure:
                  deadLetter: store
                """, sink, () -> consumer);

        source.read(Optional.empty());

        assertTrue(sink.dead.isEmpty(), sink.messages.toString());
        assertEquals(1, sink.delivered.size());
        assertEquals(2, consumer.committed.size());
    }
}
