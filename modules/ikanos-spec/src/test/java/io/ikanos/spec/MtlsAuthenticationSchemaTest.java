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
package io.ikanos.spec;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * The {@code mtls} authentication (#379): accepted on a consumed HTTP adapter only, and read into
 * {@link ConsumedMtlsAuthenticationSpec}.
 */
class MtlsAuthenticationSchemaTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = MtlsAuthenticationSchemaTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    private static final String MTLS = """
                  type: mtls
                  clientCertificate: "{{PARTNER_CLIENT_CERT}}"
                  clientPrivateKey: "{{PARTNER_CLIENT_PRIVATE_KEY}}"
                  clientPrivateKeyPassphrase: "{{PARTNER_KEY_PASSPHRASE}}"
                  serverCertificateAuthorities: "{{PARTNER_SERVER_CERTIFICATE_AUTHORITIES}}"
            """;

    private static String capability(String consumedAuth, String exposedAuth) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                  - namespace: b2b-partner
                    type: http
                    baseUri: "https://api.partner.example.com"
                    authentication:
                %s
                    resources:
                      orders:
                        path: "/orders"
                        operations:
                          list-orders:
                            method: GET
                  exposes:
                  - type: rest
                    port: 8080
                    namespace: orders-api
                %s
                    resources:
                      orders:
                        path: "/orders"
                        operations:
                          list-orders:
                            method: GET
                            call: b2b-partner.list-orders
                """.formatted(VersionHelper.getSchemaVersion(), consumedAuth,
                exposedAuth == null ? "" : "    authentication:\n" + exposedAuth);
    }

    private static String mcpCapability(String consumedAuth) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                  - namespace: billing
                    type: mcp
                    endpoint: "https://billing.example.com/mcp"
                    authentication:
                %s
                    tools:
                      get-invoice:
                        description: Retrieve one invoice
                  exposes:
                  - type: mcp
                    port: 8080
                    namespace: billing-mcp
                    tools:
                      get-invoice:
                        description: Retrieve one invoice
                        call: billing.get-invoice
                """.formatted(VersionHelper.getSchemaVersion(), consumedAuth);
    }

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree(yaml));
    }

    @Test
    void schemaShouldAcceptMtlsWhenOnAConsumedHttpAdapter() throws Exception {
        List<Error> errors = validate(capability(MTLS, null));
        assertTrue(errors.isEmpty(), "Expected no errors, got:\n" + errors);
    }

    @Test
    void schemaShouldAcceptMtlsWithoutTheOptionalFields() throws Exception {
        List<Error> errors = validate(capability("""
                  type: mtls
                  clientCertificate: "{{PARTNER_CLIENT_CERT}}"
                  clientPrivateKey: "{{PARTNER_CLIENT_PRIVATE_KEY}}"
            """, null));
        assertTrue(errors.isEmpty(), "Expected no errors, got:\n" + errors);
    }

    @Test
    void schemaShouldRefuseMtlsWithoutAClientPrivateKey() throws Exception {
        assertFalse(validate(capability("""
                  type: mtls
                  clientCertificate: "{{PARTNER_CLIENT_CERT}}"
            """, null)).isEmpty());
    }

    @Test
    void schemaShouldRefuseMtlsWithAnUnknownField() throws Exception {
        assertFalse(validate(capability(MTLS + """
                  insecureSkipVerify: true
            """, null)).isEmpty(), "there is no option to skip the server's verification");
    }

    @Test
    void schemaShouldRefuseMtlsWhenOnAConsumedMcpAdapter() throws Exception {
        assertFalse(validate(mcpCapability(MTLS)).isEmpty());
    }

    @Test
    void schemaShouldRefuseMtlsWhenOnAnExposedAdapter() throws Exception {
        assertFalse(validate(capability("""
                  type: bearer
                  token: "{{TOKEN}}"
            """, MTLS)).isEmpty());
    }

    @Test
    void schemaShouldStillAcceptTheOtherConsumedTypes() throws Exception {
        List<Error> errors = validate(capability("""
                  type: bearer
                  token: "{{TOKEN}}"
            """, null));
        assertTrue(errors.isEmpty(), "Expected no errors, got:\n" + errors);
    }

    @Test
    void deserializationShouldBuildTheMtlsSpec() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue(capability(MTLS, null), IkanosSpec.class);

        HttpClientSpec partner = (HttpClientSpec) spec.getCapability().getConsumes().get(0);
        ConsumedMtlsAuthenticationSpec auth =
                assertInstanceOf(ConsumedMtlsAuthenticationSpec.class, partner.getAuthentication());
        assertEquals("mtls", auth.getType());
        assertEquals("{{PARTNER_CLIENT_CERT}}", auth.getClientCertificate());
        assertArrayEquals("{{PARTNER_CLIENT_PRIVATE_KEY}}".toCharArray(), auth.getClientPrivateKey());
        assertArrayEquals("{{PARTNER_KEY_PASSPHRASE}}".toCharArray(),
                auth.getClientPrivateKeyPassphrase());
        assertEquals("{{PARTNER_SERVER_CERTIFICATE_AUTHORITIES}}", auth.getServerCertificateAuthorities());
    }

    @Test
    @org.junit.jupiter.api.DisplayName("The shipped example capability-mtls-client.yml validates")
    void schemaShouldAcceptTheShippedMtlsExample() throws Exception {
        String resource = "schemas/examples/capability-mtls-client.yml";
        try (InputStream in = MtlsAuthenticationSchemaTest.class.getClassLoader()
                .getResourceAsStream(resource)) {
            String yaml = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);

            List<Error> errors = validate(yaml);

            assertTrue(errors.isEmpty(), "the shipped example must validate: " + errors);
            HttpClientSpec partner = (HttpClientSpec) IkanosMappers.lenientYaml()
                    .readValue(yaml, IkanosSpec.class).getCapability().getConsumes().get(0);
            assertInstanceOf(ConsumedMtlsAuthenticationSpec.class, partner.getAuthentication());
        }
    }

    @Test
    void getClientPrivateKeyShouldReturnACopy() {
        ConsumedMtlsAuthenticationSpec auth = new ConsumedMtlsAuthenticationSpec();
        auth.setClientPrivateKey("{{KEY}}".toCharArray());

        auth.getClientPrivateKey()[0] = 'x';

        assertArrayEquals("{{KEY}}".toCharArray(), auth.getClientPrivateKey());
    }
}
