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
package io.ikanos.sql.iam.gcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import java.io.File;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.CleanupMode;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.postgresql.Driver;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.engine.consumes.http.TestPki;
import io.ikanos.spec.util.VersionHelper;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

/**
 * The shipped {@code ikanos.jar} serves a capability that signs in with a token, on the class path
 * of the image: {@code ikanos.jar}, then a directory with the {@code -all} jar of this module. The
 * PostgreSQL server is a real one, over TLS; the token endpoint is a stand-in. It runs after
 * {@code package}, which builds both jars.
 */
class GcpSqlLoginPackagedIT {

    private static final String TOKEN = "stand-in-cloud-token-0123456789";

    @TempDir(cleanup = CleanupMode.NEVER)
    static Path directory;
    private static EmbeddedPostgres database;
    private static HttpServer cloud;
    private static final AtomicInteger ASKED = new AtomicInteger();

    @BeforeAll
    static void startStandIns() throws Exception {
        TestPki pki = TestPki.authority("Managed Database Test CA");
        TestPki.Issued server = pki.server();
        Files.writeString(directory.resolve("ca.pem"), pki.authority().certificatePem());
        Path certificate = Files.writeString(directory.resolve("server.crt"),
                server.certificatePem());
        Path key = Files.writeString(directory.resolve("server.key"), server.keyPem());
        if (key.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        }
        Path access = Files.writeString(directory.resolve("pg_hba.conf"), """
                host    all postgres       127.0.0.1/32 trust
                host    all postgres       ::1/128      trust
                hostssl all "app@test.iam" all          password
                """);
        database = EmbeddedPostgres.builder().setServerConfig("ssl", "on")
                .setServerConfig("ssl_cert_file", path(certificate))
                .setServerConfig("ssl_key_file", path(key))
                .setServerConfig("hba_file", path(access)).start();
        try (Connection connection = database.getPostgresDatabase().getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute("create role \"app@test.iam\" login password '" + TOKEN + "'");
        }

        cloud = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0);
        cloud.createContext("/token", exchange -> {
            exchange.getRequestBody().readAllBytes();
            ASKED.incrementAndGet();
            byte[] body = ("{\"access_token\":\"" + TOKEN
                    + "\",\"token_type\":\"Bearer\",\"expires_in\":3600}")
                    .getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, body.length);
            try (exchange) {
                exchange.getResponseBody().write(body);
            }
        });
        cloud.start();
        Files.writeString(directory.resolve("credentials.json"), """
                {"type": "service_account", "project_id": "test", "client_id": "1",
                 "client_email": "app@test.iam.gserviceaccount.com", "private_key_id": "k1",
                 "private_key": "%s", "token_uri": "http://127.0.0.1:%d/token"}
                """.formatted(TestPki.keyPem(TestPki.rsa().getPrivate()).replace("\r", "")
                        .replace("\n", "\\n"), cloud.getAddress().getPort()));
    }

    @AfterAll
    static void stopStandIns() throws Exception {
        if (cloud != null) {
            cloud.stop(0);
        }
        if (database != null) {
            database.close();
        }
    }

    private static String path(Path file) {
        return file.toAbsolutePath().toString().replace('\\', '/');
    }

    private static int freePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }

    private static Path capability(int port) throws IOException {
        return Files.writeString(directory.resolve("capability-" + port + ".yml"), """
                ikanos: "%s"
                info:
                  title: SQL cloud login
                  description: Reads the session of a cloud login.
                capability:
                  consumes:
                    - type: sql
                      namespace: erp
                      description: A managed PostgreSQL server.
                      connection:
                        url: "jdbc:postgresql://localhost:%d/postgres"
                        username: "app@test.iam"
                        authentication: { type: gcpIam }
                        properties: { sslrootcert: "%s" }
                      procedures:
                        get-session:
                          description: Who signed in, and whether over TLS.
                          statement: >-
                            select ssl, current_user as who from pg_stat_ssl
                            where pid = pg_backend_pid()
                  exposes:
                    - type: rest
                      address: localhost
                      port: %d
                      namespace: erp-rest
                      resources:
                        session:
                          path: /session
                          description: The session.
                          operations:
                            get-session:
                              method: GET
                              call: erp.get-session
                """.formatted(VersionHelper.getSchemaVersion(), database.getPort(),
                        path(directory.resolve("ca.pem")), port));
    }

    /** @param vendorJar whether the extension directory also holds the jar of pgjdbc itself */
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void serveShouldSignInToPostgresqlWithATokenAndAnswerAQuery(boolean vendorJar)
            throws Exception {
        Path jar = Path.of("..", "ikanos-cli", "target", "ikanos.jar").toAbsolutePath()
                .normalize();
        assertTrue(Files.exists(jar), "the build makes " + jar);
        Path extensions = Files.createDirectory(directory.resolve("lib-" + vendorJar));
        Path module;
        try (var built = Files.list(Path.of("target"))) {
            module = built.filter(file -> file.toString().endsWith("-all.jar")).findFirst()
                    .orElseThrow();
        }
        Files.copy(module, extensions.resolve("login.jar"));
        if (vendorJar) {
            Files.copy(Path.of(Driver.class.getProtectionDomain().getCodeSource().getLocation()
                    .toURI()), extensions.resolve("postgresql.jar"));
        }
        int port = freePort();
        int before = ASKED.get();
        Path output = directory.resolve("serve-" + vendorJar + ".log");
        ProcessBuilder serve = new ProcessBuilder(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-Xmx384m",
                "-cp", jar + File.pathSeparator + extensions + File.separator + "*",
                "io.ikanos.Cli", "serve", capability(port).toString()).directory(
                        directory.toFile()).redirectErrorStream(true)
                                .redirectOutput(output.toFile());
        serve.environment().put("GOOGLE_APPLICATION_CREDENTIALS",
                directory.resolve("credentials.json").toString());
        Process process = serve.start();
        HttpResponse<String> answer;
        try {
            answer = answer(process, port, output);
        } finally {
            process.destroy();
            if (!process.waitFor(20, TimeUnit.SECONDS)) {
                process.destroyForcibly().waitFor();
            }
        }

        String log = Files.readString(output);
        assertEquals(200, answer.statusCode(), () -> answer.body() + "\n" + log);
        assertTrue(answer.body().contains("\"who\":\"app@test.iam\""), answer.body());
        assertTrue(answer.body().contains("\"ssl\":true"), answer.body());
        assertTrue(ASKED.get() > before);
        assertFalse(log.contains(TOKEN), "the token reached the log");
    }

    private static HttpResponse<String> answer(Process process, int port, Path output)
            throws Exception {
        HttpRequest request = HttpRequest.newBuilder(
                URI.create("http://localhost:" + port + "/session"))
                .timeout(Duration.ofSeconds(60)).build();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(180);
        try (HttpClient client = HttpClient.newHttpClient()) {
            while (System.nanoTime() < end) {
                if (!process.isAlive()) {
                    return fail("serve ended: " + Files.readString(output));
                }
                try {
                    return client.send(request, HttpResponse.BodyHandlers.ofString());
                } catch (java.net.ConnectException notYet) {
                    Thread.sleep(250);
                }
            }
        }
        return fail("serve does not listen: " + Files.readString(output));
    }
}
