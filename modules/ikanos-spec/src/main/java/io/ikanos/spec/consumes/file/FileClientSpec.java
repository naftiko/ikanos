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
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.ikanos.spec.consumes.ClientSpec;

/**
 * Consumed local or mounted files ({@code consumes: type: file}, #74).
 *
 * <p>Mirrors {@code type: http}: {@code location}, a {@code file:///} URI of a directory, replaces
 * {@code baseUri}; each resource {@code path} is relative to it; each operation reads, lists,
 * writes or appends to files under it, and is called as {@code <namespace>.<operation>}. Nothing
 * outside the location is reachable.</p>
 *
 * <h2>Thread safety</h2>
 * Scalar fields are held in {@link AtomicReference}s and the resources map is synchronized
 * (SonarQube {@code java:S3077}).
 */
@JsonDeserialize(using = ValueDeserializer.None.class)
public class FileClientSpec extends ClientSpec {

    /** Value of {@code type} for this spec. */
    public static final String TYPE = "file";

    private final AtomicReference<String> description = new AtomicReference<>();
    private final AtomicReference<String> location = new AtomicReference<>();
    private final AtomicReference<String> maxSize = new AtomicReference<>();
    private final AtomicReference<FileCacheSpec> cache = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = FileResourceMapDeserializer.class)
    private final Map<String, FileResourceSpec> resources =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public FileClientSpec() {
        super(TYPE, null);
    }

    public FileClientSpec(String namespace, String location) {
        super(TYPE, namespace);
        this.location.set(location);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescription() {
        return description.get();
    }

    public void setDescription(String description) {
        this.description.set(description);
    }

    /** @return the {@code file:///} URI of the root directory */
    public String getLocation() {
        return location.get();
    }

    public void setLocation(String location) {
        this.location.set(location);
    }

    /** @return the size cap of every operation, or {@code null} for the engine default */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMaxSize() {
        return maxSize.get();
    }

    public void setMaxSize(String maxSize) {
        this.maxSize.set(maxSize);
    }

    /** @return the cache refresh policy, or {@code null} for {@code onChange} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public FileCacheSpec getCache() {
        return cache.get();
    }

    public void setCache(FileCacheSpec cache) {
        this.cache.set(cache);
    }

    /** @return the files and directories, keyed by resource name */
    public Map<String, FileResourceSpec> getResources() {
        return resources;
    }

    public void setResources(Map<String, FileResourceSpec> values) {
        if (values == null) {
            return;
        }
        synchronized (resources) {
            resources.clear();
            values.forEach((name, resource) -> {
                resource.setName(name);
                resources.put(name, resource);
            });
        }
    }
}
