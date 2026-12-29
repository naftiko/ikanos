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
package io.ikanos.spec.exposes.rest;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;

import io.ikanos.spec.OutputParameterListOrMapDeserializer;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.StepOutputMappingSpec;

/**
 * A single HTTP status-code entry in a REST operation's response contract
 * ({@code responses.<code>}). Mirrors the OpenAPI Response Object subset Ikanos exports.
 *
 * <p>See {@code blueprints/capability-binary-content.md} §7.1.</p>
 *
 * <h2>Thread safety</h2>
 * The {@code content} map is a synchronized {@link LinkedHashMap} (media-type order preserved)
 * wrapped in an {@link AtomicReference}; {@code description} is an {@link AtomicReference}
 * (SonarQube {@code java:S3077}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class RestResponseSpec {

    private final AtomicReference<String> description = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final AtomicReference<Map<String, RestResponseContentSpec>> content =
            new AtomicReference<>(Collections.synchronizedMap(new LinkedHashMap<>()));

    private final AtomicReference<String> when = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = OutputParameterListOrMapDeserializer.class)
    private final List<OutputParameterSpec> outputParameters = new CopyOnWriteArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final List<StepOutputMappingSpec> mappings = new CopyOnWriteArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final AtomicReference<Map<String, RestResponseHeaderSpec>> headers =
            new AtomicReference<>(Collections.synchronizedMap(new LinkedHashMap<>()));

    public RestResponseSpec() {
        // Jackson
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescription() {
        return description.get();
    }

    public void setDescription(String description) {
        this.description.set(description);
    }

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, RestResponseContentSpec> getContent() {
        return content.get();
    }

    public void setContent(Map<String, RestResponseContentSpec> content) {
        Map<String, RestResponseContentSpec> snapshot = Collections.synchronizedMap(
                new LinkedHashMap<>(content != null ? content : Map.of()));
        this.content.set(snapshot);
    }

    /**
     * @return the guard that selects this response from the operation's result, read like a
     *         step's {@code onlyIf}, or {@code null} when the response has none (#1546)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getWhen() {
        return when.get();
    }

    public void setWhen(String when) {
        this.when.set(when);
    }

    /**
     * @return this response's own body: mapped output parameters in {@code call} and {@code ref}
     *         mode, orchestrated ones shaping {@link #getMappings()} in {@code steps} mode; empty
     *         when the response answers the operation's body
     */
    public List<OutputParameterSpec> getOutputParameters() {
        return outputParameters;
    }

    @JsonDeserialize(using = OutputParameterListOrMapDeserializer.class)
    public void setOutputParameters(List<OutputParameterSpec> params) {
        outputParameters.clear();
        if (params != null) {
            outputParameters.addAll(params);
        }
    }

    /** @return in {@code steps} mode, the step mappings of this response's own body */
    public List<StepOutputMappingSpec> getMappings() {
        return mappings;
    }

    public void setMappings(List<StepOutputMappingSpec> mappings) {
        this.mappings.clear();
        if (mappings != null) {
            this.mappings.addAll(mappings);
        }
    }

    /** @return the headers this response sets ({@code Retry-After}, {@code Location}), by name */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, RestResponseHeaderSpec> getHeaders() {
        return headers.get();
    }

    public void setHeaders(Map<String, RestResponseHeaderSpec> headers) {
        Map<String, RestResponseHeaderSpec> snapshot = Collections.synchronizedMap(
                new LinkedHashMap<>(headers != null ? headers : Map.of()));
        this.headers.set(snapshot);
    }

    /** @return {@code true} when the response declares its own body */
    public boolean declaresBody() {
        return !outputParameters.isEmpty() || !mappings.isEmpty();
    }

    /** @return {@code true} when the response declares at least one header */
    public boolean declaresHeaders() {
        Map<String, RestResponseHeaderSpec> declared = headers.get();
        return declared != null && !declared.isEmpty();
    }

    /**
     * @return {@code true} when the response takes part in selecting the answer: it has a
     *         {@code when}, its own body or headers. A response with none of these is
     *         documentation and export only, as before #1546.
     */
    public boolean selectsAnswer() {
        return when.get() != null || declaresBody() || declaresHeaders();
    }

    /** @return {@code true} when one of the media types of {@code content} is binary */
    public boolean declaresBinaryContent() {
        Map<String, RestResponseContentSpec> declared = content.get();
        if (declared == null) {
            return false;
        }
        for (RestResponseContentSpec contentSpec : declared.values()) {
            if (contentSpec != null && contentSpec.isBinary()) {
                return true;
            }
        }
        return false;
    }
}
