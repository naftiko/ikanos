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
import java.io.IOException;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Arrays;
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
import org.restlet.representation.ByteArrayRepresentation;
import org.restlet.representation.OutputRepresentation;
import org.restlet.routing.Router;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * Binary REST answers streamed from the upstream (#1206): a body larger than any buffer arrives
 * intact, with its length; an advertised size above {@code maxBinarySize} is refused before
 * anything is sent; and a body that grows past the cap without advertising its size is cut off,
 * never delivered whole.
 */
class RestBinaryStreamingIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    /** 3 MiB of a repeating pattern, under the adapter's 4 MiB cap. */
    private static final byte[] BIG = pattern(3 * 1024 * 1024);

    private static Component upstream;
    private static Capability capability;
    private static int port;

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
                        response.setStatus(Status.SUCCESS_OK);
                        switch (path) {
                            case "/big" -> response.setEntity(new ByteArrayRepresentation(BIG,
                                    MediaType.APPLICATION_OCTET_STREAM, BIG.length));
                            // 6 MiB with its Content-Length: above the 4 MiB cap
                            case "/too-big" -> response.setEntity(new ByteArrayRepresentation(
                                    pattern(6 * 1024 * 1024), MediaType.APPLICATION_OCTET_STREAM,
                                    6 * 1024 * 1024));
                            // 1 MiB, chunked: under the cap, the size known only at the end
                            case "/chunked-small" -> response.setEntity(new OutputRepresentation(
                                    MediaType.APPLICATION_OCTET_STREAM) {
                                @Override
                                public void write(OutputStream out) throws IOException {
                                    byte[] chunk = pattern(64 * 1024);
                                    for (int i = 0; i < 16; i++) {
                                        out.write(chunk);
                                    }
                                }
                            });
                            // 6 MiB, chunked: the size is only known once it is read
                            default -> response.setEntity(new OutputRepresentation(
                                    MediaType.APPLICATION_OCTET_STREAM) {
                                @Override
                                public void write(OutputStream out) throws IOException {
                                    byte[] chunk = pattern(64 * 1024);
                                    for (int i = 0; i < 96; i++) {
                                        out.write(chunk);
                                    }
                                }
                            });
                        }
                    }
                });
                return router;
            }
        });
        upstream.start();

        port = freePort();
        String yaml = """
                ikanos: "%1$s"
                capability:
                  consumes:
                  - type: http
                    namespace: storage
                    baseUri: "http://localhost:%2$d"
                    resources:
                      big:
                        path: "/big"
                        operations:
                          get-big:
                            method: GET
                            outputRawFormat: binary
                      too-big:
                        path: "/too-big"
                        operations:
                          get-too-big:
                            method: GET
                            outputRawFormat: binary
                      chunked:
                        path: "/chunked"
                        operations:
                          get-chunked:
                            method: GET
                            outputRawFormat: binary
                      chunked-small:
                        path: "/chunked-small"
                        operations:
                          get-chunked-small:
                            method: GET
                            outputRawFormat: binary
                  aggregates:
                  - namespace: files
                    flows:
                      get-big:
                        description: "Get the big file"
                        call: storage.get-big
                      get-chunked:
                        description: "Get the chunked file"
                        call: storage.get-chunked
                  exposes:
                  - type: rest
                    address: localhost
                    port: %3$d
                    namespace: files-api
                    maxBinarySize: "4MiB"
                    resources:
                      big:
                        path: "/big"
                        operations:
                          get:
                            method: GET
                            call: storage.get-big
                      big-ref:
                        path: "/big-ref"
                        operations:
                          get:
                            method: GET
                            ref: files.get-big
                      too-big:
                        path: "/too-big"
                        operations:
                          get:
                            method: GET
                            call: storage.get-too-big
                      chunked:
                        path: "/chunked"
                        operations:
                          get:
                            method: GET
                            call: storage.get-chunked
                      chunked-small:
                        path: "/chunked-small"
                        operations:
                          get:
                            method: GET
                            call: storage.get-chunked-small
                      chunked-ref:
                        path: "/chunked-ref"
                        operations:
                          get:
                            method: GET
                            ref: files.get-chunked
                      steps-big:
                        path: "/steps-big"
                        operations:
                          get:
                            method: GET
                            steps:
                              - name: fetch
                                type: call
                                what: storage.get-big
                      steps-chunked:
                        path: "/steps-chunked"
                        operations:
                          get:
                            method: GET
                            steps:
                              - name: fetch
                                type: call
                                what: storage.get-chunked
                """.formatted(IKANOS, upstreamPort, port);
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
    void bigBodyShouldArriveIntactWithItsLength() throws Exception {
        HttpResponse<byte[]> response = get("/big");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValue("Content-Type"))
                .hasValueSatisfying(type -> assertThat(type).startsWith("application/octet-stream"));
        assertThat(response.headers().firstValueAsLong("Content-Length")).hasValue(BIG.length);
        assertThat(Arrays.equals(response.body(), BIG)).isTrue();
    }

    @Test
    void bigBodyShouldArriveIntactThroughAFlow() throws Exception {
        HttpResponse<byte[]> response = get("/big-ref");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(Arrays.equals(response.body(), BIG)).isTrue();
    }

    @Test
    void advertisedSizeAboveTheCapShouldBeRefusedBeforeAnythingIsSent() throws Exception {
        HttpResponse<byte[]> response = get("/too-big");

        assertThat(response.statusCode()).isEqualTo(500);
        assertThat(new String(response.body())).contains("maxBinarySize");
    }

    @Test
    void chunkedBodyUnderTheCapShouldArriveIntactAndChunked() throws Exception {
        HttpResponse<byte[]> response = get("/chunked-small");

        assertThat(response.statusCode()).isEqualTo(200);
        // No length advertised upstream: none forwarded, the answer is chunked
        assertThat(response.headers().firstValue("Content-Length")).isEmpty();
        byte[] expected = new byte[16 * 64 * 1024];
        byte[] chunk = pattern(64 * 1024);
        for (int i = 0; i < 16; i++) {
            System.arraycopy(chunk, 0, expected, i * chunk.length, chunk.length);
        }
        assertThat(Arrays.equals(response.body(), expected)).isTrue();
    }

    @Test
    void chunkedBodyThatGrowsPastTheCapShouldAbortTheTransfer() {
        // The answer started before the cap was reached: it ends in an aborted transfer, never a
        // body cut at the cap and ended cleanly, nor a 500
        assertThatThrownBy(() -> get("/chunked")).isInstanceOf(IOException.class);
    }

    @Test
    void chunkedBodyThroughAFlowShouldStreamAndAbortPastTheCap() {
        // Only a streamed body can abort: one the flow path buffered would be a 500
        assertThatThrownBy(() -> get("/chunked-ref")).isInstanceOf(IOException.class);
    }

    @Test
    void bigBodyOfAStepsOperationShouldArriveIntactWithItsLength() throws Exception {
        // The last step's body, read by no mapping, is streamed on like a call operation's
        HttpResponse<byte[]> response = get("/steps-big");

        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.headers().firstValueAsLong("Content-Length")).hasValue(BIG.length);
        assertThat(Arrays.equals(response.body(), BIG)).isTrue();
    }

    @Test
    void chunkedBodyOfAStepsOperationShouldAbortTheTransferPastTheCap() {
        // Only a streamed body can abort: one the steps path buffered would be a 500
        assertThatThrownBy(() -> get("/steps-chunked")).isInstanceOf(IOException.class);
    }

    private static byte[] pattern(int size) {
        byte[] bytes = new byte[size];
        for (int i = 0; i < size; i++) {
            bytes[i] = (byte) (i * 31 + (i >> 8));
        }
        return bytes;
    }

    static HttpResponse<byte[]> get(String path) throws Exception {
        return HTTP.send(HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .GET().build(), HttpResponse.BodyHandlers.ofByteArray());
    }

    static int freePort() throws Exception {
        try (ServerSocket socket = new ServerSocket(0)) {
            return socket.getLocalPort();
        }
    }
}
