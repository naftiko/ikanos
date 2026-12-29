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

import org.apache.kafka.clients.producer.ProducerRecord;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Outcome;
import io.ikanos.engine.observability.OtelNullSafety;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.api.trace.Span;
import io.opentelemetry.api.trace.StatusCode;

/**
 * One prepared publication: the record is built, and nothing is sent until {@link #invoke()}.
 *
 * <p>The client span carries the OpenTelemetry messaging attributes, never the key, a header or
 * the value.</p>
 */
final class KafkaInvocation extends ConsumedInvocation {

    static final AttributeKey<String> ATTR_SYSTEM = AttributeKey.stringKey("messaging.system");
    static final AttributeKey<String> ATTR_DESTINATION =
            AttributeKey.stringKey("messaging.destination.name");
    static final AttributeKey<String> ATTR_OPERATION =
            AttributeKey.stringKey("messaging.operation.type");

    private final String namespace;
    private final KafkaPublisher publisher;
    private final KafkaOperation operation;
    private final ProducerRecord<byte[], byte[]> record;

    KafkaInvocation(String namespace, KafkaPublisher publisher, KafkaOperation operation,
            ProducerRecord<byte[], byte[]> record) {
        this.namespace = namespace;
        this.publisher = publisher;
        this.operation = operation;
        this.record = record;
    }

    @Override
    public String namespace() {
        return namespace;
    }

    @Override
    public ConsumedOperationView operation() {
        return operation.view();
    }

    @Override
    protected ClientSpanDescriptor spanDescriptor() {
        return new ClientSpanDescriptor("SEND", "kafka://" + operation.topic());
    }

    @Override
    protected ConsumedResult doInvoke() throws InterruptedException {
        Span span = Span.current();
        span.setAttribute(OtelNullSafety.nonNullStringKey(ATTR_SYSTEM), "kafka");
        span.setAttribute(OtelNullSafety.nonNullStringKey(ATTR_DESTINATION), operation.topic());
        span.setAttribute(OtelNullSafety.nonNullStringKey(ATTR_OPERATION), "send");
        return publisher.publish(operation, record);
    }

    /**
     * Marks the span as failed on an error. The HTTP status attribute the default sets would
     * mislabel a publication.
     */
    @Override
    protected void annotateSpan(Span span, ConsumedResult result) {
        if (result.outcome() != Outcome.SUCCESS) {
            span.setStatus(StatusCode.ERROR, "status " + result.status());
        }
    }
}
