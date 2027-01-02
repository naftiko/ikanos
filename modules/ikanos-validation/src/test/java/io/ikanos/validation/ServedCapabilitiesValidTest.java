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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code ikanos serve} refuses a capability that fails validation (#1549), so every capability
 * a CI workflow serves (the e2e suite, the scripting image check, the MCP conformance runs, the
 * CLI package regression), every tutorial step and the benchmark demo must validate. A file that
 * does not fails here rather than in a workflow that only runs on some paths, or in a reader's
 * terminal.
 */
class ServedCapabilitiesValidTest {

    /**
     * Files an e2e feature's {@code prepare.sh} copies into {@code /app/shared}, the folder the
     * workflow mounts next to the capability, keyed by feature: staged the same way here.
     */
    private static final Map<String, Map<String, Path>> PREPARED = Map.of("consumed-oas",
            Map.of("maritime-registry-api.yaml", Path.of("../ikanos-engine/src/test/resources/"
                    + "openapi/naftiko-shipyard-maritime-registry-api.yaml")));

    @TempDir
    Path staging;

    @Test
    void servedCapabilitiesShouldValidate() throws IOException {
        List<String> invalid = new ArrayList<>();
        for (Path root : List.of(Path.of("../../.github/e2e/resources"),
                Path.of("../ikanos-engine/src/test/resources/conformance"),
                Path.of("../ikanos-cli/src/test/resources/package-regression"),
                Path.of("../ikanos-docs/tutorial"),
                Path.of("../ikanos-docs/demo"))) {
            assertTrue(Files.isDirectory(root), "Missing directory " + root.toAbsolutePath());
            try (Stream<Path> files = Files.walk(root)) {
                for (Path file : files.filter(Files::isRegularFile)
                        .filter(f -> f.getFileName().toString().endsWith(".yml")
                                || f.getFileName().toString().endsWith(".yaml"))
                        .filter(ServedCapabilitiesValidTest::isCapability)
                        .sorted()
                        .toList()) {
                    CapabilityValidation.Report report = CapabilityValidation.validate(
                            CapabilityValidation.read(file), directoryOf(file));
                    if (!report.isValid()) {
                        invalid.add(root.relativize(file) + ": " + report.errors());
                    }
                }
            }
        }

        assertTrue(invalid.isEmpty(), "ikanos serve would refuse these files:\n"
                + String.join("\n", invalid));
    }

    /**
     * The folder a capability is served from: its own, or for an e2e feature whose
     * {@code prepare.sh} stages files, a folder holding them under {@code shared/}.
     */
    private Path directoryOf(Path file) throws IOException {
        Path folder = file.toAbsolutePath().normalize().getParent();
        Map<String, Path> prepared = PREPARED.get(folder.getFileName().toString());
        if (prepared == null) {
            return folder;
        }
        Path served = staging.resolve(folder.getFileName().toString());
        Files.createDirectories(served.resolve("shared"));
        for (Map.Entry<String, Path> entry : prepared.entrySet()) {
            Files.copy(entry.getValue(), served.resolve("shared").resolve(entry.getKey()));
        }
        return served;
    }

    /** A capability document starts with the {@code ikanos} version key; shared fragments do not. */
    private static boolean isCapability(Path file) {
        try (Stream<String> lines = Files.lines(file)) {
            return lines.anyMatch(line -> line.startsWith("ikanos:"));
        } catch (IOException e) {
            throw new IllegalStateException(file.toString(), e);
        }
    }
}
