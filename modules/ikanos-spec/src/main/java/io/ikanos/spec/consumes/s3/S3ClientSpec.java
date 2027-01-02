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
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;

/**
 * Consumed object store specification ({@code consumes: type: s3}, #1550).
 *
 * <p>Targets one bucket of AWS S3 or of a service that speaks the S3 API (MinIO, Ceph RGW,
 * Cloudflare R2, Backblaze B2, Wasabi, Google Cloud Storage interoperability). Its resources name
 * object keys, or a key prefix for {@code list}, and their operations carry an {@code action}
 * instead of an HTTP method, as on {@code type: file}. Its runtime is the optional
 * {@code ikanos-client-s3} module.</p>
 *
 * <h2>Thread safety</h2>
 * Scalar fields are held in {@link AtomicReference}s and the resources map is synchronized,
 * matching {@code SqlClientSpec} (SonarQube {@code java:S3077}).
 */
@JsonDeserialize(using = ValueDeserializer.None.class)
public class S3ClientSpec extends ClientSpec {

    /** Value of {@code type} for this spec. */
    public static final String TYPE = "s3";

    private final AtomicReference<String> description = new AtomicReference<>();
    private final AtomicReference<String> bucket = new AtomicReference<>();
    private final AtomicReference<String> region = new AtomicReference<>();
    private final AtomicReference<String> endpoint = new AtomicReference<>();
    private final AtomicReference<Boolean> pathStyle = new AtomicReference<>();
    private final AtomicReference<String> maxSize = new AtomicReference<>();
    private final AtomicReference<AuthenticationSpec> authentication = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = S3ResourceMapDeserializer.class)
    private final Map<String, S3ResourceSpec> resources =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public S3ClientSpec() {
        super(TYPE, null);
    }

    public S3ClientSpec(String namespace, String bucket, String region) {
        super(TYPE, namespace);
        this.bucket.set(bucket);
        this.region.set(region);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescription() {
        return description.get();
    }

    public void setDescription(String description) {
        this.description.set(description);
    }

    /** @return the bucket name, a literal or a placeholder resolved from {@code binds} */
    public String getBucket() {
        return bucket.get();
    }

    public void setBucket(String bucket) {
        this.bucket.set(bucket);
    }

    /** @return the region signed into every request, such as {@code eu-west-3} */
    public String getRegion() {
        return region.get();
    }

    public void setRegion(String region) {
        this.region.set(region);
    }

    /**
     * @return the base URL of an S3-compatible service, or {@code null} for the AWS endpoint of
     *         the region
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getEndpoint() {
        return endpoint.get();
    }

    public void setEndpoint(String endpoint) {
        this.endpoint.set(endpoint);
    }

    /** @return {@code pathStyle} as declared, or {@code null} when omitted */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getPathStyle() {
        return pathStyle.get();
    }

    public void setPathStyle(Boolean pathStyle) {
        this.pathStyle.set(pathStyle);
    }

    /**
     * Not named {@code isPathStyle}: Jackson would read it as the accessor of {@code pathStyle}
     * and its {@code @JsonIgnore} would drop the property.
     *
     * @return whether the bucket goes in the path ({@code https://host/bucket/key}) rather than in
     *         the host name ({@code https://bucket.host/key}); {@code false} when omitted
     */
    @JsonIgnore
    public boolean usesPathStyle() {
        return Boolean.TRUE.equals(pathStyle.get());
    }

    /**
     * @return the largest object a {@code get} reads or a {@code put} sends, as a size such as
     *         {@code 20MiB}, or {@code null} for the engine default
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMaxSize() {
        return maxSize.get();
    }

    public void setMaxSize(String maxSize) {
        this.maxSize.set(maxSize);
    }

    /**
     * @return {@code awsSigV4} (static keys), {@code awsCredentialChain}, or {@code null} for
     *         anonymous requests
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public AuthenticationSpec getAuthentication() {
        return authentication.get();
    }

    @JsonDeserialize(using = S3AuthenticationDeserializer.class)
    public void setAuthentication(AuthenticationSpec authentication) {
        this.authentication.set(authentication);
    }

    /** @return the objects and prefixes of the bucket, keyed by resource name */
    public Map<String, S3ResourceSpec> getResources() {
        return resources;
    }

    public void setResources(Map<String, S3ResourceSpec> values) {
        synchronized (resources) {
            resources.clear();
            if (values != null) {
                values.forEach((name, resource) -> {
                    resource.setName(name);
                    resources.put(name, resource);
                });
            }
        }
    }

    /**
     * @return every operation of every resource, keyed by operation name, in declaration order;
     *         when two resources declare the same name, the first one wins (the adapter refuses
     *         such a spec at load)
     */
    @JsonIgnore
    public Map<String, S3OperationSpec> operations() {
        Map<String, S3OperationSpec> operations = new LinkedHashMap<>();
        synchronized (resources) {
            for (S3ResourceSpec resource : resources.values()) {
                resource.getOperations().forEach(operations::putIfAbsent);
            }
        }
        return operations;
    }
}
