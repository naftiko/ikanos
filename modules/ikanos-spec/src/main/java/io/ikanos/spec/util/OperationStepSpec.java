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

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;
import com.fasterxml.jackson.annotation.JsonSubTypes;
import com.fasterxml.jackson.annotation.JsonTypeInfo;
import io.ikanos.spec.scripting.OperationStepScriptSpec;

/**
 * Base Operation Step Specification Element
 * 
 * Represents a step in an orchestrated operation. OperationStep is a discriminated union
 * whose subtypes (call, lookup, script, elicit, end, parallel, sequence, forEach, choice, sample,
 * roots, emit, await) are
 * told apart by {@code type}.
 */
@JsonTypeInfo(
    use = JsonTypeInfo.Id.NAME,
    include = JsonTypeInfo.As.EXISTING_PROPERTY,
    property = "type",
    visible = true  // Make type visible for both deserialization and serialization
)
@JsonSubTypes({
    @JsonSubTypes.Type(value = OperationStepCallSpec.class, name = "call"),
    @JsonSubTypes.Type(value = OperationStepLookupSpec.class, name = "lookup"),
    @JsonSubTypes.Type(value = OperationStepScriptSpec.class, name = "script"),
    @JsonSubTypes.Type(value = OperationStepElicitSpec.class, name = "elicit"),
    @JsonSubTypes.Type(value = OperationStepEndSpec.class, name = "end"),
    @JsonSubTypes.Type(value = OperationStepParallelSpec.class, name = "parallel"),
    @JsonSubTypes.Type(value = OperationStepSequenceSpec.class, name = "sequence"),
    @JsonSubTypes.Type(value = OperationStepForEachSpec.class, name = "forEach"),
    @JsonSubTypes.Type(value = OperationStepChoiceSpec.class, name = "choice"),
    @JsonSubTypes.Type(value = OperationStepSampleSpec.class, name = "sample"),
    @JsonSubTypes.Type(value = OperationStepRootsSpec.class, name = "roots"),
    @JsonSubTypes.Type(value = OperationStepEmitSpec.class, name = "emit"),
    @JsonSubTypes.Type(value = OperationStepAwaitSpec.class, name = "await")
})
@JsonPropertyOrder({"name", "type", "onlyIf"})
public abstract class OperationStepSpec {

    @JsonProperty("type")
    private volatile String type;

    @JsonProperty("name")
    private volatile String name;

    @JsonProperty("onlyIf")
    @JsonInclude(JsonInclude.Include.NON_NULL)
    private volatile String onlyIf;

    public OperationStepSpec() {
        this(null, null);
    }

    public OperationStepSpec(String type, String name) {
        this.type = type;
        this.name = name;
    }

    public String getType() {
        return type;
    }

    public void setType(String type) {
        this.type = type;
    }

    public String getName() {
        return name;
    }

    public void setName(String name) {
        this.name = name;
    }

    /**
     * @return the condition under which the step runs ({@code onlyIf:}), or {@code null} when it
     *         always runs
     */
    public String getOnlyIf() {
        return onlyIf;
    }

    public void setOnlyIf(String onlyIf) {
        this.onlyIf = onlyIf;
    }

}
