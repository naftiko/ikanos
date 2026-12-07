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
package io.ikanos.spec.exposes;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;
import tools.jackson.dataformat.yaml.YAMLMapper;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;

/**
 * Schema rules for the {@code tls} block of the exposed adapters (#744).
 */
class ServerTlsSchemaValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final YAMLMapper YAML_MAPPER = IkanosMappers.yaml();

    /** A tls block at the indentation of an adapter's fields. */
    private static final String TLS = "      tls:\n"
            + "        serverCertificate: \"{{TLS_CERTIFICATE}}\"\n"
            + "        serverPrivateKey: \"{{TLS_PRIVATE_KEY}}\"\n";

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = ServerTlsSchemaValidationTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    @Test
    void schemaShouldAcceptTlsOnARestAdapter() throws Exception {
        assertValid(rest(TLS));
    }

    @Test
    void schemaShouldAcceptTlsOnAnHttpMcpAdapter() throws Exception {
        assertValid(mcp("      port: 3001\n", TLS));
    }

    @Test
    void schemaShouldAcceptTlsOnTheControlAdapter() throws Exception {
        assertValid("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: control
                      port: 9443
                %s""".formatted(IKANOS, TLS));
    }

    @Test
    void schemaShouldAcceptTheMinimumVersionAndNamedGroups() throws Exception {
        assertValid(rest(TLS + "        minVersion: \"1.2\"\n"
                + "        namedGroups: [\"x25519\", \"secp256r1\"]\n"));
    }

    @Test
    void schemaShouldAcceptClientCertificateAuthorities() throws Exception {
        assertValid(rest(TLS + "        clientCertificateAuthorities: \"{{CLIENT_CA_BUNDLE}}\"\n"));
        assertValid(rest(TLS + "        clientCertificateAuthorities: \"{{CLIENT_CA_BUNDLE}}\"\n"
                + "        clientCertificateRequired: false\n"));
    }

    @Test
    void schemaShouldRejectClientCertificateRequiredWithoutAuthorities() throws Exception {
        assertInvalid(rest(TLS + "        clientCertificateRequired: true\n"));
    }

    @Test
    void schemaShouldRejectANonBooleanClientCertificateRequired() throws Exception {
        assertInvalid(rest(TLS + "        clientCertificateAuthorities: \"{{CLIENT_CA_BUNDLE}}\"\n"
                + "        clientCertificateRequired: \"yes\"\n"));
    }

    @Test
    void schemaShouldRejectTlsOnAStdioMcpAdapter() throws Exception {
        assertInvalid(mcp("      transport: stdio\n", TLS));
    }

    @Test
    void schemaShouldRejectTlsWithoutAPrivateKey() throws Exception {
        assertInvalid(rest("      tls:\n        serverCertificate: \"{{TLS_CERTIFICATE}}\"\n"));
    }

    @Test
    void schemaShouldRejectAMinimumVersionBelow12() throws Exception {
        assertInvalid(rest(TLS + "        minVersion: \"1.1\"\n"));
    }

    @Test
    void schemaShouldRejectSignatureSchemesSinceTheCertificateDecidesThem() throws Exception {
        assertInvalid(rest(TLS + "        signatureSchemes: [\"ecdsa_secp256r1_sha256\"]\n"));
    }

    private static String rest(String tlsBlock) {
        return """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: rest
                      port: 8443
                      namespace: demo
                %s      resources:
                        hello:
                          path: /hello
                          operations:
                            say-hello:
                              method: GET
                              outputParameters:
                                msg:
                                  type: string
                                  value: "hi"
                """.formatted(IKANOS, tlsBlock);
    }

    private static String mcp(String transportLines, String tlsBlock) {
        return """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: mcp
                %s      namespace: demo
                      description: "Demo"
                %s      tools:
                        hello:
                          description: "Say hello"
                          outputParameters:
                            msg:
                              type: string
                              value: "hi"
                """.formatted(IKANOS, transportLines, tlsBlock);
    }

    private static void assertValid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertTrue(errors.isEmpty(), "Expected valid capability, got:\n" + errors + "\n" + yaml);
    }

    private static void assertInvalid(String yaml) throws Exception {
        List<Error> errors = schema.validate(YAML_MAPPER.readTree(yaml));
        assertFalse(errors.isEmpty(), "Expected schema errors for:\n" + yaml);
    }
}
