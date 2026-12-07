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
package io.ikanos.engine.consumes.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.data.ChallengeResponse;
import org.restlet.data.ChallengeScheme;
import org.restlet.data.Method;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.mcp.McpClientSpec;

/**
 * How {@link ConsumedAuthentication} handles an {@code mtls} authentication (#379): presented by
 * the adapter's client during the TLS handshake, never as a header, and on a consumed HTTP
 * adapter only.
 */
class ConsumedAuthenticationMtlsTest {

    private static final String TARGET = "https://api.partner.example/orders";

    private static ConsumedMtlsAuthenticationSpec spec() {
        ConsumedMtlsAuthenticationSpec spec = new ConsumedMtlsAuthenticationSpec();
        spec.setClientCertificate("{{CLIENT_CERT}}");
        spec.setClientPrivateKey("{{secrets.CLIENT_PRIVATE_KEY}}".toCharArray());
        return spec;
    }

    private static IkanosSpec capability(HttpClientSpec client) {
        IkanosSpec spec = new IkanosSpec();
        spec.getConsumes().add(client);
        return spec;
    }

    @Test
    void applyShouldSetNoHeaderCredential() {
        Request request = new Request(Method.GET, TARGET);
        request.setChallengeResponse(new ChallengeResponse(ChallengeScheme.HTTP_BASIC));

        ConsumedAuthentication.apply(spec(), null, request, TARGET, Map.of());

        assertNull(request.getChallengeResponse(),
                "mtls owns the authentication: no Authorization goes out beside it");
        assertEquals(TARGET, request.getResourceRef().toString());
    }

    @Test
    void findUnsupportedShouldAcceptMtlsOnAConsumedHttpAdapter() {
        IkanosSpec spec = capability(new HttpClientSpec("partner", TARGET, spec()));

        assertEquals(List.of(), ConsumedAuthentication.findUnsupported(spec));
    }

    @Test
    void findUnsupportedShouldRefuseMtlsOnAConsumedMcpAdapter() {
        McpClientSpec mcp = new McpClientSpec("tools", "https://mcp.example/mcp");
        mcp.setAuthentication(spec());
        IkanosSpec spec = new IkanosSpec();
        spec.getConsumes().add(mcp);

        List<String> errors = ConsumedAuthentication.findUnsupported(spec);

        assertEquals(1, errors.size());
        assertTrue(errors.get(0).startsWith("consumes 'tools': mtls authentication is only "
                + "supported on a consumed http adapter"), errors.get(0));
    }

    @Test
    void findUnsupportedShouldRefuseMtlsWithoutAKey() {
        ConsumedMtlsAuthenticationSpec mtls = spec();
        mtls.setClientPrivateKey(null);
        IkanosSpec spec = capability(new HttpClientSpec("partner", TARGET, mtls));

        assertEquals(List.of("consumes 'partner': an mtls credential needs a clientCertificate "
                + "and a clientPrivateKey, and this one has no clientPrivateKey"),
                ConsumedAuthentication.findUnsupported(spec));
    }

    @Test
    void findUnsupportedShouldRefuseAnMtlsTypeOnAnotherSpecClass() {
        AuthenticationSpec mislabeled = new AuthenticationSpec("mtls") {
        };
        IkanosSpec spec = capability(new HttpClientSpec("partner", TARGET, mislabeled));

        List<String> errors = ConsumedAuthentication.findUnsupported(spec);

        assertEquals(1, errors.size());
        assertTrue(errors.get(0).contains("mtls authentication is only supported"),
                errors.get(0));
    }

    @Test
    void credentialsShouldListTheMtlsTemplatesForTheLoadTimeChecks() {
        ConsumedMtlsAuthenticationSpec mtls = spec();
        mtls.setClientPrivateKeyPassphrase("{{secrets.KEY_PASSPHRASE}}".toCharArray());
        mtls.setServerCertificateAuthorities("{{SERVER_CERTIFICATE_AUTHORITIES}}");

        Map<String, String> credentials = ConsumedAuthentication.credentials(mtls, "partner");

        assertEquals(List.of("partner client certificate", "partner client private key",
                "partner client private key passphrase", "partner server certificate authorities"),
                List.copyOf(credentials.keySet()));
        assertEquals("{{secrets.CLIENT_PRIVATE_KEY}}", credentials.get("partner client private key"));
    }
}
