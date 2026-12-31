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
package io.ikanos.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/** The load-time checks of Kafka sources (plan item 34). */
class EventsValidatorKafkaTest {

    private static final String DOCUMENT = """
            ikanos: "%s"
            info:
              title: Shop
              description: Orders read from Kafka
            capability:
              consumes:
                - type: kafka
                  namespace: orders
                  bootstrapServers: "{{KAFKA_BROKERS}}"
                  events:
                    placed:
                      description: An order was placed
                      delivery:
                        type: kafka
                        topic: shop.orders
                        match: "!deleted && headers['source'] == 'web' && offset >= 0"
                      eventId: "topic + '-' + string(partition) + '-' + string(offset)"
                      outputParameters:
                        order: { type: string, required: true, mapping: "$.data.order" }
                - type: http
                  namespace: billing
                  baseUri: https://billing.example.com
                  resources: {}
              aggregates:
                - title: Shop
                  namespace: shop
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
                        - name: note
                          type: call
                          what: shop.noop
                    noop:
                      description: Nothing
                      steps: []
              exposes:
                - type: control
                  port: 9090
            """.formatted(VersionHelper.getSchemaVersion());

    private static IkanosSpec spec(String yaml) {
        return IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
    }

    private static List<String> errorsWith(String from, String to) {
        assertTrue(DOCUMENT.contains(from), from);
        return EventsValidator.check(spec(DOCUMENT.replace(from, to))).errors();
    }

    private static void assertOneError(List<String> errors, String part) {
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains(part), errors.get(0));
    }

    @Test
    void checkShouldAcceptAKafkaSourceOrderedByPartitionOrByItsRecordKey() {
        List<String> errors = EventsValidator.check(spec(DOCUMENT)).errors();
        assertTrue(errors.isEmpty(), errors.toString());
        // A Kafka source without key is ordered by the record's key
        assertTrue(errorsWith("ordered: partition", "ordered: key").isEmpty());
    }

    @Test
    void checkShouldRefuseAKafkaDeliveryOnAnotherAdapter() {
        String yaml = DOCUMENT.replace("""
                  resources: {}
            """, """
                  resources: {}
                  events:
                    paid:
                      description: An invoice was paid
                      delivery:
                        type: kafka
                        topic: billing.paid
            """);
        List<String> errors = EventsValidator.check(spec(yaml)).errors();
        assertOneError(errors, "is not a kafka adapter");
    }

    @Test
    void checkShouldRefuseAMatchOrEventIdThatReadsWhatARecordDoesNotHave() {
        assertOneError(errorsWith("offset >= 0", "status == 200"), "The match of event source");
        assertOneError(errorsWith("string(offset)\"", "string(cursor)\""),
                "The eventId of event source");
    }

    @Test
    void checkShouldRefuseAPropertyTheEngineSetsItself() {
        assertOneError(errorsWith("""
                  bootstrapServers: "{{KAFKA_BROKERS}}"
            """, """
                  bootstrapServers: "{{KAFKA_BROKERS}}"
                  properties:
                    enable.auto.commit: "true"
                    fetch.max.wait.ms: "200"
            """), "sets property 'enable.auto.commit'");
    }

    @Test
    void checkShouldRefuseAPropertyThatWeakensAPublication() {
        for (String property : List.of("acks", "enable.idempotence", "transactional.id")) {
            assertOneError(errorsWith("""
                  bootstrapServers: "{{KAFKA_BROKERS}}"
            """, """
                  bootstrapServers: "{{KAFKA_BROKERS}}"
                  properties:
                    %s: "0"
            """.formatted(property)), "sets property '" + property + "'");
        }
    }

    @Test
    void templatesOfAPublicationShouldBeChecked() {
        String yaml = DOCUMENT.replace("""
                  bootstrapServers: "{{KAFKA_BROKERS}}"
            """, """
                  bootstrapServers: "{{KAFKA_BROKERS}}"
                  operations:
                    publish:
                      description: Publishes
                      topic: shop.shipped
                      key: "{{#order}}"
                      value: { order: { $onlyIf: "{{order}}", id: 1 } }
            """);
        List<String> errors = ConsumedTemplateValidator.findErrors(spec(yaml));
        assertEquals(2, errors.size(), errors.toString());
        assertTrue(errors.get(0).startsWith("orders.publish key"), errors.toString());
        assertTrue(errors.get(1).startsWith("orders.publish value"), errors.toString());
    }

    @Test
    void theInputsMarkerShouldBeRefusedInTheValueOfAPublication() {
        assertOneError(valueErrors("{ $inputs: [order] }"),
                "orders.publish value /: $inputs is not supported in a Kafka value");
        assertOneError(valueErrors("{ order: { $inputs: [order] } }"),
                "orders.publish value /order: $inputs");
        assertOneError(valueErrors("[{ $first: [{ id: 1, $inputs: [order] }] }]"),
                "orders.publish value /0/$first/0: $inputs");
        // Refused whatever it holds, and sent as data when escaped
        assertOneError(valueErrors("{ $inputs: order }"), "value /: $inputs is not supported");
        assertTrue(valueErrors("{ $$inputs: [order], inputs: 1 }").isEmpty());
        assertTrue(valueErrors("'{\"$inputs\": [1]}'").isEmpty());
    }

    private static List<String> valueErrors(String value) {
        String yaml = DOCUMENT.replace("""
                  bootstrapServers: "{{KAFKA_BROKERS}}"
            """, """
                  bootstrapServers: "{{KAFKA_BROKERS}}"
                  operations:
                    publish:
                      description: Publishes
                      topic: shop.shipped
                      value: %s
            """.formatted(value));
        assertTrue(yaml.contains("operations:"), yaml);
        return ConsumedTemplateValidator.findErrors(spec(yaml));
    }

    @Test
    void checkShouldRefuseSaslPlainWithoutTls() {
        String plain = """
                  bootstrapServers: "{{KAFKA_BROKERS}}"
                  authentication:
                    mechanism: PLAIN
                    username: "{{KAFKA_USER}}"
                    password: "{{KAFKA_PASSWORD}}"
            """;
        assertOneError(errorsWith("""
                  bootstrapServers: "{{KAFKA_BROKERS}}"
            """, plain), "SASL PLAIN without tls");
        assertTrue(errorsWith("""
                  bootstrapServers: "{{KAFKA_BROKERS}}"
            """, plain + """
                  tls: true
            """).isEmpty());
        assertTrue(errorsWith("""
                  bootstrapServers: "{{KAFKA_BROKERS}}"
            """, plain.replace("PLAIN", "SCRAM-SHA-256")).isEmpty());
    }

    @Test
    void notRunYetShouldNameAShareGroupSource() {
        assertTrue(EventsValidator.notRunYet(spec(DOCUMENT)).isEmpty());
        assertEquals(List.of("event source 'orders.placed' (a Kafka share group)"),
                EventsValidator.notRunYet(spec(DOCUMENT.replace("topic: shop.orders",
                        "topic: shop.orders\n            group: share"))));
    }
}
