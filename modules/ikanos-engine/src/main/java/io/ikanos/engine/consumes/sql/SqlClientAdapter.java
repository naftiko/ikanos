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

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.JDBCType;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.UnaryOperator;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.ConsumedInvocation;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.validation.CallerRoot;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.sql.SqlClientSpec;
import io.ikanos.spec.consumes.sql.SqlConnectionSpec;
import io.ikanos.spec.consumes.sql.SqlOutParameterSpec;
import io.ikanos.spec.consumes.sql.SqlPoolSpec;
import io.ikanos.spec.consumes.sql.SqlProcedureSpec;

/**
 * Consumed adapter for one relational database over JDBC ({@code consumes: type: sql}).
 *
 * <p>Reached from steps through {@link #prepare(String, Map)} like any consumed adapter. Only
 * declared procedures are callable; caller values reach the database only as bind variables.</p>
 *
 * <ul>
 *   <li><b>Build</b> — {@code connection.url}, {@code username} and {@code password} are
 *       resolved from the capability bindings once, never from call parameters, so a caller
 *       cannot choose the database. Driver properties that load classes or read local files are
 *       refused. Each statement is parsed once, in the MySQL dialect for MySQL and MariaDB URLs:
 *       each {@code {{name}}} placeholder must name a declared input, every {@code sqlType} must be a
 *       JDBC type, and it must read.</li>
 *   <li><b>Start</b> — a HikariCP pool is created. With {@code discovery: verify} (the
 *       default), the connection and every procedure are checked at once, so a typo stops the
 *       capability; with {@code discovery: off}, {@code start()} does not wait for a connection
 *       (the pool still opens its connections in the background), and a database that is down at
 *       start-up only fails the calls that need it.</li>
 *   <li><b>Call</b> — a pooled connection is set read-only, the statement is prepared and bound,
 *       and its rows become the document of
 *       {@link SqlRowDocument}. Failures become a status mapped from the SQLState
 *       ({@link SqlConsumedResult#failure}); the driver detail goes to the log only.</li>
 * </ul>
 */
public class SqlClientAdapter extends ClientAdapter {

    private static final Logger LOGGER = Logger.getLogger(SqlClientAdapter.class.getName());

    /**
     * One declared procedure, checked and parsed when the adapter is built.
     *
     * @param name the procedure name, the call target after the namespace
     * @param spec the declaration
     * @param statement the parsed statement, or {@code null} for a stored procedure
     * @param jdbcSql the SQL sent to the driver: the statement with {@code ?}, or
     *     {@code {call <name>(?, ...)}}
     * @param inputs the inputs in bind order, one entry per {@code ?} they fill
     * @param positions the position of each entry of {@code inputs}
     * @param outs the {@code OUT} and {@code INOUT} parameters, by position
     * @param view the output declarations
     * @param operation the span operation: {@code SELECT}, {@code CALL}, or the write keyword
     * @param readOnly whether the procedure only reads; {@code false} runs it in a transaction
     * @param generatedKeys the columns whose generated values an {@code INSERT} asks the driver
     *     for, empty to ask for none
     */
    record Procedure(String name, SqlProcedureSpec spec, SqlStatement statement, String jdbcSql,
            List<InputParameterSpec> inputs, List<Integer> positions,
            List<SqlOutParameterSpec> outs, ConsumedOperationView view, String operation,
            boolean readOnly, List<String> generatedKeys) {

        boolean isStored() {
            return statement == null;
        }

        /** @return the number of {@code ?} a stored procedure call passes, its highest position */
        int arity() {
            int highest = positions.isEmpty() ? 0 : Collections.max(positions);
            for (SqlOutParameterSpec out : outs) {
                highest = Math.max(highest, out.getPosition());
            }
            return highest;
        }

        /**
         * @return the {@code sqlType} of the {@code OUT} half of an {@code INOUT} parameter at
         *     {@code position}, which its input half is bound as, or {@code null}
         */
        JDBCType inoutType(int position) {
            for (SqlOutParameterSpec out : outs) {
                if (out.getPosition() == position) {
                    return JDBCType.valueOf(out.getSqlType().trim().toUpperCase(Locale.ROOT));
                }
            }
            return null;
        }
    }

    /** A generated-key column name, as {@code prepareStatement(sql, String[])} takes it. */
    private static final Pattern KEY_COLUMN = Pattern.compile("^[A-Za-z_][A-Za-z0-9_$#]*$");

    /** The cases a catalog may store an unquoted name in: as written, upper, lower. */
    private static final List<UnaryOperator<String>> NAME_CASES = List.of(UnaryOperator.identity(),
            name -> name.toUpperCase(Locale.ROOT), name -> name.toLowerCase(Locale.ROOT));

    /** A stored procedure name, optionally qualified by schema and catalog. */
    private static final Pattern STORED_PROCEDURE_NAME =
            Pattern.compile("^[A-Za-z_][A-Za-z0-9_$#]*(\\.[A-Za-z_][A-Za-z0-9_$#]*){0,2}$");

    private final JdbcUrl jdbcUrl;
    private final String url;
    private final String username;
    private final String password;
    private final Map<String, String> properties;
    /** The query parameters of a pgjdbc URL, handed to the driver as properties. */
    private final Map<String, String> urlQuery;
    private final Map<String, Procedure> procedures;
    private volatile HikariDataSource pool;

    public SqlClientAdapter(Capability capability, SqlClientSpec spec) {
        super(capability, spec);
        String namespace = spec.getNamespace();
        SqlConnectionSpec connection = spec.getConnection();
        if (connection == null || connection.getUrl() == null
                || connection.getUrl().isBlank()) {
            throw new IllegalArgumentException(
                    "consumes type sql '" + namespace + "' requires connection.url");
        }
        Map<String, Object> bindings = capability != null ? capability.getBindings() : null;
        this.url = resolveFromBindings(namespace, "connection.url", connection.getUrl(),
                bindings);
        this.username = resolveFromBindings(namespace, "connection.username",
                connection.getUsername(), bindings);
        this.password = resolveFromBindings(namespace, "connection.password",
                connection.getPassword(), bindings);
        Map<String, String> resolved = new LinkedHashMap<>();
        connection.getProperties().forEach((key, value) -> resolved.put(key, resolveFromBindings(
                namespace, "connection.properties." + key, value, bindings)));
        this.properties = Collections.unmodifiableMap(resolved);
        this.jdbcUrl = JdbcUrl.check(namespace, url, properties);
        this.urlQuery = "postgresql".equals(jdbcUrl.system())
                ? Collections.unmodifiableMap(JdbcUrl.queryParameters(namespace,
                        JdbcUrl.withoutUserInfo(url).url()))
                : Map.of();
        this.procedures = Collections.unmodifiableMap(buildProcedures(spec,
                jdbcUrl.dialect()));
    }

