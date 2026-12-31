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
package io.ikanos.spec.consumes.oas;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;
import tools.jackson.databind.ValueDeserializer;
import tools.jackson.databind.annotation.JsonDeserialize;
import io.ikanos.spec.InputParameterMapDeserializer;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.ResiliencySpec;
import io.ikanos.spec.consumes.TunneledClientSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedAuthenticationDeserializer;
import io.ikanos.spec.consumes.http.tunnel.TunnelConfigSpec;

/**
 * A {@code consumes: type: oas} entry: operations of an HTTP API described by a local OpenAPI
 * document (#1417). It is never called as such: when the capability loads,
 * {@link io.ikanos.spec.openapi.OasClientExpander} replaces it with the {@code type: http}
 * adapter the contract describes.
 */
@JsonDeserialize(using = ValueDeserializer.None.class)
public class OasClientSpec extends ClientSpec implements TunneledClientSpec {

    public static final String TYPE = "oas";

    /** {@code descriptions} value: operation and input descriptions stay local (default). */
    public static final String DESCRIPTIONS_LOCAL = "local";

    /** {@code descriptions} value: missing descriptions are filled from the contract. */
    public static final String DESCRIPTIONS_CONTRACT = "contract";

    /** {@code undeclaredInputs} value: inputs the contract does not declare go unreported. */
    public static final String UNDECLARED_IGNORE = "ignore";

    private final AtomicReference<String> description = new AtomicReference<>();
    private final AtomicReference<String> baseUri = new AtomicReference<>();
    private final AtomicReference<String> spec = new AtomicReference<>();
    private final AtomicReference<String> descriptions = new AtomicReference<>();
    private final AtomicReference<String> undeclaredInputs = new AtomicReference<>();
    private final AtomicReference<AuthenticationSpec> authentication = new AtomicReference<>();
    private final AtomicReference<TunnelConfigSpec> tunnel = new AtomicReference<>();
    private final AtomicReference<ResiliencySpec> resiliency = new AtomicReference<>();

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = InputParameterMapDeserializer.class)
    private final AtomicReference<Map<String, InputParameterSpec>> inputParameters =
            new AtomicReference<>(Collections.synchronizedMap(new LinkedHashMap<>()));

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = OasOperationMapDeserializer.class)
    private final Map<String, OasOperationSpec> operations =
            Collections.synchronizedMap(new LinkedHashMap<>());

    public OasClientSpec() {
        super(TYPE, null);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescription() {
        return description.get();
    }

    public void setDescription(String description) {
        this.description.set(description);
    }

    /** @return the declared base URI, or {@code null} to take the contract's first server */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getBaseUri() {
        return baseUri.get();
    }

    public void setBaseUri(String baseUri) {
        this.baseUri.set(baseUri);
    }

    /** @return the local OpenAPI document, relative to the capability's directory */
    public String getSpec() {
        return spec.get();
    }

    public void setSpec(String spec) {
        this.spec.set(spec);
    }

    /** @return {@code local} or {@code contract}, or {@code null} for {@code local} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getDescriptions() {
        return descriptions.get();
    }

    public void setDescriptions(String descriptions) {
        this.descriptions.set(descriptions);
    }

    /** @return {@code warn} or {@code ignore}, or {@code null} for {@code warn} */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getUndeclaredInputs() {
        return undeclaredInputs.get();
    }

    public void setUndeclaredInputs(String undeclaredInputs) {
        this.undeclaredInputs.set(undeclaredInputs);
    }

    /** @return whether inputs the contract does not declare are listed in a warning (#1427) */
    public boolean warnUndeclaredInputs() {
        return !UNDECLARED_IGNORE.equals(undeclaredInputs.get());
    }

    /** @return whether missing descriptions are filled from the contract */
    public boolean contractDescriptions() {
        return DESCRIPTIONS_CONTRACT.equals(descriptions.get());
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public AuthenticationSpec getAuthentication() {
        return authentication.get();
    }

    /** {@code oauth2} reads as the consumed form, which fetches the adapter's own token. */
    @JsonDeserialize(using = ConsumedAuthenticationDeserializer.class)
    public void setAuthentication(AuthenticationSpec authentication) {
        this.authentication.set(authentication);
    }

    @Override
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public TunnelConfigSpec getTunnel() {
        return tunnel.get();
    }

    public void setTunnel(TunnelConfigSpec tunnel) {
        this.tunnel.set(tunnel);
    }

    /** @return how calls that fail for a moment are handled, or {@code null} to send each once */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ResiliencySpec getResiliency() {
        return resiliency.get();
    }

    public void setResiliency(ResiliencySpec resiliency) {
        this.resiliency.set(resiliency);
    }

    /** @return the adapter-level parameters sent on every request */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<InputParameterSpec> getInputParameters() {
        return List.copyOf(inputParameters.get().values());
    }

    public void setInputParameters(Map<String, InputParameterSpec> params) {
        inputParameters.set(Collections.synchronizedMap(
                new LinkedHashMap<>(params != null ? params : Map.of())));
    }

    /** @return the declared operations, keyed by call name */
    public Map<String, OasOperationSpec> getOperations() {
        return operations;
    }

    public void setOperations(Map<String, OasOperationSpec> values) {
        synchronized (operations) {
            operations.clear();
            if (values != null) {
                values.forEach((name, operation) -> {
                    operation.setName(name);
                    operations.put(name, operation);
                });
            }
        }
    }
}
