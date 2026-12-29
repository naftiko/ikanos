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
package io.ikanos.engine.exposes.rest;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.nio.file.Paths;

import org.junit.jupiter.api.Test;

import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import io.ikanos.spec.util.YamlAliases;

/**
 * A capability whose declared REST responses select the answer ({@code when}, a response body,
 * {@code headers}) is refused when it loads until the REST port selects responses (#1546), and
 * one whose responses only document the operation loads as before.
 */
class UnsupportedResponseSelectionTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();
    private static final Path DIR = Paths.get("src", "test", "resources").toAbsolutePath();

    private static String capability(String responses) {
        return """
                ikanos: "%s"
                info:
                  title: "Rules"
                  description: "Declared responses"
                capability:
                  consumes:
                    - type: http
                      namespace: rules
                      baseUri: "http://localhost:1"
                      resources:
                        commands:
                          path: "/commands"
                          operations:
                            apply-command:
                              method: POST
                  exposes:
                    - type: rest
                      port: 0
                      namespace: rules-api
                      resources:
                        commands:
                          path: "/commands"
                          operations:
                            apply:
                              method: POST
                              call: rules.apply-command
                              outputParameters:
                                - type: object
                                  mapping: "$.body"
                              responses:
                %s
                """.formatted(IKANOS, responses.indent(16).stripTrailing());
    }

    private static void load(String yaml) throws Exception {
        IkanosSpec spec = IkanosMappers.yaml().readValue(
                YamlAliases.reject(yaml.getBytes(StandardCharsets.UTF_8)), IkanosSpec.class);
        new Capability(spec, DIR.toString());
    }

    private static void assertRefused(String responses) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> load(capability(responses)));
        assertTrue(error.getMessage().contains("REST operation 'POST /commands': declared"
                + " response selection ('when', headers, a response body) is not supported"
                + " yet"), error.getMessage());
    }

    @Test
    void capabilityShouldFailToLoadWhenAResponseDeclaresWhen() {
        assertRefused("""
                "200":
                  description: Accepted
                "422":
                  when: "output.ok == false"
                """);
    }

    @Test
    void capabilityShouldFailToLoadWhenAResponseDeclaresItsOwnBody() {
        assertRefused("""
                "200":
                  outputParameters:
                    - type: object
                      mapping: "$.body.result"
                """);
    }

    @Test
    void capabilityShouldFailToLoadWhenAResponseDeclaresHeaders() {
        assertRefused("""
                "201":
                  headers:
                    Location:
                      mapping: "$.body.href"
                """);
    }

    @Test
    void capabilityShouldReportAnInvalidWhenBeforeRefusingIt() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> load(capability("""
                        "422":
                          when: "output.ok =="
                        """)));

        assertTrue(error.getMessage().contains("The 'when' of response '422' of REST operation"
                + " 'POST /commands' is not a valid CEL expression"), error.getMessage());
    }

    @Test
    void capabilityShouldLoadWhenResponsesOnlyDocumentTheOperation() {
        assertDoesNotThrow(() -> load(capability("""
                "200":
                  description: Accepted
                  content:
                    application/json:
                      schema:
                        type: object
                "201":
                  description: Created
                "404":
                  description: Not found
                """)));
    }
}
