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
package io.ikanos.spec.consumes.oas;

import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;
import io.ikanos.spec.OperationSpec;

/**
 * One operation of a consumed OpenAPI contract. Its key is the call name and, unless
 * {@code operationId} says otherwise, the contract's {@code operationId}.
 *
 * <p>Its {@code inputParameters} are optional: every parameter and top-level JSON body property
 * of the contract operation is an input already. An entry only sets a fixed {@code value}, a
 * {@code default}, a key other than the contract name ({@code wireName} names the contract
 * parameter, {@code in} picks its location when the name is used in two), or a narrower
 * {@code type}. An entry may also add an input the contract does not declare, when it gives
 * {@code in} (#1427).</p>
 *
 * <p>A {@code body}, with the same forms as on a {@code type: http} operation, replaces the
 * request body the contract describes: the contract's body fields are then no inputs.</p>
 */
public class OasOperationSpec extends OperationSpec {

    private final AtomicReference<String> operationId = new AtomicReference<>();
    private final AtomicReference<String> contentType = new AtomicReference<>();
    private final AtomicReference<Object> body = new AtomicReference<>();
    private final AtomicReference<Boolean> idempotent = new AtomicReference<>();

    /** @return the contract's {@code operationId}, or {@code null} to use the key */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getOperationId() {
        return operationId.get();
    }

    public void setOperationId(String operationId) {
        this.operationId.set(operationId);
    }

    /** @return the request body media type, or {@code null} for {@code application/json} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getContentType() {
        return contentType.get();
    }

    public void setContentType(String contentType) {
        this.contentType.set(contentType);
    }

    /**
     * @return the request body the capability shapes itself, in place of the contract's: a
     *         {@code RequestBody} map or a raw string, or {@code null} for the contract's body
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Object getBody() {
        return body.get();
    }

    public void setBody(Object body) {
        this.body.set(body);
    }

    /**
     * @return whether the operation may be sent twice, as on a {@code type: http} operation, or
     *         {@code null} to decide by the contract's method
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getIdempotent() {
        return idempotent.get();
    }

    public void setIdempotent(Boolean idempotent) {
        this.idempotent.set(idempotent);
    }

    /** @return the {@code operationId} the operation names in the contract */
    public String contractOperationId() {
        String id = operationId.get();
        return id != null && !id.isBlank() ? id : getName();
    }
}