    static Map<String, Procedure> buildProcedures(SqlClientSpec spec,
            SqlStatement.Dialect dialect) {
        Map<String, Procedure> built = new LinkedHashMap<>();
        for (SqlProcedureSpec procedure : spec.getProcedures().values()) {
            String where = "consumes type sql '" + spec.getNamespace() + "' procedure '"
                    + procedure.getName() + "'";
            boolean hasStatement = procedure.getStatement() != null
                    && !procedure.getStatement().isBlank();
            boolean hasStored = procedure.getStoredProcedure() != null
                    && !procedure.getStoredProcedure().isBlank();
            if (hasStatement == hasStored) {
                throw new IllegalArgumentException(where
                        + " requires exactly one of statement and storedProcedure");
            }
            if (procedure.getMaxAffectedRows() != null
                    && !Boolean.FALSE.equals(procedure.getReadOnly())) {
                throw new IllegalArgumentException(where
                        + " declares maxAffectedRows, which only applies with readOnly: false");
            }
            if (hasStored && procedure.getMaxAffectedRows() != null) {
                throw new IllegalArgumentException(where + " declares maxAffectedRows on a"
                        + " storedProcedure; drivers do not report the rows a procedure changes,"
                        + " so the cap could not hold");
            }
            procedure.getInputParameters()
                    .forEach(input -> SqlBind.targetType(input, where));
            Procedure parsed = hasStatement ? statementProcedure(procedure, where, dialect)
                    : storedProcedure(procedure, where);
            built.put(procedure.getName(), parsed);
        }
        return built;
    }

    static Procedure statementProcedure(SqlProcedureSpec procedure, String where,
            SqlStatement.Dialect dialect) {
        if (!procedure.getOutParameters().isEmpty()) {
            throw new IllegalArgumentException(where
                    + " declares outParameters, which only a storedProcedure can return");
        }
        SqlStatement statement;
        try {
            statement = SqlStatement.parse(procedure.getStatement(), dialect);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(where + ": " + e.getMessage(), e);
        }
        boolean readOnly = !Boolean.FALSE.equals(procedure.getReadOnly());
        String operation = "SELECT";
        if (readOnly) {
            String nonRead = statement.nonReadKeyword();
            if (nonRead != null) {
                throw new IllegalArgumentException(where + " must read (SELECT, WITH or VALUES)"
                        + " unless it declares readOnly: false; it uses " + nonRead);
            }
        } else {
            try {
                operation = statement.writeOperation();
            } catch (IllegalArgumentException e) {
                throw new IllegalArgumentException(where + ": " + e.getMessage(), e);
            }
        }
        List<String> generatedKeys = generatedKeys(procedure, statement, operation, where,
                dialect);
        List<InputParameterSpec> inputs = new ArrayList<>();
        List<Integer> positions = new ArrayList<>();
        for (String placeholder : statement.placeholders()) {
            InputParameterSpec input = inputFor(procedure, placeholder);
            if (input == null) {
                throw new IllegalArgumentException(where + " uses placeholder {{"
                        + placeholder + "}}, which matches no declared input");
            }
            inputs.add(input);
            positions.add(inputs.size());
        }
        // SQL Server requires MERGE to end with ';': keep the one the author wrote, on a line of
        // its own so that a trailing line comment cannot swallow it. Other drivers, such as
        // Oracle's, refuse a terminator, so it stays stripped there.
        String jdbcSql = "MERGE".equals(operation) && statement.terminated()
                && dialect == SqlStatement.Dialect.SQLSERVER
                ? statement.jdbcSql() + "\n;" : statement.jdbcSql();
        return new Procedure(procedure.getName(), procedure, statement, jdbcSql,
                List.copyOf(inputs), List.copyOf(positions), List.of(),
                ConsumedOperationView.of(procedure, null, null), operation, readOnly,
                generatedKeys);
    }

    /**
     * Check the {@code generatedKeys} a statement asks for. Keys are opt-in, by column, and only
     * on an {@code INSERT}: asking for them with {@code RETURN_GENERATED_KEYS} makes pgjdbc append
     * {@code RETURNING *}, which PostgreSQL 15 and 16 refuse on a {@code MERGE}, returns binary
     * columns the row document refuses, and loads every row of an {@code INSERT ... SELECT}.
     */
    private static List<String> generatedKeys(SqlProcedureSpec procedure,
            SqlStatement statement, String operation, String where,
            SqlStatement.Dialect dialect) {
        List<String> keys = List.copyOf(procedure.getGeneratedKeys());
        if (keys.isEmpty()) {
            return keys;
        }
        if (!"INSERT".equals(operation)) {
            throw new IllegalArgumentException(where + " declares generatedKeys, which only an"
                    + " INSERT with readOnly: false returns");
        }
        if (statement.returnsRows()) {
            throw new IllegalArgumentException(where + " declares generatedKeys but returns its"
                    + " rows with RETURNING or OUTPUT; read them under rows instead");
        }
        for (String key : keys) {
            if (!KEY_COLUMN.matcher(key).matches()) {
                throw new IllegalArgumentException(where + " generatedKeys must name columns,"
                        + " such as id");
            }
        }
        if (Set.copyOf(keys).size() != keys.size()) {
            throw new IllegalArgumentException(where + " generatedKeys names a column twice");
        }
        if (dialect == SqlStatement.Dialect.SQLSERVER && keys.size() != 1) {
            throw new IllegalArgumentException(where + " generatedKeys must name one column on"
                    + " SQL Server, whose driver returns only the IDENTITY value");
        }
        return keys;
    }

