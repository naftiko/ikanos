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
package io.ikanos.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.Cli;
import io.ikanos.spec.util.IkanosMappers;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

/** {@code ikanos export asyncapi} (plan item 27). */
class ExportAsyncApiCommandTest {

    @TempDir
    Path tempDir;

    private Path eventsCapability() throws Exception {
        Path file = tempDir.resolve("events.yml");
        try (InputStream in = getClass().getResourceAsStream("/events/events-capability.yml")) {
            Files.write(file, in.readAllBytes());
        }
        return file;
    }

    @Test
    void exportShouldWriteTheExposedEventsAsAnAsyncApiDocument() throws Exception {
        Path output = tempDir.resolve("asyncapi.json");

        int exitCode = new CommandLine(new Cli()).execute("export", "asyncapi",
                eventsCapability().toString(), "-f", "json", "-o", output.toString());

        assertEquals(0, exitCode);
        JsonNode document = IkanosMappers.json().readTree(Files.readString(output));
        assertEquals("3.1.0", document.path("asyncapi").asString());
        assertTrue(document.path("channels").has("shipyard-events.ship-departed"),
                document.toString());
        assertTrue(document.path("channels").has("shipyard-events.status-changed"),
                document.toString());
    }

    @Test
    void exportShouldFailForAnAdapterThatExposesNoEvents() throws Exception {
        int exitCode = new CommandLine(new Cli()).execute("export", "asyncapi",
                eventsCapability().toString(), "-a", "unknown",
                "-o", tempDir.resolve("out.yaml").toString());

        assertEquals(1, exitCode);
    }
}
