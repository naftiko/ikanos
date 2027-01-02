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

import java.util.List;

import org.junit.jupiter.api.Test;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/** The AsyncAPI document of a capability's exposed events (plan item 27). */
class AsyncApiExportTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    private static IkanosSpec spec(String durability) {
        return IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                info:
                  title: Voyages
                  description: Voyages of the fleet
                capability:
                  aggregates:
                    - title: Voyages
                      namespace: voyages
                      events:
                        ship-departed:
                          description: A ship left its berth
                          kind: translated
                          version: "2.1"
                          outputParameters:
                            imo: { type: string, required: true }
                  exposes:
                    - type: mcp
                      namespace: shipyard
                      address: localhost
                      port: 3001
                      events:
                        departures:
                          ref: voyages.ship-departed
                          inputParameters:
                            imo: { type: string, description: Only this ship }
                          scopes: ["ships:read"]
                    - type: control
                      port: 9090
                %s
                """.formatted(IKANOS, durability), IkanosSpec.class);
    }

    @Test
    void buildShouldDescribeEachExposedEventAsAChannelMessageAndSendOperation() {
        ObjectNode document = AsyncApiExport.build(spec(""), null);

        assertEquals("3.1.0", document.path("asyncapi").asString());
        JsonNode channel = document.path("channels").path("shipyard.departures");
        assertEquals("shipyard.departures", channel.path("address").asString());
        assertEquals("string", channel.path("bindings").path("mcp").path("arguments")
                .path("properties").path("imo").path("type").asString(), channel.toString());
        assertEquals(List.of("ships:read"), channel.path("bindings").path("mcp").path("scopes")
                .valueStream().map(JsonNode::asString).toList());
        JsonNode operation = document.path("operations").path("shipyard.departures");
        assertEquals("send", operation.path("action").asString());
        assertEquals("#/channels/shipyard.departures", operation.path("channel").path("$ref")
                .asString());
        JsonNode message = document.path("components").path("messages")
                .path("shipyard.departures");
        assertEquals(List.of("imo"), message.path("payload").path("required").valueStream()
                .map(JsonNode::asString).toList());
        assertEquals("A ship left its berth", message.path("summary").asString());
        JsonNode server = document.path("servers").path("shipyard");
        assertEquals("localhost:3001", server.path("host").asString());
        assertEquals("io.modelcontextprotocol/events", server.path("bindings").path("mcp")
                .path("extension").asString());
    }

    @Test
    void buildShouldCarryTheContractKindAndVersionInItsExtension() {
        JsonNode contract = AsyncApiExport.build(spec(""), null).path("components")
                .path("messages").path("shipyard.departures").path("x-ikanos-contract");

        assertEquals("voyages.ship-departed", contract.path("ref").asString());
        assertEquals("translated", contract.path("kind").asString());
        assertEquals("2.1", contract.path("version").asString());
    }

    @Test
    void buildShouldOfferWebhooksOnlyOnADurableStore() {
        JsonNode inMemory = AsyncApiExport.build(spec(""), null).path("operations")
                .path("shipyard.departures").path("bindings").path("mcp").path("deliveryModes");
        JsonNode durable = AsyncApiExport.build(spec("""
                      durability:
                        mode: local
                """), null).path("operations").path("shipyard.departures").path("bindings")
                .path("mcp").path("deliveryModes");

        assertEquals(List.of("poll", "push"), inMemory.valueStream().map(JsonNode::asString)
                .toList());
        assertTrue(durable.toString().contains("webhook"), durable.toString());
    }

    @Test
    void buildShouldRefuseAnAdapterThatExposesNoEvents() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> AsyncApiExport.build(spec(""), "other"));

        assertFalse(e.getMessage().isBlank());
    }

    @Test
    void unresolvedShouldWarnOfAnImportedContractAndBuildShouldLeaveItsKindOut() {
        IkanosSpec spec = IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                info:
                  title: Voyages
                  description: Voyages of the fleet
                capability:
                  exposes:
                    - type: mcp
                      namespace: shipyard
                      port: 3001
                      events:
                        departures:
                          ref: imported.ship-departed
                """.formatted(IKANOS), IkanosSpec.class);

        List<String> warnings = AsyncApiExport.unresolved(spec, null);
        JsonNode contract = AsyncApiExport.build(spec, null).path("components").path("messages")
                .path("shipyard.departures").path("x-ikanos-contract");

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("imported.ship-departed"), warnings.toString());
        assertEquals("imported.ship-departed", contract.path("ref").asString());
        assertTrue(contract.path("kind").isMissingNode(), contract.toString());
        assertTrue(contract.path("version").isMissingNode(), contract.toString());
        assertTrue(AsyncApiExport.unresolved(spec(""), null).isEmpty());
    }

    @Test
    void buildShouldKeepTheExposedEventsOwnVersionWhenItsContractIsImported() {
        IkanosSpec spec = IkanosMappers.yaml().readValue("""
                ikanos: "%s"
                info:
                  title: Voyages
                  description: Voyages of the fleet
                capability:
                  exposes:
                    - type: mcp
                      namespace: shipyard
                      port: 3001
                      events:
                        departures:
                          ref: imported.ship-departed
                          version: "3.0"
                """.formatted(IKANOS), IkanosSpec.class);

        JsonNode contract = AsyncApiExport.build(spec, null).path("components").path("messages")
                .path("shipyard.departures").path("x-ikanos-contract");

        assertEquals("3.0", contract.path("version").asString(), contract.toString());
        assertTrue(contract.path("kind").isMissingNode(), contract.toString());
    }
}
