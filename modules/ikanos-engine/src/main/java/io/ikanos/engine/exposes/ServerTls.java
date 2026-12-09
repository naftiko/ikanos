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
package io.ikanos.engine.exposes;

import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.X509Certificate;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import javax.net.ssl.SSLContext;
import io.ikanos.engine.util.Pem;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.Secrets;
import io.ikanos.spec.exposes.ServerTlsSpec;

/**
 * The TLS an exposed listener serves with (#744), resolved and checked once, when the adapter is
 * built: the certificate chain and private key rendered from the bindings and parsed, the TLS
 * versions the minimum version allows, and the key exchange groups, checked against the ones the
 * Java runtime supports, since the runtime silently ignores a name it does not know.
 *
 * <p>With {@code clientCertificateAuthorities} (#1371) the listener also asks callers for a
 * certificate and verifies it against those authorities only, in a trust store of their own: the
 * JVM's trust store, which holds the public web's authorities, never decides who may call.</p>
 *
 * <p>Errors name the adapter and the field, never a rendered value: the key is a secret, and a
 * certificate value may be one too when a binding is misplaced.</p>
 */
public final class ServerTls {

    private static final String KEY_ALIAS = "ikanos";

    private final ServerTlsSpec spec;

    private final KeyStore keyStore;

    private final char[] keyPassword;

    private final List<String> protocols;

    private final List<String> namedGroups;

    private final KeyStore clientTrustStore;

    private final boolean clientCertificateRequired;

    private ServerTls(ServerTlsSpec spec, KeyStore keyStore, char[] keyPassword,
            List<String> protocols, List<String> namedGroups, KeyStore clientTrustStore,
            boolean clientCertificateRequired) {
        this.spec = spec;
        this.keyStore = keyStore;
        this.keyPassword = keyPassword;
        this.protocols = protocols;
        this.namedGroups = namedGroups;
        this.clientTrustStore = clientTrustStore;
        this.clientCertificateRequired = clientCertificateRequired;
    }

    /**
     * Resolves a {@code tls} block against the capability's bindings.
     *
     * @param spec the adapter's {@code tls} block
     * @param bindings the capability's bindings, may be null
     * @param adapter how errors name the adapter, such as "the rest adapter 'shop' on port 8443"
     * @return the resolved TLS configuration
     * @throws IllegalArgumentException when a value is missing, unbound or malformed, naming the
     *         field and the variables, never a value
     */
    public static ServerTls resolve(ServerTlsSpec spec, Map<String, Object> bindings,
            String adapter) {
        Map<String, Object> values = bindings != null ? bindings : Map.of();
        String certificatePem = render("serverCertificate", spec.getServerCertificate(), values, adapter);
        String privateKeyPem = render("serverPrivateKey", spec.getServerPrivateKey(), values, adapter);
        List<X509Certificate> chain =
                parseCertificates("serverCertificate", certificatePem, adapter);
        PrivateKey key = parsePrivateKey(privateKeyPem, adapter);
        requireMatchingKey(chain.get(0).getPublicKey(), key, adapter);
        char[] password = newKeyPassword();
        KeyStore store = newKeyStore(key, password, chain, adapter);
        return new ServerTls(spec, store, password, protocols(spec, adapter),
                namedGroups(spec.getNamedGroups(), adapter),
                clientTrustStore(spec, values, adapter),
                spec.effectiveClientCertificateRequired());
    }

    /** @return the block this configuration was resolved from */
    public ServerTlsSpec getSpec() {
        return spec;
    }

    /** @return the TLS protocol names the listener enables, such as {@code TLSv1.3} */
    public List<String> getProtocols() {
        return protocols;
    }

    /** @return the key exchange groups the listener offers, or {@code null} for the runtime's */
    public List<String> getNamedGroups() {
        return namedGroups;
    }

    /**
     * @return whether callers are asked for a certificate, which is whether
     *         {@code clientCertificateAuthorities} is declared
     */
    public boolean isMutual() {
        return clientTrustStore != null;
    }

    /** @return whether a caller without a certificate is refused; meaningful when mutual */
    public boolean isClientCertificateRequired() {
        return clientCertificateRequired;
    }

    /**
     * @return the in-memory trust store holding the authorities of the client certificates, or
     *         {@code null} when callers are not asked for a certificate
     */
    KeyStore getClientTrustStore() {
        return clientTrustStore;
    }

    /** @return the in-memory key store holding the private key and certificate chain */
    KeyStore getKeyStore() {
        return keyStore;
    }

    /** @return the random password protecting the key in {@link #getKeyStore()} */
    char[] getKeyPassword() {
        return keyPassword.clone();
    }

    /** @return the Restlet SSL context factory serving this configuration */
    ServerSslContextFactory newSslContextFactory() {
        return new ServerSslContextFactory(this);
    }

    /**
     * Renders a field of the block, failing like a credential would (#856, #1064): a variable
     * naming a whole bind namespace, a blank result, or any unbound or blank variable.
     */
    static String render(String field, String template, Map<String, Object> values,
            String adapter) {
        String where = "The tls." + field + " of " + adapter;
        if (template == null || template.isBlank()) {
            throw new IllegalArgumentException(where + " is missing.");
        }
        List<String> namespaces = Resolver.namespaceVariables(template, values);
        if (!namespaces.isEmpty()) {
            throw new IllegalArgumentException(where + " "
                    + Resolver.describeNamespaceVariables(namespaces) + ".");
        }
        String resolved = Secrets.resolve(template, values);
        List<String> empty = Resolver.emptyVariables(template, values);
        if (resolved != null && !resolved.isBlank() && empty.isEmpty()) {
            return resolved;
        }
        throw new IllegalArgumentException(where
                + (resolved == null || resolved.isBlank() ? " is empty" : " has an empty part")
                + (empty.isEmpty() ? ""
                        : ": bind " + String.join(", ", empty) + " to a non-empty value")
                + ".");
    }

