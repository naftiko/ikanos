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
package io.ikanos.spec.consumes.kafka;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.ikanos.spec.OperationSpec;

/**
 * One publishing operation, keyed under {@code consumes[type=kafka].operations} by its name: each
 * call publishes one record to {@code topic}.
 *
 * <p>Extends {@link OperationSpec} to reuse {@code name}, {@code description},
 * {@code inputParameters} and consumed {@code outputParameters} (JsonPath {@code value} mappings
 * on {@code {topic, partition, offset, timestamp}}). The HTTP-only {@code method},
 * {@code outputRawFormat} and {@code outputSchema} fields are inherited but unused, as on
 * {@code SqlProcedureSpec}.</p>
 */
public class KafkaOperationSpec extends OperationSpec {

    /** {@code valueFormat}: the value is JSON (the default). */
    public static final String JSON = "json";

    /** {@code valueFormat}: the value is text, published as rendered. */
    public static final String STRING = "string";

    private final AtomicReference<String> topic = new AtomicReference<>();
    private final AtomicReference<String> key = new AtomicReference<>();
    private final AtomicReference<Map<String, String>> headers = new AtomicReference<>(Map.of());
    private final AtomicReference<Object> value = new AtomicReference<>();
    private final AtomicReference<String> valueFormat = new AtomicReference<>();
    private final AtomicReference<Boolean> tombstone = new AtomicReference<>();

    public KafkaOperationSpec() {
        super();
    }

    /** @return the topic, possibly a template of bindings; never of call parameters */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getTopic() {
        return topic.get();
    }

    public void setTopic(String topic) {
        this.topic.set(topic);
    }

    /** @return the template of the record's key, or {@code null} for a record without one */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getKey() {
        return key.get();
    }

    public void setKey(String key) {
        this.key.set(key);
    }

    /** @return the templates of the record's headers, by name; empty when none */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, String> getHeaders() {
        return headers.get();
    }

    public void setHeaders(Map<String, String> headers) {
        this.headers.set(headers == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(headers)));
    }

    /**
     * @return the record's value: a template, or an object or array whose strings are templates;
     *         {@code null} on a tombstone
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Object getValue() {
        return value.get();
    }

    public void setValue(Object value) {
        this.value.set(value);
    }

    /** @return {@link #JSON} or {@link #STRING}, or {@code null} for the default, JSON */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getValueFormat() {
        return valueFormat.get();
    }

    public void setValueFormat(String valueFormat) {
        this.valueFormat.set(valueFormat);
    }

    /** @return whether the operation publishes a {@code null} value for its key, if declared */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getTombstone() {
        return tombstone.get();
    }

    public void setTombstone(Boolean tombstone) {
        this.tombstone.set(tombstone);
    }

    /** @return whether the operation publishes a {@code null} value for its key */
    public boolean publishesTombstone() {
        return Boolean.TRUE.equals(tombstone.get());
    }
}
