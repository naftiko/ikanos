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
package io.ikanos.spec.consumes.s3;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;

/**
 * An object, or a key prefix for {@code list}, of a {@code type: s3} entry. Its {@code key} takes
 * {@code {{name}}} placeholders, filled from the call parameters.
 */
public class S3ResourceSpec {

    private final AtomicReference<String> name = new AtomicReference<>();
    private final AtomicReference<String> title = new AtomicReference<>();
    private final AtomicReference<String> description = new AtomicReference<>();
    private final AtomicReference<String> key = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    private final List<String> tags = new CopyOnWriteArrayList<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = S3OperationMapDeserializer.class)
    private final Map<String, S3OperationSpec> operations =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public S3ResourceSpec() {
        // for Jackson
    }

    public S3ResourceSpec(String name, String key) {
        this.name.set(name);
        this.key.set(key);
    }

    /** @return the resource name, the key of its entry under {@code resources} */
    @JsonIgnore
    public String getName() {
        return name.get();
    }

    public void setName(String name) {
        this.name.set(name);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getTitle() {
        return title.get();
    }

    public void setTitle(String title) {
        this.title.set(title);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescription() {
        return description.get();
    }

    public void setDescription(String description) {
        this.description.set(description);
    }

    /**
     * @return the object key template, such as {@code users/{{user}}/{{file}}}; for {@code list},
     *         the prefix of the keys listed
     */
    public String getKey() {
        return key.get();
    }

    public void setKey(String key) {
        this.key.set(key);
    }

    public List<String> getTags() {
        return tags;
    }

    public void setTags(List<String> values) {
        tags.clear();
        if (values != null) {
            tags.addAll(values);
        }
    }

    /** @return the operations on this object or prefix, keyed by name */
    public Map<String, S3OperationSpec> getOperations() {
        return operations;
    }

    public void setOperations(Map<String, S3OperationSpec> values) {
        synchronized (operations) {
            operations.clear();
            if (values != null) {
                values.forEach((operationName, operation) -> {
                    operation.setName(operationName);
                    operation.setResource(this);
                    operations.put(operationName, operation);
                });
            }
        }
    }
}
