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
package io.ikanos.engine.util;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.consumes.http.TestPki;

class PemTest {

    private static final char[] PASSPHRASE = "correct horse".toCharArray();

    private static TestPki pki;
    private static TestPki.Issued client;

    @BeforeAll
    static void issue() {
        pki = TestPki.authority("Pem Test CA");
        client = pki.client("pem-client");
    }

    @Test
    void certificatesShouldReadAChainInOrder() {
        String chain = client.certificatePem() + pki.authority().certificatePem();

        List<X509Certificate> read = Pem.certificates(chain, "the chain");

        assertEquals(2, read.size());
        assertEquals(client.certificate(), read.get(0));
        assertEquals(pki.authority().certificate(), read.get(1));
    }

    @Test
    void certificatesShouldReadABase64EncodedPem() {
        List<X509Certificate> read =
                Pem.certificates(TestPki.base64(client.certificatePem()), "the certificate");

        assertEquals(client.certificate(), read.get(0));
    }

    @Test
    void certificatesShouldIgnoreTextAroundTheBlocks() {
        String withBagAttributes = "Bag Attributes\n    friendlyName: client\n"
                + client.certificatePem();

        assertEquals(client.certificate(),
                Pem.certificates(withBagAttributes, "the certificate").get(0));
    }

    @Test
    void certificatesShouldRefuseTextWithoutACertificate() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.certificates(client.keyPem(), "the certificate"));

        assertTrue(error.getMessage().contains("holds no PEM certificate"), error.getMessage());
    }

    @Test
    void textShouldRefuseAValueThatIsNeitherPemNorBase64() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.text("not a certificate!", "the certificate"));

        assertEquals("the certificate is neither PEM nor base64-encoded PEM", error.getMessage());
    }

    @Test
    void privateKeyShouldReadAPkcs8RsaKey() {
        PrivateKey key = Pem.privateKey(client.keyPem(), null, "the key");

        assertArrayEquals(client.keys().getPrivate().getEncoded(), key.getEncoded());
    }

    @Test
    void privateKeyShouldReadAPkcs8EcKey() {
        KeyPair ec = TestPki.ec();

        PrivateKey key = Pem.privateKey(TestPki.keyPem(ec.getPrivate()), null, "the key");

        assertEquals("EC", key.getAlgorithm());
    }

    @Test
    void privateKeyShouldDecryptAnEncryptedKeyWithItsPassphrase() {
        String encrypted = TestPki.encryptedKeyPem(client.keys().getPrivate(), PASSPHRASE);

        PrivateKey key = Pem.privateKey(encrypted, PASSPHRASE.clone(), "the key");

        assertArrayEquals(client.keys().getPrivate().getEncoded(), key.getEncoded());
    }

    @Test
    void privateKeyShouldRefuseAWrongPassphraseWithoutQuotingIt() {
        String encrypted = TestPki.encryptedKeyPem(client.keys().getPrivate(), PASSPHRASE);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.privateKey(encrypted, "wrong guess".toCharArray(), "the key"));

        assertTrue(error.getMessage().startsWith("the passphrase of the key is wrong"),
                error.getMessage());
        assertFalse(error.getMessage().contains("wrong guess"), error.getMessage());
    }

    @Test
    void privateKeyShouldRefuseAnEncryptedKeyWithoutAPassphrase() {
        String encrypted = TestPki.encryptedKeyPem(client.keys().getPrivate(), PASSPHRASE);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.privateKey(encrypted, null, "the key"));

        assertEquals("the key is encrypted and no passphrase is given", error.getMessage());
    }

    @Test
    void privateKeyShouldRefuseAPassphraseForAnUnencryptedKey() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.privateKey(client.keyPem(), PASSPHRASE.clone(), "the key"));

        assertEquals("the key is not encrypted, but a passphrase is given", error.getMessage());
    }

    @Test
    void privateKeyShouldRefuseAPkcs1KeyWithTheConversionCommand() {
        String pkcs1 = "-----" + "BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----";

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.privateKey(pkcs1, null, "the key"));

        assertTrue(error.getMessage().contains(Pem.CONVERT), error.getMessage());
    }

    @Test
    void privateKeyShouldRefuseACertificateWithoutQuotingIt() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.privateKey(client.certificatePem(), null, "the key"));

        assertTrue(error.getMessage().startsWith("the key is not a PKCS#8 PEM"),
                error.getMessage());
        assertFalse(error.getMessage().contains("MII"), error.getMessage());
    }

    @Test
    void requireMatchingKeyShouldCheckAnRsassaPssPair() {
        KeyPair pss = TestPki.rsaPss();

        Pem.requireMatchingKey(pss.getPrivate(), pss.getPublic(), "the key", "no match");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.requireMatchingKey(TestPki.rsaPss().getPrivate(), pss.getPublic(),
                        "the key", "no match"));

        assertEquals("no match", error.getMessage());
    }

    @Test
    void requireMatchingKeyShouldCheckAnRsaKeyForAnRsassaPssCertificate() {
        KeyPair pss = TestPki.rsaPss();

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.requireMatchingKey(TestPki.rsa().getPrivate(), pss.getPublic(),
                        "the key", "no match"));

        assertEquals("no match", error.getMessage());
    }

    @Test
    void privateKeyShouldReadAnMlDsaKeyThatRequireMatchingKeyChecks() throws Exception {
        KeyPair mlDsa = KeyPairGenerator.getInstance("ML-DSA-65").generateKeyPair();
        KeyPair other = KeyPairGenerator.getInstance("ML-DSA-65").generateKeyPair();

        PrivateKey read = Pem.privateKey(TestPki.keyPem(mlDsa.getPrivate()), null, "the key");

        Pem.requireMatchingKey(read, mlDsa.getPublic(), "the key", "no match");
        assertThrows(IllegalArgumentException.class,
                () -> Pem.requireMatchingKey(read, other.getPublic(), "the key", "no match"));
    }

    @Test
    void requireMatchingKeyShouldRefuseAKeyTypeItDoesNotSupport() throws Exception {
        KeyPair xdh = KeyPairGenerator.getInstance("X25519").generateKeyPair();

        PrivateKey read = Pem.privateKey(TestPki.keyPem(xdh.getPrivate()), null, "the key");
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Pem.requireMatchingKey(read, xdh.getPublic(), "the key", "no match"));

        assertEquals("the key is a XDH key, which is not supported: use an RSA, RSASSA-PSS, EC,"
                + " EdDSA or ML-DSA key", error.getMessage());
    }
}
