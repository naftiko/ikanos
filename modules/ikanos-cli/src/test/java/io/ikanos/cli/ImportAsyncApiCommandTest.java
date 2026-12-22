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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import io.ikanos.Cli;
import io.ikanos.spec.util.IkanosMappers;
import picocli.CommandLine;
import tools.jackson.databind.JsonNode;

/** {@code ikanos import asyncapi} (#1492). */
class ImportAsyncApiCommandTest {

    @TempDir
    Path tempDir;

    private Path fixture(String name) throws Exception {
        Path file = tempDir.resolve(name);
        try (InputStream in = getClass().getResourceAsStream("/asyncapi/" + name)) {
            Files.write(file, in.readAllBytes());
        }
        return file;
    }

    private static int run(String... args) {
        return new CommandLine(new Cli()).execute(args);
    }

    @Test
    void importShouldWriteAConsumesDocumentThatValidates() throws Exception {
        Path output = tempDir.resolve("voyages-consumes.yml");

        assertEquals(0, run("import", "asyncapi", fixture("voyages.asyncapi.yml").toString(),
                "-o", output.toString()));

        String yaml = Files.readString(output);
        assertTrue(yaml.startsWith("# @ikanos\n---\n"), yaml);
        JsonNode adapter = IkanosMappers.yaml().readTree(yaml).path("consumes").get(0);
        assertEquals("kafka", adapter.path("type").asString());
        assertEquals("broker.voyages.example:9093", adapter.path("bootstrapServers").asString());
        assertEquals("voyages.ship-departed", adapter.path("events").path("on-ship-departed")
                .path("delivery").path("topic").asString());
        assertEquals(0, run("validate", output.toString()));
    }

    @Test
    void importShouldWriteTheTodosAsCommentsAtTheHeadOfTheYaml() throws Exception {
        Path output = tempDir.resolve("ticker-consumes.yml");

        assertEquals(0, run("import", "asyncapi", fixture("ticker.asyncapi.yml").toString(),
                "-o", output.toString()));

        String yaml = Files.readString(output);
        assertTrue(yaml.contains("# TODO: placeholders written by ikanos import asyncapi"),
                yaml);
        assertTrue(yaml.contains("{{REGION}}"), yaml);
        JsonNode adapter = IkanosMappers.yaml().readTree(yaml).path("consumes").get(0);
        assertEquals("http", adapter.path("type").asString());
        assertEquals("TODO", adapter.path("events").path("on-price").path("eventId")
                .asString());
    }

    @Test
    void importOfAWebSocketDocumentShouldValidateOnceItsEventIdIsFilledIn() throws Exception {
        Path output = tempDir.resolve("quotes-consumes.yml");
        assertEquals(0, run("import", "asyncapi", fixture("quotes.asyncapi.yml").toString(),
                "-o", output.toString()));
        String yaml = Files.readString(output);
        assertTrue(yaml.contains("eventId: \"TODO\""), yaml);

        Files.writeString(output, yaml.replace("eventId: \"TODO\"", "eventId: \"$.id\""));

        assertEquals(0, run("validate", output.toString()));
    }

    @Test
    void importShouldWriteJsonWhenAsked() throws Exception {
        Path output = tempDir.resolve("voyages.json");

        assertEquals(0, run("import", "asyncapi", fixture("voyages.asyncapi.yml").toString(),
                "-f", "json", "-n", "fleet", "-o", output.toString()));

        JsonNode document = IkanosMappers.json().readTree(Files.readString(output));
        assertEquals("fleet", document.path("consumes").get(0).path("namespace").asString());
    }

    @Test
    void importShouldImportOnlyTheOperationsNamed() throws Exception {
        Path output = tempDir.resolve("one.yml");

        assertEquals(0, run("import", "asyncapi", fixture("voyages.asyncapi.yml").toString(),
                "--operation", "onShipArrived", "-o", output.toString()));

        JsonNode events = IkanosMappers.yaml().readTree(Files.readString(output))
                .path("consumes").get(0).path("events");
        assertEquals(List.of("on-ship-arrived"), List.copyOf(events.propertyNames()));
    }