    /**
     * Check a stored procedure: a plain or qualified name, a {@code readOnly} attestation, and
     * positions that are unique and contiguous from 1, where an {@code INOUT} parameter takes the
     * same position in {@code inputParameters} and {@code outParameters}.
     */
    static Procedure storedProcedure(SqlProcedureSpec procedure, String where) {
        String name = procedure.getStoredProcedure().trim();
        if (!STORED_PROCEDURE_NAME.matcher(name).matches()) {
            throw new IllegalArgumentException(where
                    + " storedProcedure must be a name such as schema.procedure");
        }
        if (procedure.getReadOnly() == null) {
            throw new IllegalArgumentException(where + " must declare readOnly: the engine"
                    + " cannot tell whether a stored procedure changes data");
        }
        if (!procedure.getGeneratedKeys().isEmpty()) {
            throw new IllegalArgumentException(where + " declares generatedKeys, which only an"
                    + " INSERT statement returns");
        }
        TreeMap<Integer, InputParameterSpec> inputsByPosition = new TreeMap<>();
        for (InputParameterSpec input : procedure.getInputParameters()) {
            Integer position = input.getPosition();
            if (position == null || position < 1) {
                throw new IllegalArgumentException(where + " input '" + input.getName()
                        + "' requires a position of 1 or more");
            }
            if (inputsByPosition.put(position, input) != null) {
                throw new IllegalArgumentException(where + " declares two inputs at position "
                        + position);
            }
        }
        TreeMap<Integer, SqlOutParameterSpec> outsByPosition = new TreeMap<>();
        for (SqlOutParameterSpec out : procedure.getOutParameters().values()) {
            Integer position = out.getPosition();
            if (position == null || position < 1) {
                throw new IllegalArgumentException(where + " out parameter '" + out.getName()
                        + "' requires a position of 1 or more");
            }
            JDBCType type = SqlBind.jdbcType(out.getSqlType(),
                    "out parameter '" + out.getName() + "'", where);
            if (out.getScale() != null && (out.getScale() < 0
                    || (type != JDBCType.DECIMAL && type != JDBCType.NUMERIC))) {
                throw new IllegalArgumentException(where + " out parameter '" + out.getName()
                        + "' declares a scale, which only a DECIMAL or NUMERIC of 0 or more"
                        + " takes");
            }
            if (outsByPosition.put(position, out) != null) {
                throw new IllegalArgumentException(where
                        + " declares two out parameters at position " + position);
            }
            InputParameterSpec inout = inputsByPosition.get(position);
            if (inout != null && inout.getSqlType() != null && !inout.getSqlType().isBlank()
                    && !inout.getSqlType().trim().equalsIgnoreCase(out.getSqlType().trim())) {
                throw new IllegalArgumentException(where + " declares INOUT position "
                        + position + " as " + inout.getSqlType() + " in and " + out.getSqlType()
                        + " out; an INOUT parameter has one type");
            }
        }
        int highest = Math.max(
                inputsByPosition.isEmpty() ? 0 : inputsByPosition.lastKey(),
                outsByPosition.isEmpty() ? 0 : outsByPosition.lastKey());
        for (int position = 1; position <= highest; position++) {
            if (!inputsByPosition.containsKey(position) && !outsByPosition.containsKey(position)) {
                throw new IllegalArgumentException(where + " has no parameter at position "
                        + position + "; positions must be contiguous from 1");
            }
        }
        StringBuilder call = new StringBuilder("{call ").append(name).append('(');
        for (int position = 1; position <= highest; position++) {
            call.append(position == 1 ? "?" : ", ?");
        }
        call.append(")}");
        return new Procedure(procedure.getName(), procedure, null, call.toString(),
                List.copyOf(inputsByPosition.values()), List.copyOf(inputsByPosition.keySet()),
                List.copyOf(outsByPosition.values()),
                ConsumedOperationView.of(procedure, null, null), "CALL",
                procedure.getReadOnly(), List.of());
    }

    /** @return the input whose key is {@code name}, named by a {@code {{name}}} placeholder */
    static InputParameterSpec inputFor(SqlProcedureSpec procedure, String name) {
        for (InputParameterSpec input : procedure.getInputParameters()) {
            if (name.equals(input.getName())) {
                return input;
            }
        }
        return null;
    }

    public SqlClientSpec getSqlClientSpec() {
        return (SqlClientSpec) getSpec();
    }

    JdbcUrl jdbcUrl() {
        return jdbcUrl;
    }

    /** @return the pool, or {@code null} before {@link #start()} and after {@link #stop()} */
    HikariDataSource dataSource() {
        return pool;
    }

    @Override
    public boolean declaresOperation(String operationName) {
        return procedures.containsKey(operationName);
    }

    @Override
    public boolean isWriteOperation(String operationName) {
        Procedure procedure = procedures.get(operationName);
        return procedure != null && !procedure.readOnly();
    }

    @Override
    public ConsumedInvocation prepare(String operationName, Map<String, Object> parameters) {
        Procedure procedure = procedures.get(operationName);
        if (procedure == null) {
            return null;
        }
        String where = getNamespace() + "." + operationName;
        List<SqlBind> binds = new ArrayList<>();
        for (int i = 0; i < procedure.inputs().size(); i++) {
            InputParameterSpec input = procedure.inputs().get(i);
            Object value = parameters != null ? parameters.get(input.getName()) : null;
            if (value instanceof CallerRoot) {
                // The caller root is no call parameter: an input named after it is absent, as
                // for an HTTP parameter or an MCP argument (#998)
                value = null;
            }
            if (value == null && input.isRequiredOrDefault(true)) {
                throw new IllegalArgumentException("Missing required input '" + input.getName()
                        + "' for SQL procedure " + where);
            }
            int position = procedure.positions().get(i);
            binds.add(SqlBind.of(input, value, where, position, procedure.inoutType(position)));
        }
        return new SqlInvocation(this, procedure, List.copyOf(binds));
    }

