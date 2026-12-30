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

import java.io.PrintWriter;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.sql.SQLNonTransientConnectionException;
import java.sql.SQLTransientConnectionException;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.IdentityHashMap;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.logging.Logger;
import javax.sql.DataSource;

/**
 * Opens each connection of a pool with a token asked for at that moment.
 *
 * <p>The token goes from the {@link SqlTokenSource} to the driver's properties and nowhere else:
 * HikariCP, which logs its configuration and its failures, never holds it, and an exception of
 * the driver that quotes it is replaced.</p>
 */
final class SqlTokenDataSource implements DataSource, AutoCloseable {

    /** The property of mssql-jdbc that takes a token; the driver refuses it in a URL. */
    private static final String ACCESS_TOKEN = "accessToken";

    /** Long enough to be the signature of a token, never a host or a user name. */
    private static final int TAIL = 32;

    private final Driver driver;
    private final SqlTokenTarget target;
    private final String username;
    private final String type;
    private final SqlTokenSource tokens;
    private final long tokenWaitMillis;
    private FutureTask<String> running;
    private volatile NoTokenException withoutToken;

    /** @param tokenWaitMillis how long a new connection waits for its token */
    SqlTokenDataSource(Driver driver, SqlTokenTarget target, String username, String type,
            SqlTokenSource tokens, long tokenWaitMillis) {
        this.driver = driver;
        this.target = target;
        this.username = username;
        this.type = type;
        this.tokens = tokens;
        this.tokenWaitMillis = tokenWaitMillis;
    }

    /** No connection could be tried: the cloud gave no token. It has no SQLState. */
    static final class NoTokenException extends SQLException {

        private static final long serialVersionUID = 1L;

        NoTokenException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @Override
    public Connection getConnection() throws SQLException {
        String token;
        try {
            token = token();
            withoutToken = null;
        } catch (NoTokenException e) {
            withoutToken = e;
            throw e;
        }
        Properties login = new Properties();
        login.putAll(target.properties());
        if ("sqlserver".equals(target.driver())) {
            // The token names the user, and mssql-jdbc refuses a user name beside it
            login.setProperty(ACCESS_TOKEN, token);
        } else {
            login.setProperty("user", username);
            login.setProperty("password", token);
        }
        Connection connection;
        try {
            connection = driver.connect(target.url(), login);
        } catch (SQLException e) {
            if (quotes(e, token)) {
                throw new SQLNonTransientConnectionException("The login failed; the message of the"
                        + " driver is withheld, as it quotes the token", e.getSQLState(),
                        e.getErrorCode());
            }
            throw e;
        } catch (RuntimeException e) {
            if (quotes(e, token)) {
                throw new SQLNonTransientConnectionException("The driver failed with "
                        + e.getClass().getName() + "; its message is withheld, as it quotes the"
                        + " token");
            }
            throw e;
        }
        if (connection == null) {
            throw new SQLNonTransientConnectionException(
                    "the driver does not accept connection.url");
        }
        return connection;
    }

    /**
     * Ask for a token, for less time than a call waits for a connection: the call then gets the
     * reason. A request that is still running is joined by the next attempt, not started again.
     */
    private String token() throws NoTokenException {
        FutureTask<String> request;
        synchronized (this) {
            if (running == null || running.isDone()) {
                running = new FutureTask<>(tokens::token);
                Thread.ofVirtual().name("ikanos-sql-token").start(running);
            }
            request = running;
        }
        String token;
        try {
            token = request.get(tokenWaitMillis, TimeUnit.MILLISECONDS);
        } catch (TimeoutException e) {
            throw new NoTokenException(type + ": no token after " + tokenWaitMillis
                    + " ms; pool.connectionTimeoutMs sets how long a call waits", null);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new NoTokenException(type + ": interrupted while waiting for a token", null);
        } catch (CancellationException e) {
            throw new NoTokenException(type + ": the login is closed", null);
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            throw new NoTokenException(type + ": " + (cause instanceof SqlTokenException
                    ? cause.getMessage()
                    : "the token request failed with " + cause.getClass().getName()), cause);
        }
        if (token == null || token.isEmpty()) {
            throw new NoTokenException(type + ": the token is empty", null);
        }
        return token;
    }

    /**
     * @param e what the pool answered a call that got no connection in time
     * @return the same, with the reason when the pool does not have it: the last attempt got no
     *     token
     */
    SQLException explained(SQLTransientConnectionException e) {
        NoTokenException last = withoutToken;
        return last == null || e.getCause() != null ? e
                : new SQLTransientConnectionException(e.getMessage(), e.getSQLState(), last);
    }

    /** @return whether a message of {@code e}, or of an exception it leads to, holds the token */
    static boolean quotes(Throwable e, String token) {
        String encoded = URLEncoder.encode(token, StandardCharsets.UTF_8);
        String tail = token.length() > TAIL ? token.substring(token.length() - TAIL) : token;
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        Deque<Throwable> left = new ArrayDeque<>();
        left.add(e);
        while (!left.isEmpty()) {
            Throwable one = left.poll();
            if (!seen.add(one)) {
                continue;
            }
            String text = String.valueOf(one);
            if (text.contains(token) || text.contains(encoded) || text.contains(tail)) {
                return true;
            }
            if (one.getCause() != null) {
                left.add(one.getCause());
            }
            Collections.addAll(left, one.getSuppressed());
            if (one instanceof SQLException sql && sql.getNextException() != null) {
                left.add(sql.getNextException());
            }
        }
        return false;
    }

    @Override
    public void close() {
        synchronized (this) {
            if (running != null) {
                running.cancel(true);
            }
        }
        tokens.close();
    }

    /** What HikariCP logs of the pool's source: the database, never a credential. */
    @Override
    public String toString() {
        return type + " login to " + target.driver() + "://" + target.host();
    }

    @Override
    public Connection getConnection(String user, String password) throws SQLException {
        throw new SQLFeatureNotSupportedException("a cloud login takes no user and password");
    }

    @Override
    public PrintWriter getLogWriter() {
        return null;
    }

    @Override
    public void setLogWriter(PrintWriter out) {
        // the driver keeps its own logging
    }

    /** Where the drivers read it, as HikariCP does for a JDBC URL. */
    @Override
    public void setLoginTimeout(int seconds) {
        DriverManager.setLoginTimeout(seconds);
    }

    @Override
    public int getLoginTimeout() {
        return DriverManager.getLoginTimeout();
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        return driver.getParentLogger();
    }

    @Override
    public <T> T unwrap(Class<T> wanted) throws SQLException {
        throw new SQLException("not a wrapper");
    }

    @Override
    public boolean isWrapperFor(Class<?> wanted) {
        return false;
    }
}
