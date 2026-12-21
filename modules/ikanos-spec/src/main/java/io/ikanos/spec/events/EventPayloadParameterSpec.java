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

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A field of an event payload ({@code data}): its JSON type and, for an object or an array, the
 * shape of what it holds. A field of a consumed event source also carries the JSONPath that reads
 * it from the delivery ({@code mapping}); a field of a contract or an exposed event does not.
 *
 * <h2>Thread safety</h2>
 * Scalar fields are {@code volatile}; {@code properties} is replaced by an unmodifiable snapshot.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class EventPayloadParameterSpec {

    private volatile String type;
    private volatile String description;
    private volatile Boolean required;
    private volatile String mapping;
    private volatile Map<String, EventPayloadParameterSpec> properties;
    private volatile EventPayloadParameterSpec items;

    public EventPayloadParameterSpec() {}

    public EventPayloadParameterSpec(String type) {
        this.type = type;
    }

    /** @return the JSON type: string, number, integer, boolean, object or array */
    public String getType() { return type; }
    public void setType(String type) { this.type = type; }

    public String getDescription() { return description; }
    public void setDescription(String description) { this.description = description; }

    /** @return whether every event carries the field, or {@code null} when not said */
    public Boolean getRequired() { return required; }
    public void setRequired(Boolean required) { this.required = required; }

    /** @return the JSONPath over the delivery that gives the field, on a consumed source only */
    public String getMapping() { return mapping; }
    public void setMapping(String mapping) { this.mapping = mapping; }

    /** @return the fields of an {@code object}, or {@code null} when it declares none */
    public Map<String, EventPayloadParameterSpec> getProperties() { return properties; }
    public void setProperties(Map<String, EventPayloadParameterSpec> properties) {
        this.properties = properties == null ? null
                : Collections.unmodifiableMap(new LinkedHashMap<>(properties));
    }

    /** @return the items of an {@code array}, or {@code null} when it declares none */
    public EventPayloadParameterSpec getItems() { return items; }
    public void setItems(EventPayloadParameterSpec items) { this.items = items; }
}
