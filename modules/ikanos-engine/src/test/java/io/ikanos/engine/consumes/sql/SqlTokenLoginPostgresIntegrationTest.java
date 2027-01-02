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
package io.ikanos.engine.consumes.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.http.TestPki;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.sql.SqlAuthenticationSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;

/**
 * A cloud login against a real PostgreSQL server that behaves as a managed one: the {@code app}
 * user signs in over TLS only, with a password sent in clear inside it, and each token replaces
 * the previous one, which then no longer works.
 */
class SqlTokenLoginPostgresIntegrationTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    @TempDir(cleanup = org.junit.jupiter.api.io.CleanupMode.NEVER)
    static Path directory;
    private static Path authority;
    private static EmbeddedPostgres server;

    /** Set while this test itself changes the password, in a statement the driver may log. */
    private static final ThreadLocal<Boolean> ROTATING = ThreadLocal.withInitial(() -> false);

    private final RotatingTokens tokens = new RotatingTokens();
    private final List<String> logs = new CopyOnWriteArrayList<>();
    private final Handler recorder = new Handler() {
        @Override
        public void publish(LogRecord entry) {
            if (ROTATING.get()) {
                return;
            }
            StringWriter text = new StringWriter();
            text.write(entry.getMessage() + " "
                    + java.util.Arrays.toString(entry.getParameters()));
            if (entry.getThrown() != null) {
                entry.getThrown().printStackTrace(new PrintWriter(text, true));
            }
            logs.add(text.toString());
        }

        @Override
        public void flush() {
            // nothing is buffered
        }

        @Override
        public void close() {
            // nothing to close
        }
    };
    private SqlClientAdapter adapter;

    @BeforeAll
    static void startServer() throws Exception {
        TestPki pki = TestPki.authority("Managed Database Test CA");
        TestPki.Issued certificate = pki.server();
        authority = Files.writeString(directory.resolve("ca.pem"),
                pki.authority().certificatePem());
        Path cert = Files.writeString(directory.resolve("server.crt"),
                certificate.certificatePem());
        Path key = Files.writeString(directory.resolve("server.key"), certificate.keyPem());
        if (key.getFileSystem().supportedFileAttributeViews().contains("posix")) {
            Files.setPosixFilePermissions(key, PosixFilePermissions.fromString("rw-------"));
        }
        Path access = Files.writeString(directory.resolve("pg_hba.conf"), """
                host    all postgres 127.0.0.1/32 trust
                host    all postgres ::1/128      trust
                hostssl all app      all          password
                """);
        server = EmbeddedPostgres.builder().setServerConfig("ssl", "on")
                .setServerConfig("ssl_cert_file", path(cert))
                .setServerConfig("ssl_key_file", path(key))
                .setServerConfig("hba_file", path(access)).start();
        admin("create role app login");
    }

    private static String path(Path file) {
        return file.toAbsolutePath().toString().replace('\\', '/');
    }

    @AfterAll
    static void stopServer() throws Exception {
        if (server != null) {
            server.close();
        }
    }

    private static void admin(String sql) throws SQLException {
        try (Connection connection = server.getPostgresDatabase().getConnection();
                Statement statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    /** Each token works until the next one is given, as if it had expired. */
    private static final class RotatingTokens implements SqlTokenProvider {

        final List<String> given = new CopyOnWriteArrayList<>();
        volatile boolean cloudDown;
        volatile boolean refused;
        volatile int closed;

        @Override
        public String type() {
            return SqlAuthenticationSpec.AWS;
        }

        @Override
        public void check(SqlTokenRequest request) {
            // every database
        }

        @Override
        public SqlTokenSource open(SqlTokenRequest request) {
            return new SqlTokenSource() {
                @Override
                public String token() throws SqlTokenException {
                    if (cloudDown) {
                        throw new SqlTokenException("the cloud is down", null);
                    }
                    String token = "token-" + UUID.randomUUID();
                    ROTATING.set(true);
                    try {
                        admin("alter role app password '" + (refused ? "other" : token) + "'");
                    } catch (SQLException e) {
                        throw new SqlTokenException("cannot rotate", e);
                    } finally {
                        ROTATING.set(false);
                    }
                    given.add(token);
                    return token;
                }

                @Override
                public void close() {
                    closed++;
                }
            };
        }
    }

    @BeforeEach
    void recordLogs() {
        for (String name : List.of("", "org.postgresql")) {
            Logger.getLogger(name).addHandler(recorder);
        }
        Logger.getLogger("org.postgresql").setLevel(Level.ALL);
    }

    @AfterEach
    void stop() throws Exception {
        for (String name : List.of("", "org.postgresql")) {
            Logger.getLogger(name).removeHandler(recorder);
        }
        Logger.getLogger("org.postgresql").setLevel(null);
        if (adapter != null) {
            adapter.stop();
        }
        for (String token : tokens.given) {
            for (String entry : logs) {
                assertFalse(entry.contains(token),
                        () -> "a token reached the logs: " + entry.replace(token, "<token>"));
            }
        }
    }

    private SqlClientAdapter adapter(String discovery, String properties, int maxSize)
            throws Exception {
        SqlClientSpec spec = (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: erp
                discovery: "%s"
                connection:
                  url: "jdbc:postgresql://localhost:%d/postgres"
                  username: app
                  authentication: { type: awsCredentialChain }
                  properties: %s
                pool: { maxSize: %d, minIdle: 0, connectionTimeoutMs: 3000 }
                procedures:
                  session:
                    statement: >-
                      select pid, ssl, current_user as who from pg_stat_ssl
                      where pid = pg_backend_pid()
                """.formatted(discovery, server.getPort(), properties, maxSize),
                ClientSpec.class);
        adapter = new SqlClientAdapter(null, spec, List.of(tokens));
        return adapter;
    }

    private SqlClientAdapter started(String discovery, int maxSize) throws Exception {
        adapter(discovery, "{ sslrootcert: \"" + path(authority) + "\" }", maxSize).start();
        return adapter;
    }

    private ConsumedResult call() throws Exception {
        return adapter.prepare("session", Map.of()).invoke();
    }

    @Test
    void callShouldSignInOverTlsAsTheUser() throws Exception {
        started("verify", 1);

        ConsumedResult result = call();

        assertEquals(200, result.status());
        assertTrue(result.document().at("/rows/0/ssl").asBoolean(), result.text());
        assertEquals("app", result.document().at("/rows/0/who").asString());
        assertTrue(logs.stream().anyMatch(entry -> entry.contains("Password")),
                "the check of the logs needs the driver's trace of the login");
    }

    @Test
    void newConnectionShouldGetAFreshTokenWithoutStoppingTheOthers() throws Exception {
        started("off", 3);
        List<Connection> held = new ArrayList<>();
        try {
            for (int i = 0; i < 3; i++) {
                held.add(adapter.dataSource().getConnection());
            }
            // Each token was refused as soon as the next was given, yet every connection works
            assertEquals(3, tokens.given.size());
            for (Connection connection : held) {
                assertTrue(connection.isValid(5));
            }
        } finally {
            for (Connection connection : held) {
                connection.close();
            }
        }
    }

    @Test
    void replacedConnectionShouldGetAFreshToken() throws Exception {
        started("off", 1);
        int first = call().document().at("/rows/0/pid").asInt();
        adapter.dataSource().getHikariPoolMXBean().softEvictConnections();

        ConsumedResult second = call();

        assertEquals(200, second.status());
        assertNotEquals(first, second.document().at("/rows/0/pid").asInt());
        assertEquals(2, tokens.given.size());
    }

    @Test
    void callShouldAnswer503WhenTheCloudGivesNoTokenAndRecover() throws Exception {
        tokens.cloudDown = true;
        started("off", 1);

        ConsumedResult failed = call();

        assertEquals(503, failed.status());
        assertEquals("No cloud credential to sign in to the database with", failed.reason());
        assertTrue(String.join("\n", logs).contains("the cloud is down"));
        tokens.cloudDown = false;
        // HikariCP waits longer and longer between two failed connections, up to five seconds
        ConsumedResult next = call();
        for (int i = 0; i < 5 && next.status() == 503; i++) {
            next = call();
        }
        assertEquals(200, next.status());
    }

    @Test
    void callShouldAnswer503AndSayThatTheDatabaseRefusedTheLogin() throws Exception {
        tokens.refused = true;
        started("off", 1);

        ConsumedResult failed = call();

        assertEquals(503, failed.status());
        assertEquals("The database refused the login", failed.reason());
    }

    @Test
    void startShouldSendNothingToAServerTheJvmDoesNotTrust() throws Exception {
        adapter("verify", "{}", 1);

        IllegalStateException failed = assertThrows(IllegalStateException.class,
                () -> adapter.start());

        assertTrue(failed.getMessage().contains("cannot connect (SQLState 08"),
                failed.getMessage());
        assertEquals(1, tokens.closed);
    }

    @Test
    void stopShouldCloseTheTokenSource() throws Exception {
        started("off", 1);

        adapter.stop();

        assertEquals(1, tokens.closed);
    }
}
