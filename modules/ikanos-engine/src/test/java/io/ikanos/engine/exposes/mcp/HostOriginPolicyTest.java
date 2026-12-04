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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.spec.exposes.mcp.McpServerSpec;

class HostOriginPolicyTest {

    private static final int PORT = 3000;

    private static HostOriginPolicy policy(String address, List<String> allowedHosts,
            List<String> allowedOrigins, List<String> hosts) {
        McpServerSpec spec = new McpServerSpec(address, PORT, "rebinding", null);
        spec.setAllowedHosts(allowedHosts);
        spec.setAllowedOrigins(allowedOrigins);
        return HostOriginPolicy.of(spec, hosts);
    }

    private static HostOriginPolicy loopbackDefault() {
        return policy("localhost", null, null, List.of());
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "localhost:3000", "LOCALHOST:8080", "127.0.0.1",
        "127.0.0.1:3000", "[::1]", "[::1]:3000", "[0:0:0:0:0:0:0:1]:3000"})
    void loopbackDefaultShouldAcceptLoopbackHostOnAnyPort(String host) {
        assertTrue(loopbackDefault().acceptsHost(host), host);
    }

    @ParameterizedTest
    @ValueSource(strings = {"evil.example.com", "evil.example.com:3000", "localhost.evil.com",
        "127.0.0.2", "10.0.0.1", "", "localhost:abc", "[::1"})
    void loopbackDefaultShouldRefuseOtherHost(String host) {
        assertFalse(loopbackDefault().acceptsHost(host), host);
    }

    @Test
    void loopbackDefaultShouldRefuseAMissingHost() {
        assertFalse(loopbackDefault().acceptsHost(null));
    }

    @Test
    void loopbackDefaultShouldAcceptARequestWithoutOrigin() {
        assertTrue(loopbackDefault().acceptsOrigin(null));
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:6274", "https://localhost", "http://127.0.0.1:3000",
        "http://[::1]:3000"})
    void loopbackDefaultShouldAcceptLoopbackOrigin(String origin) {
        assertTrue(loopbackDefault().acceptsOrigin(origin), origin);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://evil.example.com", "https://evil.example.com:3000", "null",
        "file://localhost", "chrome-extension://localhost", "http://localhost/path",
        "http://user@localhost", "not an origin"})
    void loopbackDefaultShouldRefuseOtherOrigin(String origin) {
        assertFalse(loopbackDefault().acceptsOrigin(origin), origin);
    }

    @Test
    void loopbackDefaultShouldIncludeTheBindAddressAndDeclaredHosts() {
        HostOriginPolicy policy = policy("127.0.0.5", null, null,
                List.of("mcp.example.test", "*.tenants.test"));

        assertTrue(policy.acceptsHost("127.0.0.5:3000"));
        assertTrue(policy.acceptsHost("mcp.example.test"));
        assertTrue(policy.acceptsHost("t1.tenants.test"));
        assertFalse(policy.acceptsHost("a.b.tenants.test"));
        assertTrue(policy.acceptsOrigin("https://mcp.example.test"));
    }

    @Test
    void wildcardHostShouldRefuseANameThatOnlyEndsLikeTheDomain() {
        HostOriginPolicy policy = policy("localhost", List.of("*.tenants.test"), null, List.of());

        assertFalse(policy.acceptsHost("eviltenants.test"));
    }

    @Test
    void wildcardHostShouldRefuseTheBareDomain() {
        HostOriginPolicy policy = policy("localhost", List.of("*.tenants.test"), null, List.of());

        assertFalse(policy.acceptsHost("tenants.test"));
    }

    @Test
    void allowedHostsShouldReplaceTheDefault() {
        HostOriginPolicy policy = policy("localhost", List.of("mcp.example.org:8443"), null,
                List.of());

        assertTrue(policy.acceptsHost("mcp.example.org:8443"));
        assertFalse(policy.acceptsHost("mcp.example.org:443"));
        assertFalse(policy.acceptsHost("localhost"));
        // Origin keeps its own default.
        assertTrue(policy.acceptsOrigin("http://localhost:6274"));
        assertFalse(policy.acceptsOrigin("https://mcp.example.org:8443"));
    }

    @Test
    void allowedHostsEntryWithoutPortShouldMatchAnyPort() {
        HostOriginPolicy policy = policy("localhost", List.of("mcp.example.org"), null,
                List.of());

        assertTrue(policy.acceptsHost("mcp.example.org:1234"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"mcp.example.org:80", "mcp.example.org:443"})
    void hostWithoutPortShouldMatchAnEntryOnADefaultPort(String entry) {
        // Behind a TLS proxy the connector sees plain HTTP: the browser's scheme is unknown.
        HostOriginPolicy policy = policy("localhost", List.of(entry), null, List.of());

        assertTrue(policy.acceptsHost("mcp.example.org"), entry);
    }

    @Test
    void hostWithoutPortShouldNotMatchAnEntryOnAnotherPort() {
        HostOriginPolicy policy = policy("localhost", List.of("mcp.example.org:8443"), null,
                List.of());

        assertFalse(policy.acceptsHost("mcp.example.org"));
    }

    @Test
    void hostWithAPortShouldMatchOnlyThatPortOfAnEntry() {
        HostOriginPolicy policy = policy("localhost", List.of("mcp.example.org:443"), null,
                List.of());

        assertTrue(policy.acceptsHost("mcp.example.org:443"));
        assertFalse(policy.acceptsHost("mcp.example.org:80"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"[999.1.1.1]", "[999.1.1.1]:3000", "[ad.de]", "[1.2.3]"})
    void bracketedValueThatIsNotAnIpLiteralShouldBeRefusedWithoutALookup(String host) {
        // Parsed with InetAddress.ofLiteral: getByName would have resolved these as names.
        assertNull(HostOriginPolicy.parseHost(host, HostOriginPolicy.NO_PORT), host);
        assertFalse(loopbackDefault().acceptsHost(host), host);
    }

    @Test
    void allowedOriginsShouldReplaceTheDefault() {
        HostOriginPolicy policy = policy("localhost", null, List.of("https://claude.ai"),
                List.of());

        assertTrue(policy.acceptsOrigin("https://claude.ai"));
        assertTrue(policy.acceptsOrigin("https://claude.ai:443"));
        assertFalse(policy.acceptsOrigin("http://claude.ai"));
        assertFalse(policy.acceptsOrigin("http://localhost:6274"));
        // Host keeps its own default.
        assertTrue(policy.acceptsHost("localhost"));
    }

    @Test
    void wildcardShouldAcceptAnyValue() {
        HostOriginPolicy policy = policy("localhost", List.of("*"), List.of("*"), List.of());

        assertTrue(policy.acceptsHost("evil.example.com"));
        assertTrue(policy.acceptsHost(null));
        assertTrue(policy.acceptsOrigin("null"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "10.0.0.5", "mcp.internal", "127.example.com"})
    void adapterBoundBeyondLoopbackShouldAcceptAnyHostByDefault(String address) {
        HostOriginPolicy policy = policy(address, null, null, List.of());

        assertTrue(policy.acceptsHost("anything.example.com"), address);
        assertTrue(policy.acceptsOrigin(null), address);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "10.0.0.5", "mcp.internal", "127.example.com"})
    void adapterBoundBeyondLoopbackShouldRefuseAForeignOriginByDefault(String address) {
        assertFalse(policy(address, null, null, List.of())
                .acceptsOrigin("http://evil.example.com"), address);
    }

    @Test
    void adapterBoundBeyondLoopbackShouldAcceptLoopbackAndBindOriginsByDefault() {
        HostOriginPolicy policy = policy("10.0.0.5", null, null, List.of("mcp.example.org"));

        assertTrue(policy.acceptsOrigin("http://localhost:6274"));
        assertTrue(policy.acceptsOrigin("http://10.0.0.5:3000"));
        assertTrue(policy.acceptsOrigin("https://mcp.example.org"));
    }

    @Test
    void adapterBoundBeyondLoopbackShouldCheckOnlyTheDeclaredOrigins() {
        HostOriginPolicy policy = policy("0.0.0.0", null, List.of("https://claude.ai"),
                List.of());

        assertTrue(policy.acceptsHost("anything.example.com"));
        assertTrue(policy.acceptsOrigin("https://claude.ai"));
        assertFalse(policy.acceptsOrigin("http://localhost:6274"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"localhost", "LocalHost", "127.0.0.1", "127.1.2.3", "::1", "[::1]",
        "0:0:0:0:0:0:0:1", "::ffff:127.0.0.1", "::ffff:7f00:1"})
    void isLoopbackShouldRecognizeLoopbackAddresses(String address) {
        assertTrue(HostOriginPolicy.isLoopback(address), address);
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "::", "192.168.1.10", "127.example.com", "ip6-localhost"})
    void isLoopbackShouldRejectOtherAddresses(String address) {
        assertFalse(HostOriginPolicy.isLoopback(address), address);
    }

    @Test
    void isLoopbackShouldTreatAnOmittedAddressAsLocalhost() {
        assertTrue(HostOriginPolicy.isLoopback(null));
    }

    @Test
    void ofShouldRefuseAMalformedAllowedHostsEntry() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> policy("localhost", List.of("https://mcp.example.org"), null, List.of()));
        assertTrue(error.getMessage().contains("allowedHosts"), error.getMessage());
    }

    @Test
    void ofShouldRefuseAMalformedAllowedOriginsEntry() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> policy("localhost", null, List.of("claude.ai"), List.of()));
        assertTrue(error.getMessage().contains("allowedOrigins"), error.getMessage());
    }

    @Test
    void sanitizeShouldReplaceCharactersThatCouldForgeLogLines() {
        assertEquals("evil.com??fake", DnsRebindingFilter.sanitize("evil.com\r\nfake"));
    }
}
