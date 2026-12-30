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
import java.util.Properties;
import java.util.concurrent.ExecutionException;
import java.util.function.Function;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.apache.kafka.clients.producer.Producer;
import org.apache.kafka.clients.producer.ProducerConfig;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.KafkaException;
import org.apache.kafka.common.config.ConfigException;
import org.apache.kafka.common.errors.AuthenticationException;
import org.apache.kafka.common.errors.InterruptException;
import org.apache.kafka.common.errors.TimeoutException;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.contract.ContractClientAdapter;

/**
 * Publishes the records of one adapter's operations, through one producer opened at the first
 * publication, so a capability loads while its brokers are down.
 *
 * <p>A publication waits for the brokers' acknowledgement ({@code acks=all}). The producer is
 * idempotent, so its own retries write a record once; a step run again after a crash publishes it
 * again.</p>
 *
 * <p>An idempotent producer whose first connections fail to authenticate never obtains its
 * producer ID, so it publishes nothing more, even once the brokers accept the credentials. A
 * producer that timed out or failed as a whole is therefore replaced at the next publication, and
 * closed once the publications that still use it end.</p>
 */
final class KafkaPublisher {

    /** How long a publication may take to be acknowledged, its retries included. */
    static final int DELIVERY_TIMEOUT_MS = 30_000;

    /** How long a publication waits for the topic's metadata, or for room in the buffer. */
    static final int MAX_BLOCK_MS = 10_000;

    /** How long one attempt waits for the brokers' answer. */
    static final int REQUEST_TIMEOUT_MS = 10_000;

    private static final Logger LOGGER = Logger.getLogger(KafkaPublisher.class.getName());

    private final String namespace;
    private final Properties properties;
    private final Function<Properties, Producer<byte[], byte[]>> producers;

    /** Guards {@link #current}, its {@code users} and {@link #stopped}. */
    private final Object lock = new Object();
    private OpenProducer current;
    private boolean stopped;

    /** An open producer, and how many publications use it. */
    private static final class OpenProducer {

        private final Producer<byte[], byte[]> producer;
        private int users;

        OpenProducer(Producer<byte[], byte[]> producer) {
            this.producer = producer;
        }
    }

    /**
     * @param namespace the adapter's namespace
     * @param connection the adapter's connection properties
     * @param producers opens a producer
     * @throws IllegalArgumentException when the declared properties do not make a valid producer
     */
    KafkaPublisher(String namespace, Properties connection,
            Function<Properties, Producer<byte[], byte[]>> producers) {
        this.namespace = namespace;
        this.properties = properties(namespace, connection);
        this.producers = producers;
    }

