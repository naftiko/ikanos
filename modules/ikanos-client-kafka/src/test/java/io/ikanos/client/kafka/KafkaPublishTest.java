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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/** The operations of a Kafka adapter, against a mock producer. */
class KafkaPublishTest {

    private static final String SHIPPED = """
            type: kafka
            namespace: orders
            bootstrapServers: localhost:9092
            operations:
              publish-shipped:
                description: Announces a shipped order
                topic: "{{ENV}}.shipped"
                key: "{{order-id}}"
                headers:
                  event-id: "shipped-{{order-id}}"
                  carrier: "{{carrier}}"
                value:
                  order: "{{order-id}}"
                  parcels: "{{parcels}}"
                  carrier: "{{carrier}}"
                inputParameters:
                  order-id: { type: string }
                  parcels: { type: integer }
                  carrier: { type: string, required: false }
            """;

    private static final Map<String, Object> CALL = Map.of("order-id", "o1", "parcels", "2");

    private final MockProducer<byte[], byte[]> producer = producer(true);

    private static MockProducer<byte[], byte[]> producer(boolean autoComplete) {
        return new MockProducer<>(autoComplete, null, new ByteArraySerializer(),
                new ByteArraySerializer());
    }

    private static KafkaClientSpec spec(String yaml) {
        return IkanosMappers.yaml().readValue(yaml, KafkaClientSpec.class);
    }

    private KafkaClientAdapter adapter(String yaml) {
        return new KafkaClientAdapter(null, spec(yaml), Map.of("ENV", "prod"),
                properties -> producer);
    }

    /** An operation with the given fields and one string input, {@code id}. */
    private KafkaClientAdapter withFields(String fields) {
        return adapter("""
                type: kafka
                namespace: orders
                bootstrapServers: localhost:9092
                operations:
                  publish:
                    description: Publishes
                    topic: orders
                    inputParameters:
                      id: { type: string, required: false }
                """ + fields.indent(4));
    }

    private static String text(byte[] bytes) {
        return bytes == null ? null : new String(bytes, StandardCharsets.UTF_8);
    }

    private static String header(ProducerRecord<byte[], byte[]> record, String name) {
        return record.headers().lastHeader(name) == null ? null
                : text(record.headers().lastHeader(name).value());
    }

    private ProducerRecord<byte[], byte[]> published() {
        assertEquals(1, producer.history().size());
        return producer.history().get(0);
    }

    @Test
    void invokeShouldPublishTheRenderedRecordAndAnswerWhereItWasWritten() throws Exception {
        ConsumedResult result = adapter(SHIPPED).prepare("publish-shipped", CALL).invoke();

        ProducerRecord<byte[], byte[]> record = published();
        assertEquals("prod.shipped", record.topic());
        assertEquals("o1", text(record.key()));
        // The integer given as text is a JSON number, and the absent carrier is left out
        assertEquals("{\"order\":\"o1\",\"parcels\":2}", text(record.value()));
        assertEquals("shipped-o1", header(record, "event-id"));
        assertNull(header(record, "carrier"));

        assertEquals(200, result.status());
        assertEquals("prod.shipped", result.document().path("topic").asString());
        assertEquals(0, result.document().path("offset").asInt());
        assertTrue(result.document().has("partition") && result.document().has("timestamp"));
    }

    @Test
    void prepareShouldNotPublish() {
        adapter(SHIPPED).prepare("publish-shipped", CALL);
        assertTrue(producer.history().isEmpty());
    }

    @Test
    void prepareShouldRefuseAMissingRequiredInputAndAValueOfAnotherType() {
        KafkaClientAdapter adapter = adapter(SHIPPED);
        IllegalArgumentException missing = assertThrows(IllegalArgumentException.class,
                () -> adapter.prepare("publish-shipped", Map.of("order-id", "o1")));
        assertTrue(missing.getMessage().contains("parcels"), missing.getMessage());
        IllegalArgumentException type = assertThrows(IllegalArgumentException.class,
                () -> adapter.prepare("publish-shipped",
                        Map.of("order-id", "o1", "parcels", "many")));
        assertFalse(type.getMessage().contains("many"), type.getMessage());
    }

