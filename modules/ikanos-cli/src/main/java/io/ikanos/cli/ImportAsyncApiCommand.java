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

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import io.ikanos.spec.asyncapi.AsyncImportConverter;
import io.ikanos.spec.asyncapi.AsyncImportWriter;
import io.ikanos.spec.consumes.async.AsyncClientSpec;
import io.ikanos.spec.util.IkanosMappers;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import picocli.CommandLine.Command;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.SerializationFeature;
import tools.jackson.dataformat.yaml.YAMLWriteFeature;

/**
 * {@code ikanos import asyncapi}: writes the adapter a local AsyncAPI 3.x document describes, as
 * {@code consumes: type: async} expands it at load time, for the author to edit and own. Where
 * the expansion would fail on a part of the document that has no Ikanos form, it writes a
 * placeholder and lists it as a to-do, in comments at the head of a YAML file and on stderr.
 */
@Command(
    name = "asyncapi",
    mixinStandardHelpOptions = true,
    description = "Import an AsyncAPI 3.x document into an Ikanos consumes YAML file: a kafka"
            + " adapter, or an http adapter with WebSocket stream sources."
)
public class ImportAsyncApiCommand implements Callable<Integer> {

    private static final Logger logger = LoggerFactory.getLogger(ImportAsyncApiCommand.class);

    @Parameters(index = "0", description = "Path to the AsyncAPI 3.x document (a local file)")
    private String source;

    @Option(names = {"-o", "--output"},
            description = "Output file path (default: ./<namespace>-consumes.yml, or"
                    + " ./<namespace>-capability.yml with --aggregate or --expose-mcp)")
    private String output;

    @Option(names = {"-n", "--namespace"},
            description = "Override the derived namespace (default: info.title in kebab-case)")
    private String namespace;

    @Option(names = {"-f", "--format"}, description = "Output format: yaml or json (default: yaml)")
    private String format = "yaml";

    @Option(names = {"-s", "--server"},
            description = "The server of the document to read, when it has several")
    private String server;

    @Option(names = {"-p", "--perspective"},
            description = "provider (default): the document is the upstream's, its send"
                    + " operations are sources; consumer: it is written for Ikanos, its receive"
                    + " operations are")
    private String perspective;

    @Option(names = {"--operation"}, paramLabel = "<operationId>",
            description = "Import only this operation (repeatable; default: all of them)")
    private List<String> operations = new ArrayList<>();

    @Option(names = {"--aggregate"},
            description = "Write a capability with an aggregate: one translated event contract"
                    + " per source and one flow that restates the source's events as it")
    private boolean aggregate;

    @Option(names = {"--expose-mcp"},
            description = "Write a capability with an MCP adapter that serves one event type per"
                    + " source (the contract with --aggregate, else the source itself)")
    private boolean exposeMcp;

    // package-private for testing
    String deriveOutputPath(String namespace, String format, boolean capability) {
        String ext = "json".equalsIgnoreCase(format) ? "json" : "yml";
        return "./" + namespace + (capability ? "-capability." : "-consumes.") + ext;
    }

    /** The to-dos as YAML comment lines, each line of a message kept on one comment line. */
    static String todoHeader(List<String> todos) {
        if (todos.isEmpty()) {
            return "";
        }
        StringBuilder header = new StringBuilder(
                "# TODO: placeholders written by ikanos import asyncapi, to fill in:\n");
        for (String todo : todos) {
            header.append("# - ").append(todo.replaceAll("[\\r\\n]+", " ")).append('\n');
        }
        return header.toString();
    }

    @Override
    public Integer call() {
        try {
            if (perspective != null && !AsyncClientSpec.PROVIDER.equals(perspective)
                    && !AsyncClientSpec.CONSUMER.equals(perspective)) {
                System.err.println("Error: --perspective is provider or consumer, not '"
                        + perspective + "'");
                return 1;
            }
            Path file = Paths.get(source);
            if (!Files.isRegularFile(file)) {
                System.err.println("Error: AsyncAPI document not found: " + source);
                return 1;
            }

            AsyncClientSpec request = new AsyncClientSpec();
            request.setNamespace(namespace);
            request.setServer(server);
            request.setPerspective(perspective);
            if (!operations.isEmpty()) {
                AsyncClientSpec.Operations include = new AsyncClientSpec.Operations();
                include.setInclude(operations);
                request.setOperations(include);
            }

            AsyncImportConverter.Conversion conversion =
                    AsyncImportConverter.importFile(file, request);
            for (String warning : conversion.warnings()) {
                System.err.println("Warning: " + warning);
            }
            if (!conversion.errors().isEmpty()) {
                for (String error : conversion.errors()) {
                    System.err.println("Error: " + error);
                }
                return 1;
            }
            for (String todo : conversion.todos()) {
                System.err.println("TODO: " + todo);
            }

            AsyncImportWriter writer = new AsyncImportWriter();
            AsyncImportWriter.Scaffold scaffold =
                    new AsyncImportWriter.Scaffold(aggregate, exposeMcp);
            JsonNode document;
            if (scaffold.any()) {
                List<String> warnings = new ArrayList<>();
                document = writer.toCapability(conversion.client(),
                        conversion.title() != null ? conversion.title() : request.getNamespace(),
                        conversion.description() != null ? conversion.description()
                                : "Imported from " + file.getFileName(),
                        scaffold, warnings);
                for (String warning : warnings) {
                    System.err.println("Warning: " + warning);
                }
            } else {
                document = writer.toDocument(conversion.client());
            }

            Path path = Paths.get(output != null ? output
                    : deriveOutputPath(request.getNamespace(), format, scaffold.any()));
            if ("json".equalsIgnoreCase(format)) {
                ObjectMapper mapper = IkanosMappers.jsonBuilder()
                        .enable(SerializationFeature.INDENT_OUTPUT)
                        .build();
                mapper.writeValue(path.toFile(), document);
            } else {
                ObjectMapper mapper = IkanosMappers.yamlBuilder()
                        .disable(YAMLWriteFeature.WRITE_DOC_START_MARKER)
                        .build();
                String yaml = mapper.writeValueAsString(document);
                // The modeline lets the Naftiko VS Code extension recognize the file
                Files.writeString(path,
                        "# @ikanos\n" + todoHeader(conversion.todos()) + "---\n" + yaml);
            }

            System.out.println("✓ Imported AsyncAPI document successfully");
            System.out.println("  Output: " + path.toAbsolutePath());
            return 0;

        } catch (Exception e) {
            System.err.println("Error: " + e.getMessage());
            logger.debug("Import command failed", e);
            return 1;
        }
    }
}
