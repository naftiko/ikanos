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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URLDecoder;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import com.azure.core.http.HttpClient;
import com.azure.core.http.HttpHeaderName;
import com.azure.core.http.HttpHeaders;
import com.azure.core.http.HttpRequest;
import com.azure.core.http.HttpResponse;
import com.azure.core.util.Configuration;
import com.azure.core.util.ConfigurationBuilder;
import io.ikanos.engine.consumes.sql.SqlTokenException;
import io.ikanos.engine.consumes.sql.SqlTokenProvider;
import io.ikanos.engine.consumes.sql.SqlTokenRequest;
import io.ikanos.engine.consumes.sql.SqlTokenSource;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** The requests the identity library sends, answered by a stand-in for Entra and for the VM. */
class AzureSqlTokenProviderTest {

    private static final String POSTGRES = "db.postgres.database.azure.com";

    private static final String CHAIN = "AZURE_TOKEN_CREDENTIALS";

    private record Sent(String url, String body) {
    }

    private final List<Sent> sent = new CopyOnWriteArrayList<>();
    private volatile int status = 200;

    /** The body of the answer to one request. */
    private String answer(String url) {
        if (url.contains("/.well-known/openid-configuration")) {
            String authority = url.substring(0, url.indexOf("/v2.0/"));
            return "{\"token_endpoint\":\"" + authority + "/oauth2/v2.0/token\","
                    + "\"authorization_endpoint\":\"" + authority + "/oauth2/v2.0/authorize\","
                    + "\"issuer\":\"" + authority + "/v2.0\"}";
        }
        if (url.contains("/discovery/instance")) {
            return "{\"tenant_discovery_endpoint\":\"" + url.substring(0, url.indexOf("/common"))
                    + "/common/v2.0/.well-known/openid-configuration\",\"metadata\":[]}";
        }
        return status == 200 ? "{\"access_token\":\"entra-token\",\"token_type\":\"Bearer\","
                + "\"expires_in\":\"3600\",\"expires_on\":\"4102444800\"}"
                : "{\"error\":\"invalid_request\",\"error_description\":\"refused\"}";
    }

    private HttpClient client() {
        return request -> Mono.fromSupplier(() -> {
            String body = request.getBodyAsBinaryData() == null ? ""
                    : request.getBodyAsBinaryData().toString();
            String url = URLDecoder.decode(request.getUrl().toString(), StandardCharsets.UTF_8);
            sent.add(new Sent(url, URLDecoder.decode(body, StandardCharsets.UTF_8)));
            int code = url.contains("/.well-known/") ? 200 : status;
            return new Answer(request, code, answer(url));
        });
    }

    private static final class Answer extends HttpResponse {

        private final int code;
        private final byte[] body;

        Answer(HttpRequest request, int code, String body) {
            super(request);
            this.code = code;
            this.body = body.getBytes(StandardCharsets.UTF_8);
        }

        @Override
        public int getStatusCode() {
            return code;
        }

        @Override
        @Deprecated
        public String getHeaderValue(String name) {
            return getHeaders().getValue(HttpHeaderName.fromString(name));
        }

        @Override
        public HttpHeaders getHeaders() {
            return new HttpHeaders().set(HttpHeaderName.CONTENT_TYPE, "application/json");
        }

        @Override
        public Flux<ByteBuffer> getBody() {
            return Flux.just(ByteBuffer.wrap(body));
        }

        @Override
        public Mono<byte[]> getBodyAsByteArray() {
            return Mono.just(body);
        }

        @Override
        public Mono<String> getBodyAsString() {
            return Mono.just(new String(body, StandardCharsets.UTF_8));
        }

        @Override
        public Mono<String> getBodyAsString(java.nio.charset.Charset charset) {
            return Mono.just(new String(body, charset));
        }
    }

    /** Set apart from the global configuration, which {@code putProperty} would change. */
    private static Configuration environment(Map<String, String> variables) {
        return new ConfigurationBuilder(path -> Map.of(), path -> Map.of(), path -> variables)
                .build();
    }

    /**
     * The library reads this choice from the global configuration too, to decide whether to look
     * for the metadata service with a connection of its own first.
     */
    private static Configuration managedIdentityOnly() {
        Configuration.getGlobalConfiguration().put(CHAIN, "ManagedIdentityCredential");
        return environment(Map.of(CHAIN, "ManagedIdentityCredential"));
    }

    @AfterEach
    void restoreGlobalConfiguration() {
        Configuration.getGlobalConfiguration().remove(CHAIN);
    }

