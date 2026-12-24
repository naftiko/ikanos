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
package io.ikanos.engine.exposes.mcp;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import org.restlet.Context;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import io.ikanos.Capability;
import io.ikanos.engine.aggregates.AggregateFlow;
import io.ikanos.engine.aggregates.FlowResult;
import io.ikanos.engine.consumes.ConsumedResult;
import io.ikanos.engine.consumes.Freshness;
import io.ikanos.engine.consumes.mcp.McpClientException;
import io.ikanos.engine.consumes.mcp.McpReadResult;
import io.ikanos.engine.execution.StepOutcomes;
import io.ikanos.validation.BinarySize;
import io.ikanos.engine.util.FileLocations;
import io.ikanos.engine.exposes.CallerClaims;
import io.ikanos.engine.util.OperationStepExecutor;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.ObjectMapper;

/**
 * Handles MCP resource reads by serving either dynamic (HTTP-backed) or static (file-backed)
 * resources.
 *
 * <p><b>Dynamic resources</b> reuse {@link OperationStepExecutor} exactly like tools — the same
 * {@code call}/{@code steps}/{@code with} orchestration model applies. A resource with
 * {@code ref} runs its aggregate flow instead, with the URI template variables as the flow's
 * inputs.</p>
 *
 * <p><b>Static resources</b> read files from a {@code file:///} directory with strict path
 * validation to prevent directory traversal.</p>
 */
public class ResourceHandler {

    /** Allowed path segment characters — no {@code ..}, no special characters. */
    private static final Pattern SAFE_SEGMENT = Pattern.compile("^[a-zA-Z0-9._-]+$");

    private final Capability capability;
    private final List<McpServerResourceSpec> resourceSpecs;
    private final OperationStepExecutor stepExecutor;
    private final String namespace;

    /**
     * Adapter-level {@code maxBinarySize} sized string ({@code exposes.<name>.maxBinarySize}), or
     * {@code null} when none is declared. Threaded into
     * {@link io.ikanos.engine.consumes.ConsumedOperationView#maxBinaryBytes(String)} (dynamic
     * resources) and {@link BinarySize#parseOrDefault(String)} (static files) so the per-op value
     * still wins but the adapter cap overrides the engine default (§4.7 / §8.1).
     */
    private final String maxBinarySize;

    public ResourceHandler(Capability capability, Map<String, McpServerResourceSpec> resources,
            String namespace) {
        this(capability, resources, namespace, null);
    }

    public ResourceHandler(Capability capability, Map<String, McpServerResourceSpec> resources,
            String namespace, String maxBinarySize) {
        this.capability = capability;
        this.resourceSpecs = resources != null ? new ArrayList<>(resources.values()) : new ArrayList<>();
        this.stepExecutor = new OperationStepExecutor(capability, namespace);
        this.namespace = namespace;
        this.maxBinarySize = maxBinarySize;
    }

    /**
     * A single resource content item returned by {@link #read}.
     */
    public static class ResourceContent {
        public final String uri;
        public final String mimeType;
        /** UTF-8 text content, or {@code null} when binary. */
        public final String text;
        /** Base64-encoded binary content, or {@code null} when text. */
        public final String blob;
        /**
         * Content-item {@code _meta} (for example MCP Apps {@code ui} metadata), or {@code null}
         * when the resource declares none.
         */
        public final Map<String, Object> meta;
        /**
         * How long the upstream said this content stays fresh; {@link Freshness#UNKNOWN} for
         * static files and for resources read through orchestration steps.
         */
        public final Freshness freshness;

        private ResourceContent(String uri, String mimeType, String text, String blob,
                Map<String, Object> meta, Freshness freshness) {
            this.uri = uri;
            this.mimeType = mimeType;
            this.text = text;
            this.blob = blob;
            this.meta = meta;
            this.freshness = freshness;
        }

        public static ResourceContent text(String uri, String mimeType, String text) {
            return new ResourceContent(uri, mimeType, text, null, null, Freshness.UNKNOWN);
        }

