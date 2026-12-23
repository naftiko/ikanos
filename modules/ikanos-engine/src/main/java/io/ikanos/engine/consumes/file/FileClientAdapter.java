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
package io.ikanos.engine.consumes.file;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.util.ConversionFormat;
import io.ikanos.engine.util.Converter;
import io.ikanos.engine.util.FileLocations;
import io.ikanos.engine.util.Resolver;
import io.ikanos.engine.util.SafePathResolver;
import io.ikanos.engine.util.TextDecoding;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.consumes.DelimitedSpec;
import io.ikanos.spec.consumes.file.FileClientSpec;
import io.ikanos.spec.consumes.file.FileOperationSpec;
import io.ikanos.spec.consumes.file.FileResourceSpec;
import io.ikanos.validation.BinarySize;

/**
 * Client adapter for {@code consumes: type: file} (#74): local or mounted files under one root
 * directory, read like the answer of an HTTP {@code GET}.
 *
 * <p>Every operation is checked when the capability loads: its action, format, schema, size cap
 * and character set. A call resolves the resource path from the call parameters, refusing a
 * value that holds {@code /}, {@code \} or {@code ..}, then resolves it under {@code location}
 * through {@link SafePathResolver}, which refuses a path or a symbolic link that leaves it. A read
 * parses the file with the shared {@link Converter}, so each {@code outputRawFormat} yields the
 * same JSON as over HTTP.</p>
 */
public class FileClientAdapter extends ClientAdapter {

    private static final Logger logger = LoggerFactory.getLogger(FileClientAdapter.class);

    /** The formats a file operation may declare: the HTTP ones. */
    private static final Set<String> FORMATS = Set.of("json", "xml", "avro", "protobuf", "csv",
            "tsv", "psv", "yaml", "html", "markdown", FileFormats.BINARY);

    private final String location;
    private final Path root;
    private final Map<String, Operation> operations;

    /**
     * One declared operation, with what the load resolved once: its resource, size cap and
     * character set.
     */
    record Operation(String name, FileOperationSpec spec, FileResourceSpec resource,
            long maxSize, Charset charset) {

        String action() {
            return spec.effectiveAction();
        }

        /** The format of the file at {@code relativePath}: declared, else by its extension. */
        String format(String relativePath) {
            return FileFormats.of(spec.getOutputRawFormat(), relativePath);
        }

        /** The output declarations of a call on {@code relativePath}, with its actual format. */
        ConsumedOperationView view(String relativePath) {
            return new FileOperationView(this, format(relativePath));
        }
    }

    public FileClientAdapter(Capability capability, FileClientSpec spec) {
        super(capability, spec);
        String namespace = spec.getNamespace();
        if (spec.getLocation() == null || !spec.getLocation().startsWith("file:///")) {
            throw new IllegalArgumentException("consumes '" + namespace
                    + "': location must be a file:/// URI");
        }
        this.location = spec.getLocation();
        try {
            this.root = FileLocations.toPath(location).normalize().toAbsolutePath();
        } catch (IllegalArgumentException | java.nio.file.FileSystemNotFoundException e) {
            throw new IllegalArgumentException("consumes '" + namespace
                    + "': location is not a valid file:/// URI", e);
        }
        long adapterMax = parseSize(namespace, "maxSize", spec.getMaxSize());
        Map<String, Operation> declared = new LinkedHashMap<>();
        for (FileResourceSpec resource : spec.getResources().values()) {
            for (Map.Entry<String, FileOperationSpec> entry : resource.getOperations().entrySet()) {
                String name = entry.getKey();
                FileOperationSpec op = entry.getValue();
                String where = "consumes '" + namespace + "' operation '" + name + "'";
                if (declared.containsKey(name)) {
                    throw new IllegalArgumentException(where + " is declared twice");
                }
                long maxSize = op.getMaxSize() != null
                        ? parseSize(namespace, name + ".maxSize", op.getMaxSize()) : adapterMax;
                Charset charset;
                try {
                    charset = TextDecoding.charset(op.getCharset());
                } catch (IllegalArgumentException e) {
                    throw new IllegalArgumentException(where + ": " + e.getMessage(), e);
                }
                Operation operation = new Operation(name, op, resource, maxSize, charset);
                check(where, operation);
                declared.put(name, operation);
            }
        }
        this.operations = Map.copyOf(declared);
    }