    /** Run one call. Called inside the client span by {@link SqlInvocation}. */
    ConsumedResult execute(Procedure procedure, List<SqlBind> binds) {
        HikariDataSource current = dataSource();
        if (current == null) {
            throw new IllegalStateException("consumes type sql '" + getNamespace()
                    + "' is not started");
        }
        if (!procedure.readOnly()) {
            return executeWrite(current, procedure, binds);
        }
        try (Connection connection = current.getConnection()) {
            return read(connection, procedure, binds);
        } catch (SQLException e) {
            log(procedure, e);
            return SqlConsumedResult.failure(procedure.view(), e);
        } catch (SqlClientException e) {
            LOGGER.warning("SQL procedure " + getNamespace() + "." + procedure.name()
                    + " failed: " + e.getMessage());
            return SqlConsumedResult.failure(procedure.view(), e);
        }
    }

    /**
     * Run one read on a pooled connection. A procedure with a cursor {@code OUT} runs in a
     * transaction, rolled back once its rows are read: PostgreSQL closes a {@code refcursor} at
     * the end of the transaction, which in auto-commit is the call itself. HikariCP restores
     * auto-commit when the connection returns to the pool. A rollback that fails evicts the
     * connection and fails the call. Package-private for tests.
     */
    ConsumedResult read(Connection connection, Procedure procedure, List<SqlBind> binds)
            throws SQLException {
        readOnly(connection);
        boolean cursor = returnsCursor(procedure);
        if (cursor) {
            connection.setAutoCommit(false);
        }
        ConsumedResult result;
        try {
            result = readStatement(connection, procedure, binds);
        } catch (SQLException | RuntimeException e) {
            if (cursor) {
                endCursorTransaction(connection, procedure, e);
            }
            throw e;
        }
        if (cursor) {
            endCursorTransaction(connection, procedure, null);
        }
        return result;
    }

