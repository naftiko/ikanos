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

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.apache.kafka.clients.consumer.Consumer;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.WakeupException;
import org.apache.kafka.common.header.Header;
import io.ikanos.engine.events.BrokerConsumer;
import io.ikanos.engine.events.BrokerRecord;

/** A Kafka consumer of one topic, as a {@link BrokerConsumer}. */
final class KafkaBrokerConsumer implements BrokerConsumer {

    /** How long closing waits for the group to take the leave. */
    static final Duration CLOSE_TIMEOUT = Duration.ofSeconds(5);

    private final Consumer<byte[], byte[]> consumer;

    KafkaBrokerConsumer(Consumer<byte[], byte[]> consumer, String topic) {
        this.consumer = consumer;
        consumer.subscribe(List.of(topic));
    }

    @Override
    public List<BrokerRecord> poll(Duration timeout) {
        List<BrokerRecord> records = new ArrayList<>();
        for (ConsumerRecord<byte[], byte[]> record : consumer.poll(timeout)) {
            records.add(record(record));
        }
        return records;
    }

    static BrokerRecord record(ConsumerRecord<byte[], byte[]> record) {
        Map<String, String> headers = new LinkedHashMap<>();
        for (Header header : record.headers()) {
            headers.put(header.key(), header.value() == null ? ""
                    : new String(header.value(), StandardCharsets.UTF_8));
        }
        return new BrokerRecord(record.topic(), record.partition(), record.offset(),
                record.key() == null ? null : new String(record.key(), StandardCharsets.UTF_8),
                record.value(), headers, Instant.ofEpochMilli(record.timestamp()));
    }

    @Override
    public void commit(List<BrokerRecord> processed) {
        Map<TopicPartition, OffsetAndMetadata> offsets = offsets(processed);
        try {
            consumer.commitSync(offsets);
        } catch (WakeupException e) {
            // A wakeup meant for a poll that had just returned: the commit was not tried
            consumer.commitSync(offsets);
        } catch (InterruptException e) {
            // A stop that interrupted the commit: tried once more, then the stop goes on
            Thread.interrupted();
            try {
                consumer.commitSync(offsets);
            } finally {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** The offset to commit per partition: one past the last record processed there. */
    static Map<TopicPartition, OffsetAndMetadata> offsets(List<BrokerRecord> processed) {
        Map<TopicPartition, OffsetAndMetadata> offsets = new HashMap<>();
        for (BrokerRecord record : processed) {
            offsets.merge(new TopicPartition(record.topic(), record.partition()),
                    new OffsetAndMetadata(record.offset() + 1),
                    (a, b) -> a.offset() >= b.offset() ? a : b);
        }
        return offsets;
    }

    @Override
    public void wakeup() {
        consumer.wakeup();
    }

    @Override
    public void close() {
        consumer.close(CLOSE_TIMEOUT);
    }
}
