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

import java.io.IOException;
import java.net.URI;
import java.nio.file.FileSystemNotFoundException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.concurrent.Callable;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.parser.OpenAPIParser;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.openapi.OasImportConverter;
import io.ikanos.spec.openapi.OasImportResult;
import io.ikanos.spec.openapi.OasImportWriter;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.SpecDocuments;
import io.ikanos.spec.consumes.ContractFiles;

@Command(
    name = "openapi",
    mixinStandardHelpOptions = true,
    description = "Import an OpenAPI specification into an Ikanos consumes YAML file."
)
public class ImportOpenApiCommand implements Callable<Integer> {

    private static final Logger logger = LoggerFactory.getLogger(ImportOpenApiCommand.class);

    @Parameters(index = "0", description = "Path or URL to the OpenAPI specification file")
    private String source;

    @Option(names = {"-o", "--output"}, description = "Output file path (default: ./<namespace>-consumes.yml)")
    private String output;

    @Option(names = {"-n", "--namespace"}, description = "Override the derived namespace")
    private String namespace;

    @Option(names = {"-f", "--format"}, description = "Output format: yaml or json (default: yaml)")
    private String format = "yaml";

    // package-private for testing
    String deriveOutputPath(String namespace, String format) {
        String ext = "json".equalsIgnoreCase(format) ? "json" : "yml";
        return "./" + namespace + "-consumes." + ext;
    }

    /**
     * Refuses a local OpenAPI document, given as a path or a {@code file:} URL, that breaks the
     * limits of a consumed contract (size, nesting, YAML aliases) before swagger-parser, which
     * expands aliases with no bound, reads it. It is read as JSON when it starts like JSON, as
     * swagger-parser does, and as YAML otherwise. A remote URL, and the files the document
     * references through {@code $ref}, are left to the parser.
     */
    static void checkLocalSource(String source) throws IOException {
        Path file;
        try {
            file = source.regionMatches(true, 0, "file:", 0, 5) ? Path.of(URI.create(source))
                    : Paths.get(source);
        } catch (IllegalArgumentException | FileSystemNotFoundException e) {
            return;
        }
        if (!Files.isRegularFile(file)) {
            return;
        }
        long size = Files.size(file);
        if (size > ContractFiles.MAX_CONTRACT_BYTES) {
            throw new IllegalArgumentException(source + ": the document is " + size
                    + " bytes, over the " + ContractFiles.MAX_CONTRACT_BYTES
                    + "-byte limit for a consumed contract");
        }
        byte[] content = Files.readAllBytes(file);
        if (SpecDocuments.looksLikeJson(content)) {
            SpecDocuments.checkJson(content, source, ContractFiles.MAX_CONTRACT_BYTES);
        } else {
            SpecDocuments.check(content, source, ContractFiles.MAX_CONTRACT_BYTES);
        }
    }

    @Override
    public Integer call() {
        try {
            checkLocalSource(source);
            // Parse the OpenAPI document (supports Swagger 2.0 and OAS 3.x)
            SwaggerParseResult parseResult = new OpenAPIParser().readLocation(source, null, null);

            if (parseResult.getOpenAPI() == null) {
                System.err.println("Error: Failed to parse OpenAPI specification from: " + source);
                if (parseResult.getMessages() != null) {
                    for (String msg : parseResult.getMessages()) {
                        System.err.println("  " + msg);
                    }
                }
                return 1;
            }

            OpenAPI openApi = parseResult.getOpenAPI();

            // Convert to Naftiko HttpClientSpec
            OasImportConverter converter = new OasImportConverter();
            OasImportResult result = converter.convert(openApi);

            HttpClientSpec httpClient = result.getHttpClient();

            // Override namespace if specified
            if (namespace != null) {
                httpClient.setNamespace(namespace);
            }

            // Print parse warnings (e.g. Swagger 2.0 -> OAS 3 conversion notes)
            if (parseResult.getMessages() != null) {
                for (String msg : parseResult.getMessages()) {
                    System.err.println("Warning: " + msg);
                }
            }

            // Print conversion warnings to stderr
            for (String warning : result.getWarnings()) {
                System.err.println("Warning: " + warning);
            }

            // Determine output path
            String outputPath;
            if (output != null) {
                outputPath = output;
            } else {
                outputPath = deriveOutputPath(httpClient.getNamespace(), format);
            }

            // Build the appropriate mapper based on format
            ObjectMapper mapper;
            if ("json".equalsIgnoreCase(format)) {
                mapper = IkanosMappers.jsonBuilder()
                        .enable(SerializationFeature.INDENT_OUTPUT)
                        .build();
            } else {
                mapper = IkanosMappers.yamlBuilder()
                        .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
                        .build();
            }

            // Build the document in the shape required by ikanos-schema.json (#871)
            JsonNode document = new OasImportWriter().toDocument(httpClient);

            Path path = Paths.get(outputPath);
            if ("json".equalsIgnoreCase(format)) {
                mapper.writeValue(path.toFile(), document);
            } else {
                String yaml = mapper.writeValueAsString(document);
                // Add modeline header to be sure the file will be recognized by Naftiko VS Code extension
                Files.writeString(path, "# @ikanos\n---\n" + yaml);
            }

            System.out.println("✓ Imported OpenAPI specification successfully");
            System.out.println("  Output: " + path.toAbsolutePath());
            return 0;

        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            logger.debug("Import command failed", e);
            return 1;
        }
    }
}