    /**
     * Roll back the transaction a cursor read ran in. When that fails, the connection is evicted,
     * so the pool never hands out a connection still in a transaction, and the rollback error is
     * thrown, or added to the {@code failure} the read already threw.
     */
    private void endCursorTransaction(Connection connection, Procedure procedure,
            Exception failure) throws SQLException {
        try {
            connection.rollback();
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Rollback failed for SQL procedure " + getNamespace() + "."
                    + procedure.name() + "; evicting the connection", e);
            HikariDataSource current = pool;
            if (current != null) {
                current.evictConnection(connection);
            }
            if (failure == null) {
                throw e;
            }
            failure.addSuppressed(e);
        }
    }

    /** @return whether an {@code OUT} parameter is a cursor: {@code REF_CURSOR} or {@code OTHER} */
    static boolean returnsCursor(Procedure procedure) {
        for (SqlOutParameterSpec out : procedure.outs()) {
            String type = out.getSqlType() != null
                    ? out.getSqlType().trim().toUpperCase(Locale.ROOT) : "";
            if ("REF_CURSOR".equals(type) || "OTHER".equals(type)) {
                return true;
            }
        }
        return false;
    }

    private ConsumedResult readStatement(Connection connection, Procedure procedure,
            List<SqlBind> binds) throws SQLException {
        try (PreparedStatement statement = prepare(connection, procedure)) {
            statement.setQueryTimeout(timeoutSeconds(procedure.spec()));
            if (procedure.spec().getFetchSize() != null) {
                statement.setFetchSize(procedure.spec().getFetchSize());
            }
            for (SqlBind bind : binds) {
                bind.bind(statement);
            }
            if (statement instanceof CallableStatement call) {
                registerOuts(call, procedure);
            }
            ObjectNode document;
            if (firstResultSet(statement)) {
                try (ResultSet rows = statement.getResultSet()) {
                    document = SqlRowDocument.read(rows);
                }
            } else {
                document = SqlRowDocument.empty();
            }
            drainResults(statement);
            if (statement instanceof CallableStatement call && !procedure.outs().isEmpty()) {
                ObjectNode out = document.putObject(SqlRowDocument.OUT);
                for (SqlOutParameterSpec param : procedure.outs()) {
                    out.set(param.getName(), SqlRowDocument.out(call, param.getPosition(),
                            JDBCType.valueOf(param.getSqlType().trim()
                                    .toUpperCase(Locale.ROOT)), param.getName()));
                }
            }
            return SqlConsumedResult.success(procedure.view(), document);
        }
    }

    /**
     * Read past the remaining results and update counts. SQL Server reports an error raised after
     * a procedure's first result set only when the results are walked, and fills OUT values only
     * after the last one: closing the statement first would report success.
     */
    static void drainResults(PreparedStatement statement) throws SQLException {
        while (statement.getMoreResults() || statement.getUpdateCount() != -1) {
            // the rows of later result sets are not returned
        }
    }

    /**
     * Execute and move to the first result set, skipping update counts: some drivers (HSQLDB,
     * SQL Server) report a stored procedure's result set only after {@code getMoreResults()}.
     *
     * @return whether a result set is current
     */
    static boolean firstResultSet(PreparedStatement statement) throws SQLException {
        boolean resultSet = statement.execute();
        while (!resultSet && statement.getUpdateCount() != -1) {
            resultSet = statement.getMoreResults();
        }
        return resultSet;
    }

    /**
     * Run one write call as one transaction: commit when it succeeds, roll back on any error, and
     * roll back when it changed more rows than {@code maxAffectedRows}. This method never retries;
     * in a durable mode, the journal may run the call again after a restart.
     *
     * <p>Auto-commit is not switched back here: HikariCP restores it when the connection returns
     * to the pool, after rolling back anything left uncommitted. Switching it back by hand would
     * commit the open transaction when a rollback had failed. A connection whose rollback failed
     * is evicted from the pool.</p>
     */
    ConsumedResult executeWrite(HikariDataSource current, Procedure procedure,
            List<SqlBind> binds) {
        try (Connection connection = current.getConnection()) {
            connection.setAutoCommit(false);
            try {
                ConsumedResult result = runWrite(connection, procedure, binds);
                if (result.isSuccessful()) {
                    connection.commit();
                } else if (!rollback(connection, procedure)) {
                    current.evictConnection(connection);
                }
                return result;
            } catch (SQLException | RuntimeException e) {
                if (!rollback(connection, procedure)) {
                    current.evictConnection(connection);
                }
                throw e;
            }
        } catch (SQLException e) {
            log(procedure, e);
            return SqlConsumedResult.failure(procedure.view(), e);
        } catch (SqlClientException e) {
            LOGGER.warning("SQL procedure " + getNamespace() + "." + procedure.name()
                    + " failed: " + e.getMessage());
            return SqlConsumedResult.failure(procedure.view(), e);
        }
    }

    /** Run a write on a connection whose transaction the caller owns. Package-private for tests. */
    ConsumedResult runWrite(Connection connection, Procedure procedure,
            List<SqlBind> binds) throws SQLException {
        try (PreparedStatement statement = prepare(connection, procedure)) {
            statement.setQueryTimeout(timeoutSeconds(procedure.spec()));
            if (procedure.spec().getFetchSize() != null) {
                // RETURNING, OUTPUT and a write procedure's rows are fetched as a read's are
                statement.setFetchSize(procedure.spec().getFetchSize());
            }
            for (SqlBind bind : binds) {
                bind.bind(statement);
            }
            if (statement instanceof CallableStatement call) {
                registerOuts(call, procedure);
            }
            // Walk every result: the first result set (RETURNING, OUTPUT, a procedure's rows)
            // becomes the rows, and the update counts add up to the rows changed
            ObjectNode document = null;
            JsonNode keys = null;
            boolean asksForKeys = !procedure.generatedKeys().isEmpty();
            boolean keysPending = asksForKeys;
            long changed = 0;
            boolean counted = false;
            boolean resultSet = statement.execute();
            while (true) {
                int count = -1;
                if (resultSet) {
                    try (ResultSet rows = statement.getResultSet()) {
                        // A statement that asks for keys has no RETURNING or OUTPUT, so a result
                        // set is the driver's own key query (mssql-jdbc's SCOPE_IDENTITY()),
                        // never rows
                        if (document == null && !asksForKeys) {
                            document = SqlRowDocument.read(rows);
                        }
                    }
                } else {
                    count = statement.getUpdateCount();
                    if (count != -1) {
                        changed += count;
                        counted = true;
                    }
                }
                if (keysPending) {
                    // Read the keys at the first result, before getMoreResults: mssql-jdbc
                    // loses them once it moves past
                    keys = generatedKeys(statement, procedure);
                    keysPending = false;
                }
                if (!resultSet && count == -1) {
                    break;
                }
                resultSet = statement.getMoreResults();
            }
            Integer max = procedure.spec().getMaxAffectedRows();
            if (max != null && !counted && document == null) {
                // Neither an update count nor rows (SQL Server under NOCOUNT ON): reading that
                // as zero rows would commit a write the cap was meant to stop
                LOGGER.warning("SQL procedure " + getNamespace() + "." + procedure.name()
                        + " reported no row count, so maxAffectedRows " + max
                        + " cannot be checked; rolled back");
                return SqlConsumedResult.rowCountUnknown(procedure.view(), max);
            }
            if (document == null) {
                document = SqlRowDocument.empty();
            }
            long rowCount = counted ? changed : document.get(SqlRowDocument.ROW_COUNT).asLong();
            document.put(SqlRowDocument.ROW_COUNT, rowCount);
            if (max != null && rowCount > max) {
                LOGGER.warning("SQL procedure " + getNamespace() + "." + procedure.name()
                        + " would change " + rowCount + " rows, more than maxAffectedRows " + max
                        + "; rolled back");
                return SqlConsumedResult.tooManyRows(procedure.view(), rowCount, max);
            }
            if (keys != null) {
                document.set(SqlRowDocument.GENERATED_KEYS, keys);
            }
            if (statement instanceof CallableStatement call && !procedure.outs().isEmpty()) {
                ObjectNode out = document.putObject(SqlRowDocument.OUT);
                for (SqlOutParameterSpec param : procedure.outs()) {
                    out.set(param.getName(), SqlRowDocument.out(call, param.getPosition(),
                            JDBCType.valueOf(param.getSqlType().trim()
                                    .toUpperCase(Locale.ROOT)), param.getName()));
                }
            }
            return SqlConsumedResult.success(procedure.view(), document);
        }
    }

    /**
     * Read the keys a write asked for. Only a driver that cannot return keys is tolerated: an
     * error while reading them fails the call, so the write rolls back.
     *
     * @return the key rows, or {@code null} when the driver returns none
     */
    private static JsonNode generatedKeys(PreparedStatement statement, Procedure procedure)
            throws SQLException {
        ResultSet keys;
        try {
            keys = statement.getGeneratedKeys();
        } catch (java.sql.SQLFeatureNotSupportedException noKeys) {
            LOGGER.log(Level.FINE, "No generated keys for SQL procedure {0}", procedure.name());
            return null;
        }
        if (keys == null) {
            return null;
        }
        try (ResultSet read = keys) {
            return SqlRowDocument.read(read).get(SqlRowDocument.ROWS);
        }
    }

    /** @return whether the rollback succeeded */
    boolean rollback(Connection connection, Procedure procedure) {
        try {
            connection.rollback();
            return true;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "Rollback failed for SQL procedure " + getNamespace() + "."
                    + procedure.name() + "; evicting the connection", e);
            return false;
        }
    }

    /** Prepare the statement or the stored-procedure call of a procedure. */
    static PreparedStatement prepare(Connection connection, Procedure procedure)
            throws SQLException {
        if (procedure.isStored()) {
            return connection.prepareCall(procedure.jdbcSql());
        }
        if (!procedure.generatedKeys().isEmpty()) {
            // By column, never RETURN_GENERATED_KEYS, which pgjdbc turns into RETURNING *
            return connection.prepareStatement(procedure.jdbcSql(),
                    procedure.generatedKeys().toArray(String[]::new));
        }
        return connection.prepareStatement(procedure.jdbcSql());
    }

    void registerOuts(CallableStatement call, Procedure procedure) throws SQLException {
        String where = getNamespace() + "." + procedure.name();
        for (SqlOutParameterSpec out : procedure.outs()) {
            int type = registeredType(SqlBind.jdbcType(out.getSqlType(),
                    "out parameter '" + out.getName() + "'", where), jdbcUrl.dialect());
            if (out.getScale() != null) {
                // without a scale, SQL Server rounds a DECIMAL OUT to 4 decimal places
                call.registerOutParameter(out.getPosition(), type, out.getScale());
            } else {
                call.registerOutParameter(out.getPosition(), type);
            }
        }
    }

    /**
     * The type an {@code OUT} is registered as. pgjdbc refuses, at execute, an {@code OUT} whose
     * column type differs from the registered one, and reports {@code timestamptz} and
     * {@code timetz} as {@code TIMESTAMP} and {@code TIME}: on PostgreSQL the time-zone types are
     * registered as those, and {@link SqlRowDocument#out} still reads them as instants at UTC.
     */
    static int registeredType(JDBCType type, SqlStatement.Dialect dialect) {
        if (dialect == SqlStatement.Dialect.POSTGRESQL) {
            if (type == JDBCType.TIMESTAMP_WITH_TIMEZONE) {
                return Types.TIMESTAMP;
            }
            if (type == JDBCType.TIME_WITH_TIMEZONE) {
                return Types.TIME;
            }
        }
        return type.getVendorTypeNumber();
    }

    /**
     * Ask for a read-only connection. How much that guards depends on the driver: PostgreSQL
     * (with the {@code readOnlyMode=always} that {@link #poolConfig()} sets) and MySQL make the
     * session read-only on the server; SQL Server, Oracle and SQLite treat it as a hint or refuse
     * it. The statement check at build time and a read-only database user are the guard there.
     */
    private void readOnly(Connection connection) {
        try {
            connection.setReadOnly(true);
        } catch (SQLException unsupported) {
            LOGGER.log(Level.FINE, "Driver for consumes type sql ''{0}'' cannot set a connection"
                    + " read-only; relying on the statement check", getNamespace());
        }
    }

    static int timeoutSeconds(SqlProcedureSpec spec) {
        int millis = spec.getTimeoutMs() != null ? spec.getTimeoutMs()
                : SqlProcedureSpec.DEFAULT_TIMEOUT_MS;
        return Math.max(1, (millis + 999) / 1000);
    }

    private void log(Procedure procedure, SQLException e) {
        LOGGER.log(Level.WARNING, "SQL procedure " + getNamespace() + "." + procedure.name()
                + " failed with SQLState " + e.getSQLState() + ", vendor code "
                + e.getErrorCode(), e);
    }

    @Override
    public void start() throws Exception {
        if (pool != null) {
            return;
        }
        HikariConfig config = poolConfig();
        HikariDataSource created;
        try {
            created = new HikariDataSource(config);
        } catch (RuntimeException e) {
            // Hikari's message quotes the JDBC URL with only password= masked, so a
            // user:password@ or user/password@ URL would reach the startup output in clear.
            // Neither the message nor the cause is kept.
            throw new IllegalStateException("consumes type sql '" + getNamespace()
                    + "' (system " + jdbcUrl.system() + ") cannot create its connection pool: "
                    + poolFailure(e));
        }
        if (getSqlClientSpec().isDiscoveryVerify()) {
            try {
                verify(created);
            } catch (RuntimeException | Error e) {
                // an Error too: a pre-JDBC 4 driver throws AbstractMethodError, and the pool's
                // threads must not outlive a failed start
                created.close();
                throw e;
            }
        }
        pool = created;
    }

    /**
     * {@code discovery: verify}: open a connection, prepare every statement and read its
     * metadata, which makes PostgreSQL, SQL Server and Oracle check the SQL on the server without
     * running it, and look up every stored procedure in the catalog. Drivers that check SQL lazily
     * (MySQL with client-side prepares) catch less: the check is best effort. Package-private for
     * tests.
     *
     * @throws IllegalStateException naming each failing procedure and its SQLState, never the SQL
     */
    void verify(DataSource dataSource) {
        List<String> problems = new ArrayList<>();
        try (Connection connection = dataSource.getConnection()) {
            if (!connection.isValid(5)) {
                throw new IllegalStateException("consumes type sql '" + getNamespace()
                        + "' failed discovery: the connection is not valid");
            }
            DatabaseMetaData catalog = connection.getMetaData();
            for (Procedure procedure : procedures.values()) {
                String problem = procedure.isStored()
                        ? checkStored(catalog, procedure, jdbcUrl.system(), untypedStrings(),
                                callStatements())
                        : checkStatement(connection, procedure);
                if (problem != null) {
                    problems.add("procedure '" + procedure.name() + "' " + problem);
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("consumes type sql '" + getNamespace() + "' ("
                    + jdbcUrl.spanTarget() + ") failed discovery: cannot connect (SQLState "
                    + e.getSQLState() + ")", e);
        }
        if (!problems.isEmpty()) {
            throw new IllegalStateException("consumes type sql '" + getNamespace() + "' ("
                    + jdbcUrl.spanTarget() + ") failed discovery: " + String.join("; ", problems));
        }
        LOGGER.info("consumes type sql '" + getNamespace() + "' checked " + procedures.size()
                + " procedures at start (best effort: some drivers check SQL only when it runs)");
    }

    /**
     * Prepare a statement and read its result metadata, which makes the server parse it. Parameter
     * metadata is not read: some servers (SQL Server) cannot infer a parameter type for valid SQL
     * such as {@code {{x}} IS NULL OR col = {{x}}}, and the parse does not need it.
     *
     * <p>Inputs with a known type are bound as typed {@code NULL}s first, as a call binds them
     * (a {@code string} input without {@code sqlType} as VARCHAR): PostgreSQL cannot type
     * {@code :id IS NULL} otherwise. On MySQL and MariaDB the result
     * metadata is not read: Connector/J's client-side prepares obtain it by running the query.
     * Preparing is the whole check there, and with server-side prepares it parses the SQL.</p>
     */
    String checkStatement(Connection connection, Procedure procedure) {
        try (PreparedStatement statement = prepare(connection, procedure)) {
            if (jdbcUrl.mysqlDialect()) {
                return null;
            }
            statement.setQueryTimeout(timeoutSeconds(procedure.spec()));
            String where = getNamespace() + "." + procedure.name();
            for (int i = 0; i < procedure.inputs().size(); i++) {
                int position = procedure.positions().get(i);
                SqlBind typedNull = SqlBind.of(procedure.inputs().get(i), null, where, position,
                        procedure.inoutType(position));
                if (typedNull.jdbcType() != null) {
                    // a string input without sqlType too: SqlBind types its NULL as VARCHAR
                    typedNull.bind(statement);
                }
            }
            try {
                statement.getMetaData();
            } catch (SQLFeatureNotSupportedException lazy) {
                // the driver checks the SQL when it runs
            }
            return null;
        } catch (SQLException e) {
            LOGGER.log(Level.WARNING, "SQL procedure " + getNamespace() + "." + procedure.name()
                    + " failed discovery with SQLState " + e.getSQLState(), e);
            return "does not prepare (SQLState " + e.getSQLState() + ")";
        }
    }

    /**
     * Look up a stored procedure, or a function, by its last name part. A qualified name is read as
     * {@code schema.proc} and {@code catalog.schema.proc}. On Oracle it is also read as
     * {@code package.proc} and {@code schema.package.proc}, where the Oracle driver takes the
     * package as the catalog, and on MySQL and MariaDB as {@code database.proc}, the database read as a
     * catalog or a schema as their driver's {@code databaseTerm} says. Other databases read a
     * qualifier as a schema, so the other readings would accept a name their call cannot reach.
     * Unquoted names are stored upper case by some databases (Oracle, HSQLDB) and lower case by
     * others (PostgreSQL), so each case is tried. {@code _} and {@code %} are escaped, since the
     * metadata calls take patterns. A driver that does not support {@code getFunctions} is only
     * asked for procedures. Once found, its parameters are compared with the declared ones
     * ({@link SqlSignature}).
     */
    static String checkStored(DatabaseMetaData catalog, Procedure procedure, String system) {
        return checkStored(catalog, procedure, system, false, false);
    }

    /**
     * {@link #checkStored(DatabaseMetaData, Procedure, String)}, with {@code untypedStrings}
     * saying whether pgjdbc sends strings untyped ({@code stringtype=unspecified}), so that
     * PostgreSQL types them from the parameter they fill, and {@code callStatements} whether it
     * is set to send a {@code CALL} ({@code escapeSyntaxCallMode} {@code call} or
     * {@code callIfNoReturn}) rather than {@code select * from}.
     */
    static String checkStored(DatabaseMetaData catalog, Procedure procedure, String system,
            boolean untypedStrings, boolean callStatements) {
        String[] parts = procedure.spec().getStoredProcedure().trim().split("\\.");
        String name = parts[parts.length - 1];
        boolean oracle = "oracle".equals(system);
        boolean mysql = "mysql".equals(system) || "mariadb".equals(system);
        try {
            // {catalog, schema} readings of the qualifier. MySQL and MariaDB call a database
            // either a catalog or a schema (databaseTerm) and ignore the other argument, so only
            // the one their driver uses is read: the other would match any database.
            List<String[]> readings = new ArrayList<>();
            if (parts.length == 1) {
                readings.add(new String[] {null, null});
            } else if (parts.length == 2) {
                if (!mysql || catalog.supportsSchemasInProcedureCalls()) {
                    readings.add(new String[] {null, parts[0]});
                }
                if (oracle || (mysql && catalog.supportsCatalogsInProcedureCalls())) {
                    readings.add(new String[] {parts[0], null});
                }
            } else {
                readings.add(new String[] {parts[0], parts[1]});
                if (oracle) {
                    readings.add(new String[] {parts[1], parts[0]});
                }
            }
            String escape = catalog.getSearchStringEscape();
            boolean functions = true;
            for (UnaryOperator<String> caseOf : NAME_CASES) {
                String pattern = escapePattern(caseOf.apply(name), escape);
                for (String[] reading : readings) {
                    String inDatabase = reading[0] != null ? caseOf.apply(reading[0]) : null;
                    String inSchema = reading[1] != null
                            ? escapePattern(caseOf.apply(reading[1]), escape) : null;
                    boolean listed;
                    try (ResultSet found = catalog.getProcedures(inDatabase, inSchema, pattern)) {
                        listed = found.next();
                    }
                    if (!listed && functions) {
                        try (ResultSet found = catalog.getFunctions(inDatabase, inSchema,
                                pattern)) {
                            listed = found.next();
                        } catch (SQLFeatureNotSupportedException | AbstractMethodError none) {
                            functions = false;
                        }
                    }
                    if (listed) {
                        return checkSignature(catalog, procedure, system, untypedStrings,
                                callStatements, inDatabase, inSchema, pattern, functions);
                    }
                }
            }
        } catch (SQLException e) {
            return "could not be looked up (SQLState " + e.getSQLState() + ")";
        }
        return "names a stored procedure that the database does not list";
    }

    /** @return the database's major version, or {@link Integer#MAX_VALUE} when unknown */
    static int majorVersion(DatabaseMetaData catalog) {
        try {
            return catalog.getDatabaseMajorVersion();
        } catch (SQLException | RuntimeException | AbstractMethodError unknown) {
            return Integer.MAX_VALUE;
        }
    }

    /**
     * Compare a listed stored procedure's parameters with the declared ones. A driver that cannot
     * list them gets a warning, not a failure.
     *
     * <p>{@code inDatabase}, {@code inSchema} and {@code pattern} are the arguments the procedure
     * was listed with. On PostgreSQL, what counts as an argument follows the statement pgjdbc
     * sends: {@code select * from name(...)}, by default and always before PostgreSQL 11, which
     * leaves {@code OUT} arguments out, or a {@code CALL} when {@code callStatements}, which
     * passes them.</p>
     */
    static String checkSignature(DatabaseMetaData catalog, Procedure procedure, String system,
            boolean untypedStrings, boolean callStatements, String inDatabase, String inSchema,
            String pattern, boolean functions) {
        boolean postgres = "postgresql".equals(system);
        boolean outsDropped = postgres && !(callStatements && majorVersion(catalog) >= 11);
        String storedName = procedure.spec().getStoredProcedure().trim();
        SqlSignature.Result result;
        try {
            result = SqlSignature.compare(procedure, storedName,
                    SqlSignature.read(catalog, inDatabase, inSchema, pattern, functions),
                    postgres, untypedStrings, outsDropped);
        } catch (SQLException e) {
            result = new SqlSignature.Result(null, "the parameters of stored procedure "
                    + storedName + " could not be read (SQLState " + e.getSQLState()
                    + "), so its inputs were not compared with them");
        }
        if (result.warning() != null) {
            LOGGER.warning("SQL procedure '" + procedure.name() + "' " + result.warning());
        }
        return result.failure();
    }

    /**
     * @return whether pgjdbc sends strings untyped: {@code stringtype=unspecified} in the URL
     *     query or {@code connection.properties}
     */
    boolean untypedStrings() {
        return "postgresql".equals(jdbcUrl.system())
                && (isUnspecified(urlQuery) || isUnspecified(properties));
    }

    /**
     * @return whether pgjdbc sends a {@code CALL}: {@code escapeSyntaxCallMode} {@code call} or
     *     {@code callIfNoReturn}, spelled as pgjdbc matches them, in the URL query, which wins, or
     *     {@code connection.properties}. Ikanos never writes {@code {? = call ...}}, so both send
     *     a {@code CALL}.
     */
    boolean callStatements() {
        if (!"postgresql".equals(jdbcUrl.system())) {
            return false;
        }
        String mode = urlQuery.containsKey(CALL_MODE) ? urlQuery.get(CALL_MODE)
                : properties.get(CALL_MODE);
        return "call".equals(mode) || "callIfNoReturn".equals(mode);
    }

    private static final String CALL_MODE = "escapeSyntaxCallMode";

    private static boolean isUnspecified(Map<String, String> settings) {
        return settings.entrySet().stream().anyMatch(setting -> "stringtype".equalsIgnoreCase(
                setting.getKey().trim()) && setting.getValue() != null
                && "unspecified".equalsIgnoreCase(setting.getValue().trim()));
    }

    /** Why the pool could not be created, without the URL that Hikari's message carries. */
    static String poolFailure(RuntimeException e) {
        String message = String.valueOf(e.getMessage());
        if (message.startsWith("Failed to get driver instance")) {
            return "no JDBC driver accepts connection.url; add the driver to the extension"
                    + " directory";
        }
        if (message.contains("claims to not accept jdbcUrl")) {
            return "the connection.driverClassName driver does not accept connection.url";
        }
        return "the pool failed with " + e.getClass().getName();
    }

    /** @return {@code value} with the metadata pattern characters {@code _} and {@code %} escaped */
    static String escapePattern(String value, String escape) {
        if (escape == null || escape.isEmpty()) {
            return value;
        }
        StringBuilder escaped = new StringBuilder(value.length());
        for (char c : value.toCharArray()) {
            if (c == '_' || c == '%' || escape.indexOf(c) >= 0) {
                escaped.append(escape);
            }
            escaped.append(c);
        }
        return escaped.toString();
    }

    HikariConfig poolConfig() {
        SqlClientSpec spec = getSqlClientSpec();
        HikariConfig config = new HikariConfig();
        config.setPoolName("ikanos-sql-" + spec.getNamespace());
        // HikariCP logs the URL at DEBUG and masks only password=: the user information goes to
        // the driver as the user and password properties instead. A connection.username or
        // connection.password set in the capability wins over the URL's.
        JdbcUrl.WithoutUserInfo split = JdbcUrl.withoutUserInfo(url);
        // pgjdbc gets the URL without its query, whose values (a password among them) may be
        // secrets: the query goes to it as properties, which it reads alike.
        config.setJdbcUrl(urlQuery.isEmpty() ? split.url()
                : JdbcUrl.withQueryKeysOnly(split.url(), JdbcUrl.PGJDBC_URL_ONLY_KEYS));
        String user = username != null ? username : split.user();
        String secret = password != null ? password : split.password();
        if (user != null) {
            config.setUsername(user);
        }
        if (secret != null) {
            config.setPassword(secret);
        }
        SqlConnectionSpec connection = spec.getConnection();
        if (connection.getDriverClassName() != null) {
            config.setDriverClassName(connection.getDriverClassName());
        }
        properties.forEach(config::addDataSourceProperty);
        // Added last: a query value wins over connection.properties, as it did in the URL.
        urlQuery.forEach(config::addDataSourceProperty);
        if ("postgresql".equals(jdbcUrl.system()) && !setsProperty(connection, "readOnlyMode")) {
            // pgjdbc ignores setReadOnly(true) in autocommit unless readOnlyMode is always
            config.addDataSourceProperty("readOnlyMode", "always");
        }
        config.setAutoCommit(true);
        // Do not wait for a connection at start: a database that is down only fails the calls
        // that need it. The pool still opens its connections in the background.
        config.setInitializationFailTimeout(-1);
        SqlPoolSpec bounds = spec.getPool();
        if (bounds != null) {
            if (bounds.getMaxSize() != null) {
                config.setMaximumPoolSize(bounds.getMaxSize());
            }
            if (bounds.getMinIdle() != null) {
                config.setMinimumIdle(bounds.getMinIdle());
            }
            if (bounds.getConnectionTimeoutMs() != null) {
                config.setConnectionTimeout(bounds.getConnectionTimeoutMs());
            }
            if (bounds.getMaxLifetimeMs() != null) {
                config.setMaxLifetime(bounds.getMaxLifetimeMs());
            }
        }
        return config;
    }

    /** @return whether the URL or {@code connection.properties} sets {@code property} */
    boolean setsProperty(SqlConnectionSpec connection, String property) {
        Pattern inUrl = Pattern.compile("[?&;(,]\\s*" + Pattern.quote(property) + "\\s*=",
                Pattern.CASE_INSENSITIVE);
        return connection.getProperties().keySet().stream()
                .anyMatch(key -> key.trim().equalsIgnoreCase(property))
                || inUrl.matcher(JdbcUrl.percentDecoded(url)).find();
    }

    @Override
    public void stop() throws Exception {
        HikariDataSource current = pool;
        pool = null;
        if (current != null) {
            current.close();
        }
    }
}
