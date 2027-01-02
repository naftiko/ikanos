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
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * An event contract of an aggregate ({@code aggregates[].events.<name>}): a fact its flows publish
 * with {@code emit} steps. It declares the event's shape only.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EventContractSpec {

    /** The kind used when {@code kind} is absent. */
    public static final String DEFAULT_KIND = "domain";

    private volatile String name;
    private volatile String description;
    private volatile String kind;
    private volatile String version;
    private volatile Map<String, EventPayloadParameterSpec> outputParameters;

    /** @return the contract name, the key of the {@code events} map */
    @JsonIgnore
    public String getName() { return name; }
    public void setName(String name) { this.name = name; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    /** @return domain, translated, derived or projection, or {@code null} for the default */
    public String getKind() { return kind; }
    public void setKind(String kind) { this.kind = kind; }

    /** @return the typed payload fields; empty when none */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, EventPayloadParameterSpec> getOutputParameters() {
        return outputParameters != null ? outputParameters : Map.of();
    }
    public void setOutputParameters(Map<String, EventPayloadParameterSpec> outputParameters) {
        this.outputParameters = outputParameters == null ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(outputParameters));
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
