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
package io.ikanos.engine;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.databind.node.StringNode;
import io.ikanos.Capability;
import io.ikanos.engine.step.StepHandler;

class CapabilityBuilderTest {

    @Test
    void buildShouldThrowWhenNoCapabilityLoaded() {
        assertThrows(IllegalStateException.class, () -> Capability.builder().build());
    }

    @Test
    void capabilityFromClasspathShouldLoadYaml() {
        Capability capability = Capability.builder()
                .loadFromClasspath("/embedding/embedding-capability.yaml")
                .build();

        assertNotNull(capability);
        assertEquals("Embedding Test", capability.getSpec().getInfo().getTitle());
    }

    @Test
    void capabilityFromClasspathShouldThrowOnMissingResource() {
        assertThrows(IllegalArgumentException.class,
                () -> Capability.builder().loadFromClasspath("/nonexistent.yaml"));
    }

    @Test
    void capabilityFromClasspathShouldRejectYamlAlias() {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Capability.builder()
                        .loadFromClasspath("/yaml-aliases/alias-capability.yaml"));

        String message = error.getCause().getMessage();
        assertTrue(message.contains("*list-inputs"), message);
        assertTrue(message.contains("line: 36"), message);
    }

    @Test
    void capabilityFromFileShouldRejectYamlAlias() throws Exception {
        java.nio.file.Path file = java.nio.file.Path.of(getClass()
                .getResource("/yaml-aliases/alias-capability.yaml").toURI());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Capability.builder().loadFromFile(file));

        assertTrue(error.getCause().getMessage().contains("*list-inputs"),
                error.getCause().getMessage());
    }

    private static final String HEADER = "ikanos: \"1.0.0-beta12\"\ninfo:\n  title: \"Probe\"\n";

    private static java.nio.file.Path write(java.nio.file.Path dir, String text) throws Exception {
        return java.nio.file.Files.writeString(dir.resolve("capability.yml"), text);
    }

    @Test
    void capabilityFromFileShouldRefuseTheBillionLaughs(@TempDir java.nio.file.Path dir)
            throws Exception {
        StringBuilder bomb = new StringBuilder(HEADER).append("a: &a [\"lol\",\"lol\"]\n");
        for (char level = 'b'; level <= 'j'; level++) {
            bomb.append(level).append(": &").append(level).append(" [")
                    .append(("*" + (char) (level - 1) + ",").repeat(9))
                    .append('*').append((char) (level - 1)).append("]\n");
        }
        java.nio.file.Path file = write(dir, bomb.toString());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Capability.builder().loadFromFile(file));

        String message = error.getCause().getMessage();
        assertTrue(message.startsWith(file + ": YAML alias '*a' is not supported"), message);
        assertFalse(message.contains("lol"), message);
    }

    @Test
    void capabilityFromFileShouldRefuseADocumentNestedTooDeep(@TempDir java.nio.file.Path dir)
            throws Exception {
        java.nio.file.Path file = write(dir, HEADER + "x: " + "[".repeat(100) + "]".repeat(100)
                + "\n");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Capability.builder().loadFromFile(file));

        String message = error.getCause().getMessage();
        assertTrue(message.startsWith(file + ": the document nests mappings and lists deeper"
                + " than 100 levels"), message);
    }

    @Test
    void capabilityFromFileShouldRefuseAnOversizedDocument(@TempDir java.nio.file.Path dir)
            throws Exception {
        java.nio.file.Path file = write(dir, HEADER + "  description: \""
                + "x".repeat(3 * 1024 * 1024) + "\"\n");

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> Capability.builder().loadFromFile(file));

        String message = error.getCause().getMessage();
        assertTrue(message.startsWith(file + ": the document is"), message);
        assertTrue(message.contains("over the 3145728-byte limit"), message);
        assertFalse(message.contains("xxx"), message);
    }

    @Test
    void stepHandlerShouldRegisterHandler() {
        StepHandler handler = ctx -> StringNode.valueOf("test");

        Capability capability = Capability.builder()
                .loadFromClasspath("/embedding/embedding-capability.yaml")
                .stepHandler("do-greet", handler)
                .build();

        assertNotNull(capability.getStepHandlerRegistry());
        assertTrue(capability.getStepHandlerRegistry().has("do-greet"));
    }
}
