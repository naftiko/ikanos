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
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * A forward-mode {@code trustedResponseHeaders} entry that the engine never relays fails at load
 * time and in {@code ikanos validate} (#1002).
 */
class TrustedResponseHeadersTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    @Test
    void validateShouldAcceptNullList() {
        assertDoesNotThrow(() -> TrustedResponseHeaders.validate(null, "here"));
    }

    @Test
    void validateShouldAcceptCustomHeaders() {
        assertDoesNotThrow(
                () -> TrustedResponseHeaders.validate(List.of("X-Request-Id", "Link"), "here"));
    }

    @Test
    void validateShouldRefuseBlankEntry() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TrustedResponseHeaders.validate(List.of("  "), "here"));
        assertTrue(e.getMessage().contains("blank entry"), e.getMessage());
    }

    @Test
    void validateShouldRefuseNullEntry() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TrustedResponseHeaders.validate(Arrays.asList((String) null), "here"));
        assertTrue(e.getMessage().contains("blank entry"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Connection", " transfer-encoding ", "Content-Length"})
    void validateShouldRefuseHopByHopHeader(String name) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TrustedResponseHeaders.validate(List.of(name), "here"));
        assertTrue(e.getMessage().contains("hop-by-hop"), e.getMessage());
        assertTrue(e.getMessage().contains("here"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"Server", "Access-Control-Allow-Origin", "AUTHORIZATION"})
    void validateShouldRefuseHeaderThatCannotBeRelayed(String name) {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> TrustedResponseHeaders.validate(List.of(name), "here"));
        assertTrue(e.getMessage().contains("cannot relay"), e.getMessage());
    }

    @Test
    void findErrorsShouldBeEmptyWhenSpecIsNull() {
        assertTrue(TrustedResponseHeaders.findErrors(null).isEmpty());
    }

    @Test
    void findErrorsShouldBeEmptyWhenListIsValid() throws Exception {
        assertTrue(TrustedResponseHeaders.findErrors(spec("X-Request-Id")).isEmpty());
    }

    @Test
    void findErrorsShouldNameResourceAndNamespaceOfRefusedList() throws Exception {
        List<String> errors = TrustedResponseHeaders.findErrors(spec("Connection"));

        assertEquals(1, errors.size(), errors.toString());
        assertTrue(errors.get(0).contains("REST resource '/proxy/{{path}}' in 'proxy'"),
                errors.get(0));
        assertTrue(errors.get(0).contains("Connection"), errors.get(0));
    }

    @Test
    void findErrorsShouldSkipResourceWithoutForward() throws Exception {
        IkanosSpec spec = IkanosMappers.lenientYaml().readValue("""
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "rest"
                      address: "localhost"
                      port: 0
                      namespace: "test"
                      resources:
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
                """.formatted(IKANOS), IkanosSpec.class);

        assertTrue(TrustedResponseHeaders.findErrors(spec).isEmpty());
    }

    private static IkanosSpec spec(String header) throws Exception {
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
                            trustedResponseHeaders:
                              - %s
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
                """.formatted(IKANOS, header), IkanosSpec.class);
    }
}
