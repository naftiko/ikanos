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
package io.ikanos;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.spec.util.VersionHelper;
import io.ikanos.utils.TestUtils;

/**
 * The placement the operator gives a capability ({@code IKANOS_REPLICAS},
 * {@code IKANOS_DURABILITY_STORE}) is checked when the capability loads, before any store opens
 * (#1205).
 */
class CapabilityPlacementTest {

    @TempDir
    Path tempDir;

    private String yaml() {
        return """
                ikanos: "%s"
                info:
                  display: Placement
                  description: A local-mode capability
                capability:
                  exposes:
                  - type: control
                    address: localhost
                    port: 9335
                    durability:
                      mode: local
                      store:
                        type: h2
                        path: %s
                """.formatted(VersionHelper.getSchemaVersion(),
                tempDir.resolve("durable").toString().replace('\\', '/'));
    }

    private static Function<String, String> environment(Map<String, String> variables) {
        return variables::get;
    }

    @Test
    void aLocalCapabilityRunAsSeveralReplicasShouldFailTheLoadBeforeCreatingItsStore()
            throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new Capability(TestUtils.parseYaml(yaml()), null,
                        environment(Map.of("IKANOS_REPLICAS", "3"))));

        assertTrue(e.getMessage().contains("3 replicas"), e.getMessage());
        try (Stream<Path> files = Files.list(tempDir)) {
            assertEquals(List.of(), files.toList(),
                    "A mismatch never creates the store's file");
        }
    }

    @Test
    void anOperatorStoreOnlyTheOperatorCanSetShouldNotBeOfferedAsACapabilityFix()
            throws Exception {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new Capability(TestUtils.parseYaml(yaml()), null,
                        environment(Map.of("IKANOS_DURABILITY_STORE", "temporal"))));

        assertTrue(e.getMessage().contains("Set spec.durability.store to 'h2'"), e.getMessage());
        assertFalse(e.getMessage().contains("store type 'temporal'"), e.getMessage());
        assertFalse(Files.exists(tempDir.resolve("durable.mv.db")), "No store was opened");
    }

    @Test
    void theCapabilityShouldLoadWhenThePlacementMatchesItsDurability() throws Exception {
        Capability capability = new Capability(TestUtils.parseYaml(yaml()), null,
                environment(Map.of("IKANOS_DURABILITY_STORE", "h2", "IKANOS_REPLICAS", "1")));
        try {
            assertEquals("local", capability.getDurability().mode());
        } finally {
            capability.stop();
        }
    }
}
