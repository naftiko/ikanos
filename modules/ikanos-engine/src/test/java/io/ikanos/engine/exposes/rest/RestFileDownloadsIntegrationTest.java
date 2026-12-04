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
package io.ikanos.engine.exposes.rest;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Restlet;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.routing.Router;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Pass-through downloads of REST operations (#1206): an operation that declares
 * {@code download} answers {@code 303 See Other} to the URL its output names, in every mode, with
 * {@code Cache-Control: no-store}; an output that names no usable URL is returned as it is; and
 * {@code files.allowedOrigins} refuses a URL on any other origin with {@code 502}, without sending
 * it.
 */
class RestFileDownloadsIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final HttpClient HTTP = HttpClient.newHttpClient(); // follows no redirect

    /** A presigned URL whose query must reach the client byte for byte. */
    private static final String SIGNED =
            "https://bucket.example.org/o/report.csv?X-Amz-Signature=a%2Fb%3D&X-Amz-Expires=300";

    private static Component upstream;
    private static Capability capability;
    private static int port;
    private static int guardedPort;

    @BeforeAll
    static void start() throws Exception {
        int upstreamPort = freePort();
        upstream = new Component();
        upstream.getServers().add(Protocol.HTTP, upstreamPort);
        upstream.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attachDefault(new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        String path = request.getResourceRef().getPath();
                        if (path.equals("/broken")) {
                            response.setStatus(Status.SERVER_ERROR_INTERNAL);
                            response.setEntity("{\"error\":\"boom\"}",
                                    MediaType.APPLICATION_JSON);
                            return;
                        }
                        String url = switch (path) {
                            case "/plain" -> "http://bucket.example.org/o/report.csv";
                            case "/foreign" -> "https://elsewhere.example.com/o/report.csv";
                            default -> SIGNED;
                        };
                        response.setStatus(Status.SUCCESS_OK);
                        response.setEntity("{\"signedUrl\":\"" + url + "\",\"size\":42}",
                                MediaType.APPLICATION_JSON);
                    }
                });
                return router;
            }
        });
        upstream.start();

        port = freePort();
        guardedPort = freePort();
        String yaml = """
                ikanos: "%1$s"
                capability:
                  consumes:
                  - type: http
                    namespace: storage
                    baseUri: "http://localhost:%2$d"
                    resources:
                      signed:
                        path: "/signed"
                        operations:
                          get-signed:
                            method: GET
                      plain:
                        path: "/plain"
                        operations:
                          get-plain:
                            method: GET
                      foreign:
                        path: "/foreign"
                        operations:
                          get-foreign:
                            method: GET
                      broken:
                        path: "/broken"
                        operations:
                          get-broken:
                            method: GET
                  aggregates:
                  - namespace: exports
                    flows:
                      export-report:
                        description: "Export a report"
                        steps:
                          - name: sign
                            type: call
                            what: storage.get-signed
                        mappings:
                          - target: url
                            value: "$.sign.signedUrl"
                        outputParameters:
                          url:
                            type: string
                  exposes:
                  - type: rest
                    address: localhost
                    port: %3$d
                    namespace: exports-api
                    ttlMs: 300000
                    resources:
                      call-mode:
                        path: "/call"
                        operations:
                          get:
                            method: GET
                            call: storage.get-signed
                            outputParameters:
                              - type: object
                                mapping: "$"
                                properties:
                                  url:
                                    type: string
                                    mapping: "$.signedUrl"
                            download:
                              url: url
                      steps-mode:
                        path: "/steps"
                        operations:
                          get:
                            method: GET
                            steps:
                              - name: sign
                                type: call
                                what: storage.get-signed
                            mappings:
                              - target: url
                                value: "$.sign.signedUrl"
                            outputParameters:
                              - type: object
                                properties:
                                  url:
                                    type: string
                            download:
                              url: url
                      ref-mode:
                        path: "/ref"
                        operations:
                          get:
                            method: GET
                            ref: exports.export-report
                            download:
                              url: url
                      raw:
                        path: "/raw"
                        operations:
                          get:
                            method: GET
                            call: storage.get-signed
                            download:
                              url: signedUrl
                      raw-plain:
                        path: "/raw-plain"
                        operations:
                          get:
                            method: GET
                            call: storage.get-plain
                            download:
                              url: signedUrl
                      plain:
                        path: "/plain"
                        operations:
                          get:
                            method: GET
                            call: storage.get-plain
                            outputParameters:
                              - type: object
                                mapping: "$"
                                properties:
                                  url:
                                    type: string
                                    mapping: "$.signedUrl"
                            download:
                              url: url
                      missing:
                        path: "/missing"
                        operations:
                          get:
                            method: GET
                            call: storage.get-signed
                            download:
                              url: location
                      broken:
                        path: "/broken"
                        operations:
                          get:
                            method: GET
                            call: storage.get-broken
                            download:
                              url: signedUrl
                  - type: rest
                    address: localhost
                    port: %4$d
                    namespace: guarded-api
                    files:
                      allowedOrigins:
                        - "https://bucket.example.org"
                    resources:
                      allowed:
                        path: "/allowed"
                        operations:
                          get:
                            method: GET
                            call: storage.get-signed
                            download:
                              url: signedUrl
                      foreign:
                        path: "/foreign"
                        operations:
                          get:
                            method: GET
                            call: storage.get-foreign
                            download:
                              url: signedUrl
                      foreign-plain:
                        path: "/foreign-plain"
                        operations:
                          get:
                            method: GET
                            call: storage.get-plain
                            download:
                              url: signedUrl
                      asking-foreign:
                        path: "/asking-foreign"
                        operations:
                          get:
                            method: GET
                            steps:
                              - name: confirm
                                type: elicit
                                message: "Export the file?"
                                fields:
                                  confirmed:
                                    type: boolean
                                    description: "Whether to export"
                              - name: sign
                                type: call
                                what: storage.get-foreign
                            mappings:
                              - target: url
                                value: "$.sign.signedUrl"
                            outputParameters:
                              - type: object
                                properties:
                                  url:
                                    type: string
                            download:
                              url: url
                      asking-allowed:
                        path: "/asking-allowed"
                        operations:
                          get:
                            method: GET
                            steps:
                              - name: confirm
                                type: elicit
                                message: "Export the file?"
                                fields:
                                  confirmed:
                                    type: boolean
                                    description: "Whether to export"
                              - name: sign
                                type: call
                                what: storage.get-signed
                            mappings:
                              - target: url
                                value: "$.sign.signedUrl"
                            outputParameters:
                              - type: object
                                properties:
                                  url:
                                    type: string
                            download:
                              url: url
                """.formatted(IKANOS, upstreamPort, port, guardedPort);
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        capability = new Capability(spec);
        capability.start();
    }

    @AfterAll
    static void stop() throws Exception {
        if (capability != null) {
            capability.stop();
        }
        if (upstream != null) {
            upstream.stop();
        }
    }

    @Test
    void callModeShouldRedirectToTheUrlByteForByte() throws Exception {
        assertRedirect(get(port, "/call"));
    }

    @Test
    void stepsModeShouldRedirect() throws Exception {
        assertRedirect(get(port, "/steps"));
    }

    @Test
    void refModeShouldRedirect() throws Exception {
        assertRedirect(get(port, "/ref"));
    }

    @Test
    void unmappedUpstreamBodyShouldRedirectOnItsOwnProperty() throws Exception {
        assertRedirect(get(port, "/raw"));
    }

    @Test
    void unmappedUpstreamBodyWithoutAnHttpsUrlShouldBeReturnedWhole() throws Exception {
        HttpResponse<String> response = get(port, "/raw-plain");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).isEqualTo(
                "{\"signedUrl\":\"http://bucket.example.org/o/report.csv\",\"size\":42}");
        assertThat(response.headers().firstValue("Location")).isEmpty();
    }

    @Test
    void urlThatIsNotHttpsShouldReturnTheMappedOutput() throws Exception {
        HttpResponse<String> response = get(port, "/plain");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("http://bucket.example.org/o/report.csv");
        assertThat(response.headers().firstValue("Location")).isEmpty();
        // Not a redirect: the operation's own caching policy applies
        assertThat(response.headers().firstValue("Cache-Control"))
                .hasValue("private, max-age=300");
    }

    @Test
    void outputWithoutTheDeclaredPropertyShouldBeReturnedAsItIs() throws Exception {
        HttpResponse<String> response = get(port, "/missing");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("signedUrl");
    }

    @Test
    void upstreamErrorShouldNotRedirect() throws Exception {
        HttpResponse<String> response = get(port, "/broken");

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(response.headers().firstValue("Location")).isEmpty();
    }

    @Test
    void allowedOriginShouldRedirect() throws Exception {
        assertRedirect(get(guardedPort, "/allowed"));
    }

    @Test
    void foreignOriginShouldBeRefusedWithoutSendingTheUrl() throws Exception {
        HttpResponse<String> response = get(guardedPort, "/foreign");

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(response.headers().firstValue("Location")).isEmpty();
        assertThat(response.body()).doesNotContain("elsewhere.example.com");
    }

    @Test
    void foreignOriginShouldBeRefusedWhateverItsScheme() throws Exception {
        HttpResponse<String> response = get(guardedPort, "/foreign-plain");

        assertThat(response.statusCode()).isEqualTo(502);
        assertThat(response.body()).doesNotContain("http://bucket.example.org");
    }

    @Test
    void foreignOriginShouldBeRefusedInARoundOfInputRequests() throws Exception {
        HttpResponse<String> done = answer(guardedPort, "/asking-foreign");

        assertThat(done.statusCode()).isEqualTo(502);
        assertThat(done.body()).doesNotContain("elsewhere.example.com");
    }

    @Test
    void allowedOriginShouldReturnTheOutputInARoundOfInputRequests() throws Exception {
        HttpResponse<String> done = answer(guardedPort, "/asking-allowed");

        // A round keeps a status and a body, not a Location: the output, not a redirect
        assertThat(done.statusCode()).isEqualTo(200);
        assertThat(done.body()).contains("bucket.example.org");
    }

    @Test
    void invalidAllowedOriginShouldFailTheLoad() throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                  - type: rest
                    address: localhost
                    port: %d
                    namespace: bad-api
                    files:
                      allowedOrigins:
                        - "https://bucket.example.org/path"
                    resources:
                      items:
                        path: "/items"
                        operations:
                          get:
                            method: GET
                            outputParameters:
                              status:
                                type: string
                                value: "ok"
                """.formatted(IKANOS, freePort());
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);

        assertThatThrownBy(() -> new Capability(spec).start())
                .hasStackTraceContaining("files.allowedOrigins of REST namespace 'bad-api'")
                .hasStackTraceContaining("https://bucket.example.org/path");
    }

    private static void assertRedirect(HttpResponse<String> response) {
        assertThat(response.statusCode()).isEqualTo(303);
        assertThat(response.headers().firstValue("Location")).hasValue(SIGNED);
        assertThat(response.headers().firstValue("Cache-Control")).hasValue("no-store");
        assertThat(response.body()).doesNotContain("signedUrl");
    }

    /** Calls an operation that asks, then accepts its question, and returns the final answer. */
    static HttpResponse<String> answer(int target, String path) throws Exception {
        HttpResponse<String> asked = get(target, path);
        assertThat(asked.statusCode()).isEqualTo(202);
        String handle = asked.headers().firstValue("Location").orElseThrow();
        URI answers = URI.create("http://localhost:" + target).resolve(handle);
        return HTTP.send(HttpRequest.newBuilder(answers)
                .header("Content-Type", "application/json")
                .POST(HttpRequest.BodyPublishers.ofString("{\"inputResponses\":{\"steps/confirm\""
                        + ":{\"action\":\"accept\",\"content\":{\"confirmed\":true}}}}"))
                .build(), HttpResponse.BodyHandlers.ofString());
    }

    static HttpResponse<String> get(int target, String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + target + path))
                .GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
