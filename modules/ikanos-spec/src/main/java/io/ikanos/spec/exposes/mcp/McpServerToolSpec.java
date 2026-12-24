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
package io.ikanos.spec.exposes.mcp;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;

import io.ikanos.spec.InputParameterMapDeserializer;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterListOrMapDeserializer;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.ServerCallSpec;
import io.ikanos.spec.util.OperationStepMapDeserializer;
import io.ikanos.spec.util.OperationStepListSerializer;
import io.ikanos.spec.util.OperationStepSpec;
import io.ikanos.spec.util.StepOutputMappingSpec;
import io.ikanos.spec.util.StepOrder;

/**
 * MCP Tool Specification Element.
 *
 * <p>Defines an MCP tool that maps to consumed HTTP operations.
 * Supports both simple call mode (call + with) and full orchestration (steps + mappings).
 * A tool that declares none of {@code call}, {@code steps}, {@code ref} or mock output parameters
 * calls the consumed operation named like the tool: the engine sets its {@code call} at load
 * time (#988).</p>
 *
 * <h2>Thread safety</h2>
 * Each scalar field is held in an {@link AtomicReference}; the {@code with} parameter map is
 * stored as an immutable snapshot. {@code steps} is a synchronized {@link LinkedHashMap}
 * preserving YAML order. {@code mappings} and {@code outputParameters} use
 * {@link CopyOnWriteArrayList}. This satisfies SonarQube rule {@code java:S3077}.
 */
public class McpServerToolSpec {

