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

import java.sql.Driver;
import java.util.Map;
import io.ikanos.spec.consumes.sql.SqlAuthenticationSpec;

/**
 * The cloud login of one {@code sql} entry, checked when the capability loads: the provider that
 * gives its tokens and the database they are sent to.
 */
final class SqlTokenLogin {

    private final SqlTokenProvider provider;
    private final SqlTokenRequest request;
    private final SqlTokenTarget target;
    private final String driverClassName;

    private SqlTokenLogin(SqlTokenProvider provider, SqlTokenRequest request,
            SqlTokenTarget target, String driverClassName) {
        this.provider = provider;
        this.request = request;
        this.target = target;
        this.driverClassName = driverClassName;
    }

    /**
     * The resolved values of a connection.
     *
     * @param password {@code connection.password}, which must be absent
     * @param callTimeoutSeconds the longest time a procedure may take
     */
    record Connection(String url, String username, String password,
            Map<String, String> properties, String driverClassName, int callTimeoutSeconds) {
    }

    /**
     * @param authentication the declaration, with its placeholders resolved
     * @throws IllegalArgumentException when the entry cannot sign in with a token safely
     */
    static SqlTokenLogin of(String namespace, SqlAuthenticationSpec authentication,
            Connection connection, Iterable<SqlTokenProvider> providers) {
        String where = "consumes type sql '" + namespace + "' connection.authentication";
        String type = authentication.getType();
        SqlTokenProvider provider = SqlTokenProviders.find(where, type, providers);
        where = where + " " + type;
        if (connection.password() != null) {
            throw new IllegalArgumentException(where + " replaces connection.password: remove it");
        }
        if (connection.username() == null || connection.username().isBlank()) {
            throw new IllegalArgumentException(where + " requires connection.username");
        }
        only(where, "region", authentication.getRegion(), SqlAuthenticationSpec.AWS, type);
        only(where, "service", authentication.getService(), SqlAuthenticationSpec.GCP, type);
        only(where, "clientId", authentication.getClientId(), SqlAuthenticationSpec.AZURE, type);
        // A Cloud SQL instance has a certificate authority of its own by default, whose
        // certificate names no host: checking the authority then checks the server. The other
        // authorities sign for more than one server, so there the host name must be checked: the
        // ones of AWS and Azure, and the shared one a Cloud SQL instance may use instead. Google
        // documents nothing in its certificate that tells the shared one, so it cannot be refused
        // here. AlloyDB documents no authority check for direct connections.
        boolean ownAuthority = SqlAuthenticationSpec.GCP.equals(type)
                && !SqlAuthenticationSpec.SERVICE_ALLOY_DB.equals(authentication.getService());
        SqlTokenTarget target = SqlTokenTarget.of(where, connection.url(),
                connection.properties(), ownAuthority,
                connection.callTimeoutSeconds());
        SqlTokenRequest request = new SqlTokenRequest(target.driver(), target.host(),
                target.port(), connection.username(), authentication.getRegion(),
                authentication.getService(), authentication.getClientId());
        try {
            provider.check(request);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(where + " " + e.getMessage(), e);
        }
        return new SqlTokenLogin(provider, request, target, connection.driverClassName());
    }

    private static void only(String where, String field, String value, String owner,
            String type) {
        if (value != null && !owner.equals(type)) {
            throw new IllegalArgumentException(where + " takes no " + field + ": it belongs to "
                    + owner);
        }
        if (value != null && value.isBlank()) {
            throw new IllegalArgumentException(where + " " + field + " is empty");
        }
    }

    SqlTokenTarget target() {
        return target;
    }

    /**
     * Open the source of tokens and the connections made with them.
     *
     * @param connectionTimeoutMillis how long a call waits for a connection of the pool
     * @throws IllegalStateException when no driver, or one that does not check the server as
     *     told, would get the tokens; none is asked for then
     */
    SqlTokenDataSource open(long connectionTimeoutMillis) {
        Driver driver = SqlTokenDriver.of(target.driver()).find(target.url(), driverClassName);
        // What is left of the wait is for the login itself, and for the pool to report a failure
        return new SqlTokenDataSource(driver, target, request.username(), provider.type(),
                provider.open(request), connectionTimeoutMillis * 3 / 4);
    }
}
