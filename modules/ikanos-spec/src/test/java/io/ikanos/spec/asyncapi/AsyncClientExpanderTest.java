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
package io.ikanos.spec.asyncapi;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.async.AsyncClientSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/** Expansion of {@code consumes: type: async} into the adapter its AsyncAPI document names. */
class AsyncClientExpanderTest {

    private static final String SHOP = """
            asyncapi: 3.0.0
            info: { title: Shop events, version: 1.0.0 }
            servers:
              production:
                host: broker.example.com:9093
                protocol: kafka-secure
            channels:
              orders:
                address: shop.orders
                messages:
                  placed: { $ref: "#/components/messages/OrderPlaced" }
              refunds:
                address: shop.refunds
                messages:
                  refunded:
                    payload:
                      type: object
                      properties:
                        refund: { type: string }
              commands:
                address: shop.commands
            operations:
              onOrderPlaced:
                action: send
                summary: An order was placed
                channel: { $ref: "#/channels/orders" }
              onRefund:
                action: send
                channel: { $ref: "#/channels/refunds" }
              placeOrder:
                action: receive
                channel: { $ref: "#/channels/commands" }
            components:
              messages:
                OrderPlaced:
                  payload: { $ref: "#/components/schemas/Order" }
              schemas:
                Order:
                  type: object
                  required: [order]
                  properties:
                    order: { type: string, description: The order }
                    total: { type: number }
                    lines:
                      type: array
                      items:
                        type: object
                        properties:
                          sku: { type: string }
                    "x-trace": { type: string }
            """;

    private static final String TICKER = """
            asyncapi: 3.0.0
            info: { title: Ticker, version: 1.0.0 }
            servers:
              live:
                host: ticker.example.com
                pathname: /v2
                protocol: wss
            channels:
              prices:
                address: /prices
            operations:
              onPrice:
                action: send
                channel: { $ref: "#/channels/prices" }
            """;

    @TempDir
    Path folder;

