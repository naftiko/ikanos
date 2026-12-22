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

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.Callable;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.ikanos.engine.events.AsyncApiExport;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.YamlAliases;
import io.ikanos.validation.DefinitionsExpander;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.node.ObjectNode;

/**
 * Exports the MCP Events a capability exposes as an AsyncAPI 3.1 document (plan item 27), with
 * the proposed {@code mcp} binding; the control port serves the same at
 * {@code GET /events/asyncapi}.
 */
@Command(
    name = "asyncapi",
    mixinStandardHelpOptions = true,
    description = "Export the MCP Events of an Ikanos capability as an AsyncAPI 3.1 document."
)
public class ExportAsyncApiCommand implements Callable<Integer> {

    private static final Logger logger = LoggerFactory.getLogger(ExportAsyncApiCommand.class);

    @Parameters(index = "0", description = "Path to the Ikanos capability YAML file")
    private String capability;

    @Option(names = {"-o", "--output"}, description = "Output file path (default: ./asyncapi.yaml)")
    private String output;

    @Option(names = {"-f", "--format"}, description = "Output format: yaml or json (default: yaml)")
    private String format = "yaml";

    @Option(names = {"-a", "--adapter"}, description = "Namespace of the MCP adapter to export")
    private String adapter;

    @Override
    public Integer call() {
        try {
            File capabilityFile = new File(capability);
            if (!capabilityFile.exists()) {
                System.err.println("Error: File not found: " + capability);
                return 1;
            }
            if (!"yaml".equalsIgnoreCase(format) && !"json".equalsIgnoreCase(format)) {
                System.err.println("Error: Unsupported format '" + format
                        + "'. Supported formats: yaml, json");
                return 1;
            }
            IkanosSpec spec = IkanosMappers.lenientYaml().readValue(
                    YamlAliases.reject(Files.readAllBytes(capabilityFile.toPath())),
                    IkanosSpec.class);
            // Expanded as the engine does at load time, so the inputs are the inline equivalent
            DefinitionsExpander.Result definitions = DefinitionsExpander.expandAll(spec);
            definitions.warnings().forEach(warning -> System.err.println("Warning: " + warning));
            if (!definitions.errors().isEmpty()) {
                definitions.errors().forEach(error ->
                        System.err.println("Error: Invalid definitions: " + error));
                return 1;
            }
            ObjectNode document = AsyncApiExport.build(spec, adapter);
            AsyncApiExport.unresolved(spec, adapter)
                    .forEach(warning -> System.err.println("Warning: " + warning));
            boolean json = "json".equalsIgnoreCase(format);
            Path path = Paths.get(output != null ? output
                    : "./asyncapi." + (json ? "json" : "yaml"));
            String text = json
                    ? IkanosMappers.json().writerWithDefaultPrettyPrinter()
                            .writeValueAsString(document)
                    : IkanosMappers.yaml().writeValueAsString(document);
            Files.writeString(path, text);
            System.out.println("✓ Exported AsyncAPI document successfully");
            System.out.println("  Output: " + path.toAbsolutePath());
            return 0;
        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            logger.debug("Export command failed", e);
            return 1;
        }
    }
}
