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
package io.ikanos.spec.events;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.util.List;
import java.util.function.Consumer;

import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.aggregates.AggregateFlowSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepAwaitSpec;
import io.ikanos.spec.util.OperationStepEmitSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Validates the MCP Events declarations (#1465) against the schema, and reads them into the spec
 * model: event sources and webhooks of consumed adapters, contracts and triggers of aggregates,
 * {@code emit} and {@code await} steps, and the event types of an exposed MCP adapter.
 */
class EventsSchemaValidationTest {

    private static final String FIXTURE = "capabilities/events-capability.yml";
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = EventsSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(IkanosMappers.json().readTree(in));
        }
    }

    private static ObjectNode fixture() throws Exception {
        try (InputStream in = EventsSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream(FIXTURE)) {
            return (ObjectNode) IkanosMappers.yaml().readTree(in);
        }
    }

    private static List<Error> errorsAfter(Consumer<ObjectNode> change) throws Exception {
        ObjectNode document = fixture();
        change.accept((ObjectNode) document.get("capability"));
        return schema.validate(document);
    }

    private static ObjectNode at(ObjectNode node, String... path) {
        JsonNode current = node;
        for (String segment : path) {
            current = current.isArray() ? current.get(Integer.parseInt(segment))
                    : current.get(segment);
        }
        return (ObjectNode) current;
    }

    @Test
    void schemaShouldAcceptEveryEventsConstruct() throws Exception {
        List<Error> errors = schema.validate(fixture());
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void specShouldReadEverySectionOfTheEventsFixture() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().treeToValue(fixture(), IkanosSpec.class);

        ClientSpec registry = spec.getCapability().getConsumes().get(0);
        assertEquals("/registry", registry.getWebhooks().getPath());
        assertEquals("registry.create-webhook", registry.getWebhooks().getRegister().getCall());
        assertEquals("result.items.exists(w, w.url == publicUrl)",
                registry.getWebhooks().getRegister().getExists().getMatch());
        EventSourceSpec source = registry.getEvents().get("ship-status-changed");
        assertEquals("ship-status-changed", source.getName());
        assertEquals("webhook", source.getDelivery().getType());
        assertEquals("$.body.imo_number", source.getOutputParameters().get("imo").getMapping());

        EventSourceSpec polled = registry.getEvents().get("ship-registered");
        assertEquals("earliest", polled.getDelivery().getStartFrom());
        assertEquals(3, polled.getOnFailure().getRetry().getMaxAttempts());
        assertEquals(60_000L, polled.getOnFailure().getRetry().getMaxDelayMs());
        assertEquals("store", polled.getOnFailure().getDeadLetter());

        EventSourceSpec streamed = registry.getEvents().get("ship-moved");
        assertEquals("stream", streamed.getDelivery().getType());
        assertEquals("websocket", streamed.getDelivery().getProtocol());
        assertEquals("$.data.imo", streamed.getKey());
        assertTrue(streamed.getDelivery().getSubscribe().contains("{{cursor}}"));

        AggregateSpec voyages = spec.getCapability().getAggregates().get("voyages");
        assertEquals("key", voyages.getFlows().get("track-ship").getOn().getOrdered());
        assertEquals("derived", voyages.getEvents().get("departure-cleared").getKind());
        AggregateFlowSpec record = voyages.getFlows().get("record-departure");
        assertEquals(List.of("registry.ship-status-changed"), record.getOn().getEventNames());
        OperationStepEmitSpec emit = assertInstanceOf(OperationStepEmitSpec.class,
                record.getSteps().get("publish"));
        assertEquals("voyages.ship-departed", emit.getEvent());
        OperationStepAwaitSpec await = assertInstanceOf(OperationStepAwaitSpec.class,
                voyages.getFlows().get("clear-departure").getSteps().get("wait-berth"));
        assertEquals(7_200_000L, await.getTimeoutMs());

        McpServerSpec mcp = (McpServerSpec) spec.getCapability().getExposes().get(0);
        assertEquals("voyages.ship-departed", mcp.getEvents().get("ship-departed").getRef());
        McpExposedEventSpec direct = mcp.getEvents().get("status-changed");
        assertEquals("registry.ship-status-changed", direct.getSource());
        assertTrue(direct.getSteps().containsKey("ship"));
        assertEquals(List.of("ships:read"), direct.getScopes());
    }

    @Test
    void schemaShouldRefuseADashedFieldOfAConsumedEventSource() throws Exception {
        List<Error> errors = errorsAfter(capability -> {
            ObjectNode field = at(capability, "consumes", "0", "events", "ship-status-changed",
                    "outputParameters").putObject("new-status");
            field.put("type", "string");
            field.put("mapping", "$.body.status");
        });
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseAnOnFailureOutOfBounds() throws Exception {
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-registered", "onFailure", "retry").put("maxAttempts", 0)).isEmpty());
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-registered", "onFailure", "retry").put("maxAttempts", 21)).isEmpty());
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-registered", "onFailure", "retry").put("multiplier", 0.5)).isEmpty());
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-registered", "onFailure").put("deadLetter", "queue")).isEmpty());
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-registered", "onFailure").remove("deadLetter")).isEmpty());
    }

    @Test
    void schemaShouldRefuseAStreamWithoutProtocolOrCall() throws Exception {
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-moved", "delivery").remove("protocol")).isEmpty());
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-moved", "delivery").remove("call")).isEmpty());
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-moved", "delivery").put("protocol", "graphql-ws")).isEmpty());
    }

    @Test
    void schemaShouldRefuseAStreamSourceWithoutEventId() throws Exception {
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-moved").remove("eventId")).isEmpty());
    }

    @Test
    void schemaShouldRefuseAnUnknownOrdering() throws Exception {
        assertFalse(errorsAfter(capability -> at(capability, "aggregates", "0", "flows",
                "track-ship", "on").put("ordered", "time")).isEmpty());
    }

    @Test
    void schemaShouldRefuseAnUnknownStartFrom() throws Exception {
        assertFalse(errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-registered", "delivery").put("startFrom", "middle")).isEmpty());
    }

    @Test
    void schemaShouldRefuseADashedFieldOfAnEventContract() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "aggregates", "0", "events",
                "ship-departed", "outputParameters").putObject("home-port").put("type", "string"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseADashedNestedFieldOfAnEventContract() throws Exception {
        List<Error> errors = errorsAfter(capability -> {
            ObjectNode berth = at(capability, "aggregates", "0", "events", "ship-departed",
                    "outputParameters").putObject("berth");
            berth.put("type", "object");
            berth.putObject("properties").putObject("quay-id").put("type", "string");
        });
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseADashedArgumentOfAnExposedEvent() throws Exception {
        List<Error> errors = errorsAfter(capability -> {
            ObjectNode argument = at(capability, "exposes", "0", "events", "ship-departed",
                    "inputParameters").putObject("flag-state");
            argument.put("type", "string");
            argument.put("description", "Only ships under this flag");
        });
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldAcceptASnakeCaseFieldOfAnEventContract() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "aggregates", "0", "events",
                "ship-departed", "outputParameters").putObject("home_port").put("type", "string"));
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRefuseAnAwaitStepWithoutTimeout() throws Exception {
        List<Error> errors = errorsAfter(capability -> ((ObjectNode) at(capability, "aggregates",
                "0", "flows", "clear-departure").withArray("steps").get(0)).remove("timeoutMs"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseATriggerWithBothEventAndEvents() throws Exception {
        List<Error> errors = errorsAfter(capability -> {
            ObjectNode on = at(capability, "aggregates", "0", "flows", "record-departure", "on");
            ArrayNode events = on.putArray("events");
            events.add("registry.ship-status-changed");
            events.add("voyages.ship-departed");
        });
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseOutputParametersOnAnExposedEventWithRef() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "exposes", "0", "events",
                "ship-departed").putObject("outputParameters").putObject("imo")
                .put("type", "string"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseAnExposedEventWithSourceButNoOutputParameters() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "exposes", "0", "events",
                "status-changed").remove("outputParameters"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseAWebhookSourceWithoutEventId() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-status-changed").remove("eventId"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseAPollIntervalBelowOneSecond() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-registered", "delivery").put("intervalMs", 500));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseAnUnknownDeliveryType() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "consumes", "0", "events",
                "ship-registered", "delivery").put("type", "kafka"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseWebhooksWithoutSecrets() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "consumes", "0", "webhooks",
                "verification").remove("secrets"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseACustomVerificationWithoutSignedContent() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "consumes", "0", "webhooks",
                "verification").remove("signedContent"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseACustomVerificationWithoutHeader() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "consumes", "0", "webhooks",
                "verification").remove("header"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldRefuseCustomFieldsOnAKnownPreset() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "consumes", "0", "webhooks",
                "verification").put("preset", "github"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldAcceptAKnownPresetWithSecretsOnly() throws Exception {
        List<Error> errors = errorsAfter(capability -> {
            ObjectNode verification = at(capability, "consumes", "0", "webhooks", "verification");
            verification.remove(List.of("header", "algorithm", "signedContent", "timestamp"));
            verification.put("preset", "stripe");
        });
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldAcceptTheDefaultPresetWithSecretsOnly() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "consumes", "0", "webhooks",
                "verification").remove(List.of("preset", "header", "algorithm", "signedContent",
                        "timestamp")));
        assertTrue(errors.isEmpty(), errors.toString());
    }

    @Test
    void schemaShouldRefuseAnEmitStepWithoutEvent() throws Exception {
        List<Error> errors = errorsAfter(capability -> ((ObjectNode) at(capability, "aggregates",
                "0", "flows", "record-departure").withArray("steps").get(1)).remove("event"));
        assertFalse(errors.isEmpty());
    }

    @Test
    void schemaShouldAcceptAnMcpAdapterThatOnlyServesEvents() throws Exception {
        // The fixture's MCP adapter has no tools: events alone are enough
        assertFalse(fixture().at("/capability/exposes/0").has("tools"));
        assertTrue(schema.validate(fixture()).isEmpty());
    }

    @Test
    void schemaShouldRefuseAnEventContractWithoutDescription() throws Exception {
        List<Error> errors = errorsAfter(capability -> at(capability, "aggregates", "0", "events",
                "ship-departed").remove("description"));
        assertFalse(errors.isEmpty());
    }
}
