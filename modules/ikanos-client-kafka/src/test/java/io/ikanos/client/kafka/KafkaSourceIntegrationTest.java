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
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.apache.kafka.common.test.KafkaClusterTestKit;
import org.apache.kafka.common.test.TestKitNodes;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.Capability;
import io.ikanos.durable.store.LoggedEvent;
import io.ikanos.engine.events.EventEnvelope;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Kafka sources end to end, against a one-node KRaft cluster run in process (no Docker): the
 * records of a topic start flows, in order per partition, the tombstones are skipped, and a
 * restarted capability reads on from the group's committed offsets.
 */
class KafkaSourceIntegrationTest {

    private static final String SEEN = "shop.order-seen";
    private static final String SEALING_KEY = java.util.Base64.getEncoder().encodeToString(
            new byte[16]);

    private static KafkaClusterTestKit cluster;

    @TempDir
    Path folder;

    private Capability capability;

    @BeforeAll
    static void startCluster() throws Exception {
        // Under target, kept on close: Windows refuses to delete the open segments
        cluster = new KafkaClusterTestKit.Builder(new TestKitNodes.Builder()
                .setCombined(true).setNumBrokerNodes(1).setNumControllerNodes(1)
                .setBaseDirectory(Path.of("target", "kafka-" + java.util.UUID.randomUUID()))
                .build()).setDeleteOnClose(false)
                // One broker: the internal topics of the groups have one replica
                .setConfigProp("offsets.topic.replication.factor", "1")
                .setConfigProp("offsets.topic.num.partitions", "1")
                .setConfigProp("transaction.state.log.replication.factor", "1")
                .setConfigProp("transaction.state.log.min.isr", "1")
                .setConfigProp("group.initial.rebalance.delay.ms", "0")
                .build();
        cluster.format();
        cluster.startup();
        cluster.waitForReadyBrokers();
    }

    @AfterAll
    static void stopCluster() throws Exception {
        if (cluster != null) {
            cluster.close();
        }
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
    }

    private static void topic(String name, int partitions) throws Exception {
        try (Admin admin = cluster.admin()) {
            admin.createTopics(List.of(new NewTopic(name, partitions, (short) 1))).all().get();
        }
    }

    /** Sends records, each {@code key, value}, a {@code null} value a tombstone. */
    private static void send(String topic, String... keysAndValues) throws Exception {
        Properties properties = new Properties();
        properties.put(ProducerConfig.BOOTSTRAP_SERVERS_CONFIG, cluster.bootstrapServers());
        try (KafkaProducer<byte[], byte[]> producer = new KafkaProducer<>(properties,
                new ByteArraySerializer(), new ByteArraySerializer())) {
            for (int i = 0; i < keysAndValues.length; i += 2) {
                String value = keysAndValues[i + 1];
                producer.send(new ProducerRecord<>(topic,
                        keysAndValues[i].getBytes(StandardCharsets.UTF_8),
                        value == null ? null : value.getBytes(StandardCharsets.UTF_8))).get();
            }
        }
    }

    private static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private void start(String topic) throws Exception {
        start(topic, "earliest");
    }