    /** Reads the certificates of a tls field with {@link Pem}, which the consumed {@code mtls} material shares. */
    static List<X509Certificate> parseCertificates(String field, String pem, String adapter) {
        return Pem.certificates(pem, "The tls." + field + " of " + adapter);
    }

    /** Reads the key with {@link Pem}: PKCS#8 only, a PKCS#1 or SEC1 key is refused with the fix. */
    static PrivateKey parsePrivateKey(String pem, String adapter) {
        return Pem.privateKey(pem, null, "The tls.serverPrivateKey of " + adapter);
    }

    /**
     * Builds the trust store of the client certificate authorities, or returns {@code null} when
     * the block does not declare any. A {@code clientCertificateRequired} without authorities
     * has nothing to require.
     */
    static KeyStore clientTrustStore(ServerTlsSpec spec, Map<String, Object> values,
            String adapter) {
        if (spec.getClientCertificateAuthorities() == null) {
            if (spec.getClientCertificateRequired() != null) {
                throw new IllegalArgumentException("The tls.clientCertificateRequired of " + adapter
                        + " needs tls.clientCertificateAuthorities: without them callers are not"
                        + " asked for a certificate.");
            }
            return null;
        }
        String pem = render("clientCertificateAuthorities",
                spec.getClientCertificateAuthorities(), values, adapter);
        List<X509Certificate> authorities =
                parseCertificates("clientCertificateAuthorities", pem, adapter);
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            int index = 0;
            for (X509Certificate authority : authorities) {
                store.setCertificateEntry("client-ca-" + index++, authority);
            }
            return store;
        } catch (GeneralSecurityException | java.io.IOException e) {
            throw new IllegalArgumentException("The tls.clientCertificateAuthorities of " + adapter
                    + " cannot be trusted: " + e.getClass().getSimpleName(), e);
        }
    }

    /**
     * Checks that the key belongs to the first certificate, with the check {@link Pem} shares, so
     * a key of another certificate, or of a type the check does not support, fails the start
     * rather than every handshake.
     */
    static void requireMatchingKey(PublicKey publicKey, PrivateKey privateKey, String adapter) {
        String what = "The tls.serverPrivateKey of " + adapter;
        Pem.requireMatchingKey(privateKey, publicKey, what,
                what + " does not belong to the first certificate of tls.serverCertificate");
    }

    private static char[] newKeyPassword() {
        byte[] random = new byte[24];
        new SecureRandom().nextBytes(random);
        return Base64.getEncoder().encodeToString(random).toCharArray();
    }

    private static KeyStore newKeyStore(PrivateKey key, char[] password,
            List<X509Certificate> chain, String adapter) {
        try {
            KeyStore store = KeyStore.getInstance("PKCS12");
            store.load(null, null);
            store.setKeyEntry(KEY_ALIAS, key, password, chain.toArray(new Certificate[0]));
            return store;
        } catch (GeneralSecurityException | java.io.IOException e) {
            throw new IllegalArgumentException("The tls block of " + adapter
                    + " cannot hold its key and certificates: " + e.getClass().getSimpleName(), e);
        }
    }

    /** The protocols the minimum version allows, most recent first. */
    static List<String> protocols(ServerTlsSpec spec, String adapter) {
        String version = spec.effectiveMinVersion();
        return switch (version) {
            case ServerTlsSpec.VERSION_1_3 -> List.of("TLSv1.3");
            case ServerTlsSpec.VERSION_1_2 -> List.of("TLSv1.3", "TLSv1.2");
            default -> throw new IllegalArgumentException("The tls.minVersion of " + adapter
                    + " is '" + version + "'; use '" + ServerTlsSpec.VERSION_1_3 + "' or '"
                    + ServerTlsSpec.VERSION_1_2 + "'.");
        };
    }

    /**
     * Checks the declared groups against the ones the runtime supports, case aside, and returns
     * them spelled as the runtime spells them. The runtime accepts any name and ignores the ones
     * it does not know, so an unsupported group would otherwise be dropped without a word.
     */
    static List<String> namedGroups(List<String> declared, String adapter) {
        if (declared == null) {
            return null;
        }
        Map<String, String> supported = new LinkedHashMap<>();
        for (String group : supportedNamedGroups()) {
            supported.put(group.toLowerCase(Locale.ROOT), group);
        }
        List<String> result = new ArrayList<>();
        List<String> unknown = new ArrayList<>();
        for (String group : declared) {
            String match = group != null ? supported.get(group.toLowerCase(Locale.ROOT)) : null;
            if (match != null) {
                result.add(match);
            } else {
                unknown.add(String.valueOf(group));
            }
        }
        if (!unknown.isEmpty()) {
            throw new IllegalArgumentException("The tls.namedGroups of " + adapter + " lists "
                    + String.join(", ", unknown) + ", which this Java runtime ("
                    + Runtime.version() + ") does not support. Supported groups: "
                    + String.join(", ", supported.values()) + ".");
        }
        return List.copyOf(result);
    }

    static List<String> supportedNamedGroups() {
        try {
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, null, null);
            String[] groups = context.getSupportedSSLParameters().getNamedGroups();
            return groups != null ? List.of(groups) : List.of();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("No TLS implementation is available", e);
        }
    }
}