    @Test
    void importWithScaffoldsShouldWriteACapabilityThatValidates() throws Exception {
        Path output = tempDir.resolve("voyages-capability.yml");

        assertEquals(0, run("import", "asyncapi", fixture("voyages.asyncapi.yml").toString(),
                "--aggregate", "--expose-mcp", "-o", output.toString()));

        JsonNode capability = IkanosMappers.yaml().readTree(Files.readString(output))
                .path("capability");
        JsonNode aggregate = capability.path("aggregates").get(0);
        assertEquals("translated", aggregate.path("events").path("on-ship-departed")
                .path("kind").asString());
        // The untyped source has neither a contract nor a served event type
        assertFalse(aggregate.path("events").has("on-note"));
        assertEquals("voyages-domain.on-ship-departed", capability.path("exposes").get(0)
                .path("events").path("on-ship-departed").path("ref").asString());
        assertEquals(0, run("validate", output.toString()));
    }

    @Test
    void importedEventsShouldRoundTripThroughExportAsyncApi() throws Exception {
        Path capability = tempDir.resolve("voyages-capability.yml");
        Path exported = tempDir.resolve("exported.json");
        assertEquals(0, run("import", "asyncapi", fixture("voyages.asyncapi.yml").toString(),
                "--expose-mcp", "-o", capability.toString()));

        assertEquals(0, run("export", "asyncapi", capability.toString(), "-f", "json",
                "-o", exported.toString()));

        JsonNode document = IkanosMappers.json().readTree(Files.readString(exported));
        JsonNode channels = document.path("channels");
        assertTrue(channels.has("voyages-mcp.on-ship-departed"), channels.toString());
        assertTrue(channels.has("voyages-mcp.on-ship-arrived"), channels.toString());
        JsonNode message = document.path("components").path("messages")
                .path("voyages-mcp.on-ship-departed");
        assertTrue(message.toString().contains("shipId"), message.toString());
    }

    @Test
    void importWithExposeMcpAloneShouldServeTheSourcesAndValidate() throws Exception {
        Path output = tempDir.resolve("served.yml");

        assertEquals(0, run("import", "asyncapi", fixture("voyages.asyncapi.yml").toString(),
                "--expose-mcp", "-o", output.toString()));

        JsonNode capability = IkanosMappers.yaml().readTree(Files.readString(output))
                .path("capability");
        assertFalse(capability.has("aggregates"));
        assertEquals("voyages.on-ship-departed", capability.path("exposes").get(0)
                .path("events").path("on-ship-departed").path("source").asString());
        assertEquals(0, run("validate", output.toString()));
    }

    @Test
    void importWithAggregateAloneShouldWriteContractsAndValidate() throws Exception {
        Path output = tempDir.resolve("domain.yml");

        assertEquals(0, run("import", "asyncapi", fixture("voyages.asyncapi.yml").toString(),
                "--aggregate", "-o", output.toString()));

        JsonNode capability = IkanosMappers.yaml().readTree(Files.readString(output))
                .path("capability");
        assertFalse(capability.has("exposes"));
        assertTrue(capability.path("aggregates").get(0).path("flows")
                .has("translate-on-ship-departed"));
        assertEquals(0, run("validate", output.toString()));
    }

    @Test
    void importShouldFailForAMissingDocument() {
        assertEquals(1, run("import", "asyncapi", tempDir.resolve("none.yml").toString()));
    }

    @Test
    void importShouldFailForAnUnknownPerspective() throws Exception {
        assertEquals(1, run("import", "asyncapi", fixture("voyages.asyncapi.yml").toString(),
                "-p", "sideways", "-o", tempDir.resolve("out.yml").toString()));
    }

    @Test
    void importShouldFailForAnOperationTheDocumentDoesNotHave() throws Exception {
        assertEquals(1, run("import", "asyncapi", fixture("voyages.asyncapi.yml").toString(),
                "--operation", "nothing", "-o", tempDir.resolve("out.yml").toString()));
    }

    @Test
    void deriveOutputPathShouldNameACapabilityWhenScaffolding() {
        ImportAsyncApiCommand command = new ImportAsyncApiCommand();
        assertEquals("./voyages-consumes.yml", command.deriveOutputPath("voyages", "yaml",
                false));
        assertEquals("./voyages-capability.json", command.deriveOutputPath("voyages", "json",
                true));
    }

    @Test
    void todoHeaderShouldKeepEachTodoOnOneCommentLine() {
        assertEquals("# TODO: placeholders written by ikanos import asyncapi, to fill in:\n"
                + "# - a b\n", ImportAsyncApiCommand.todoHeader(List.of("a\nb")));
        assertEquals("", ImportAsyncApiCommand.todoHeader(List.of()));
    }
}
