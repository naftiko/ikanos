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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.net.Socket;
import java.net.SocketException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.classic.spi.IThrowableProxy;
import ch.qos.logback.core.read.ListAppender;
import io.ikanos.Capability;
import io.ikanos.engine.exposes.TlsTestCertificates.Identity;
import io.ikanos.engine.exposes.mcp.ProtocolDispatcher;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;

/**
 * End to end: the REST, MCP and control adapters served over HTTPS with a {@code tls} block
 * (#744). The certificate and key are bound from a file, as a deployment binds them, and the
 * capability is started on a real listener.
 */
class ExposedHttpsIntegrationTest {

    @TempDir
    Path tempDir;

    private Capability capability;

    @AfterEach
    void stopCapability() throws Exception {
        try {
            if (capability != null) {
                capability.stop();
            }
        } finally {
            TelemetryBootstrap.reset();
        }
    }

    @Test
    void restAdapterShouldAnswerOverTls13() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", ""));

        HttpResponse<String> response = get(port, "/greet");

        assertEquals(200, response.statusCode());
        assertTrue(response.body().contains("Hello over TLS"), response.body());
        assertEquals("TLSv1.3", response.sslSession().orElseThrow().getProtocol());
    }

    @Test
    void restAdapterShouldNotAnswerPlainHttp() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", ""));

        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://127.0.0.1:" + port + "/greet")).timeout(Duration.ofSeconds(5))
                .build();

        try (HttpClient plain = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5)).build()) {
            assertThrows(IOException.class,
                    () -> plain.send(request, HttpResponse.BodyHandlers.ofString()));
        }
    }

    /**
     * Netty reports a plain HTTP request on an HTTPS port with the first bytes of the request in
     * its exception message: none of them may reach the log, at any level. Restlet logs the
     * failure itself, at {@code FINE}, as a record that is not TLS (restlet-framework-java#1809),
     * which tells the test the failure was handled.
     */
    @Test
    void plainHttpRequestShouldNotReachTheLog() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", ""));
        String credential = "Bearer ikanos-fake-credential-4f1d9c";
        String request = "GET /greet HTTP/1.1\r\nHost: 127.0.0.1\r\nAuthorization: "
                + credential + "\r\n\r\n";

        List<String> logged;
        try (AllLevelsLogCapture capture = new AllLevelsLogCapture()) {
            sendPlain(port, request);
            // Netty closes the connection before the failure reaches the logger: wait for it
            logged = capture.awaitEntry("Not a TLS record", Duration.ofSeconds(10));
        }

        for (String sent : List.of(credential, "GET /greet HTTP/1.1")) {
            String hex = HexFormat.of().formatHex(sent.getBytes(StandardCharsets.US_ASCII));
            for (String entry : logged) {
                assertFalse(entry.contains(sent), entry);
                assertFalse(entry.toLowerCase(Locale.ROOT).contains(hex), entry);
            }
        }
    }

    @Test
    void mcpAdapterShouldListItsToolsOverHttps() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(mcp(port, ""));

        HttpResponse<String> response = toolsList(port, "/");

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"get-ship\""), response.body());
        assertEquals("TLSv1.3", response.sslSession().orElseThrow().getProtocol());
    }

    @Test
    void controlAdapterShouldReportHealthOverHttps() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start("""
                    - type: "control"
                      address: "127.0.0.1"
                      port: %d
                %s
                      management:
                        health: true
                """.formatted(port, TLS));

        HttpResponse<String> response = get(port, "/health/live");

        assertEquals(200, response.statusCode(), response.body());
        assertEquals("TLSv1.3", response.sslSession().orElseThrow().getProtocol());
    }

    @Test
    void sharedListenerShouldServeRestAndMcpOverHttps() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "path: \"/api\"", "") + mcp(port, "path: \"/mcp\""));

        HttpResponse<String> rest = get(port, "/api/greet");
        HttpResponse<String> mcp = toolsList(port, "/mcp");

        assertEquals(200, rest.statusCode(), rest.body());
        assertEquals(200, mcp.statusCode(), mcp.body());
        assertTrue(mcp.body().contains("\"get-ship\""), mcp.body());
    }

    @Test
    void handshakeShouldRefuseTls12ByDefault() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", ""));

        assertThrows(IOException.class, () -> handshake(port, "TLSv1.2", null));
    }

    @Test
    void handshakeShouldAcceptTls12WhenTheMinimumVersionIs12() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", "        minVersion: \"1.2\"\n"));

        assertEquals("TLSv1.2", handshake(port, "TLSv1.2", null));
    }

    @Test
    void handshakeShouldOfferOnlyTheDeclaredNamedGroups() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", "        namedGroups: [\"secp384r1\"]\n"));

        assertEquals("TLSv1.3", handshake(port, "TLSv1.3", "secp384r1"));
        assertThrows(IOException.class, () -> handshake(port, "TLSv1.3", "x25519"));
    }

    // ── mutual TLS (#1371) ──

    /** The authorities line of a block that accepts the client certificate of {@code otherEc}. */
    private static final String CLIENT_CAS =
            "        clientCertificateAuthorities: \"{{CLIENT_CA_BUNDLE}}\"\n";

    @Test
    void mutualTlsShouldAnswerACallerWithATrustedCertificate() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", CLIENT_CAS));

        HttpResponse<String> response =
                get(port, "/greet", TlsTestCertificates.otherEc());

        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("Hello over TLS"), response.body());
    }

    @Test
    void mutualTlsShouldRefuseACallerWithoutACertificate() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", CLIENT_CAS));

        assertThrows(IOException.class, () -> get(port, "/greet"));
    }

    @Test
    void mutualTlsShouldRefuseACertificateOfAnotherAuthority() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", CLIENT_CAS));

        assertThrows(IOException.class, () -> get(port, "/greet", TlsTestCertificates.rsa()));
    }

    @Test
    void mutualTlsShouldNotTrustTheServersOwnCertificateAsAClient() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", CLIENT_CAS));

        assertThrows(IOException.class, () -> get(port, "/greet", TlsTestCertificates.ec()));
    }

    @Test
    void optionalClientCertificateShouldLetACallerWithoutOneIn() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", CLIENT_CAS + "        clientCertificateRequired: false\n"));

        assertEquals(200, get(port, "/greet").statusCode());
        assertEquals(200, get(port, "/greet", TlsTestCertificates.otherEc()).statusCode());
    }

    @Test
    void optionalClientCertificateShouldStillRefuseAnUntrustedOne() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(rest(port, "", CLIENT_CAS + "        clientCertificateRequired: false\n"));

        assertThrows(IOException.class, () -> get(port, "/greet", TlsTestCertificates.rsa()));
    }

    @Test
    void mutualTlsShouldProtectTheMcpAdapterToo() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start(mcp(port, "").replace(TLS, TLS + "\n" + CLIENT_CAS.stripTrailing()));

        assertThrows(IOException.class, () -> toolsList(port, "/"));
        HttpResponse<String> response = toolsList(port, "/", TlsTestCertificates.otherEc());
        assertEquals(200, response.statusCode(), response.body());
        assertTrue(response.body().contains("\"get-ship\""), response.body());
    }

    @Test
    void mutualTlsShouldProtectTheControlAdapterToo() throws Exception {
        int port = TestUtils.freePorts(1)[0];
        start("""
                    - type: "control"
                      address: "127.0.0.1"
                      port: %d
                %s
                %s
                      management:
                        health: true
                """.formatted(port, TLS, CLIENT_CAS.stripTrailing()));

        assertThrows(IOException.class, () -> get(port, "/health/live"));
        assertEquals(200, get(port, "/health/live", TlsTestCertificates.otherEc()).statusCode());
    }

    @Test
    void mutualTlsShouldBeRefusedWhenTheAdaptersOfAListenerDisagree() throws Exception {
        int port = TestUtils.freePorts(1)[0];

        Exception error = assertThrows(Exception.class, () -> start(
                rest(port, "path: \"/api\"", CLIENT_CAS) + mcp(port, "path: \"/mcp\"")));

        assertTrue(String.valueOf(error.getMessage()).contains("tls"), String.valueOf(error));
    }

    // ── fixtures ──

    /** The tls block every adapter of these tests declares, bound from the file binding. */
    private static final String TLS = "      tls:\n"
            + "        serverCertificate: \"{{TLS_CERTIFICATE}}\"\n"
            + "        serverPrivateKey: \"{{TLS_PRIVATE_KEY}}\"";

    private static String rest(int port, String mountLine, String tlsExtra) {
        return """
                    - type: "rest"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "greeter"
                      %s
                %s
                %s      resources:
                        greet:
                          path: "/greet"
                          operations:
                            get-greeting:
                              method: "GET"
                              outputParameters:
                                message:
                                  type: "string"
                                  value: "Hello over TLS"
                """.formatted(port, mountLine, TLS, tlsExtra);
    }

    private static String mcp(int port, String mountLine) {
        return """
                    - type: "mcp"
                      address: "127.0.0.1"
                      port: %d
                      namespace: "shipyard"
                      %s
                %s
                      tools:
                        get-ship:
                          description: "Returns a ship"
                          outputParameters:
                            name:
                              type: "string"
                              value: "Northern Star"
                """.formatted(port, mountLine, TLS);
    }

    private void start(String exposes) throws Exception {
        Identity identity = TlsTestCertificates.ec();
        Path secrets = tempDir.resolve("tls-secrets.yaml");
        Files.writeString(secrets, "TLS_CERTIFICATE: |\n" + indent(identity.certificatePem())
                + "TLS_PRIVATE_KEY: |\n" + indent(identity.privateKeyPem())
                + "CLIENT_CA_BUNDLE: |\n" + indent(TlsTestCertificates.otherEc().certificatePem()));
        String yaml = """
                ikanos: "%s"
                info:
                  title: "Exposed HTTPS Test"
                capability:
                  binds:
                    - namespace: "tls"
                      location: "%s"
                      keys:
                        TLS_CERTIFICATE: "TLS_CERTIFICATE"
                        TLS_PRIVATE_KEY: "TLS_PRIVATE_KEY"
                        CLIENT_CA_BUNDLE: "CLIENT_CA_BUNDLE"
                  exposes:
                %s""".formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), exposes);
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        capability = new Capability(spec);
        capability.start();
    }

    private static String indent(String pem) {
        return pem.lines().map(line -> "  " + line + "\n").reduce("", String::concat);
    }

    private static HttpClient client() throws Exception {
        return client(null);
    }

    private static HttpClient client(Identity presented) throws Exception {
        SSLContext context = presented == null ? TlsTestCertificates.ec().trustingContext()
                : presented.presentingContext(TlsTestCertificates.ec());
        return HttpClient.newBuilder().sslContext(context)
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        return get(port, path, null);
    }

    /** A GET presenting {@code client} as the client certificate, or none when it is null. */
    private static HttpResponse<String> get(int port, String path, Identity client)
            throws Exception {
        try (HttpClient client0 = client(client)) {
            return client0.send(HttpRequest.newBuilder(
                    URI.create("https://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static HttpResponse<String> toolsList(int port, String path) throws Exception {
        return toolsList(port, path, null);
    }

    private static HttpResponse<String> toolsList(int port, String path, Identity client)
            throws Exception {
        String version = ProtocolDispatcher.MCP_PROTOCOL_VERSION;
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":"
                + "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + version
                + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        try (HttpClient http = client(client)) {
            return http.send(HttpRequest.newBuilder(
                    URI.create("https://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("MCP-Protocol-Version", version)
                    .header("Mcp-Method", "tools/list")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    /** Writes {@code request} in clear to the HTTPS port and reads until the server closes. */
    private static void sendPlain(int port, String request) throws IOException {
        try (Socket socket = new Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            socket.getOutputStream().write(request.getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            InputStream in = socket.getInputStream();
            while (in.read() != -1) {
                // drain until the server closes the connection
            }
        } catch (SocketException closed) {
            // a reset is a close too
        }
    }

    /**
     * Captures every Logback event (Restlet and Netty log through SLF4J here) and every JUL
     * record, at all levels, each as its message followed by the whole throwable chain.
     */
    private static final class AllLevelsLogCapture implements AutoCloseable {

        private final ch.qos.logback.classic.Logger root = (ch.qos.logback.classic.Logger)
                LoggerFactory.getLogger(org.slf4j.Logger.ROOT_LOGGER_NAME);

        private final ch.qos.logback.classic.Level rootLevel = root.getLevel();

        private final ListAppender<ILoggingEvent> appender = new ListAppender<>();

        private final java.util.logging.Logger julRoot = java.util.logging.Logger.getLogger("");

        private final java.util.logging.Level julLevel = julRoot.getLevel();

        private final List<String> julEntries = new CopyOnWriteArrayList<>();

        private final Handler julHandler = new Handler() {
            @Override
            public void publish(LogRecord record) {
                julEntries.add(record.getLoggerName() + " " + record.getLevel() + " "
                        + record.getMessage() + chain(record.getThrown()));
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        };

        AllLevelsLogCapture() {
            appender.start();
            root.addAppender(appender);
            root.setLevel(ch.qos.logback.classic.Level.ALL);
            julHandler.setLevel(java.util.logging.Level.ALL);
            julRoot.addHandler(julHandler);
            julRoot.setLevel(java.util.logging.Level.ALL);
        }

        /** @return the entries once one contains {@code text}, or all of them after timeout */
        List<String> awaitEntry(String text, Duration timeout) throws InterruptedException {
            long deadline = System.nanoTime() + timeout.toNanos();
            List<String> result = entries();
            while (result.stream().noneMatch(entry -> entry.contains(text))
                    && System.nanoTime() < deadline) {
                Thread.sleep(50);
                result = entries();
            }
            assertTrue(result.stream().anyMatch(entry -> entry.contains(text)),
                    "Nothing was logged about " + text);
            return result;
        }

        List<String> entries() {
            List<String> result = new ArrayList<>(julEntries);
            synchronized (appender) {
                for (ILoggingEvent event : appender.list) {
                    StringBuilder entry = new StringBuilder(event.getLoggerName()).append(' ')
                            .append(event.getLevel()).append(' ')
                            .append(event.getFormattedMessage());
                    for (IThrowableProxy t = event.getThrowableProxy(); t != null;
                            t = t.getCause()) {
                        entry.append(" | ").append(t.getClassName()).append(": ")
                                .append(t.getMessage());
                    }
                    result.add(entry.toString());
                }
            }
            return result;
        }

        private static String chain(Throwable thrown) {
            StringBuilder result = new StringBuilder();
            for (Throwable t = thrown; t != null && t.getCause() != t; t = t.getCause()) {
                result.append(" | ").append(t);
            }
            return result.toString();
        }

        @Override
        public void close() {
            root.setLevel(rootLevel);
            root.detachAppender(appender);
            appender.stop();
            julRoot.setLevel(julLevel);
            julRoot.removeHandler(julHandler);
        }
    }

    /**
     * Completes a TLS handshake offering only {@code protocol} and, when given, {@code group}.
     *
     * @return the negotiated protocol
     * @throws IOException when the server refuses the handshake
     */
    private static String handshake(int port, String protocol, String group) throws Exception {
        SSLContext context = TlsTestCertificates.ec().trustingContext();
        try (SSLSocket socket =
                (SSLSocket) context.getSocketFactory().createSocket("127.0.0.1", port)) {
            socket.setSoTimeout(10_000);
            SSLParameters parameters = socket.getSSLParameters();
            parameters.setProtocols(new String[] {protocol});
            if (group != null) {
                parameters.setNamedGroups(new String[] {group});
            }
            socket.setSSLParameters(parameters);
            socket.startHandshake();
            return socket.getSession().getProtocol();
        }
    }
}