    private IkanosSpec capability(String document, String adapter) throws Exception {
        Files.writeString(folder.resolve("events.yml"), document);
        return IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: async
                      namespace: shop
                      spec: events.yml
                %s
                  exposes:
                    - type: control
                      port: 9090
                """.formatted(VersionHelper.getSchemaVersion(), adapter), IkanosSpec.class);
    }

    private ClientSpec expanded(IkanosSpec spec) {
        AsyncClientExpander.Result result = AsyncClientExpander.expandAll(spec, folder);
        assertTrue(result.errors().isEmpty(), result.errors().toString());
        return spec.getCapability().getConsumes().get(0);
    }

    private List<String> errors(String document, String adapter) throws Exception {
        IkanosSpec spec = capability(document, adapter);
        List<String> errors = AsyncClientExpander.expandAll(spec, folder).errors();
        // The entry in error is left as it was
        assertInstanceOf(AsyncClientSpec.class, spec.getCapability().getConsumes().get(0));
        return errors;
    }

    @Test
    void kafkaServerShouldBecomeAKafkaAdapterWithOneSourcePerSend() throws Exception {
        KafkaClientSpec kafka = assertInstanceOf(KafkaClientSpec.class,
                expanded(capability(SHOP, "")));

        assertEquals("shop", kafka.getNamespace());
        assertEquals("broker.example.com:9093", kafka.getBootstrapServers());
        assertTrue(kafka.usesTls());
        assertEquals(List.of("on-order-placed", "on-refund"),
                List.copyOf(kafka.getEvents().keySet()));
        EventSourceSpec placed = kafka.getEvents().get("on-order-placed");
        assertEquals("An order was placed", placed.getDescription());
        assertEquals(EventDeliverySpec.KAFKA, placed.getDelivery().getType());
        assertEquals("shop.orders", placed.getDelivery().getTopic());

        EventPayloadParameterSpec order = placed.getOutputParameters().get("order");
        assertEquals("string", order.getType());
        assertEquals("$.data.order", order.getMapping());
        assertEquals(Boolean.TRUE, order.getRequired());
        assertEquals("The order", order.getDescription());
        assertEquals("number", placed.getOutputParameters().get("total").getType());
        EventPayloadParameterSpec lines = placed.getOutputParameters().get("lines");
        assertEquals("string", lines.getItems().getProperties().get("sku").getType());
        // No CEL name: left out
        assertNull(placed.getOutputParameters().get("x-trace"));
        assertEquals("$.data.refund", kafka.getEvents().get("on-refund").getOutputParameters()
                .get("refund").getMapping());
    }

    @Test
    void consumerPerspectiveIncludeAndOverridesShouldShapeTheSources() throws Exception {
        assertEquals(List.of("place-order"), List.copyOf(expanded(capability(SHOP, """
                      perspective: consumer
                """)).getEvents().keySet()));

        KafkaClientSpec kafka = assertInstanceOf(KafkaClientSpec.class,
                expanded(capability(SHOP, """
                      operations:
                        include: [onOrderPlaced]
                      events:
                        order-placed:
                          from: onOrderPlaced
                          key: "$.data.order"
                          delivery:
                            groupId: billing
                            startFrom: earliest
                """)));
        assertEquals(List.of("order-placed"), List.copyOf(kafka.getEvents().keySet()));
        EventSourceSpec placed = kafka.getEvents().get("order-placed");
        assertEquals("order-placed", placed.getName());
        assertEquals("$.data.order", placed.getKey());
        assertEquals("shop.orders", placed.getDelivery().getTopic());
        assertEquals("billing", placed.getDelivery().getGroupId());
        assertEquals(EventDeliverySpec.EARLIEST, placed.getDelivery().getStartFrom());
    }

    @Test
    void webSocketServerShouldBecomeAnHttpAdapterWithAStreamSource() throws Exception {
        HttpClientSpec http = assertInstanceOf(HttpClientSpec.class,
                expanded(capability(TICKER, """
                      events:
                        price:
                          from: onPrice
                          eventId: "$.data.id"
                """)));

        assertEquals("https://ticker.example.com/v2", http.getBaseUri());
        EventSourceSpec price = http.getEvents().get("price");
        assertEquals(EventDeliverySpec.STREAM, price.getDelivery().getType());
        assertEquals(EventDeliverySpec.WEBSOCKET, price.getDelivery().getProtocol());
        assertEquals("shop.on-price", price.getDelivery().getCall());
        assertEquals("/prices", http.getResources().get("on-price").getPath());
        assertEquals("GET", http.getResources().get("on-price").getOperations()
                .get("on-price").getMethod());
    }

    @Test
    void aRecursivePayloadSchemaShouldNotBeExpandedAgain() throws Exception {
        KafkaClientSpec kafka = assertInstanceOf(KafkaClientSpec.class, expanded(capability(
                SHOP.replace("\"x-trace\": { type: string }\n", """
                        "x-trace": { type: string }
                                parent: { $ref: "#/components/schemas/Order" }
                                children:
                                  type: array
                                  items: { $ref: "#/components/schemas/Order" }
                                a: { $ref: "#/components/schemas/Order" }
                                b: { $ref: "#/components/schemas/Order" }
                        """), "")));
        EventSourceSpec placed = kafka.getEvents().get("on-order-placed");
        EventPayloadParameterSpec parent = placed.getOutputParameters().get("parent");
        assertEquals("object", parent.getType());
        assertNull(parent.getProperties());
        EventPayloadParameterSpec children = placed.getOutputParameters().get("children");
        assertEquals("object", children.getItems().getType());
        assertNull(children.getItems().getProperties());
    }

    @Test
    void theKafkaBindingTopicAndTheTlsOverrideShouldBeRead() throws Exception {
        KafkaClientSpec kafka = assertInstanceOf(KafkaClientSpec.class, expanded(capability(
                SHOP.replace("protocol: kafka-secure", "protocol: kafka")
                        .replace("address: shop.orders\n", """
                                address: orders
                                    bindings:
                                      kafka: { topic: shop.orders.v2 }
                                """), """
                      tls: true
                """)));
        assertTrue(kafka.usesTls());
        assertEquals("shop.orders.v2",
                kafka.getEvents().get("on-order-placed").getDelivery().getTopic());
        assertEquals(null, assertInstanceOf(KafkaClientSpec.class, expanded(capability(
                SHOP.replace("protocol: kafka-secure", "protocol: kafka"), ""))).getTls());
    }

    @Test
    void channelBindingsBehindARefShouldBeRead() throws Exception {
        KafkaClientSpec kafka = assertInstanceOf(KafkaClientSpec.class, expanded(capability(
                SHOP.replace("address: shop.orders\n", """
                                address: orders
                                    bindings: { $ref: "#/components/channelBindings/orders" }
                                """).replace("components:\n", """
                                components:
                                  channelBindings:
                                    orders:
                                      kafka: { topic: shop.orders.v3 }
                                """), "")));
        assertEquals("shop.orders.v3",
                kafka.getEvents().get("on-order-placed").getDelivery().getTopic());
    }

    @Test
    void anAvroPayloadBehindARefShouldFail() throws Exception {
        List<String> errors = errors(SHOP.replace("""
                Order:
                  type: object
                """.indent(4), """
                Order:
                  schemaFormat: application/vnd.apache.avro;version=1.9.0
                  schema: { type: record, name: Order, fields: [] }
                OrderJson:
                  type: object
                """.indent(4)), "");
        assertTrue(errors.get(0).contains("only JSON Schema payloads are"), errors.toString());
    }

    @Test
    void webSocketSourceWithoutEventIdShouldFail() throws Exception {
        List<String> errors = errors(TICKER, "");
        assertTrue(errors.get(0).contains("needs an eventId"), errors.toString());
    }

    @Test
    void unsupportedDocumentsShouldFailTheLoad() throws Exception {
        assertTrue(errors(SHOP.replace("asyncapi: 3.0.0", "asyncapi: 2.6.0"), "").get(0)
                .contains("not an AsyncAPI 3.x document"));
        assertTrue(errors(SHOP.replace("protocol: kafka-secure", "protocol: amqp"), "").get(0)
                .contains("'amqp', which this engine has no connector for"));
        assertTrue(errors(SHOP.replace("host: broker.example.com:9093",
                "host: \"{env}.example.com:9093\""), "").get(0)
                .contains("has variables in its host or pathname"));
        assertTrue(errors(SHOP.replace("  onRefund:", "  on_order_placed:")
                .replace("channel: { $ref: \"#/channels/refunds\" }",
                        "channel: { $ref: \"#/channels/orders\" }"), "").get(0)
                .contains("operations 'onOrderPlaced' and 'on_order_placed' both become event"
                        + " source 'on-order-placed'"));
        assertTrue(errors(SHOP.replace("address: shop.orders", "address: shop.{region}"), "")
                .get(0).contains("parameterized"));
        assertTrue(errors(SHOP.replace("#/components/schemas/Order",
                "other.yml#/components/schemas/Order"), "").get(0)
                .contains("is not inside the document"));
        assertTrue(errors(SHOP.replace("      payload: { $ref",
                "      schemaFormat: application/vnd.apache.avro;version=1.9.0\n"
                        + "      payload: { $ref"), "").get(0)
                .contains("only JSON Schema payloads are"));
        assertTrue(errors(SHOP, """
                      operations:
                        include: [nothing]
                """).get(0).contains("'nothing', which is not an operation"));
        assertTrue(errors(SHOP, """
                      operations:
                        include: [placeOrder]
                """).get(0).contains("is a receive, not a send"));
        assertTrue(errors(SHOP, """
                      events:
                        placed:
                          from: nothing
                """).get(0).contains("is from 'nothing'"));
        assertTrue(errors(SHOP, """
                      events:
                        on-refund:
                          from: onOrderPlaced
                """).get(0).contains("two event sources are named 'on-refund'"));
    }

    @Test
    void aDocumentOutsideTheCapabilityDirectoryShouldFail() throws Exception {
        IkanosSpec spec = capability(SHOP, "");
        ((AsyncClientSpec) spec.getCapability().getConsumes().get(0)).setSpec("../events.yml");
        List<String> errors = AsyncClientExpander.expandAll(spec, folder).errors();
        assertEquals(1, errors.size(), errors.toString());
    }

    @Test
    void expandShouldThrowOnErrorAndWarnOnAnEmptyDocument() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> AsyncClientExpander.expand(
                capability(SHOP.replace("protocol: kafka-secure", "protocol: mqtt"), ""),
                folder));
        IkanosSpec spec = capability(SHOP, """
                      perspective: consumer
                      operations:
                        include: [placeOrder]
                """);
        assertTrue(AsyncClientExpander.expand(spec, folder).isEmpty());
        IkanosSpec none = capability(TICKER.replace("action: send", "action: receive"), "");
        List<String> warnings = AsyncClientExpander.expand(none, folder);
        assertTrue(warnings.get(0).contains("has no send operation"), warnings.toString());
    }

    @Test
    void anotherAdapterShouldBeLeftAsItIs() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: other
                      baseUri: https://api.example.com
                      resources: {}
                  exposes:
                    - type: control
                      port: 9090
                """.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class);
        ClientSpec before = spec.getCapability().getConsumes().get(0);
        assertTrue(AsyncClientExpander.expandAll(spec, folder).errors().isEmpty());
        assertSame(before, spec.getCapability().getConsumes().get(0));
        assertEquals("place-order", AsyncImportConverter.kebab("placeOrder"));
    }
}
