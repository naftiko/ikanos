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

import java.util.List;
import java.util.Map;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.openapi.OasImportWriter;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Writes an adapter imported by {@link AsyncImportConverter} in the shape required by
 * {@code ikanos-schema.json}: a {@code kafka} adapter, or an {@code http} adapter (written by
 * {@link OasImportWriter}) with WebSocket {@code stream} sources, each with its {@code events}.
 *
 * <p>Alone, it is a standalone consumes document, as {@code ikanos import openapi} writes. With a
 * scaffold, it is a capability document around the adapter:</p>
 * <ul>
 *   <li>an aggregate with one {@code translated} event contract per source, typed by the
 *       source's payload fields, and one flow per source that restates its events as the
 *       contract's ({@code on: event}, an {@code emit} step);</li>
 *   <li>an MCP adapter that serves one event type per source: the contract ({@code ref}) with
 *       the aggregate, else the source itself ({@code source}).</li>
 * </ul>
 * <p>A source without typed payload fields gets neither, since a contract and a served event
 * type both need one: each one left out is reported.</p>
 */
public class AsyncImportWriter {

    /** The port of the scaffolded MCP adapter. */
    static final int MCP_PORT = 3000;

    private static final ObjectMapper JSON = IkanosMappers.json();

    /**
     * The scaffolds of a capability document.
     *
     * @param aggregate whether to write an aggregate with a contract and a flow per source
     * @param exposeMcp whether to write an MCP adapter that serves an event type per source
     */
    public record Scaffold(boolean aggregate, boolean exposeMcp) {

        /** Whether the document is a capability rather than a standalone consumes document. */
        public boolean any() {
            return aggregate || exposeMcp;
        }
    }

    /**
     * Build the standalone consumes document of an imported adapter.
     *
     * @param client the adapter produced by {@link AsyncImportConverter}
     * @return a document with the schema version and a single {@code consumes} entry
     */
    public ObjectNode toDocument(ClientSpec client) {
        ObjectNode document = JSON.createObjectNode();
        document.put("ikanos", VersionHelper.getSchemaVersion());
        document.putArray("consumes").add(adapterNode(client));
        return document;
    }

    /**
     * Build the capability document of an imported adapter with its scaffolds.
     *
     * @param client the adapter produced by {@link AsyncImportConverter}
     * @param title the capability's title
     * @param description the capability's description
     * @param scaffold what to write around the adapter
     * @param warnings gets one message per source left out of a scaffold
     */
    public ObjectNode toCapability(ClientSpec client, String title, String description,
            Scaffold scaffold, List<String> warnings) {
        ObjectNode document = JSON.createObjectNode();
        document.put("ikanos", VersionHelper.getSchemaVersion());
        ObjectNode info = document.putObject("info");
        info.put("title", title);
        info.put("description", description);
        ObjectNode capability = document.putObject("capability");
        capability.putArray("consumes").add(adapterNode(client));

        String namespace = client.getNamespace();
        Map<String, EventSourceSpec> sources = events(client);
        String aggregateNamespace = namespace + "-domain";
        if (scaffold.aggregate()) {
            ObjectNode aggregate = JSON.createObjectNode();
            aggregate.put("title", title);
            aggregate.put("namespace", aggregateNamespace);
            ObjectNode contracts = aggregate.putObject("events");
            ObjectNode flows = aggregate.putObject("flows");
            for (Map.Entry<String, EventSourceSpec> entry : sources.entrySet()) {
                EventSourceSpec source = entry.getValue();
                if (!typed(source)) {
                    warnings.add("event source '" + entry.getKey() + "' has no typed payload"
                            + " fields, so it has no contract in aggregate '" + aggregateNamespace
                            + "'");
                    continue;
                }
                contracts.set(entry.getKey(), contractNode(source, namespace, entry.getKey()));
                flows.set("translate-" + entry.getKey(),
                        flowNode(source, namespace, aggregateNamespace, entry.getKey()));
            }
            if (!flows.isEmpty()) {
                capability.putArray("aggregates").add(aggregate);
            }
        }
        if (scaffold.exposeMcp()) {
            boolean viaContracts = capability.has("aggregates");
            ObjectNode served = JSON.createObjectNode();
            for (Map.Entry<String, EventSourceSpec> entry : sources.entrySet()) {
                EventSourceSpec source = entry.getValue();
                if (!typed(source)) {
                    if (!scaffold.aggregate()) {
                        warnings.add("event source '" + entry.getKey() + "' has no typed"
                                + " payload fields, so the MCP adapter does not serve it");
                    }
                    continue;
                }
                ObjectNode event = JSON.createObjectNode();
                if (viaContracts) {
                    event.put("ref", aggregateNamespace + "." + entry.getKey());
                } else {
                    event.put("source", namespace + "." + entry.getKey());
                    putIfPresent(event, "description", source.getDescription());
                    event.set("outputParameters", fieldsNode(source.getOutputParameters()));
                }
                served.set(entry.getKey(), event);
            }
            if (!served.isEmpty()) {
                ObjectNode mcp = JSON.createObjectNode();
                mcp.put("type", "mcp");
                mcp.put("namespace", namespace + "-mcp");
                mcp.put("address", "localhost");
                mcp.put("port", MCP_PORT);
                mcp.set("events", served);
                capability.putArray("exposes").add(mcp);
            }
        }
        return document;
    }

