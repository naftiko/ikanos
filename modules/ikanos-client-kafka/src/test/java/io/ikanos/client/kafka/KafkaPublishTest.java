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
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.TimeUnit;
import org.apache.kafka.clients.producer.MockProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.SaslAuthenticationException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.errors.TopicAuthorizationException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.CallerClaimMissingException;
import io.ikanos.validation.CallerRoot;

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

    /** An operation with the given fields, an object input, {@code order}, and bindings. */
    private KafkaClientAdapter withObject(String fields) {
        return new KafkaClientAdapter(null, spec("""
                type: kafka
                namespace: orders
                bootstrapServers: localhost:9092
                operations:
                  publish:
                    description: Publishes
                    topic: orders
                    inputParameters:
                      order: { type: object }
                      is-paid: { type: boolean, required: false }
                      untyped: { required: false }
                """ + fields.indent(4)), Map.of("secrets", Map.of("TENANT", "t1"), "is_paid", "x",
                "is-test", "y"), properties -> producer);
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
    void anEscapedInputsMarkerShouldBePublishedAsAMember() throws Exception {
        withFields("value: { $$inputs: ['{{id}}'] }\n").prepare("publish", Map.of("id", "o1"))
                .invoke();
        assertEquals("{\"$inputs\":[\"o1\"]}",
                new String(published().value(), StandardCharsets.UTF_8));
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
    void aFieldThatAnInputLacksShouldNotPublishAPartialKeyOrHeader() throws Exception {
        Map<String, Object> call = Map.of("order", Map.of("ref", "r1"));
        KafkaClientAdapter key = withObject("key: 'o-{{order.id}}'\nvalue: {}\n");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> key.prepare("publish", call));
        assertTrue(error.getMessage().contains("order.id"), error.getMessage());

        withObject("headers: { a: 'o-{{order.id}}', b: 'o-{{order.ref}}' }\nvalue: {}\n")
                .prepare("publish", call).invoke();
        assertNull(header(published(), "a"));
        assertEquals("o-r1", header(published(), "b"));
    }

    @Test
    void aHeaderThatReadsAClaimShouldFailACallWithoutOne() {
        KafkaClientAdapter adapter = withFields(
                "headers: { actor: '{{auth.claims.sub}}' }\nvalue: {}\n");
        assertThrows(CallerClaimMissingException.class,
                () -> adapter.prepare("publish", Map.of()));
        KafkaClientAdapter key = withFields("key: '{{auth.claims.sub}}'\nvalue: {}\n");
        assertThrows(CallerClaimMissingException.class,
                () -> key.prepare("publish", Map.of()));
    }

    @Test
    void theClaimsOfTheCallerShouldBePublished() throws Exception {
        CallerRoot caller = new CallerRoot(Map.of("claims", Map.of("sub", "alice")));
        withFields("""
                key: '{{auth.claims.sub}}'
                headers: { actor: 'user-{{auth.claims.sub}}' }
                value: { actor: '{{auth.claims.sub}}' }
                """).prepare("publish", Map.of("auth", caller)).invoke();
        assertEquals("alice", text(published().key()));
        assertEquals("user-alice", header(published(), "actor"));
        assertEquals("{\"actor\":\"alice\"}", text(published().value()));
    }

    @Test
    void theAdapterShouldRefuseAWholeBindNamespaceAndAnUnknownKeyOfOne() throws Exception {
        for (String fields : List.of("key: '{{secrets}}'\nvalue: {}\n",
                "headers: { a: '{{secrets}}' }\nvalue: {}\n", "value: { a: '{{secrets}}' }\n")) {
            IllegalArgumentException whole = assertThrows(IllegalArgumentException.class,
                    () -> withObject(fields), fields);
            assertTrue(whole.getMessage().contains("whole bind namespace"), whole.getMessage());
        }
        IllegalArgumentException unknown = assertThrows(IllegalArgumentException.class,
                () -> withObject("value: { a: '{{secrets.TENNANT}}' }\n"));
        assertTrue(unknown.getMessage().contains("secrets.TENNANT"), unknown.getMessage());

        withObject("value: { a: '{{secrets.TENANT}}' }\n")
                .prepare("publish", Map.of("order", Map.of())).invoke();
        assertEquals("{\"a\":\"t1\"}", text(published().value()));
    }

    @Test
    void theAdapterShouldRefuseATemplateThatRendersEveryValue() {
        for (String fields : List.of("key: '{{.}}'\nvalue: {}\n",
                "headers: { a: '{{ . }}' }\nvalue: {}\n", "value: { a: '{{.}}' }\n",
                "value: '{{.}}'\nvalueFormat: string\n",
                "value: { a: '{{^order}}{{.}}{{/order}}' }\n",
                "value: { a: '{{#is-paid}}{{.}}{{/is-paid}}' }\n",
                "value: { a: '{{#is-paid}}{{this}}{{/is-paid}}' }\n",
                // Each of these may be true at the call, and then keeps the outer scope
                "value: { a: '{{#order.flag}}{{.}}{{/order.flag}}' }\n",
                "value: { a: '{{#order.refs}}{{.}}{{/order.refs}}' }\n",
                "value: { a: '{{#untyped}}{{.}}{{/untyped}}' }\n",
                "value: { a: '{{#is-test}}{{.}}{{/is-test}}' }\n",
                "value: { a: '{{#secrets.TENANT}}{{.}}{{/secrets.TENANT}}' }\n",
                "value: { a: '{{#auth.claims.admin}}{{.}}{{/auth.claims.admin}}' }\n")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> withObject(fields), fields);
            assertTrue(error.getMessage().contains("every input and binding"),
                    error.getMessage());
        }
    }

    @Test
    void theAdapterShouldRefuseABindNamespaceInsideASectionOrOpenedAsOne() {
        for (String template : List.of("{{#secrets}}{{.}}{{/secrets}}",
                "{{#order}}{{#secrets}}{{.}}{{/secrets}}{{/order}}",
                "{{#order}}{{secrets}}{{/order}}", "{{^is-paid}}{{secrets}}{{/is-paid}}")) {
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> withObject("value: { a: '" + template + "' }\n"), template);
            assertTrue(error.getMessage().contains("whole bind namespace"), error.getMessage());
        }
    }

    @Test
    void theAdapterShouldRefuseTheEntriesOfAMap() {
        for (String template : List.of("{{entrySet}}", "{{ this.entrySet }}",
                "{{secrets.entrySet}}", "{{#secrets.entrySet}}{{value}}{{/secrets.entrySet}}",
                "{{#entrySet}}{{value}}{{/entrySet}}", "{{#is-paid}}{{entrySet}}{{/is-paid}}",
                "{{^is-paid}}{{entrySet}}{{/is-paid}}",
                "{{#order}}{{secrets.entrySet}}{{/order}}")) {
            assertRefusedEverywhere(template, "uses entrySet");
        }
    }

    @Test
    void theAdapterShouldRefuseABlockTag() {
        for (String template : List.of("{{$b}}{{secrets}}{{/b}}", "{{$b}}{{.}}{{/b}}",
                "{{$b}}{{typo}}{{/b}}", "{{#order}}{{$b}}{{secrets}}{{/b}}{{/order}}",
                "{{^is-paid}}{{$b}}{{secrets}}{{/b}}{{/is-paid}}")) {
            assertRefusedEverywhere(template, "uses a block tag, {{$b}}");
        }
    }

    @Test
    void theAdapterShouldRefuseATemplateThatIncludesAnother() {
        for (String template : List.of("{{>p}}", "{{#order}}{{>p}}{{/order}}",
                "{{^is-paid}}{{>p}}{{/is-paid}}")) {
            assertRefusedEverywhere(template, "includes another template, {{>p}}");
        }
        for (String template : List.of("{{<p}}{{/p}}", "{{<p}}{{$b}}x{{/b}}{{/p}}",
                "{{#order}}{{<p}}{{/p}}{{/order}}")) {
            assertRefusedEverywhere(template, "includes another template, {{<p}}");
        }
    }

    /** Checks that a template is refused as a key, a header, and each form of a value. */
    private void assertRefusedEverywhere(String template, String part) {
        for (String fields : List.of("key: '%s'\nvalue: {}\n", "headers: { a: '%s' }\nvalue: {}\n",
                "value: '%s'\nvalueFormat: string\n", "value: '%s'\n", "value: { a: '%s' }\n",
                "value: { '%s': a }\n")) {
            String yaml = fields.formatted(template);
            IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                    () -> withObject(yaml), yaml);
            assertTrue(error.getMessage().contains(part), error.getMessage());
        }
    }

    @Test
    void aSectionOfAnInputShouldRenderItsItems() throws Exception {
        withObject("""
                value:
                  a: '{{#order}}{{#refs}}{{.}};{{/refs}}{{/order}}'
                  b: '{{#order}}{{#refs}}{{#this}}{{this}};{{/this}}{{/refs}}{{/order}}'
                """).prepare("publish", Map.of("order", Map.of("refs", List.of("r1", "r2"))))
                .invoke();
        assertEquals("{\"a\":\"r1;r2;\",\"b\":\"r1;r2;\"}", text(published().value()));
    }

    @Test
    void aTrueMemberInASectionOfAnInputShouldNotRenderTheBindings() throws Exception {
        withObject("value: { a: '{{#order}}{{#flag}}{{.}}{{/flag}}{{/order}}' }\n")
                .prepare("publish", Map.of("order", Map.of("flag", true))).invoke();
        String value = text(published().value());
        assertTrue(value.contains("flag"), value);
        assertFalse(value.contains("t1") || value.contains("TENANT"), value);
    }

    @Test
    void aConditionShouldNameOneInputOrBinding() throws Exception {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> withObject("value: { a: { $onlyIf: is_paid, b: 1 } }\n"));
        assertTrue(error.getMessage().contains("more than one"), error.getMessage());

        withObject("value: { a: { $onlyIf: is_test, b: 1 } }\n")
                .prepare("publish", Map.of("order", Map.of())).invoke();
        assertEquals("{\"a\":{\"b\":1}}", text(published().value()));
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
    void aProducerWhoseCredentialsWereRefusedShouldBeReplaced() throws Exception {
        MockProducer<byte[], byte[]> refused = producer(true);
        refused.sendException = new SaslAuthenticationException("invalid credentials");
        Iterator<MockProducer<byte[], byte[]>> opened = List.of(refused, producer).iterator();
        KafkaClientAdapter adapter = new KafkaClientAdapter(null, spec(SHIPPED),
                Map.of("ENV", "prod"), properties -> opened.next());
        assertEquals(502, adapter.prepare("publish-shipped", CALL).invoke().status());
        assertTrue(refused.closed());
        assertEquals(200, adapter.prepare("publish-shipped", CALL).invoke().status());
    }

    @Test
    void aProducerThatTimedOutShouldStayOpenUntilTheOtherPublicationsEnd() throws Exception {
        MockProducer<byte[], byte[]> slow = producer(false);
        Iterator<MockProducer<byte[], byte[]>> opened = List.of(slow, producer).iterator();
        KafkaClientAdapter adapter = new KafkaClientAdapter(null, spec(SHIPPED),
                Map.of("ENV", "prod"), properties -> opened.next());
        CompletableFuture<Integer> waiting = CompletableFuture.supplyAsync(() -> {
            try {
                return adapter.prepare("publish-shipped", CALL).invoke().status();
            } catch (Exception e) {
                throw new CompletionException(e);
            }
        });
        while (slow.history().isEmpty()) {
            assertFalse(waiting.isDone());
            Thread.sleep(10);
        }
        slow.sendException = new TimeoutException("expired");
        assertEquals(504, adapter.prepare("publish-shipped", CALL).invoke().status());
        assertFalse(slow.closed());
        assertEquals(200, adapter.prepare("publish-shipped", CALL).invoke().status());

        slow.completeNext();
        assertEquals(200, waiting.get(10, TimeUnit.SECONDS));
        assertTrue(slow.closed());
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
