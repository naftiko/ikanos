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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Statement;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The start-up check ({@code discovery}) of {@link SqlClientAdapter}, against an in-process HSQLDB
 * database, one per test.
 */
class SqlDiscoveryTest {

    private static final ObjectMapper YAML = IkanosMappers.lenientYaml();

    private String url;
    private Connection keepAlive;
    private SqlClientAdapter adapter;

    @BeforeEach
    void setUp() throws Exception {
        url = "jdbc:hsqldb:mem:" + UUID.randomUUID();
        keepAlive = DriverManager.getConnection(url, "SA", "");
        try (Statement ddl = keepAlive.createStatement()) {
            ddl.execute("create table customers (id varchar(10) primary key, name varchar(50))");
            ddl.execute("""
                    create procedure get_name(in cid varchar(10), out cname varchar(50))
                    reads sql data
                    begin atomic
                      select name into cname from customers where id = cid;
                    end""");
        }
    }

    @AfterEach
    void tearDown() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        try (Statement shutdown = keepAlive.createStatement()) {
            shutdown.execute("shutdown");
        }
        keepAlive.close();
    }

    private SqlClientSpec spec(String jdbcUrl, String discovery, String procedures)
            throws Exception {
        return spec(jdbcUrl, discovery, procedures, 250);
    }

    private SqlClientSpec spec(String jdbcUrl, String discovery, String procedures,
            int connectionTimeoutMs) throws Exception {
        return (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: erp
                discovery: %s
                connection:
                  url: "%s"
                  username: SA
                  password: ""
                pool:
                  connectionTimeoutMs: %d
                procedures:
                %s
                """.formatted(discovery, jdbcUrl, connectionTimeoutMs, procedures.indent(2)),
                ClientSpec.class);
    }

    private static final String VALID = """
            get-customer:
              description: One customer.
              statement: select id, name from customers where id = {{id}}
              inputParameters:
                id: { type: string }
            get-name:
              description: Name of one customer.
              storedProcedure: get_name
              readOnly: true
              inputParameters:
                id: { type: string, position: 1 }
              outParameters:
                name: { position: 2, sqlType: VARCHAR }
            """;

    @Test
    void startShouldPassWhenEveryProcedureExists() throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "verify", VALID));

        assertDoesNotThrow(adapter::start);
    }

    @Test
    void startShouldFailOnAMisspelledTableNamingTheProcedureNotTheSql() throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "verify", VALID.replace(
                "from customers where id", "from custommers where id")));

        IllegalStateException e = assertThrows(IllegalStateException.class, adapter::start);

        assertTrue(e.getMessage().contains("procedure 'get-customer'"), e.getMessage());
        assertTrue(e.getMessage().contains("SQLState"), e.getMessage());
        assertFalse(e.getMessage().contains("custommers"), e.getMessage());
        assertNull(adapter.dataSource(), "a failed start must not leave a pool behind");
    }

    @Test
    void startShouldFailOnAStoredProcedureTheCatalogDoesNotList() throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "verify", VALID.replace(
                "storedProcedure: get_name", "storedProcedure: get_nme")));

        IllegalStateException e = assertThrows(IllegalStateException.class, adapter::start);

        assertTrue(e.getMessage().contains("procedure 'get-name'"), e.getMessage());
    }

    @Test
    void startShouldFailWhenAStoredProcedureDeclaresMorePositionsThanTheDatabaseLists()
            throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "verify", VALID.replace(
                "id: { type: string, position: 1 }",
                "id: { type: string, position: 1 }\n    extra: { type: string, position: 3 }")));

        IllegalStateException e = assertThrows(IllegalStateException.class, adapter::start);

        assertTrue(e.getMessage().contains("procedure 'get-name' does not match stored procedure"),
                e.getMessage());
        assertTrue(e.getMessage().contains("takes 2 parameters where the procedure declares 3"),
                e.getMessage());
    }

    @Test
    void startShouldNotFailOnAnInputTypeOutsidePostgres() throws Exception {
        // HSQLDB converts a bound value to the parameter's type: only PostgreSQL picks a routine
        // by argument types
        adapter = new SqlClientAdapter(null, spec(url, "verify", VALID.replace(
                "id: { type: string, position: 1 }", "id: { type: integer, position: 1 }")));

        assertDoesNotThrow(adapter::start);
    }

    @Test
    void startShouldFindAStoredProcedureQualifiedByItsSchema() throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "verify", VALID.replace(
                "storedProcedure: get_name", "storedProcedure: public.get_name")));

        assertDoesNotThrow(adapter::start);
    }

    @Test
    void startShouldFailWhenTheDatabaseIsUnreachable() throws Exception {
        adapter = new SqlClientAdapter(null, spec("jdbc:hsqldb:hsql://127.0.0.1:1/none",
                "verify", VALID));

        IllegalStateException e = assertThrows(IllegalStateException.class, adapter::start);

        assertTrue(e.getMessage().contains("cannot connect"), e.getMessage());
    }

    @Test
    void startShouldNotWaitForAConnectionWhenDiscoveryIsOff() throws Exception {
        // A pool that waited for a connection would hold start() for the whole timeout
        int connectionTimeoutMs = 30_000;
        adapter = new SqlClientAdapter(null, spec("jdbc:hsqldb:hsql://127.0.0.1:1/none", "off",
                VALID, connectionTimeoutMs));

        long begin = System.nanoTime();
        adapter.start();
        long elapsedMs = (System.nanoTime() - begin) / 1_000_000;

        assertTrue(elapsedMs < connectionTimeoutMs / 3,
                "start() took " + elapsedMs + " ms against a " + connectionTimeoutMs
                        + " ms connection timeout");
    }

    @Test
    void discoveryOffShouldLeaveTheErrorToTheFirstCall() throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "off", VALID.replace(
                "from customers where id", "from custommers where id")));
        adapter.start();

        assertEquals(502, adapter.prepare("get-customer", Map.of("id", "c1")).invoke().status());
    }

    @Test
    void discoveryShouldReadABareYamlOffAsOff() throws Exception {
        SqlClientSpec spec = spec(url, "false", VALID);

        assertEquals("off", spec.getDiscovery());
        assertFalse(spec.isDiscoveryVerify());
    }

    @Test
    void discoveryShouldDefaultToVerify() throws Exception {
        SqlClientSpec spec = (SqlClientSpec) YAML.readValue("""
                type: sql
                namespace: erp
                connection: { url: "jdbc:hsqldb:mem:x" }
                procedures: {}
                """, ClientSpec.class);

        assertEquals("verify", spec.getDiscovery());
        assertTrue(spec.isDiscoveryVerify());
    }

    @Test
    void startShouldNotReadAnUnderscoreAsAWildcard() throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "verify", VALID.replace(
                "storedProcedure: get_name", "storedProcedure: get_nam_")));

        IllegalStateException e = assertThrows(IllegalStateException.class, adapter::start);

        assertTrue(e.getMessage().contains("procedure 'get-name'"), e.getMessage());
    }

    @Test
    void escapePatternShouldEscapeUnderscorePercentAndTheEscapeItself() {
        assertEquals("get\\_name\\%\\\\", SqlClientAdapter.escapePattern("get_name%\\", "\\"));
    }

    /** Catalog that lists one procedure, at {@code catalog} / {@code schema}, upper case. */
    private static DatabaseMetaData catalogListing(String catalog, String schema,
            boolean functions) {
        return (DatabaseMetaData) Proxy.newProxyInstance(getClass(DatabaseMetaData.class),
                new Class<?>[] {DatabaseMetaData.class}, (proxy, method, args) -> {
                    switch (method.getName()) {
                        case "getSearchStringEscape":
                            return "\\";
                        case "supportsCatalogsInProcedureCalls":
                            return true; // MySQL's default databaseTerm=CATALOG
                        case "supportsSchemasInProcedureCalls":
                            return false;
                        case "getFunctions":
                            if (!functions) {
                                throw new SQLFeatureNotSupportedException("no functions");
                            }
                            return rows(false);
                        case "getProcedures":
                            return rows(Objects.equals(args[0], catalog)
                                    && Objects.equals(args[1], schema)
                                    && "GET\\_NAME".equals(args[2]));
                        case "getProcedureColumns":
                        case "getFunctionColumns":
                            return rows(false); // lists no parameters: a warning only
                        default:
                            throw new UnsupportedOperationException(method.getName());
                    }
                });
    }

    private static ClassLoader getClass(Class<?> type) {
        return type.getClassLoader() != null ? type.getClassLoader()
                : SqlDiscoveryTest.class.getClassLoader();
    }

    private static ResultSet rows(boolean found) {
        return (ResultSet) Proxy.newProxyInstance(SqlDiscoveryTest.class.getClassLoader(),
                new Class<?>[] {ResultSet.class},
                (proxy, method, args) -> "next".equals(method.getName()) ? found : null);
    }

    private SqlClientAdapter.Procedure storedNamed(String name) throws Exception {
        return SqlClientAdapter.buildProcedures(spec(url, "verify",
                VALID.replace("storedProcedure: get_name", "storedProcedure: " + name)), SqlStatement.Dialect.STANDARD)
                .get("get-name");
    }

    @Test
    void checkStoredShouldReadAQualifierAsAnOraclePackage() throws Exception {
        assertNull(SqlClientAdapter.checkStored(catalogListing("PKG", null, true),
                storedNamed("pkg.get_name"), "oracle"));
    }

    @Test
    void checkStoredShouldReadAQualifierAsAMysqlDatabase() throws Exception {
        assertNull(SqlClientAdapter.checkStored(catalogListing("ERP", null, true),
                storedNamed("erp.get_name"), "mysql"));
    }

    @Test
    void checkStoredShouldNotReadAMysqlDatabaseAsTheSchemaItsDriverIgnores() throws Exception {
        // Connector/J ignores the schema argument under databaseTerm=CATALOG, so a schema
        // reading would list get_name from any database
        assertNotNull(SqlClientAdapter.checkStored(catalogListing(null, "ERP", true),
                storedNamed("erp.get_name"), "mysql"));
    }

    @Test
    void checkStoredShouldReadAQualifierOnlyAsASchemaElsewhere() throws Exception {
        // SQL Server catalog ERP lists dbo.get_name only: erp.get_name names schema erp
        assertNotNull(SqlClientAdapter.checkStored(catalogListing("ERP", null, true),
                storedNamed("erp.get_name"), "sqlserver"));
        assertNotNull(SqlClientAdapter.checkStored(catalogListing("PKG", "HR", true),
                storedNamed("hr.pkg.get_name"), "postgresql"));
    }

    @Test
    void checkStoredShouldReadAThreePartNameAsSchemaPackageProcedure() throws Exception {
        assertNull(SqlClientAdapter.checkStored(catalogListing("PKG", "HR", true),
                storedNamed("hr.pkg.get_name"), "oracle"));
    }

    @Test
    void checkStoredShouldKeepLookingWhenTheDriverHasNoGetFunctions() throws Exception {
        assertNull(SqlClientAdapter.checkStored(catalogListing(null, "HR", false),
                storedNamed("hr.get_name"), "h2"));
    }

    @Test
    void checkStoredShouldTakeEveryRoutineAsAFunctionBeforePostgres11() throws Exception {
        // before PostgreSQL 11, pgjdbc sends select * from even when set to send a CALL:
        // open_orders(text) RETURNS refcursor fills its out position from the returned cursor
        SqlClientAdapter.Procedure openOrders = SqlClientAdapter.buildProcedures(spec(url,
                "verify", """
                open-orders:
                  description: Open orders.
                  storedProcedure: open_orders
                  readOnly: true
                  inputParameters:
                    status: { type: string, position: 1 }
                  outParameters:
                    orders: { position: 2, sqlType: OTHER }
                """), SqlStatement.Dialect.STANDARD).get("open-orders");
        ResultSet listed = org.mockito.Mockito.mock(ResultSet.class);
        org.mockito.Mockito.when(listed.next()).thenReturn(true);
        ResultSet columns = org.mockito.Mockito.mock(ResultSet.class);
        org.mockito.Mockito.when(columns.next()).thenReturn(true, true, false);
        org.mockito.Mockito.when(columns.getString("PROCEDURE_SCHEM")).thenReturn("public");
        org.mockito.Mockito.when(columns.getString("PROCEDURE_NAME")).thenReturn("open_orders");
        org.mockito.Mockito.when(columns.getString("SPECIFIC_NAME")).thenReturn("open_orders_1");
        org.mockito.Mockito.when(columns.getInt("COLUMN_TYPE")).thenReturn(
                DatabaseMetaData.procedureColumnReturn, DatabaseMetaData.procedureColumnIn);
        org.mockito.Mockito.when(columns.getInt("DATA_TYPE")).thenReturn(
                java.sql.Types.OTHER, java.sql.Types.VARCHAR);
        org.mockito.Mockito.when(columns.getString("TYPE_NAME")).thenReturn("refcursor", "text");
        org.mockito.Mockito.when(columns.getInt("ORDINAL_POSITION")).thenReturn(0, 1);
        DatabaseMetaData catalog = org.mockito.Mockito.mock(DatabaseMetaData.class);
        org.mockito.Mockito.when(catalog.getDatabaseMajorVersion()).thenReturn(10);
        org.mockito.Mockito.when(catalog.getSearchStringEscape()).thenReturn("\\");
        org.mockito.Mockito.when(catalog.getProcedures(null, null, "open\\_orders"))
                .thenReturn(listed);
        org.mockito.Mockito.when(catalog.getProcedureColumns(null, null, "open\\_orders", "%"))
                .thenReturn(columns);

        assertNull(SqlClientAdapter.checkStored(catalog, openOrders, "postgresql", false, true));
    }

    @Test
    void callStatementsShouldFollowTheCallModePgjdbcReads() throws Exception {
        assertTrue(new SqlClientAdapter(null, spec(
                "jdbc:postgresql://db/app?escapeSyntaxCallMode=callIfNoReturn", "verify",
                VALID)).callStatements());
        assertTrue(new SqlClientAdapter(null, spec(
                "jdbc:postgresql://db/app?escapeSyntaxCallMode=call", "verify", VALID))
                .callStatements());
        // pgjdbc matches the value exactly and falls back to select
        assertFalse(new SqlClientAdapter(null, spec(
                "jdbc:postgresql://db/app?escapeSyntaxCallMode=CALL", "verify", VALID))
                .callStatements());
        assertFalse(new SqlClientAdapter(null, spec("jdbc:postgresql://db/app", "verify",
                VALID)).callStatements());
    }

    @Test
    void checkStatementShouldNotNeedParameterMetadata() throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "verify", VALID));
        PreparedStatement statement = (PreparedStatement) Proxy.newProxyInstance(
                SqlDiscoveryTest.class.getClassLoader(), new Class<?>[] {PreparedStatement.class},
                (proxy, method, args) -> {
                    if ("getParameterMetaData".equals(method.getName())) {
                        throw new SQLException("cannot infer the type of @P0", "S0001");
                    }
                    return null;
                });
        Connection connection = (Connection) Proxy.newProxyInstance(
                SqlDiscoveryTest.class.getClassLoader(), new Class<?>[] {Connection.class},
                (proxy, method, args) -> method.getName().startsWith("prepare") ? statement : null);

        assertNull(adapter.checkStatement(connection, SqlClientAdapter.buildProcedures(
                spec(url, "verify", VALID), SqlStatement.Dialect.STANDARD).get("get-customer")));
    }

    private static final String BY_ID = """
            by-id:
              description: One customer, or all of them.
              statement: select id from customers where {{id}} is null or name = {{name}}
              inputParameters:
                id: { type: integer }
                name: { type: string }
            """;

    @Test
    void checkStatementShouldBindTypedAndStringNullsBeforeReadingTheResultMetadata() throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "verify", BY_ID));
        Connection connection = org.mockito.Mockito.mock(Connection.class);
        PreparedStatement statement = org.mockito.Mockito.mock(PreparedStatement.class);
        org.mockito.Mockito.when(connection.prepareStatement(
                org.mockito.ArgumentMatchers.anyString())).thenReturn(statement);

        assertNull(adapter.checkStatement(connection, SqlClientAdapter.buildProcedures(
                spec(url, "verify", BY_ID), SqlStatement.Dialect.STANDARD).get("by-id")));

        org.mockito.InOrder order = org.mockito.Mockito.inOrder(statement);
        order.verify(statement).setNull(1, java.sql.Types.INTEGER);
        order.verify(statement).setNull(2, java.sql.Types.VARCHAR);
        order.verify(statement).getMetaData();
    }

    @Test
    void checkStatementShouldNotReadResultMetadataOnMysql() throws Exception {
        String mysql = "jdbc:mysql://db.internal:3306/erp";
        adapter = new SqlClientAdapter(null, spec(mysql, "verify", BY_ID));
        Connection connection = org.mockito.Mockito.mock(Connection.class);
        PreparedStatement statement = org.mockito.Mockito.mock(PreparedStatement.class);
        org.mockito.Mockito.when(connection.prepareStatement(
                org.mockito.ArgumentMatchers.anyString())).thenReturn(statement);

        assertNull(adapter.checkStatement(connection, SqlClientAdapter.buildProcedures(
                spec(mysql, "verify", BY_ID), SqlStatement.Dialect.MYSQL).get("by-id")));

        org.mockito.Mockito.verify(statement, org.mockito.Mockito.never()).getMetaData();
        org.mockito.Mockito.verify(statement, org.mockito.Mockito.never()).execute();
    }

    private static final String UPSERT = """
            upsert-customer:
              description: Inserts or renames one customer.
              readOnly: false
              statement: |
                merge into customers c using (values ({{id}}, {{name}})) as s (id, name)
                on c.id = s.id
                when matched then update set c.name = s.name
                when not matched then insert (id, name) values (s.id, s.name)
              inputParameters:
                id: { type: string }
                name: { type: string }
            """;

    @Test
    void startShouldVerifyAMergeProcedure() throws Exception {
        adapter = new SqlClientAdapter(null, spec(url, "verify", VALID + UPSERT));

        assertDoesNotThrow(adapter::start);
    }

    @Test
    void verifyShouldPrepareAMergeWithoutAskingForGeneratedKeys() throws Exception {
        // pgjdbc turns RETURN_GENERATED_KEYS into "MERGE ... RETURNING *", which PostgreSQL 15
        // and 16 refuse: a valid MERGE would keep the capability from starting
        String postgres = "jdbc:postgresql://db.internal:5432/erp";
        adapter = new SqlClientAdapter(null, spec(postgres, "verify", UPSERT));
        Connection connection = org.mockito.Mockito.mock(Connection.class);
        PreparedStatement statement = org.mockito.Mockito.mock(PreparedStatement.class);
        org.mockito.Mockito.when(connection.isValid(org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(true);
        org.mockito.Mockito.when(connection.prepareStatement(
                org.mockito.ArgumentMatchers.anyString())).thenReturn(statement);
        org.mockito.Mockito.when(connection.prepareStatement(
                org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new SQLException("syntax error at or near \"RETURNING\"", "42601"));
        javax.sql.DataSource dataSource = org.mockito.Mockito.mock(javax.sql.DataSource.class);
        org.mockito.Mockito.when(dataSource.getConnection()).thenReturn(connection);

        assertDoesNotThrow(() -> adapter.verify(dataSource));

        org.mockito.Mockito.verify(statement).getMetaData();
        org.mockito.Mockito.verify(statement, org.mockito.Mockito.never()).execute();
    }
}
