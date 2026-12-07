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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.security.Key;
import java.security.cert.CertificateException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.exposes.TlsTestCertificates.Identity;
import io.ikanos.spec.exposes.ServerTlsSpec;

/**
 * Unit tests for {@link ServerTls}: how a {@code tls} block is resolved from the bindings and
 * checked when an exposed adapter is built (#744). Nothing is started.
 */
class ServerTlsTest {

    private static final String ADAPTER = "the rest adapter 'shop' on port 8443";

    @Test
    void resolveShouldLoadTheBoundCertificateAndKey() throws Exception {
        Identity identity = TlsTestCertificates.ec();

        ServerTls tls = ServerTls.resolve(boundSpec(), bindings(identity), ADAPTER);

        assertEquals(identity.certificate(), tls.getKeyStore().getCertificate("ikanos"));
        Key key = tls.getKeyStore().getKey("ikanos", tls.getKeyPassword());
        assertEquals(identity.privateKey(), key);
    }

    @Test
    void resolveShouldReadAnRsaKey() throws Exception {
        Identity identity = TlsTestCertificates.rsa();

        ServerTls tls = ServerTls.resolve(boundSpec(), bindings(identity), ADAPTER);

        assertEquals(identity.privateKey(),
                tls.getKeyStore().getKey("ikanos", tls.getKeyPassword()));
    }

    @Test
    void resolveShouldEnableOnlyTls13ByDefault() {
        ServerTls tls = ServerTls.resolve(boundSpec(), bindings(TlsTestCertificates.ec()), ADAPTER);

        assertEquals(List.of("TLSv1.3"), tls.getProtocols());
        assertNull(tls.getNamedGroups());
    }

    @Test
    void resolveShouldNameTheUnboundVariableWithoutQuotingAnyValue() {
        Identity identity = TlsTestCertificates.ec();
        Map<String, Object> bindings = Map.of("TLS_CERTIFICATE", identity.certificatePem());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.resolve(boundSpec(), bindings, ADAPTER));

