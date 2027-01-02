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
package io.ikanos.spec.exposes;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import tools.jackson.databind.annotation.JsonDeserialize;

import io.ikanos.spec.InputParameterMapDeserializer;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;

/**
 * Base Exposed Adapter Specification Element.
 *
 * <h2>Thread safety</h2>
 * Each scalar field is held in an {@link AtomicReference} or {@link AtomicInteger}; the
 * {@code inputParameters} map is a synchronized {@link LinkedHashMap} wrapped in an
 * {@link AtomicReference}. This satisfies SonarQube rule {@code java:S3077}.
 */
@JsonDeserialize(using = ServerSpecDeserializer.class)
public abstract class ServerSpec {

    /** A port that is one whole placeholder, as the schema accepts it. */
    private static final Pattern PORT_TEMPLATE = Pattern.compile("\\{\\{[A-Za-z0-9_.-]+}}");

    private final AtomicReference<String> type = new AtomicReference<>();
    private final AtomicReference<String> address = new AtomicReference<>();
    private final AtomicInteger port = new AtomicInteger();

    /** The placeholder the port comes from, or null for a port written as a number (#1646). */
    private final AtomicReference<String> portTemplate = new AtomicReference<>();
    private final AtomicReference<String> path = new AtomicReference<>();
    private final AtomicReference<List<String>> hosts = new AtomicReference<>(List.of());

    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    @JsonDeserialize(using = InputParameterMapDeserializer.class)
    private final AtomicReference<Map<String, InputParameterSpec>> inputParameters =
            new AtomicReference<>(Collections.synchronizedMap(new LinkedHashMap<>()));

    private final AtomicReference<AuthenticationSpec> authentication = new AtomicReference<>();

    private final AtomicReference<AuthorizationSpec> authorization = new AtomicReference<>();

    /** How many requests the adapter works on at once, or null for the engine's default (#920). */
    private final AtomicReference<Integer> maxRequestsInProgress = new AtomicReference<>();

    private final AtomicReference<ServerTlsSpec> tls = new AtomicReference<>();

    public ServerSpec() {
        this(null, "localhost", 0);
    }

    public ServerSpec(String type) {
        this(type, "localhost", 0);
    }

    public ServerSpec(String type, String address, int port) {
        this.type.set(type);
        this.address.set(address);
        this.port.set(port);
    }

    public String getType() {
        return type.get();
    }

    public void setType(String type) {
        this.type.set(type);
    }

    /**
     * Returns the namespace of this adapter, or {@code null} if the adapter type does not use
     * namespaces. Overridden by concrete subclasses that carry a {@code namespace} field
     * (e.g. {@code RestServerSpec}, {@code McpServerSpec}).
     *
     * <p>Defined here so the generic import resolver can read the namespace without
     * downcasting to a specific subclass.</p>
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getNamespace() {
        return null;
    }

    /**
     * Sets the namespace of this adapter. Overridden by concrete subclasses that carry a
     * {@code namespace} field. The default implementation is a <strong>no-op</strong>.
     *
     * <p><strong>Warning:</strong> callers that need to apply an alias or rename a namespace
     * should use type-discriminating logic (e.g. {@code instanceof RestServerSpec}) and call
     * the subclass setter directly. Calling this base-class method on an adapter type that does
     * not support namespaces (e.g. {@code ControlServerSpec}) will silently discard the value.
     * The import resolver's {@code ExposesImportStrategy} handles this correctly.</p>
     */
    public void setNamespace(String namespace) {
        // no-op — subclasses that support namespace override this
    }

    public String getAddress() {
        return address.get();
    }

    public void setAddress(String address) {
        this.address.set(address);
    }

    /** @return the port, or 0 while {@link #getPortTemplate()} waits for the bindings */
    @JsonIgnore
    public int getPort() {
        return port.get();
    }

    @JsonIgnore
    public void setPort(int port) {
        this.port.set(port);
        this.portTemplate.set(null);
    }

    /**
     * The {@code {{VARIABLE}}} placeholder the port is read from, or {@code null} once the port is
     * a number. The engine replaces it with the bound value at load, through {@link #setPort}.
     */
    @JsonIgnore
    public String getPortTemplate() {
        return portTemplate.get();
    }

    @JsonProperty("port")
    Object getDeclaredPort() {
        String template = portTemplate.get();
        return template != null ? template : (Object) port.get();
    }

    @JsonProperty("port")
    void setDeclaredPort(Object value) {
        if (value == null) {
            setPort(0); // an empty `port:` is no port, as for the int it was before
            return;
        }
        // 3001.0 is a whole number too, for YAML and for the schema
        if (value instanceof Number number && number.doubleValue() == number.intValue()) {
            setPort(number.intValue());
            return;
        }
        String text = String.valueOf(value).strip();
        if (PORT_TEMPLATE.matcher(text).matches()) {
            port.set(0);
            portTemplate.set(text);
            return;
        }
        try {
            setPort(Integer.parseInt(text));
        } catch (NumberFormatException e) {
            throw new IllegalArgumentException("The port '" + text + "' is neither a whole number"
                    + " nor a placeholder such as {{PORT}}.", e);
        }
    }

    /**
     * Returns the mount prefix of this adapter on its listener, or {@code null} for the root.
     * Adapters that share an address and port are told apart by this prefix and by
     * {@link #getHosts()}.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getPath() {
        return path.get();
    }

    public void setPath(String path) {
        this.path.set(path);
    }

    /**
     * Returns the host names this adapter answers on, exact or with one leading {@code *.}
     * wildcard. Entries may be Mustache expressions resolved from the capability bindings. An
     * empty list means any host that no other adapter on the same listener declares.
     */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> getHosts() {
        return hosts.get();
    }

    public void setHosts(List<String> hosts) {
        this.hosts.set(hosts != null
                ? Collections.unmodifiableList(new ArrayList<>(hosts)) : List.of());
    }

    public List<InputParameterSpec> getInputParameters() {
        return List.copyOf(inputParameters.get().values());
    }

    public void setInputParameters(Map<String, InputParameterSpec> params) {
        Map<String, InputParameterSpec> snapshot = Collections.synchronizedMap(
                new LinkedHashMap<>(params != null ? params : Map.of()));
        inputParameters.set(snapshot);
    }

    @JsonInclude(JsonInclude.Include.NON_NULL)
    public AuthenticationSpec getAuthentication() {
        return authentication.get();
    }

    public void setAuthentication(AuthenticationSpec authentication) {
        this.authentication.set(authentication);
    }

    /**
     * @return the scopes or claims a call must carry ({@code authorization}), or {@code null} when
     *         this level declares none.
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public AuthorizationSpec getAuthorization() {
        return authorization.get();
    }

    public void setAuthorization(AuthorizationSpec authorization) {
        this.authorization.set(authorization);
    }

    public Integer getMaxRequestsInProgress() {
        return maxRequestsInProgress.get();
    }

    public void setMaxRequestsInProgress(Integer maxRequestsInProgress) {
        this.maxRequestsInProgress.set(maxRequestsInProgress);
    }

    /**
     * @return the TLS block that serves this adapter over HTTPS, or {@code null} for plain HTTP
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public ServerTlsSpec getTls() {
        return tls.get();
    }

    public void setTls(ServerTlsSpec tls) {
        this.tls.set(tls);
    }

}
