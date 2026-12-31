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
package io.ikanos.durable.store.jdbc;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.Properties;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.locks.ReentrantLock;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import java.util.logging.Logger;

import io.ikanos.durable.store.ConcurrentAppendException;

/**
 * One database holding every store of a capability: an embedded H2 file for the {@code local}
 * mode, or a PostgreSQL database that several replicas share for the {@code distributed} mode.
 *
 * <p>Each operation runs in its own transaction, committed before it returns.</p>
 *
 * <p><b>H2.</b> A single connection serves all stores, guarded by a lock. The database is opened
 * with {@code WRITE_DELAY=0}, so a commit has reached the file when it returns, with H2's file
 * lock, so a second process cannot open the same file, and without H2's shutdown hook
 * ({@code DB_CLOSE_ON_EXIT=FALSE}), so the file stays open until its owner closes it after
 * draining. Opening refuses a database written by another minor version of H2.</p>
 *
 * <p><b>PostgreSQL.</b> A connection pool serves the stores, one connection per transaction and
 * no lock: the stores' statements are written so that concurrent replicas never break their
 * contracts ({@link JdbcDialect}). Replicas opening the same database at once migrate it one at a
 * time, under an advisory lock.</p>
 *
 * <p>Opening applies the forward-only schema migrations shipped in this module, and refuses a
 * database written by a newer schema.</p>
 */
final class JdbcDatabase implements AutoCloseable {

    /** The default size of the PostgreSQL connection pool. */
    static final int DEFAULT_POOL_SIZE = 10;

    private static final Logger LOGGER = Logger.getLogger(JdbcDatabase.class.getName());

    /**
     * How long client state waits for a pooled connection. The journal waits the pool's own
     * timeout, since a task can: a call that reads a token would rather go without the store.
     */
    static final Duration CLIENT_STATE_WAIT = Duration.ofSeconds(3);

    /** How long client state waits for each answer of the database, once connected. */
    static final Duration CLIENT_STATE_READ_TIMEOUT = Duration.ofSeconds(5);

    private static final String SCHEMA_KEY = "schema_version";
    private static final String H2_KEY = "h2_version";
    /** Key of the advisory lock that serialises the migrations of a PostgreSQL database. */
    private static final long MIGRATION_LOCK = 0x696b616e6f73L;

    private final JdbcDialect dialect;
    private final String description;
    private final Path path;
    private final Connection connection;
    private final HikariDataSource pool;
    private final ReentrantLock lock = new ReentrantLock();
    private volatile boolean closed;

    private JdbcDatabase(JdbcDialect dialect, String description, Path path, Connection connection,
            HikariDataSource pool) {
        this.dialect = dialect;
        this.description = description;
        this.path = path;
        this.connection = connection;
        this.pool = pool;
    }

    /**
     * Opens, creating if needed, the H2 database at {@code path} ({@code .mv.db} is added by H2).
     *
     * @throws IllegalStateException when the file cannot be opened, holds a newer schema, or was
     *         written by another minor version of H2
     */
    static JdbcDatabase openH2(Path path) {
        Path absolute = path.toAbsolutePath().normalize();
        try {
            Path parent = absolute.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
        } catch (IOException e) {
            throw new IllegalStateException("Cannot create the directory of the H2 store at "
                    + absolute + ": " + e.getMessage(), e);
        }
        // DB_CLOSE_ON_EXIT=FALSE: H2's own shutdown hook would close the file while the engine
        // drains its tasks on SIGTERM (JVM hooks run concurrently); the owner closes it instead.
        // retry: an interrupt during file I/O closes a plain FileChannel, which H2 would treat as
        // a closed database for the whole process; the retry file system reopens the channel.
        String url = "jdbc:h2:retry:" + absolute + ";WRITE_DELAY=0;DB_CLOSE_ON_EXIT=FALSE";
        Connection connection;
        try {
            connection = new org.h2.Driver().connect(url, new Properties());
            connection.setAutoCommit(false);
        } catch (SQLException e) {
            throw new IllegalStateException("Cannot open the H2 store at " + absolute + ": "
                    + e.getMessage(), e);
        }
        return migrated(new JdbcDatabase(JdbcDialect.H2, "H2 store at " + absolute, absolute,
                connection, null));
    }

