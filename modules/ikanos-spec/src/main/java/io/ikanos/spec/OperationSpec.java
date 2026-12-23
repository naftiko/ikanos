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
package io.ikanos.spec;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * Operation Specification Element.
 *
 * <h2>Thread safety</h2>
 * Each scalar field is held in an {@link AtomicReference}. The {@code inputParameters}
 * map is a synchronized {@link LinkedHashMap} wrapped in an {@link AtomicReference}.
 * The {@code outputParameters} list is a {@link CopyOnWriteArrayList}.
 * This satisfies SonarQube rule {@code java:S3077}.
 */
public class OperationSpec {

    @JsonIgnore
    private final AtomicReference<ResourceSpec> parentResource = new AtomicReference<>();

    private final AtomicReference<String> method = new AtomicReference<>();

    private final AtomicReference<String> name = new AtomicReference<>();

    private final AtomicReference<String> title = new AtomicReference<>();

    private final AtomicReference<String> description = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final CopyOnWriteArrayList<String> tags = new CopyOnWriteArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = InputParameterMapDeserializer.class)
    private final AtomicReference<Map<String, InputParameterSpec>> inputParameters =
            new AtomicReference<>(Collections.synchronizedMap(new LinkedHashMap<>()));

    private final AtomicReference<String> outputRawFormat = new AtomicReference<>();

    private final AtomicReference<String> outputSchema = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = OutputParameterListOrMapDeserializer.class)
    private final List<OutputParameterSpec> outputParameters = new CopyOnWriteArrayList<>();

    public OperationSpec() {
        this(null, null, null, null, null, null, null);
    }

    public OperationSpec(ResourceSpec parentResource, String method, String name, String title) {
        this(parentResource, method, name, title, null, null, null);
    }

    public OperationSpec(ResourceSpec parentResource, String method, String name, String title, String description, String outputRawFormat) {
        this(parentResource, method, name, title, description, outputRawFormat, null);
    }

    public OperationSpec(ResourceSpec parentResource, String method, String name, String title, String description, String outputRawFormat, String outputSchema) {
        this.parentResource.set(parentResource);
        this.method.set(method);
        this.name.set(name);
        this.title.set(title);
        this.description.set(description);
        this.outputRawFormat.set(outputRawFormat);
        this.outputSchema.set(outputSchema);
    }

    public ResourceSpec getParentResource() {
        return parentResource.get();
    }

    public void setParentResource(ResourceSpec parentResource) {
        this.parentResource.set(parentResource);
    }

    public String getMethod() {
        return method.get();
    }

    public void setMethod(String method) {
        this.method.set(method);
    }

    public String getName() {
        return name.get();
    }

    public void setName(String name) {
        this.name.set(name);
    }

    public String getTitle() {
        return title.get();
    }

    public void setTitle(String title) {
        this.title.set(title);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescription() {
        return description.get();
    }

    public void setDescription(String description) {
        this.description.set(description);
    }

    public List<String> getTags() { return tags; }
    public void setTags(List<String> tags) { this.tags.clear(); if (tags != null) this.tags.addAll(tags); }

    public List<InputParameterSpec> getInputParameters() {
        return List.copyOf(inputParameters.get().values());
    }

    public void setInputParameters(Map<String, InputParameterSpec> params) {
        Map<String, InputParameterSpec> snapshot = Collections.synchronizedMap(
                new LinkedHashMap<>(params != null ? params : Map.of()));
        inputParameters.set(snapshot);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getOutputRawFormat() {
        return outputRawFormat.get();
    }

    public void setOutputRawFormat(String outputRawFormat) {
        this.outputRawFormat.set(outputRawFormat);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getOutputSchema() {
        return outputSchema.get();
    }

    public void setOutputSchema(String outputSchema) {
        this.outputSchema.set(outputSchema);
    }

    public List<OutputParameterSpec> getOutputParameters() {
        return outputParameters;
    }

    @JsonDeserialize(using = OutputParameterListOrMapDeserializer.class)
    public void setOutputParameters(List<OutputParameterSpec> params) {
        outputParameters.clear();
        if (params != null) outputParameters.addAll(params);
    }

    /**
     * Whether the operation is mocked (#1543): it declares output parameters and every one is a
     * static value, none a JSONPath. A call to it sends no request: it answers those values.
     * An operation with no output parameters, or with at least one JSONPath, is called.
     *
     * @return {@code true} for a mocked operation
     */
    @JsonIgnore
    public boolean isMocked() {
        return !outputParameters.isEmpty()
                && outputParameters.stream().allMatch(OutputParameterSpec::isStatic);
    }
}