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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;
import java.sql.Statement;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.engine.consumes.http.TestPki;

/**
 * What the drivers do with a token, with a server that only plays the login.
 */
class SqlTokenDataSourceTest {

    private static final String TOKEN = "db.example.com:3306/?Action=connect&DBUser=app"
            + "&X-Amz-Signature=0123456789abcdef0123456789abcdef0123456789abcdef";

    @TempDir
    static Path directory;
    private static TestPki trusted;
    private static Map<String, Map<String, String>> trust;

    @BeforeAll
    static void createTrust() throws Exception {
        trusted = TestPki.authority("Database Test CA");
        Path pem = Files.writeString(directory.resolve("ca.pem"),
                trusted.authority().certificatePem());
        Path store = directory.resolve("ca.p12");
        java.security.KeyStore keys = java.security.KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setCertificateEntry("ca", trusted.authority().certificate());
        try (java.io.OutputStream out = Files.newOutputStream(store)) {
            keys.store(out, "changeit".toCharArray());
        }
        trust = Map.of("postgresql", Map.of("sslrootcert", pem.toString()),
                "mysql", Map.of("trustCertificateKeyStoreUrl", store.toUri().toString(),
                        "trustCertificateKeyStoreType", "PKCS12",
                        "trustCertificateKeyStorePassword", "changeit"),
                "mariadb", Map.of("serverSslCert", pem.toString()),
                "sqlserver", Map.of("trustStore", store.toString(), "trustStoreType", "PKCS12",
                        "trustStorePassword", "changeit", "connectRetryCount", "0"));
    }

    private static FakeDatabaseServer server(String driver, TestPki.Issued certificate)
            throws Exception {
        return switch (driver) {
            case "postgresql" -> new FakePostgresServer(certificate);
            case "sqlserver" -> new FakeSqlServer(certificate);
            default -> new FakeMySqlServer(certificate, false);
        };
    }

    private static SqlTokenSource always(String token) {
        return new SqlTokenSource() {
            @Override
            public String token() {
                return token;
            }

            @Override
            public void close() {
                // nothing to close
            }
        };
    }

    private static SqlTokenDataSource source(String driver, String host, int port,
            Map<String, String> properties) {
        return source(driver, host, port, properties, 30);
    }

    private static SqlTokenDataSource source(String driver, String host, int port,
            Map<String, String> properties, int callTimeoutSeconds) {
        SqlTokenTarget target = SqlTokenTarget.of("here",
                "jdbc:" + driver + "://" + host + ":" + port + ("postgresql".equals(driver)
                        ? "/" : ""), properties, false, callTimeoutSeconds);
        return source(target, always(TOKEN), 20_000);
    }

    private static SqlTokenDataSource source(SqlTokenTarget target, SqlTokenSource tokens,
            long wait) {
        return new SqlTokenDataSource(SqlTokenDriver.of(target.driver()).find(target.url(), null),
                target, "app", "test", tokens, wait);
    }

    private static Map<String, String> trust(String driver, String... more) {
        Map<String, String> properties = new java.util.HashMap<>(trust.get(driver));
        for (int i = 0; i < more.length; i += 2) {
            properties.put(more[i], more[i + 1]);
        }
        return properties;
    }

    /** The trust store of the JVM, which does not know the authorities of these tests. */
    private static Map<String, String> untrusted(String driver) {
        return "sqlserver".equals(driver) ? Map.of("connectRetryCount", "0") : Map.of();
    }

    private static String trace(Throwable e) {
        StringWriter text = new StringWriter();
        e.printStackTrace(new PrintWriter(text, true));
        return text.toString();
    }

