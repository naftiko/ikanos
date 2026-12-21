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
package io.ikanos.spec.util;

import java.util.Map;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * An {@code emit} step: publishes an event of an aggregate contract ({@code event}, as
 * {@code namespace.contract}) with its payload ({@code with}). The event is appended to the event
 * log in the same transaction as the step's journal transition.
 *
 * <p>Declared and validated only: the engine refuses to load a capability that uses one until
 * it runs MCP Events.</p>
 */
public class OperationStepEmitSpec extends OperationStepSpec {

    private volatile String event;
    private volatile Map<String, Object> with;

    public OperationStepEmitSpec() {
        this(null, null);
    }

    public OperationStepEmitSpec(String name, String event) {
        super("emit", name);
        this.event = event;
    }

    /** @return the contract, as {@code namespace.contract} */
    public String getEvent() {
        return event;
    }

    public void setEvent(String event) {
        this.event = event;
    }

    /** @return the payload, one value per field of the contract, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Map<String, Object> getWith() {
        return with;
    }

    public void setWith(Map<String, Object> with) {
        this.with = with != null ? Map.copyOf(with) : null;
    }
}
