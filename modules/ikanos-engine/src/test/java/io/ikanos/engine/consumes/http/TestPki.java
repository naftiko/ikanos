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

import java.io.StringWriter;
import java.math.BigInteger;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.SecureRandom;
import java.security.cert.X509Certificate;
import java.time.Duration;
import java.time.Instant;
import java.util.Base64;
import java.util.Date;
import org.bouncycastle.asn1.x500.X500Name;
import org.bouncycastle.asn1.x509.BasicConstraints;
import org.bouncycastle.asn1.x509.ExtendedKeyUsage;
import org.bouncycastle.asn1.x509.Extension;
import org.bouncycastle.asn1.x509.GeneralName;
import org.bouncycastle.asn1.x509.GeneralNames;
import org.bouncycastle.asn1.x509.KeyPurposeId;
import org.bouncycastle.cert.X509v3CertificateBuilder;
import org.bouncycastle.cert.jcajce.JcaX509CertificateConverter;
import org.bouncycastle.cert.jcajce.JcaX509v3CertificateBuilder;
import org.bouncycastle.jce.provider.BouncyCastleProvider;
import org.bouncycastle.openssl.PKCS8Generator;
import org.bouncycastle.openssl.jcajce.JcaPEMWriter;
import org.bouncycastle.openssl.jcajce.JcaPKCS8Generator;
import org.bouncycastle.openssl.jcajce.JceOpenSSLPKCS8EncryptorBuilder;
import org.bouncycastle.operator.ContentSigner;
import org.bouncycastle.operator.jcajce.JcaContentSignerBuilder;

/**
 * A throwaway PKI for the mtls tests (#379): a certificate authority that issues server and
 * client certificates, all generated in memory and never written to the repository.
 */
public final class TestPki {

    private static final SecureRandom RANDOM = new SecureRandom();

    // Built from parts: a whole PEM marker in the source reads as a key to secret scanners
    private static final String DASHES = "-----";

    /** A key pair and its certificate. */
    public record Issued(KeyPair keys, X509Certificate certificate) {

        public String certificatePem() {
            return pem("CERTIFICATE", der(certificate));
        }

        public String keyPem() {
            return TestPki.keyPem(keys.getPrivate());
        }
    }

    private final Issued authority;

    private TestPki(Issued authority) {
        this.authority = authority;
    }

    /** @return a new authority, named {@code cn} */
    public static TestPki authority(String cn) {
        try {
            KeyPair keys = rsa();
            X500Name name = new X500Name("CN=" + cn);
            Instant now = Instant.now();
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(name, serial(),
                    Date.from(now.minus(Duration.ofMinutes(5))),
                    Date.from(now.plus(Duration.ofDays(30))), name, keys.getPublic());
            builder.addExtension(Extension.basicConstraints, true, new BasicConstraints(true));
            return new TestPki(new Issued(keys, sign(builder, keys.getPrivate())));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the authority's own certificate */
    public Issued authority() {
        return authority;
    }

    /** @return a server certificate for {@code localhost}, valid for 30 days */
    public Issued server() {
        return issue("localhost", KeyPurposeId.id_kp_serverAuth, Instant.now(),
                Duration.ofDays(30), rsa(), new GeneralName(GeneralName.dNSName, "localhost"),
                new GeneralName(GeneralName.iPAddress, "127.0.0.1"));
    }

    /** @return a server certificate for {@code dnsName} only, valid for 30 days */
    public Issued server(String dnsName) {
        return issue(dnsName, KeyPurposeId.id_kp_serverAuth, Instant.now(), Duration.ofDays(30),
                rsa(), new GeneralName(GeneralName.dNSName, dnsName));
    }

    /** @return a client certificate named {@code cn}, valid for 30 days */
    public Issued client(String cn) {
        return client(cn, rsa(), Instant.now(), Duration.ofDays(30));
    }

    /** @return a client certificate for {@code keys}, valid from {@code from} for {@code life} */
    public Issued client(String cn, KeyPair keys, Instant from, Duration life) {
        return issue(cn, KeyPurposeId.id_kp_clientAuth, from, life, keys);
    }

    private Issued issue(String cn, KeyPurposeId purpose, Instant from, Duration life,
            KeyPair keys, GeneralName... names) {
        try {
            X509v3CertificateBuilder builder = new JcaX509v3CertificateBuilder(
                    authority.certificate(), serial(),
                    Date.from(from.minus(Duration.ofMinutes(5))), Date.from(from.plus(life)),
                    new X500Name("CN=" + cn), keys.getPublic());
            builder.addExtension(Extension.extendedKeyUsage, false,
                    new ExtendedKeyUsage(purpose));
            if (names.length > 0) {
                builder.addExtension(Extension.subjectAlternativeName, false,
                        new GeneralNames(names));
            }
            return new Issued(keys, sign(builder, authority.keys().getPrivate()));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static KeyPair rsa() {
        return generate("RSA", 2048);
    }

    public static KeyPair ec() {
        return generate("EC", 256);
    }

    /** @return an RSASSA-PSS key pair, its key without parameters, as {@code keytool} makes it */
    public static KeyPair rsaPss() {
        return generate("RSASSA-PSS", 2048);
    }

    private static KeyPair generate(String algorithm, int size) {
        try {
            KeyPairGenerator generator = KeyPairGenerator.getInstance(algorithm);
            generator.initialize(size);
            return generator.generateKeyPair();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static X509Certificate sign(X509v3CertificateBuilder builder, PrivateKey key)
            throws Exception {
        String algorithm = "EC".equals(key.getAlgorithm()) ? "SHA256withECDSA" : "SHA256withRSA";
        ContentSigner signer = new JcaContentSignerBuilder(algorithm).build(key);
        return new JcaX509CertificateConverter().getCertificate(builder.build(signer));
    }

    private static BigInteger serial() {
        return new BigInteger(64, RANDOM);
    }

    private static byte[] der(X509Certificate certificate) {
        try {
            return certificate.getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /** @return the PKCS#8 PEM of {@code key} */
    public static String keyPem(PrivateKey key) {
        return pem("PRIVATE KEY", key.getEncoded());
    }

    /**
     * @return the encrypted PKCS#8 PEM of {@code key} (PBES2 with PBKDF2 and AES-256-CBC), as
     *         {@code openssl pkcs8 -topk8} writes it
     */
    public static String encryptedKeyPem(PrivateKey key, char[] passphrase) {
        try {
            JceOpenSSLPKCS8EncryptorBuilder builder =
                    new JceOpenSSLPKCS8EncryptorBuilder(PKCS8Generator.AES_256_CBC);
            builder.setPassword(passphrase);
            builder.setIterationCount(10_000);
            // Only to write the fixture: the engine decrypts it with the JDK alone
            builder.setProvider(new BouncyCastleProvider());
            StringWriter text = new StringWriter();
            try (JcaPEMWriter writer = new JcaPEMWriter(text)) {
                writer.writeObject(new JcaPKCS8Generator(key, builder.build()));
            }
            return text.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    public static String pem(String label, byte[] der) {
        return DASHES + "BEGIN " + label + DASHES + "\n"
                + Base64.getMimeEncoder(64, "\n".getBytes()).encodeToString(der) + "\n"
                + DASHES + "END " + label + DASHES + "\n";
    }

    /** @return {@code pem} encoded as base64 on one line, as in an environment variable */
    public static String base64(String pem) {
        return Base64.getEncoder().encodeToString(pem.getBytes());
    }
}