        /**
         * Return a copy of this content item carrying {@code meta} as its {@code _meta}.
         */
        public ResourceContent withMeta(Map<String, Object> meta) {
            return new ResourceContent(uri, mimeType, text, blob, meta, freshness);
        }

        /**
         * Return a copy of this content item carrying the upstream {@code freshness}.
         */
        public ResourceContent withFreshness(Freshness freshness) {
            return new ResourceContent(uri, mimeType, text, blob, meta, freshness);
        }

        /**
         * Create a binary resource content item. The {@code base64} payload is sent to the agent
         * as the {@code blob} field of an MCP {@code BlobResourceContents} (§4.5).
         *
         * @param uri      the concrete resource URI
         * @param mimeType the resolved contract media type
         * @param base64   the base64-encoded bytes
         */
        public static ResourceContent binary(String uri, String mimeType, String base64) {
            return new ResourceContent(uri, mimeType, null, base64, null, Freshness.UNKNOWN);
        }
    }

    /**
     * A concrete resource entry returned by {@link #listAll()} for {@code resources/list}.
     *
     * @param uri         the concrete resource URI (expanded per file for static directories)
     * @param name        the resource name (its key in the capability)
     * @param title       the human-readable title (falls back to {@code name})
     * @param description the resource description
     * @param mimeType    the declared or probed MIME type, or {@code null}
     * @param meta        the entry {@code _meta} (for example MCP Apps {@code ui}), or {@code null}
     */
    public record ResourceDescriptor(String uri, String name, String title, String description,
            String mimeType, Map<String, Object> meta) {
    }

    /**
     * Read the resource identified by {@code uri}. Resolves URI template parameters from the URI
     * when the spec uses {@code {param}} placeholders.
     *
     * @param uri the concrete resource URI requested by the agent
     * @return list of content items (typically one)
     * @throws IOException when reading a static file fails
     * @throws ResourceNotFoundException when no resource serves this URI: none matches it, or
     *         the file under a static resource is missing or outside its location
     * @throws IllegalArgumentException when the URI is malformed for the matched resource
     */
    public List<ResourceContent> read(String uri) throws Exception {
        McpServerResourceSpec spec = find(uri);
        if (spec == null) {
            throw new ResourceNotFoundException(uri, "Unknown resource URI: " + uri);
        }
        if (spec.isStatic()) {
            return withResourceMeta(spec, readStatic(spec, uri));
        }
        return withResourceMeta(spec, readDynamic(spec, uri, matchTemplate(spec.getUri(), uri)));
    }

    /**
     * Find the resource that serves {@code uri}: a static resource whose URI is {@code uri} or a
     * prefix of it (file listings), or a dynamic resource whose URI or template matches it. The
     * first declared match wins, as for {@link #read(String)}.
     *
     * @param uri the concrete resource URI requested by the agent
     * @return the matching resource, or {@code null} when none matches
     */
    public McpServerResourceSpec find(String uri) {
        for (McpServerResourceSpec spec : resourceSpecs) {
            boolean matches = spec.isStatic()
                    ? uriMatchesStatic(spec, uri)
                    : matchTemplate(spec.getUri(), uri) != null;
            if (matches) {
                return spec;
            }
        }
        return null;
    }

    /**
     * Enumerate all concrete resource descriptors, expanding static location directories into
     * per-file entries.
     *
     * @return one descriptor per concrete resource, for resources/list
     */
    public List<ResourceDescriptor> listAll() {
        List<ResourceDescriptor> result = new ArrayList<>();
        for (McpServerResourceSpec spec : resourceSpecs) {
            if (spec.isStatic()) {
                result.addAll(listStaticFiles(spec));
            } else if (!spec.isTemplate()) {
                result.add(descriptor(spec, spec.getUri(), spec.getMimeType()));
            }
        }
        return result;
    }

