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
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.KeyManagerFactory;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManagerFactory;
import javax.security.auth.x500.X500Principal;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import com.sun.net.httpserver.HttpsConfigurator;
import com.sun.net.httpserver.HttpsExchange;
import com.sun.net.httpserver.HttpsParameters;
import com.sun.net.httpserver.HttpsServer;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.observability.MtlsCertificates;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Calls an upstream that requires a client certificate through a capability whose consumed
 * adapter declares {@code mtls} (#379), over a real TLS handshake against an in-process HTTPS
 * server. The certificates come from a throwaway authority generated for the run.
 *
 * <p>It covers the acceptance criterion of the issue: the handshake succeeds with a certificate
 * the server trusts, fails before any HTTP status with one it doesn't, and the private key never
 * shows in the logs. It runs in every build, the nightly one included.</p>
 */
class MtlsIntegrationTest {

    private static TestPki trusted;
    private static TestPki.Issued server;
    private static TestPki.Issued client;

    @TempDir
    Path tmp;

    private HttpsServer upstream;
    private final AtomicReference<String> presented = new AtomicReference<>();
    private Capability capability;
    private final List<LogRecord> logs = new ArrayList<>();
    private final Handler capture = new Handler() {
        @Override
        public void publish(LogRecord record) {
            synchronized (logs) {
                logs.add(record);
            }
        }

        @Override
        public void flush() {
        }

        @Override
        public void close() {
        }
    };

    @BeforeAll
    static void issue() {
        trusted = TestPki.authority("Partner Test CA");
        server = trusted.server();
        client = trusted.client("ikanos-client");
    }

    @BeforeEach
    void startUpstream() throws Exception {
        upstream = HttpsServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(serverKeyManagers(), serverTrustManagers(), null);
        upstream.setHttpsConfigurator(new HttpsConfigurator(context) {
            @Override
            public void configure(HttpsParameters parameters) {
                SSLParameters ssl = getSSLContext().getDefaultSSLParameters();
                ssl.setNeedClientAuth(true);
                parameters.setSSLParameters(ssl);
            }
        });
        upstream.createContext("/orders", exchange -> {
            SSLSession session = ((HttpsExchange) exchange).getSSLSession();
            presented.set(((X500Principal) session.getPeerPrincipal()).getName());
            byte[] body = "{\"orders\":[{\"id\":\"o-1\"}]}".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body);
            exchange.close();
        });
        upstream.start();
    }

    @AfterEach
    void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        upstream.stop(0);
    }

    private javax.net.ssl.KeyManager[] serverKeyManagers() throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setKeyEntry("server", server.keys().getPrivate(), new char[0],
                new java.security.cert.Certificate[] {server.certificate()});
        KeyManagerFactory factory =
                KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm());
        factory.init(store, new char[0]);
        return factory.getKeyManagers();
    }

    /** The server trusts the partner authority, and no other. */
    private javax.net.ssl.TrustManager[] serverTrustManagers() throws Exception {
        KeyStore store = KeyStore.getInstance("PKCS12");
        store.load(null, null);
        store.setCertificateEntry("partner-ca", trusted.authority().certificate());
        TrustManagerFactory factory =
                TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm());
        factory.init(store);
        return factory.getTrustManagers();
    }

    /**
     * Starts a capability whose adapter {@code partner} presents {@code certificate} and its key,
     * bound from a secrets file: the certificate base64-encoded on one line, as in an environment
     * variable, and the key as a PEM block.
     */
    private Capability start(TestPki.Issued certificate) throws Exception {
        Path secrets = tmp.resolve("partner-mtls.yaml");
        StringBuilder yaml = new StringBuilder();
        yaml.append("partner-client-cert: \"")
                .append(TestPki.base64(certificate.certificatePem())).append("\"\n");
        yaml.append("partner-client-private-key: |\n");
        for (String line : certificate.keyPem().split("\n")) {
            yaml.append("  ").append(line).append('\n');
        }
        yaml.append("partner-server-certificate-authorities: |\n");
        for (String line : trusted.authority().certificatePem().split("\n")) {
            yaml.append("  ").append(line).append('\n');
        }
        Files.writeString(secrets, yaml.toString());

        String capabilityYaml = """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "orders-api"
                      resources:
                        orders:
                          path: "/orders"
                          operations:
                            list-orders:
                              method: "GET"
                              call: "partner.list-orders"
                  binds:
                    - namespace: "partner-mtls"
                      location: "%s"
                      keys:
                        PARTNER_CLIENT_CERT: "partner-client-cert"
                        PARTNER_CLIENT_PRIVATE_KEY: "partner-client-private-key"
                        PARTNER_SERVER_CERTIFICATE_AUTHORITIES: "partner-server-certificate-authorities"
                  consumes:
                    - type: "http"
                      namespace: "partner"
                      baseUri: "https://localhost:%d"
                      authentication:
                        type: "mtls"
                        clientCertificate: "{{PARTNER_CLIENT_CERT}}"
                        clientPrivateKey: "{{PARTNER_CLIENT_PRIVATE_KEY}}"
                        serverCertificateAuthorities: "{{PARTNER_SERVER_CERTIFICATE_AUTHORITIES}}"
                      resources:
                        orders:
                          path: "/orders"
                          operations:
                            list-orders:
                              method: "GET"
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(),
                        upstream.getAddress().getPort());
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(capabilityYaml, IkanosSpec.class);
        capability = new Capability(spec);
        capability.start();
        return capability;
    }

    private HttpClientAdapter partner() {
        for (ClientAdapter adapter : capability.getClientAdapters()) {
            if (adapter instanceof HttpClientAdapter http) {
                return http;
            }
        }
        throw new IllegalStateException("No HTTP client adapter");
    }

    private ConsumedResult listOrders() throws Exception {
        return partner().prepare("list-orders", new HashMap<>()).invoke();
    }

    @Test
    void callShouldPresentTheClientCertificateDuringTheHandshake() throws Exception {
        start(client);

        ConsumedResult result = listOrders();

        assertEquals(200, result.status());
        assertEquals("CN=ikanos-client", presented.get(),
                "the server read the client certificate from the handshake");
    }

    @Test
    void callShouldFailTheHandshakeWithACertificateTheServerDoesNotTrust() throws Exception {
        TestPki.Issued untrusted = TestPki.authority("Rogue CA").client("ikanos-client");
        start(untrusted);

        ConsumedResult result = listOrders();

        assertTrue(result.noResponseReceived(),
                "no HTTP status: the TLS handshake failed first, not with a 401, but " +
                        result.status());
        assertNull(presented.get(), "no request reached the server");
        // The connector reports it as a TLS error or as a connection the server closed: with
        // TLS 1.3 the server checks the certificate after the client's side of the handshake
        assertNotNull(result.failureCause());
    }

    @Test
    void mtlsOutcomeShouldTellAHandshakeFailureFromASuccess() throws Exception {
        start(TestPki.authority("Rogue CA").client("ikanos-client"));
        org.restlet.Response refused = partner().getHttpClient().handle(
                new org.restlet.Request(org.restlet.data.Method.GET,
                        "https://localhost:" + upstream.getAddress().getPort() + "/orders"));
        capability.stop();

        start(client);
        org.restlet.Response accepted = partner().getHttpClient().handle(
                new org.restlet.Request(org.restlet.data.Method.GET,
                        "https://localhost:" + upstream.getAddress().getPort() + "/orders"));

        String outcome = HttpInvocation.mtlsOutcome(refused.getStatus());
        assertTrue("handshake_failure".equals(outcome) || "connection_failure".equals(outcome),
                "a refused certificate is a failure, whichever way TLS 1.3 reports it: "
                        + outcome);
        assertEquals("ok", HttpInvocation.mtlsOutcome(accepted.getStatus()));
    }

    @Test
    void privateKeyShouldNeverShowInTheLogs() throws Exception {
        // Every level, the debug ones included, and standard error
        Logger root = Logger.getLogger("");
        Level rootLevel = root.getLevel();
        root.setLevel(Level.ALL);
        capture.setLevel(Level.ALL);
        root.addHandler(capture);
        PrintStream err = System.err;
        ByteArrayOutputStream stderr = new ByteArrayOutputStream();
        System.setErr(new PrintStream(stderr, true, StandardCharsets.UTF_8));
        try {
            start(client);
            listOrders();
            capability.stop();
            start(TestPki.authority("Rogue CA").client("ikanos-client"));
            listOrders();
        } finally {
            System.setErr(err);
            root.removeHandler(capture);
            root.setLevel(rootLevel);
        }

        List<String> keyLines = List.of(client.keyPem().split("\n"));
        // Every base64 line of the key body, so no part of it shows
        StringBuilder logged = new StringBuilder(stderr.toString(StandardCharsets.UTF_8));
        synchronized (logs) {
            for (LogRecord record : logs) {
                logged.append(record.getMessage()).append('\n');
                if (record.getParameters() != null) {
                    for (Object parameter : record.getParameters()) {
                        logged.append(parameter).append('\n');
                    }
                }
                if (record.getThrown() != null) {
                    logged.append(record.getThrown()).append('\n');
                }
            }
        }
        for (String line : keyLines.subList(1, keyLines.size() - 1)) {
            assertFalse(logged.toString().contains(line), "a line of the private key was logged");
        }
    }

    @Test
    void startShouldExposeTheCertificateExpiryAndStopShouldWithdrawIt() throws Exception {
        start(client);
        MtlsMaterial material = partner().getMtlsMaterial();

        assertNotNull(material);
        assertTrue(MtlsCertificates.entries().contains(new MtlsCertificates.Entry("partner",
                client.certificate().getNotAfter().toInstant())));

        capability.stop();
        capability = null;
        assertFalse(MtlsCertificates.entries().stream()
                .anyMatch(entry -> entry.notAfter().equals(material.notAfter())));
    }

    @Test
    void capabilityShouldRefuseMtlsWhenAnExposedAdapterDeclaresIt() throws Exception {
        // A stdio MCP adapter builds no authentication chain: the refusal must not depend on it
        String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "mcp"
                      transport: "stdio"
                      namespace: "tools"
                      authentication:
                        type: "mtls"
                        clientCertificate: "{{CERT}}"
                        clientPrivateKey: "{{KEY}}"
                      tools:
                        - name: "hello"
                          description: "Says hello"
                          outputParameters:
                            - name: "message"
                              type: "string"
                              value: "Hello"
                  consumes:
                    - type: "http"
                      namespace: "store"
                      baseUri: "https://localhost:%d/documents"
                """.formatted(VersionHelper.getSchemaVersion(), upstream.getAddress().getPort());
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> new Capability(spec));

        assertTrue(error.getMessage().startsWith("mtls authentication of the mcp adapter "
                + "'tools' is not supported"), error.getMessage());
    }

    @Test
    void capabilityShouldRefuseToLoadWithAKeyThatIsNotTheCertificates() {
        TestPki.Issued mismatched = new TestPki.Issued(TestPki.rsa(), client.certificate());

        IllegalArgumentException error =
                assertThrows(IllegalArgumentException.class, () -> start(mismatched));

        assertTrue(error.getMessage().contains(
                "consumes 'partner' mtls: the clientPrivateKey does not match the clientCertificate"),
                error.getMessage());
        assertNull(presented.get(), "nothing was sent");
    }
}
