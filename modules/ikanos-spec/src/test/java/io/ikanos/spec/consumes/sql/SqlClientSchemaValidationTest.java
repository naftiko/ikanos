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
package io.ikanos.spec.consumes.sql;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.ClientSpecTypes;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Keeps the schema and the runtime model of {@code consumes: type: sql} in step: a valid entry
 * passes the schema and deserializes to {@link SqlClientSpec} with every field.
 */
class SqlClientSchemaValidationTest {

    private static final YAMLMapper YAML = IkanosMappers.yaml();
    private static final ObjectMapper JSON = IkanosMappers.json();
    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        try (InputStream in = SqlClientSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            assertNotNull(in, "schemas/ikanos-schema.json must be on the test classpath");
            schema = SchemaRegistry.withDefaultDialect(SpecificationVersion.DRAFT_2020_12)
                    .getSchema(JSON.readTree(in));
        }
    }

    private static String capability(String procedure) {
        return """
                ikanos: "%s"
                info:
                  title: "SQL client"
                  description: "SQL client schema test"
                capability:
                  consumes:
                    - type: sql
                      namespace: erp
                      description: ERP customer master data.
                      connection:
                        url: "{{JDBC_URL}}"
                        username: "{{DB_USER}}"
                        password: "{{DB_PASSWORD}}"
                        properties:
                          ssl: "true"
                      pool:
                        maxSize: 5
                        connectionTimeoutMs: 2000
                      procedures:
                %s
                  exposes:
                    - type: mcp
                      namespace: erp-tools
                      port: 3001
                      tools:
                        get-customer:
                          description: "One customer"
                          call: "erp.get-customer"
                """.formatted(IKANOS, procedure.indent(8).stripTrailing());
    }

    private static final String GET_CUSTOMER = """
            get-customer:
              description: One customer by id.
              statement: |
                select c.id, c.name from public.customers c where c.id = {{customer-id}}
              timeoutMs: 5000
              fetchSize: 100
              inputParameters:
                customer-id:
                  type: string
                  description: ERP customer id.
                  sqlType: VARCHAR
              outputParameters:
                name: { type: string, value: "$.rows[0].name" }
            """;

    private static List<Error> validate(String yaml) throws Exception {
        JsonNode data = YAML.readTree(yaml);
        return schema.validate(data);
    }

    @Test
    void schemaShouldAcceptAFullSqlEntry() throws Exception {
        List<Error> errors = validate(capability(GET_CUSTOMER));

        assertTrue(errors.isEmpty(), "valid sql entry must validate: " + errors);
    }

    @Test
    void runtimeShouldReadEveryFieldOfASqlEntry() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(GET_CUSTOMER), IkanosSpec.class);

        SqlClientSpec sql = assertInstanceOf(SqlClientSpec.class,
                spec.getCapability().getConsumes().get(0));
        assertEquals("{{JDBC_URL}}", sql.getConnection().getUrl());
        assertEquals("true", sql.getConnection().getProperties().get("ssl"));
        assertEquals(5, sql.getPool().getMaxSize());
        SqlProcedureSpec procedure = sql.getProcedures().get("get-customer");
        assertEquals("get-customer", procedure.getName());
        assertEquals(5000, procedure.getTimeoutMs());
        InputParameterSpec input = procedure.getInputParameters().get(0);
        assertEquals("customer-id", input.getName());
        assertTrue(procedure.getStatement().contains("c.id = {{customer-id}}"));
        assertEquals("VARCHAR", input.getSqlType());
        assertEquals("$.rows[0].name", procedure.getOutputParameters().get(0).getMapping());
    }

    @Test
    void sqlShouldBeARegisteredCoreType() {
        assertEquals(SqlClientSpec.class, ClientSpecTypes.resolve("sql"));
    }

    @Test
    void schemaShouldRequireAStatement() throws Exception {
        String yaml = capability("""
                get-customer:
                  description: No statement.
                """);

        assertFalse(validate(yaml).isEmpty(), "a procedure without a statement is invalid");
    }

    private static final String GET_BALANCE = """
            get-customer:
              description: Balance of one account.
              storedProcedure: dbo.usp_GetAccountBalance
              readOnly: true
              inputParameters:
                account-id: { type: string, position: 1 }
              outParameters:
                balance: { position: 2, sqlType: DECIMAL }
                currency: { position: 3, sqlType: VARCHAR }
              outputParameters:
                balance: { type: number, value: "$.out.balance" }
            """;

    @Test
    void schemaShouldAcceptAStoredProcedureWithOutParameters() throws Exception {
        List<Error> errors = validate(capability(GET_BALANCE));

        assertTrue(errors.isEmpty(), "valid stored procedure must validate: " + errors);
    }

    @Test
    void runtimeShouldReadStoredProcedureFields() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(GET_BALANCE), IkanosSpec.class);

        SqlProcedureSpec procedure = ((SqlClientSpec) spec.getCapability().getConsumes().get(0))
                .getProcedures().get("get-customer");
        assertEquals("dbo.usp_GetAccountBalance", procedure.getStoredProcedure());
        assertEquals(Boolean.TRUE, procedure.getReadOnly());
        assertEquals(1, procedure.getInputParameters().get(0).getPosition());
        SqlOutParameterSpec currency = procedure.getOutParameters().get("currency");
        assertEquals("currency", currency.getName());
        assertEquals(3, currency.getPosition());
        assertEquals("VARCHAR", currency.getSqlType());
    }

    @Test
    void schemaShouldRequireReadOnlyOnAStoredProcedure() throws Exception {
        String yaml = capability(GET_BALANCE.replace("  readOnly: true\n", ""));

        assertFalse(validate(yaml).isEmpty(), "a storedProcedure must declare readOnly");
    }

    @Test
    void runtimeShouldNotTruncateAFractionalPosition() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(GET_BALANCE.replace("position: 1 }",
                "position: 1.5 }")), IkanosSpec.class);

        SqlProcedureSpec procedure = ((SqlClientSpec) spec.getCapability().getConsumes().get(0))
                .getProcedures().get("get-customer");
        assertEquals(null, procedure.getInputParameters().get(0).getPosition());
    }

    @Test
    void schemaShouldRejectBothAStatementAndAStoredProcedureWithoutReadOnly() throws Exception {
        String yaml = capability(GET_BALANCE.replace("  readOnly: true\n",
                "  statement: select 1\n"));

        assertFalse(validate(yaml).isEmpty(), "statement and storedProcedure are exclusive");
    }

    @Test
    void runtimeShouldNotTruncateAFractionalOutPosition() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(GET_BALANCE.replace("position: 2,",
                "position: 2.5,")), IkanosSpec.class);

        SqlProcedureSpec procedure = ((SqlClientSpec) spec.getCapability().getConsumes().get(0))
                .getProcedures().get("get-customer");
        assertEquals(null, procedure.getOutParameters().get("balance").getPosition());
        assertEquals(3, procedure.getOutParameters().get("currency").getPosition());
    }

    @Test
    void schemaShouldRejectBothAStatementAndAStoredProcedure() throws Exception {
        String yaml = capability(GET_BALANCE.replace("readOnly: true",
                "readOnly: true\n  statement: select 1"));

        assertFalse(validate(yaml).isEmpty(), "statement and storedProcedure are exclusive");
    }

    @Test
    void schemaShouldRejectAStoredProcedureNameThatIsNotAnIdentifier() throws Exception {
        String yaml = capability(GET_BALANCE.replace("dbo.usp_GetAccountBalance",
                "\"x(); drop table t\""));

        assertFalse(validate(yaml).isEmpty(), "storedProcedure must be a name");
    }

    @Test
    void schemaAndRuntimeShouldAcceptAWriteProcedureWithMaxAffectedRows() throws Exception {
        String yaml = capability("""
                get-customer:
                  description: Marks one order as shipped.
                  readOnly: false
                  maxAffectedRows: 1
                  statement: update orders set status = 'SHIPPED' where id = {{id}}
                  inputParameters:
                    id: { type: string }
                  outputParameters:
                    updated: { type: number, value: "$.rowCount" }
                """);

        assertTrue(validate(yaml).isEmpty(), "write procedure must validate: " + validate(yaml));
        SqlProcedureSpec procedure = ((SqlClientSpec) YAML.readValue(yaml, IkanosSpec.class)
                .getCapability().getConsumes().get(0)).getProcedures().get("get-customer");
        assertEquals(Boolean.FALSE, procedure.getReadOnly());
        assertEquals(1, procedure.getMaxAffectedRows());
    }

    @Test
    void schemaAndRuntimeShouldAcceptGeneratedKeysOnAnInsert() throws Exception {
        String yaml = capability("""
                get-customer:
                  description: Creates one order.
                  readOnly: false
                  generatedKeys: [id]
                  statement: insert into orders (status) values ({{status}})
                  inputParameters:
                    status: { type: string }
                  outputParameters:
                    id: { type: number, value: "$.generatedKeys[0].id" }
                """);

        assertTrue(validate(yaml).isEmpty(), "generatedKeys must validate: " + validate(yaml));
        SqlProcedureSpec procedure = ((SqlClientSpec) YAML.readValue(yaml, IkanosSpec.class)
                .getCapability().getConsumes().get(0)).getProcedures().get("get-customer");
        assertEquals(List.of("id"), procedure.getGeneratedKeys());
    }

    @Test
    void schemaShouldRejectGeneratedKeysOnAReadOrAStoredProcedure() throws Exception {
        String write = """
                get-customer:
                  description: Creates one order.
                  readOnly: false
                  generatedKeys: [id]
                  statement: insert into orders (status) values ({{status}})
                  inputParameters:
                    status: { type: string }
                """;

        assertFalse(validate(capability(write.replace("  readOnly: false\n", ""))).isEmpty(),
                "generatedKeys needs an explicit readOnly: false");
        assertFalse(validate(capability(write.replace("[id]", "[]"))).isEmpty(),
                "generatedKeys names at least one column");
        assertFalse(validate(capability(write.replace("[id]", "[\"id; drop\"]"))).isEmpty(),
                "generatedKeys names columns");
        assertFalse(validate(capability(GET_BALANCE.replace("readOnly: true",
                "readOnly: false\n  generatedKeys: [id]"))).isEmpty(),
                "a storedProcedure returns no generated keys");
    }

    @Test
    void schemaShouldRejectMaxAffectedRowsOnARead() throws Exception {
        String write = """
                get-customer:
                  description: Reads one order.
                  readOnly: false
                  maxAffectedRows: 1
                  statement: select id from orders where id = {{id}}
                  inputParameters:
                    id: { type: string }
                """;

        assertFalse(validate(capability(write.replace("readOnly: false", "readOnly: true")))
                .isEmpty(), "maxAffectedRows needs readOnly: false");
        assertFalse(validate(capability(write.replace("  readOnly: false\n", "")))
                .isEmpty(),
                "maxAffectedRows needs an explicit readOnly: false");
    }

    @Test
    void bareDiscoveryOffShouldPassSchemaAndReadAsOffAtRuntime() throws Exception {
        String yaml = capability(GET_CUSTOMER).replace("      pool:",
                "      discovery: off\n      pool:");

        assertTrue(validate(yaml).isEmpty(), "discovery: off must validate: " + validate(yaml));
        SqlClientSpec sql = (SqlClientSpec) YAML.readValue(yaml, IkanosSpec.class)
                .getCapability().getConsumes().get(0);
        assertEquals(SqlClientSpec.DISCOVERY_OFF, sql.getDiscovery());
        assertFalse(sql.isDiscoveryVerify());
    }

    @Test
    void schemaShouldRejectAnUnknownDiscoveryMode() throws Exception {
        String yaml = capability(GET_CUSTOMER).replace("      pool:",
                "      discovery: sometimes\n      pool:");

        assertFalse(validate(yaml).isEmpty(), "discovery is verify or off");
    }

    @Test
    void schemaShouldRejectAUrlThatIsNotJdbc() throws Exception {
        String yaml = capability(GET_CUSTOMER).replace("\"{{JDBC_URL}}\"",
                "\"https://db.example.com\"");

        assertFalse(validate(yaml).isEmpty(), "connection.url must be a JDBC URL");
    }

    @Test
    void schemaShouldAcceptAScaleOnADecimalOut() throws Exception {
        String yaml = capability(GET_BALANCE.replace("sqlType: DECIMAL }",
                "sqlType: DECIMAL, scale: 6 }"));

        assertTrue(validate(yaml).isEmpty(), "a DECIMAL out may declare a scale");
    }

    @Test
    void schemaShouldRejectAScaleOnAnOutThatIsNotDecimal() throws Exception {
        String yaml = capability(GET_BALANCE.replace("sqlType: VARCHAR }",
                "sqlType: VARCHAR, scale: 2 }"));

        assertFalse(validate(yaml).isEmpty(), "only a DECIMAL or NUMERIC out takes a scale");
    }

    @Test
    void runtimeShouldReadTheScaleOfAnOut() throws Exception {
        IkanosSpec spec = YAML.readValue(capability(GET_BALANCE.replace("sqlType: DECIMAL }",
                "sqlType: DECIMAL, scale: 6 }")), IkanosSpec.class);

        SqlProcedureSpec procedure = ((SqlClientSpec) spec.getCapability().getConsumes().get(0))
                .getProcedures().get("get-customer");
        assertEquals(6, procedure.getOutParameters().get("balance").getScale());
    }

    @Test
    void runtimeShouldRefuseAFractionalScale() {
        String yaml = capability(GET_BALANCE.replace("sqlType: DECIMAL }",
                "sqlType: DECIMAL, scale: 2.5 }"));

        assertThrows(tools.jackson.core.JacksonException.class,
                () -> YAML.readValue(yaml, IkanosSpec.class));
    }

    @Test
    void schemaShouldRejectAnUnknownSqlType() throws Exception {
        String yaml = capability(GET_CUSTOMER).replace("sqlType: VARCHAR", "sqlType: TEXTISH");

        assertFalse(validate(yaml).isEmpty(), "sqlType must be a JDBCType name");
    }

    @Test
    void referenceExampleShouldValidateAgainstSchema() throws Exception {
        String resource = "schemas/examples/capability-sql-client.yml";
        try (InputStream in = SqlClientSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertNotNull(in, resource + " must be on the classpath");
            String yaml = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            List<Error> errors = validate(yaml);
            assertTrue(errors.isEmpty(), "reference example must validate: " + errors);
            assertInstanceOf(SqlClientSpec.class, YAML.readValue(yaml, IkanosSpec.class)
                    .getCapability().getConsumes().get(0));
        }
    }

    @Test
    void schemaShouldRejectAPlaceholderPropertyOnAnInput() throws Exception {
        String yaml = capability(GET_CUSTOMER).replaceAll("( *)sqlType: VARCHAR",
                "$1sqlType: VARCHAR\n$1placeholder: customerId");

        assertFalse(validate(yaml).isEmpty(),
                "the statement names the input key; an input has no placeholder property");
    }

    @Test
    void schemaShouldRejectMaxAffectedRowsOnAStoredProcedure() throws Exception {
        String yaml = capability(GET_BALANCE.replace("readOnly: true",
                "readOnly: false\n  maxAffectedRows: 1"));

        assertFalse(validate(yaml).isEmpty(), "maxAffectedRows applies to statements only");
    }

    @Test
    void schemaShouldRejectOutParametersOnAStatement() throws Exception {
        String yaml = capability("""
                get-customer:
                  description: Statements return no OUT parameters.
                  statement: select 1
                  outParameters:
                    total: { position: 1, sqlType: DECIMAL }
                """);

        assertFalse(validate(yaml).isEmpty(), "outParameters need a storedProcedure");
    }

    @Test
    void schemaShouldRequireAPositionOnStoredProcedureInputs() throws Exception {
        String yaml = capability(GET_BALANCE.replace("{ type: string, position: 1 }",
                "{ type: string }"));

        assertFalse(validate(yaml).isEmpty(), "a stored-procedure input needs a position");
    }

    private static String signedIn(String authentication) {
        return capability(GET_CUSTOMER).replace("password: \"{{DB_PASSWORD}}\"",
                "authentication: " + authentication);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{ type: awsCredentialChain }",
        "{ type: awsCredentialChain, region: eu-west-1 }", "{ type: gcpIam }",
        "{ type: gcpIam, service: alloyDb }", "{ type: azureEntra }",
        "{ type: azureEntra, clientId: \"{{CLIENT_ID}}\" }"})
    void schemaShouldAcceptEachCloudLogin(String authentication) throws Exception {
        List<Error> errors = validate(signedIn(authentication));

        assertTrue(errors.isEmpty(), authentication + " must validate: " + errors);
    }

    @ParameterizedTest
    @ValueSource(strings = {"{ type: basic }", "{ region: eu-west-1 }",
        "{ type: gcpIam, region: eu-west-1 }", "{ type: gcpIam, service: spanner }",
        "{ type: awsCredentialChain, clientId: x }", "{ type: azureEntra, token: x }"})
    void schemaShouldRejectAnUnknownCloudLogin(String authentication) throws Exception {
        assertFalse(validate(signedIn(authentication)).isEmpty(), authentication);
    }

    @Test
    void schemaShouldRequireAUserAndNoPasswordWithACloudLogin() throws Exception {
        String login = signedIn("{ type: gcpIam }");

        assertFalse(validate(login.replace("username: \"{{DB_USER}}\"", "")).isEmpty(),
                "a cloud login needs a username");
        assertFalse(validate(login.replace("username: \"{{DB_USER}}\"",
                "username: \"{{DB_USER}}\"\n        password: \"{{DB_PASSWORD}}\"")).isEmpty(),
                "a cloud login replaces the password");
    }

    @Test
    void runtimeShouldReadACloudLogin() throws Exception {
        SqlAuthenticationSpec login = login(
                "{ type: awsCredentialChain, region: eu-west-1 }");
        assertEquals("awsCredentialChain", login.getType());
        assertEquals("eu-west-1", login.getRegion());

        assertEquals("alloyDb", login("{ type: gcpIam, service: alloyDb }").getService());
        assertEquals("app-id", login("{ type: azureEntra, clientId: app-id }").getClientId());
    }

    private static SqlAuthenticationSpec login(String authentication) throws Exception {
        SqlClientSpec sql = (SqlClientSpec) YAML.readValue(signedIn(authentication),
                IkanosSpec.class).getCapability().getConsumes().get(0);
        return sql.getConnection().getAuthentication();
    }

    @Test
    void cloudLoginExampleShouldValidateAgainstSchema() throws Exception {
        String resource = "schemas/examples/capability-sql-cloud-login.yml";
        try (InputStream in = SqlClientSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            assertNotNull(in, resource + " must be on the classpath");

            List<Error> errors = validate(new String(in.readAllBytes(), StandardCharsets.UTF_8));

            assertTrue(errors.isEmpty(), "the example must validate: " + errors);
        }
    }
}