    private static long parseSize(String namespace, String field, String size) {
        if (size == null || size.isBlank()) {
            return BinarySize.DEFAULT_MAX_BINARY_SIZE_BYTES;
        }
        try {
            return BinarySize.parse(size);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("consumes '" + namespace + "' " + field
                    + " is not a size such as 10MiB", e);
        }
    }

    /** Refuses at load what a call would fail on: an unknown action, format or schema. */
    static void check(String where, Operation operation) {
        FileOperationSpec op = operation.spec();
        String action = op.effectiveAction();
        if (!FileOperationSpec.READ.equals(action)) {
            throw new IllegalArgumentException(where + ": unknown action '" + action + "'");
        }
        String declaredFormat = op.getOutputRawFormat();
        if (declaredFormat != null && !FORMATS.contains(declaredFormat.toLowerCase())) {
            throw new IllegalArgumentException(where + ": unknown outputRawFormat '"
                    + declaredFormat + "'");
        }
        String format = operation.format(operation.resource().getPath());
        if (FileFormats.isBinaryEncoded(format)
                && (op.getOutputSchema() == null || op.getOutputSchema().isBlank())) {
            throw new IllegalArgumentException(where + ": " + format
                    + " needs outputSchema, the schema file of the content");
        }
        for (InputParameterSpec input : inputs(operation)) {
            if (input.getIn() != null && !"path".equalsIgnoreCase(input.getIn())) {
                throw new IllegalArgumentException(where + ": input '" + input.getName()
                        + "' is in: " + input.getIn() + "; a file operation takes path inputs only");
            }
        }
    }

    /** The resource-level, then the operation-level inputs. */
    private static List<InputParameterSpec> inputs(Operation operation) {
        List<InputParameterSpec> inputs = new ArrayList<>(
                operation.resource().getInputParameters());
        inputs.addAll(operation.spec().getInputParameters());
        return inputs;
    }

    /** @return the location as declared */
    String location() {
        return location;
    }

    /** @return the root directory, absolute and normalized */
    Path root() {
        return root;
    }

    /** Nothing to open: a call reads its file when it runs. */
    @Override
    public void start() throws Exception {
        // no connection to open
    }

    /** Nothing to close. */
    @Override
    public void stop() throws Exception {
        // no connection to close
    }

    @Override
    public boolean declaresOperation(String operationName) {
        return operations.containsKey(operationName);
    }

