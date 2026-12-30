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
package io.ikanos.engine.consumes;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * What a capability must not load with when it reaches a consumed adapter with
 * {@code propagation: exchange} (#1631): no caller to exchange the token of, or an answer that one
 * caller could get from another.
 */
class ConsumedCallerExposureTest {

    private static final String OAUTH2 = """
            authentication:
              type: oauth2
              authorizationServerUri: https://idp.example.com
              resource: https://api.example.com
            """;

    private static final String FLOWS = """
            aggregates:
              - label: Records
                namespace: records
                flows:
                  read:
                    description: Read a record
                    call: crm.get-record
                  nested:
                    description: Read a record through another flow, in a track
                    steps:
                      - name: all
                        type: parallel
                        tracks:
                          - name: one
                            type: sequence
                            steps:
                              - name: fetch
                                type: call
                                what: records.read
                  publish:
                    description: Upload a record
                    inputParameters:
                      scan: { type: file, description: The scan. }
                    upload:
                      presign:
                        call: crm.get-record
                        expiresAt: "$.expiresAt"
                      verify:
                        call: open.get-page
                    call: open.get-page
            """;

    private static String capability(String propagation, String flows, String exposes) {
        return """
                ikanos: "%s"
                capability:
                  consumes:
                    - type: http
                      namespace: crm
                      baseUri: https://crm.example.com
                      authentication:
                        type: oauth2
                        %s
                        tokenEndpoint: https://idp.example.com/token
                        clientId: gateway
                        clientSecret: gateway-secret
                      resources:
                        record:
                          path: /record
                          operations:
                            get-record: { method: GET }
                    - type: http
                      namespace: open
                      baseUri: https://open.example.com
                      resources:
                        page:
                          path: /page
                          operations:
                            get-page: { method: GET }
                """.formatted(VersionHelper.getSchemaVersion(), propagation)
                + flows.indent(2) + "  exposes:\n" + exposes.indent(4);
    }

    private static Capability load(String flows, String exposes) throws Exception {
        return new Capability(IkanosMappers.lenientYaml().readValue(
                capability("propagation: exchange", flows, exposes), IkanosSpec.class));
    }

    private static String refusal(String flows, String exposes) {
        Throwable refused = assertThrows(Exception.class, () -> load(flows, exposes));
        while (refused.getCause() != null && !(refused instanceof IllegalArgumentException)) {
            refused = refused.getCause();
        }
        assertTrue(refused instanceof IllegalArgumentException, String.valueOf(refused));
        return refused.getMessage();
    }

    private static String mcp(String authentication, String items) {
        return "- type: mcp\n  port: 0\n  namespace: assistant\n" + authentication.indent(2)
                + items.indent(2);
    }

    private static String rest(String authentication, String resources) {
        return "- type: rest\n  port: 0\n  namespace: api\n" + authentication.indent(2)
                + "  resources:\n" + resources.indent(4);
    }

    /** Every way an entry reaches the adapter, on an exposed adapter with no caller token. */
    @ParameterizedTest
    @ValueSource(strings = {
        "tools: { read: { description: Read, call: crm.get-record } }",
        "tools: { read: { description: Read, ref: records.read } }",
        "tools: { read: { description: Read, ref: records.nested } }",
        "tools: { read: { description: Read, steps: [ { name: a, type: call, what: records.read } ] } }",
        "resources: { read: { uri: 'crm://record', description: Read, call: crm.get-record } }",
        "prompts: { read: { description: Read, call: crm.get-record } }",
    })
    void mcpEntryShouldBeRefusedWithoutOAuth2OnItsAdapter(String items) {
        String message = refusal(FLOWS, mcp("", items));

        assertTrue(message.contains("'read' of namespace 'assistant'"), message);
        assertTrue(message.contains("consumes 'crm'"), message);
        assertTrue(message.contains("needs authentication of type oauth2"), message);
    }

    @Test
    void uploadThatReachesTheAdapterShouldBeRefusedWithoutOAuth2() {
        String message = refusal(FLOWS, mcp("", """
                files: {}
                tools: { publish: { description: Publish, ref: records.publish } }
                """));

        assertTrue(message.contains("consumes 'crm'"), message);
    }

    @Test
    void anotherAuthenticationThanOAuth2ShouldBeRefused() {
        String message = refusal("", mcp("""
                authentication:
                  type: bearer
                  token: static
                """, "tools: { read: { description: Read, call: crm.get-record } }"));

        assertTrue(message.contains("needs authentication of type oauth2"), message);
    }

    /** The token's audience is checked against one of the two: with neither, it is not. */
    @Test
    void oauth2WithoutResourceNorAudienceShouldBeRefused() {
        String unchecked = "authentication:\n  type: oauth2\n"
                + "  authorizationServerUri: https://idp.example.com\n";
        String records = "record: { path: /record, operations: { get: "
                + "{ method: GET, call: crm.get-record } } }";
        String audience = unchecked + "  audience: https://api.example.com\n";

        String message = refusal("", rest(unchecked, records));

        assertTrue(message.contains("needs resource or audience"), message);
        assertDoesNotThrow(() -> load("", rest(audience, records)));
    }

    @Test
    void stdioShouldBeRefused() {
        String message = refusal("", "- type: mcp\n  transport: stdio\n  namespace: assistant\n"
                + "  tools: { read: { description: Read, call: crm.get-record } }\n");

        assertTrue(message.contains("over HTTP"), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "record: { path: /record, operations: { get: { method: GET, call: crm.get-record } } }",
        "record: { path: '/record/{{path}}', forward: { targetNamespace: crm } }",
    })
    void restEntryShouldBeRefusedWithoutOAuth2OnItsAdapter(String resource) {
        String message = refusal("", rest("", resource));

        assertTrue(message.contains("of namespace 'api'"), message);
        assertTrue(message.contains("needs authentication of type oauth2"), message);
    }

    @ParameterizedTest
    @ValueSource(strings = {
        "tools: { read: { description: Read, call: crm.get-record, hints: { readOnly: true }, "
                + "cache: { ttl: PT5M } } }",
        "resources: { read: { uri: 'crm://record', description: Read, call: crm.get-record, "
                + "cache: { ttl: PT5M } } }",
    })
    void cachedEntryShouldBeRefused(String items) {
        assertTrue(refusal("", mcp(OAUTH2, items)).contains("remove cache"));
    }

    @Test
    void publicCacheScopeShouldBeRefusedOnAResourceAndOnAnOperation() {
        String resource = refusal("", mcp(OAUTH2, "resources: { read: { uri: 'crm://record', "
                + "description: Read, call: crm.get-record, cacheScope: public } }"));
        String operation = refusal("", rest(OAUTH2, "record: { path: /record, operations: { get: "
                + "{ method: GET, call: crm.get-record, cacheScope: public } } }"));

        assertTrue(resource.contains("use private"), resource);
        assertTrue(operation.contains("use private"), operation);
    }

    @Test
    void taskFlowShouldBeRefusedEvenWhenNothingExposesIt() {
        String message = refusal("""
                aggregates:
                  - label: Records
                    namespace: records
                    flows:
                      export:
                        description: Export the records
                        semantics: { interaction: { mode: task } }
                        call: crm.get-record
                """, mcp(OAUTH2, "tools: { page: { description: Page, call: open.get-page } }"));

        assertTrue(message.contains("records.export"), message);
        assertTrue(message.contains("mode: task"), message);
    }

    @Test
    void entriesOfAnOAuth2AdapterAndThoseThatReachAnotherApiShouldLoad() {
        assertDoesNotThrow(() -> load(FLOWS, mcp(OAUTH2, """
                tools:
                  read: { description: Read, ref: records.nested }
                """) + rest("", "page: { path: /page, operations: "
                + "{ get: { method: GET, call: open.get-page, cacheScope: public } } }")));
    }

    /** The default identity, that of the capability, keeps loading as it did. */
    @Test
    void serviceIdentityShouldStillLoadWithoutOAuth2() {
        assertDoesNotThrow(() -> new Capability(IkanosMappers.lenientYaml().readValue(
                capability("grant: clientCredentials", FLOWS, mcp("",
                        "tools: { read: { description: Read, call: crm.get-record } }")),
                IkanosSpec.class)));
    }
}
