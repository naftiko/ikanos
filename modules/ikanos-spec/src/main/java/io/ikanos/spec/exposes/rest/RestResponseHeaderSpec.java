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

import java.util.concurrent.atomic.AtomicReference;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * A header a declared REST response sets ({@code responses.<code>.headers.<name>}): a literal
 * {@code value} or a JSONPath {@code mapping}, read like the body's mappings (#1546).
 *
 * <h2>Thread safety</h2>
 * Scalar fields are held in {@link AtomicReference} (SonarQube {@code java:S3077}).
 */
@JsonIgnoreProperties(ignoreUnknown = true)
public class RestResponseHeaderSpec {

    private final AtomicReference<Object> value = new AtomicReference<>();

    private final AtomicReference<String> mapping = new AtomicReference<>();

    public RestResponseHeaderSpec() {
        // Jackson
    }

    public RestResponseHeaderSpec(Object value, String mapping) {
        this.value.set(value);
        this.mapping.set(mapping);
    }

    /** @return the literal value (a string or an integer), or {@code null} with a mapping */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Object getValue() {
        return value.get();
    }

    public void setValue(Object value) {
        this.value.set(value);
    }

    /** @return the JSONPath to the value, or {@code null} with a literal value */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMapping() {
        return mapping.get();
    }

    public void setMapping(String mapping) {
        this.mapping.set(mapping);
    }
}