    private static ResourceDescriptor descriptor(McpServerResourceSpec spec, String uri,
            String mimeType) {
        return new ResourceDescriptor(uri, spec.getName(),
                spec.getTitle() != null ? spec.getTitle() : spec.getName(),
                spec.getDescription(), mimeType, McpAppsMetadata.resourceMeta(spec.getUi()));
    }

    /**
     * Attach the resource's {@code _meta} (MCP Apps {@code ui}) to every content item. The SEP
     * gives the content item precedence over the list entry, so both carry the same metadata.
     */
    private static List<ResourceContent> withResourceMeta(McpServerResourceSpec spec,
            List<ResourceContent> contents) {
        Map<String, Object> meta = McpAppsMetadata.resourceMeta(spec.getUi());
        if (meta == null) {
            return contents;
        }
        List<ResourceContent> result = new ArrayList<>(contents.size());
        for (ResourceContent content : contents) {
            result.add(content.withMeta(meta));
        }
        return result;
    }

    /**
     * Return all resource template descriptors (specs whose URIs contain {@code {param}}).
     */
    public List<McpServerResourceSpec> listTemplates() {
        List<McpServerResourceSpec> templates = new ArrayList<>();
        for (McpServerResourceSpec spec : resourceSpecs) {
            if (spec.isTemplate()) {
                templates.add(spec);
            }
        }
        return templates;
    }

    // ── Static resource helpers ──────────────────────────────────────────────────────────────────

    private boolean uriMatchesStatic(McpServerResourceSpec spec, String requestedUri) {
        return matchesStatic(spec.getUri(), requestedUri);
    }

    /**
     * Whether a static resource at {@code baseUri} serves {@code requestedUri}: the URI itself,
     * or a file under it ({@code <baseUri>/...}). {@code resources/read} picks a static resource
     * by this rule, and so must anything that predicts which resource a read reaches.
     */
    public static boolean matchesStatic(String baseUri, String requestedUri) {
        return requestedUri.equals(baseUri) || requestedUri.startsWith(baseUri + "/");
    }

    /**
     * Check {@code uri} as {@link #read(String)} checks it before reading the file of a static
     * resource, without reading it. Restlet's MCP server finds only the files listed at start, so
     * it answers a read of any other URI under a static resource as not found: this tells a
     * directory or a malformed path, which are invalid, from a missing file.
     *
     * @param uri the concrete resource URI requested by the agent
     * @return whether a static resource serves {@code uri} and its file is there
     * @throws ResourceNotFoundException when the file is missing or outside the location
     * @throws IllegalArgumentException when the URI names a directory or has an invalid segment
     * @throws IOException when the location cannot be resolved
     */
    public boolean checkStatic(String uri) throws IOException {
        McpServerResourceSpec spec = find(uri);
        if (spec == null || !spec.isStatic()) {
            return false;
        }
        staticFile(spec, uri);
        return true;
    }

    private List<ResourceContent> readStatic(McpServerResourceSpec spec, String requestedUri)
            throws IOException {
        Path resolvedTarget = staticFile(spec, requestedUri);

        String mimeType = spec.getMimeType() != null ? spec.getMimeType()
                : probeMimeType(resolvedTarget);

        // MIME-aware branch (§4.5 / §8.5): binary static files (image/*, audio/*, application/pdf,
        // application/zip, …) must be returned as a base64 BlobResourceContents. Reading them as
        // UTF-8 text silently corrupts the bytes. Only text-family MIME types take the text path.
        if (isBinaryMime(mimeType)) {
            long maxBytes = BinarySize.parseOrDefault(maxBinarySize);
            long size = Files.size(resolvedTarget);
            if (size > maxBytes) {
                throw new OperationStepExecutor.BinarySizeExceededException(size, maxBytes);
            }
            byte[] bytes = Files.readAllBytes(resolvedTarget);
            return List.of(ResourceContent.binary(requestedUri, mimeType,
                    Base64.getEncoder().encodeToString(bytes)));
        }

        String text = Files.readString(resolvedTarget, StandardCharsets.UTF_8);
        return List.of(ResourceContent.text(requestedUri, mimeType, text));
    }

