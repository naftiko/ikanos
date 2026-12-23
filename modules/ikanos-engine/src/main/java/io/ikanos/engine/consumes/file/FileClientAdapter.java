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
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFileAttributeView;
import java.time.Duration;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;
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
import io.ikanos.spec.consumes.file.FileCacheSpec;
import io.ikanos.spec.consumes.file.FileClientSpec;
import io.ikanos.spec.consumes.file.FileOperationSpec;
import io.ikanos.spec.consumes.file.FileResourceSpec;
import io.ikanos.spec.util.IkanosMappers;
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
 * same JSON as over HTTP, and keeps the result in a {@link FileContentCache} as the
 * {@code cache.refresh} policy says. A list reads one directory. A write replaces a file
 * atomically and an append adds to it, with a body rendered by {@link FileBodies}; neither ever
 * deletes a file.</p>
 */
public class FileClientAdapter extends ClientAdapter {

    private static final Logger logger = LoggerFactory.getLogger(FileClientAdapter.class);

    /** Most files a {@code list} returns: a larger directory fails the call. */
    static final int MAX_LISTED_FILES = 10_000;

    /** How many times a read retries a file whose size or modified time changed under it. */
    static final int STABLE_READ_ATTEMPTS = 3;

    /** The characters of a resource path outside its placeholders, as SafePathResolver allows. */
    private static final java.util.regex.Pattern STATIC_PATH =
            java.util.regex.Pattern.compile("^[a-zA-Z0-9._/-]+$");

    /** The suffix of the temporary file of a write, which a {@code list} leaves out. */
    static final String TEMP_SUFFIX = ".ikanos-tmp";

    /** How long a read waits before it checks again a file that is being written. */
    static final long STABLE_READ_WAIT_MS = 50;

    /** The formats a file operation may declare: the HTTP ones. */
    private static final Set<String> FORMATS = Set.of("json", "xml", "avro", "protobuf", "csv",
            "tsv", "psv", "yaml", "html", "markdown", FileFormats.BINARY);

    private final String location;
    private final Path root;
    private final Map<String, Operation> operations;
    private final String refresh;
    private final Duration ttl;
    private final FileContentCache cache = new FileContentCache();

    /**
     * The locks that keep two writes of this replica to the same file apart, picked by the hash
     * of the path: a fixed set, so that no lock is ever created or dropped while one is held.
     */
    private final Object[] writeLocks = newLocks(64);

