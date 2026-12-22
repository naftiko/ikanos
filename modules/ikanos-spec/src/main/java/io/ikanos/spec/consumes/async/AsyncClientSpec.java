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
package io.ikanos.spec.consumes.async;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.kafka.KafkaAuthenticationSpec;

/**
 * A {@code consumes: type: async} entry: the event sources an upstream's local AsyncAPI 3.x
 * document describes (plan item 36). It is never run as such: when the capability loads,
 * {@link io.ikanos.spec.asyncapi.AsyncClientExpander} replaces it with the adapter of its
 * server's protocol, a {@code type: kafka} adapter for {@code kafka} and {@code kafka-secure},
 * a {@code type: http} adapter with WebSocket stream sources for {@code ws} and {@code wss},
 * with one event source per operation it receives. Its {@code events} override the generated
 * sources, each naming its operation with {@code from}.
 */
@JsonDeserialize(using = ValueDeserializer.None.class)
public class AsyncClientSpec extends ClientSpec {

    public static final String TYPE = "async";

    /** {@code perspective}: the document is the upstream's, its {@code send} is a source. */
    public static final String PROVIDER = "provider";

    /** {@code perspective}: the document is written for Ikanos, its {@code receive} is one. */
    public static final String CONSUMER = "consumer";

    private final AtomicReference<String> description = new AtomicReference<>();
    private final AtomicReference<String> spec = new AtomicReference<>();
    private final AtomicReference<String> server = new AtomicReference<>();
    private final AtomicReference<String> perspective = new AtomicReference<>();
    private final AtomicReference<Boolean> tls = new AtomicReference<>();
    private final AtomicReference<Operations> operations = new AtomicReference<>();
    private final AtomicReference<KafkaAuthenticationSpec> authentication =
            new AtomicReference<>();
    private final AtomicReference<Map<String, String>> properties =
            new AtomicReference<>(Map.of());

    public AsyncClientSpec() {
        super(TYPE, null);
    }

    /** Which operations of the document become sources. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public static class Operations {
        private volatile List<String> include = List.of();

        /** @return the {@code operationId}s to import; empty for all */
        public List<String> getInclude() { return include; }
        public void setInclude(List<String> include) {
            this.include = include == null ? List.of() : List.copyOf(include);
        }
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescription() {
        return description.get();
    }

    public void setDescription(String description) {
        this.description.set(description);
    }

    /** @return the local AsyncAPI document, relative to the capability's directory */
    public String getSpec() {
        return spec.get();
    }

    public void setSpec(String spec) {
        this.spec.set(spec);
    }

    /** @return the name of the document's server to read, or {@code null} for its only one */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getServer() {
        return server.get();
    }

    public void setServer(String server) {
        this.server.set(server);
    }

    /** @return {@value #PROVIDER} or {@value #CONSUMER}, or {@code null} for the first */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getPerspective() {
        return perspective.get();
    }

    public void setPerspective(String perspective) {
        this.perspective.set(perspective);
    }

    /**
     * @return whether a Kafka server is reached over TLS although its protocol is {@code kafka},
     *         or {@code null} for as the protocol says ({@code kafka-secure} for TLS)
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getTls() {
        return tls.get();
    }

    public void setTls(Boolean tls) {
        this.tls.set(tls);
    }

    /** @return whether the document is the upstream's own, so its {@code send}s are sources */
    public boolean providerPerspective() {
        return !CONSUMER.equals(perspective.get());
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Operations getOperations() {
        return operations.get();
    }

    public void setOperations(Operations operations) {
        this.operations.set(operations);
    }

    /** @return the SASL authentication of a Kafka server, or {@code null} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public KafkaAuthenticationSpec getAuthentication() {
        return authentication.get();
    }

    public void setAuthentication(KafkaAuthenticationSpec authentication) {
        this.authentication.set(authentication);
    }

    /** @return further Kafka consumer properties of a Kafka server; empty when none */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, String> getProperties() {
        return properties.get();
    }

    public void setProperties(Map<String, String> properties) {
        this.properties.set(properties == null ? Map.of() : Map.copyOf(properties));
    }
}