    /**
     * The file a static resource serves at {@code requestedUri}, checked as {@link #read} checks
     * it: inside the location, there, and not a directory.
     */
    private Path staticFile(McpServerResourceSpec spec, String requestedUri) throws IOException {
        Path baseDir = locationToPath(spec.getLocation());

        String relative = requestedUri.equals(spec.getUri()) ? ""
                : requestedUri.substring(spec.getUri().length() + 1); // strip leading /

        Path target;
        if (relative.isEmpty()) {
            // URI points directly at the base directory — look for an index file or error
            target = baseDir;
        } else {
            // Validate each path segment to prevent directory traversal
            String[] segments = relative.split("/");
            for (String segment : segments) {
                if (!SAFE_SEGMENT.matcher(segment).matches()) {
                    throw new IllegalArgumentException(
                            "Invalid path segment in resource URI: " + segment);
                }
            }
            target = baseDir.resolve(relative).normalize();
        }

        // Nothing is served outside the location: to the caller, a path that escapes it names no
        // resource, whether or not a file is there, so both answer the same not-found
        Path base = baseDir.normalize();
        target = target.normalize();
        if (!target.startsWith(base)) {
            throw traversal(requestedUri);
        }
        // A missing file, or a path through a regular file (ENOTDIR on Linux, which toRealPath
        // reports as a plain FileSystemException), names no resource either. A file that cannot
        // be read (access denied) is not reported as missing: notExists is false for it.
        for (Path parent = target.getParent(); parent != null && parent.startsWith(base)
                && !parent.equals(base); parent = parent.getParent()) {
            if (Files.isRegularFile(parent)) {
                throw notFound(requestedUri);
            }
        }
        if (Files.notExists(target)) {
            throw notFound(requestedUri);
        }

        // Containment check after resolving symlinks
        Path resolvedBase = baseDir.toRealPath();
        Path resolvedTarget;
        try {
            resolvedTarget = target.toRealPath();
        } catch (NoSuchFileException e) {
            throw notFound(requestedUri);
        }
        if (!resolvedTarget.startsWith(resolvedBase)) {
            throw traversal(requestedUri);
        }

        if (Files.isDirectory(resolvedTarget)) {
            throw new IllegalArgumentException(
                    "Resource URI resolves to a directory, not a file: " + requestedUri);
        }
        return resolvedTarget;
    }

    private static ResourceNotFoundException notFound(String requestedUri) {
        return new ResourceNotFoundException(requestedUri, "Unknown resource URI: " + requestedUri);
    }

    /**
     * A path that escapes the location: logged on the server, answered to the caller as the
     * not-found of any missing file, so that it cannot tell whether a file is there.
     */
    private static ResourceNotFoundException traversal(String requestedUri) {
        Context.getCurrentLogger().warning(
                "Path traversal detected for resource URI: " + requestedUri);
        return notFound(requestedUri);
    }

    private List<ResourceDescriptor> listStaticFiles(McpServerResourceSpec spec) {
        List<ResourceDescriptor> entries = new ArrayList<>();
        try {
            Path baseDir = locationToPath(spec.getLocation()).toRealPath();
            Files.walk(baseDir)
                    .filter(Files::isRegularFile)
                    .sorted()
                    .forEach(file -> {
                        String relative = baseDir.relativize(file).toString().replace('\\', '/');
                        String fileUri = spec.getUri() + "/" + relative;
                        String mimeType = spec.getMimeType() != null ? spec.getMimeType()
                                : probeMimeType(file);
                        entries.add(descriptor(spec, fileUri, mimeType));
                    });
        } catch (IOException e) {
            Context.getCurrentLogger().warning("Cannot list static resource directory for '" + spec.getName()
                    + "': " + e.getMessage());
        }
        return entries;
    }

    private static Path locationToPath(String location) {
        // An absolute file:/// URI, or file:///./<path> relative to the working directory
        return FileLocations.toPath(location);
    }

