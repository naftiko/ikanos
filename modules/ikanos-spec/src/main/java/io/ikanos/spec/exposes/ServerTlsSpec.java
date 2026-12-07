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

import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Exposed Adapter TLS Specification Element.
 *
 * <p>Serves an exposed adapter over HTTPS instead of plain HTTP (#744). The {@code serverCertificate}
 * and {@code serverPrivateKey} are PEM text, usually {@code {{VAR}}} expressions resolved from
 * {@code binds} when the capability starts. Adapters that share an address and port share one
 * listener, so they must declare equal blocks.</p>
 *
 * <p>Properties carry the side of the connection they belong to: {@code server*} for what the
 * adapter presents, {@code client*} (mutual TLS, #1371) for what it expects from callers. Declaring
 * {@code clientCertificateAuthorities} turns on client certificate checks; {@code
 * clientCertificateRequired} says whether a caller without a certificate is refused.</p>
 */
public class ServerTlsSpec {

    /** The default and strictest {@link #getMinVersion() minimum version}. */
    public static final String VERSION_1_3 = "1.3";

    /** The oldest {@link #getMinVersion() minimum version} the schema allows. */
    public static final String VERSION_1_2 = "1.2";

    private final AtomicReference<String> serverCertificate = new AtomicReference<>();

    private final AtomicReference<String> serverPrivateKey = new AtomicReference<>();

    private final AtomicReference<String> minVersion = new AtomicReference<>();

    private final AtomicReference<List<String>> namedGroups = new AtomicReference<>();

    private final AtomicReference<String> clientCertificateAuthorities = new AtomicReference<>();

    private final AtomicReference<Boolean> clientCertificateRequired = new AtomicReference<>();

    public ServerTlsSpec() {}

    public ServerTlsSpec(String serverCertificate, String serverPrivateKey) {
        this.serverCertificate.set(serverCertificate);
        this.serverPrivateKey.set(serverPrivateKey);
    }

    public String getServerCertificate() {
        return serverCertificate.get();
    }

    public void setServerCertificate(String serverCertificate) {
        this.serverCertificate.set(serverCertificate);
    }

    public String getServerPrivateKey() {
        return serverPrivateKey.get();
    }

    public void setServerPrivateKey(String serverPrivateKey) {
        this.serverPrivateKey.set(serverPrivateKey);
    }

    /**
     * @return the declared minimum TLS version, or {@code null} when it is omitted, which means
     *         {@value #VERSION_1_3}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getMinVersion() {
        return minVersion.get();
    }

    public void setMinVersion(String minVersion) {
        this.minVersion.set(minVersion);
    }

    /**
     * @return the declared key exchange groups, most preferred first, or {@code null} for the
     *         runtime's own list
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public List<String> getNamedGroups() {
        return namedGroups.get();
    }

    public void setNamedGroups(List<String> namedGroups) {
        this.namedGroups.set(namedGroups != null ? List.copyOf(namedGroups) : null);
    }

    /**
     * @return the PEM bundle of the authorities that issue the client certificates the adapter
     *         accepts, or {@code null} when callers are not asked for a certificate
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getClientCertificateAuthorities() {
        return clientCertificateAuthorities.get();
    }

    public void setClientCertificateAuthorities(String clientCertificateAuthorities) {
        this.clientCertificateAuthorities.set(clientCertificateAuthorities);
    }

    /**
     * @return whether a caller must present a certificate, or {@code null} when it is omitted,
     *         which means {@code true} once {@code clientCertificateAuthorities} is declared
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public Boolean getClientCertificateRequired() {
        return clientCertificateRequired.get();
    }

    public void setClientCertificateRequired(Boolean clientCertificateRequired) {
        this.clientCertificateRequired.set(clientCertificateRequired);
    }

    /** Whether a caller must present a certificate: the declared value, else {@code true}. */
    public boolean effectiveClientCertificateRequired() {
        Boolean declared = getClientCertificateRequired();
        return declared == null || declared;
    }

    /**
     * Two blocks are equal when they declare the same values as written, so adapters sharing a
     * listener can be checked before any binding is resolved.
     */
    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof ServerTlsSpec that)) {
            return false;
        }
        return Objects.equals(getServerCertificate(), that.getServerCertificate())
                && Objects.equals(getServerPrivateKey(), that.getServerPrivateKey())
                && Objects.equals(effectiveMinVersion(), that.effectiveMinVersion())
                && Objects.equals(getNamedGroups(), that.getNamedGroups())
                && Objects.equals(getClientCertificateAuthorities(),
                        that.getClientCertificateAuthorities())
                && effectiveClientCertificateRequired() == that.effectiveClientCertificateRequired();
    }

    @Override
    public int hashCode() {
        return Objects.hash(getServerCertificate(), getServerPrivateKey(), effectiveMinVersion(),
                getNamedGroups(), getClientCertificateAuthorities(),
                effectiveClientCertificateRequired());
    }

    /** The minimum version in force: the declared one, else {@value #VERSION_1_3}. */
    public String effectiveMinVersion() {
        String declared = getMinVersion();
        return declared != null ? declared : VERSION_1_3;
    }
}
