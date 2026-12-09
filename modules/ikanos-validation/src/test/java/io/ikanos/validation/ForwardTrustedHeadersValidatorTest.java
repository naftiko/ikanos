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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * A forward-mode {@code trustedHeaders} entry that the engine can never send upstream fails at
 * load time and in {@code ikanos validate} (#1001).
 */
class ForwardTrustedHeadersValidatorTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    @Test
    void findErrorsShouldBeEmptyWhenSpecIsNull() {
        assertTrue(ForwardTrustedHeadersValidator.findErrors(null).isEmpty());
    }

    @Test
    void validateShouldAcceptNullSpec() {
        assertDoesNotThrow(() -> ForwardTrustedHeadersValidator.validate(null));
    }

    @Test
    void findErrorsShouldBeEmptyWhenHeadersCanBeSent() throws Exception {
        assertTrue(ForwardTrustedHeadersValidator.findErrors(spec("""
                            trustedHeaders:
                              - X-Request-Id
                              - Authorization
                """)).isEmpty());
    }

    @Test
    void findErrorsShouldBeEmptyWhenNoHeadersAreTrusted() throws Exception {
        assertTrue(ForwardTrustedHeadersValidator.findErrors(spec("")).isEmpty());
    }

    @Test
    void findErrorsShouldNameEachHeaderThatCannotBeSent() throws Exception {
        List<String> errors = ForwardTrustedHeadersValidator.findErrors(spec("""
                            trustedHeaders:
                              - Host
                              - X-Request-Id
                              - Connection
                """));

        assertEquals(2, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("REST resource '/proxy/{{path}}' in 'proxy'"),
                errors.get(0));
        assertTrue(errors.get(0).contains("'Host'"), errors.get(0));
        assertTrue(errors.get(0).contains("is set by the HTTP connector"), errors.get(0));
        assertTrue(errors.get(1).contains("'Connection'"), errors.get(1));
        assertTrue(errors.get(1).contains("hop-by-hop"), errors.get(1));
    }

    @Test
    void validateShouldJoinEveryErrorIntoOneMessage() throws Exception {
        IkanosSpec spec = spec("""
                            trustedHeaders:
                              - Host
                              - Upgrade
                """);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ForwardTrustedHeadersValidator.validate(spec));
        assertTrue(e.getMessage().contains("'Host'"), e.getMessage());
        assertTrue(e.getMessage().contains("; "), e.getMessage());
        assertTrue(e.getMessage().contains("'Upgrade'"), e.getMessage());
    }

    @Test
    void validateShouldAcceptSendableHeaders() throws Exception {
        IkanosSpec spec = spec("""
                            trustedHeaders:
                              - X-Tenant
                """);

        assertDoesNotThrow(() -> ForwardTrustedHeadersValidator.validate(spec));
    }

    private static IkanosSpec spec(String trusted) throws Exception {
        return IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "proxy"
                      resources:
                        proxy:
                          path: "/proxy/{{path}}"
                          forward:
                            targetNamespace: up
                %s
                        items:
                          path: "/items"
                          operations:
                            get:
                              method: "GET"
                              call: up.list
                  consumes:
                    - type: "http"
                      namespace: "up"
                      baseUri: "http://localhost:9/v1"
                      resources:
                        items:
                          path: "/items"
                          operations:
                            list:
                              method: GET
                """.formatted(IKANOS, trusted.stripTrailing()), IkanosSpec.class);
    }
}