    /**
     * The producer properties: the connection's, and what makes a publication acknowledged by all
     * the in-sync replicas and its retries idempotent.
     */
    static Properties properties(String namespace, Properties connection) {
        Properties properties = new Properties();
        properties.putAll(connection);
        properties.put(ProducerConfig.KEY_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        properties.put(ProducerConfig.VALUE_SERIALIZER_CLASS_CONFIG, ByteArraySerializer.class);
        properties.put(ProducerConfig.ACKS_CONFIG, "all");
        properties.put(ProducerConfig.ENABLE_IDEMPOTENCE_CONFIG, "true");
        properties.putIfAbsent(ProducerConfig.CLIENT_ID_CONFIG,
                "ikanos-" + namespace + "-producer");
        properties.putIfAbsent(ProducerConfig.MAX_BLOCK_MS_CONFIG, String.valueOf(MAX_BLOCK_MS));
        properties.putIfAbsent(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG,
                String.valueOf(REQUEST_TIMEOUT_MS));
        String where = "consumes type kafka '" + namespace + "' ";
        ProducerConfig config;
        try {
            config = new ProducerConfig(properties);
        } catch (ConfigException e) {
            throw new IllegalArgumentException(where + "has properties its operations cannot"
                    + " publish with: " + e.getMessage(), e);
        }
        // The producer refuses a delivery timeout shorter than one attempt, but only once opened
        long attempt = config.getLong(ProducerConfig.LINGER_MS_CONFIG)
                + config.getInt(ProducerConfig.REQUEST_TIMEOUT_MS_CONFIG);
        if (!connection.containsKey(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG)) {
            properties.put(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG, String.valueOf(
                    Math.min(Integer.MAX_VALUE, Math.max(DELIVERY_TIMEOUT_MS, attempt))));
        } else if (config.getInt(ProducerConfig.DELIVERY_TIMEOUT_MS_CONFIG) < attempt) {
            throw new IllegalArgumentException(where + "sets delivery.timeout.ms below"
                    + " linger.ms + request.timeout.ms (" + attempt + ")");
        }
        return properties;
    }

    void start() {
        synchronized (lock) {
            stopped = false;
        }
    }

    void stop() {
        OpenProducer open;
        synchronized (lock) {
            stopped = true;
            open = current;
            current = null;
        }
        if (open != null) {
            // Outside the lock: closing waits for the records being sent
            open.producer.close(KafkaBrokerConsumer.CLOSE_TIMEOUT);
        }
    }

    /** Takes the current producer, opened if there is none, until {@link #release}. */
    private OpenProducer acquire() {
        synchronized (lock) {
            if (stopped) {
                throw new IllegalStateException("consumes type kafka '" + namespace
                        + "' is stopped");
            }
            if (current == null) {
                current = new OpenProducer(producers.apply(properties));
            }
            current.users++;
            return current;
        }
    }

    /** Gives a producer back. One no longer current is closed by the last publication using it. */
    private void release(OpenProducer open) {
        synchronized (lock) {
            open.users--;
            if (open == current || open.users > 0) {
                return;
            }
        }
        try {
            // No publication waits for it any more
            open.producer.close(Duration.ZERO);
        } catch (KafkaException e) {
            LOGGER.log(Level.WARNING, e, () -> "consumes type kafka '" + namespace
                    + "' failed to close a producer it replaced");
        }
    }

    /** Has the next publication open another producer. */
    private void retire(OpenProducer open) {
        synchronized (lock) {
            if (current == open) {
                current = null;
            }
        }
    }

    /**
     * Publishes one record and waits for its acknowledgement, at most {@code max.block.ms} and
     * then {@code delivery.timeout.ms}. Called inside the client span by {@link KafkaInvocation}.
     *
     * @throws InterruptedException when interrupted: the record may still be written
     */
    ConsumedResult publish(KafkaOperation operation, ProducerRecord<byte[], byte[]> record)
            throws InterruptedException {
        ContractClientAdapter.traceHeaders().forEach((name, value) -> {
            // The span of this call replaces one the author declared
            record.headers().remove(name);
            record.headers().add(name, value.getBytes(StandardCharsets.UTF_8));
        });
        OpenProducer open;
        try {
            open = acquire();
        } catch (KafkaException e) {
            log(operation, e);
            return KafkaConsumedResult.noProducer(operation.view(), e);
        }
        try {
            return KafkaConsumedResult.published(operation.view(),
                    open.producer.send(record).get());
        } catch (ExecutionException e) {
            if (e.getCause() instanceof TimeoutException
                    || e.getCause() instanceof AuthenticationException) {
                retire(open);
            }
            log(operation, e.getCause());
            return KafkaConsumedResult.failure(operation.view(), e.getCause());
        } catch (InterruptException e) {
            // Kafka's unchecked form, which sets the thread's flag again
            Thread.interrupted();
            throw new InterruptedException(e.getMessage());
        } catch (KafkaException | IllegalStateException e) {
            // Thrown rather than returned: the producer is in a failed state, or closed
            retire(open);
            log(operation, e);
            return KafkaConsumedResult.failure(operation.view(), e);
        } finally {
            release(open);
        }
    }

    private void log(KafkaOperation operation, Throwable cause) {
        LOGGER.log(Level.WARNING, cause, () -> "Kafka operation " + namespace + "."
                + operation.name() + " failed to publish to topic " + operation.topic());
    }
}
