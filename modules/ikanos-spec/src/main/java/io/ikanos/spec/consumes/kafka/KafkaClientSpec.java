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
package io.ikanos.spec.consumes.kafka;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.ikanos.spec.consumes.ClientSpec;

/**
 * A {@code consumes: type: kafka} entry: a Kafka cluster whose topics the capability reads as
 * event sources ({@code events}, {@code delivery.type: kafka}). It has no operations: a flow
 * cannot call it. Its runtime is the optional {@code ikanos-client-kafka} module.
 */
@JsonDeserialize(using = ValueDeserializer.None.class)
public class KafkaClientSpec extends ClientSpec {

    public static final String TYPE = "kafka";

    private final AtomicReference<String> description = new AtomicReference<>();
    private final AtomicReference<String> bootstrapServers = new AtomicReference<>();
    private final AtomicReference<Boolean> tls = new AtomicReference<>();
    private final AtomicReference<KafkaAuthenticationSpec> authentication =
            new AtomicReference<>();
    private final AtomicReference<Map<String, String>> properties =
            new AtomicReference<>(Map.of());

    public KafkaClientSpec() {
        super(TYPE, null);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescription() {
        return description.get();
    }

    public void setDescription(String description) {
        this.description.set(description);
    }

    /** @return the brokers, {@code host:port} separated by commas, possibly a template */
    public String getBootstrapServers() {
        return bootstrapServers.get();
    }

    public void setBootstrapServers(String bootstrapServers) {
        this.bootstrapServers.set(bootstrapServers);
    }

    /** @return whether the connections use TLS, or {@code null} for no */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getTls() {
        return tls.get();
    }

    public void setTls(Boolean tls) {
        this.tls.set(tls);
    }

    /** @return whether the connections use TLS */
    public boolean usesTls() {
        return Boolean.TRUE.equals(tls.get());
    }

    /** @return the SASL authentication, or {@code null} for none */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public KafkaAuthenticationSpec getAuthentication() {
        return authentication.get();
    }

    public void setAuthentication(KafkaAuthenticationSpec authentication) {
        this.authentication.set(authentication);
    }

    /**
     * @return further Kafka consumer properties, by name, each value possibly a template; empty
     *         when none
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, String> getProperties() {
        return properties.get();
    }

    public void setProperties(Map<String, String> properties) {
        this.properties.set(properties == null ? Map.of()
                : Collections.unmodifiableMap(new LinkedHashMap<>(properties)));
    }
}
