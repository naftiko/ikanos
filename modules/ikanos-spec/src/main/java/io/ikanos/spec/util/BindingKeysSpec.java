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

import java.math.BigInteger;
import java.util.HashMap;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonValue;

/**
 * Binding Keys Specification Element.
 * Maps variable names (SCREAMING_SNAKE_CASE) to source keys in the provider.
 * Uses @JsonAnySetter to allow arbitrary key-value pairs in the YAML/JSON.
 *
 * <p>A variable names its source key directly ({@code TOKEN: crm-token}), or with a default for
 * when the provider has no value ({@code API_URL: {key: API_URL, default: "https://…"}}, #1405).
 * </p>
 */
public class BindingKeysSpec {

    private static final String KEY = "key";
    private static final String DEFAULT = "default";

    private Map<String, String> keys;
    private final Map<String, String> defaults = new HashMap<>();

    public BindingKeysSpec() {
        this.keys = new HashMap<>();
    }

    public BindingKeysSpec(Map<String, String> keys) {
        this.keys = keys != null ? new HashMap<>(keys) : new HashMap<>();
    }

    @JsonAnySetter
    public void setKey(String variableName, Object value) {
        if (value instanceof Map<?, ?> source) {
            Object key = source.get(KEY);
            if (key == null) {
                throw new IllegalArgumentException("The bind variable '" + variableName
                        + "' has no 'key': name the key it reads in the provider.");
            }
            this.keys.put(variableName, key.toString());
            setDefault(variableName, source.get(DEFAULT));
        } else if (value != null) {
            this.keys.put(variableName, value.toString());
            defaults.remove(variableName);
        }
    }

    /** @return the keys as written: a name, or an object when the variable has a default */
    @JsonValue
    Map<String, Object> toDocument() {
        Map<String, Object> document = new HashMap<>();
        keys.forEach((variableName, key) -> document.put(variableName,
                defaults.containsKey(variableName)
                        ? Map.of(KEY, key, DEFAULT, defaults.get(variableName)) : key));
        return document;
    }

    public Map<String, String> getKeys() {
        return keys;
    }

    /** @return the value a variable takes when the provider has none, or {@code null} */
    public String getDefault(String variableName) {
        return defaults.get(variableName);
    }

    /**
     * Sets the default of a variable, kept as text; {@code null} removes it.
     *
     * @throws IllegalArgumentException when the value is not a text, a whole number or a boolean,
     *         as in the schema, which the engine does not check when it loads a file
     */
    public void setDefault(String variableName, Object value) {
        if (value == null) {
            defaults.remove(variableName);
        } else if (value instanceof String || value instanceof Boolean || value instanceof Integer
                || value instanceof Long || value instanceof BigInteger) {
            defaults.put(variableName, value.toString());
        } else {
            throw new IllegalArgumentException("The default of the bind variable '" + variableName
                    + "' must be text, a whole number, true or false. Quote any other number, since"
                    + " 1.10 would be read as 1.1.");
        }
    }

    /** Replaces every variable, and drops the defaults of the former ones. */
    public void setKeys(Map<String, String> keys) {
        this.keys = keys != null ? new HashMap<>(keys) : new HashMap<>();
        defaults.clear();
    }

    public void putKey(String variableName, String contextKey) {
        this.keys.put(variableName, contextKey);
    }

    public String getKey(String variableName) {
        return this.keys.get(variableName);
    }

}
