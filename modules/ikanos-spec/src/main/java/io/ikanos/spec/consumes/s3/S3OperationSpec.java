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

import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.ikanos.spec.OperationSpec;

/**
 * One operation on an object or a key prefix of a {@code type: s3} entry (#1550), called as
 * {@code <namespace>.<operation>} like a consumed HTTP operation.
 *
 * <p>Its {@code action} replaces the HTTP method. The output fields are those of a consumed HTTP
 * operation ({@code outputRawFormat}, {@code outputSchema}, {@code outputMediaType},
 * {@code maxBinarySize}, {@code outputParameters}); a {@code put} takes a {@code body} in the HTTP
 * request body forms {@code json}, {@code text}, {@code xml}, {@code binary} or a raw string. The
 * inherited {@code method} and {@code inputParameters} are unused.</p>
 */
public class S3OperationSpec extends OperationSpec {

    /** Read one object (GetObject). */
    public static final String GET = "get";

    /** Read the metadata of one object (HeadObject). */
    public static final String HEAD = "head";

    /** Create or replace one object (PutObject). */
    public static final String PUT = "put";

    /** Delete one object (DeleteObject). */
    public static final String DELETE = "delete";

    /** List the objects under a prefix (ListObjectsV2). */
    public static final String LIST = "list";

    /** Sign a URL that reads one object without credentials, until it expires. */
    public static final String PRESIGN_GET = "presignGet";

    /** Sign a URL that writes one object without credentials, until it expires. */
    public static final String PRESIGN_PUT = "presignPut";

    /** Every action. */
    public static final Set<String> ACTIONS =
            Set.of(GET, HEAD, PUT, DELETE, LIST, PRESIGN_GET, PRESIGN_PUT);

    /**
     * The actions that write, or let someone else write: a read-only tool, an MCP resource or a
     * safe REST method cannot reach them.
     */
    public static final Set<String> WRITES = Set.of(PUT, DELETE, PRESIGN_PUT);

    private final AtomicReference<S3ResourceSpec> resource = new AtomicReference<>();
    private final AtomicReference<String> action = new AtomicReference<>();
    private final AtomicReference<String> maxSize = new AtomicReference<>();
    private final AtomicReference<String> outputMediaType = new AtomicReference<>();
    private final AtomicReference<String> maxBinarySize = new AtomicReference<>();
    private final AtomicReference<Object> body = new AtomicReference<>();
    private final AtomicReference<String> contentType = new AtomicReference<>();
    private final AtomicReference<String> delimiter = new AtomicReference<>();
    private final AtomicReference<Integer> maxKeys = new AtomicReference<>();
    private final AtomicReference<String> continuationToken = new AtomicReference<>();
    private final AtomicReference<String> expiresIn = new AtomicReference<>();

    public S3OperationSpec() {
        super();
    }

    public S3OperationSpec(String name, String action) {
        super();
        setName(name);
        this.action.set(action);
    }

    /** @return the resource that declares this operation, or {@code null} */
    @JsonIgnore
    public S3ResourceSpec getResource() {
        return resource.get();
    }

    public void setResource(S3ResourceSpec resource) {
        this.resource.set(resource);
    }

    /** @return one of {@link #ACTIONS} */
    public String getAction() {
        return action.get();
    }

    public void setAction(String action) {
        this.action.set(action);
    }

    /** @return whether the action writes an object, or signs a URL that does */
    @JsonIgnore
    public boolean isWrite() {
        return WRITES.contains(action.get());
    }

    /** @return the size cap of this operation, or {@code null} for the entry's */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMaxSize() {
        return maxSize.get();
    }

    public void setMaxSize(String maxSize) {
        this.maxSize.set(maxSize);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getOutputMediaType() {
        return outputMediaType.get();
    }

    public void setOutputMediaType(String outputMediaType) {
        this.outputMediaType.set(outputMediaType);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMaxBinarySize() {
        return maxBinarySize.get();
    }

    public void setMaxBinarySize(String maxBinarySize) {
        this.maxBinarySize.set(maxBinarySize);
    }

    /**
     * @return the content a {@code put} writes: a request body object ({@code type} and
     *         {@code data}) or a raw string; {@code null} otherwise
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Object getBody() {
        return body.get();
    }

    public void setBody(Object body) {
        this.body.set(body);
    }

    /**
     * @return the media type template stored with the object ({@code put}) or signed into the URL
     *         ({@code presignPut}), or {@code null}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getContentType() {
        return contentType.get();
    }

    public void setContentType(String contentType) {
        this.contentType.set(contentType);
    }

    /** @return the delimiter that groups keys into prefixes on a {@code list}, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDelimiter() {
        return delimiter.get();
    }

    public void setDelimiter(String delimiter) {
        this.delimiter.set(delimiter);
    }

    /** @return the most keys one {@code list} call returns, or {@code null} for 1000 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Integer getMaxKeys() {
        return maxKeys.get();
    }

    public void setMaxKeys(Integer maxKeys) {
        this.maxKeys.set(maxKeys);
    }

    /**
     * @return the template of the token a {@code list} resumes from (the previous answer's
     *         {@code nextContinuationToken}), or {@code null}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getContinuationToken() {
        return continuationToken.get();
    }

    public void setContinuationToken(String continuationToken) {
        this.continuationToken.set(continuationToken);
    }

    /**
     * @return how long a presigned URL stays valid, as an ISO-8601 duration such as {@code PT15M},
     *         or {@code null} for the default
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getExpiresIn() {
        return expiresIn.get();
    }

    public void setExpiresIn(String expiresIn) {
        this.expiresIn.set(expiresIn);
    }
}