    static String probeMimeType(Path path) {
        try {
            String probed = Files.probeContentType(path);
            if (probed != null) {
                return probed;
            }
        } catch (IOException ignored) {
        }
        return mimeTypeFromExtension(path.getFileName().toString());
    }

    /**
     * Extension-based fallback used when the platform {@code probeContentType} returns
     * {@code null} (notably on Windows and minimal JREs). Unknown extensions map to
     * {@code application/octet-stream}, which takes the binary path.
     */
    static String mimeTypeFromExtension(String fileName) {
        String name = fileName.toLowerCase(java.util.Locale.ROOT);
        if (name.endsWith(".md")) return "text/markdown";
        if (name.endsWith(".json")) return "application/json";
        if (name.endsWith(".yaml") || name.endsWith(".yml")) return "application/yaml";
        if (name.endsWith(".txt")) return "text/plain";
        if (name.endsWith(".xml")) return "application/xml";
        if (name.endsWith(".html") || name.endsWith(".htm")) return "text/html";
        if (name.endsWith(".css")) return "text/css";
        if (name.endsWith(".js") || name.endsWith(".mjs")) return "text/javascript";
        // Common binary extensions — keeps the binary branch deterministic when the platform
        // probeContentType returns null (notably on Windows / minimal JREs).
        if (name.endsWith(".png")) return "image/png";
        if (name.endsWith(".jpg") || name.endsWith(".jpeg")) return "image/jpeg";
        if (name.endsWith(".gif")) return "image/gif";
        if (name.endsWith(".webp")) return "image/webp";
        if (name.endsWith(".svg")) return "image/svg+xml";
        if (name.endsWith(".pdf")) return "application/pdf";
        if (name.endsWith(".zip")) return "application/zip";
        if (name.endsWith(".mp3")) return "audio/mpeg";
        if (name.endsWith(".wav")) return "audio/wav";
        return "application/octet-stream";
    }

    /**
     * Classifies a media type as text or binary for the purpose of choosing between
     * {@code TextResourceContents} and {@code BlobResourceContents} (§4.5 / §14).
     *
     * <p>Text-family types ({@code text/*}, {@code application/json}, {@code application/yaml},
     * {@code application/xml}, {@code application/javascript}) take the UTF-8 text path; everything
     * else (images, audio, PDF, ZIP, {@code application/octet-stream}, …) is treated as binary and
     * returned as a base64 blob.</p>
     */
    public static boolean isBinaryMime(String mimeType) {
        if (mimeType == null || mimeType.isBlank()) {
            // Unknown type — be safe and treat as binary so bytes are never UTF-8 corrupted.
            return true;
        }
        // Strip any parameters (e.g. "text/plain; charset=utf-8") and normalise.
        String base = mimeType;
        int semicolon = base.indexOf(';');
        if (semicolon >= 0) {
            base = base.substring(0, semicolon);
        }
        base = base.trim().toLowerCase();

        if (base.startsWith("text/")) {
            return false;
        }
        switch (base) {
            case "application/json":
            case "application/yaml":
            case "application/x-yaml":
            case "application/xml":
            case "application/javascript":
                return false;
            default:
                // Structured-syntax text suffixes such as application/vnd.api+json or
                // application/problem+json are still text.
                if (base.endsWith("+json") || base.endsWith("+xml") || base.endsWith("+yaml")) {
                    return false;
                }
                return true;
        }
    }

    // ── Dynamic resource helpers ─────────────────────────────────────────────────────────────────

