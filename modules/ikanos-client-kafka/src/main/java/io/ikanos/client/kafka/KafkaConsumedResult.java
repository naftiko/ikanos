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
package io.ikanos.client.kafka;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.apache.kafka.clients.producer.RecordMetadata;
import org.apache.kafka.common.errors.RecordTooLargeException;
import org.apache.kafka.common.errors.TimeoutException;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.util.OperationStepExecutor.BinarySizeExceededException;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The result of one publication: where the brokers wrote the record, as
 * {@code {topic, partition, offset, timestamp}}, or an HTTP-equivalent status, a generic reason
 * and no body.
 */
final class KafkaConsumedResult implements ConsumedResult {

    private final ConsumedOperationView operation;
    private final JsonNode document;
    private final int status;
    private final String reason;
    private final Throwable cause;
    private final boolean unreachable;

    private KafkaConsumedResult(ConsumedOperationView operation, JsonNode document, int status,
            String reason, Throwable cause, boolean unreachable) {
        this.operation = operation;
        this.document = document;
        this.status = status;
        this.reason = reason;
        this.cause = cause;
        this.unreachable = unreachable;
    }

    static KafkaConsumedResult published(ConsumedOperationView operation,
            RecordMetadata metadata) {
        ObjectNode document = IkanosMappers.json().createObjectNode();
        document.put("topic", metadata.topic());
        document.put("partition", metadata.partition());
        document.put("offset", metadata.offset());
        document.put("timestamp", metadata.timestamp());
        return new KafkaConsumedResult(operation, document, 200, "OK", null, false);
    }

    /**
     * Maps a failed publication to a status: 504 when the brokers did not acknowledge the record
     * in time, which leaves open whether they wrote it, 413 for a record larger than the producer
     * or the topic accepts, and 502 for anything else (authentication, authorization, ...), a
     * problem for the operator or the author, not the caller.
     */
    static KafkaConsumedResult failure(ConsumedOperationView operation, Throwable cause) {
        if (cause instanceof TimeoutException) {
            return new KafkaConsumedResult(operation, null, 504,
                    "The brokers did not acknowledge the record in time", cause, true);
        }
        if (cause instanceof RecordTooLargeException) {
            return new KafkaConsumedResult(operation, null, 413, "The record is too large", cause,
                    false);
        }
        return new KafkaConsumedResult(operation, null, 502, "The record could not be published",
                cause, false);
    }

    /** No producer could be opened, as when no broker address resolves: 502, unreachable. */
    static KafkaConsumedResult noProducer(ConsumedOperationView operation, Throwable cause) {
        return new KafkaConsumedResult(operation, null, 502, "The brokers cannot be reached",
                cause, true);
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
        return reason;
    }

    @Override
    public Throwable failureCause() {
        return cause;
    }

    @Override
    public String stepOutcome() {
        return unreachable ? "unreachable" : null;
    }

    @Override
    public boolean hasBody() {
        return document != null;
    }

    @Override
    public String mediaType() {
        return document != null ? "application/json" : null;
    }

    @Override
    public String text() {
        return document != null ? document.toString() : null;
    }

    @Override
    public JsonNode document() {
        return document;
    }

    @Override
    public boolean nativeDocument() {
        return true;
    }

    @Override
    public byte[] bytes(long maxBytes) throws IOException {
        if (document == null) {
            return null;
        }
        byte[] bytes = text().getBytes(StandardCharsets.UTF_8);
        if (bytes.length > maxBytes) {
            throw new BinarySizeExceededException(bytes.length, maxBytes);
        }
        return bytes;
    }

    @Override
    public ConsumedOperationView operation() {
        return operation;
    }
}
