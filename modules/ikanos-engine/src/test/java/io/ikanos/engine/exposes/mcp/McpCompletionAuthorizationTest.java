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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.JsonNode;

/**
 * A {@code completion/complete} answers to the authorization of the prompt or resource template
 * it completes, as {@code prompts/get} and {@code resources/read} do, so the values an argument
 * suggests are not shown to a caller who may not get the prompt or read the resource.
 */
class McpCompletionAuthorizationTest {

    private static final String YAML = """
            ikanos: "%s"
            info:
              title: Completion authorization
              description: Completions of prompts and templates that declare an authorization
            capability:
              exposes:
              - type: mcp
                address: localhost
                port: 9141
                namespace: fleet
                authentication:
                  type: oauth2
                  authorizationServerUri: https://idp.example.org
                  resource: https://app.example.org/mcp
                  scopes: [fleet.read, fleet.admin]
                authorization:
                  scopes: [fleet.read]
                resources:
                  ship:
                    title: Ship
                    uri: data://ships/{ship_class}
                    description: A ship of a class
                    mimeType: application/json
                    authorization:
                      scopes: [fleet.admin]
                    call: mock-api.get-ship
                    with:
                      ship_class: '{{ship_class}}'
                    completions:
                      ship_class:
                        values: [frigate]
                prompts:
                  brief:
                    title: Brief
                    description: Brief on a class
                    authorization:
                      scopes: [fleet.admin]
                    arguments:
                      ship_class:
                        description: The class
                        completions:
                          values: [frigate]
                    template:
                    - role: user
                      content: Brief on {{ship_class}}.
                  open:
                    title: Open
                    description: Open prompt
                    arguments:
                      ship_class:
                        description: The class
                        completions:
                          values: [frigate]
                    template:
                    - role: user
                      content: Open on {{ship_class}}.
              consumes:
              - type: http
                namespace: mock-api
                baseUri: http://localhost:8080/v1
                resources:
                  ship:
                    path: ships/{{ship_class}}
                    operations:
                      get-ship:
                        method: GET
            """.formatted(VersionHelper.getSchemaVersion());

    @Test
    void completionShouldGetTheAuthorizationOfThePromptItCompletes() throws Exception {
        ProtocolDispatcher dispatcher = dispatcher();

        assertEquals(List.of("fleet.admin"), scopes(dispatcher, ref("ref/prompt", "name", "brief")));
        assertEquals(List.of("fleet.read"), scopes(dispatcher, ref("ref/prompt", "name", "open")));
    }

    @Test
    void completionShouldGetTheAuthorizationOfTheResourceTemplateItCompletes() throws Exception {
        ProtocolDispatcher dispatcher = dispatcher();

        assertEquals(List.of("fleet.admin"),
                scopes(dispatcher, ref("ref/resource", "uri", "data://ships/{ship_class}")));
    }

    @Test
    void completionShouldGetTheAdapterAuthorizationForAnUnknownRef() throws Exception {
        ProtocolDispatcher dispatcher = dispatcher();

        assertEquals(List.of("fleet.read"), scopes(dispatcher, ref("ref/prompt", "name", "nope")));
        assertEquals(List.of("fleet.read"), scopes(dispatcher, ref("ref/other", "name", "brief")));
    }

    private static List<String> scopes(ProtocolDispatcher dispatcher, String ref)
            throws Exception {
        JsonNode request = IkanosMappers.json().readTree("{\"jsonrpc\":\"2.0\",\"id\":1,"
                + "\"method\":\"completion/complete\",\"params\":{\"ref\":" + ref
                + ",\"argument\":{\"name\":\"ship_class\",\"value\":\"\"}}}");
        AuthorizationSpec requirement = dispatcher.requirementFor(request);
        assertTrue(requirement != null, "a requirement applies");
        return requirement.getScopes();
    }

    private static String ref(String type, String key, String value) {
        return "{\"type\":\"" + type + "\",\"" + key + "\":\"" + value + "\"}";
    }

    private static ProtocolDispatcher dispatcher() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(YAML, IkanosSpec.class);
        Capability capability = new Capability(spec);
        return new ProtocolDispatcher((McpServerAdapter) capability.getServerAdapters().get(0));
    }
}
