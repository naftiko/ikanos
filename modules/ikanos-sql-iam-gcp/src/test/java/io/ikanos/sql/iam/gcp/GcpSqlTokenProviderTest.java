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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.KeyPairGenerator;
import java.util.Base64;
import java.util.List;
import java.util.ServiceLoader;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import com.google.auth.oauth2.GoogleCredentials;
import com.sun.net.httpserver.HttpServer;
import io.ikanos.engine.consumes.sql.SqlTokenException;
import io.ikanos.engine.consumes.sql.SqlTokenProvider;
import io.ikanos.engine.consumes.sql.SqlTokenRequest;
import io.ikanos.engine.consumes.sql.SqlTokenSource;

/** Tokens of a throwaway service account, asked of a stand-in token endpoint. */
class GcpSqlTokenProviderTest {

    private final List<String> assertions = new CopyOnWriteArrayList<>();
    private HttpServer endpoint;
    private volatile int lifetime = 3600;
    private volatile int status = 200;

    @BeforeEach
    void startEndpoint() throws IOException {
        endpoint = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0),
                0);
        endpoint.createContext("/token", exchange -> {
            String form = URLDecoder.decode(new String(exchange.getRequestBody().readAllBytes(),
                    StandardCharsets.UTF_8), StandardCharsets.UTF_8);
            String jwt = form.substring(form.indexOf("assertion=") + 10);
            assertions.add(new String(Base64.getUrlDecoder().decode(jwt.split("\\.")[1]),
                    StandardCharsets.UTF_8));
            byte[] body = (status == 200
                    ? "{\"access_token\":\"token-" + assertions.size()
                            + "\",\"token_type\":\"Bearer\",\"expires_in\":" + lifetime + "}"
                    : "{\"error\":\"invalid_grant\"}").getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, body.length);
            try (exchange) {
                exchange.getResponseBody().write(body);
            }
        });
        endpoint.start();
    }

    @AfterEach
    void stopEndpoint() {
        endpoint.stop(0);
    }

    private GoogleCredentials serviceAccount() throws IOException {
        String key;
        try {
            KeyPairGenerator keys = KeyPairGenerator.getInstance("RSA");
            keys.initialize(2048);
            key = Base64.getEncoder().encodeToString(
                    keys.generateKeyPair().getPrivate().getEncoded());
        } catch (java.security.NoSuchAlgorithmException e) {
            throw new IOException(e);
        }
        String label = " PRIVATE" + " KEY-----";
        String json = """
                {"type": "service_account", "project_id": "test", "client_id": "1",
                 "client_email": "app@test.iam.gserviceaccount.com", "private_key_id": "k1",
                 "private_key": "-----BEGIN%s\\n%s\\n-----END%s\\n",
                 "token_uri": "http://127.0.0.1:%d/token"}
                """.formatted(label, key, label, endpoint.getAddress().getPort());
        return GoogleCredentials.fromStream(
                new ByteArrayInputStream(json.getBytes(StandardCharsets.UTF_8)));
    }

    private static SqlTokenRequest request(String driver, String service) {
        return new SqlTokenRequest(driver, "10.0.0.3", 5432, "app@test.iam", null, service, null);
    }

    @Test
    void serviceLoaderShouldFindTheProvider() {
        assertTrue(ServiceLoader.load(SqlTokenProvider.class).stream()
                .anyMatch(provider -> provider.type() == GcpSqlTokenProvider.class));
        assertEquals("gcpIam", new GcpSqlTokenProvider().type());
    }

    @ParameterizedTest
    @CsvSource({", https://www.googleapis.com/auth/sqlservice.login",
        "cloudSql, https://www.googleapis.com/auth/sqlservice.login",
        "alloyDb, https://www.googleapis.com/auth/alloydb.login"})
    void tokenShouldBeAskedWithTheLoginScopeOnly(String service, String scope) throws Exception {
        SqlTokenSource source = new GcpSqlTokenProvider(this::serviceAccount)
                .open(request("postgresql", service));

        assertEquals("token-1", source.token());

        assertTrue(assertions.get(0).contains("\"scope\":\"" + scope + "\""), assertions.get(0));
    }

    @Test
    void tokenShouldBeKeptWhileItLivesAndRenewedBeforeItExpires() throws Exception {
        SqlTokenSource source = new GcpSqlTokenProvider(this::serviceAccount)
                .open(request("mysql", null));
        assertEquals("token-1", source.token());
        assertEquals("token-1", source.token());

        // Two minutes left is inside the library's margin
        lifetime = 120;
        SqlTokenSource shortLived = new GcpSqlTokenProvider(this::serviceAccount)
                .open(request("mysql", null));
        assertEquals("token-2", shortLived.token());
        assertEquals("token-3", shortLived.token());
    }

    @Test
    void tokenShouldReportARefusalAndRecover() throws Exception {
        SqlTokenSource source = new GcpSqlTokenProvider(this::serviceAccount)
                .open(request("mysql", null));
        status = 400;

        SqlTokenException failed = assertThrows(SqlTokenException.class, source::token);

        assertEquals("the application default credentials gave no access token",
                failed.getMessage());
        status = 200;
        assertTrue(source.token().startsWith("token-"));
        source.close();
    }

    @Test
    void tokenShouldReportMissingCredentials() {
        SqlTokenSource source = new GcpSqlTokenProvider(() -> {
            throw new IOException("none here");
        }).open(request("postgresql", null));

        assertInstanceOf(IOException.class,
                assertThrows(SqlTokenException.class, source::token).getCause());
    }

    @Test
    void checkShouldAcceptPostgresAndMySqlDrivers() {
        GcpSqlTokenProvider provider = new GcpSqlTokenProvider();
        for (String driver : List.of("postgresql", "mysql", "mariadb")) {
            provider.check(request(driver, "cloudSql"));
        }
        provider.check(request("postgresql", "alloyDb"));
        assertFalse(assertions.iterator().hasNext());
    }

    @ParameterizedTest
    @CsvSource({"sqlserver, cloudSql, not with the sqlserver driver",
        "mysql, alloyDb, not with the mysql driver", "postgresql, spanner, use cloudSql or alloyDb"})
    void checkShouldRefuseWhatGoogleDoesNotOffer(String driver, String service, String expected) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> new GcpSqlTokenProvider().check(request(driver, service))).getMessage();

        assertTrue(message.contains(expected), message);
    }
}
