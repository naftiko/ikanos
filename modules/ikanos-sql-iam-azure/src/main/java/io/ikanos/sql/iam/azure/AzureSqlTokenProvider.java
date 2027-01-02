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
package io.ikanos.sql.iam.azure;

import java.util.function.UnaryOperator;
import com.azure.core.credential.AccessToken;
import com.azure.core.credential.TokenCredential;
import com.azure.core.credential.TokenRequestContext;
import com.azure.core.util.Configuration;
import com.azure.identity.AzureAuthorityHosts;
import com.azure.identity.DefaultAzureCredentialBuilder;
import io.ikanos.engine.consumes.sql.SqlTokenException;
import io.ikanos.engine.consumes.sql.SqlTokenProvider;
import io.ikanos.engine.consumes.sql.SqlTokenRequest;
import io.ikanos.engine.consumes.sql.SqlTokenSource;
import io.ikanos.spec.consumes.sql.SqlAuthenticationSpec;

/**
 * Microsoft Entra tokens for Azure Database for PostgreSQL and MySQL and for Azure SQL.
 *
 * <p>The identity is the environment's: a service principal in {@code AZURE_*} variables, a
 * workload identity, then a managed identity, the production part of Azure's default chain. The
 * developer credentials of that chain (the Azure CLI and others) are tried only when the operator
 * asks for them with {@code AZURE_TOKEN_CREDENTIALS}. The library caches the token and renews it
 * before it expires.</p>
 */
public class AzureSqlTokenProvider implements SqlTokenProvider {

    private static final String CHAIN = "AZURE_TOKEN_CREDENTIALS";
    private static final String PUBLIC = "windows.net";
    private static final String GOVERNMENT = "usgovcloudapi.net";
    private static final String CHINA = "chinacloudapi.cn";

    private final UnaryOperator<DefaultAzureCredentialBuilder> setup;
    private final Configuration environment;

    public AzureSqlTokenProvider() {
        this(UnaryOperator.identity(), Configuration.getGlobalConfiguration());
    }

    AzureSqlTokenProvider(UnaryOperator<DefaultAzureCredentialBuilder> setup,
            Configuration environment) {
        this.setup = setup;
        this.environment = environment;
    }

    @Override
    public String type() {
        return SqlAuthenticationSpec.AZURE;
    }

    /** Every driver the engine accepts has an Azure service; the scope follows from it. */
    @Override
    public void check(SqlTokenRequest request) {
        scope(request);
    }

    /** @return the cloud the database is in, from its host name: the public one by default */
    static String cloud(String host) {
        return host.endsWith("." + GOVERNMENT) ? GOVERNMENT
                : host.endsWith("." + CHINA) ? CHINA : PUBLIC;
    }

    /**
     * The scopes of PostgreSQL and MySQL are the ones Microsoft gives in the {@code
     * ossrdbms_resource_id} of its cloud endpoints (Azure CLI documentation, azure-cli-endpoints)
     * and in {@code AccessTokenResolverOptions} of its Azure SDK for Java, for the public,
     * Government and China clouds.
     *
     * @return the scope of the database service, which no other Azure API accepts
     */
    static String scope(SqlTokenRequest request) {
        String service = "sqlserver".equals(request.driver()) ? "" : "ossrdbms-aad.";
        return "https://" + service + "database." + cloud(request.host()) + "/.default";
    }

    /** @return the Entra authority of a sovereign cloud, else {@code null}: the library's choice */
    static String authority(String host) {
        return switch (cloud(host)) {
            case GOVERNMENT -> AzureAuthorityHosts.AZURE_GOVERNMENT;
            case CHINA -> AzureAuthorityHosts.AZURE_CHINA;
            default -> null;
        };
    }

    @Override
    public SqlTokenSource open(SqlTokenRequest request) {
        Configuration configuration = environment.clone();
        if (!configuration.contains(CHAIN)) {
            configuration.put(CHAIN, "prod");
        }
        DefaultAzureCredentialBuilder builder =
                new DefaultAzureCredentialBuilder().configuration(configuration);
        if (request.clientId() != null) {
            builder.managedIdentityClientId(request.clientId())
                    .workloadIdentityClientId(request.clientId());
        }
        String authority = authority(request.host());
        if (authority != null) {
            builder.authorityHost(authority);
        }
        TokenCredential credential = setup.apply(builder).build();
        TokenRequestContext context = new TokenRequestContext().addScopes(scope(request));
        return new SqlTokenSource() {
            @Override
            public String token() throws SqlTokenException {
                try {
                    AccessToken token = credential.getTokenSync(context);
                    return token == null ? null : token.getToken();
                } catch (RuntimeException e) {
                    throw new SqlTokenException(
                            "no Azure identity gave a Microsoft Entra token", e);
                }
            }

            @Override
            public void close() {
                // the credential holds no thread or connection of its own
            }
        };
    }
}
