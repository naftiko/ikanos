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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ServiceLoader;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.awssdk.auth.credentials.AwsBasicCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentials;
import software.amazon.awssdk.auth.credentials.AwsCredentialsProvider;
import software.amazon.awssdk.auth.credentials.AwsSessionCredentials;
import software.amazon.awssdk.core.exception.SdkClientException;
import software.amazon.awssdk.utils.SdkAutoCloseable;
import io.ikanos.engine.consumes.sql.SqlTokenException;
import io.ikanos.engine.consumes.sql.SqlTokenProvider;
import io.ikanos.engine.consumes.sql.SqlTokenRequest;
import io.ikanos.engine.consumes.sql.SqlTokenSource;

class AwsSqlTokenProviderTest {

    private static final String HOST = "db.abc123.eu-west-1.rds.amazonaws.com";

    private static SqlTokenRequest request(String driver, String host, String region) {
        return new SqlTokenRequest(driver, host, 5432, "app", region, null, null);
    }

    private static AwsSqlTokenProvider provider(AwsCredentialsProvider chain) {
        return new AwsSqlTokenProvider(() -> chain);
    }

    @Test
    void serviceLoaderShouldFindTheProvider() {
        assertTrue(ServiceLoader.load(SqlTokenProvider.class).stream()
                .anyMatch(provider -> provider.type() == AwsSqlTokenProvider.class));
        assertEquals("awsCredentialChain", new AwsSqlTokenProvider().type());
    }

    @Test
    void tokenShouldBeAConnectRequestSignedForTheDatabase() throws Exception {
        AwsCredentialsProvider chain = () -> AwsSessionCredentials.create("AKIDEXAMPLE",
                "not-a-real-key", "session/value");

        String token = provider(chain).open(request("postgresql", HOST, null)).token();

        assertTrue(token.startsWith(HOST + ":5432/?"), token);
        assertTrue(token.contains("Action=connect"), token);
        assertTrue(token.contains("DBUser=app"), token);
        assertTrue(token.contains("X-Amz-Expires=900"), token);
        assertTrue(token.matches(
                ".*X-Amz-Credential=AKIDEXAMPLE%2F\\d{8}%2Feu-west-1%2Frds-db%2Faws4_request.*"),
                token);
        assertTrue(token.contains("X-Amz-Security-Token=session%2Fvalue"), token);
        assertTrue(token.matches(".*X-Amz-Signature=[0-9a-f]{64}.*"), token);
        assertFalse(token.contains("not-a-real-key"));
    }

    @ParameterizedTest
    @CsvSource({
        "db.abc123.eu-west-1.rds.amazonaws.com, , eu-west-1",
        "c.cluster-ro-abc123.us-east-2.rds.amazonaws.com, , us-east-2",
        "p.proxy-abc123.us-gov-west-1.rds.amazonaws.com, , us-gov-west-1",
        "db.abc123.rds.cn-north-1.amazonaws.com.cn, , cn-north-1",
        "db.abc123.eu-west-1.rds.amazonaws.com, eu-west-3, eu-west-3",
        "10.0.0.4, eu-west-3, eu-west-3"})
    void regionShouldBeTheDeclaredOneElseTheHosts(String host, String declared, String expected) {
        assertEquals(expected, AwsSqlTokenProvider.region(request("mysql", host, declared)));
    }

    @ParameterizedTest
    @ValueSource(strings = {"db.example.com", "eu-west-1.rds.amazonaws.com.example.com"})
    void checkShouldAskForARegionTheHostDoesNotName(String host) {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new AwsSqlTokenProvider().check(request("mariadb", host, null)))
                .getMessage().contains("needs a region"));
    }

    @Test
    void checkShouldRefuseSqlServer() {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> new AwsSqlTokenProvider().check(request("sqlserver", HOST, null)))
                .getMessage().contains("no IAM database authentication for sqlserver"));
    }

    @Test
    void tokenShouldFollowTheChainAndReportItsFailure() throws Exception {
        AtomicBoolean down = new AtomicBoolean(true);
        SqlTokenSource source = provider(() -> {
            if (down.get()) {
                throw SdkClientException.create("no credentials");
            }
            return AwsBasicCredentials.create("AKIDEXAMPLE", "not-a-real-key");
        }).open(request("mysql", HOST, null));

        SqlTokenException failed = assertThrows(SqlTokenException.class, source::token);

        assertEquals("the AWS credential chain gave no usable credentials", failed.getMessage());
        assertInstanceOf(SdkClientException.class, failed.getCause());
        down.set(false);
        assertTrue(source.token().contains("X-Amz-Signature="));
    }

    @Test
    void closeShouldCloseTheChain() {
        class Chain implements AwsCredentialsProvider, SdkAutoCloseable {
            boolean closed;

            @Override
            public AwsCredentials resolveCredentials() {
                throw SdkClientException.create("unused");
            }

            @Override
            public void close() {
                closed = true;
            }
        }
        Chain chain = new Chain();

        provider(chain).open(request("mysql", HOST, null)).close();

        assertTrue(chain.closed);
    }
}
