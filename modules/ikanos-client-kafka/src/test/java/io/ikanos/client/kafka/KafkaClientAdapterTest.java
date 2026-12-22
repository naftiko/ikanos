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
package io.ikanos.client.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.ServiceLoader;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.MockConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.apache.kafka.common.record.TimestampType;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.consumes.ClientAdapterFactory;
import io.ikanos.engine.events.BrokerRecord;
import io.ikanos.spec.consumes.kafka.KafkaAuthenticationSpec;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.events.EventDeliverySpec;

class KafkaClientAdapterTest {

    private static KafkaClientSpec spec(String bootstrap) {
        KafkaClientSpec spec = new KafkaClientSpec();
        spec.setNamespace("orders");
        spec.setBootstrapServers(bootstrap);
        return spec;
    }

    private static EventDeliverySpec delivery(String groupId, String startFrom) {
        EventDeliverySpec delivery = new EventDeliverySpec();
        delivery.setType(EventDeliverySpec.KAFKA);
        delivery.setTopic("orders");
        delivery.setGroupId(groupId);
        delivery.setStartFrom(startFrom);
        return delivery;
    }

    @Test
    void theFactoryShouldBeFoundForTheKafkaType() {
        boolean found = false;
        for (ClientAdapterFactory factory : ServiceLoader.load(ClientAdapterFactory.class)) {
            found |= factory instanceof KafkaClientAdapterFactory
                    && KafkaClientSpec.TYPE.equals(factory.type());
        }
        assertTrue(found);
        assertInstanceOf(KafkaClientAdapter.class,
                new KafkaClientAdapterFactory().create(null, spec("localhost:9092"), Map.of()));
    }

    @Test
    void connectionShouldResolveTheBrokersAndPropertiesFromTheBindings() {
        KafkaClientSpec spec = spec("{{BROKERS}}");
        spec.setProperties(Map.of("client.rack", "{{RACK}}", "fetch.max.wait.ms", "200"));

        Properties properties = KafkaClientAdapter.connection(spec,
                Map.of("BROKERS", "b1:9092,b2:9092", "RACK", "eu-1"));

        assertEquals("b1:9092,b2:9092", properties.get("bootstrap.servers"));
        assertEquals("eu-1", properties.get("client.rack"));
        assertEquals("200", properties.get("fetch.max.wait.ms"));
        assertEquals("PLAINTEXT", properties.get("security.protocol"));
        assertNull(properties.get("sasl.jaas.config"));
    }

