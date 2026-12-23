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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.annotation.JsonDeserialize;
import tools.jackson.databind.annotation.JsonSerialize;
import tools.jackson.databind.node.JsonNodeFactory;
import io.ikanos.spec.util.StructureSpec;

/**
 * Output Parameter Specification Element
 */
@JsonDeserialize(using = OutputParameterDeserializer.class)
@JsonSerialize(using = OutputParameterSerializer.class)
public class OutputParameterSpec extends StructureSpec<OutputParameterSpec> {

    private volatile String in;

    @JsonProperty("mapping")
    private volatile String mapping;

    /**
     * Static value, as declared: any JSON (a string, a number, a boolean, an object or an array).
     * When provided, the runtime answers it, typed, instead of resolving a mapping against an
     * upstream response (#1541).
     */
    private volatile JsonNode value;

    /**
     * Which match of {@link #getMapping() mapping} is the value (#1104): {@code all},
     * {@code first}, {@code last} or {@code single}, or {@code null} when the output declares
     * none.
     */
    private volatile String select;

    /**
     * Whether {@link #getMapping() mapping} was read from a named {@code value} starting with
     * {@code $}, the JSONPath of a consumed output: in an exposed or aggregate output, such a
     * {@code value} may be a static one ({@code "$9.99"}), so the load checks of mappings leave
     * it alone there (#1104).
     */
    private volatile boolean mappingFromValue;

    /**
     * Every key declared beside {@code schema:} (other than {@code name} and {@code $ref}),
     * with its value as declared. The deserializer drops a key it does not model (such as
     * {@code format}) and a value it ignores (such as an {@code enum} that is not a list), so
     * the definitions expander could not reject them otherwise: an output takes no other key
     * beside {@code schema:}. The serializer writes them back, so a copy is still rejected.
     */
    private final Map<String, JsonNode> schemaSiblings = new LinkedHashMap<>();

    /**
     * The binding of a schema reference in a mapped (call-mode) output (#1036): each key is a
     * path in the schema (property names joined by {@code .}, {@code []} for an array's items),
     * each value the {@code mapping} that node carries once expanded. Empty when the output
     * declares none.
     */
    private final Map<String, String> mappings = new LinkedHashMap<>();

    /**
     * The mapping sets of {@code definitions} that bind a schema reference in a mapped
     * (call-mode) output, in order (#1133). Their mappings merge by path: a later set wins, and
     * {@link #getMappings()} wins last. Empty when the output lists none.
     */
    private final List<String> mappingSets = new ArrayList<>();

    public OutputParameterSpec() {
        super();
    }

    public OutputParameterSpec(String name, String type, String in, String mapping) {
        super(name, type, null, null, null, null, null, null, null, null, null, null, null);
        this.in = in;
        this.mapping = mapping;
    }

    public OutputParameterSpec(String name, String type, String mapping, OutputParameterSpec items, OutputParameterSpec values,
            String constant, String selector, String maxLength, Integer precision, Integer scale,
            String contentEncoding, String contentCompression, String contentMediaType,
            String description, String in) {
        super(name, type, items, values, constant, selector, maxLength, precision, scale,
                contentEncoding, contentCompression, contentMediaType, description);
        this.in = in;
        this.mapping = mapping;
    }

    public String getIn() {
        return in;
    }

    public void setIn(String in) {
        this.in = in;
    }

    public String getMapping() {
        return mapping;
    }

    public void setMapping(String mapping) {
        this.mapping = mapping;
    }

    /**
     * Whether a named output's string {@code value} is a JSONPath rather than a static value
     * (#1543): it starts with {@code $.} or {@code $[}, or is {@code $}, leading and trailing
     * blanks aside. Any other string ({@code Northern Star}, {@code {{imo}}}, {@code $9.99}) is
     * static.
     *
     * @param value the value as written, may be null
     * @return whether it is a JSONPath
     */
    public static boolean isJsonPath(String value) {
        if (value == null) {
            return false;
        }
        String trimmed = value.trim();
        return "$".equals(trimmed) || trimmed.startsWith("$.") || trimmed.startsWith("$[");
    }

    /**
     * Whether the output answers a static value rather than a mapping.
     *
     * @return {@code true} when it declares a static value and no mapping
     */
    public boolean isStatic() {
        return value != null && mapping == null;
    }

    /**
     * The static value as text: a string as it is, any other JSON as its JSON text. Use
     * {@link #getValueNode()} for the typed value.
     *
     * @return the text of the static value, or {@code null} when the output declares none
     */
    public String getValue() {
        JsonNode current = value;
        if (current == null) {
            return null;
        }
        return current.isString() ? current.asString() : current.toString();
    }

    /**
     * Set a static string value.
     *
     * @param value the value, or {@code null} for none
     */
    public void setValue(String value) {
        this.value = value != null ? JsonNodeFactory.instance.stringNode(value) : null;
    }

    /**
     * @return the static value as declared, typed, or {@code null} when the output declares none
     */
    public JsonNode getValueNode() {
        return value;
    }

    /**
     * Set the static value as declared (#1541): any JSON. A JSON {@code null} is no value.
     *
     * @param value the value, or {@code null} for none
     */
    public void setValueNode(JsonNode value) {
        this.value = value == null || value.isNull() || value.isMissingNode() ? null
                : value.deepCopy();
    }

    public String getSelect() {
        return select;
    }

    public void setSelect(String select) {
        this.select = select;
    }

    /**
     * @return whether the mapping was read from a {@code value} starting with {@code $}
     */
    public boolean isMappingFromValue() {
        return mappingFromValue;
    }

    public void setMappingFromValue(boolean mappingFromValue) {
        this.mappingFromValue = mappingFromValue;
    }

    /**
     * @return the keys declared beside {@code schema:}, other than {@code name} and
     *         {@code $ref}, with their values as declared, in declaration order; empty when
     *         there are none
     */
    public Map<String, JsonNode> getSchemaSiblings() {
        return schemaSiblings;
    }

    /**
     * @return the paths of a referenced schema and their mappings, in declaration order; empty
     *         when the output declares no {@code mappings}
     */
    public Map<String, String> getMappings() {
        return mappings;
    }

    /**
     * @return the names of the mapping sets that bind a referenced schema, in order; empty
     *         when the output lists none
     */
    public List<String> getMappingSets() {
        return mappingSets;
    }
}
