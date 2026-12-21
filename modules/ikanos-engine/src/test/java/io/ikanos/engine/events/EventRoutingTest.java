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
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import org.junit.jupiter.api.Test;

import io.ikanos.durable.store.EventRecord;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.StepOutputMappingSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/** The direct route of an exposed event and what each of its subscribers receives (items 13, 14). */
class EventRoutingTest {

    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final long LIMIT = 10_000;

    private static EventEnvelope event(String json) {
        return new EventEnvelope("evt-1", "port.berth-assigned",
                Instant.parse("2026-12-21T08:00:00Z"), JSON.readTree(json),
                Map.of("traceparent", "00-0af7651916cd43dd8448eb211c80319c-b7ad6b7169203331-01"));
    }

    private static Map<String, EventPayloadParameterSpec> fields(String... namesAndTypes) {
        Map<String, EventPayloadParameterSpec> fields = new LinkedHashMap<>();
        for (int i = 0; i < namesAndTypes.length; i += 2) {
            fields.put(namesAndTypes[i], new EventPayloadParameterSpec(namesAndTypes[i + 1]));
        }
        return fields;
    }

    @Test
    void routeShouldPublishTheSourceEventUnderTheExposedName() {
        McpExposedEventSpec spec = new McpExposedEventSpec();
        spec.setSource("port.berth-assigned");
        spec.setWhen("data.berth != ''");
        DirectRoute route = new DirectRoute("shipyard-events.berth-assigned", spec, LIMIT);

        EventRecord published = route.route(event("{\"imo\":\"IMO1\",\"berth\":\"B7\"}"))
                .orElseThrow();

        assertEquals("shipyard-events.berth-assigned", published.name());
        assertEquals("evt-1", published.eventId());
        EventPayloads.Stored stored = EventPayloads.decode(published.data());
        assertEquals("B7", stored.data().path("berth").asString());
        assertTrue(stored.trace().containsKey("traceparent"));
    }

    @Test
    void routeShouldDropAnEventItsWhenRefusesOrOfAnotherSource() {
        McpExposedEventSpec spec = new McpExposedEventSpec();
        spec.setSource("port.berth-assigned");
        spec.setWhen("data.berth != ''");
        DirectRoute route = new DirectRoute("shipyard-events.berth-assigned", spec, LIMIT);

        assertEquals(Optional.empty(), route.route(event("{\"imo\":\"IMO1\",\"berth\":\"\"}")));
        assertEquals(Optional.empty(), route.route(new EventEnvelope("evt-2", "port.other",
                Instant.EPOCH, null, null)));
    }

    @Test
    void dataShouldApplyTheFilterToTheSubscriptionArguments() {
        McpExposedEventSpec spec = new McpExposedEventSpec();
        spec.setFilter("!has(args.berth) || data.berth == args.berth");
        SubscriberView view = new SubscriberView("berth-assigned", spec,
                fields("imo", "string", "berth", "string"), LIMIT);
        EventEnvelope event = event("{\"imo\":\"IMO1\",\"berth\":\"B7\",\"extra\":1}");

        assertEquals("{\"imo\":\"IMO1\",\"berth\":\"B7\"}",
                view.data(event, Map.of()).orElseThrow().toString());
        assertTrue(view.data(event, Map.of("berth", "B7")).isPresent());
        assertFalse(view.data(event, Map.of("berth", "B9")).isPresent());
    }

    @Test
    void dataShouldShapeTheEventWithItsMappings() {
        McpExposedEventSpec spec = new McpExposedEventSpec();
        spec.setMappings(List.of(new StepOutputMappingSpec("vessel", "$.data.imo"),
                new StepOutputMappingSpec("where.berth", "$.data.berth"),
                new StepOutputMappingSpec("id", "$.eventId")));
        Map<String, EventPayloadParameterSpec> fields = fields("vessel", "string", "id",
                "string");
        EventPayloadParameterSpec where = new EventPayloadParameterSpec("object");
        where.setProperties(fields("berth", "string"));
        fields.put("where", where);
        SubscriberView view = new SubscriberView("berth-assigned", spec, fields, LIMIT);

        ObjectNode data = view.data(event("{\"imo\":\"IMO1\",\"berth\":\"B7\"}"), Map.of())
                .orElseThrow();

        assertEquals("IMO1", data.path("vessel").asString());
        assertEquals("B7", data.path("where").path("berth").asString());
        assertEquals("evt-1", data.path("id").asString());
    }

    @Test
    void dataShouldRefuseMappedDataThatDoesNotMatchTheShapeNamingTheFieldOnly() {
        McpExposedEventSpec spec = new McpExposedEventSpec();
        spec.setMappings(List.of(new StepOutputMappingSpec("count", "$.data.berth")));
        SubscriberView view = new SubscriberView("berth-assigned", spec,
                fields("count", "integer"), LIMIT);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> view.data(event("{\"berth\":\"secret-B7\"}"), Map.of()));

