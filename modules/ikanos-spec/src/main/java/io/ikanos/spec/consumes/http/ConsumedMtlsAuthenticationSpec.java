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
package io.ikanos.spec.consumes.http;

import java.util.concurrent.atomic.AtomicReference;

/**
 * Mutual TLS client certificate authentication of a consumed HTTP adapter (#379). The engine
 * presents the client certificate during the TLS handshake with the upstream API: no HTTP header
 * is set. Consumed HTTP adapters only: it can't protect an exposed adapter.
 *
 * <p>Each field is a PEM text, or a {@code binds} reference to one, rendered from the bindings
 * when the capability loads, never from call parameters.</p>
 *
 * <h2>Thread safety</h2>
 * Every field is stored in an {@link AtomicReference}, never {@code volatile} (Sonar
 * {@code java:S3077}), as for {@link BasicAuthenticationSpec}. The {@code char[]} private key
 * and passphrase are defensively cloned on both {@code set} and {@code get}, and no method
 * returns them as a {@code String}, so they never show in a {@code toString()}.
 */
public class ConsumedMtlsAuthenticationSpec extends AuthenticationSpec {

    /** The {@code type} of this authentication. */
    public static final String TYPE = "mtls";

    private final AtomicReference<String> clientCertificate = new AtomicReference<>();
    private final AtomicReference<char[]> clientPrivateKey = new AtomicReference<>();
    private final AtomicReference<char[]> clientPrivateKeyPassphrase = new AtomicReference<>();
    private final AtomicReference<String> serverCertificateAuthorities = new AtomicReference<>();

    public ConsumedMtlsAuthenticationSpec() {
        super(TYPE);
    }

    /** @return the PEM client certificate (or chain), or the template of it */
    public String getClientCertificate() {
        return clientCertificate.get();
    }

    public void setClientCertificate(String clientCertificate) {
        this.clientCertificate.set(clientCertificate);
    }

    /** @return a copy of the PEM private key, or of its template, or {@code null} */
    public char[] getClientPrivateKey() {
        char[] current = clientPrivateKey.get();
        return current == null ? null : current.clone();
    }

    public void setClientPrivateKey(char[] clientPrivateKey) {
        this.clientPrivateKey.set(clientPrivateKey == null ? null : clientPrivateKey.clone());
    }

    /** @return a copy of the passphrase of an encrypted private key, or {@code null} */
    public char[] getClientPrivateKeyPassphrase() {
        char[] current = clientPrivateKeyPassphrase.get();
        return current == null ? null : current.clone();
    }

    public void setClientPrivateKeyPassphrase(char[] clientPrivateKeyPassphrase) {
        this.clientPrivateKeyPassphrase.set(
                clientPrivateKeyPassphrase == null ? null : clientPrivateKeyPassphrase.clone());
    }

    /** @return the PEM certificates of the authorities that verify the server, trusted beside the JVM's anchors, or {@code null} */
    public String getServerCertificateAuthorities() {
        return serverCertificateAuthorities.get();
    }

    public void setServerCertificateAuthorities(String serverCertificateAuthorities) {
        this.serverCertificateAuthorities.set(serverCertificateAuthorities);
    }

}
