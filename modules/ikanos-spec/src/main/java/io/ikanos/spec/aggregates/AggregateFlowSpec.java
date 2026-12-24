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
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.events.FlowTriggerSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.util.OperationStepMapDeserializer;
import io.ikanos.spec.util.OperationStepListSerializer;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.util.StepOutputMappingSpec;
import io.ikanos.spec.util.StepOrder;

/**
 * Aggregate Flow Specification Element.
 * 
 * <p>A reusable callable flow within an aggregate. Adapter units reference it via
 * {@code ref: aggregate-namespace.flow-name}.</p>
 *
 * <h2>Thread safety</h2>
 * Each scalar field is held in an {@link AtomicReference}; the {@code with} parameter map is
 * stored as an immutable snapshot. {@code steps} is a synchronized {@link LinkedHashMap}
 * preserving YAML order. List fields use {@link CopyOnWriteArrayList}. {@code inputParameters}
 * is a synchronized {@link LinkedHashMap} in an {@link AtomicReference}. This satisfies
 * SonarQube rule {@code java:S3077}.
 */
public class AggregateFlowSpec {

    private final AtomicReference<String> name = new AtomicReference<>();
    private final AtomicReference<String> description = new AtomicReference<>();
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final CopyOnWriteArrayList<String> tags = new CopyOnWriteArrayList<>();

    /** Names of the input parameter sets of the namespace's {@code definitions} (#910). */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final CopyOnWriteArrayList<String> inputParameterSets = new CopyOnWriteArrayList<>();
    private final AtomicReference<SemanticsSpec> semantics = new AtomicReference<>();

    /** The events that start the flow ({@code on:}), MCP Events, not run yet. */
    private final AtomicReference<FlowTriggerSpec> on = new AtomicReference<>();

    /** What lets agents create schedules on the flow ({@code schedulable:}). */
    private final AtomicReference<io.ikanos.spec.events.SchedulableSpec> schedulable =
            new AtomicReference<>();

    /** Out-of-band uploads of the flow's file inputs through presigned URLs (experimental). */
    private final AtomicReference<FlowUploadSpec> upload = new AtomicReference<>();
    private final AtomicReference<ServerCallSpec> call = new AtomicReference<>();
    private final AtomicReference<Map<String, Object>> with = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = io.ikanos.spec.InputParameterMapDeserializer.class)
    private final AtomicReference<Map<String, InputParameterSpec>> inputParameters =
            new AtomicReference<>(Collections.synchronizedMap(new LinkedHashMap<>()));

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = OperationStepMapDeserializer.class)
    @JsonSerialize(using = OperationStepListSerializer.class)
    private final Map<String, OperationStepSpec> steps = StepOrder.newSteps();

    private final CopyOnWriteArrayList<StepOutputMappingSpec> mappings = new CopyOnWriteArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final CopyOnWriteArrayList<OutputParameterSpec> outputParameters = new CopyOnWriteArrayList<>();

    public AggregateFlowSpec() {}

    public String getName() { return name.get(); }
    public void setName(String name) { this.name.set(name); }

    public String getDescription() { return description.get(); }
    public void setDescription(String description) { this.description.set(description); }

    public List<String> getTags() { return tags; }
    public void setTags(List<String> tags) { this.tags.clear(); if (tags != null) this.tags.addAll(tags); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public SemanticsSpec getSemantics() { return semantics.get(); }
    public void setSemantics(SemanticsSpec semantics) { this.semantics.set(semantics); }

    /** @return the events that start the flow ({@code on:}), or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public FlowTriggerSpec getOn() { return on.get(); }
    public void setOn(FlowTriggerSpec on) { this.on.set(on); }

    /** @return what lets agents create schedules on the flow ({@code schedulable:}), or null */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public io.ikanos.spec.events.SchedulableSpec getSchedulable() { return schedulable.get(); }
    public void setSchedulable(io.ikanos.spec.events.SchedulableSpec schedulable) {
        this.schedulable.set(schedulable);
    }

    /**
     * @return how the flow's file inputs are uploaded out of band, through an upstream that issues
     *         presigned URLs, or {@code null} when they are only taken inline (experimental)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public FlowUploadSpec getUpload() { return upload.get(); }
    public void setUpload(FlowUploadSpec upload) { this.upload.set(upload); }

    /**
     * @return the names of the input parameter sets this unit uses, applied in order before its
     *         own {@code inputParameters}. Empty once the definitions are expanded (#910).
     */
    public List<String> getInputParameterSets() { return inputParameterSets; }
    public void setInputParameterSets(List<String> sets) {
        this.inputParameterSets.clear();
        if (sets != null) this.inputParameterSets.addAll(sets);
    }

    public Map<String, InputParameterSpec> getInputParameters() {
        return inputParameters.get();
    }

    public void setInputParameters(Map<String, InputParameterSpec> params) {
        Map<String, InputParameterSpec> snapshot = Collections.synchronizedMap(
                new LinkedHashMap<>(params != null ? params : Map.of()));
        InputParameterSpec.applyMcpToolInputDefaults(snapshot.values());
        inputParameters.set(snapshot);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ServerCallSpec getCall() { return call.get(); }
    public void setCall(ServerCallSpec call) { this.call.set(call); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Map<String, Object> getWith() { return with.get(); }
    public void setWith(Map<String, Object> with) { this.with.set(with != null ? Map.copyOf(with) : null); }

    public Map<String, OperationStepSpec> getSteps() { return steps; }
    public void setSteps(Map<String, OperationStepSpec> steps) {
        if (steps == null) return;
        StepOrder.requireOrdered(steps);
        synchronized (this.steps) { this.steps.clear(); this.steps.putAll(steps); }
    }

    public CopyOnWriteArrayList<StepOutputMappingSpec> getMappings() { return mappings; }
    public List<OutputParameterSpec> getOutputParameters() {
        return outputParameters;
    }

    @JsonDeserialize(using = io.ikanos.spec.OutputParameterListOrMapDeserializer.class)
    public void setOutputParameters(List<OutputParameterSpec> params) {
        outputParameters.clear();
        if (params != null) outputParameters.addAll(params);
    }
}