    @Test
    void connectionShouldRefuseAnUnboundVariable() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> KafkaClientAdapter.connection(spec("{{BROKERS}}"), Map.of()));
        assertTrue(error.getMessage().contains("BROKERS"), error.getMessage());
    }

    @Test
    void connectionShouldUseTlsAndSaslAsDeclared() {
        KafkaClientSpec tls = spec("b1:9093");
        tls.setTls(true);
        assertEquals("SSL", KafkaClientAdapter.connection(tls, Map.of())
                .get("security.protocol"));

        KafkaClientSpec scram = spec("b1:9092");
        scram.setAuthentication(new KafkaAuthenticationSpec(
                KafkaAuthenticationSpec.SCRAM_SHA_512, "{{USER}}", "{{PASSWORD}}"));
        Properties properties = KafkaClientAdapter.connection(scram,
                Map.of("USER", "shop", "PASSWORD", "pa\"ss\\word"));
        assertEquals("SASL_PLAINTEXT", properties.get("security.protocol"));
        assertEquals("SCRAM-SHA-512", properties.get("sasl.mechanism"));
        assertEquals("org.apache.kafka.common.security.scram.ScramLoginModule required"
                + " username=\"shop\" password=\"pa\\\"ss\\\\word\";",
                properties.get("sasl.jaas.config"));

        KafkaClientSpec plain = spec("b1:9093");
        plain.setTls(true);
        plain.setAuthentication(new KafkaAuthenticationSpec(KafkaAuthenticationSpec.PLAIN,
                "shop", "secret"));
        properties = KafkaClientAdapter.connection(plain, Map.of());
        assertEquals("SASL_SSL", properties.get("security.protocol"));
        assertTrue(properties.get("sasl.jaas.config").toString()
                .startsWith("org.apache.kafka.common.security.plain.PlainLoginModule required"));
    }

    @Test
    void consumerPropertiesShouldSetTheGroupTheOffsetsAndTheIsolation() {
        KafkaClientSpec spec = spec("b1:9092");
        spec.setProperties(Map.of("max.poll.records", "10"));
        KafkaClientAdapter adapter = new KafkaClientAdapter(null, spec);

        Properties properties = adapter.consumerProperties("orders.placed",
                delivery(null, null));
        assertEquals("ikanos.orders.placed", properties.get("group.id"));
        assertEquals("ikanos-orders.placed", properties.get("client.id"));
        assertEquals("false", properties.get("enable.auto.commit"));
        assertEquals("read_committed", properties.get("isolation.level"));
        assertEquals("latest", properties.get("auto.offset.reset"));
        // A declared property is kept
        assertEquals("10", properties.get("max.poll.records"));

        properties = adapter.consumerProperties("orders.placed",
                delivery("billing", EventDeliverySpec.EARLIEST));
        assertEquals("billing", properties.get("group.id"));
        assertEquals("earliest", properties.get("auto.offset.reset"));
        assertEquals(String.valueOf(KafkaClientAdapter.MAX_POLL_RECORDS),
                new KafkaClientAdapter(null, spec("b1:9092"))
                        .consumerProperties("orders.placed", delivery(null, null))
                        .get("max.poll.records"));
    }

    @Test
    void theAdapterShouldDeclareNoOperation() {
        KafkaClientAdapter adapter = new KafkaClientAdapter(null, spec("b1:9092"));
        assertFalse(adapter.declaresOperation("anything"));
        assertNull(adapter.prepare("anything", Map.of()));
    }

    @Test
    void recordShouldCarryTheKeyTheValueAndTheHeadersAsText() {
        RecordHeaders headers = new RecordHeaders();
        headers.add(new RecordHeader("traceparent",
                "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"
                        .getBytes(StandardCharsets.UTF_8)));
        headers.add(new RecordHeader("empty", null));
        ConsumerRecord<byte[], byte[]> record = new ConsumerRecord<>("orders", 2, 41L, 1_000L,
                TimestampType.CREATE_TIME, 0, 0, "c1".getBytes(StandardCharsets.UTF_8),
                "{}".getBytes(StandardCharsets.UTF_8), headers, java.util.Optional.empty());

        BrokerRecord converted = KafkaBrokerConsumer.record(record);

        assertEquals("orders", converted.topic());
        assertEquals(2, converted.partition());
        assertEquals(41L, converted.offset());
        assertEquals("c1", converted.key());
        assertEquals("{}", new String(converted.value(), StandardCharsets.UTF_8));
        assertEquals("00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01",
                converted.headers().get("traceparent"));
        assertEquals("", converted.headers().get("empty"));
        assertEquals(1_000L, converted.timestamp().toEpochMilli());

        ConsumerRecord<byte[], byte[]> tombstone = new ConsumerRecord<>("orders", 0, 1L, null,
                null);
        assertNull(KafkaBrokerConsumer.record(tombstone).key());
        assertNull(KafkaBrokerConsumer.record(tombstone).value());
    }

    @Test
    void offsetsShouldBeOnePastTheLastRecordOfEachPartition() {
        Map<TopicPartition, OffsetAndMetadata> offsets = KafkaBrokerConsumer.offsets(List.of(
                brokerRecord(0, 5), brokerRecord(1, 3), brokerRecord(0, 7),
                brokerRecord(0, 6)));
        assertEquals(Map.of(new TopicPartition("orders", 0), new OffsetAndMetadata(8),
                new TopicPartition("orders", 1), new OffsetAndMetadata(4)), offsets);
    }

    private static BrokerRecord brokerRecord(int partition, long offset) {
        return new BrokerRecord("orders", partition, offset, null, new byte[0], Map.of(),
                java.time.Instant.EPOCH);
    }

    @Test
    void aCommitInterruptedByAStopShouldBeTriedOnceMoreAndTheInterruptKept() {
        java.util.concurrent.atomic.AtomicInteger calls =
                new java.util.concurrent.atomic.AtomicInteger();
        MockConsumer<byte[], byte[]> mock = new MockConsumer<>("earliest") {
            @Override
            public synchronized void commitSync(Map<TopicPartition, OffsetAndMetadata> offsets) {
                // The batch's commit only, not the start the assignment pins
                if (offsets.values().stream().anyMatch(offset -> offset.offset() == 4)
                        && calls.incrementAndGet() == 1) {
                    throw new org.apache.kafka.common.errors.InterruptException(
                            new InterruptedException());
                }
                assertFalse(Thread.currentThread().isInterrupted());
                super.commitSync(offsets);
            }
        };
        KafkaBrokerConsumer consumer = new KafkaBrokerConsumer(mock, "orders");
        TopicPartition partition = new TopicPartition("orders", 0);
        mock.updateBeginningOffsets(Map.of(partition, 0L));
        mock.rebalance(List.of(partition));

        consumer.commit(List.of(brokerRecord(0, 3)));

        assertTrue(Thread.interrupted());
        assertEquals(2, calls.get());
        assertEquals(new OffsetAndMetadata(4),
                mock.committed(java.util.Set.of(partition)).get(partition));
    }

    @Test
    void theConsumerShouldSubscribePollCommitAndWakeUp() throws Exception {
        MockConsumer<byte[], byte[]> mock = new MockConsumer<>("earliest");
        KafkaBrokerConsumer consumer = new KafkaBrokerConsumer(mock, "orders");
        assertEquals(java.util.Set.of("orders"), mock.subscription());

        TopicPartition partition = new TopicPartition("orders", 0);
        Map<TopicPartition, Long> beginning = new HashMap<>();
        beginning.put(partition, 0L);
        mock.updateBeginningOffsets(beginning);
        mock.rebalance(List.of(partition));
        // The start of a partition the group has no offset for is committed on assignment
        assertEquals(new OffsetAndMetadata(0),
                mock.committed(java.util.Set.of(partition)).get(partition));
        mock.addRecord(new ConsumerRecord<>("orders", 0, 0L, "c1".getBytes(StandardCharsets.UTF_8),
                "{\"order\":\"o1\"}".getBytes(StandardCharsets.UTF_8)));

        List<BrokerRecord> records = consumer.poll(Duration.ofMillis(10));
        assertEquals(1, records.size());
        consumer.commit(records);
        assertEquals(new OffsetAndMetadata(1),
                mock.committed(java.util.Set.of(partition)).get(partition));

        consumer.wakeup();
        assertThrows(WakeupException.class, () -> consumer.poll(Duration.ofMillis(10)));
        consumer.close();
        assertTrue(mock.closed());
    }
}