    /**
     * Opens the PostgreSQL database at {@code url}, creating the stores' tables if needed.
     *
     * @param url a {@code jdbc:postgresql:} URL
     * @param user the user, or {@code null} when the URL or the server names none
     * @param password the password, or {@code null}
     * @param poolSize the most connections the pool opens
     * @throws IllegalArgumentException when {@code url} is not a PostgreSQL JDBC URL
     * @throws IllegalStateException when the database cannot be reached or holds a newer schema
     */
    static JdbcDatabase openPostgres(String url, String user, String password, int poolSize) {
        if (url == null || !url.startsWith("jdbc:postgresql:")) {
            throw new IllegalArgumentException("The postgres store needs a jdbc:postgresql: URL "
                    + "(durability.store.url)");
        }
        if (hasUserInfo(url)) {
            // pgjdbc does not read user information, and every error and log line of a failed
            // connection would repeat it: credentials go in the user and password settings.
            throw new IllegalArgumentException("The postgres store url must not hold an @, "
                    + "which may start credentials (user:password@host): set "
                    + "durability.store.user and durability.store.password instead, and write "
                    + "the @ of a query value as %40");
        }
        // Named without the query keys that may carry credentials; the URL has no user
        // information.
        String description = "PostgreSQL store at " + withQueryKeysOnly(url);
        HikariConfig config = new HikariConfig();
        config.setDriverClassName("org.postgresql.Driver");
        // The driver gets the URL with only the query keys it reads from the URL alone; the
        // other parameters (a password among them) become driver properties: pgjdbc logs a URL
        // it cannot parse whole, and every URL at FINE, so no such value may be in it.
        config.setJdbcUrl(withQueryKeysOnly(url));
        queryParameters(url).forEach(config::addDataSourceProperty);
        if (user != null && !user.isBlank()) {
            config.setUsername(user);
        }
        if (password != null && !password.isEmpty()) {
            config.setPassword(password);
        }
        config.setMaximumPoolSize(poolSize);
        config.setMinimumIdle(1);
        config.setAutoCommit(false);
        config.setPoolName("ikanos-durable");
        config.setConnectionTimeout(10_000);
        // Fails here, not on the first task, when the database cannot be reached.
        config.setInitializationFailTimeout(10_000);
        HikariDataSource pool;
        try {
            pool = new HikariDataSource(config);
        } catch (RuntimeException e) {
            // Neither Hikari's message nor its cause: they repeat the URL as the driver read it,
            // and the password a query string carries.
            throw new IllegalStateException("Cannot open the " + description
                    + ": the database could not be reached or refused the connection ("
                    + e.getClass().getSimpleName() + "). Check durability.store.url, user and "
                    + "password");
        }
        JdbcDatabase database = migrated(
                new JdbcDatabase(JdbcDialect.POSTGRES, description, null, null, pool));
        database.warnWhenNotSynchronous();
        return database;
    }

    private static JdbcDatabase migrated(JdbcDatabase database) {
        try {
            database.migrate();
        } catch (RuntimeException e) {
            database.close();
            throw e;
        }
        return database;
    }

    /**
     * The query keys pgjdbc reads only from the URL. In the query, {@code host}, {@code port} and
     * {@code dbname} (and their {@code PGHOST}, {@code PGPORT} and {@code PGDBNAME} forms) replace
     * the host, port and database the URL names, and {@code service} reads
     * {@code pg_service.conf}; given as driver properties, pgjdbc ignores them. They stay in the
     * URL, so the store still connects where the URL says; none of them holds a credential. The
     * engine's {@code JdbcUrl.PGJDBC_URL_ONLY_KEYS} lists the same keys, and a test in each
     * module checks the list against the driver.
     */
    static final java.util.Set<String> PGJDBC_URL_ONLY_KEYS = java.util.Set.of("host", "port",
            "dbname", "service", "PGHOST", "PGPORT", "PGDBNAME");

    /**
     * {@code url} with only the query parameters of {@link #PGJDBC_URL_ONLY_KEYS}, as written and
     * in their order, and without a query string when none is left.
     */
    static String withQueryKeysOnly(String url) {
        int query = url.indexOf('?');
        if (query < 0) {
            return url;
        }
        java.util.StringJoiner pairs = new java.util.StringJoiner("&");
        for (String pair : url.substring(query + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (PGJDBC_URL_ONLY_KEYS.contains(eq < 0 ? pair : pair.substring(0, eq))) {
                pairs.add(pair);
            }
        }
        String base = url.substring(0, query);
        return pairs.length() == 0 ? base : base + "?" + pairs;
    }

    /**
     * The query parameters of {@code url} that become driver properties, decoded as pgjdbc
     * decodes them, in their order; a parameter given twice keeps its last value, as in pgjdbc.
     * The keys of {@link #PGJDBC_URL_ONLY_KEYS} are left out: they stay in the URL.
     */
    static java.util.Map<String, String> queryParameters(String url) {
        java.util.Map<String, String> parameters = new java.util.LinkedHashMap<>();
        int query = url.indexOf('?');
        if (query < 0) {
            return parameters;
        }
        for (String pair : url.substring(query + 1).split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (PGJDBC_URL_ONLY_KEYS.contains(key)) {
                continue;
            }
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                parameters.put(key, java.net.URLDecoder.decode(value,
                        java.nio.charset.StandardCharsets.UTF_8));
            } catch (IllegalArgumentException e) {
                // The decoder's message quotes the value, which may be a password.
                throw new IllegalArgumentException("The postgres store url has a malformed %"
                        + " escape in the value of its query parameter '" + key + "'");
            }
        }
        return parameters;
    }