    /**
     * Resolve the path of one call. A {@code {{name}}} placeholder takes the call parameter of the
     * same name, or the {@code value} of a declared path input; a value that holds {@code /},
     * {@code \} or {@code ..}, or a placeholder without a value, is refused, so a caller names one
     * file, never a directory or a path. The rendered path is then resolved under the location by
     * {@link SafePathResolver}.
     *
     * @return the invocation, or {@code null} when the operation is not declared
     * @throws IllegalArgumentException when the path cannot be resolved or leaves the location
     */
    @Override
    public FileInvocation prepare(String operationName, Map<String, Object> parameters) {
        Operation operation = operations.get(operationName);
        if (operation == null) {
            return null;
        }
        Map<String, Object> values = new HashMap<>(parameters != null ? parameters : Map.of());
        for (InputParameterSpec input : inputs(operation)) {
            if (input.getValue() != null) {
                values.put(input.getName(),
                        Resolver.resolveMustacheTemplate(input.getValue(), values));
            }
        }
        String template = operation.resource().getPath();
        List<String> missing = Resolver.missingVariables(template, values);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Missing path parameters for operation '"
                    + operationName + "': " + missing);
        }
        String relative = Resolver.resolveMustacheTemplate(template, values,
                value -> checkedSegment(operationName, value));
        Path file;
        try {
            file = SafePathResolver.resolveAndValidate(location, relative);
        } catch (SecurityException e) {
            throw new IllegalArgumentException("The path of operation '" + operationName
                    + "' is not allowed: " + e.getMessage(), e);
        }
        return new FileInvocation(this, operation, file, relative, values);
    }

    /** A placeholder value, refused when it could name another directory. */
    static String checkedSegment(String operationName, String value) {
        if (value != null && (value.indexOf('/') >= 0 || value.indexOf('\\') >= 0
                || value.contains(".."))) {
            throw new IllegalArgumentException("A path parameter of operation '" + operationName
                    + "' must not contain '/', '\\' or '..'");
        }
        return value;
    }

    /** Run one prepared operation. */
    FileConsumedResult execute(Operation operation, ConsumedOperationView view, Path file,
            String relativePath, Map<String, Object> parameters) {
        return read(operation, view, file, relativePath);
    }

    /** Read one file and parse it as its format says. */
    FileConsumedResult read(Operation operation, ConsumedOperationView view, Path file,
            String relativePath) {
        String format = view.outputRawFormat();
        String mediaType = FileFormats.mediaType(view.outputMediaType(), format, relativePath);
        try {
            if (!Files.isRegularFile(file)) {
                return notFound(view, relativePath);
            }
            long size = Files.size(file);
            if (size > operation.maxSize()) {
                return FileConsumedResult.failure(view, 502, "The file is larger than maxSize",
                        new IOException(relativePath + " has " + size + " bytes, more than "
                                + operation.maxSize()));
            }
            if (!FileFormats.isParsed(format)) {
                return FileConsumedResult.binary(view, mediaType, file);
            }
            byte[] bytes = readBytes(file, operation.maxSize());
            return parse(operation, view, mediaType, bytes, relativePath);
        } catch (NoSuchFileException e) {
            return notFound(view, relativePath);
        } catch (IOException e) {
            logger.warn("Cannot read {} of consumes '{}': {}", relativePath, getNamespace(),
                    e.getMessage());
            return FileConsumedResult.failure(view, 502, "The file cannot be read", e);
        }
    }

    /** Parse the bytes of a file with the shared converter. */
    FileConsumedResult parse(Operation operation, ConsumedOperationView view, String mediaType,
            byte[] bytes, String relativePath) {
        String format = view.outputRawFormat();
        try {
            if (FileFormats.isBinaryEncoded(format)) {
                JsonNode document;
                try (InputStream in = new ByteArrayInputStream(bytes)) {
                    document = ConversionFormat.fromDisplay(format) == ConversionFormat.PROTOBUF
                            ? Converter.convertProtobufToJson(in, view.outputSchema())
                            : Converter.convertAvroToJson(in, view.outputSchema());
                }
                return FileConsumedResult.decoded(view, mediaType, bytes, document);
            }
            String text = TextDecoding.decode(bytes, operation.charset(),
                    StandardCharsets.UTF_8);
            JsonNode document = text.isEmpty() ? null
                    : Converter.convertToJson(format, view.outputSchema(), text,
                            view.delimited());
            return FileConsumedResult.parsed(view, mediaType, text, document);
        } catch (IOException | RuntimeException e) {
            logger.warn("Cannot parse {} of consumes '{}' as {}: {}", relativePath,
                    getNamespace(), format, e.getMessage());
            return FileConsumedResult.failure(view, 502, "The file does not parse as " + format,
                    e);
        }
    }

    /** Read a whole file, failing past {@code maxSize} if it grew since it was measured. */
    static byte[] readBytes(Path file, long maxSize) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            byte[] bytes = in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxSize + 1));
            if (bytes.length > maxSize) {
                throw new IOException("The file grew past maxSize while it was read");
            }
            return bytes;
        }
    }

    private static FileConsumedResult notFound(ConsumedOperationView view, String relativePath) {
        return FileConsumedResult.failure(view, 404, "File not found: " + relativePath, null);
    }

    /**
     * The output declarations of one call: those of the operation, with the format of the file
     * actually read, so that a {@code binary} file found by its extension takes the binary path
     * of every exposer.
     */
    static final class FileOperationView implements ConsumedOperationView {

        private final Operation operation;
        private final String format;

        FileOperationView(Operation operation, String format) {
            this.operation = operation;
            this.format = format;
        }

        @Override
        public String name() {
            return operation.name();
        }

        @Override
        public List<OutputParameterSpec> outputParameters() {
            List<OutputParameterSpec> params = operation.spec().getOutputParameters();
            return params != null ? params : List.of();
        }

        @Override
        public String outputRawFormat() {
            return format;
        }

        @Override
        public String outputSchema() {
            return operation.spec().getOutputSchema();
        }

        @Override
        public String outputMediaType() {
            return operation.spec().getOutputMediaType();
        }

        @Override
        public String maxBinarySize() {
            return operation.spec().getMaxBinarySize();
        }

        @Override
        public DelimitedSpec delimited() {
            return operation.spec().getDelimited();
        }

        @Override
        public String charset() {
            return operation.spec().getCharset();
        }
    }
}
