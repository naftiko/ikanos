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
package io.ikanos.engine.util;

import java.io.IOException;
import java.nio.charset.StandardCharsets;

import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Freshness;
import io.ikanos.engine.consumes.Outcome;
import tools.jackson.databind.JsonNode;

/**
 * The result of a call step that projects its own answer ({@code outputParameters} on the step,
 * #1463): the live call's status, outcome and headers, with the projected value as its JSON body.
 * It replaces the live result as the run's last result, so a unit without {@code mappings} answers
 * the projection, and a durable run journals it as the response, which a restart restores.
 */
final class ProjectedResult implements ConsumedResult {

    private final ConsumedResult live;
    private final JsonNode body;

    /**
     * @param live the call's live result, whose body was already read
     * @param projected the projected value, JSON {@code null} when a selection kept nothing,
     *        which is answered as {@code null}, as a call-mode unit answers it (#1104);
     *        {@code null} or missing for no body
     */
    ProjectedResult(ConsumedResult live, JsonNode projected) {
        this.live = live;
        this.body = projected == null || projected.isMissingNode() ? null : projected;
    }

    @Override
    public Outcome outcome() {
        return live.outcome();
    }

    @Override
    public int status() {
        return live.status();
    }

    @Override
    public String reason() {
        return live.reason();
    }

    @Override
    public String stepOutcome() {
        return live.stepOutcome();
    }

    @Override
    public boolean hasBody() {
        return body != null;
    }

    @Override
    public String mediaType() {
        return body != null ? "application/json" : null;
    }

    @Override
    public String text() {
        return body != null ? body.toString() : null;
    }

    @Override
    public JsonNode document() {
        return body;
    }

    /** The body is the projected tree: reparsing its text would round its decimals. */
    @Override
    public boolean nativeDocument() {
        return true;
    }

    @Override
    public byte[] bytes(long maxBytes) throws IOException {
        if (body == null) {
            return null;
        }
        byte[] bytes = body.toString().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new OperationStepExecutor.BinarySizeExceededException(bytes.length, maxBytes);
        }
        return bytes;
    }

    /** The projection is the answer: no operation output parameters apply to it again. */
    @Override
    public ConsumedOperationView operation() {
        return ConsumedOperationView.NONE;
    }

    @Override
    public void release() {
        live.release();
    }

    @Override
    public String header(String name) {
        return live.header(name);
    }

    @Override
    public Freshness freshness() {
        return live.freshness();
    }
}
