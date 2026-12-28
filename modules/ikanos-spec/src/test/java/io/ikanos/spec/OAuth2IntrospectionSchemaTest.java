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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.util.List;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import com.networknt.schema.Error;
import com.networknt.schema.Schema;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2IntrospectionSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * The {@code introspection} block of an exposed {@code oauth2} authentication (#1444): what the
 * schema accepts, and how it is read into {@link OAuth2IntrospectionSpec}.
 */
class OAuth2IntrospectionSchemaTest {

    private static Schema schema;

    @BeforeAll
    static void loadSchema() throws Exception {
        InputStream schemaStream = OAuth2IntrospectionSchemaTest.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json");
        JsonNode schemaNode = IkanosMappers.json().readTree(schemaStream);
        schema = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12)
                .getSchema(schemaNode);
    }

    private static final String FULL = """
            tokenValidation: introspection
            introspection:
              clientId: "registry-api"
              clientSecret: "{{IDP_CLIENT_SECRET}}"
              endpoint: "https://idp.example.com/realms/registry/introspect"
              cacheTtl: "PT30S"
            """;

    private static String capability(String introspection) {
        String indented = introspection.lines().map(line -> "        " + line)
                .reduce((a, b) -> a + "\n" + b).orElse("");
        return """
                ikanos: "%s"
                capability:
                  binds:
                  - namespace: idp
                    keys:
                      IDP_CLIENT_SECRET: IDP_CLIENT_SECRET
                  exposes:
                  - type: rest
                    port: 8080
                    namespace: registry-api
                    authentication:
                      type: oauth2
                      authorizationServerUri: "https://idp.example.com/realms/registry"
                      resource: "https://registry.example.com"
                %s
                    resources:
                      health:
                        path: "/health"
                        operations:
                          ping:
                            method: GET
                            outputParameters:
                            - type: string
                              value: ok
                """.formatted(VersionHelper.getSchemaVersion(), indented);
    }

    private static List<Error> validate(String yaml) throws Exception {
        return schema.validate(IkanosMappers.yaml().readTree(yaml));
    }

    @Test
    void schemaShouldAcceptAFullIntrospectionBlock() throws Exception {
        List<Error> errors = validate(capability(FULL));
        assertTrue(errors.isEmpty(), "Expected no errors, got:\n" + errors);
    }

    @Test
    void schemaShouldAcceptAnIntrospectionBlockWithOnlyItsCredentials() throws Exception {
        List<Error> errors = validate(capability("""
                tokenValidation: introspection
                introspection:
                  clientId: "registry-api"
                  clientSecret: "{{IDP_CLIENT_SECRET}}"
                """));
        assertTrue(errors.isEmpty(), "Expected no errors, got:\n" + errors);
    }

    @Test
    void schemaShouldRefuseAnIntrospectionBlockWithoutClientSecret() throws Exception {
        assertFalse(validate(capability("""
                tokenValidation: introspection
                introspection:
                  clientId: "registry-api"
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseALiteralClientSecret() throws Exception {
        assertFalse(validate(capability("""
                tokenValidation: introspection
                introspection:
                  clientId: "registry-api"
                  clientSecret: "s3cret"
                """)).isEmpty());
    }

    @Test
    void schemaShouldRefuseACacheTtlThatIsNotADuration() throws Exception {
        assertFalse(validate(capability(FULL.replace("PT30S", "60"))).isEmpty());
    }

    @Test
    void schemaShouldRefuseAnUnknownIntrospectionField() throws Exception {
        assertFalse(validate(capability(FULL + "  tokenTypeHint: access_token\n")).isEmpty());
    }

    @Test
    void introspectionBlockShouldBeReadIntoTheSpec() throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue(capability(FULL), IkanosSpec.class);

        OAuth2AuthenticationSpec oauth2 = assertInstanceOf(OAuth2AuthenticationSpec.class,
                spec.getCapability().getExposes().get(0).getAuthentication());
        assertTrue(oauth2.usesIntrospection());
        OAuth2IntrospectionSpec introspection = oauth2.getIntrospection();
        assertEquals("registry-api", introspection.getClientId());
        assertEquals("{{IDP_CLIENT_SECRET}}", introspection.getClientSecret());
        assertEquals("https://idp.example.com/realms/registry/introspect",
                introspection.getEndpoint());
        assertEquals("PT30S", introspection.cacheTtlOrDefault());
    }

    @Test
    void cacheTtlShouldDefaultToOneMinute() {
        OAuth2IntrospectionSpec introspection = new OAuth2IntrospectionSpec();

        assertNull(introspection.getCacheTtl());
        assertEquals("PT1M", introspection.cacheTtlOrDefault());
    }
}
