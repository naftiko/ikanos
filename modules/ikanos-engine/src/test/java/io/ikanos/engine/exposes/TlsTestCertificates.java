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

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;

/**
 * Self-signed server certificates for the HTTPS tests (#744), made by the JDK's {@code keytool}
 * when the tests run, so no private key is committed and no dependency is added. Each key type
 * is made once per test run. The certificates name {@code localhost} and {@code 127.0.0.1}.
 */
final class TlsTestCertificates {

    private static final char[] STORE_PASSWORD = "changeit".toCharArray();

    private static final Map<String, Identity> CACHE = new HashMap<>();

    private TlsTestCertificates() {}

    /** A certificate and its key, as PEM text and as Java objects. */
    record Identity(String certificatePem, String privateKeyPem, X509Certificate certificate,
            PrivateKey privateKey) {

        /** @return a client context that trusts this certificate and nothing else */
        SSLContext trustingContext() throws Exception {
            KeyStore trust = KeyStore.getInstance("PKCS12");
            trust.load(null, null);
            trust.setCertificateEntry("server", certificate);
            TrustManagerFactory factory =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            factory.init(trust);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(null, factory.getTrustManagers(), null);
            return context;
        }

        /**
         * @return a client context that presents this identity as its client certificate and
         *         trusts {@code server} as the server's certificate
         */
        SSLContext presentingContext(Identity server) throws Exception {
            KeyStore keys = KeyStore.getInstance("PKCS12");
            keys.load(null, null);
            char[] password = "client".toCharArray();
            keys.setKeyEntry("client", privateKey, password,
                    new java.security.cert.Certificate[] {certificate});
            KeyManagerFactory keyFactory =
                    KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
            keyFactory.init(keys, password);
            KeyStore trust = KeyStore.getInstance("PKCS12");
            trust.load(null, null);
            trust.setCertificateEntry("server", server.certificate());
            TrustManagerFactory trustFactory =
                    TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
            trustFactory.init(trust);
            SSLContext context = SSLContext.getInstance("TLS");
            context.init(keyFactory.getKeyManagers(), trustFactory.getTrustManagers(), null);
            return context;
        }
    }

    /** @return an EC P-256 certificate, the same one on every call */
    static synchronized Identity ec() {
        return CACHE.computeIfAbsent("ec", k -> generate("ec", List.of("-keyalg", "EC",
                "-groupname", "secp256r1", "-sigalg", "SHA256withECDSA")));
    }

    /** @return another EC P-256 certificate, with a different key than {@link #ec()} */
    static synchronized Identity otherEc() {
        return CACHE.computeIfAbsent("other-ec", k -> generate("other-ec", List.of("-keyalg",
                "EC", "-groupname", "secp256r1", "-sigalg", "SHA256withECDSA")));
    }

    /** @return an RSA 2048 certificate, the same one on every call */
    static synchronized Identity rsa() {
        return CACHE.computeIfAbsent("rsa", k -> generate("rsa", List.of("-keyalg", "RSA",
                "-keysize", "2048", "-sigalg", "SHA256withRSA")));
    }

    /** @return an RSASSA-PSS 2048 certificate, the same one on every call */
    static synchronized Identity rsaPss() {
        return CACHE.computeIfAbsent("rsa-pss", k -> generate("rsa-pss", List.of("-keyalg",
                "RSASSA-PSS", "-keysize", "2048", "-sigalg", "RSASSA-PSS")));
    }

    /** @return another RSASSA-PSS 2048 certificate, with a different key than {@link #rsaPss()} */
    static synchronized Identity otherRsaPss() {
        return CACHE.computeIfAbsent("other-rsa-pss", k -> generate("other-rsa-pss",
                List.of("-keyalg", "RSASSA-PSS", "-keysize", "2048", "-sigalg", "RSASSA-PSS")));
    }

    private static Identity generate(String name, List<String> keyOptions) {
        Path directory = null;
        try {
            directory = Files.createTempDirectory("ikanos-tls-" + name);
            Path store = directory.resolve("server.p12");
            List<String> command = new java.util.ArrayList<>(List.of(
                    Path.of(System.getProperty("java.home"), "bin", "keytool").toString(),
                    "-genkeypair", "-alias", "server", "-dname", "CN=localhost",
                    "-ext", "SAN=dns:localhost,ip:127.0.0.1", "-validity", "2",
                    "-storetype", "PKCS12", "-keystore", store.toString(),
                    "-storepass", new String(STORE_PASSWORD),
                    "-keypass", new String(STORE_PASSWORD), "-noprompt"));
            command.addAll(keyOptions);
            Process process = new ProcessBuilder(command).redirectErrorStream(true).start();
            String output;
            try (InputStream out = process.getInputStream()) {
                output = new String(out.readAllBytes(), StandardCharsets.UTF_8);
            }
            if (!process.waitFor(60, TimeUnit.SECONDS) || process.exitValue() != 0) {
                throw new IllegalStateException("keytool failed: " + output);
            }
            KeyStore keyStore = KeyStore.getInstance("PKCS12");
            try (InputStream in = Files.newInputStream(store)) {
                keyStore.load(in, STORE_PASSWORD);
            }
            PrivateKey key = (PrivateKey) keyStore.getKey("server", STORE_PASSWORD);
            X509Certificate certificate = (X509Certificate) keyStore.getCertificate("server");
            return new Identity(pem("CERTIFICATE", certificate.getEncoded()),
                    pem("PRIVATE KEY", key.getEncoded()), certificate, key);
        } catch (Exception e) {
            throw new IllegalStateException("Cannot make a test certificate", e);
        } finally {
            delete(directory);
        }
    }

    static String pem(String type, byte[] der) {
        String body = Base64.getMimeEncoder(64, "\n".getBytes(StandardCharsets.US_ASCII))
                .encodeToString(der);
        return "-----BEGIN " + type + "-----\n" + body + "\n-----END " + type + "-----\n";
    }

    private static void delete(Path directory) {
        if (directory == null) {
            return;
        }
        try (Stream<Path> paths = Files.walk(directory)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> path.toFile().delete());
        } catch (IOException ignored) {
            // A temporary directory left behind is harmless
        }
    }
}