        assertTrue(error.getMessage().startsWith("The tls.serverPrivateKey of " + ADAPTER),
                error.getMessage());
        assertTrue(error.getMessage().contains("TLS_PRIVATE_KEY"), error.getMessage());
        assertFalse(error.getMessage().contains("BEGIN"), error.getMessage());
    }

    @Test
    void resolveShouldRefuseAKeyOfAnotherCertificate() {
        Map<String, Object> bindings = Map.of(
                "TLS_CERTIFICATE", TlsTestCertificates.ec().certificatePem(),
                "TLS_PRIVATE_KEY", TlsTestCertificates.otherEc().privateKeyPem());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.resolve(boundSpec(), bindings, ADAPTER));

        assertEquals("The tls.serverPrivateKey of " + ADAPTER
                + " does not belong to the first certificate of tls.serverCertificate",
                error.getMessage());
    }

    @Test
    void resolveShouldAcceptAnRsassaPssKeyAndCertificate() {
        ServerTls tls = ServerTls.resolve(boundSpec(), bindings(TlsTestCertificates.rsaPss()),
                ADAPTER);

        assertEquals(List.of("TLSv1.3"), tls.getProtocols());
    }

    @Test
    void resolveShouldRefuseAnRsassaPssKeyOfAnotherCertificate() {
        Map<String, Object> bindings = Map.of(
                "TLS_CERTIFICATE", TlsTestCertificates.rsaPss().certificatePem(),
                "TLS_PRIVATE_KEY", TlsTestCertificates.otherRsaPss().privateKeyPem());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.resolve(boundSpec(), bindings, ADAPTER));

        assertEquals("The tls.serverPrivateKey of " + ADAPTER
                + " does not belong to the first certificate of tls.serverCertificate",
                error.getMessage());
    }

    @Test
    void resolveShouldRefuseAKeyOfAnotherAlgorithm() {
        Map<String, Object> bindings = Map.of(
                "TLS_CERTIFICATE", TlsTestCertificates.rsa().certificatePem(),
                "TLS_PRIVATE_KEY", TlsTestCertificates.ec().privateKeyPem());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.resolve(boundSpec(), bindings, ADAPTER));

        assertEquals("The tls.serverPrivateKey of " + ADAPTER
                + " does not belong to the first certificate of tls.serverCertificate"
                + " (a EC key for a RSA certificate)", error.getMessage());
    }

    @Test
    void parsePrivateKeyShouldExplainHowToConvertAPkcs1Key() {
        String pkcs1 = "-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----\n";

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.parsePrivateKey(pkcs1, ADAPTER));

        assertTrue(error.getMessage().contains("PKCS#1 or SEC1"), error.getMessage());
        assertTrue(error.getMessage().contains("openssl pkcs8 -topk8 -nocrypt"),
                error.getMessage());
    }

    @Test
    void parseCertificatesShouldRefuseTextThatIsNotPem() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.parseCertificates("serverCertificate", "/etc/tls/server.crt", ADAPTER));

        assertTrue(error.getMessage().contains("neither PEM nor base64-encoded PEM"), error.getMessage());
        assertFalse(error.getMessage().contains("/etc/tls"), error.getMessage());
    }

    @Test
    void parseCertificatesShouldKeepTheCauseOfAnUnreadableCertificate() {
        String broken = "-----BEGIN CERTIFICATE-----\nAAAA\n-----END CERTIFICATE-----\n";

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.parseCertificates("serverCertificate", broken, ADAPTER));

        assertTrue(error.getMessage().contains("is not a valid PEM certificate"),
                error.getMessage());
        assertInstanceOf(CertificateException.class, error.getCause());
    }

    @Test
    void parseCertificatesShouldKeepTheChainInOrder() {
        String chain = TlsTestCertificates.ec().certificatePem()
                + TlsTestCertificates.rsa().certificatePem();

        assertEquals(List.of(TlsTestCertificates.ec().certificate(),
                TlsTestCertificates.rsa().certificate()),
                ServerTls.parseCertificates("serverCertificate", chain, ADAPTER));
    }

    @Test
    void protocolsShouldAddTls12WhenTheMinimumVersionIs12() {
        ServerTlsSpec spec = boundSpec();
        spec.setMinVersion("1.2");

        assertEquals(List.of("TLSv1.3", "TLSv1.2"), ServerTls.protocols(spec, ADAPTER));
    }

    @Test
    void protocolsShouldRefuseAnUnknownVersion() {
        ServerTlsSpec spec = boundSpec();
        spec.setMinVersion("1.1");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.protocols(spec, ADAPTER));

        assertTrue(error.getMessage().contains("'1.1'"), error.getMessage());
    }

    @Test
    void namedGroupsShouldUseTheRuntimeSpelling() {
        assertEquals(List.of("x25519", "secp256r1"),
                ServerTls.namedGroups(List.of("X25519", "SECP256R1"), ADAPTER));
    }

    @Test
    void namedGroupsShouldRefuseAGroupTheRuntimeDoesNotSupport() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.namedGroups(List.of("x25519", "no-such-group"), ADAPTER));

        assertTrue(error.getMessage().contains("lists no-such-group, which this Java runtime"),
                error.getMessage());
        assertTrue(error.getMessage().contains("x25519"), error.getMessage());
    }

    @Test
    void resolveShouldNotAskForACertificateWithoutAuthorities() {
        ServerTls tls = ServerTls.resolve(boundSpec(), bindings(TlsTestCertificates.ec()), ADAPTER);

        assertFalse(tls.isMutual());
        assertNull(tls.getClientTrustStore());
    }

    @Test
    void resolveShouldTrustOnlyTheDeclaredAuthorities() throws Exception {
        Identity client = TlsTestCertificates.otherEc();
        ServerTlsSpec spec = boundSpec();
        spec.setClientCertificateAuthorities("{{CLIENT_CA_BUNDLE}}");
        Map<String, Object> bindings = new java.util.HashMap<>(bindings(TlsTestCertificates.ec()));
        bindings.put("CLIENT_CA_BUNDLE", client.certificatePem());

        ServerTls tls = ServerTls.resolve(spec, bindings, ADAPTER);

        assertTrue(tls.isMutual());
        assertTrue(tls.isClientCertificateRequired());
        assertEquals(1, tls.getClientTrustStore().size());
        assertEquals(client.certificate(), tls.getClientTrustStore().getCertificate("client-ca-0"));
    }

    @Test
    void resolveShouldKeepEveryAuthorityOfABundle() throws Exception {
        ServerTlsSpec spec = boundSpec();
        spec.setClientCertificateAuthorities("{{CLIENT_CA_BUNDLE}}");
        Map<String, Object> bindings = new java.util.HashMap<>(bindings(TlsTestCertificates.ec()));
        bindings.put("CLIENT_CA_BUNDLE",
                TlsTestCertificates.otherEc().certificatePem() + TlsTestCertificates.rsa().certificatePem());

        ServerTls tls = ServerTls.resolve(spec, bindings, ADAPTER);

        assertEquals(2, tls.getClientTrustStore().size());
    }

    @Test
    void resolveShouldAcceptACallerWithoutACertificateWhenNotRequired() {
        ServerTlsSpec spec = boundSpec();
        spec.setClientCertificateAuthorities("{{CLIENT_CA_BUNDLE}}");
        spec.setClientCertificateRequired(false);
        Map<String, Object> bindings = new java.util.HashMap<>(bindings(TlsTestCertificates.ec()));
        bindings.put("CLIENT_CA_BUNDLE", TlsTestCertificates.otherEc().certificatePem());

        ServerTls tls = ServerTls.resolve(spec, bindings, ADAPTER);

        assertTrue(tls.isMutual());
        assertFalse(tls.isClientCertificateRequired());
    }

    @Test
    void resolveShouldRefuseRequiringCertificatesWithoutAuthorities() {
        ServerTlsSpec spec = boundSpec();
        spec.setClientCertificateRequired(true);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.resolve(spec, bindings(TlsTestCertificates.ec()), ADAPTER));

        assertTrue(error.getMessage().contains("tls.clientCertificateRequired"), error.getMessage());
        assertTrue(error.getMessage().contains("tls.clientCertificateAuthorities"), error.getMessage());
    }

    @Test
    void resolveShouldNameAnUnboundAuthorityVariableWithoutQuotingAnyValue() {
        ServerTlsSpec spec = boundSpec();
        spec.setClientCertificateAuthorities("{{CLIENT_CA_BUNDLE}}");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.resolve(spec, bindings(TlsTestCertificates.ec()), ADAPTER));

        assertTrue(error.getMessage().contains("tls.clientCertificateAuthorities of " + ADAPTER),
                error.getMessage());
        assertTrue(error.getMessage().contains("CLIENT_CA_BUNDLE"), error.getMessage());
    }

    @Test
    void resolveShouldRefuseAuthoritiesThatAreNotPem() {
        ServerTlsSpec spec = boundSpec();
        spec.setClientCertificateAuthorities("{{CLIENT_CA_BUNDLE}}");
        Map<String, Object> bindings = new java.util.HashMap<>(bindings(TlsTestCertificates.ec()));
        bindings.put("CLIENT_CA_BUNDLE", "/etc/tls/client-ca.crt");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.resolve(spec, bindings, ADAPTER));

        assertTrue(error.getMessage().startsWith("The tls.clientCertificateAuthorities of "),
                error.getMessage());
        assertFalse(error.getMessage().contains("/etc/tls/client-ca.crt"), error.getMessage());
    }

    @Test
    void renderShouldRefuseAMissingField() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ServerTls.render("serverCertificate", null, Map.of(), ADAPTER));

        assertEquals("The tls.serverCertificate of " + ADAPTER + " is missing.", error.getMessage());
    }

    // ── fixtures ──

    private static ServerTlsSpec boundSpec() {
        return new ServerTlsSpec("{{TLS_CERTIFICATE}}", "{{TLS_PRIVATE_KEY}}");
    }

    private static Map<String, Object> bindings(Identity identity) {
        return Map.of("TLS_CERTIFICATE", identity.certificatePem(),
                "TLS_PRIVATE_KEY", identity.privateKeyPem());
    }
}
