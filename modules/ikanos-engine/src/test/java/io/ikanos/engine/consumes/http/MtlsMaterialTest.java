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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;

class MtlsMaterialTest {

    private static TestPki pki;
    private static TestPki.Issued client;

    @BeforeAll
    static void issue() {
        pki = TestPki.authority("Mtls Material Test CA");
        client = pki.client("material-client");
    }

    private static ConsumedMtlsAuthenticationSpec spec() {
        ConsumedMtlsAuthenticationSpec spec = new ConsumedMtlsAuthenticationSpec();
        spec.setClientCertificate("{{CLIENT_CERT}}");
        spec.setClientPrivateKey("{{CLIENT_PRIVATE_KEY}}".toCharArray());
        return spec;
    }

    private static Map<String, Object> bindings(TestPki.Issued issued) {
        Map<String, Object> bindings = new HashMap<>();
        bindings.put("CLIENT_CERT", issued.certificatePem());
        bindings.put("CLIENT_PRIVATE_KEY", issued.keyPem());
        return bindings;
    }

    @Test
    void loadShouldBuildAContextFromBoundPem() throws Exception {
        MtlsMaterial material = MtlsMaterial.load("partner", spec(), bindings(client));

        assertNotNull(material.sslContext());
        assertEquals(client.certificate().getNotAfter().toInstant(), material.notAfter());
        assertNotNull(material.sslContextFactory().createSslContext());
    }

    @Test
    void loadShouldAcceptBase64EncodedPem() {
        Map<String, Object> bindings = new HashMap<>();
        bindings.put("CLIENT_CERT", TestPki.base64(client.certificatePem()));
        bindings.put("CLIENT_PRIVATE_KEY", TestPki.base64(client.keyPem()));

        MtlsMaterial material = MtlsMaterial.load("partner", spec(), bindings);

        assertNotNull(material.sslContext());
    }

    @Test
    void loadShouldDecryptAnEncryptedKeyWithItsBoundPassphrase() {
        ConsumedMtlsAuthenticationSpec spec = spec();
        spec.setClientPrivateKeyPassphrase("{{KEY_PASSPHRASE}}".toCharArray());
        Map<String, Object> bindings = bindings(client);
        bindings.put("CLIENT_PRIVATE_KEY",
                TestPki.encryptedKeyPem(client.keys().getPrivate(), "s3cret".toCharArray()));
        bindings.put("KEY_PASSPHRASE", "s3cret");

        assertNotNull(MtlsMaterial.load("partner", spec, bindings).sslContext());
    }

    @Test
    void loadShouldTrustTheServerCertificateAuthorities() {
        ConsumedMtlsAuthenticationSpec spec = spec();
        spec.setServerCertificateAuthorities("{{SERVER_CERTIFICATE_AUTHORITIES}}");
        Map<String, Object> bindings = bindings(client);
        bindings.put("SERVER_CERTIFICATE_AUTHORITIES", pki.authority().certificatePem());

        assertNotNull(MtlsMaterial.load("partner", spec, bindings).sslContext());
    }

