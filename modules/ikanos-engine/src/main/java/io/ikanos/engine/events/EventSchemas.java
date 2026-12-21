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
package io.ikanos.engine.events;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.ikanos.spec.events.EventPayloadParameterSpec;

/**
 * The JSON Schema of an event's payload, as {@code events/list} advertises it
 * ({@code payloadSchema}): an object with one property per declared field, its required fields
 * listed, nested objects and arrays described the same way.
 */
public final class EventSchemas {

    private EventSchemas() {
    }

    /** The schema of a payload with {@code fields}; an open object when none are declared. */
    public static Map<String, Object> payloadSchema(
            Map<String, EventPayloadParameterSpec> fields) {
        return objectSchema(fields);
    }

    static Map<String, Object> objectSchema(Map<String, EventPayloadParameterSpec> fields) {
        Map<String, Object> schema = new LinkedHashMap<>();
        schema.put("type", "object");
        if (fields == null || fields.isEmpty()) {
            return schema;
        }
        Map<String, Object> properties = new LinkedHashMap<>();
        List<String> required = new ArrayList<>();
        fields.forEach((name, field) -> {
            properties.put(name, fieldSchema(field));
            if (Boolean.TRUE.equals(field.getRequired())) {
                required.add(name);
            }
        });
        schema.put("properties", properties);
        if (!required.isEmpty()) {
            schema.put("required", required);
        }
        return schema;
    }

    static Map<String, Object> fieldSchema(EventPayloadParameterSpec field) {
        Map<String, Object> schema;
        String type = field.getType();
        if ("object".equals(type)) {
            schema = objectSchema(field.getProperties());
        } else {
            schema = new LinkedHashMap<>();
            if (type != null) {
                schema.put("type", type);
            }
            if ("array".equals(type) && field.getItems() != null) {
                schema.put("items", fieldSchema(field.getItems()));
            }
        }
        if (field.getDescription() != null) {
            schema.put("description", field.getDescription());
        }
        return schema;
    }
}