    private SqlTokenSource open(SqlTokenRequest request, Configuration environment) {
        return new AzureSqlTokenProvider(builder -> builder.httpClient(client()), environment)
                .open(request);
    }

    private static SqlTokenRequest request(String driver, String host, String clientId) {
        return new SqlTokenRequest(driver, host, 5432, "app", null, null, clientId);
    }

    @Test
    void serviceLoaderShouldFindTheProvider() {
        assertTrue(ServiceLoader.load(SqlTokenProvider.class).stream()
                .anyMatch(provider -> provider.type() == AzureSqlTokenProvider.class));
        assertEquals("azureEntra", new AzureSqlTokenProvider().type());
    }

    @ParameterizedTest
    @CsvSource({
        "postgresql, db.postgres.database.azure.com, https://ossrdbms-aad.database.windows.net/.default",
        "mysql, db.mysql.database.azure.com, https://ossrdbms-aad.database.windows.net/.default",
        "mysql, db.mysql.database.usgovcloudapi.net, https://ossrdbms-aad.database.usgovcloudapi.net/.default",
        "postgresql, db.postgres.database.chinacloudapi.cn, https://ossrdbms-aad.database.chinacloudapi.cn/.default",
        "sqlserver, s.database.windows.net, https://database.windows.net/.default",
        "sqlserver, s.database.usgovcloudapi.net, https://database.usgovcloudapi.net/.default",
        "sqlserver, s.database.chinacloudapi.cn, https://database.chinacloudapi.cn/.default",
        "postgresql, 10.0.0.3, https://ossrdbms-aad.database.windows.net/.default"})
    void scopeShouldBeTheDatabaseServiceOfTheCloud(String driver, String host, String scope) {
        SqlTokenRequest request = request(driver, host, null);

        new AzureSqlTokenProvider().check(request);

        assertEquals(scope, AzureSqlTokenProvider.scope(request));
    }

    @Test
    void tokenShouldComeFromTheManagedIdentityTheClientIdNames() throws Exception {
        SqlTokenSource source = open(request("postgresql", POSTGRES, "client-1"),
                managedIdentityOnly());

        assertEquals("entra-token", source.token(), sent.toString());
        assertEquals("entra-token", source.token());

        List<Sent> asked = sent.stream().filter(one -> one.url().contains("client_id=client-1"))
                .toList();
        assertEquals(1, asked.size(), sent.toString());
        assertTrue(asked.get(0).url().contains(
                "resource=https://ossrdbms-aad.database.windows.net"), sent.toString());
        source.close();
    }

    @Test
    void tokenShouldComeFromTheWorkloadIdentityInItsOwnCloud(@TempDir Path directory)
            throws Exception {
        Path assertion = Files.writeString(directory.resolve("token"), "projected-assertion");

        SqlTokenSource source = open(
                request("sqlserver", "s.database.usgovcloudapi.net", "client-2"),
                environment(Map.of(CHAIN, "WorkloadIdentityCredential",
                        "AZURE_TENANT_ID", "11111111-1111-1111-1111-111111111111",
                        "AZURE_FEDERATED_TOKEN_FILE", assertion.toString())));

        assertEquals("entra-token", source.token(), sent.toString());

        List<Sent> asked = sent.stream().filter(one -> one.body().contains("client_assertion="))
                .toList();
        assertEquals(1, asked.size(), sent.toString());
        assertTrue(asked.get(0).url().startsWith("https://login.microsoftonline.us/11111111-"),
                asked.get(0).url());
        String form = asked.get(0).body();
        assertTrue(form.contains("client_id=client-2"), form);
        assertTrue(form.contains("https://database.usgovcloudapi.net/.default"), form);
        assertTrue(form.contains("client_assertion=projected-assertion"), form);
    }

    @Test
    void authorityShouldBeTheOneOfTheCloudOfTheDatabase() {
        assertEquals("https://login.microsoftonline.us/",
                AzureSqlTokenProvider.authority("s.database.usgovcloudapi.net"));
        assertEquals("https://login.chinacloudapi.cn/",
                AzureSqlTokenProvider.authority("db.mysql.database.chinacloudapi.cn"));
        assertNull(AzureSqlTokenProvider.authority(POSTGRES));
    }

    @Test
    void tokenShouldReportThatNoIdentityAnswered() {
        status = 400;
        SqlTokenSource source = open(request("mysql", "db.mysql.database.chinacloudapi.cn", null),
                managedIdentityOnly());

        assertEquals("no Azure identity gave a Microsoft Entra token",
                assertThrows(SqlTokenException.class, source::token).getMessage());
    }
}
