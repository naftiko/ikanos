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
package io.ikanos.sql.iam.aws;

import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.ikanos.engine.consumes.sql.SqlTokenException;
import io.ikanos.engine.consumes.sql.SqlTokenProvider;
import io.ikanos.engine.consumes.sql.SqlTokenRequest;
import io.ikanos.engine.consumes.sql.SqlTokenSource;
import io.ikanos.spec.consumes.sql.SqlAuthenticationSpec;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.DefaultCredentialsProvider;
import software.amazon.awssdk.core.exception.SdkException;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.rds.RdsUtilities;
import software.amazon.awssdk.utils.SdkAutoCloseable;

/**
 * IAM database authentication tokens of Amazon RDS and Aurora, signed with the standard AWS
 * credential chain.
 *
 * <p>A token is a presigned {@code rds-db:connect} request (Signature Version 4) for one host,
 * port and user, valid for 15 minutes. It is computed here, without a call to AWS, so each login
 * gets its own; the SDK caches the credentials it is signed with and renews temporary ones before
 * they expire.</p>
 */
public class AwsSqlTokenProvider implements SqlTokenProvider {

    private static final Set<String> DRIVERS = Set.of("postgresql", "mysql", "mariadb");

    /** {@code <name>.<id>.<region>.rds.amazonaws.com}, instance, cluster and proxy alike. */
    private static final Pattern RDS_HOST =
            Pattern.compile(".+\\.([a-z]{2}(?:-[a-z]+)+-[0-9]+)\\.rds\\.amazonaws\\.com");

    /** In China, {@code <name>.<id>.rds.<region>.amazonaws.com.cn}. */
    private static final Pattern RDS_CHINA_HOST =
            Pattern.compile(".+\\.rds\\.(cn-[a-z]+-[0-9]+)\\.amazonaws\\.com\\.cn");

    private final Supplier<AwsCredentialsProvider> credentials;

    public AwsSqlTokenProvider() {
        this(() -> DefaultCredentialsProvider.builder().build());
    }

    AwsSqlTokenProvider(Supplier<AwsCredentialsProvider> credentials) {
        this.credentials = credentials;
    }

    @Override
    public String type() {
        return SqlAuthenticationSpec.AWS;
    }

    @Override
    public void check(SqlTokenRequest request) {
        if (!DRIVERS.contains(request.driver())) {
            throw new IllegalArgumentException("signs in to PostgreSQL, MySQL and MariaDB only:"
                    + " Amazon RDS has no IAM database authentication for " + request.driver());
        }
        region(request);
    }

    /** @return the region the token is signed for: the declared one, else the host name's */
    static String region(SqlTokenRequest request) {
        if (request.region() != null) {
            return request.region();
        }
        for (Pattern pattern : new Pattern[] {RDS_HOST, RDS_CHINA_HOST}) {
            Matcher host = pattern.matcher(request.host());
            if (host.matches()) {
                return host.group(1);
            }
        }
        throw new IllegalArgumentException("needs a region: the host of connection.url is not an"
                + " RDS endpoint that names one");
    }

    @Override
    public SqlTokenSource open(SqlTokenRequest request) {
        AwsCredentialsProvider chain = credentials.get();
        RdsUtilities rds = RdsUtilities.builder().region(Region.of(region(request)))
                .credentialsProvider(chain).build();
        return new SqlTokenSource() {
            @Override
            public String token() throws SqlTokenException {
                try {
                    return rds.generateAuthenticationToken(token -> token.hostname(request.host())
                            .port(request.port()).username(request.username()));
                } catch (SdkException e) {
                    throw new SqlTokenException(
                            "the AWS credential chain gave no usable credentials", e);
                }
            }

            @Override
            public void close() {
                if (chain instanceof SdkAutoCloseable closeable) {
                    closeable.close();
                }
            }
        };
    }
}
