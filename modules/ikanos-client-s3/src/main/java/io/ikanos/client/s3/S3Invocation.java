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
package io.ikanos.client.s3;

import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;

/**
 * A prepared S3 call: the key, the body and the other templates are rendered, nothing is sent.
 * The client span is named after the S3 operation ({@code S3 GetObject}) and targets the endpoint
 * and the bucket, never the key, which can carry caller data.
 */
final class S3Invocation extends ConsumedInvocation {

    private final S3ClientAdapter adapter;
    private final S3ClientAdapter.Operation operation;
    private final String key;
    private final S3Bodies.Body body;
    private final String contentType;
    private final String continuationToken;

    S3Invocation(S3ClientAdapter adapter, S3ClientAdapter.Operation operation, String key,
            S3Bodies.Body body, String contentType, String continuationToken) {
        this.adapter = adapter;
        this.operation = operation;
        this.key = key;
        this.body = body;
        this.contentType = contentType;
        this.continuationToken = continuationToken;
    }

    S3ClientAdapter.Operation s3Operation() {
        return operation;
    }

    /** @return the rendered key, or prefix for a list */
    String key() {
        return key;
    }

    /** @return the rendered body of a put, or {@code null} */
    S3Bodies.Body body() {
        return body;
    }

    /** @return the rendered contentType, or {@code null} */
    String contentType() {
        return contentType;
    }

    /** @return the rendered continuation token of a list, or {@code null} to start over */
    String continuationToken() {
        return continuationToken;
    }

    @Override
    public String namespace() {
        return adapter.getNamespace();
    }

    @Override
    public ConsumedOperationView operation() {
        return operation.view();
    }

    @Override
    protected ClientSpanDescriptor spanDescriptor() {
        return new ClientSpanDescriptor("S3 " + S3ClientAdapter.sdkOperation(operation.action()),
                adapter.spanTarget());
    }

    @Override
    protected ConsumedResult doInvoke() {
        return adapter.execute(this);
    }
}
