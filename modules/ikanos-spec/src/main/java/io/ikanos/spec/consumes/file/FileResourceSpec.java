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
package io.ikanos.spec.consumes.file;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.ikanos.spec.ResourceSpec;

/**
 * A file or a directory under the {@code location} of a {@code type: file} entry (#74). Its
 * {@code path} is relative to the location and takes {@code {{name}}} placeholders, filled from
 * the call parameters, as the path of a consumed HTTP resource does.
 */
public class FileResourceSpec extends ResourceSpec {

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = FileOperationMapDeserializer.class)
    private final Map<String, FileOperationSpec> operations =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public FileResourceSpec() {
        super();
    }

    public FileResourceSpec(String path, String name) {
        super(path, name, null, null);
    }

    /** @return the operations on this file or directory, keyed by name */
    public Map<String, FileOperationSpec> getOperations() {
        return operations;
    }

    public void setOperations(Map<String, FileOperationSpec> operations) {
        if (operations == null) {
            return;
        }
        synchronized (this.operations) {
            this.operations.clear();
            operations.forEach((name, op) -> {
                op.setName(name);
                op.setParentResource(this);
                this.operations.put(name, op);
            });
        }
    }
}
