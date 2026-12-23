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

import java.util.concurrent.Callable;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.CapabilityValidation;

@Command(
    name = "validate",
    mixinStandardHelpOptions = true,
    aliases = {"v", "val"},
    description = "Validate a YAML capability configuration file against a JSON Schema"
)
public class ValidateCommand implements Callable<Integer> {

    private static final Logger logger = LoggerFactory.getLogger(ValidateCommand.class);

    /** Reported for each {@code steps} in the form used before steps became a list (#1166). */
    static final String EARLIER_STEPS_MESSAGE = CapabilityValidation.EARLIER_STEPS_MESSAGE;

    @Parameters(index = "0", description = "Path to the YAML capability configuration file to validate")
    private String filePath;

    @Parameters(index = "1", description = "Version of the schema to use for validation (expected format: x.x). If not set this is the lastest.", defaultValue = "")
    private String schemaVersion;

    @Option(names = "--baseline", description = "Path to the previous release of the capability:"
            + " its event contracts and exposed events are checked for breaking changes"
            + " (rule ikanos-event-contract-compatible)")
    private String baseline;
    
    @Override
    public Integer call() {
        try {
            // Check that file to validate exist and load it.
            Path fileToValidate = Paths.get(filePath);
            if (!Files.exists(fileToValidate)) {
                System.err.println("Error: File not found: " + filePath);
                return 1;
            }
            JsonNode dataNode = loadFile(fileToValidate.toFile());

            // Load schema.
            String schemaFileName = schemaVersion.isEmpty() ? "ikanos-schema.json" : "ikanos-schema-v" + schemaVersion + ".json";
            InputStream schemaInputStream = getClass().getClassLoader().getResourceAsStream("schemas/" + schemaFileName);
            if (schemaInputStream == null) {
                System.err.println("Error: Schema " + schemaFileName + " is not supported");
                return 1;
            }
            JsonNode schemaNode = IkanosMappers.json().readTree(schemaInputStream);

            CapabilityValidation.Report report =
                    CapabilityValidation.validate(dataNode, schemaNode,
                            fileToValidate.toAbsolutePath().getParent());
            if (baseline != null && report.isValid()) {
                Path baselineFile = Paths.get(baseline);
                if (!Files.exists(baselineFile)) {
                    System.err.println("Error: Baseline not found: " + baseline);
                    return 1;
                }
                report = CapabilityValidation.withBaseline(report, loadFile(baselineFile.toFile()),
                        dataNode);
            }

            // Display validation result.
            if (report.isValid()) {
                System.out.println("✓ Validation successful!");
                System.out.println("  File: " + filePath);
                System.out.println("  Status: OK");
                printWarnings(report.warnings());
                return 0;
            } else {
                System.err.println("✗ Validation failed!");
                System.err.println("  File: " + filePath);
                System.err.println("\nErrors found:");

                int errorCount = 1;
                for (CapabilityValidation.Problem problem : report.errors()) {
                    System.err.println("\n  [" + errorCount + "] " + problem.message());
                    if (problem.path() != null) {
                        System.err.println("      Path: " + problem.path());
                    }
                    errorCount++;
                }
                printWarnings(report.warnings());
                return 1;
            }
            
        } catch (JacksonException | IOException e) {
            System.err.println("Error reading file: " + e.getMessage());
            return 1;
        } catch (Exception e) {
            String message = e.getMessage() != null ? e.getMessage() : "unexpected validation error";
            System.err.println("Error: " + message);
            logger.error("Validation error", e);
            return 1;
        }
    }
    
    /**
     * Print warnings to standard output: they do not fail the validation.
     */
    private static void printWarnings(List<String> warnings) {
        if (warnings.isEmpty()) {
            return;
        }
        System.out.println("\nWarnings:");
        int warningCount = 1;
        for (String warning : warnings) {
            System.out.println("\n  [" + warningCount + "] " + warning);
            warningCount++;
        }
    }

    JsonNode loadFile(File file) throws IOException {
        return CapabilityValidation.read(file.toPath());
    }
}