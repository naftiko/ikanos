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
package io.ikanos.bootstrap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.JsonNode;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * {@link CapabilityRuntime} validates a capability as {@code ikanos validate} does before serving
 * it, and refuses an invalid one unless told to allow it (#1549).
 */
class CapabilityRuntimeValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    @TempDir
    Path tempDir;

    private static JsonNode yaml(String text) {
        return IkanosMappers.yaml().readTree(text);
    }

    private static String valid() {
        return """
                ikanos: "%s"
                info:
                  title: Valid
                  description: A capability that validates.
                capability:
                  exposes:
                    - type: control
                      address: localhost
                      port: 9199
                """.formatted(IKANOS);
    }

    /** No {@code info.description}, an unknown top-level key: two schema errors. */
    private static String invalid() {
        return """
                ikanos: "%s"
                info:
                  title: Invalid
                surprise: true
                capability:
                  exposes:
                    - type: control
                      address: localhost
                      port: 9199
                """.formatted(IKANOS);
    }

    @Test
    void validateShouldAcceptAValidCapability() {
        assertDoesNotThrow(() -> CapabilityRuntime.validate("valid.yml", yaml(valid()), tempDir,
                false));
    }

    @Test
    void validateShouldRefuseAnInvalidCapabilityAndListItsErrors() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CapabilityRuntime.validate("invalid.yml", yaml(invalid()), tempDir, false));

        assertTrue(e.getMessage().startsWith("invalid.yml is not a valid capability ("),
                e.getMessage());
        assertTrue(e.getMessage().contains("[1] "), e.getMessage());
        assertTrue(e.getMessage().contains("description"), e.getMessage());
        assertTrue(e.getMessage().contains("surprise"), e.getMessage());
        assertTrue(e.getMessage().contains("serve it anyway with --allow-invalid (IKANOS_ALLOW_INVALID=true"),
                e.getMessage());
    }

    @Test
    void validateShouldLetAnInvalidCapabilityThroughWhenAllowed() {
        assertDoesNotThrow(() -> CapabilityRuntime.validate("invalid.yml", yaml(invalid()),
                tempDir, true));
    }

    @Test
    void validateShouldShowOnlyTheFirstErrorsAndPointToIkanosValidate() {
        StringBuilder tags = new StringBuilder();
        for (int i = 0; i < CapabilityRuntime.ERRORS_SHOWN + 5; i++) {
            tags.append("unknown").append(i).append(": true\n");
        }
        String document = invalid() + tags;

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CapabilityRuntime.validate("many.yml", yaml(document), tempDir, false));

        assertTrue(e.getMessage().contains("[" + CapabilityRuntime.ERRORS_SHOWN + "] "),
                e.getMessage());
        assertFalse(e.getMessage().contains("[" + (CapabilityRuntime.ERRORS_SHOWN + 1) + "] "),
                e.getMessage());
        assertTrue(e.getMessage().contains("run ikanos validate many.yml for all"),
                e.getMessage());
    }

    @Test
    void loadShouldRefuseAnInvalidFileBeforeBuildingTheCapability() throws Exception {
        Path file = tempDir.resolve("invalid.yml");
        Files.writeString(file, invalid());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new CapabilityRuntime().load(file.toString(), null, false));

        assertTrue(e.getMessage().contains("is not a valid capability"), e.getMessage());
    }

    @Test
    void serveShouldExitWithOneForAnInvalidFile() throws Exception {
        Path file = tempDir.resolve("invalid.yml");
        Files.writeString(file, invalid());

        assertEquals(1, new CapabilityRuntime().serve(file.toString()));
    }
}
