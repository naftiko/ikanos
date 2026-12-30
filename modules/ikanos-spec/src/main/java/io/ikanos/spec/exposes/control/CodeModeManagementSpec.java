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
package io.ikanos.spec.exposes.control;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;

/**
 * The flag of declarative code mode on the control port (experimental). {@code enabled} is the
 * starting state; when omitted, the {@code IKANOS_CODE_MODE} environment variable decides, and
 * the flag starts off without it. The engine keeps the runtime state, changed with
 * {@code PUT /code-mode}.
 */
public class CodeModeManagementSpec {

    /** The environment variable read when {@code enabled} is omitted. */
    public static final String ENVIRONMENT_VARIABLE = "IKANOS_CODE_MODE";

    @JsonProperty("enabled")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile Boolean enabled;

    public Boolean getEnabled() {
        return enabled;
    }

    public void setEnabled(Boolean enabled) {
        this.enabled = enabled;
    }

    /**
     * The starting state of the flag: {@code enabled} when set, otherwise
     * {@code environmentValue} read as {@code true} (case ignored), otherwise off.
     *
     * @param environmentValue the value of {@link #ENVIRONMENT_VARIABLE}, may be null
     * @return whether code mode starts on
     */
    public boolean startsEnabled(String environmentValue) {
        if (enabled != null) {
            return enabled;
        }
        return environmentValue != null && "true".equalsIgnoreCase(environmentValue.strip());
    }
}
