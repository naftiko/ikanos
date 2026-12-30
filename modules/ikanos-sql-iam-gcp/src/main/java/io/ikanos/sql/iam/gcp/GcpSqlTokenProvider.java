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

import java.io.IOException;
import java.util.List;
import java.util.Set;
import com.google.auth.oauth2.AccessToken;
import com.google.auth.oauth2.GoogleCredentials;
import io.ikanos.engine.consumes.sql.SqlTokenException;
import io.ikanos.engine.consumes.sql.SqlTokenProvider;
import io.ikanos.engine.consumes.sql.SqlTokenRequest;
import io.ikanos.engine.consumes.sql.SqlTokenSource;
import io.ikanos.spec.consumes.sql.SqlAuthenticationSpec;

/**
 * IAM database authentication tokens of Google Cloud SQL, from the application default credentials.
 *
 * <p>The token is an OAuth 2.0 access token limited to the login scope of the service, the one
 * Google's own connectors ask for, so the database never holds a token that opens other Google
 * APIs. The library caches it and renews it on the thread that asks, shortly before it expires; it
 * never returns one with less than three minutes left. The gcloud credentials of a user cannot be
 * limited: their token keeps the scopes the user consented to.</p>
 *
 * <p>AlloyDB is not supported: a direct connection to it cannot check the server's certificate, by
 * <a href="https://docs.cloud.google.com/alloydb/docs/choose-alloydb-connectivity">Google's
 * documentation</a>, and a token goes only to a server that was checked.</p>
 */
public class GcpSqlTokenProvider implements SqlTokenProvider {

    static final String SCOPE = "https://www.googleapis.com/auth/sqlservice.login";

    private static final Set<String> DRIVERS = Set.of("postgresql", "mysql", "mariadb");

    /** The DNS names Google gives AlloyDB instances. One reached by address cannot be told. */
    private static final List<String> ALLOY_DB_DOMAINS =
            List.of(".alloydb.goog", ".alloydb-psc.goog");

    /** Where the unscoped credentials come from. */
    @FunctionalInterface
    interface Credentials {
        GoogleCredentials get() throws IOException;
    }

    private final Credentials credentials;

    public GcpSqlTokenProvider() {
        this(GoogleCredentials::getApplicationDefault);
    }

    GcpSqlTokenProvider(Credentials credentials) {
        this.credentials = credentials;
    }

    @Override
    public String type() {
        return SqlAuthenticationSpec.GCP;
    }

    @Override
    public void check(SqlTokenRequest request) {
        String host = request.host().endsWith(".")
                ? request.host().substring(0, request.host().length() - 1) : request.host();
        if (ALLOY_DB_DOMAINS.stream().anyMatch(host::endsWith)) {
            throw new IllegalArgumentException("does not support AlloyDB: a direct connection to"
                    + " it cannot check the server's certificate, which a token needs");
        }
        if (!DRIVERS.contains(request.driver())) {
            throw new IllegalArgumentException("signs in to PostgreSQL and MySQL on Cloud SQL"
                    + " only, not with the " + request.driver() + " driver");
        }
    }

    @Override
    public SqlTokenSource open(SqlTokenRequest request) {
        return new Tokens(credentials, SCOPE);
    }

    private static final class Tokens implements SqlTokenSource {

        private final Credentials credentials;
        private final String scope;
        private GoogleCredentials scoped;

        Tokens(Credentials credentials, String scope) {
            this.credentials = credentials;
            this.scope = scope;
        }

        @Override
        public String token() throws SqlTokenException {
            try {
                GoogleCredentials current = scoped();
                current.refreshIfExpired();
                AccessToken token = current.getAccessToken();
                return token == null ? null : token.getTokenValue();
            } catch (IOException e) {
                throw new SqlTokenException(
                        "the application default credentials gave no access token", e);
            }
        }

        /** Found on the first login, so that a missing credential does not stop the start. */
        private synchronized GoogleCredentials scoped() throws IOException {
            if (scoped == null) {
                scoped = credentials.get().createScoped(List.of(scope));
            }
            return scoped;
        }

        @Override
        public void close() {
            // the credentials hold no thread or connection
        }
    }
}