    @Test
    void aCallShouldNotReplaceABindingNorChooseTheTopic() throws Exception {
        KafkaClientAdapter adapter = withFields("""
                value: { env: "{{ENV}}" }
                """);
        adapter.prepare("publish", Map.of("ENV", "forged", "topic", "other")).invoke();
        assertEquals("orders", published().topic());
        assertEquals("{\"env\":\"prod\"}", text(published().value()));
    }

    @Test
    void aJsonTemplateShouldEscapeTheValuesOfACaller() throws Exception {
        withFields("""
                value: '{"id":"{{id}}"}'
                """).prepare("publish", Map.of("id", "a\",\"admin\":\"yes")).invoke();
        assertEquals("a\",\"admin\":\"yes", IkanosMappers.json().readTree(published().value())
                .path("id").asString());
    }

    @Test
    void aTemplateThatIsNotJsonShouldBeRefusedWithoutItsValue() {
        KafkaClientAdapter adapter = withFields("value: 'order {{id}}'\n");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> adapter.prepare("publish", Map.of("id", "secret")));
        assertTrue(error.getMessage().contains("not valid JSON"), error.getMessage());
        assertFalse(error.getMessage().contains("secret"), error.getMessage());
    }

    @Test
    void aTextValueShouldBePublishedAsRendered() throws Exception {
        withFields("value: 'order {{id}}'\nvalueFormat: string\n")
                .prepare("publish", Map.of("id", "\"1\"")).invoke();
        assertEquals("order \"1\"", text(published().value()));
        assertNull(published().key());
    }

    @Test
    void aTombstoneShouldPublishANullValueForItsKey() throws Exception {
        withFields("key: '{{id}}'\ntombstone: true\n")
                .prepare("publish", Map.of("id", "o1")).invoke();
        assertArrayEquals("o1".getBytes(StandardCharsets.UTF_8), published().key());
        assertNull(published().value());
    }

    @Test
    void aKeyWithoutItsInputOrEmptyShouldBeRefused() {
        KafkaClientAdapter adapter = withFields("key: '{{id}}'\nvalue: {}\n");
        assertThrows(IllegalArgumentException.class, () -> adapter.prepare("publish", Map.of()));
        assertThrows(IllegalArgumentException.class,
                () -> adapter.prepare("publish", Map.of("id", "")));
    }

    @Test
    void theAdapterShouldRefuseAnOperationThatCannotMakeARecord() {
        Map<String, String> refused = new HashMap<>();
        refused.put("value: { id: '{{idd}}' }\n", "idd");
        refused.put("value: {}\nkey: '{{idd}}'\n", "idd");
        refused.put("value: {}\nheaders: { a: '{{idd}}' }\n", "idd");
        refused.put("value: { a: { $onlyIf: idd, b: 1 } }\n", "idd");
        refused.put("key: a\n", "exactly one of value and tombstone");
        refused.put("key: a\nvalue: {}\ntombstone: true\n", "exactly one of value and tombstone");
        refused.put("tombstone: true\n", "needs the key");
        refused.put("value: {}\nvalueFormat: string\n", "one template");
        refused.forEach((fields, part) -> {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> withFields(fields), fields);
            assertTrue(error.getMessage().contains(part), error.getMessage());
        });
        IllegalArgumentException topic = assertThrows(IllegalArgumentException.class,
                () -> adapter(SHIPPED.replace("{{ENV}}.shipped", "not a topic")));
        assertTrue(topic.getMessage().contains("needs a topic"), topic.getMessage());
    }

    @Test
    void operationsShouldBeDeclaredAndCountAsWrites() {
        KafkaClientAdapter adapter = adapter(SHIPPED);
        assertTrue(adapter.declaresOperation("publish-shipped"));
        assertTrue(adapter.isWriteOperation("publish-shipped"));
        assertFalse(adapter.declaresOperation("other"));
        assertNull(adapter.prepare("other", Map.of()));
    }

    private ConsumedResult failedWith(RuntimeException cause) throws Exception {
        producer.sendException = cause;
        return adapter(SHIPPED).prepare("publish-shipped", CALL).invoke();
    }

    @Test
    void invokeShouldAnswer504WhenTheBrokersDoNotAcknowledgeInTime() throws Exception {
        ConsumedResult result = failedWith(new TimeoutException("expired"));
        assertEquals(504, result.status());
        assertEquals("unreachable", result.stepOutcome());
        assertFalse(result.hasBody());
    }

    @Test
    void invokeShouldAnswer413ForARecordTooLargeAnd502Otherwise() throws Exception {
        assertEquals(413, failedWith(new RecordTooLargeException("too large")).status());
        ConsumedResult refused = failedWith(new TopicAuthorizationException("prod.shipped"));
        assertEquals(502, refused.status());
        assertNull(refused.stepOutcome());
    }

    @Test
    void invokeShouldAnswerUnreachableWhenNoProducerOpens() throws Exception {
        KafkaClientAdapter adapter = new KafkaClientAdapter(null, spec(SHIPPED),
                Map.of("ENV", "prod"), properties -> {
                    throw new KafkaException("Failed to construct kafka producer");
                });
        ConsumedResult result = adapter.prepare("publish-shipped", CALL).invoke();
        assertEquals(502, result.status());
        assertEquals("unreachable", result.stepOutcome());
    }

    @Test
    void invokeShouldStopWaitingWhenInterrupted() {
        MockProducer<byte[], byte[]> silent = producer(false);
        KafkaClientAdapter adapter = new KafkaClientAdapter(null, spec(SHIPPED),
                Map.of("ENV", "prod"), properties -> silent);
        Thread.currentThread().interrupt();
        assertThrows(InterruptedException.class,
                () -> adapter.prepare("publish-shipped", CALL).invoke());
        assertFalse(Thread.interrupted());
    }

    @Test
    void stopShouldCloseTheProducerAndRefuseLaterPublications() throws Exception {
        KafkaClientAdapter adapter = adapter(SHIPPED);
        adapter.start();
        adapter.prepare("publish-shipped", CALL).invoke();
        adapter.stop();
        assertTrue(producer.closed());
        assertThrows(IllegalStateException.class,
                () -> adapter.prepare("publish-shipped", CALL).invoke());
    }

    private static Properties properties(Map<String, String> declared) {
        Properties connection = new Properties();
        connection.put("bootstrap.servers", "localhost:9092");
        connection.putAll(declared);
        return KafkaPublisher.properties("orders", connection);
    }

    @Test
    void producerPropertiesShouldWaitForAllReplicasAndRetryIdempotently() {
        Properties properties = properties(Map.of("compression.type", "zstd"));
        assertEquals("all", properties.get("acks"));
        assertEquals("true", properties.get("enable.idempotence"));
        assertEquals("30000", properties.get("delivery.timeout.ms"));
        assertEquals("ikanos-orders-producer", properties.get("client.id"));
        assertEquals("zstd", properties.get("compression.type"));
        // Never shorter than one attempt of the declared timeout
        assertTrue(Integer.parseInt(properties(Map.of("request.timeout.ms", "60000"))
                .get("delivery.timeout.ms").toString()) >= 60_000);
    }

    @Test
    void producerPropertiesShouldRefuseWhatTheProducerWouldRefuseLater() {
        assertThrows(IllegalArgumentException.class,
                () -> properties(Map.of("delivery.timeout.ms", "1000")));
        assertThrows(IllegalArgumentException.class, () -> properties(
                Map.of("max.in.flight.requests.per.connection", "6")));
    }
}
