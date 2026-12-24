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

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

import io.ikanos.engine.util.Converter;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.util.StepOutputMappingSpec;
import io.ikanos.validation.EventExpressions;
import io.ikanos.validation.StepGuard;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.ObjectNode;

/**
 * What one subscriber of an exposed MCP event receives of an event (plan item 14): its
 * {@code filter}, a guard over the envelope and the subscription's arguments ({@code args}),
 * decides whether it receives it, and its {@code mappings}, JSONPath over the envelope, shape
 * the data it receives, checked against the event's {@code outputParameters}. Both run per
 * subscriber, and read nothing but the event and the arguments.
 */
public final class SubscriberView {

    private final String name;
    private final String filter;
    private final java.util.List<StepOutputMappingSpec> mappings;
    private final Map<String, EventPayloadParameterSpec> outputParameters;
    private final long evaluationLimit;

    /**
     * @param name the exposed event, for messages
     * @param outputParameters the shape subscribers receive: the contract's for an event with
     *        {@code ref}, the event's own for one with {@code source}
     */
    public SubscriberView(String name, McpExposedEventSpec spec,
            Map<String, EventPayloadParameterSpec> outputParameters, long evaluationLimit) {
        this.name = name;
        this.filter = spec.getFilter();
        this.mappings = spec.getMappings();
        this.outputParameters = outputParameters;
        this.evaluationLimit = evaluationLimit;
    }

    /**
     * The data a subscriber with {@code args} receives of {@code event}, or empty when its
     * filter drops the event.
     *
     * @throws IllegalArgumentException when the mapped data does not match the declared shape
     */
    public Optional<ObjectNode> data(EventEnvelope event, Map<String, Object> args) {
        if (filter != null) {
            Map<String, Object> roots = new HashMap<>(event.guardParameters());
            roots.put(EventExpressions.ARGS, args == null ? Map.of() : args);
            if (!StepGuard.holdsAs("The filter of event '" + name + "'", filter, roots,
                    evaluationLimit)) {
                return Optional.empty();
            }
        }
        JsonNode values = event.data();
        if (!mappings.isEmpty()) {
            JsonNode envelope = event.mappingRoot();
            ObjectNode mapped = JsonNodeFactory.instance.objectNode();
            for (StepOutputMappingSpec mapping : mappings) {
                JsonNode found = Converter.jsonPathFind(envelope, mapping.getValue().strip());
                if (found != null && !found.isMissingNode() && !found.isNull()) {
                    put(mapped, mapping.getTarget(), found);
                }
            }
            values = mapped;
        }
        return Optional.of(EventPayloads.check("event '" + name + "'", outputParameters,
                values));
    }

    /** Sets {@code value} at the dotted {@code target}, creating the objects on its way. */
    static void put(ObjectNode into, String target, JsonNode value) {
        String[] parts = target.split("\\.");
        ObjectNode node = into;
        for (int i = 0; i < parts.length - 1; i++) {
            JsonNode child = node.get(parts[i]);
            node = child instanceof ObjectNode object ? object : node.putObject(parts[i]);
        }
        node.set(parts[parts.length - 1], value);
    }
}
