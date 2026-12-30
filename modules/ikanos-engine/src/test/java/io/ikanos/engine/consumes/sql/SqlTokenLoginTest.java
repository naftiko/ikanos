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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/** What {@code connection.authentication} refuses when a capability loads. */
class SqlTokenLoginTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private record Provider(String type) implements SqlTokenProvider {

        @Override
        public void check(SqlTokenRequest request) {
            if (request.host().startsWith("unknown")) {
                throw new IllegalArgumentException("needs a region");
            }
        }

        @Override
        public SqlTokenSource open(SqlTokenRequest request) {
            throw new UnsupportedOperationException();
        }
    }

    private static final List<SqlTokenProvider> ALL = List.of(new Provider("awsCredentialChain"),
            new Provider("gcpIam"), new Provider("azureEntra"));

    private static SqlClientAdapter load(String connection, List<SqlTokenProvider> providers)
            throws Exception {
        SqlClientSpec spec = (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: erp
                connection:
                %s
                procedures:
                  one: { statement: "select 1 as one" }
                """.formatted(connection.indent(2)), ClientSpec.class);
        return new SqlClientAdapter(null, spec, providers);
    }

    private static String refusal(String connection, List<SqlTokenProvider> providers) {
        return assertThrows(IllegalArgumentException.class, () -> load(connection, providers))
                .getMessage();
    }

    private static final String DATABASE = "url: jdbc:postgresql://db.example.com/erp\n";

    @ParameterizedTest
    @CsvSource({"awsCredentialChain,ikanos-sql-iam-aws", "gcpIam,ikanos-sql-iam-gcp",
        "azureEntra,ikanos-sql-iam-azure"})
    void loadShouldNameTheMissingModule(String type, String module) {
        String message = refusal(DATABASE + "username: app\nauthentication: { type: " + type
                + " }", List.of());

        assertEquals("consumes type sql 'erp' connection.authentication " + type + " needs the "
                + module + " module on the class path (in the image, /app/lib)", message);
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "authentication: { type: gcpIam } | requires connection.username",
        "username: app, password: x, authentication: { type: gcpIam } | replaces connection.password",
        "username: app, authentication: { type: other } | use one of awsCredentialChain, gcpIam",
        "username: app, authentication: { type: gcpIam, region: x } | takes no region",
        "username: app, authentication: { type: azureEntra, service: x } | takes no service",
        "username: app, authentication: { type: gcpIam, clientId: x } | takes no clientId",
        "username: app, authentication: { type: azureEntra, clientId: ' ' } | clientId is empty"})
    void loadShouldRefuseAMistakenLogin(String fields, String expected) {
        String message = refusal("{ url: 'jdbc:postgresql://db.example.com/erp', " + fields + " }",
                ALL);

        assertTrue(message.contains(expected), message);
    }

    @Test
    void loadShouldReportWhatTheProviderRefuses() {
        assertEquals("consumes type sql 'erp' connection.authentication awsCredentialChain needs a"
                + " region", refusal("url: jdbc:postgresql://unknown/erp\nusername: app\n"
                        + "authentication: { type: awsCredentialChain }", ALL));
    }

    @Test
    void loadShouldAcceptAnAuthorityCheckOnlyOnGoogleCloud() throws Exception {
        String connection = "url: jdbc:postgresql://db.example.com/erp?sslmode=verify-ca&sslrootcert=/ca.pem\n"
                + "username: app\nauthentication: { type: %s }";

        load(connection.formatted("gcpIam"), ALL);
        assertTrue(refusal(connection.formatted("awsCredentialChain"), ALL)
                .contains("'sslmode' must be verify-full"));
        assertTrue(refusal(connection.formatted("azureEntra"), ALL)
                .contains("'sslmode' must be verify-full"));
    }

    @Test
    void loadShouldRefuseAnAuthorityCheckOnlyOnAlloyDb() {
        assertTrue(refusal("url: jdbc:postgresql://db.example.com/erp?sslmode=verify-ca&sslrootcert=/ca.pem\n"
                + "username: app\nauthentication: { type: gcpIam, service: alloyDb }", ALL)
                .contains("'sslmode' must be verify-full"));
    }

    /** The provider of these tests fails when it is opened, so no token could be asked for. */
    @Test
    void startShouldCheckTheDriverBeforeItOpensTheProvider() throws Exception {
        SqlClientAdapter adapter = load("url: jdbc:mysql://db.example.com/erp\nusername: app\n"
                + "driverClassName: " + SqlTokenDriverTest.Other.class.getName() + "\n"
                + "authentication: { type: gcpIam }", ALL);

        String message = assertThrows(IllegalStateException.class, adapter::start).getMessage();

        assertTrue(message.contains("a token goes only to the driver of the vendor"), message);
    }

    /** A cloud that never answers. */
    private static final SqlTokenProvider SILENT = new SqlTokenProvider() {
        @Override
        public String type() {
            return "gcpIam";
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
                    try {
                        Thread.sleep(Duration.ofMinutes(5));
                    } catch (InterruptedException e) {
                        // closed
                    }
                    throw new SqlTokenException("closed", null);
                }

                @Override
                public void close() {
                    // nothing to close
                }
            };
        }
    };

    @Test
    void callShouldSayThatNoTokenCameRatherThanThatThePoolIsBusy() throws Exception {
        SqlClientSpec spec = (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: erp
                connection:
                  url: jdbc:mysql://localhost:1/erp
                  username: app
                  authentication: { type: gcpIam }
                discovery: "off"
                pool: { connectionTimeoutMs: 1000, maxSize: 1 }
                procedures:
                  one: { statement: "select 1 as one" }
                """, ClientSpec.class);
        SqlClientAdapter adapter = new SqlClientAdapter(null, spec, List.of(SILENT));
        adapter.start();
        try {
            for (int i = 0; i < 4; i++) {
                ConsumedResult late = adapter.prepare("one", Map.of()).invoke();

                assertEquals(503, late.status());
                assertEquals("No cloud credential to sign in to the database with",
                        late.reason());
            }
        } finally {
            adapter.stop();
        }
    }

    @Test
    void loadShouldRefuseAnUnboundRegion() {
        String message = refusal(DATABASE + "username: app\n"
                + "authentication: { type: awsCredentialChain, region: \"{{REGION}}\" }", ALL);

        assertTrue(message.contains("connection.authentication.region"), message);
        assertFalse(message.contains("null"), message);
    }
}
