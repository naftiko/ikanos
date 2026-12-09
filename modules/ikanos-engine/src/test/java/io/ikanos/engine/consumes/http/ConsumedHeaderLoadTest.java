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
package io.ikanos.engine.consumes.http;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.api.Test;
import io.ikanos.Capability;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * A static consumed header value the engine can never send fails at load time and in
 * {@code ikanos validate}, instead of failing or being dropped on every call (#1001).
 */
class ConsumedHeaderLoadTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    @Test
    void capabilityShouldRefuseStaticHeaderValueThatCannotBeParsed() throws Exception {
        IkanosSpec spec = spec("""
                      inputParameters:
                        If-Match:
                          in: header
                          value: "v1"
                """, "", "");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> new Capability(spec),
                "#1001: a static header value that can never be sent must fail at load time");
        assertTrue(error.getMessage().contains("If-Match"), error.getMessage());
        assertFalse(error.getMessage().contains("v1"), error.getMessage());
    }

    @Test
    void capabilityShouldLoadWhenHeaderValueIsOnlyKnownPerCall() throws Exception {
        assertNotNull(new Capability(spec("""
                      inputParameters:
                        If-Match:
                          in: header
                          value: "{{etag}}"
                """, "", "")));
    }

    /**
     * A capability whose consumed adapter {@code up} carries the given adapter-, resource- and
     * operation-level YAML fragments. Each fragment is indented, relative to its closing
     * delimiter, at the level it takes in the capability (6, 10 and 14 spaces).
     */
    private static IkanosSpec spec(String adapter, String resource, String operation)
            throws Exception {
        return IkanosMappers.lenientYaml().readValue("""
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
                %s
                      resources:
                        items:
                          path: "/items"
                %s
                          operations:
                            list:
                              method: GET
                %s
                """.formatted(IKANOS, adapter.stripTrailing(), resource.stripTrailing(),
                operation.stripTrailing()), IkanosSpec.class);
    }
}