    private final AtomicReference<String> name = new AtomicReference<>();
    private final AtomicReference<String> title = new AtomicReference<>();
    private final AtomicReference<String> description = new AtomicReference<>();
    private final AtomicReference<String> ref = new AtomicReference<>();
    private final AtomicReference<String> schedule = new AtomicReference<>();
    private final AtomicReference<String> scheduleAction = new AtomicReference<>();
    private final AtomicReference<ServerCallSpec> call = new AtomicReference<>();
    private final AtomicReference<Map<String, Object>> with = new AtomicReference<>();
    private final AtomicReference<McpToolHintsSpec> hints = new AtomicReference<>();
    private final AtomicReference<McpToolUiSpec> ui = new AtomicReference<>();
    private final AtomicReference<McpToolDownloadSpec> download = new AtomicReference<>();
    private final AtomicReference<AuthorizationSpec> authorization = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = InputParameterMapDeserializer.class)
    private final AtomicReference<Map<String, InputParameterSpec>> inputParameters =
            new AtomicReference<>(Collections.synchronizedMap(new LinkedHashMap<>()));

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = OperationStepMapDeserializer.class)
    @JsonSerialize(using = OperationStepListSerializer.class)
    private final Map<String, OperationStepSpec> steps = StepOrder.newSteps();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final java.util.List<StepOutputMappingSpec> mappings = new CopyOnWriteArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final CopyOnWriteArrayList<OutputParameterSpec> outputParameters = new CopyOnWriteArrayList<>();

    /** Whether {@code outputParameters} was written as a map rather than an array. */
    private final AtomicBoolean outputParametersKeyed = new AtomicBoolean();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final CopyOnWriteArrayList<String> tags = new CopyOnWriteArrayList<>();

    /** The declared content blocks of the tool's result (#1214), in order; empty for the default. */
    private final CopyOnWriteArrayList<McpToolContentSpec> content = new CopyOnWriteArrayList<>();

    /** Names of the input parameter sets of the namespace's {@code definitions} (#910). */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final CopyOnWriteArrayList<String> inputParameterSets = new CopyOnWriteArrayList<>();

    public McpServerToolSpec() { this(null, null, null); }

    public McpServerToolSpec(String name, String title, String description) {
        this.name.set(name);
        this.title.set(title);
        this.description.set(description);
    }

    public String getName() { return name.get(); }
    public void setName(String name) { this.name.set(name); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getTitle() { return title.get(); }
    public void setTitle(String title) { this.title.set(title); }

    public String getDescription() { return description.get(); }
    public void setDescription(String description) { this.description.set(description); }

    public List<String> getTags() { return tags; }
    public void setTags(List<String> tags) { this.tags.clear(); if (tags != null) this.tags.addAll(tags); }

    /**
     * @return the names of the input parameter sets this unit uses, applied in order before its
     *         own {@code inputParameters}. Empty once the definitions are expanded (#910).
     */
    public List<String> getInputParameterSets() { return inputParameterSets; }
    public void setInputParameterSets(List<String> sets) {
        this.inputParameterSets.clear();
        if (sets != null) this.inputParameterSets.addAll(sets);
    }

    public List<InputParameterSpec> getInputParameters() {
        return List.copyOf(inputParameters.get().values());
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

    public java.util.List<StepOutputMappingSpec> getMappings() { return mappings; }
    @JsonIgnore
    public List<OutputParameterSpec> getOutputParameters() {
        return outputParameters;
    }

    /**
     * The output parameters in the form they were written: a map keyed by name for the map form,
     * otherwise the array. An import deep-copies the tool through YAML, and the form tells a mock
     * tool apart from one whose call is inferred ({@link #hasMockOutputParameters()}), so the copy
     * must keep it.
     *
     * @return the map or the list to write as {@code outputParameters}
     */
    @JsonProperty("outputParameters")
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    Object getOutputParametersAsWritten() {
        if (!outputParametersKeyed.get()) {
            return outputParameters;
        }
        Map<String, OutputParameterSpec> keyed = new LinkedHashMap<>();
        for (OutputParameterSpec param : outputParameters) {
            if (param.getName() == null || keyed.putIfAbsent(param.getName(), param) != null) {
                return outputParameters;
            }
        }
        return keyed;
    }

    @JsonProperty("outputParameters")
    @JsonDeserialize(using = io.ikanos.spec.OutputParameterListOrMapDeserializer.class)
    public void setOutputParameters(List<OutputParameterSpec> params) {
        outputParameters.clear();
        if (params != null) outputParameters.addAll(params);
        outputParametersKeyed.set(params instanceof OutputParameterListOrMapDeserializer.KeyedList);
    }

    /**
     * Whether the output parameters were written as a map keyed by name (the schema's mock form)
     * rather than as an array. Code that replaces them, such as the expansion of shared
     * definitions, passes a {@link OutputParameterListOrMapDeserializer.KeyedList} to
     * {@link #setOutputParameters(List)} when this is {@code true}, so the tool keeps its form.
     *
     * @return {@code true} for the map form
     */
    @JsonIgnore
    public boolean isOutputParametersKeyed() {
        return outputParametersKeyed.get();
    }

    /**
     * Whether the tool declares mock output parameters, with neither {@code call} nor
     * {@code steps}: {@code outputParameters} written as a non-empty map (the schema's mock
     * form), or as a non-empty array whose every entry is a static {@code value} without a
     * {@code mapping} (the array form the engine has always run as a mock). Mapped output
     * parameters, which shape the result of a call, are written as an array with mappings.
     *
     * @return {@code true} for a mock tool
     */
    public boolean hasMockOutputParameters() {
        if (outputParameters.isEmpty() || getCall() != null || !steps.isEmpty()) {
            return false;
        }
        return outputParametersKeyed.get() || outputParameters.stream()
                .allMatch(param -> param.getValue() != null && param.getMapping() == null);
    }

    /**
     * @return the content blocks declared for the tool's result (#1214), in order: text, image,
     *         audio or embedded resource, each rendered against the tool's arguments and output.
     *         Empty when the tool returns its default result (its output as text, or its binary
     *         block).
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<McpToolContentSpec> getContent() { return content; }
    public void setContent(List<McpToolContentSpec> content) {
        this.content.clear();
        if (content != null) this.content.addAll(content);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public McpToolHintsSpec getHints() { return hints.get(); }
    public void setHints(McpToolHintsSpec hints) { this.hints.set(hints); }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public McpToolUiSpec getUi() { return ui.get(); }
    public void setUi(McpToolUiSpec ui) { this.ui.set(ui); }

    /**
     * @return the output properties that describe a file the consumed API serves (experimental
     *         MCP files extension), or {@code null}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public McpToolDownloadSpec getDownload() { return download.get(); }
    public void setDownload(McpToolDownloadSpec download) { this.download.set(download); }

    /**
     * @return the scopes or claims a call must carry ({@code authorization}), or {@code null} when
     *         this level declares none.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public AuthorizationSpec getAuthorization() {
        return authorization.get();
    }

    public void setAuthorization(AuthorizationSpec authorization) {
        this.authorization.set(authorization);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getRef() { return ref.get(); }
    public void setRef(String ref) { this.ref.set(ref); }

    /**
     * @return the schedulable aggregate flow this tool creates schedules on
     *         ({@code namespace.flow}), or {@code null} for a tool that runs something
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getSchedule() { return schedule.get(); }
    public void setSchedule(String schedule) { this.schedule.set(schedule); }

    /**
     * @return {@code list} or {@code cancel} for the tool the engine generates from the
     *         adapter's {@code schedules}, {@code null} for a declared tool. Never read from, nor
     *         written to, a capability document.
     */
    @JsonIgnore
    public String getScheduleAction() { return scheduleAction.get(); }
    @JsonIgnore
    public void setScheduleAction(String action) { this.scheduleAction.set(action); }
}