    private List<ResourceContent> readDynamic(McpServerResourceSpec spec, String uri,
            Map<String, String> templateParams) throws Exception {

        AggregateFlow flow = spec.getRef() != null ? capability.lookupFlow(spec.getRef()) : null;
        Map<String, Object> parameters = new HashMap<>(templateParams);
        // The caller's validated claims, for {{auth.claims...}} templates (#998)
        CallerClaims.putInto(parameters, CallerClaims.current());
        OperationStepExecutor.mergeWithParameters(spec.getWith(), parameters, namespace);

        if (flow != null) {
            return readFlow(spec, uri, flow, flowInputs(flow, parameters));
        }

        ConsumedResult found;
        try {
            found = stepExecutor.execute(spec.getCall(), spec.getSteps(), parameters,
                    "Resource '" + spec.getName() + "'");
        } catch (McpClientException e) {
            if (spec.getCall() != null && spec.getSteps().isEmpty()
                    && StepOutcomes.NOT_FOUND.equals(e.stepOutcome())) {
                // The consumed MCP resource does not exist upstream: neither does this one
                throw new ResourceNotFoundException(uri, e.getMessage());
            }
            throw e;
        }

        // resources/read has no isError: an upstream error, or no answer at all, fails it with a
        // reference, as in steps: mode, rather than return the error body as contents (#873, #879)
        if (found != null) {
            OperationStepExecutor.failIfUnsuccessful(spec.getName(), found);
        }

        if (found instanceof McpReadResult read && read.isResource()
                && spec.getSteps().isEmpty() && isEmpty(spec.getOutputParameters())
                && isEmpty(read.operation().outputParameters())) {
            return passThrough(spec, uri, read);
        }

        // Binary path: the consumed operation declared `outputRawFormat: binary`. Buffer the raw
        // bytes under the maxBinarySize cap and return a BlobResourceContents (base64) instead of
        // text. outputParameters mappings are skipped — they are nonsensical for raw bytes.
        // See capability-binary-content.md §4.5 / §8.3.
        if (found != null && found.operation().isBinary()) {
            List<ResourceContent> contents = readBinaryDynamic(spec, uri, found);
            Freshness freshness = freshness(spec, found);
            return contents.stream().map(content -> content.withFreshness(freshness)).toList();
        }

        String text = extractContent(spec, found, parameters);
        String mimeType = spec.getMimeType() != null ? spec.getMimeType() : "application/json";
        return List.of(ResourceContent.text(uri, mimeType, text)
                .withFreshness(freshness(spec, found)));
    }

    /**
     * The read's parameters as inputs of the flow a resource refers to: once {@code with} is
     * merged, each text value of a flow input is read as the input's declared {@code integer},
     * {@code number} or {@code boolean}, as a REST path value is, so the flow gets {@code 5} for
     * {@code orders://5}, never {@code "5"}, whether the URI variable names the input or
     * {@code with} passes it on ({@code order-id: "{{order_id}}"}). Other values are kept. The
     * load checked that a URI value only reaches a scalar input ({@code AggregateRefResolver}).
     *
     * @throws IllegalArgumentException when a value is not of its input's type
     */
    static Map<String, Object> flowInputs(AggregateFlow flow, Map<String, ?> parameters) {
        Map<String, InputParameterSpec> declared = new HashMap<>();
        for (InputParameterSpec input : flow.getInputParameters()) {
            declared.put(input.getName(), input);
        }
        ObjectMapper mapper = IkanosMappers.json();
        Map<String, Object> inputs = new HashMap<>();
        for (Map.Entry<String, ?> entry : parameters.entrySet()) {
            InputParameterSpec input = declared.get(entry.getKey());
            inputs.put(entry.getKey(), input != null && entry.getValue() instanceof String text
                    ? Resolver.typedScalar(input, text, mapper)
                    : entry.getValue());
        }
        return inputs;
    }

