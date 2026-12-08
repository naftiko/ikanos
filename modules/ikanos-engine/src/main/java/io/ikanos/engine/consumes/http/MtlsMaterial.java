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
package io.ikanos.engine.consumes.http;

import java.net.Socket;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.Principal;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.cert.CertificateExpiredException;
import java.security.cert.CertificateNotYetValidException;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import javax.net.ssl.KeyManager;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLEngine;
import javax.net.ssl.TrustManager;
import javax.net.ssl.TrustManagerFactory;
import javax.net.ssl.X509ExtendedKeyManager;
import javax.net.ssl.X509TrustManager;
import org.restlet.Context;
import org.restlet.data.Parameter;
import org.restlet.engine.ssl.SslContextFactory;
import org.restlet.util.Series;
import io.ikanos.engine.util.Pem;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;

/**
 * The TLS material of a consumed HTTP adapter with {@code mtls} authentication (#379): the client
 * certificate it presents during the TLS handshake, and the authorities it trusts beside the
 * JVM's.
 *
 * <p>{@link #load} renders the PEM fields from the capability bindings, never from call
 * parameters, reads and checks them, and builds one {@link SSLContext}. It runs when the adapter
 * is built, so a missing, malformed, mismatched or expired certificate fails the capability
 * before any request is sent. The adapter's Restlet client takes the context through
 * {@link #sslContextFactory()}: each adapter owns its client, so connections presenting this
 * certificate are pooled apart from every other adapter's.</p>
 *
 * <p>The private key is held by the {@link SSLContext} only. Neither the key nor its passphrase
 * is kept as text, logged, or quoted in an error.</p>
 */
public final class MtlsMaterial {

    /**
     * The system property that sets how many days before its expiry a client certificate logs a
     * warning when the capability loads; {@value #DEFAULT_EXPIRY_WARNING_DAYS} by default.
     */
    public static final String EXPIRY_WARNING_DAYS_PROPERTY = "ikanos.mtls.expiryWarningDays";

    /** The default of {@link #EXPIRY_WARNING_DAYS_PROPERTY}. */
    static final int DEFAULT_EXPIRY_WARNING_DAYS = 30;

    /** The alias of the client private key in the in-memory key store. */
    private static final String ALIAS = "client";

    private final String namespace;
    private final X509Certificate certificate;
    private final SSLContext sslContext;

    private MtlsMaterial(String namespace, X509Certificate certificate, SSLContext sslContext) {
        this.namespace = namespace;
        this.certificate = certificate;
        this.sslContext = sslContext;
    }

