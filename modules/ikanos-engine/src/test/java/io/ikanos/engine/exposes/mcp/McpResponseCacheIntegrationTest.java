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
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Handler;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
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
import io.zonky.test.db.postgres.embedded.EmbeddedPostgres;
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
    private static int upstreamPort;
    private static McpServerAdapter adapter;

    @BeforeAll
    static void start() throws Exception {
        int port;
        try (ServerSocket socket = new ServerSocket(0)) {
            port = socket.getLocalPort();
        }
        upstreamPort = port;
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

    /**
     * Under durability {@code local} the answers go to its store, off the call path: once written, the
     * next call is answered from it.
     */
    @Test
    void callShouldBeAnsweredFromTheDurabilityStore(@org.junit.jupiter.api.io.TempDir
            java.nio.file.Path store) throws Exception {
        String yaml = capability(upstreamPort).replace("port: 9097", "port: 9096")
                .replace("  consumes:\n", """
                  - type: control
                    port: 9095
                    durability:
                      mode: local
                      store:
                        path: "%s"
                      sealingKey: "%s"
                  consumes:
                """.formatted(store.resolve("durable").toString().replace('\\', '/'),
                        java.util.Base64.getEncoder().encodeToString(new byte[16])));
        Capability durable = new Capability(IkanosMappers.lenientYaml().readValue(yaml,
                IkanosSpec.class));
        McpServerAdapter stored = (McpServerAdapter) durable.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).findFirst().orElseThrow();
        try {
            dispatch(stored, "counted");
            long deadline = System.nanoTime() + 5_000_000_000L;
            // The store has the answer a moment before the adapter's own reads stop finding the first
            // call's miss, which they keep in process: wait for both
            while (!storeHolds(durable) || !cacheAnswers(stored)) {
                assertThat(System.nanoTime()).isLessThan(deadline);
                Thread.sleep(10);
            }
            dispatch(stored, "counted");

            assertThat(HITS.get()).isEqualTo(1);
        } finally {
            durable.stop();
        }
    }

    /**
     * Under {@code memory} the answers stay in the bounded in-process cache: the memory store is
     * unbounded, and a single process gains nothing from it.
     */
    @Test
    void callShouldNotGoToTheMemoryStore() throws Exception {
        String yaml = capability(upstreamPort).replace("port: 9097", "port: 19094")
                .replace("  consumes:\n", """
                  - type: control
                    port: 19093
                    durability:
                      mode: memory
                  consumes:
                """);
        Capability memory = new Capability(IkanosMappers.lenientYaml().readValue(yaml,
                IkanosSpec.class));
        McpServerAdapter kept = (McpServerAdapter) memory.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).findFirst().orElseThrow();
        try {
            dispatch(kept, "counted");
            dispatch(kept, "counted");

            assertThat(HITS.get()).isEqualTo(1);
            assertThat(storeHolds(memory)).isFalse();
        } finally {
            memory.stop();
        }
    }

    /**
     * A PostgreSQL pool of one connection leaves none for writes in the background: the answers
     * stay in the bounded in-process cache rather than nowhere, and a warning says so at start.
     */
    @Test
    void callShouldBeAnsweredFromMemoryWhenThePoolHasOneConnection() throws Exception {
        String yaml = capability(upstreamPort).replace("port: 9097", "port: 19096")
                .replace("  consumes:\n", """
                  - type: control
                    port: 19095
                    durability:
                      mode: distributed
                      store:
                        url: "%s"
                        poolSize: 1
                      sealingKey: "%s"
                  consumes:
                """);
        List<String> warnings = new CopyOnWriteArrayList<>();
        Handler handler = new Handler() {
            @Override
            public void publish(LogRecord entry) {
                if (entry.getMessage().contains("poolSize")) {
                    warnings.add(entry.getMessage());
                }
            }

            @Override
            public void flush() {
                // Nothing buffered
            }

            @Override
            public void close() {
                // Nothing to release
            }
        };
        Logger logger = Logger.getLogger("io.ikanos.engine.execution.Durability");
        logger.addHandler(handler);
        try (EmbeddedPostgres server = EmbeddedPostgres.builder()
                .setPGStartupWait(Duration.ofSeconds(60)).start()) {
            Capability single = new Capability(IkanosMappers.lenientYaml().readValue(
                    yaml.formatted(server.getJdbcUrl("postgres", "postgres"),
                            Base64.getEncoder().encodeToString(new byte[16])),
                    IkanosSpec.class));
            McpServerAdapter kept = (McpServerAdapter) single.getServerAdapters().stream()
                    .filter(McpServerAdapter.class::isInstance).findFirst().orElseThrow();
            try {
                dispatch(kept, "counted");
                dispatch(kept, "counted");

                assertThat(HITS.get()).isEqualTo(1);
                assertThat(warnings).hasSize(1);
            } finally {
                single.stop();
            }
            try (Connection c = server.getPostgresDatabase().getConnection();
                    Statement s = c.createStatement();
                    ResultSet answers = s.executeQuery("SELECT COUNT(*) FROM client_state "
                            + "WHERE state_key LIKE 'response/%'")) {
                answers.next();
                assertThat(answers.getInt(1)).isZero();
            }
        } finally {
            logger.removeHandler(handler);
        }
    }

    /** Whether the store of {@code capability} holds an answer of the adapter {@code cached}. */
    private static boolean storeHolds(Capability capability) {
        McpServerAdapter mcp = (McpServerAdapter) capability.getServerAdapters().stream()
                .filter(McpServerAdapter.class::isInstance).findFirst().orElseThrow();
        return keysOfCounted(mcp).stream().anyMatch(key -> capability.getDurability().clients()
                .get("exposes/cached", key).isPresent());
    }

    /** Whether the response cache of {@code mcp} answers a call of {@code counted}, as a call reads it. */
    private static boolean cacheAnswers(McpServerAdapter mcp) {
        return keysOfCounted(mcp).stream()
                .anyMatch(key -> mcp.getResponseCache().get(key).isPresent());
    }

    /** The keys a call of {@code counted} may be kept under in the adapter {@code cached}. */
    private static java.util.List<String> keysOfCounted(McpServerAdapter mcp) {
        // The dispatcher names the caller as the adapter's anonymous owner, or none at all
        return java.util.stream.Stream.of(McpCallContext.ANONYMOUS,
                AgentIdentityResolver.anonymousOwner("cached"))
                .map(principal -> McpCallContext.as(principal, () -> mcp.getResponseCache()
                        .keyFor("tools/call", "counted", JSON.createObjectNode())))
                .toList();
    }

    private static JsonNode dispatch(McpServerAdapter target, String tool) {
        ObjectNode params = JSON.createObjectNode().put("name", tool);
        params.putObject("arguments");
        return McpCacheHintsIntegrationTest.dispatch(target, "tools/call", params);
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