    /** The adapter, in the shape of the schema. */
    public ObjectNode adapterNode(ClientSpec client) {
        ObjectNode adapter;
        if (client instanceof HttpClientSpec http) {
            adapter = new OasImportWriter().adapterNode(http);
        } else if (client instanceof KafkaClientSpec kafka) {
            adapter = JSON.createObjectNode();
            adapter.put("type", "kafka");
            adapter.put("namespace", kafka.getNamespace());
            putIfPresent(adapter, "description", kafka.getDescription());
            adapter.put("bootstrapServers", kafka.getBootstrapServers());
            if (Boolean.TRUE.equals(kafka.getTls())) {
                adapter.put("tls", true);
            }
        } else {
            throw new IllegalArgumentException("An AsyncAPI import gives a kafka or an http"
                    + " adapter, not " + client.getType());
        }
        ObjectNode events = adapter.putObject("events");
        for (Map.Entry<String, EventSourceSpec> entry : events(client).entrySet()) {
            events.set(entry.getKey(), JSON.valueToTree(entry.getValue()));
        }
        return adapter;
    }

    private static Map<String, EventSourceSpec> events(ClientSpec client) {
        if (client instanceof HttpClientSpec http) {
            return http.getEvents();
        }
        return ((KafkaClientSpec) client).getEvents();
    }

    private static boolean typed(EventSourceSpec source) {
        return source.getOutputParameters() != null && !source.getOutputParameters().isEmpty();
    }

    private static ObjectNode contractNode(EventSourceSpec source, String namespace,
            String name) {
        ObjectNode contract = JSON.createObjectNode();
        contract.put("description", source.getDescription() != null ? source.getDescription()
                : "Event " + namespace + "." + name + ", restated");
        contract.put("kind", "translated");
        contract.set("outputParameters", fieldsNode(source.getOutputParameters()));
        return contract;
    }

    /** The flow that restates the events of a source as its contract's. */
    private static ObjectNode flowNode(EventSourceSpec source, String namespace,
            String aggregateNamespace, String name) {
        ObjectNode flow = JSON.createObjectNode();
        flow.put("description", "Restates each " + namespace + "." + name + " event as "
                + aggregateNamespace + "." + name);
        ObjectNode on = flow.putObject("on");
        on.put("event", namespace + "." + name);
        ObjectNode bindings = on.putObject("with");
        ObjectNode inputs = flow.putObject("inputParameters");
        ObjectNode payload = JSON.createObjectNode();
        for (Map.Entry<String, EventPayloadParameterSpec> field
                : source.getOutputParameters().entrySet()) {
            bindings.put(field.getKey(), "$.data." + field.getKey());
            ObjectNode input = inputs.putObject(field.getKey());
            input.put("type", field.getValue().getType());
            input.put("description", field.getValue().getDescription() != null
                    ? field.getValue().getDescription()
                    : "The event's " + field.getKey());
            if (Boolean.TRUE.equals(field.getValue().getRequired())) {
                input.put("required", true);
            }
            payload.put(field.getKey(), "{{" + field.getKey() + "}}");
        }
        ArrayNode steps = flow.putArray("steps");
        ObjectNode emit = steps.addObject();
        emit.put("name", "publish");
        emit.put("type", "emit");
        emit.put("event", aggregateNamespace + "." + name);
        emit.set("with", payload);
        return flow;
    }

    /** Payload fields without their {@code mapping}, as a contract or a served event types them. */
    static ObjectNode fieldsNode(Map<String, EventPayloadParameterSpec> fields) {
        ObjectNode node = JSON.createObjectNode();
        for (Map.Entry<String, EventPayloadParameterSpec> field : fields.entrySet()) {
            JsonNode value = JSON.valueToTree(field.getValue());
            if (value instanceof ObjectNode object) {
                object.remove("mapping");
            }
            node.set(field.getKey(), value);
        }
        return node;
    }

    private static void putIfPresent(ObjectNode node, String name, String value) {
        if (value != null && !value.isBlank()) {
            node.put(name, value);
        }
    }
}
