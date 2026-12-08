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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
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
                + "TLS_PRIVATE_KEY: |\n" + indent(identity.privateKeyPem()));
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
        return HttpClient.newBuilder().sslContext(TlsTestCertificates.ec().trustingContext())
                .connectTimeout(Duration.ofSeconds(5)).build();
    }

    private static HttpResponse<String> get(int port, String path) throws Exception {
        try (HttpClient client = client()) {
            return client.send(HttpRequest.newBuilder(
                    URI.create("https://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(10)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }
    }

    private static HttpResponse<String> toolsList(int port, String path) throws Exception {
        String version = ProtocolDispatcher.MCP_PROTOCOL_VERSION;
        String body = "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/list\",\"params\":"
                + "{\"_meta\":{\"io.modelcontextprotocol/protocolVersion\":\"" + version
                + "\",\"io.modelcontextprotocol/clientCapabilities\":{}}}}";
        try (HttpClient client = client()) {
            return client.send(HttpRequest.newBuilder(
                    URI.create("https://127.0.0.1:" + port + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json")
                    .header("MCP-Protocol-Version", version)
                    .header("Mcp-Method", "tools/list")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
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
