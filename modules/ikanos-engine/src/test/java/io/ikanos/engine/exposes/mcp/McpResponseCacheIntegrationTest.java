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
package io.ikanos.engine.exposes.mcp;

import static org.assertj.core.api.Assertions.assertThat;
import java.net.ServerSocket;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Application;
import org.restlet.Component;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Protocol;
import org.restlet.data.Status;
import org.restlet.representation.StringRepresentation;
import org.restlet.routing.Router;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

/**
 * The server-side response cache ({@code cache.ttl}) of MCP tools and resources, under durability
 * {@code none}. A unit test: a local in-process Restlet upstream counts the calls it gets.
 */
class McpResponseCacheIntegrationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final ObjectMapper JSON = IkanosMappers.json();

    private static final AtomicInteger HITS = new AtomicInteger();
    private static Component upstream;
    private static McpServerAdapter adapter;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        upstream = upstream(port);
        upstream.start();
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(capability(port),
                IkanosSpec.class);
        adapter = (McpServerAdapter) new Capability(spec).getServerAdapters().get(0);
    }

    @AfterAll
    static void stop() throws Exception {
        try {
            adapter.getCapability().stop();
        } finally {
            upstream.stop();
        }
    }

    @BeforeEach
    void resetHits() {
        HITS.set(0);
    }

    @Test
    void callShouldBeAnsweredFromTheCacheTheSecondTime() {
        JsonNode first = call("counted");
        JsonNode second = call("counted");

        assertThat(HITS.get()).isEqualTo(1);
        assertThat(second.path("content")).isEqualTo(first.path("content"));
    }

    @Test
    void callShouldRunEachTimeWithoutCache() {
        call("uncached");
        call("uncached");

        assertThat(HITS.get()).isEqualTo(2);
    }

    @Test
    void callShouldNotKeepAnErrorResult() {
        JsonNode first = call("failing");
        call("failing");

        assertThat(first.path("isError").asBoolean()).isTrue();
        assertThat(HITS.get()).isEqualTo(2);
    }

    @Test
    void readShouldBeAnsweredFromTheCacheTheSecondTime() {
        read("data://counted");
        read("data://counted");

        assertThat(HITS.get()).isEqualTo(1);
    }

    @Test
    void readShouldRunEachTimeWithoutCache() {
        read("data://uncached");
        read("data://uncached");

        assertThat(HITS.get()).isEqualTo(2);
    }

    @Test
    void adapterShouldHaveNoResponseCacheWhenNothingDeclaresOne() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                  - type: mcp
                    port: 9098
                    namespace: plain
                    description: "No cache"
                    tools:
                      hello:
                        description: "Say hello"
                        outputParameters:
                          msg:
                            type: string
                            value: "hi"
                """.formatted(IKANOS), IkanosSpec.class);
        McpServerAdapter plain =
                (McpServerAdapter) new Capability(spec).getServerAdapters().get(0);

        assertThat(plain.getResponseCache()).isNull();
    }

    private static JsonNode call(String tool) {
        ObjectNode params = JSON.createObjectNode().put("name", tool);
        params.putObject("arguments");
        return McpCacheHintsIntegrationTest.dispatch(adapter, "tools/call", params);
    }

    private static JsonNode read(String uri) {
        return McpCacheHintsIntegrationTest.dispatch(adapter, "resources/read",
                JSON.createObjectNode().put("uri", uri));
    }

    static String capability(int port) {
        return """
                ikanos: "%s"
                capability:
                  exposes:
                  - type: mcp
                    port: 9097
                    namespace: cached
                    description: "Response cache"
                    tools:
                      counted:
                        description: "Counted, cached"
                        call: api.count
                        cache:
                          ttl: PT5M
                      uncached:
                        description: "Counted, not cached"
                        call: api.count
                      failing:
                        description: "Fails, cached if it did not"
                        call: api.fail
                        cache:
                          ttl: PT5M
                    resources:
                      counted:
                        title: "Counted"
                        uri: "data://counted"
                        description: "Counted, cached"
                        call: api.count
                        cache:
                          ttl: PT5M
                      uncached:
                        title: "Uncached"
                        uri: "data://uncached"
                        description: "Counted, not cached"
                        call: api.count
                  consumes:
                  - type: http
                    namespace: api
                    baseUri: "http://localhost:%d/v1"
                    resources:
                      count:
                        path: "/count"
                        operations:
                          count:
                            method: GET
                      fail:
                        path: "/fail"
                        operations:
                          fail:
                            method: GET
                """.formatted(IKANOS, port);
    }

    static Component upstream(int port) {
        Component component = new Component();
        component.getServers().add(Protocol.HTTP, port);
        component.getDefaultHost().attach(new Application() {
            @Override
            public Restlet createInboundRoot() {
                Router router = new Router(getContext());
                router.attach("/v1/count", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        response.setEntity(new StringRepresentation(
                                "{\"n\":" + HITS.incrementAndGet() + "}",
                                MediaType.APPLICATION_JSON));
                    }
                });
                router.attach("/v1/fail", new Restlet() {
                    @Override
                    public void handle(Request request, Response response) {
                        HITS.incrementAndGet();
                        response.setStatus(Status.SERVER_ERROR_INTERNAL);
                    }
                });
                return router;
            }
        });
        return component;
    }
}
