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

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

import io.ikanos.spec.InputParameterMapDeserializer;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.util.OperationStepListSerializer;
import io.ikanos.spec.util.OperationStepMapDeserializer;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.util.StepOrder;
import io.ikanos.spec.util.StepOutputMappingSpec;

/**
 * An event type an exposed MCP adapter serves through the MCP Events extension
 * ({@code exposes[].events.<name>}). With {@code ref} it projects an aggregate contract; with
 * {@code source} it serves a consumed event source directly, with its own
 * {@code outputParameters}, an optional guard ({@code when}) and enrichment {@code steps}.
 *
 * <p>The engine serves it through {@code events/list}, {@code events/poll} and
 * {@code events/stream} in every durability mode, and through webhook subscriptions
 * ({@code events/subscribe}) on a durable store ({@code local} and {@code distributed}).</p>
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class McpExposedEventSpec {

    private volatile String name;
    private volatile String ref;
    private volatile String source;
    private volatile String description;
    private volatile String version;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = InputParameterMapDeserializer.class)
    private volatile Map<String, InputParameterSpec> inputParameters =
            Collections.synchronizedMap(new LinkedHashMap<>());

    private volatile String filter;
    private volatile List<StepOutputMappingSpec> mappings;
    private volatile List<String> scopes;
    private volatile Map<String, EventPayloadParameterSpec> outputParameters;
    private volatile String when;

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = OperationStepMapDeserializer.class)
    @JsonSerialize(using = OperationStepListSerializer.class)
    private final Map<String, OperationStepSpec> steps = StepOrder.newSteps();

    /** @return the exposed event name, the key of the {@code events} map */
    @JsonIgnore
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    /** @return the aggregate contract served, as {@code namespace.contract}, or {@code null} */
    public String getRef() { return ref; }
    public void setRef(String ref) { this.ref = ref; }

    /** @return the consumed event source served, as {@code namespace.source}, or {@code null} */
    public String getSource() { return source; }
    public void setSource(String source) { this.source = source; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    /** @return the subscription arguments, read by {@code filter} as {@code args} */
    public Map<String, InputParameterSpec> getInputParameters() { return inputParameters; }
    public void setInputParameters(Map<String, InputParameterSpec> params) {
        Map<String, InputParameterSpec> snapshot = Collections.synchronizedMap(
                new LinkedHashMap<>(params != null ? params : Map.of()));
        InputParameterSpec.applyMcpToolInputDefaults(snapshot.values());
        this.inputParameters = snapshot;
    }

    /** @return the guard per event and subscriber, or {@code null} */
    public String getFilter() { return filter; }
    public void setFilter(String filter) { this.filter = filter; }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<StepOutputMappingSpec> getMappings() { return mappings != null ? mappings : List.of(); }
    public void setMappings(List<StepOutputMappingSpec> mappings) {
        this.mappings = mappings != null ? List.copyOf(mappings) : null;
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> getScopes() { return scopes != null ? scopes : List.of(); }
    public void setScopes(List<String> scopes) {
        this.scopes = scopes != null ? List.copyOf(scopes) : null;
    }

    /** @return the payload fields of a direct route; empty with {@code ref} */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, EventPayloadParameterSpec> getOutputParameters() {
        return outputParameters != null ? outputParameters : Map.of();
    }
    public void setOutputParameters(Map<String, EventPayloadParameterSpec> outputParameters) {
        this.outputParameters = outputParameters == null ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(outputParameters));
    }

    /** @return the guard per event of a direct route, before the fan-out, or {@code null} */
    public String getWhen() { return when; }
    public void setWhen(String when) { this.when = when; }

    /** @return the enrichment steps of a direct route, in order; empty when none */
    public Map<String, OperationStepSpec> getSteps() { return steps; }
    public void setSteps(Map<String, OperationStepSpec> steps) {
        if (steps == null) return;
        StepOrder.requireOrdered(steps);
        synchronized (this.steps) { this.steps.clear(); this.steps.putAll(steps); }
    }

    /**
     * The version of the contract (plan item 26), such as {@code 1.2}: never sent with the events;
     * {@code ikanos validate --baseline} reads its major part to tell an announced breaking
     * change from an accidental one.
     */
    public String getVersion() {
        return version;
    }

    public void setVersion(String version) {
        this.version = version;
    }
}