    /**
     * Renders, reads and checks the material of an {@code mtls} adapter, and builds its context.
     *
     * @param namespace the adapter's namespace, which errors name
     * @param spec the adapter's {@code mtls} authentication
     * @param bindings the capability bindings, may be null
     * @return the material
     * @throws IllegalArgumentException naming the adapter and the field at fault, never a value
     */
    public static MtlsMaterial load(String namespace, ConsumedMtlsAuthenticationSpec spec,
            Map<String, Object> bindings) {
        String where = "consumes '" + namespace + "' mtls";
        Map<String, Object> values = bindings == null ? Map.of() : bindings;
        try {
            List<X509Certificate> chain = Pem.certificates(render(spec.getClientCertificate(),
                    values, "clientCertificate"), "the clientCertificate");
            X509Certificate leaf = chain.get(0);
            checkValidity(leaf);
            PrivateKey key = readKey(spec, values);
            checkKeyMatches(key, leaf.getPublicKey());
            String authoritiesTemplate = spec.getServerCertificateAuthorities();
            List<X509Certificate> authorities = authoritiesTemplate == null ? List.of()
                    : Pem.certificates(
                            render(authoritiesTemplate, values, "serverCertificateAuthorities"),
                            "the serverCertificateAuthorities");
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyManagers(key, chain), trustManagers(authorities), new SecureRandom());
            MtlsMaterial material = new MtlsMaterial(namespace, leaf, context);
            material.warnIfExpiringSoon(Instant.now(), expiryWarningDays());
            return material;
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(where + ": " + e.getMessage(), e.getCause());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(where + ": the TLS context cannot be built ("
                    + e.getClass().getSimpleName() + ")", e);
        }
    }

    /** Renders a field from the bindings: an unbound or blank variable is an error. */
    private static String render(String template, Map<String, Object> values,
            String field) {
        if (template == null || template.isBlank()) {
            throw new IllegalArgumentException("the " + field + " is missing");
        }
        // The message names the field and its variables only, never a value
        String rendered = ConsumedAuthentication.render(template, values, field);
        if (rendered == null || rendered.isBlank()) {
            throw new IllegalArgumentException("the " + field + " renders empty");
        }
        return rendered;
    }

    private static PrivateKey readKey(ConsumedMtlsAuthenticationSpec spec,
            Map<String, Object> values) {
        char[] keyTemplate = spec.getClientPrivateKey();
        char[] passphraseTemplate = spec.getClientPrivateKeyPassphrase();
        char[] passphrase = null;
        try {
            String key = render(keyTemplate == null ? null : new String(keyTemplate), values,
                    "clientPrivateKey");
            if (passphraseTemplate != null) {
                passphrase = render(new String(passphraseTemplate), values,
                        "clientPrivateKeyPassphrase").toCharArray();
            }
            return Pem.privateKey(key, passphrase, "the clientPrivateKey");
        } finally {
            clear(keyTemplate);
            clear(passphraseTemplate);
            clear(passphrase);
        }
    }

    private static void clear(char[] chars) {
        if (chars != null) {
            Arrays.fill(chars, '\0');
        }
    }

    /** An expired certificate, or one not valid yet, would fail every handshake. */
    static void checkValidity(X509Certificate certificate) {
        try {
            certificate.checkValidity();
        } catch (CertificateExpiredException e) {
            throw new IllegalArgumentException("the clientCertificate expired on "
                    + certificate.getNotAfter().toInstant());
        } catch (CertificateNotYetValidException e) {
            throw new IllegalArgumentException("the clientCertificate is not valid before "
                    + certificate.getNotBefore().toInstant());
        }
    }

    /**
     * Checks that the key is the certificate's, by signing a challenge with the key and verifying
     * it with the certificate's public key. Package-private for tests.
     */
    static void checkKeyMatches(PrivateKey key, PublicKey publicKey) {
        String algorithm = switch (key.getAlgorithm()) {
            case "RSA" -> "SHA256withRSA";
            case "EC" -> "SHA256withECDSA";
            case "EdDSA", "Ed25519", "Ed448" -> "EdDSA";
            default -> null;
        };
        if (algorithm == null || !compatible(key.getAlgorithm(), publicKey.getAlgorithm())) {
            throw new IllegalArgumentException("the clientPrivateKey does not match the "
                    + "clientCertificate (a " + key.getAlgorithm() + " key for a "
                    + publicKey.getAlgorithm() + " certificate)");
        }
        try {
            byte[] challenge = new byte[32];
            new SecureRandom().nextBytes(challenge);
            Signature signer = Signature.getInstance(algorithm);
            signer.initSign(key);
            signer.update(challenge);
            byte[] signature = signer.sign();
            Signature verifier = Signature.getInstance(algorithm);
            verifier.initVerify(publicKey);
            verifier.update(challenge);
            if (!verifier.verify(signature)) {
                throw new IllegalArgumentException(
                        "the clientPrivateKey does not match the clientCertificate");
            }
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException(
                    "the clientPrivateKey does not match the clientCertificate");
        }
    }

    private static boolean compatible(String keyAlgorithm, String certificateAlgorithm) {
        return keyAlgorithm.equals(certificateAlgorithm)
                || (isEdDsa(keyAlgorithm) && isEdDsa(certificateAlgorithm));
    }

    private static boolean isEdDsa(String algorithm) {
        return "EdDSA".equals(algorithm) || "Ed25519".equals(algorithm)
                || "Ed448".equals(algorithm);
    }

    /** The key managers presenting {@code chain}, held in an in-memory key store. */
    private static KeyManager[] keyManagers(PrivateKey key, List<X509Certificate> chain)
            throws GeneralSecurityException {
        char[] password = new char[0];
        KeyStore store = KeyStore.getInstance("PKCS12");
        try {
            store.load(null, null);
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException(e);
        }
        store.setKeyEntry(ALIAS, key, password, chain.toArray(new X509Certificate[0]));
        KeyManagerFactory factory =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(store, password);
        for (KeyManager manager : factory.getKeyManagers()) {
            if (manager instanceof X509ExtendedKeyManager x509) {
                return new KeyManager[] {new ClientKeyManager(x509)};
            }
        }
        throw new GeneralSecurityException("no X.509 key manager");
    }

    /**
     * The trust managers: the JVM's, or the JVM's authorities and {@code authorities} together.
     * The server is always verified: the extra authorities join the JVM's anchors, never replace them.
     */
    static TrustManager[] trustManagers(List<X509Certificate> authorities)
            throws GeneralSecurityException {
        if (authorities.isEmpty()) {
            return null; // The JVM's default trust managers
        }
        TrustManagerFactory jvm =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        jvm.init((KeyStore) null);
        KeyStore store = KeyStore.getInstance("PKCS12");
        try {
            store.load(null, null);
        } catch (java.io.IOException e) {
            throw new GeneralSecurityException(e);
        }
        int index = 0;
        for (TrustManager manager : jvm.getTrustManagers()) {
            if (manager instanceof X509TrustManager x509) {
                for (X509Certificate anchor : x509.getAcceptedIssuers()) {
                    store.setCertificateEntry("jvm-" + index++, anchor);
                }
            }
        }
        for (X509Certificate authority : authorities) {
            store.setCertificateEntry("authority-" + index++, authority);
        }
        TrustManagerFactory factory =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory.getTrustManagers();
    }

    private static int expiryWarningDays() {
        String value = System.getProperty(EXPIRY_WARNING_DAYS_PROPERTY);
        if (value == null || value.isBlank()) {
            return DEFAULT_EXPIRY_WARNING_DAYS;
        }
        try {
            return Math.max(0, Integer.parseInt(value.strip()));
        } catch (NumberFormatException e) {
            return DEFAULT_EXPIRY_WARNING_DAYS;
        }
    }

    /**
     * Logs a warning when the certificate expires within {@code days} of {@code now}.
     *
     * @return the warning, or {@code null} when none is due; package-private for tests
     */
    String warnIfExpiringSoon(Instant now, int days) {
        Duration left = Duration.between(now, notAfter());
        if (left.compareTo(Duration.ofDays(days)) > 0) {
            return null;
        }
        String warning = "consumes '" + namespace + "' mtls: the clientCertificate expires on "
                + notAfter() + ", in " + Math.max(0, left.toDays()) + " day(s). Renew it and "
                + "restart the capability before then, or every call to this API will fail.";
        Context.getCurrentLogger().log(Level.WARNING, warning);
        return warning;
    }

    /** @return the adapter's namespace */
    public String getNamespace() {
        return namespace;
    }

    /** @return when the client certificate expires */
    public Instant notAfter() {
        return certificate.getNotAfter().toInstant();
    }

    /** @return the context presenting the client certificate */
    SSLContext sslContext() {
        return sslContext;
    }

    /**
     * @return the factory the adapter's Restlet client builds its TLS context from, set as its
     *         {@code sslContextFactory} context attribute
     */
    public SslContextFactory sslContextFactory() {
        SSLContext context = this.sslContext;
        return new SslContextFactory() {
            @Override
            public SSLContext createSslContext() {
                return context;
            }

            @Override
            public void init(Series<Parameter> parameters) {
                // Built from the capability, not from connector parameters
            }
        };
    }

    /** Never shows the key: only the namespace and the certificate's subject and expiry. */
    @Override
    public String toString() {
        return "MtlsMaterial[" + namespace + ", " + certificate.getSubjectX500Principal()
                + ", notAfter=" + notAfter() + "]";
    }

    /**
     * Presents the client certificate whenever the server asks for one, whatever authorities its
     * request lists: many gateways list none, or not the issuer of the certificate they expect.
     * The JDK still checks that the key fits the signature scheme it negotiates.
     */
    static final class ClientKeyManager extends X509ExtendedKeyManager {

        private final X509ExtendedKeyManager delegate;

        ClientKeyManager(X509ExtendedKeyManager delegate) {
            this.delegate = delegate;
        }

        @Override
        public String chooseClientAlias(String[] keyTypes, Principal[] issuers, Socket socket) {
            return ALIAS;
        }

        @Override
        public String chooseEngineClientAlias(String[] keyTypes, Principal[] issuers,
                SSLEngine engine) {
            return ALIAS;
        }

        @Override
        public String[] getClientAliases(String keyType, Principal[] issuers) {
            return new String[] {ALIAS};
        }

        @Override
        public X509Certificate[] getCertificateChain(String alias) {
            return delegate.getCertificateChain(alias);
        }

        @Override
        public PrivateKey getPrivateKey(String alias) {
            return delegate.getPrivateKey(alias);
        }

        @Override
        public String[] getServerAliases(String keyType, Principal[] issuers) {
            return null; // A client private key, never a server's
        }

        @Override
        public String chooseServerAlias(String keyType, Principal[] issuers, Socket socket) {
            return null;
        }

        @Override
        public String chooseEngineServerAlias(String keyType, Principal[] issuers,
                SSLEngine engine) {
            return null;
        }
    }
}
