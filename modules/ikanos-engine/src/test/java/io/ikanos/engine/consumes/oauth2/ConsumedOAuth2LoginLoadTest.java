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
package io.ikanos.engine.consumes.oauth2;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/** Loading a capability whose consumed adapter needs a login (#1336). */
class ConsumedOAuth2LoginLoadTest {

    private static final String ISSUER = "https://idp.example.com";

    @TempDir
    Path directory;

    private void load(String login) throws Exception {
        load(login, "secrets.json");
    }

    private void load(String login, String file) throws Exception {
        Path secrets = directory.resolve(file);
        if (login != null) {
            Files.writeString(secrets,
                    IkanosMappers.json().writeValueAsString(Map.of("crm-login", login)));
        }
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                info: { title: CRM, description: Reads the CRM. }
                capability:
                  binds:
                    - namespace: secrets
                      description: The credentials.
                      location: "%s"
                      keys: { CRM_LOGIN: crm-login }
                  consumes:
                    - type: mcp
                      namespace: crm
                      description: The CRM.
                      endpoint: "https://mcp.example.com/mcp"
                      authentication:
                        type: oauth2
                        grant: authorizationCode
                        issuer: "%s"
                        clientId: mine
                        login: "{{secrets.CRM_LOGIN}}"
                      tools:
                        get-account: { description: Retrieve one account }
                  exposes:
                    - type: mcp
                      namespace: assistant
                      port: 3001
                      tools:
                        get-account: { description: Retrieve one account, call: crm.get-account }
                """.formatted(VersionHelper.getSchemaVersion(), secrets.toUri(), ISSUER),
                IkanosSpec.class);
        new Capability(spec);
    }

    private static String login(String issuer, String resource) {
        return new OAuth2Login(issuer, OAuth2Login.Registration.DECLARED, "mine", null, null,
                "none", null, null, resource, List.of(), "r3fresh", null, null).toJson();
    }

    private String refusal(String login) {
        String message = assertThrows(IllegalArgumentException.class, () -> load(login))
                .getMessage();
        assertTrue(message.contains("ikanos auth login <capability file> --namespace crm"),
                message);
        assertFalse(message.contains("r3fresh"), message);
        return message;
    }

    @Test
    void capabilityShouldLoadWithTheLoginOfItsServer() {
        assertDoesNotThrow(() -> load(login(ISSUER, "https://mcp.example.com/mcp")));
    }

    @Test
    void capabilityShouldNameTheIssuerAndCommandWhenNobodySignedIn() {
        assertTrue(refusal(null).contains("has no login at " + ISSUER));
    }

    @Test
    void capabilityShouldNameTheCommandWhenTheBindsFileIsStillEmpty() throws Exception {
        Files.writeString(directory.resolve("logins.yaml"), "# filled by ikanos auth login\n");
        String message = assertThrows(IllegalArgumentException.class,
                () -> load(null, "logins.yaml")).getMessage();
        assertTrue(message.contains("ikanos auth login"), message);
    }

    @Test
    void capabilityShouldRefuseTheLoginOfAnotherIssuer() {
        assertTrue(refusal(login("https://old.example.com", null))
                .contains("https://old.example.com"));
    }

    @Test
    void capabilityShouldRefuseTheLoginOfAnotherServer() {
        assertTrue(refusal(login(ISSUER, "https://other.example.com/mcp"))
                .contains("https://other.example.com/mcp"));
    }
}