        assertTrue(e.getMessage().contains("count"), e.getMessage());
        assertFalse(e.getMessage().contains("secret-B7"), e.getMessage());
    }

    private static McpExposedEventSpec enriched() {
        McpExposedEventSpec spec = new McpExposedEventSpec();
        spec.setSource("port.berth-assigned");
        spec.getSteps().put("ship", new io.ikanos.spec.util.OperationStepCallSpec("ship",
                "registry.get-ship", Map.of()));
        spec.setMappings(List.of(new StepOutputMappingSpec("vessel", "$.ship.vessel_name"),
                new StepOutputMappingSpec("berth", "$.data.berth")));
        return spec;
    }

    @Test
    void routeShouldRunItsStepsOverTheEnvelopeAndKeepTheirOutputsForTheMappings() {
        McpExposedEventSpec spec = enriched();
        Map<String, Object> seen = new java.util.HashMap<>();
        DirectRoute route = new DirectRoute("shipyard-events.berth-assigned", spec,
                (steps, parameters) -> {
                    seen.putAll(parameters);
                    ObjectNode outputs = JSON.createObjectNode();
                    outputs.putObject("ship").put("vessel_name", "Ever Given");
                    return outputs;
                }, LIMIT);

        EventRecord published = route.route(event("{\"imo\":\"IMO1\",\"berth\":\"B7\"}"))
                .orElseThrow();

        assertEquals(Map.of("imo", "IMO1", "berth", "B7"), seen.get("data"));
        EventEnvelope stored = EventEnvelope.of(new io.ikanos.durable.store.LoggedEvent(1,
                Instant.now(), published));
        ObjectNode data = new SubscriberView("berth-assigned", spec,
                fields("vessel", "string", "berth", "string"), LIMIT)
                .data(stored, Map.of()).orElseThrow();
        assertEquals("{\"vessel\":\"Ever Given\",\"berth\":\"B7\"}", data.toString());
    }

    @Test
    void routeShouldPublishNothingWhenAStepFailsAndNeedAnEnricherForSteps() {
        McpExposedEventSpec spec = enriched();
        DirectRoute route = new DirectRoute("shipyard-events.berth-assigned", spec,
                (steps, parameters) -> {
                    throw new IllegalArgumentException("upstream down");
                }, LIMIT);

        // Not the delivery's fault, whatever the step threw: answered 500, sent again
        assertThrows(DirectRoute.EnrichmentFailed.class,
                () -> route.route(event("{\"imo\":\"IMO1\",\"berth\":\"B7\"}")));
        assertThrows(IllegalArgumentException.class,
                () -> new DirectRoute("shipyard-events.berth-assigned", spec, LIMIT));
    }

    @Test
    void encodeShouldRoundTripTheDataAndTheTrace() {
        JsonNode data = JSON.readTree("{\"imo\":\"IMO1\"}");
        byte[] bytes = EventPayloads.encode(data, Map.of("traceparent", "00-a-b-01"));

        EventPayloads.Stored stored = EventPayloads.decode(bytes);

        assertEquals(data, stored.data());
        assertEquals(Map.of("traceparent", "00-a-b-01"), stored.trace());
        assertTrue(new String(bytes, StandardCharsets.UTF_8).startsWith("{\"data\""));
    }

    @Test
    void checkShouldCoerceValuesThatOnlyDifferInFormAndDropUndeclaredOnes() {
        ObjectNode checked = EventPayloads.check("event 'x'",
                fields("count", "integer", "ok", "boolean", "name", "string"),
                JSON.readTree("{\"count\":\"3\",\"ok\":\"true\",\"name\":7,\"other\":1}"));

        assertEquals("{\"count\":3,\"ok\":true,\"name\":\"7\"}", checked.toString());
    }

    @Test
    void checkShouldRefuseAMissingRequiredField() {
        EventPayloadParameterSpec imo = new EventPayloadParameterSpec("string");
        imo.setRequired(true);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> EventPayloads.check("event 'x'", Map.of("imo", imo),
                        JSON.readTree("{}")));

        assertTrue(e.getMessage().contains("'imo'"), e.getMessage());
    }

    @Test
    void checkShouldRefuseAnIntegerTextThatExpandsToTooManyDigits() {
        for (String text : List.of("1e10000000", "1e-10000000")) {
            assertThrows(IllegalArgumentException.class,
                    () -> EventPayloads.check("event 'x'", fields("count", "integer"),
                            JSON.readTree("{\"count\":\"" + text + "\"}")),
                    text);
        }
        ObjectNode checked = EventPayloads.check("event 'x'", fields("count", "integer"),
                JSON.readTree("{\"count\":\"1.5e3\"}"));
        assertEquals("{\"count\":1500}", checked.toString());
    }
}
