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
package io.ikanos.engine.consumes;

import tools.jackson.databind.JsonNode;

/** An answer without a body, which counts its releases. */
class StubResult implements ConsumedResult {

    private final int status;
    private final Throwable cause;
    private String retryAfter;
    int releases;

    StubResult(int status) {
        this(status, null);
    }

    StubResult(int status, Throwable cause) {
        this.status = status;
        this.cause = cause;
    }

    StubResult retryAfter(String value) {
        retryAfter = value;
        return this;
    }

    @Override
    public Outcome outcome() {
        return Outcome.fromHttpStatus(status);
    }

    @Override
    public int status() {
        return status;
    }

    @Override
    public String reason() {
        return null;
    }

    @Override
    public Throwable failureCause() {
        return cause;
    }

    @Override
    public String header(String name) {
        return "Retry-After".equals(name) ? retryAfter : null;
    }

    @Override
    public boolean hasBody() {
        return false;
    }

    @Override
    public String mediaType() {
        return null;
    }

    @Override
    public String text() {
        return null;
    }

    @Override
    public JsonNode document() {
        return null;
    }

    @Override
    public byte[] bytes(long maxBytes) {
        return null;
    }

    @Override
    public ConsumedOperationView operation() {
        return ConsumedOperationView.NONE;
    }

    @Override
    public void release() {
        releases++;
    }
}