    /**
     * Whether the URL may carry user information ({@code //user:password@host}): it holds an
     * {@code @} anywhere. A password can hold the {@code /} or {@code ?} that would otherwise end
     * the authority, so no position of the {@code @} is trusted; a query value that needs one
     * writes it {@code %40}, which pgjdbc decodes. The URL is then refused before it reaches the
     * driver, which logs a URL it cannot parse whole, or the store's name.
     */
    static boolean hasUserInfo(String url) {
        return url.indexOf('@') >= 0;
    }

    /**
     * Warns when a commit may be lost with the database's primary: {@code synchronous_commit} off,
     * or no synchronous standby. A lease and a journal append promise durability, which a commit
     * acknowledged before it reaches a replica does not give after a failover.
     */
    private void warnWhenNotSynchronous() {
        try {
            String[] found = call(c -> {
                try (Statement s = c.createStatement();
                        ResultSet rs = s.executeQuery("SELECT current_setting('synchronous_commit'), "
                                + "current_setting('synchronous_standby_names')")) {
                    rs.next();
                    return new String[] {rs.getString(1), rs.getString(2)};
                }
            });
            if ("off".equalsIgnoreCase(found[0])) {
                LOGGER.warning(description + ": synchronous_commit is off, so a commit can be "
                        + "lost on a crash of the database after it was acknowledged. Set "
                        + "synchronous_commit to on (or remote_apply) for the distributed mode");
            }
            if (found[1] == null || found[1].isBlank()) {
                LOGGER.warning(description + ": no synchronous standby is configured "
                        + "(synchronous_standby_names is empty), so a failover to a replica can "
                        + "lose acknowledged commits. Durability then depends on one database "
                        + "node");
            }
        } catch (RuntimeException e) {
            LOGGER.warning(description + ": could not check the database's synchronous "
                    + "replication settings: " + e.getMessage());
        }
    }

    /** The database file of an H2 store, without H2's extension; {@code null} for PostgreSQL. */
    Path path() {
        return path;
    }

    /** The SQL dialect of the database. */
    JdbcDialect dialect() {
        return dialect;
    }

    /** Work done in one transaction. */
    @FunctionalInterface
    interface Work<T> {
        T run(Connection connection) throws SQLException, ConcurrentAppendException;
    }

    /**
     * Runs {@code work} in one transaction: committed when it returns, rolled back when it throws.
     * An unchecked exception and a {@link ConcurrentAppendException} pass through unchanged; an
     * {@link SQLException} becomes an {@link IllegalStateException} naming the store.
     */
    <T> T transact(Work<T> work) throws ConcurrentAppendException {
        if (pool != null) {
            if (closed) {
                throw new IllegalStateException("The " + description + " is closed");
            }
            try (Connection pooled = pool.getConnection()) {
                return inTransaction(pooled, work);
            } catch (SQLException e) {
                throw failure(e);
            }
        }
        lock.lock();
        try {
            if (closed) {
                throw new IllegalStateException("The " + description + " is closed");
            }
            return inTransaction(connection, work);
        } finally {
            lock.unlock();
        }
    }

    private <T> T inTransaction(Connection c, Work<T> work) throws ConcurrentAppendException {
        try {
            T result = work.run(c);
            c.commit();
            return result;
        } catch (SQLException e) {
            rollback(c);
            throw failure(e);
        } catch (ConcurrentAppendException | RuntimeException e) {
            rollback(c);
            throw e;
        }
    }

