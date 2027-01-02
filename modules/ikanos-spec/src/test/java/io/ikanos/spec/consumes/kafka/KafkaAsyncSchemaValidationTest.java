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
package io.ikanos.spec.consumes.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.async.AsyncClientSpec;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * The {@code kafka} and {@code async} consumed adapters and the {@code kafka} delivery: what the
 * schema accepts, and how they read.
 */
class KafkaAsyncSchemaValidationTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = KafkaAsyncSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    private static final String KAFKA = """
                - type: kafka
                  namespace: orders
                  description: The shop's cluster
                  bootstrapServers: "{{KAFKA_BROKERS}}"
                  tls: true
                  authentication:
                    mechanism: SCRAM-SHA-512
                    username: "{{KAFKA_USER}}"
                    password: "{{KAFKA_PASSWORD}}"
                  properties:
                    client.rack: eu-west-1a
                  events:
                    placed:
                      description: An order was placed
                      delivery:
            %s
                      eventId: "$.data.id"
                      outputParameters:
                        id: { type: string, mapping: "$.data.id" }
            """;

    private static final String DELIVERY = """
                        type: kafka
                        topic: shop.orders
                        group: consumer
                        groupId: billing
                        startFrom: earliest
                        valueFormat: json
                        tombstones: emit
                        match: "!deleted"
            """;

    private static String capability(String consumes) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                %s
                  exposes:
                  - type: control
                    port: 9090
                """.formatted(VersionHelper.getSchemaVersion(), consumes);
    }

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree(yaml));
    }

    @Test
    void schemaShouldAcceptAKafkaAdapterAndReadIt() throws Exception {
        String yaml = capability(KAFKA.formatted(DELIVERY));
        List<Error> errors = validate(yaml);
        assertTrue(errors.isEmpty(), "Expected no errors, got:\n" + errors);

        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
        KafkaClientSpec kafka = assertInstanceOf(KafkaClientSpec.class,
                spec.getCapability().getConsumes().get(0));
        assertEquals("{{KAFKA_BROKERS}}", kafka.getBootstrapServers());
        assertTrue(kafka.usesTls());
        assertEquals(KafkaAuthenticationSpec.SCRAM_SHA_512,
                kafka.getAuthentication().getMechanism());
        assertEquals(Map.of("client.rack", "eu-west-1a"), kafka.getProperties());
        EventDeliverySpec delivery = kafka.getEvents().get("placed").getDelivery();
        assertEquals("shop.orders", delivery.getTopic());
        assertEquals(EventDeliverySpec.CONSUMER, delivery.getGroup());
        assertEquals("billing", delivery.getGroupId());
        assertEquals(EventDeliverySpec.EMIT, delivery.getTombstones());
        assertEquals(EventDeliverySpec.JSON, delivery.getValueFormat());

        // Written back as read
        JsonNode written = IkanosMappers.yaml().valueToTree(spec);
        assertEquals("shop.orders", written.path("capability").path("consumes").path(0)
                .path("events").path("placed").path("delivery").path("topic").asString());
    }

    private static final String PUBLISHING = """
                - type: kafka
                  namespace: orders
                  bootstrapServers: "{{KAFKA_BROKERS}}"
                  operations:
                    publish-shipped:
                      description: Announces a shipped order
                      topic: shop.shipped
            %s
            """;

    private static final String SHIPPED = """
                      key: "{{order}}"
                      headers: { event-id: "shipped-{{order}}" }
                      value: { order: "{{order}}", parcels: 2 }
                      inputParameters:
                        order: { type: string }
                      outputParameters:
                        offset: { type: number, value: "$.offset" }
            """;

    @Test
    void schemaShouldAcceptAnAdapterThatOnlyPublishesAndReadIt() throws Exception {
        String yaml = capability(PUBLISHING.formatted(SHIPPED));
        List<Error> errors = validate(yaml);
        assertTrue(errors.isEmpty(), "Expected no errors, got:\n" + errors);

        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
        KafkaOperationSpec operation = assertInstanceOf(KafkaClientSpec.class,
                spec.getCapability().getConsumes().get(0)).getOperations().get("publish-shipped");
        assertEquals("publish-shipped", operation.getName());
        assertEquals("shop.shipped", operation.getTopic());
        assertEquals("{{order}}", operation.getKey());
        assertEquals(Map.of("event-id", "shipped-{{order}}"), operation.getHeaders());
        assertEquals("$.offset", operation.getOutputParameters().get(0).getMapping());

        // Written back as read
        JsonNode written = IkanosMappers.yaml().valueToTree(spec);
        assertEquals("{{order}}", written.path("capability").path("consumes").path(0)
                .path("operations").path("publish-shipped").path("value").path("order")
                .asString());
    }

    @Test
    void referenceExampleShouldValidateAgainstSchema() throws Exception {
        String resource = "schemas/examples/capability-kafka-client.yml";
        try (InputStream in = KafkaAsyncSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            String yaml = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
            List<Error> errors = validate(yaml);
            assertTrue(errors.isEmpty(), "reference example must validate: " + errors);
        }
    }

    @Test
    void schemaShouldAcceptATombstoneAndATextValue() throws Exception {
        assertTrue(validate(capability(PUBLISHING.formatted("""
                      key: "{{order}}"
                      tombstone: true
            """))).isEmpty());
        assertTrue(validate(capability(PUBLISHING.formatted("""
                      value: "order {{order}}"
                      valueFormat: string
            """))).isEmpty());
    }

    @Test
    void schemaShouldRefuseAnOperationThatCannotMakeARecord() throws Exception {
        for (String fields : List.of("key: a", "tombstone: true", "{ value: {}, tombstone: true }",
                "{ value: {}, valueFormat: string }", "{ value: {}, partition: 1 }")) {
            String yaml = fields.startsWith("{")
                    ? fields.substring(1, fields.length() - 1).replace(", ", "\n").strip()
                            .replace("\n", "\n          ") : fields;
            assertFalse(validate(capability(PUBLISHING.formatted("          " + yaml)))
                    .isEmpty(), fields);
        }
    }

    @Test
    void schemaShouldRefuseAnAdapterWithNeitherEventsNorOperations() throws Exception {
        assertFalse(validate(capability("""
                - type: kafka
                  namespace: orders
                  bootstrapServers: localhost:9092
            """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseAKafkaDeliveryWithoutTopicOrWithAnUnknownField() throws Exception {
        assertFalse(validate(capability(KAFKA.formatted("""
                        type: kafka
                        groupId: billing
            """))).isEmpty());
        assertFalse(validate(capability(KAFKA.formatted("""
                        type: kafka
                        topic: shop.orders
                        call: orders.list
            """))).isEmpty());
        assertFalse(validate(capability(KAFKA.formatted("""
                        type: kafka
                        topic: shop.orders
                        valueFormat: avro
            """))).isEmpty());
    }

    @Test
    void schemaShouldRefuseAKafkaAdapterWithoutBrokersOrWithAnUnknownMechanism()
            throws Exception {
        assertFalse(validate(capability(KAFKA.formatted(DELIVERY)
                .replace("      bootstrapServers: \"{{KAFKA_BROKERS}}\"\n", ""))).isEmpty());
        assertFalse(validate(capability(KAFKA.formatted(DELIVERY)
                .replace("SCRAM-SHA-512", "GSSAPI"))).isEmpty());
    }

    @Test
    void schemaShouldAcceptAnAsyncAdapterAndReadIt() throws Exception {
        String yaml = capability("""
                - type: async
                  namespace: shop
                  spec: ./shop-events.yml
                  server: production
                  perspective: provider
                  tls: true
                  operations:
                    include: [onOrderPlaced]
                  authentication:
                    mechanism: SCRAM-SHA-256
                    username: "{{KAFKA_USER}}"
                    password: "{{KAFKA_PASSWORD}}"
                  events:
                    order-placed:
                      from: onOrderPlaced
                      key: "$.data.customer"
                      delivery:
                        groupId: billing
            """);
        List<Error> errors = validate(yaml);
        assertTrue(errors.isEmpty(), "Expected no errors, got:\n" + errors);

        AsyncClientSpec async = assertInstanceOf(AsyncClientSpec.class, IkanosMappers.yaml()
                .readValue(yaml, IkanosSpec.class).getCapability().getConsumes().get(0));
        assertEquals("./shop-events.yml", async.getSpec());
        assertEquals("production", async.getServer());
        assertTrue(async.providerPerspective());
        assertEquals(Boolean.TRUE, async.getTls());
        assertEquals(List.of("onOrderPlaced"), async.getOperations().getInclude());
        assertEquals("onOrderPlaced", async.getEvents().get("order-placed").getFrom());
        assertEquals("billing", async.getEvents().get("order-placed").getDelivery()
                .getGroupId());
    }

    @Test
    void schemaShouldRefuseAnAsyncAdapterWithoutSpecOrAnOverrideWithoutFrom()
            throws Exception {
        assertFalse(validate(capability("""
                - type: async
                  namespace: shop
            """)).isEmpty());
        assertFalse(validate(capability("""
                - type: async
                  namespace: shop
                  spec: ./shop-events.yml
                  events:
                    order-placed:
                      key: "$.data.customer"
            """)).isEmpty());
        assertFalse(validate(capability("""
                - type: async
                  namespace: shop
                  spec: ./shop-events.yml
                  perspective: both
            """)).isEmpty());
        // The topic is the document's: an override does not set it
        assertFalse(validate(capability("""
                - type: async
                  namespace: shop
                  spec: ./shop-events.yml
                  events:
                    order-placed:
                      from: onOrderPlaced
                      delivery:
                        topic: elsewhere
            """)).isEmpty());
    }
}