    @Test
    void loadShouldRefuseAKeyThatIsNotTheCertificates() {
        Map<String, Object> bindings = bindings(client);
        bindings.put("CLIENT_PRIVATE_KEY", TestPki.keyPem(TestPki.rsa().getPrivate()));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec(), bindings));

        assertEquals("consumes 'partner' mtls: the clientPrivateKey does not match the "
                + "clientCertificate", error.getMessage());
    }

    @Test
    void loadShouldRefuseAKeyOfAnotherAlgorithm() {
        Map<String, Object> bindings = bindings(client);
        bindings.put("CLIENT_PRIVATE_KEY", TestPki.keyPem(TestPki.ec().getPrivate()));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec(), bindings));

        assertTrue(error.getMessage().contains("a EC key for a RSA certificate"),
                error.getMessage());
    }

    @Test
    void loadShouldAcceptAnRsassaPssKeyAndCertificate() {
        TestPki.Issued pss = pki.client("pss-client", TestPki.rsaPss(), Instant.now(),
                Duration.ofDays(30));

        assertNotNull(MtlsMaterial.load("partner", spec(), bindings(pss)).sslContext());
    }

    @Test
    void loadShouldRefuseAnRsassaPssKeyOfAnotherCertificate() {
        TestPki.Issued pss = pki.client("pss-client", TestPki.rsaPss(), Instant.now(),
                Duration.ofDays(30));
        Map<String, Object> bindings = bindings(pss);
        bindings.put("CLIENT_PRIVATE_KEY", TestPki.keyPem(TestPki.rsaPss().getPrivate()));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec(), bindings));

        assertEquals("consumes 'partner' mtls: the clientPrivateKey does not match the "
                + "clientCertificate", error.getMessage());
    }

    @Test
    void loadShouldRefuseAnExpiredCertificate() {
        TestPki.Issued expired = pki.client("expired", TestPki.rsa(),
                Instant.now().minus(Duration.ofDays(10)), Duration.ofDays(1));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec(), bindings(expired)));

        assertTrue(error.getMessage().startsWith(
                "consumes 'partner' mtls: the clientCertificate expired on "), error.getMessage());
    }

    @Test
    void loadShouldRefuseACertificateNotValidYet() {
        TestPki.Issued future = pki.client("future", TestPki.rsa(),
                Instant.now().plus(Duration.ofDays(10)), Duration.ofDays(30));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec(), bindings(future)));

        assertTrue(error.getMessage().contains("the clientCertificate is not valid before"),
                error.getMessage());
    }

    @Test
    void loadShouldNameAnUnboundVariableNeverAValue() {
        Map<String, Object> bindings = new HashMap<>();
        bindings.put("CLIENT_CERT", client.certificatePem());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec(), bindings));

        assertTrue(error.getMessage().startsWith("consumes 'partner' mtls: "),
                error.getMessage());
        assertTrue(error.getMessage().contains("CLIENT_PRIVATE_KEY"), error.getMessage());
        assertTrue(error.getMessage().contains("clientPrivateKey"), error.getMessage());
    }

    /** ikanos-mtls-binds-reference reports the same variable, on the same field. */
    @Test
    void loadShouldRefuseUnboundServerCertificateAuthorities() {
        ConsumedMtlsAuthenticationSpec spec = spec();
        spec.setServerCertificateAuthorities("{{SERVER_CERTIFICATE_AUTHORITIES}}");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec, bindings(client)));

        assertTrue(error.getMessage().contains("SERVER_CERTIFICATE_AUTHORITIES"),
                error.getMessage());
        assertTrue(error.getMessage().contains("serverCertificateAuthorities"),
                error.getMessage());
    }

    /** ikanos-mtls-binds-reference skips a variable inside a section, as the engine does. */
    @Test
    void loadShouldNotRequireAVariableInsideASection() {
        ConsumedMtlsAuthenticationSpec spec = spec();
        spec.setServerCertificateAuthorities(
                "{{SERVER_CERTIFICATE_AUTHORITIES}}{{#EXTRA_CA}}{{EXTRA_CA}}{{/EXTRA_CA}}");
        Map<String, Object> bindings = bindings(client);
        bindings.put("SERVER_CERTIFICATE_AUTHORITIES", pki.authority().certificatePem());

        assertNotNull(MtlsMaterial.load("partner", spec, bindings).sslContext());
    }

    @Test
    void loadShouldNeverQuoteTheKeyWhenItIsMalformed() {
        String key = client.keyPem();
        Map<String, Object> bindings = bindings(client);
        // A key block with its body truncated: still PEM-shaped, no longer a key
        String broken = key.substring(0, key.indexOf('\n') + 40) + "\n"
                + key.substring(key.indexOf("-----END"));
        bindings.put("CLIENT_PRIVATE_KEY", broken);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec(), bindings));

        String body = key.split("\n")[1];
        assertFalse(error.getMessage().contains(body.substring(0, 20)), error.getMessage());
    }

    @Test
    void loadShouldRefuseMalformedServerCertificateAuthorities() {
        ConsumedMtlsAuthenticationSpec spec = spec();
        spec.setServerCertificateAuthorities("{{SERVER_CERTIFICATE_AUTHORITIES}}");
        Map<String, Object> bindings = bindings(client);
        bindings.put("SERVER_CERTIFICATE_AUTHORITIES", "not a certificate");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec, bindings));

        assertTrue(error.getMessage().contains("the serverCertificateAuthorities"), error.getMessage());
    }

    @Test
    void loadShouldRefuseAMissingCertificate() {
        ConsumedMtlsAuthenticationSpec spec = spec();
        spec.setClientCertificate(null);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> MtlsMaterial.load("partner", spec, bindings(client)));

        assertEquals("consumes 'partner' mtls: the clientCertificate is missing",
                error.getMessage());
    }

    @Test
    void warnIfExpiringSoonShouldWarnWithinTheThreshold() {
        MtlsMaterial material = MtlsMaterial.load("partner", spec(), bindings(client));

        String warning = material.warnIfExpiringSoon(
                material.notAfter().minus(Duration.ofDays(5)), 30);

        assertNotNull(warning);
        assertTrue(warning.contains("in 5 day(s)"), warning);
    }

    @Test
    void warnIfExpiringSoonShouldStaySilentBeforeTheThreshold() {
        MtlsMaterial material = MtlsMaterial.load("partner", spec(), bindings(client));

        assertNull(material.warnIfExpiringSoon(
                material.notAfter().minus(Duration.ofDays(60)), 30));
    }

    @Test
    void toStringShouldNeverShowTheKey() {
        MtlsMaterial material = MtlsMaterial.load("partner", spec(), bindings(client));

        String body = client.keyPem().split("\n")[1];
        assertFalse(material.toString().contains(body), material.toString());
        assertTrue(material.toString().contains("partner"), material.toString());
    }

    @Test
    void loadMtlsShouldRefuseAPlainHttpBaseUri() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> HttpClientAdapter.loadMtls("partner", spec(), "http://api.example.com",
                        bindings(client)));

        assertTrue(error.getMessage().contains("needs an https:// baseUri"), error.getMessage());
    }
}
