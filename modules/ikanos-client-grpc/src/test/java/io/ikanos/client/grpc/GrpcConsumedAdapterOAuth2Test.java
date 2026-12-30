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
package io.ikanos.client.grpc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.channels.AsynchronousSocketChannel;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.oauth2.ExchangeEndpoint;
import io.ikanos.engine.consumes.oauth2.LiveCallers;
import io.ikanos.engine.consumes.oauth2.TokenEndpoint;
import io.ikanos.engine.consumes.oauth2.TokenUnavailableException;
import io.ikanos.engine.consumes.tunnel.Tunnel;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.grpc.GrpcClientSpec;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.tunnel.ZitiTunnelConfigSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * A gRPC adapter with {@code oauth2} (#1295), against an in-process grpc-java server that
 * accepts one bearer token and a loopback token endpoint: the token travels as call credentials,
 * an {@code UNAUTHENTICATED} renews it and runs the call once more, and the token request goes
 * through the adapter's tunnel.
 */
@Timeout(value = 30, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
class GrpcConsumedAdapterOAuth2Test {

    static final Path dir = Path.of("target", "grpc-oauth2-contracts");

    private static OrdersFixture fixture;
    private static int port;
    private static Path descriptorSet;

    private TokenEndpoint tokens;
    private GrpcConsumedAdapter adapter;

    @BeforeAll
    static void startUpstream() throws Exception {
        fixture = new OrdersFixture();
        java.nio.file.Files.createDirectories(dir);
        descriptorSet = fixture.writeDescriptorSet(dir);
        port = fixture.start();
    }

    @AfterAll
    static void stopUpstream() throws Exception {
        fixture.stop();
    }

    @BeforeEach
    void startTokenEndpoint() throws IOException {
        tokens = new TokenEndpoint();
        fixture.requiredToken.set(null);
        fixture.refused.set(0);
    }

    @AfterEach
    void stop() throws Exception {
        if (adapter != null) {
            adapter.stop();
        }
        tokens.close();
    }

    private GrpcClientSpec spec(String endpoint, String tokenEndpoint, String extra)
            throws Exception {
        String yaml = """
                type: grpc
                namespace: orders
                endpoint: "%s"
                descriptorSet: "%s"
                service: test.orders.OrderService
                authentication:
                  type: oauth2
                  grant: clientCredentials
                  tokenEndpoint: "%s"
                  clientId: orders-client
                  clientSecret: test-secret
                %s
                procedures:
                  get-order:
                    description: One order.
                    rpc: GetOrder
                    inputParameters:
                      order-id: { type: string, required: true, description: Id., wireName: id }
                """.formatted(endpoint, descriptorSet.toString().replace('\\', '/'),
                tokenEndpoint, extra);
        return (GrpcClientSpec) IkanosMappers.yaml().readValue(yaml, ClientSpec.class);
    }

    private GrpcConsumedAdapter started(GrpcClientSpec spec, Map<String, Tunnel> tunnels)
            throws Exception {
        adapter = new GrpcConsumedAdapter(null, spec, tunnels);
        adapter.start();
        return adapter;
    }

    private GrpcConsumedAdapter started() throws Exception {
        return started(spec("http://localhost:" + port, tokens.uri(), ""), Map.of());
    }

    private static ConsumedResult call(GrpcConsumedAdapter adapter, String id) throws Exception {
        return adapter.prepare("get-order", new HashMap<>(Map.of("order-id", id))).invoke();
    }

    @Test
    void specShouldReadTheConsumedOAuth2() throws Exception {
        GrpcClientSpec spec = spec("http://localhost:" + port, tokens.uri(), "");

        assertInstanceOf(ConsumedOAuth2AuthenticationSpec.class, spec.getAuthentication());
    }

    @Test
    void callShouldCarryTheTokenAsCallCredentialsAndReuseIt() throws Exception {
        fixture.requiredToken.set("tok-1");
        GrpcConsumedAdapter adapter = started();

        ConsumedResult first = call(adapter, "headers");
        ConsumedResult second = call(adapter, "headers");

        assertEquals(200, first.status(), String.valueOf(first.reason()));
        assertEquals("authorization=Bearer tok-1;tenant=null",
                first.document().get("status").asString());
        assertEquals(200, second.status(), String.valueOf(second.reason()));
        assertEquals(1, tokens.requests.get(), "the token is shared between calls");
    }

    @Test
    void unauthenticatedShouldRenewTheTokenAndRunTheCallOnceMore() throws Exception {
        fixture.requiredToken.set("tok-2");
        GrpcConsumedAdapter adapter = started();

        ConsumedResult result = call(adapter, "headers");

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals("authorization=Bearer tok-2;tenant=null",
                result.document().get("status").asString());
        assertEquals(2, tokens.requests.get(), "one renewal");
        assertEquals(1, fixture.refused.get(), "the first token was refused once");
    }

    @Test
    void secondUnauthenticatedShouldFailWith401AfterOneRetry() throws Exception {
        fixture.requiredToken.set("never-issued");
        GrpcConsumedAdapter adapter = started();

        ConsumedResult result = call(adapter, "42");

        assertEquals(401, result.status(), String.valueOf(result.reason()));
        assertEquals(2, fixture.refused.get(), "one call, then one retry, and no more");
        assertEquals(2, tokens.requests.get());
    }

    @Test
    void tokenEndpointFailureShouldThrowTokenUnavailableWithoutCallingTheService()
            throws Exception {
        tokens.status.set(503);
        fixture.requiredToken.set("tok-1");
        GrpcConsumedAdapter adapter = started();

        TokenUnavailableException e =
                assertThrows(TokenUnavailableException.class, () -> call(adapter, "42"));

        assertEquals("orders", e.getNamespace());
        assertEquals(0, fixture.refused.get(), "the call is not sent without a token");
    }

    @Test
    void tokenShouldOwnAuthorizationOverAStaticHeader() throws Exception {
        GrpcConsumedAdapter adapter = started(spec("http://localhost:" + port, tokens.uri(), """
                inputParameters:
                  Authorization: { in: header, value: "Basic c3RhdGljOmhlYWRlcg==" }
                """), Map.of());

        ConsumedResult result = call(adapter, "headers");

        assertEquals("authorization=Bearer tok-1;tenant=null",
                result.document().get("status").asString());
    }

    @Test
    void tokenClientShouldSpeakHttpRatherThanTheChannelsHttp2() throws Exception {
        GrpcConsumedAdapter adapter = started();

        assertNull(adapter.getTokenClient().getContext().getParameters()
                .getFirstValue("httpClientTransportMode"));
        assertEquals("false", adapter.getTokenClient().getContext().getParameters()
                .getFirstValue("followRedirects"));
        assertTrue(adapter.getTokenClient().isStarted());
    }

    @Test
    void constructorShouldRefuseAnOAuth2TokenInClearToARemoteHost() throws Exception {
        GrpcClientSpec spec = spec("http://orders.example.com:50051", tokens.uri(), "");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new GrpcConsumedAdapter(null, spec, Map.of()));

        assertTrue(e.getMessage().contains("plaintext"), e.getMessage());
    }

    /** Dials the gRPC server for port 50051 and the token endpoint for any other port. */
    final class RoutingTunnel implements Tunnel {

        final List<String> dialed = new CopyOnWriteArrayList<>();

        @Override
        public String type() {
            return "ziti";
        }

        @Override
        public AsynchronousSocketChannel connect(String host, int target) throws IOException {
            dialed.add(host + ":" + target);
            AsynchronousSocketChannel channel = AsynchronousSocketChannel.open();
            try {
                channel.connect(new InetSocketAddress("localhost",
                        target == 50051 ? port : tokens.port())).get();
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                channel.close();
                throw new IOException(e);
            } catch (ExecutionException e) {
                channel.close();
                throw new IOException(e.getCause());
            }
            return channel;
        }

        @Override
        public boolean isReady() {
            return true;
        }

        @Override
        public void close() {
            // nothing to release
        }
    }

    @Test
    void tokenRequestShouldGoThroughTheTunnelOfTheAdapter() throws Exception {
        GrpcClientSpec spec = spec("http://orders.tunnel.invalid:50051",
                "http://orders.tunnel.invalid:" + tokens.port() + "/token", "");
        spec.setTunnel(new ZitiTunnelConfigSpec("orders", "/etc/ziti/app.json"));
        RoutingTunnel tunnel = new RoutingTunnel();
        fixture.requiredToken.set("tok-1");
        GrpcConsumedAdapter adapter = started(spec, Map.of("ziti", tunnel));

        ConsumedResult result = call(adapter, "headers");

        assertEquals(200, result.status(), String.valueOf(result.reason()));
        assertEquals(1, tokens.requests.get());
        assertTrue(tunnel.dialed.contains("orders.tunnel.invalid:" + tokens.port()),
                "the token endpoint is reached through the tunnel: " + tunnel.dialed);
    }

    /** The channel is shared by the callers, the call credentials are those of each (#1631). */
    @Test
    void exchangedTokenShouldBeThatOfTheCallerOfEachCall() throws Exception {
        try (ExchangeEndpoint exchange = new ExchangeEndpoint()) {
            GrpcClientSpec spec = spec("http://localhost:" + port, exchange.uri(), "");
            ConsumedOAuth2AuthenticationSpec oauth2 =
                    (ConsumedOAuth2AuthenticationSpec) spec.getAuthentication();
            oauth2.setGrant(null);
            oauth2.setPropagation("exchange");
            GrpcConsumedAdapter adapter = started(spec, Map.of());

            LiveCallers.assertEachCallCarriesItsOwnToken(exchange, () -> {
                String headers = call(adapter, "headers").document().get("status").asString();
                return headers.substring("authorization=".length(), headers.indexOf(';'));
            });
        }
    }

    @Test
    void aRefusedExchangedTokenShouldBeExchangedAgainForItsOwnCaller() throws Exception {
        try (ExchangeEndpoint exchange = new ExchangeEndpoint()) {
            GrpcClientSpec spec = spec("http://localhost:" + port, exchange.uri(), "");
            ConsumedOAuth2AuthenticationSpec oauth2 =
                    (ConsumedOAuth2AuthenticationSpec) spec.getAuthentication();
            oauth2.setGrant(null);
            oauth2.setPropagation("exchange");
            GrpcConsumedAdapter adapter = started(spec, Map.of());

            LiveCallers.assertARefusedTokenIsRenewedForItsCaller(exchange,
                    fixture.requiredToken::set,
                    () -> assertEquals(200, call(adapter, "headers").status()));

            assertEquals(1, fixture.refused.get());
        }
    }
}