    /** Runs {@code work} in one transaction; for work that never reports a concurrent append. */
    <T> T call(Work<T> work) {
        try {
            return transact(work);
        } catch (ConcurrentAppendException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * {@link #call} for client state, which a caller waits on: on PostgreSQL it gives up when no
     * connection comes within {@link #CLIENT_STATE_WAIT}, or no answer within
     * {@link #CLIENT_STATE_READ_TIMEOUT}. The pool keeps its own, longer timeout for the journal.
     *
     * <p>While the pool has no connection at all, as in an outage, it tries one itself: the pool
     * then waits between its attempts and allows each its own timeout, so it may connect again
     * well after the database is back, when a refresh token must be written at once.</p>
     */
    <T> T callSoon(Work<T> work) {
        if (pool == null) {
            return call(work);
        }
        if (closed) {
            throw new IllegalStateException("The " + description + " is closed");
        }
        boolean connected = pool.getHikariPoolMXBean().getTotalConnections() > 0;
        try (Connection c = within(CLIENT_STATE_WAIT, connected ? pool::getConnection
                : this::connect)) {
            // For this use only: the pool puts its own back when the connection returns
            c.setNetworkTimeout(Runnable::run, (int) CLIENT_STATE_READ_TIMEOUT.toMillis());
            return inTransaction(c, work);
        } catch (SQLException e) {
            throw failure(e);
        } catch (ConcurrentAppendException e) {
            throw new IllegalStateException(e.getMessage(), e);
        }
    }

    /**
     * The most client-state writes no caller waits on that may be in flight at once
     * ({@link io.ikanos.durable.store.ClientStateStore#backgroundWrites()}): half the pool, so
     * the journal keeps at least the other half, and none with a pool of 1, whose only connection
     * they would take. No limit on H2: its writes go to a local file, in turn with the journal's.
     */
    int backgroundWrites() {
        return pool == null ? Integer.MAX_VALUE : pool.getMaximumPoolSize() / 2;
    }

    /** A connection of its own, outside the pool, opened as the pool opens its connections. */
    Connection connect() throws SQLException {
        Properties properties = new Properties();
        properties.putAll(pool.getDataSourceProperties());
        if (pool.getUsername() != null) {
            properties.setProperty("user", pool.getUsername());
        }
        if (pool.getPassword() != null) {
            properties.setProperty("password", pool.getPassword());
        }
        properties.setProperty("loginTimeout", Long.toString(CLIENT_STATE_WAIT.toSeconds()));
        Connection connection = new org.postgresql.Driver().connect(pool.getJdbcUrl(), properties);
        connection.setAutoCommit(false);
        return connection;
    }

    /** Where a connection comes from. */
    @FunctionalInterface
    interface ConnectionSource {
        Connection get() throws SQLException;
    }

    /**
     * The connection {@code source} gives within {@code wait}. One that comes later is closed at
     * once, so it goes back to the pool and nothing is ever done with it.
     */
    static Connection within(Duration wait, ConnectionSource source) throws SQLException {
        CompletableFuture<Connection> pending = new CompletableFuture<>();
        Thread.ofVirtual().name("ikanos-client-state-connection").start(() -> {
            try {
                Connection connection = source.get();
                if (!pending.complete(connection)) {
                    connection.close();
                }
            } catch (SQLException | RuntimeException e) {
                pending.completeExceptionally(e);
            }
        });
        SQLException late;
        try {
            return pending.get(wait.toMillis(), TimeUnit.MILLISECONDS);
        } catch (ExecutionException e) {
            throw e.getCause() instanceof SQLException sql ? sql : new SQLException(e.getCause());
        } catch (TimeoutException e) {
            late = new SQLException("no connection within " + wait.toMillis() + " ms");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            late = new SQLException("interrupted while waiting for a connection");
        }
        if (!pending.completeExceptionally(late)) {
            // It came, or failed, just now
            pending.whenComplete((connection, failure) -> {
                if (connection != null) {
                    closeQuietly(connection);
                }
            });
        }
        throw late;
    }

    private static void closeQuietly(Connection connection) {
        try {
            connection.close();
        } catch (SQLException e) {
            // Nothing was done with it.
        }
    }

    /** The value of an H2 setting, such as {@code WRITE_DELAY}. */
    String setting(String name) {
        return call(c -> {
            try (PreparedStatement s = c.prepareStatement("SELECT SETTING_VALUE FROM "
                    + "INFORMATION_SCHEMA.SETTINGS WHERE SETTING_NAME = ?")) {
                s.setString(1, name);
                try (ResultSet rs = s.executeQuery()) {
                    return rs.next() ? rs.getString(1) : null;
                }
            }
        });
    }

    @Override
    public void close() {
        if (pool != null) {
            closed = true;
            pool.close();
            return;
        }
        lock.lock();
        try {
            if (closed) {
                return;
            }
            closed = true;
            connection.close();
        } catch (SQLException e) {
            throw failure(e);
        } finally {
            lock.unlock();
        }
    }

    private static void rollback(Connection c) {
        try {
            c.rollback();
        } catch (SQLException e) {
            // The original failure is the one to report.
        }
    }

    private IllegalStateException failure(SQLException e) {
        return new IllegalStateException(description + ": " + e.getMessage(), e);
    }

    // Migrations

    private void migrate() {
        call(c -> {
            if (dialect == JdbcDialect.POSTGRES) {
                // Held until this transaction ends: replicas starting together migrate in turn.
                try (PreparedStatement s = c.prepareStatement("SELECT pg_advisory_xact_lock(?)")) {
                    s.setLong(1, MIGRATION_LOCK);
                    s.execute();
                }
            }
            try (Statement s = c.createStatement()) {
                s.execute("CREATE TABLE IF NOT EXISTS store_meta (name VARCHAR(64) PRIMARY KEY, "
                        + "val VARCHAR(255) NOT NULL)");
            }
            List<String> migrations = dialect.migrations();
            int latest = migrations.size();
            int current = meta(c, SCHEMA_KEY).map(Integer::parseInt).orElse(0);
            if (current > latest) {
                throw new IllegalStateException("The " + description + " has schema version "
                        + current + ", newer than this Ikanos supports (" + latest
                        + "): use the Ikanos version that wrote it");
            }
            String running = null;
            if (dialect == JdbcDialect.H2) {
                running = h2Version(c);
                Optional<String> recorded = meta(c, H2_KEY);
                if (recorded.isPresent() && !minor(recorded.get()).equals(minor(running))) {
                    throw new IllegalStateException("The " + description + " was written by H2 "
                            + recorded.get() + ", and this Ikanos runs H2 " + running
                            + ": another minor version may not read the file. Use the Ikanos "
                            + "version that wrote it, or export and re-create the store");
                }
            }
            for (int version = current + 1; version <= latest; version++) {
                runScript(c, migrations.get(version - 1));
            }
            putMeta(c, SCHEMA_KEY, Integer.toString(latest));
            if (running != null) {
                putMeta(c, H2_KEY, running);
            }
            return null;
        });
    }

    private static void runScript(Connection c, String script) throws SQLException {
        String sql;
        try (InputStream in = JdbcDatabase.class.getResourceAsStream(script)) {
            if (in == null) {
                throw new IllegalStateException("Missing migration script " + script);
            }
            sql = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read migration script " + script, e);
        }
        try (Statement s = c.createStatement()) {
            for (String statement : sql.split(";")) {
                String trimmed = stripComments(statement).trim();
                if (!trimmed.isEmpty()) {
                    s.execute(trimmed);
                }
            }
        }
    }

    private static String stripComments(String statement) {
        StringBuilder out = new StringBuilder();
        for (String line : statement.split("\n")) {
            if (!line.trim().startsWith("--")) {
                out.append(line).append('\n');
            }
        }
        return out.toString();
    }

    private static String h2Version(Connection c) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT H2VERSION()")) {
            rs.next();
            return rs.getString(1);
        }
    }

    static String minor(String version) {
        String[] parts = version.split("\\.");
        return parts.length >= 2 ? parts[0] + "." + parts[1] : version;
    }

    private static Optional<String> meta(Connection c, String name) throws SQLException {
        try (PreparedStatement s = c.prepareStatement("SELECT val FROM store_meta WHERE name = ?")) {
            s.setString(1, name);
            try (ResultSet rs = s.executeQuery()) {
                return rs.next() ? Optional.of(rs.getString(1)) : Optional.empty();
            }
        }
    }

    private void putMeta(Connection c, String name, String value) throws SQLException {
        try (PreparedStatement s = c.prepareStatement(
                dialect.upsert("store_meta", List.of("name"), "name", "val"))) {
            s.setString(1, name);
            s.setString(2, value);
            s.executeUpdate();
        }
    }

    // Column helpers shared by the stores

    /** The time of this transaction: {@code clock}'s, or the database's {@code now()} if null. */
    static Instant timeOf(Connection c, Clock clock) throws SQLException {
        if (clock != null) {
            return clock.instant();
        }
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery("SELECT now()")) {
            rs.next();
            return getInstant(rs, 1);
        }
    }

    static void setInstant(PreparedStatement s, int index, Instant instant) throws SQLException {
        if (instant == null) {
            s.setObject(index, null);
        } else {
            s.setObject(index, instant.atOffset(ZoneOffset.UTC));
        }
    }

    static Instant getInstant(ResultSet rs, int index) throws SQLException {
        OffsetDateTime value = rs.getObject(index, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }

    static Instant getInstant(ResultSet rs, String column) throws SQLException {
        OffsetDateTime value = rs.getObject(column, OffsetDateTime.class);
        return value == null ? null : value.toInstant();
    }
}