    /**
     * One declared operation, with what the load resolved once: its resource, size cap and
     * character set.
     */
    record Operation(String name, FileOperationSpec spec, FileResourceSpec resource,
            long maxSize, Charset charset) {

        String action() {
            return spec.effectiveAction();
        }

        /**
         * The format of the answer of a call on {@code relativePath}: that of the file for a
         * read; a listing, and the {@code {path, size}} answer of a write, are JSON documents.
         */
        String format(String relativePath) {
            if (!FileOperationSpec.READ.equals(action())) {
                return "json";
            }
            return fileFormat(relativePath);
        }

        /** The format of the file at {@code relativePath}: declared, else by its extension. */
        String fileFormat(String relativePath) {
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
        if (spec.getLocation().contains("{{")) {
            throw new IllegalArgumentException("consumes '" + namespace
                    + "': location is read as written; write the directory, not a placeholder");
        }
        this.location = spec.getLocation();
        try {
            this.root = FileLocations.toPath(location).normalize().toAbsolutePath();
        } catch (IllegalArgumentException | java.nio.file.FileSystemNotFoundException e) {
            throw new IllegalArgumentException("consumes '" + namespace
                    + "': location is not a valid file:/// URI", e);
        }
        long adapterMax = parseSize(namespace, "maxSize", spec.getMaxSize());
        FileCacheSpec cacheSpec = spec.getCache();
        this.refresh = cacheSpec != null && cacheSpec.getRefresh() != null
                ? cacheSpec.getRefresh() : FileCacheSpec.ON_CHANGE;
        this.ttl = parseTtl(namespace, refresh, cacheSpec != null ? cacheSpec.getTtl() : null);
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

    private static Object[] newLocks(int count) {
        Object[] locks = new Object[count];
        for (int i = 0; i < count; i++) {
            locks[i] = new Object();
        }
        return locks;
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

    /** The {@code ttl} of a {@code ttl} policy; refuses an unknown policy or a missing ttl. */
    static Duration parseTtl(String namespace, String refresh, String ttl) {
        String where = "consumes '" + namespace + "' cache";
        switch (refresh) {
            case FileCacheSpec.ON_CHANGE, FileCacheSpec.ON_LOAD, FileCacheSpec.NEVER -> {
                if (ttl != null) {
                    throw new IllegalArgumentException(where + ": ttl applies to refresh: ttl"
                            + " only");
                }
                return null;
            }
            case FileCacheSpec.TTL -> {
                if (ttl == null || ttl.isBlank()) {
                    throw new IllegalArgumentException(where + ": refresh: ttl needs a ttl,"
                            + " such as PT5M");
                }
                try {
                    Duration parsed = Duration.parse(ttl.trim());
                    if (parsed.isNegative() || parsed.isZero()) {
                        throw new IllegalArgumentException(where + ": ttl must be positive");
                    }
                    return parsed;
                } catch (DateTimeParseException e) {
                    throw new IllegalArgumentException(where + ": ttl is not an ISO 8601"
                            + " duration such as PT5M", e);
                }
            }
            default -> throw new IllegalArgumentException(where + ": unknown refresh '"
                    + refresh + "'");
        }
    }

    /** Refuses at load what a call would fail on: an unknown action, format or schema. */
    static void check(String where, Operation operation) {
        FileOperationSpec op = operation.spec();
        String action = op.effectiveAction();
        if (FileOperationSpec.LIST.equals(action)) {
            if (op.getGlob() != null) {
                try {
                    FileSystems.getDefault().getPathMatcher("glob:" + op.getGlob());
                } catch (RuntimeException e) {
                    throw new IllegalArgumentException(where + ": glob '" + op.getGlob()
                            + "' is not a valid pattern", e);
                }
            }
        } else if (!FileOperationSpec.READ.equals(action) && !op.isWrite()) {
            throw new IllegalArgumentException(where + ": unknown action '" + action + "'");
        } else if (op.getGlob() != null) {
            throw new IllegalArgumentException(where + ": glob applies to action: list only");
        }
        String path = operation.resource().getPath();
        if (path == null || !STATIC_PATH.matcher(path.replaceAll("\\{\\{[^}]+\\}\\}", "x"))
                .matches()) {
            throw new IllegalArgumentException(where + ": path '" + path + "' may hold only"
                    + " ASCII letters, digits, '.', '_', '-', '/' and {{placeholders}}");
        }
        String declaredFormat = op.getOutputRawFormat();
        if (declaredFormat != null && !FORMATS.contains(declaredFormat.toLowerCase())) {
            throw new IllegalArgumentException(where + ": unknown outputRawFormat '"
                    + declaredFormat + "'");
        }
        String format = operation.fileFormat(operation.resource().getPath());
        if (op.isWrite()) {
            FileBodies.check(where, action, format, op.getBody());
        } else if (op.getBody() != null) {
            throw new IllegalArgumentException(where + ": body applies to action: write and"
                    + " append only");
        }
        if (FileOperationSpec.READ.equals(action) && FileFormats.isBinaryEncoded(format)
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
        FileBodies.Body body = operation.spec().isWrite()
                ? FileBodies.render(operationName, operation.spec().getBody(), values)
                : null;
        return new FileInvocation(this, operation, file, relative, values, body);
    }

    /** A {@code write} or {@code append} changes a file; {@code read} and {@code list} do not. */
    @Override
    public boolean isWriteOperation(String operationName) {
        Operation operation = operations.get(operationName);
        return operation != null && operation.spec().isWrite();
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

    /** @return the cache (for tests) */
    FileContentCache cache() {
        return cache;
    }

    /**
     * With {@code refresh: onLoad}, read once every file a read operation names without a
     * placeholder, so that calls answer from the cache. A file that cannot be read yet is left
     * for its first call.
     */
    @Override
    public void start() throws Exception {
        if (!FileCacheSpec.ON_LOAD.equals(refresh)) {
            return;
        }
        for (Operation operation : operations.values()) {
            String path = operation.resource().getPath();
            if (!FileOperationSpec.READ.equals(operation.action()) || path.contains("{{")
                    || !FileFormats.isParsed(operation.format(path))) {
                continue;
            }
            FileInvocation invocation = prepare(operation.name(), Map.of());
            FileConsumedResult result = execute(operation, invocation.operation(),
                    invocation.file(), invocation.relativePath(), null);
            if (!result.isSuccessful()) {
                logger.info("consumes '{}' could not preload {}: {}", getNamespace(), path,
                        result.reason());
            }
        }
    }

    @Override
    public void stop() throws Exception {
        cache.clear();
    }

    /** Run one prepared operation. */
    FileConsumedResult execute(Operation operation, ConsumedOperationView view, Path file,
            String relativePath, FileBodies.Body body) {
        return switch (operation.action()) {
            case FileOperationSpec.LIST -> list(operation, view, file, relativePath);
            case FileOperationSpec.WRITE, FileOperationSpec.APPEND ->
                write(operation, view, file, relativePath, body);
            default -> read(operation, view, file, relativePath);
        };
    }

    /**
     * Write or append the body to one file, under a lock per file so that two calls of this
     * replica never interleave. A {@code write} goes to a temporary file in the same directory,
     * then replaces the file in one atomic move, so a reader never sees half of it; an
     * {@code append} adds to the end, and a {@code json} body on a delimited file adds rows in
     * the column order of its header, without a second header. A symbolic link to a file under
     * the location is written through, never replaced. Missing directories are created, under
     * the location only, once the body is known to fit. The file's cache entry is dropped.
     *
     * @return {@code {path, size}}, or 413 when the file would be larger than {@code maxSize},
     *         404 when the location does not exist
     */
    FileConsumedResult write(Operation operation, ConsumedOperationView view, Path file,
            String relativePath, FileBodies.Body body) {
        boolean append = FileOperationSpec.APPEND.equals(operation.action());
        String format = operation.fileFormat(relativePath);
        Object lock = writeLocks[Math.floorMod(file.hashCode(), writeLocks.length)];
        try {
            synchronized (lock) {
                if (!Files.isDirectory(root)) {
                    return FileConsumedResult.failure(view, 404,
                            "The location of the file does not exist", null);
                }
                Path realRoot = root.toRealPath();
                if (Files.isSymbolicLink(file) && (!Files.exists(file)
                        || !file.toRealPath().startsWith(realRoot))) {
                    // A link to nowhere would make an append create its target, maybe outside
                    return FileConsumedResult.failure(view, 409,
                            "The path is a link that does not lead to a file under the location",
                            null);
                }
                BasicFileAttributes existing = attributes(file);
                if (existing != null && (!existing.isRegularFile()
                        || !file.toRealPath().startsWith(realRoot))) {
                    return FileConsumedResult.failure(view, 409,
                            "The path names something other than a file", null);
                }
                long before = append && existing != null ? existing.size() : 0;
                byte[] bytes = FileBodies.bytes(body, format, view.delimited(),
                        operation.charset(), append ? file : null, before);
                long size = before + bytes.length;
                if (size > operation.maxSize()) {
                    return FileConsumedResult.failure(view, 413,
                            "The file would be larger than maxSize", null);
                }
                // Only now that the write will happen: a refused one leaves no directory behind
                createParents(realRoot, file.getParent());
                if (append) {
                    Files.write(file, bytes, StandardOpenOption.CREATE,
                            StandardOpenOption.APPEND, StandardOpenOption.WRITE);
                } else {
                    // A link to a file under the location is written through, as by an append,
                    // not replaced by a regular file
                    replace(existing != null ? file.toRealPath() : file, bytes);
                }
                cache.invalidate(file);
                ObjectNode written = IkanosMappers.json().createObjectNode();
                written.put("path", relativePath);
                written.put("size", Files.size(file));
                return FileConsumedResult.document(view, written);
            }
        } catch (FileBodies.BodyException e) {
            return FileConsumedResult.failure(view, 400, e.getMessage(), e);
        } catch (IOException e) {
            logger.warn("Cannot {} {} of consumes '{}': {}", operation.action(), relativePath,
                    getNamespace(), e.getMessage());
            return FileConsumedResult.failure(view, 502, "The file cannot be written", e);
        }
    }

    /**
     * Create the missing directories above a file, refusing when the nearest one that exists is
     * not under the location: a link must not lead a write outside it.
     */
    static void createParents(Path realRoot, Path parent) throws IOException {
        Path existing = parent;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null || !existing.toRealPath().startsWith(realRoot)) {
            throw new IOException("The directory of the file is not under the location");
        }
        Files.createDirectories(parent);
    }

    /**
     * Replace a file with {@code bytes} through a temporary file and an atomic move. The temporary
     * file is created with the default permissions of the directory (not the owner-only ones of
     * {@link Files#createTempFile}), then given those of the file it replaces, so a write does
     * not take a shared file away from the other readers of the volume.
     */
    static void replace(Path file, byte[] bytes) throws IOException {
        Path temp = file.resolveSibling("." + file.getFileName() + "." + UUID.randomUUID()
                + TEMP_SUFFIX);
        try {
            Files.write(temp, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
            PosixFileAttributeView posix = Files.getFileAttributeView(file,
                    PosixFileAttributeView.class);
            if (posix != null && Files.exists(file)) {
                Files.setPosixFilePermissions(temp, posix.readAttributes().permissions());
            }
            try {
                Files.move(temp, file, StandardCopyOption.ATOMIC_MOVE,
                        StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    /**
     * Read one file, from the cache when the refresh policy allows it, and parse it as its format
     * says. A binary file is never cached: only its size is checked here, its bytes are read when
     * an exposer streams them.
     */
    FileConsumedResult read(Operation operation, ConsumedOperationView view, Path file,
            String relativePath) {
        String format = view.outputRawFormat();
        String mediaType = FileFormats.mediaType(view.outputMediaType(), format, relativePath);
        FileContentCache.Key key = new FileContentCache.Key(file, operation.name());
        try {
            boolean cached = FileFormats.isParsed(format)
                    && !FileCacheSpec.NEVER.equals(refresh);
            FileContentCache.Entry entry = cached ? cache.get(key) : null;
            if (entry != null && (FileCacheSpec.ON_LOAD.equals(refresh)
                    || (FileCacheSpec.TTL.equals(refresh)
                            && System.nanoTime() - entry.loadedAtNanos() < ttl.toNanos()))) {
                return fromCache(view, entry);
            }
            BasicFileAttributes attributes = attributes(file);
            if (attributes == null || !attributes.isRegularFile()) {
                cache.invalidate(file);
                return notFound(view, relativePath);
            }
            if (entry != null && FileCacheSpec.ON_CHANGE.equals(refresh)
                    && entry.matches(attributes.size(), attributes.lastModifiedTime())) {
                return fromCache(view, entry);
            }
            if (attributes.size() > operation.maxSize()) {
                return tooLarge(view, operation, relativePath, attributes.size());
            }
            if (!FileFormats.isParsed(format)) {
                return FileConsumedResult.binary(view, mediaType, file);
            }
            long generation = cache.generation();
            StableRead read = readStable(file, attributes, operation.maxSize());
            if (read == null) {
                return FileConsumedResult.failure(view, 503, "The file is being written", null);
            }
            if (read.bytes() == null || read.attributes().size() > operation.maxSize()) {
                return tooLarge(view, operation, relativePath, read.attributes().size());
            }
            FileConsumedResult result = parse(operation, view, mediaType, read.bytes(),
                    relativePath);
            if (cached && result.isSuccessful()) {
                // The caller may change its document: the cache keeps a copy of its own
                JsonNode document = result.document() != null ? result.document().deepCopy()
                        : null;
                cache.put(key, new FileContentCache.Entry(result.parsedText(), result.raw(),
                        document, mediaType, read.attributes().size(),
                        read.attributes().lastModifiedTime(), System.nanoTime()), generation);
            }
            return result;
        } catch (NoSuchFileException e) {
            cache.invalidate(file);
            return notFound(view, relativePath);
        } catch (IOException e) {
            logger.warn("Cannot read {} of consumes '{}': {}", relativePath, getNamespace(),
                    e.getMessage());
            return FileConsumedResult.failure(view, 502, "The file cannot be read", e);
        }
    }

    /** An answer from the cache, with its own copy of the document. */
    private static FileConsumedResult fromCache(ConsumedOperationView view,
            FileContentCache.Entry entry) {
        JsonNode document = entry.document() != null ? entry.document().deepCopy() : null;
        return entry.raw() != null
                ? FileConsumedResult.decoded(view, entry.mediaType(), entry.raw(), document)
                : FileConsumedResult.parsed(view, entry.mediaType(), entry.text(), document);
    }

    private static FileConsumedResult tooLarge(ConsumedOperationView view, Operation operation,
            String relativePath, long size) {
        return FileConsumedResult.failure(view, 502, "The file is larger than maxSize",
                new IOException(relativePath + " has " + size + " bytes, more than "
                        + operation.maxSize()));
    }

    /** The attributes of a file, following links, or {@code null} when there is none. */
    private static BasicFileAttributes attributes(Path file) throws IOException {
        try {
            return Files.readAttributes(file, BasicFileAttributes.class);
        } catch (NoSuchFileException e) {
            return null;
        }
    }

    /**
     * The bytes of a file and its attributes once they no longer changed while it was read; no
     * bytes when the file grew past {@code maxSize}.
     */
    record StableRead(byte[] bytes, BasicFileAttributes attributes) {
    }

    /**
     * Read a file whose size and modified time are the same before and after the read, so that a
     * file being written is never parsed half done. A file that keeps changing is retried a few
     * times, then given up on ({@code null}).
     */
    static StableRead readStable(Path file, BasicFileAttributes before, long maxSize)
            throws IOException {
        BasicFileAttributes start = before;
        for (int attempt = 0; attempt < STABLE_READ_ATTEMPTS; attempt++) {
            if (start.size() > maxSize) {
                return new StableRead(null, start);
            }
            byte[] bytes = readBytes(file, maxSize);
            BasicFileAttributes after = Files.readAttributes(file, BasicFileAttributes.class);
            if (after.size() == start.size() && after.size() == bytes.length
                    && after.lastModifiedTime().equals(start.lastModifiedTime())) {
                return new StableRead(bytes, after);
            }
            try {
                Thread.sleep(STABLE_READ_WAIT_MS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new IOException("Interrupted while the file was being written", e);
            }
            start = Files.readAttributes(file, BasicFileAttributes.class);
        }
        return null;
    }

    /**
     * List the files of one directory, matching {@code glob} when declared: an array of
     * {@code {name, path, size, mediaType, modified}}, sorted by name, {@code path} relative to
     * the location. Subdirectories, and links that leave the location, are left out.
     */
    FileConsumedResult list(Operation operation, ConsumedOperationView view, Path directory,
            String relativePath) {
        String glob = operation.spec().getGlob();
        PathMatcher matcher = glob != null
                ? FileSystems.getDefault().getPathMatcher("glob:" + glob) : null;
        try {
            if (!Files.isDirectory(directory)) {
                return FileConsumedResult.failure(view, 404,
                        "Directory not found: " + relativePath, null);
            }
            Path realRoot = root.toRealPath();
            String prefix = relativePath.equals(".") || relativePath.isEmpty() ? ""
                    : relativePath.replaceAll("/+$", "") + "/";
            List<ObjectNode> files = new ArrayList<>();
            try (DirectoryStream<Path> entries = Files.newDirectoryStream(directory)) {
                for (Path entry : entries) {
                    Path name = entry.getFileName();
                    if ((matcher != null && !matcher.matches(name))
                            || name.toString().endsWith(TEMP_SUFFIX)) {
                        continue;
                    }
                    BasicFileAttributes attributes = attributes(entry);
                    if (attributes == null || !attributes.isRegularFile()
                            || !entry.toRealPath().startsWith(realRoot)) {
                        continue;
                    }
                    if (files.size() == MAX_LISTED_FILES) {
                        return FileConsumedResult.failure(view, 502,
                                "The directory holds more than " + MAX_LISTED_FILES
                                        + " matching files",
                                null);
                    }
                    ObjectNode file = IkanosMappers.json().createObjectNode();
                    file.put("name", name.toString());
                    file.put("path", prefix + name);
                    file.put("size", attributes.size());
                    file.put("mediaType", FileFormats.guessMediaType(name.toString()));
                    file.put("modified", attributes.lastModifiedTime().toInstant().toString());
                    files.add(file);
                }
            }
            files.sort(Comparator.comparing(node -> node.get("name").asString()));
            ArrayNode listing = IkanosMappers.json().createArrayNode();
            files.forEach(listing::add);
            return FileConsumedResult.document(view, listing);
        } catch (IOException e) {
            logger.warn("Cannot list {} of consumes '{}': {}", relativePath, getNamespace(),
                    e.getMessage());
            return FileConsumedResult.failure(view, 502, "The directory cannot be read", e);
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

    /**
     * Read a whole file, at most {@code maxSize + 1} bytes: a file that grew past
     * {@code maxSize} since it was measured yields one byte more than its measured size, which
     * {@link #readStable} sees as a change.
     */
    static byte[] readBytes(Path file, long maxSize) throws IOException {
        try (InputStream in = Files.newInputStream(file)) {
            return in.readNBytes((int) Math.min(Integer.MAX_VALUE - 8, maxSize + 1));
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