    /**
     * Read a resource through its aggregate flow. A flow with mappings, or a mock flow, gives the
     * content as is; otherwise the flow's last result is read as for a resource with
     * {@code call}: an upstream error fails the read, a binary result is a blob, and the
     * resource's {@code outputParameters} map a text one. The freshness stays unknown: the flow
     * may call several upstreams, and no one answer speaks for the result.
     */
    private List<ResourceContent> readFlow(McpServerResourceSpec spec, String uri,
            AggregateFlow flow, Map<String, Object> parameters) throws Exception {
        FlowResult result = flow.execute(parameters);
        String mimeType = spec.getMimeType() != null ? spec.getMimeType() : "application/json";
        if (result.isMock()) {
            ObjectMapper mapper = IkanosMappers.json();
            return List.of(ResourceContent.text(uri, mimeType, mapper.writeValueAsString(
                    result.mockOutput != null ? result.mockOutput : mapper.createObjectNode())));
        }
        if (result.hasMappedOutput()) {
            return List.of(ResourceContent.text(uri, mimeType, result.mappedOutput));
        }
        ConsumedResult found = result.lastResult;
        if (found != null) {
            OperationStepExecutor.failIfUnsuccessful(spec.getName(), found);
            if (found.operation().isBinary()) {
                return readBinaryDynamic(spec, uri, found);
            }
        }
        return List.of(ResourceContent.text(uri, mimeType, extractContent(spec, found, parameters)));
    }

    private static boolean isEmpty(List<?> list) {
        return list == null || list.isEmpty();
    }

    /**
     * The contents of a consumed MCP resource, passed through as the upstream gave them, each
     * under the requested URI: no URI of the upstream reaches the caller. The resource's own
     * {@code mimeType}, when declared, replaces the upstream's. The upstream's {@code ttlMs} is
     * capped by the resource's own {@code ttlMs}, and only applies with {@code ttlFromUpstream}.
     */
    private static List<ResourceContent> passThrough(McpServerResourceSpec spec, String uri,
            McpReadResult read) {
        Freshness freshness = freshness(spec, read);
        List<ResourceContent> contents = new ArrayList<>();
        for (tools.jackson.databind.JsonNode content : read.contents()) {
            String mimeType = spec.getMimeType() != null ? spec.getMimeType()
                    : content.path("mimeType").asString("application/octet-stream");
            ResourceContent item = content.has("blob")
                    ? ResourceContent.binary(uri, mimeType, content.path("blob").asString())
                    : ResourceContent.text(uri, mimeType, content.path("text").asString(""));
            Map<String, Object> view = upstreamViewMeta(spec, content);
            if (view != null) {
                item = item.withMeta(view);
            }
            contents.add(item.withFreshness(freshness));
        }
        return contents;
    }

    /**
     * The MCP Apps metadata of an upstream view a {@code ui://} resource passes through: the
     * {@code _meta.ui} of the upstream's content item (its CSP, permissions, domain, border), so
     * the host renders the view as its server asked, or {@code null}. Only {@code ui} is carried,
     * never another {@code _meta} key, and not when the resource declares its own {@code ui},
     * which then replaces it ({@link #withResourceMeta}).
     */
    static Map<String, Object> upstreamViewMeta(McpServerResourceSpec spec,
            tools.jackson.databind.JsonNode content) {
        if (spec.getUi() != null || !McpAppsMetadata.isUiUri(spec.getUri())) {
            return null;
        }
        tools.jackson.databind.JsonNode ui = content.path("_meta").path("ui");
        if (!ui.isObject()) {
            return null;
        }
        Map<String, Object> meta = new java.util.LinkedHashMap<>();
        meta.put("ui", IkanosMappers.json().convertValue(ui, Map.class));
        return meta;
    }

    /**
     * The upstream freshness of a read, asked once the body is read so that the download time is
     * deducted. It is only meaningful for a single call: with steps, several upstreams contribute
     * and no one answer speaks for the result (#1019). The {@code ttlMs} of a consumed MCP
     * resource is capped by the resource's own {@code ttlMs}, whether its contents pass through
     * or are mapped.
     */
    static Freshness freshness(McpServerResourceSpec spec, ConsumedResult found) {
        if (found == null || spec.getCall() == null || !spec.getSteps().isEmpty()) {
            return Freshness.UNKNOWN;
        }
        Freshness upstream = found.freshness();
        if (found instanceof McpReadResult && upstream.ttlMs() != null
                && spec.getTtlMs() != null) {
            return new Freshness(Math.min(upstream.ttlMs(), spec.getTtlMs().longValue()),
                    upstream.privateOnly());
        }
        return upstream;
    }

