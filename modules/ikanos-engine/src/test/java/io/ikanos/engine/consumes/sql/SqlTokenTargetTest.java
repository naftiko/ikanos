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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

/** Where a token may be sent: one host, over TLS that checks it. */
class SqlTokenTargetTest {

    private static SqlTokenTarget target(String url, Map<String, String> properties) {
        return SqlTokenTarget.of("here", url, properties, false, 30);
    }

    private static String refusal(String url, Map<String, String> properties) {
        return assertThrows(IllegalArgumentException.class, () -> target(url, properties))
                .getMessage();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "jdbc:postgresql://db.example.com/erp | sslmode | verify-full",
        "jdbc:postgresql://db.example.com/erp | gssEncMode | disable",
        "jdbc:mysql://db.example.com/erp | sslMode | VERIFY_IDENTITY",
        "jdbc:mysql://db.example.com/erp | socketTimeout | 35000",
        "jdbc:mariadb://db.example.com/erp | sslMode | verify-full",
        "jdbc:mariadb://db.example.com/erp | permitRedirect | false",
        "jdbc:mariadb://db.example.com/erp | socketTimeout | 35000",
        "jdbc:sqlserver://db.example.com;databaseName=erp | encrypt | true",
        "jdbc:sqlserver://db.example.com;databaseName=erp | trustServerCertificate | false"})
    void ofShouldCheckTheServerByDefault(String url, String property, String value) {
        assertEquals(value, target(url, Map.of()).properties().get(property));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "jdbc:postgresql://db.example.com/erp?sslmode=require",
        "jdbc:postgresql://db.example.com/erp?sslmode=disable",
        "jdbc:postgresql://db.example.com/erp?SSLMODE=disable",
        "jdbc:postgresql://db.example.com/erp?ssl%6Dode=disable",
        "jdbc:postgresql://db.example.com/erp?ssl=false",
        "jdbc:postgresql://db.example.com/erp?gssEncMode=require",
        "jdbc:postgresql://db.example.com/erp?sslmode=verify-ca",
        "jdbc:mysql://db.example.com/erp?sslMode=REQUIRED",
        "jdbc:mysql://db.example.com/erp?useSSL=false",
        "jdbc:mysql://db.example.com/erp?verifyServerCertificate=false",
        "jdbc:mariadb://db.example.com/erp?sslMode=trust",
        "jdbc:mariadb://db.example.com/erp?useSsl=true&trustServerCertificate=true",
        "jdbc:mariadb://db.example.com/erp?permitRedirect=true",
        "jdbc:sqlserver://db.example.com;encrypt=false",
        "jdbc:sqlserver://db.example.com;encrypt=optional",
        "jdbc:sqlserver://db.example.com;Trust{x=1;trustServerCertificate=true",
        "jdbc:sqlserver://db.example.com;trustServerCertificate={true}"})
    void ofShouldRefuseAUrlThatWeakensTls(String url) {
        String message = refusal(url, Map.of());

        assertTrue(message.startsWith("here "), message);
        assertFalse(message.contains("db.example.com"), message);
    }

    @Test
    void ofShouldRefuseAPropertyThatWeakensTls() {
        assertTrue(refusal("jdbc:postgresql://db.example.com/erp", Map.of("SslMode", "prefer"))
                .contains("'SslMode'"));
        assertTrue(refusal("jdbc:postgresql://db.example.com/erp", Map.of("sslmode", "prefer"))
                .contains("'sslmode' must be verify-full"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "jdbc:sqlserver://db.example.com;fips=true | fips",
        "jdbc:sqlserver://db.example.com;hostNameInCertificate=x | hostNameInCertificate",
        "jdbc:sqlserver://db.example.com;serverCertificate=/x.pem | serverCertificate",
        "jdbc:sqlserver://db.example.com;multiSubnetFailover=true | multiSubnetFailover",
        "jdbc:sqlserver://db.example.com;tru\u017FtServerCertificate=true | tru\u017FtServerCertificate",
        "jdbc:mariadb://db.example.com/erp?pool=true | pool",
        "jdbc:mariadb://db.example.com/erp?credentialType=AWS-IAM | credentialType",
        "jdbc:mariadb://db.example.com/erp?\u017F\u017FlMode=trust | \u017F\u017FlMode",
        "jdbc:mysql://db.example.com/erp?u%C5%BFeSSL=false | u\u017FeSSL",
        "jdbc:mysql://db.example.com/erp?socksProxyHost=x | socksProxyHost",
        "jdbc:mysql://db.example.com/erp?paranoid=false | paranoid",
        "jdbc:postgresql://db.example.com/erp?channelBinding=disable | channelBinding",
        "jdbc:postgresql://db.example.com/erp?applicationname=x | applicationname",
        "jdbc:postgresql://db.example.com/erp?noSuchSetting | noSuchSetting"})
    void ofShouldRefuseASettingThatIsNotListed(String url, String setting) {
        String message = refusal(url, Map.of());

        assertTrue(message.startsWith("here does not accept the '" + setting + "' setting: with a"
                + " token, the "), message);
        String base = url.split("[?;]")[0];
        assertEquals(message, refusal(base, Map.of(setting, "x")));
    }

    @Test
    void ofShouldHandEachSettingUnderTheNameOfTheDriver() {
        Map<String, String> properties = target("jdbc:sqlserver://db.example.com; DATABASE = {a;b} "
                + ";ApplicationName= x ;TRUSTSTORE=/t", Map.of("app", "other")).properties();

        assertEquals(Map.of("databaseName", "a;b", "applicationName", "x", "trustStore", "/t",
                "encrypt", "true", "trustServerCertificate", "false"), properties);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "jdbc:postgresql://db.example.com/erp?host=evil.example.com",
        "jdbc:postgresql://db.example.com/erp?PGHOST=evil.example.com",
        "jdbc:postgresql://db.example.com/erp?service=other",
        "jdbc:postgresql://a.example.com,b.example.com/erp",
        "jdbc:postgresql:erp",
        "jdbc:postgresql:///erp",
        "jdbc:postgresql://u:p@db.example.com/erp",
        "jdbc:mysql://(host=db.example.com,port=3306)/erp",
        "jdbc:mysql:replication://a.example.com,b.example.com/erp",
        "jdbc:mysql+srv://db.example.com/erp",
        "jdbc:mysql://db.example.com/erp?dnsSrv=true",
        "jdbc:mysql://db.example.com/erp?permitMysqlScheme",
        "jdbc:mariadb://db.example.com/erp?localSocket=/tmp/s",
        "jdbc:sqlserver://db.example.com\\instance;databaseName=erp",
        "jdbc:sqlserver://;serverName=db.example.com",
        "jdbc:sqlserver://db.example.com;serverName=evil.example.com",
        "jdbc:sqlserver://db.example.com;failoverPartner=evil.example.com",
        "jdbc:oracle:thin:@//db.example.com:1521/erp",
        "jdbc:sqlite:/tmp/x.db"})
    void ofShouldRefuseAUrlThatDoesNotNameTheOneHost(String url) {
        assertTrue(refusal(url, Map.of()).startsWith("here "));
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "jdbc:postgresql://db.example.com/erp?user=a&password=hunter2",
        "jdbc:mysql://db.example.com/erp?password1=hunter2",
        "jdbc:sqlserver://db.example.com;accessToken=hunter2",
        "jdbc:sqlserver://db.example.com;password=x;hunter2=y",
        "jdbc:sqlserver://db.example.com;uid=sa;pwd={hunter2}"})
    void ofShouldRefuseAnotherCredentialWithoutQuotingIt(String url) {
        String message = refusal(url, Map.of());

        assertTrue(message.contains("remove the"), message);
        assertFalse(message.contains("hunter2"), message);
    }

    @Test
    void ofShouldMoveTheSettingsOutOfTheUrl() {
        SqlTokenTarget target = target(
                "jdbc:postgresql://DB.example.com/erp?ApplicationName=a%20b&sslrootcert=/ca.pem",
                Map.of("ApplicationName", "other", "connectTimeout", "3"));

        assertEquals("jdbc:postgresql://db.example.com:5432/erp", target.url());
        assertEquals("a b", target.properties().get("ApplicationName"));
        assertEquals("3", target.properties().get("connectTimeout"));
    }

    @Test
    void ofShouldReadBracedValuesOfSqlServer() {
        SqlTokenTarget target = target(
                "jdbc:sqlserver://s.database.windows.net:1433;databaseName={a;b}}c};encrypt=strict;",
                Map.of());

        assertEquals("a;b}c", target.properties().get("databaseName"));
        assertEquals("strict", target.properties().get("encrypt"));
        assertEquals("jdbc:sqlserver://s.database.windows.net:1433", target.url());
    }

    @Test
    void ofShouldTrustTheJvmStoreOnPostgresUnlessACertificateIsNamed() {
        String url = "jdbc:postgresql://db.example.com/erp";

        assertEquals("org.postgresql.ssl.DefaultJavaSSLFactory",
                target(url, Map.of()).properties().get("sslfactory"));
        assertNull(target(url, Map.of("sslrootcert", "/ca.pem")).properties().get("sslfactory"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"jdbc:postgresql://10.0.0.3/erp?sslmode=verify-ca",
        "jdbc:mysql://10.0.0.3/erp?sslMode=VERIFY_CA",
        "jdbc:mariadb://10.0.0.3/erp?sslMode=verify-ca"})
    void ofShouldRefuseAnAuthorityCheckAgainstThePublicAuthorities(String url) {
        assertTrue(assertThrows(IllegalArgumentException.class,
                () -> SqlTokenTarget.of("here", url, Map.of(), true, 30)).getMessage()
                .contains("name the certificate authority of the instance"));
    }

    @Test
    void ofShouldAcceptAnAuthorityCheckOnlyWhenAllowedAndAskedFor() {
        String url = "jdbc:postgresql://10.0.0.3/erp";

        assertEquals("verify-ca", SqlTokenTarget.of("here", url,
                Map.of("sslmode", "verify-ca", "sslrootcert", "/ca.pem"), true, 30)
                .properties().get("sslmode"));
        assertEquals("verify-full", SqlTokenTarget.of("here", url, Map.of(), true, 30)
                .properties().get("sslmode"));
    }
}
