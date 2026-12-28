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
package io.ikanos.validation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * The load-time rules of {@code authorization.policy} (#1068) that {@code ikanos validate} reports:
 * where a policy may be declared, its {@code call} and its {@code allow} rule.
 */
class AuthorizationPolicyRulesTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    /** A policy that asks entitlements.can-read, with an {@code allow} rule to fill in. */
    private static final String POLICY = """
            authorization:
              policy:
                call: "%s"
                with:
                  user: "{{auth.claims.sub}}"
                allow: "%s"
            """;

    private static String policy(String call, String allow) {
        return POLICY.formatted(call, allow);
    }

    private static final String VALID = policy("entitlements.can-read", "$.allowed == true");

    @Test
    void findErrorsShouldAcceptPoliciesOnRestResourceOperationAndMcpTool() throws Exception {
        assertEquals(List.of(), errors(rest(VALID, VALID)));
        assertEquals(List.of(), errors(mcp("", VALID, "")));
    }

    @Test
    void findErrorsShouldRefuseAPolicyOnAnAdapter() throws Exception {
        String anchor = "      resources:\n        records:\n";
        assertSingleError(errors(rest("", "").replace(anchor, VALID.indent(6) + anchor)),
                "the adapter declares a 'policy', which only a REST resource or operation or an"
                        + " MCP tool supports");
    }

    @Test
    void findErrorsShouldRefuseAPolicyOnAnMcpResource() throws Exception {
        assertSingleError(errors(mcp("", "", VALID)), "resource 'catalog' declares a 'policy'");
    }

    @Test
    void findErrorsShouldRefuseAnAllowRuleThatDoesNotParse() throws Exception {
        assertSingleError(errors(rest("", policy("entitlements.can-read", "$.allowed"))),
                "operation 'records.get-record' declares a 'policy' whose 'allow' does not parse");
    }

    @Test
    void findErrorsShouldRefuseACallThatIsNotQualified() throws Exception {
        assertSingleError(errors(rest(policy("can-read", "$.allowed == true"), "")),
                "resource 'records' declares a 'policy' whose 'call' ('can-read') is not"
                        + " 'namespace.operation'");
    }

    @Test
    void findErrorsShouldRefuseAnOperationTheConsumedAdapterDoesNotDeclare() throws Exception {
        assertSingleError(errors(mcp("", policy("entitlements.can-fly", "$.ok == true"), "")),
                "tool 'read-record' declares a 'policy' that calls 'entitlements.can-fly', whose"
                        + " consumed adapter 'entitlements' has no operation 'can-fly'");
    }

    @Test
    void findErrorsShouldRefuseAFlowOrAnUnknownNamespace() throws Exception {
        assertSingleError(errors(rest(policy("records.read-record", "$.ok == true"), "")),
                "calls 'records.read-record', which names no consumed adapter");
    }

    @Test
    void findErrorsShouldNotRequireOAuth2ForAPolicyAlone() throws Exception {
        String bearer = rest(VALID, "").replace("""
                        type: "oauth2"
                        authorizationServerUri: "https://idp.example.org/realms/app"
                        resource: "https://app.example.org/api"
                """, """
                        type: "bearer"
                        token: "secret"
                """);
        assertEquals(List.of(), errors(bearer));
    }

    private static void assertSingleError(List<String> errors, String expected) {
        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains(expected), errors.get(0));
    }

    private static List<String> errors(String yaml) throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);
        return AuthorizationRules.findErrors(spec);
    }

    /** A REST adapter with one resource and one operation, each with an optional block. */
    private static String rest(String resource, String operation) {
        return """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      port: 8080
                      namespace: "records-rest"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "https://idp.example.org/realms/app"
                        resource: "https://app.example.org/api"
                      resources:
                        records:
                          path: "/records/{{id}}"
                %s
                          operations:
                            get-record:
                              method: "GET"
                %s
                              call: "store.get-record"
                %s""".formatted(IKANOS, resource.indent(10), operation.indent(14), CONSUMES);
    }

    /** An HTTP MCP adapter with one tool and one resource, each with an optional block. */
    private static String mcp(String adapter, String tool, String resource) {
        return """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "mcp"
                      port: 8080
                      namespace: "records-mcp"
                      description: "Records"
                      authentication:
                        type: "oauth2"
                        authorizationServerUri: "https://idp.example.org/realms/app"
                        resource: "https://app.example.org/mcp"
                %s
                      tools:
                        read-record:
                          description: "Reads a record"
                %s
                          call: "store.get-record"
                      resources:
                        catalog:
                          description: "The catalog"
                          uri: "shop://catalog"
                          location: "file:///./catalog"
                %s
                %s""".formatted(IKANOS, adapter.indent(6), tool.indent(10), resource.indent(10),
                CONSUMES);
    }

    private static final String CONSUMES = """
              aggregates:
                - namespace: "records"
                  flows:
                    read-record:
                      description: "Reads a record."
                      outputParameters:
                        status:
                          type: "string"
                          value: "read"
              consumes:
                - type: "http"
                  namespace: "store"
                  baseUri: "https://store.example.org"
                  resources:
                    record:
                      path: "/records/{{id}}"
                      operations:
                        get-record:
                          method: "GET"
                - type: "http"
                  namespace: "entitlements"
                  baseUri: "https://entitlements.example.org"
                  resources:
                    decision:
                      path: "/decide"
                      operations:
                        can-read:
                          method: "GET"
            """;
}
