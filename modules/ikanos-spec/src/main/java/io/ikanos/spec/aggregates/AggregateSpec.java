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
package io.ikanos.spec.aggregates;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;

import io.ikanos.spec.DefinitionsSpec;
import io.ikanos.spec.events.EventContractMapDeserializer;
import io.ikanos.spec.events.EventContractSpec;

/**
 * Aggregate Specification Element.
 *
 * <p>A domain aggregate grouping reusable flows. Adapters reference these flows via ref.</p>
 *
 * <p>Deserialization is discriminated by {@link AggregateSpecDeserializer}: entries with a
 * {@code from} field become {@link ImportedAggregateSpec}, all other entries become
 * {@link InlineAggregateSpec} (which is a no-op subclass of this type).</p>
 *
 * <p>Deserialization is discriminated by {@link AggregateSpecDeserializer}: entries with a
 * {@code from} field become {@link ImportedAggregateSpec}, all other entries become
 * {@link InlineAggregateSpec} (which is a no-op subclass of this type).</p>
 *
 * <h2>Thread safety</h2>
 * Each scalar field is held in an {@link AtomicReference} so that fluent builders and
 * Control-port runtime edits can replace values atomically while engine threads read them.
 * The {@code flows} map is stored as a synchronized {@link LinkedHashMap} to preserve
 * YAML insertion order (critical for step orchestration semantics). This satisfies SonarQube
 * rule {@code java:S3077}.
 */
@JsonDeserialize(using = AggregateSpecDeserializer.class)
public class AggregateSpec {

    private final AtomicReference<String> title = new AtomicReference<>();
    private final AtomicReference<String> namespace = new AtomicReference<>();

    /** Shared input parameter sets and schemas, visible to this namespace only (#910). */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private final AtomicReference<DefinitionsSpec> definitions = new AtomicReference<>();

    /** Event contracts published by this aggregate's flows (MCP Events, not run yet). */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = EventContractMapDeserializer.class)
    private final Map<String, EventContractSpec> events =
            Collections.synchronizedMap(new LinkedHashMap<>());

    @JsonDeserialize(using = AggregateFlowMapDeserializer.class)
    private final Map<String, AggregateFlowSpec> flows =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public String getTitle() {
        return title.get();
    }

    public void setTitle(String title) {
        this.title.set(title);
    }

    public String getNamespace() {
        return namespace.get();
    }

    public void setNamespace(String namespace) {
        this.namespace.set(namespace);
    }

    /**
     * @return the shared definitions of this namespace, or {@code null} when none are declared.
     *         Expanded at load time into the tools (or flows) that use them (#910).
     */
    public DefinitionsSpec getDefinitions() {
        return definitions.get();
    }

    public void setDefinitions(DefinitionsSpec definitions) {
        this.definitions.set(definitions);
    }

    /** @return the event contracts, keyed by name, in declaration order; empty when none */
    public Map<String, EventContractSpec> getEvents() {
        return events;
    }

    public void setEvents(Map<String, EventContractSpec> events) {
        if (events == null) return;
        synchronized (this.events) {
            this.events.clear();
            this.events.putAll(events);
        }
    }

    public Map<String, AggregateFlowSpec> getFlows() {
        return flows;
    }

    public void setFlows(Map<String, AggregateFlowSpec> flows) {
        if (flows == null) return;
        synchronized (this.flows) {
            this.flows.clear();
            this.flows.putAll(flows);
        }
    }
}