    private void start(String topic, String startFrom) throws Exception {
        String yaml = """
                ikanos: "%s"
                info:
                  title: Shop
                  description: Orders read from a Kafka topic
                capability:
                  consumes:
                    - type: kafka
                      namespace: orders
                      bootstrapServers: "%s"
                      events:
                        placed:
                          description: An order was placed
                          delivery:
                            type: kafka
                            topic: %s
                            startFrom: %s
                            match: "!has(data.status) || data.status != 'test'"
                          outputParameters:
                            order: { type: string, required: true, mapping: "$.data.order" }
                            offset: { type: integer, required: true, mapping: "$.offset" }
                  aggregates:
                    - title: Shop
                      namespace: shop
                      events:
                        order-seen:
                          description: An order was seen
                          outputParameters:
                            order: { type: string, required: true }
                      flows:
                        see-order:
                          description: Records each order
                          on:
                            event: orders.placed
                            ordered: partition
                            with: { order: "$.data.order" }
                          inputParameters:
                            order: { type: string, description: The order, required: true }
                          steps:
                            - name: publish
                              type: emit
                              event: shop.order-seen
                              with: { order: "{{order}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: %d
                      durability:
                        mode: local
                        store:
                          path: "%s"
                        sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), cluster.bootstrapServers(), topic,
                startFrom,
                freePort(),
                folder.resolve("store").toString().replace('\\', '/'), SEALING_KEY);
        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
        capability = new Capability(spec);
        capability.start();
    }

    private List<String> seen() {
        List<String> orders = new ArrayList<>();
        for (LoggedEvent logged : capability.getEvents().log().read(Set.of(SEEN), 0, 100)
                .events()) {
            orders.add(EventEnvelope.of(logged).data().path("order").asString());
        }
        return orders;
    }

    private static void await(BooleanSupplier condition, String what) throws Exception {
        long deadline = System.nanoTime() + Duration.ofSeconds(60).toNanos();
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(100);
        }
        assertTrue(condition.getAsBoolean(), what);
    }

    @Test
    void recordsShouldStartFlowsInOrderAndARestartShouldReadOnFromTheCommittedOffsets()
            throws Exception {
        topic("orders", 1);
        send("orders", "c1", "{\"order\":\"o1\"}", "c2", "{\"order\":\"o2\",\"status\":\"test\"}",
                "c1", null, "c3", "{\"order\":\"o3\"}");
        start("orders");

        await(() -> seen().size() == 2, "two orders seen");
        // The test order failed match, and the tombstone was skipped
        assertEquals(List.of("o1", "o3"), seen());

        capability.stop();
        capability = null;
        send("orders", "c4", "{\"order\":\"o4\"}");
        start("orders");
        await(() -> seen().contains("o4"), "o4 seen after the restart");
        Thread.sleep(2000);
        // Read on after the committed offsets: nothing seen twice
        assertEquals(List.of("o1", "o3", "o4"), seen());
    }

    @Test
    void aPartitionThatGotNoRecordShouldReadOnAfterARestartFromLatest() throws Exception {
        topic("quiet", 1);
        start("quiet", "latest");
        // The assignment pinned the group's start on the empty partition
        await(() -> committed("ikanos.orders.placed", "quiet") != null,
                "the start committed");
        capability.stop();
        capability = null;

        send("quiet", "c1", "{\"order\":\"q1\"}");
        start("quiet", "latest");
        await(() -> seen().contains("q1"), "q1, written while stopped, seen");
    }

    @Test
    void aFlowStartedByARecordShouldPublishToAnotherTopic() throws Exception {
        topic("incoming", 1);
        topic("shipped", 1);
        send("incoming", "c1", "{\"order\":\"o1\",\"parcels\":2}");
        String yaml = """
                ikanos: "%s"
                info:
                  title: Shop
                  description: Announces the orders it reads
                capability:
                  consumes:
                    - type: kafka
                      namespace: orders
                      bootstrapServers: "%s"
                      events:
                        placed:
                          description: An order was placed
                          delivery: { type: kafka, topic: incoming, startFrom: earliest }
                          outputParameters:
                            order: { type: string, required: true, mapping: "$.data.order" }
                            parcels: { type: integer, required: true, mapping: "$.data.parcels" }
                      operations:
                        publish-shipped:
                          description: Announces a shipped order
                          topic: shipped
                          key: "{{order}}"
                          headers: { event-id: "shipped-{{order}}" }
                          value: { order: "{{order}}", parcels: "{{parcels}}" }
                          inputParameters:
                            order: { type: string }
                            parcels: { type: integer }
                          outputParameters:
                            offset: { type: number, value: "$.offset" }
                  aggregates:
                    - title: Shop
                      namespace: shop
                      flows:
                        ship:
                          description: Announces each order
                          on:
                            event: orders.placed
                            with: { order: "$.data.order", parcels: "$.data.parcels" }
                          inputParameters:
                            order: { type: string, description: The order, required: true }
                            parcels: { type: integer, description: Its parcels, required: true }
                          steps:
                            - name: announce
                              type: call
                              what: orders.publish-shipped
                              with: { order: "{{order}}", parcels: "{{parcels}}" }
                  exposes:
                    - type: control
                      address: localhost
                      port: %d
                      durability:
                        mode: local
                        store:
                          path: "%s"
                        sealingKey: "%s"
                """.formatted(VersionHelper.getSchemaVersion(), cluster.bootstrapServers(),
                freePort(), folder.resolve("store").toString().replace('\\', '/'), SEALING_KEY);
        capability = new Capability(IkanosMappers.yaml().readValue(yaml, IkanosSpec.class));
        capability.start();

        Properties properties = new Properties();
        properties.put("bootstrap.servers", cluster.bootstrapServers());
        properties.put("group.id", "reader");
        properties.put("auto.offset.reset", "earliest");
        List<org.apache.kafka.clients.consumer.ConsumerRecord<byte[], byte[]>> records =
                new ArrayList<>();
        try (var consumer = new org.apache.kafka.clients.consumer.KafkaConsumer<>(properties,
                new org.apache.kafka.common.serialization.ByteArrayDeserializer(),
                new org.apache.kafka.common.serialization.ByteArrayDeserializer())) {
            consumer.subscribe(List.of("shipped"));
            await(() -> {
                consumer.poll(Duration.ofMillis(500)).forEach(records::add);
                return !records.isEmpty();
            }, "the order announced");
        }
        assertEquals(1, records.size());
        assertEquals("o1", new String(records.get(0).key(), StandardCharsets.UTF_8));
        assertEquals("{\"order\":\"o1\",\"parcels\":2}",
                new String(records.get(0).value(), StandardCharsets.UTF_8));
        assertEquals("shipped-o1", new String(records.get(0).headers().lastHeader("event-id")
                .value(), StandardCharsets.UTF_8));
    }

    private static Long committed(String group, String topic) {
        try (Admin admin = cluster.admin()) {
            var offsets = admin.listConsumerGroupOffsets(group).partitionsToOffsetAndMetadata()
                    .get();
            var offset = offsets.get(new org.apache.kafka.common.TopicPartition(topic, 0));
            return offset == null ? null : offset.offset();
        } catch (Exception e) {
            return null;
        }
    }

    @Test
    void theAdapterShouldOpenAConsumerThatReadsAndCommitsInItsGroup() throws Exception {
        topic("direct", 1);
        send("direct", "k1", "{\"n\":1}", "k2", "{\"n\":2}");
        io.ikanos.spec.consumes.kafka.KafkaClientSpec spec =
                new io.ikanos.spec.consumes.kafka.KafkaClientSpec();
        spec.setNamespace("orders");
        spec.setBootstrapServers(cluster.bootstrapServers());
        io.ikanos.spec.events.EventSourceSpec source = new io.ikanos.spec.events.EventSourceSpec();
        io.ikanos.spec.events.EventDeliverySpec delivery =
                new io.ikanos.spec.events.EventDeliverySpec();
        delivery.setType("kafka");
        delivery.setTopic("direct");
        delivery.setStartFrom("earliest");
        source.setDelivery(delivery);
        KafkaClientAdapter adapter = new KafkaClientAdapter(null, spec);
        List<io.ikanos.engine.events.BrokerRecord> records = new ArrayList<>();
        try (io.ikanos.engine.events.BrokerConsumer consumer =
                adapter.open("orders.direct", source)) {
            long deadline = System.nanoTime() + Duration.ofSeconds(30).toNanos();
            while (records.size() < 2 && System.nanoTime() < deadline) {
                records.addAll(consumer.poll(Duration.ofSeconds(1)));
            }
            consumer.commit(records);
        }
        assertEquals(2, records.size());
        assertEquals("k1", records.get(0).key());
    }
}