    private String extractContent(McpServerResourceSpec spec,
            ConsumedResult found, Map<String, Object> parameters) throws IOException {

        if (found == null || !found.hasBody()) {
            return "";
        }

        String responseText = found.text();
        if (responseText == null) {
            return "";
        }

        String mapped = responseText.isEmpty()
                ? null
                : stepExecutor.mapResult(found, spec.getOutputParameters(), parameters);
        if (mapped == null && spec.getCall() != null && spec.getSteps().isEmpty()
                && (spec.getOutputParameters() == null || spec.getOutputParameters().isEmpty())) {
            // Without its own outputParameters, a direct call reads the consumed operation's
            // outputParameters, as a step would (#1321)
            mapped = stepExecutor.mapOperationOutput(found);
        }
        return mapped != null ? mapped : responseText;
    }

    /**
     * Build a binary {@link ResourceContent} for a dynamic resource whose consumed operation
     * declares {@code outputRawFormat: binary} (§4.5).
     *
     * <p>The bytes are buffered under the per-operation {@code maxBinarySize} cap (engine default
     * 10&nbsp;MiB) and base64-encoded. The media type follows the spec's declared {@code mimeType},
     * falling back to the resolved upstream/contract type, then {@code application/octet-stream}.
     * {@code outputParameters} mappings are skipped with an INFO log (§4.6).</p>
     */
    private List<ResourceContent> readBinaryDynamic(McpServerResourceSpec spec, String uri,
            ConsumedResult found) throws IOException {
        if (spec.getOutputParameters() != null && !spec.getOutputParameters().isEmpty()) {
            Context.getCurrentLogger().info(
                    "Skipping outputParameters mappings for resource '" + spec.getName()
                            + "': response is binary (" + found.mediaType() + ")");
        }

        byte[] bytes = found.bytes(found.operation().maxBinaryBytes(maxBinarySize));
        if (bytes == null) {
            // No entity to return — degrade to an empty blob rather than throwing.
            bytes = new byte[0];
        }

        String mimeType = spec.getMimeType() != null ? spec.getMimeType()
                : found.mediaType() != null ? found.mediaType()
                        : "application/octet-stream";
        String base64 = Base64.getEncoder().encodeToString(bytes);
        return List.of(ResourceContent.binary(uri, mimeType, base64));
    }

    /**
     * Match a concrete URI against a (possibly templated) spec URI.
     * Returns a map of extracted template parameters, or {@code null} if no match.
     */
    public static Map<String, String> matchTemplate(String specUri, String concreteUri) {
        if (specUri == null || concreteUri == null) {
            return null;
        }
        if (!specUri.contains("{")) {
            // Exact match required for non-template URIs
            return specUri.equals(concreteUri) ? new HashMap<>() : null;
        }

        // Build a regex from the template URI
        StringBuilder regex = new StringBuilder("^");
        Pattern varPattern = McpServerResourceSpec.TEMPLATE_VARIABLE;
        Matcher varMatcher = varPattern.matcher(specUri);
        List<String> varNames = new ArrayList<>();
        int last = 0;
        while (varMatcher.find()) {
            regex.append(Pattern.quote(specUri.substring(last, varMatcher.start())));
            regex.append("([^/]+)");
            varNames.add(varMatcher.group(1));
            last = varMatcher.end();
        }
        regex.append(Pattern.quote(specUri.substring(last)));
        regex.append("$");

        Matcher m = Pattern.compile(regex.toString()).matcher(concreteUri);
        if (!m.matches()) {
            return null;
        }
        Map<String, String> params = new ConcurrentHashMap<>();
        for (int i = 0; i < varNames.size(); i++) {
            params.put(varNames.get(i), m.group(i + 1));
        }
        return params;
    }

    public Capability getCapability() {
        return capability;
    }
}