    @ParameterizedTest
    @ValueSource(strings = {"postgresql", "mysql", "mariadb", "sqlserver"})
    void getConnectionShouldSendTheWholeTokenOverCheckedTls(String driver) throws Exception {
        try (FakeDatabaseServer server = server(driver, trusted.server())) {
            SqlTokenDataSource source = source(driver, "localhost", server.port(), trust(driver));

            SQLException refused = assertThrows(SQLException.class, source::getConnection);

            assertEquals(List.of(TOKEN), server.passwords(), trace(refused));
            assertEquals("The database refused the login",
                    SqlConsumedResult.loginProblem(refused), trace(refused));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"postgresql", "mysql", "mariadb", "sqlserver"})
    void getConnectionShouldSendNothingToAServerOfAnUnknownAuthority(String driver)
            throws Exception {
        TestPki.Issued unknown = TestPki.authority("Other CA").server();
        try (FakeDatabaseServer server = server(driver, unknown)) {
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), trust(driver))::getConnection);
            // and with the trust store of the JVM
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), untrusted(driver))::getConnection);

            assertEquals(List.of(), server.passwords());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"postgresql", "mysql", "mariadb", "sqlserver"})
    void getConnectionShouldSendNothingToASelfSignedServer(String driver) throws Exception {
        TestPki.Issued selfSigned = TestPki.authority("localhost").authority();
        try (FakeDatabaseServer server = server(driver, selfSigned)) {
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), untrusted(driver))::getConnection);

            assertEquals(List.of(), server.passwords());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"postgresql", "mysql", "mariadb", "sqlserver"})
    void getConnectionShouldSendNothingToAServerOfAnotherName(String driver) throws Exception {
        try (FakeDatabaseServer server = server(driver,
                trusted.server("other.example.com"))) {
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), trust(driver))::getConnection);

            assertEquals(List.of(), server.passwords());
        }
    }

    /** The MariaDB driver sent the token to such a server before 3.5.9. */
    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb"})
    void getConnectionShouldSendNothingToASelfSignedServerThatAsksInItsGreeting(String driver)
            throws Exception {
        try (FakeMySqlServer server = FakeMySqlServer.askingAtOnce(
                TestPki.authority("localhost").server())) {
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), Map.of())::getConnection);

            assertEquals(List.of(), server.passwords());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"postgresql", "mysql", "mariadb", "sqlserver"})
    void getConnectionShouldSendNothingToAServerWithoutTls(String driver) throws Exception {
        try (FakeDatabaseServer server = server(driver, null)) {
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), trust(driver))::getConnection);

            assertEquals(List.of(), server.passwords());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb"})
    void getConnectionShouldReplaceAnErrorThatQuotesTheToken(String driver) throws Exception {
        try (FakeMySqlServer server = new FakeMySqlServer(trusted.server(), true)) {
            SQLException refused = assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), trust(driver))::getConnection);

            assertEquals(1, server.passwords().size());
            assertFalse(trace(refused).contains("X-Amz-Signature"), trace(refused));
            assertEquals("The database refused the login",
                    SqlConsumedResult.loginProblem(refused));
        }
    }

    @Test
    void getConnectionShouldHandMssqlJdbcATokenItAccepts() throws Exception {
        int closed;
        try (ServerSocket socket = new ServerSocket(0)) {
            closed = socket.getLocalPort();
        }

        SQLException unreachable = assertThrows(SQLException.class,
                source("sqlserver", "localhost", closed, Map.of("loginTimeout", "2",
                        "connectRetryCount", "0"))::getConnection);

        // 08S01: the driver took its settings and the token, then tried to connect
        assertEquals("08S01", unreachable.getSQLState(), trace(unreachable));
        assertFalse(trace(unreachable).contains("X-Amz-Signature"));
    }

    @Test
    void getConnectionShouldSayThatTheCloudGaveNoToken() {
        SqlTokenTarget target = SqlTokenTarget.of("here", "jdbc:mysql://localhost:1/erp",
                Map.of(), false, 30);
        SqlTokenDataSource source = source(target, new SqlTokenSource() {
            @Override
            public String token() throws SqlTokenException {
                throw new SqlTokenException("nobody home", null);
            }

            @Override
            public void close() {
                // nothing to close
            }
        }, 20_000);

        SQLException none = assertThrows(SQLException.class, source::getConnection);

        assertInstanceOf(SqlTokenDataSource.NoTokenException.class, none);
        assertEquals("test: nobody home", none.getMessage());
        assertEquals("No cloud credential to sign in to the database with",
                SqlConsumedResult.loginProblem(none));
    }

    @Test
    void quotesShouldFindATokenInAnyLinkedException() {
        SQLException outer = new SQLException("failed");
        SQLException next = new SQLException("next");
        next.addSuppressed(new IllegalStateException("password=" + TOKEN));
        outer.setNextException(next);

        assertTrue(SqlTokenDataSource.quotes(outer, TOKEN));
        assertFalse(SqlTokenDataSource.quotes(new SQLException("Access denied"), TOKEN));
    }

    /** Settings that make a driver skip or replace the check of the host name, or keep a token. */
    @ParameterizedTest
    @CsvSource({"sqlserver,fips,true", "sqlserver,hostNameInCertificate,other.example.com",
        "sqlserver,ho\u017FtNameInCertificate,other.example.com",
        "sqlserver,tru\u017FtServerCertificate,true",
        "postgresql,sslmode,verify-ca", "mysql,sslMode,VERIFY_CA", "mariadb,sslMode,verify-ca"})
    void getConnectionShouldSendNothingToAServerOfAnotherNameWhateverTheSettings(String driver,
            String setting, String value) throws Exception {
        try (FakeDatabaseServer server = server(driver, trusted.server("other.example.com"))) {
            assertThrows(Exception.class, () -> source(driver, "localhost", server.port(),
                    trust(driver, setting, value)).getConnection());

            assertEquals(List.of(), server.passwords());
        }
    }

    @Test
    void getConnectionShouldCheckAStrictSqlServerToo() throws Exception {
        try (FakeSqlServer good = new FakeSqlServer(trusted.server());
                FakeSqlServer other = new FakeSqlServer(trusted.server("other.example.com"))) {
            assertThrows(SQLException.class, source("sqlserver", "localhost", good.port(),
                    trust("sqlserver", "encrypt", "strict"))::getConnection);
            assertThrows(SQLException.class, source("sqlserver", "localhost", other.port(),
                    trust("sqlserver", "encrypt", "strict"))::getConnection);

            assertEquals(List.of(TOKEN), good.passwords());
            assertEquals(List.of(), other.passwords());
        }
    }

    /** The driver ends the query by signing in again, which an expired token cannot do. */
    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb"})
    void callShouldEndWhenTheTokenOfItsConnectionExpiredAndTheServerHangs(String driver)
            throws Exception {
        try (FakeMySqlServer server = FakeMySqlServer.takingOneLogin(trusted.server());
                Connection connection = source(driver, "localhost", server.port(), trust(driver),
                        1).getConnection();
                Statement statement = connection.createStatement()) {
            statement.setQueryTimeout(1);

            try {
                assertTimeoutPreemptively(Duration.ofSeconds(20), () -> assertThrows(
                        SQLException.class, () -> statement.executeQuery("select sleep(3600)")));
            } finally {
                // A driver that still waits would hold up the close of its connection
                server.close();
            }

            assertEquals(List.of(TOKEN, TOKEN), server.passwords());
        }
    }

    /** A cloud that answers when told to. */
    private static final class SlowTokens implements SqlTokenSource {

        final CountDownLatch answer = new CountDownLatch(1);
        final AtomicInteger asked = new AtomicInteger();
        final CountDownLatch interrupted = new CountDownLatch(1);

        @Override
        public String token() throws SqlTokenException {
            asked.incrementAndGet();
            try {
                answer.await();
            } catch (InterruptedException e) {
                interrupted.countDown();
                throw new SqlTokenException("interrupted", e);
            }
            return TOKEN;
        }

        @Override
        public void close() {
            // nothing to close
        }
    }

    @Test
    void getConnectionShouldNotWaitForASlowCloudAndShouldJoinItsAnswer() throws Exception {
        SlowTokens tokens = new SlowTokens();
        try (FakeDatabaseServer server = server("mysql", trusted.server());
                SqlTokenDataSource source = source(SqlTokenTarget.of("here",
                        "jdbc:mysql://localhost:" + server.port(), trust("mysql"), false, 30),
                        tokens, 200)) {
            for (int i = 0; i < 2; i++) {
                SQLException late = assertThrows(SQLException.class, source::getConnection);
                assertEquals("test: no token after 200 ms; pool.connectionTimeoutMs sets how long"
                        + " a call waits", late.getMessage());
            }
            assertEquals(1, tokens.asked.get());
            SQLTransientConnectionException timeout =
                    new SQLTransientConnectionException("timed out", null, null);
            assertEquals("No cloud credential to sign in to the database with",
                    SqlConsumedResult.loginProblem(source.explained(timeout)));

            tokens.answer.countDown();
            assertThrows(SQLException.class, source::getConnection);

            assertEquals(List.of(TOKEN), server.passwords());
            assertNull(source.explained(timeout).getCause());
        }
    }

    @Test
    void closeShouldInterruptARequestThatIsStillRunning() throws Exception {
        SlowTokens tokens = new SlowTokens();
        SqlTokenDataSource source = source(SqlTokenTarget.of("here",
                "jdbc:mysql://localhost:1/erp", Map.of(), false, 30), tokens, 100);
        assertThrows(SQLException.class, source::getConnection);

        source.close();

        assertTrue(tokens.interrupted.await(10, TimeUnit.SECONDS));
    }
}
