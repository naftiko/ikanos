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

import java.util.Map;
import java.util.Properties;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.common.serialization.ByteArrayDeserializer;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.events.BrokerClient;
import io.ikanos.engine.events.BrokerConsumer;
import io.ikanos.spec.consumes.kafka.KafkaAuthenticationSpec;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.events.EventSourceSpec;

/**
 * The {@code consumes: type: kafka} adapter: a Kafka cluster whose topics the events runtime
 * reads as sources ({@link BrokerClient}), one consumer per source. It has no operations.
 *
 * <p>The brokers, the credentials and the further properties are resolved from the bindings
 * once, when the adapter is built, so an unbound one fails the load. Each consumer reads its
 * topic in its group ({@code groupId}, by default {@code ikanos.<namespace>.<source>}) with
 * {@code read_committed} isolation and its offsets committed by the source alone, from the
 * group's committed offsets, else from {@code startFrom}.</p>
 */
public class KafkaClientAdapter extends ClientAdapter implements BrokerClient {

    /** The most records one poll returns: the flows of a batch start before the next poll. */
    static final int MAX_POLL_RECORDS = 100;

    private final Properties base;

    public KafkaClientAdapter(Capability capability, KafkaClientSpec spec) {
        super(capability, spec);
        this.base = connection(spec, capability != null ? capability.getBindings() : null);
    }

    /** The connection properties: brokers, security and the declared ones. */
    static Properties connection(KafkaClientSpec spec, Map<String, Object> bindings) {
        String namespace = spec.getNamespace();
        Properties properties = new Properties();
        spec.getProperties().forEach((name, value) -> properties.put(name,
                resolveFromBindings(namespace, "property '" + name + "'", value, bindings)));
        properties.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, resolveFromBindings(namespace,
                "bootstrapServers", spec.getBootstrapServers(), bindings));
        KafkaAuthenticationSpec authentication = spec.getAuthentication();
        if (authentication == null) {
            properties.put("security.protocol", spec.usesTls() ? "SSL" : "PLAINTEXT");
        } else {
            properties.put("security.protocol", spec.usesTls() ? "SASL_SSL" : "SASL_PLAINTEXT");
            properties.put("sasl.mechanism", authentication.getMechanism());
            String module = KafkaAuthenticationSpec.PLAIN.equals(authentication.getMechanism())
                    ? "org.apache.kafka.common.security.plain.PlainLoginModule"
                    : "org.apache.kafka.common.security.scram.ScramLoginModule";
            properties.put("sasl.jaas.config", module + " required username=\""
                    + jaasQuoted(resolveFromBindings(namespace, "authentication username",
                            authentication.getUsername(), bindings))
                    + "\" password=\"" + jaasQuoted(resolveFromBindings(namespace,
                            "authentication password", authentication.getPassword(), bindings))
                    + "\";");
        }
        return properties;
    }

    /** A value inside a JAAS double-quoted string: its backslashes and quotes escaped. */
    static String jaasQuoted(String value) {
        return value.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /** The consumer properties of one source: the connection's and its group's. */
    Properties consumerProperties(String name, EventDeliverySpec delivery) {
        Properties properties = new Properties();
        properties.putAll(base);
        properties.put(ConsumerConfig.GROUP_ID_CONFIG, delivery.getGroupId() != null
                ? delivery.getGroupId() : "ikanos." + name);
        properties.putIfAbsent(ConsumerConfig.CLIENT_ID_CONFIG, "ikanos-" + name);
        properties.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, "false");
        properties.put(ConsumerConfig.ISOLATION_LEVEL_CONFIG, "read_committed");
        properties.put(ConsumerConfig.AUTO_OFFSET_RESET_CONFIG,
                EventDeliverySpec.EARLIEST.equals(delivery.getStartFrom()) ? "earliest"
                        : "latest");
        properties.putIfAbsent(ConsumerConfig.MAX_POLL_RECORDS_CONFIG,
                String.valueOf(MAX_POLL_RECORDS));
        return properties;
    }

    @Override
    public BrokerConsumer open(String name, EventSourceSpec source) {
        EventDeliverySpec delivery = source.getDelivery();
        KafkaConsumer<byte[], byte[]> consumer = new KafkaConsumer<>(
                consumerProperties(name, delivery), new ByteArrayDeserializer(),
                new ByteArrayDeserializer());
        return new KafkaBrokerConsumer(consumer, delivery.getTopic());
    }

    @Override
    public void start() {
        // Each source opens its consumer when it first reads
    }

    @Override
    public void stop() {
        // Each source closes its consumer when it stops
    }

    @Override
    public ConsumedInvocation prepare(String operationName, Map<String, Object> parameters) {
        return null;
    }

    @Override
    public boolean declaresOperation(String operationName) {
        return false;
    }
}
