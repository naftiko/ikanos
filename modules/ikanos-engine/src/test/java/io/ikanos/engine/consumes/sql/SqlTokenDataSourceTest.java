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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.ServerSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.engine.consumes.http.TestPki;

/**
 * What the MySQL, MariaDB and SQL Server drivers do with a token, with a server that only plays
 * the login.
 */
class SqlTokenDataSourceTest {

    private static final String TOKEN = "db.example.com:3306/?Action=connect&DBUser=app"
            + "&X-Amz-Signature=0123456789abcdef0123456789abcdef0123456789abcdef";

    @TempDir
    static Path directory;
    private static TestPki trusted;
    private static Map<String, String> mysqlTrust;
    private static Map<String, String> mariadbTrust;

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
        mysqlTrust = Map.of("trustCertificateKeyStoreUrl", store.toUri().toString(),
                "trustCertificateKeyStoreType", "PKCS12",
                "trustCertificateKeyStorePassword", "changeit");
        mariadbTrust = Map.of("serverSslCert", pem.toString());
    }

    private static SqlTokenDataSource source(String driver, String host, int port,
            Map<String, String> properties) {
        SqlTokenTarget target = SqlTokenTarget.of("here",
                "jdbc:" + driver + "://" + host + ":" + port, properties, false, 30);
        return new SqlTokenDataSource(SqlTokenDataSource.driver(target.url(), null), target,
                "app", "test", new SqlTokenSource() {
                    @Override
                    public String token() {
                        return TOKEN;
                    }

                    @Override
                    public void close() {
                        // nothing to close
                    }
                });
    }

    private static Map<String, String> trust(String driver) {
        return "mysql".equals(driver) ? mysqlTrust : mariadbTrust;
    }

    private static String trace(Throwable e) {
        StringWriter text = new StringWriter();
        e.printStackTrace(new PrintWriter(text, true));
        return text.toString();
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb"})
    void getConnectionShouldSendTheWholeTokenOverCheckedTls(String driver) throws Exception {
        try (FakeMySqlServer server = new FakeMySqlServer(trusted.server(), false)) {
            SqlTokenDataSource source = source(driver, "localhost", server.port(), trust(driver));

            SQLException refused = assertThrows(SQLException.class, source::getConnection);

            assertEquals(List.of(TOKEN), server.passwords(), trace(refused));
            assertEquals("The database refused the login",
                    SqlConsumedResult.loginProblem(refused), trace(refused));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb"})
    void getConnectionShouldSendNothingToAServerOfAnUnknownAuthority(String driver)
            throws Exception {
        TestPki.Issued unknown = TestPki.authority("Other CA").server();
        try (FakeMySqlServer server = new FakeMySqlServer(unknown, false)) {
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), trust(driver))::getConnection);
            // and with the trust store of the JVM
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), Map.of())::getConnection);

            assertEquals(List.of(), server.passwords());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb"})
    void getConnectionShouldSendNothingToASelfSignedServer(String driver) throws Exception {
        TestPki.Issued selfSigned = TestPki.authority("localhost").authority();
        try (FakeMySqlServer server = new FakeMySqlServer(selfSigned, false)) {
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), Map.of())::getConnection);

            assertEquals(List.of(), server.passwords());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb"})
    void getConnectionShouldSendNothingToAServerOfAnotherName(String driver) throws Exception {
        try (FakeMySqlServer server = new FakeMySqlServer(trusted.server("other.example.com"),
                false)) {
            assertThrows(SQLException.class,
                    source(driver, "localhost", server.port(), trust(driver))::getConnection);

            assertEquals(List.of(), server.passwords());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"mysql", "mariadb"})
    void getConnectionShouldSendNothingToAServerWithoutTls(String driver) throws Exception {
        try (FakeMySqlServer server = new FakeMySqlServer(null, false)) {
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
        SqlTokenDataSource source = new SqlTokenDataSource(
                SqlTokenDataSource.driver(target.url(), null), target, "app", "test",
                new SqlTokenSource() {
                    @Override
                    public String token() throws SqlTokenException {
                        throw new SqlTokenException("nobody home", null);
                    }

                    @Override
                    public void close() {
                        // nothing to close
                    }
                });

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

    @Test
    void driverShouldSayThatNoneAcceptsTheUrl() {
        assertTrue(assertThrows(IllegalStateException.class,
                () -> SqlTokenDataSource.driver("jdbc:none://x", null)).getMessage()
                .contains("no JDBC driver accepts connection.url"));
        assertTrue(assertThrows(IllegalStateException.class,
                () -> SqlTokenDataSource.driver("jdbc:mysql://x", "org.postgresql.Driver"))
                .getMessage().contains("does not accept connection.url"));
        assertTrue(assertThrows(IllegalStateException.class,
                () -> SqlTokenDataSource.driver("jdbc:mysql://x", "no.such.Driver"))
                .getMessage().contains("cannot load"));
    }
}
