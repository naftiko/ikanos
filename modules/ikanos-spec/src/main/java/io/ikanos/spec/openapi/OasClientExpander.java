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
package io.ikanos.spec.openapi;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.snakeyaml.engine.v2.api.LoadSettings;
import tools.jackson.core.JsonParser;
import tools.jackson.core.json.JsonWriteFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.dataformat.yaml.YAMLFactory;
import tools.jackson.dataformat.yaml.YAMLMapper;
import tools.jackson.dataformat.yaml.YAMLParser;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.ContractFiles;
import io.ikanos.spec.consumes.http.ApiKeyAuthenticationSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.ConsumedMtlsAuthenticationSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.oas.OasClientSpec;
import io.ikanos.spec.consumes.oas.OasOperationSpec;
import io.swagger.parser.OpenAPIParser;
import io.swagger.v3.oas.models.OpenAPI;
import io.swagger.v3.oas.models.Operation;
import io.swagger.v3.oas.models.PathItem;
import io.swagger.v3.oas.models.media.MediaType;
import io.swagger.v3.oas.models.media.Schema;
import io.swagger.v3.oas.models.parameters.Parameter;
import io.swagger.v3.oas.models.security.SecurityRequirement;
import io.swagger.v3.oas.models.security.SecurityScheme;
import io.swagger.v3.oas.models.servers.Server;
import io.swagger.v3.oas.models.servers.ServerVariable;
import io.swagger.v3.parser.core.models.ParseOptions;
import io.swagger.v3.parser.core.models.SwaggerParseResult;
import io.swagger.v3.parser.util.DeserializationUtils;

/**
 * Expands each {@code consumes: type: oas} entry into the {@code type: http} adapter its local
 * OpenAPI document describes (#1417), the way the shared {@code definitions} are expanded: once,
 * when the capability loads, so the engine's HTTP path, the load-time checks and
 * {@code ikanos validate} all see an ordinary HTTP adapter.
 *
 * <p>For each listed operation, found by {@code operationId} (the key unless
 * {@code operationId} is set):</p>
 * <ul>
 *   <li>Every parameter (path-item level merged with operation level) and every top-level
 *       property of a JSON request body is an input, keyed by its contract name, or by the key
 *       {@link OasImportConverter#deriveParameterKey} derives when that name is not a valid key
 *       ({@code status[]} gives {@code status}). When a JSON body has a single property that
 *       is an object with properties, such as {@code {"invoice": {...}}}, its fields are the
 *       inputs instead, written inside it ({@link OperationExpander#unwrap}, #1511).</li>
 *   <li>An {@code inputParameters} entry of the operation selects a contract input by
 *       {@code wireName} (its key when absent) and {@code in} (needed when the name is used in two
 *       locations), and sets a fixed {@code value}, a {@code default}, a narrower {@code type}
 *       or a key of its own. A dotted {@code wireName} writes inside a JSON body property.</li>
 *   <li>An entry whose {@code wireName} the contract lacks is sent where its {@code in} says,
 *       as on a {@code type: http} operation, and listed in a warning unless the adapter sets
 *       {@code undeclaredInputs: ignore} (#1427). An operation's own {@code body} replaces the
 *       contract's, whose fields are then no inputs.</li>
 *   <li>A key used by two inputs, a {@code wireName} the contract does not have and no
 *       {@code in} sends anyway, a parameter
 *       serialized in a way the HTTP adapter cannot send ({@code deepObject}, {@code matrix},
 *       {@code label}, {@code content}) and an {@code operationId} the contract does not have
 *       fail the load. API-key parameters of {@code securitySchemes} are not inputs: they
 *       belong to {@code authentication}; {@code Authorization}, {@code Accept} and
 *       {@code Content-Type} header parameters are ignored, as OpenAPI 3.x says; and neither are
 *       header and query parameters the adapter's own {@code inputParameters} already send on
 *       every request with a fixed {@code value} or a {@code template}; a path parameter they
 *       fill that way is not required.</li>
 *   <li>The typed inputs ride on the HTTP operation ({@link HttpClientOperationSpec#getContractInputs}),
 *       so the engine applies their defaults and refuses a call that misses a required one.</li>
 * </ul>
 *
 * <p>The document is read from the capability's directory only, as the contracts of the
 * {@code grpc}, {@code graphql} and {@code smithy} adapters are: no absolute path, no {@code ..}
 * that leaves it, no symbolic link pointing outside it, no remote URL, and the same for every
 * external {@code $ref} it holds. Warnings: an {@code authentication} that matches none of the
 * contract's {@code securitySchemes}, or none where the contract asks for one.</p>
 */
public final class OasClientExpander {

    private static final Pattern SPEC_FILE =
            Pattern.compile("(?i)^[^{}]+\\.(ya?ml|json)$");
    private static final Pattern URI_SCHEME = Pattern.compile("^[A-Za-z][A-Za-z0-9+.-]*:.*");
    /** A plain-name fragment of an internal $ref: no '/' and no '.', so never a file path. */
    private static final Pattern ANCHOR = Pattern.compile("^[A-Za-z_][A-Za-z0-9_-]*$");
    /** A discriminator mapping value swagger-parser reads as a schema name, not a file. */
    private static final Pattern SCHEMA_NAME = Pattern.compile("^[^./#:]+$");
    private static final Pattern PATH_VARIABLE = Pattern.compile("\\{([^}]+)}");
    private static final Pattern SERVER_VARIABLE = Pattern.compile("\\{([^}]+)}");
    private static final Set<String> HTTP_METHODS =
            Set.of("GET", "HEAD", "POST", "PUT", "PATCH", "DELETE");
    private static final String JSON = "application/json";
    private static final String BODY = "body";
    /** The body marker that sends an emptied object as {} (#1132). */
    private static final String KEEP = "$keep";
    /**
     * The keys structured JSON body data reads as markers (#1132, #1511), as
     * {@code JsonBodyMarkers.isMarker} lists them: a field of that name is written {@code $$name}.
     */
    private static final Set<String> BODY_MARKERS =
            Set.of("$onlyIf", "$first", KEEP, "$inputs");

    /**
     * @param errors one message per problem, each naming the adapter
     * @param warnings one message per authentication that disagrees with the contract
     */
    public record Result(List<String> errors, List<String> warnings) {
    }

    private OasClientExpander() {
    }

    /**
     * Replace every {@code type: oas} entry of {@code capability.consumes} and of a standalone
     * file's root {@code consumes} with its expanded HTTP adapter.
     *
     * @param spec the spec, changed in place; {@code null} is a no-op
     * @param capabilityDir the directory contract paths resolve against, or {@code null} for the
     *        working directory
     * @return the errors and warnings; on an error, the entry in error is left as it was
     */
    public static Result expandAll(IkanosSpec spec, Path capabilityDir) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        if (spec == null) {
            return new Result(errors, warnings);
        }
        CapabilitySpec capability = spec.getCapability();
        if (capability != null) {
            expandList(capability.getConsumes(), capabilityDir, errors, warnings);
        }
        expandList(spec.getConsumes(), capabilityDir, errors, warnings);
        return new Result(List.copyOf(errors), List.copyOf(warnings));
    }

    /**
     * As {@link #expandAll}, failing on the first adapter in error.
     *
     * @return the warnings
     * @throws IllegalArgumentException listing the errors
     */
    public static List<String> expand(IkanosSpec spec, Path capabilityDir) {
        Result result = expandAll(spec, capabilityDir);
        if (!result.errors().isEmpty()) {
            throw new IllegalArgumentException(String.join("\n", result.errors()));
        }
        return result.warnings();
    }

    private static void expandList(List<ClientSpec> consumes, Path capabilityDir,
            List<String> errors, List<String> warnings) {
        if (consumes == null) {
            return;
        }
        for (int i = 0; i < consumes.size(); i++) {
            if (consumes.get(i) instanceof OasClientSpec oas) {
                List<String> own = new ArrayList<>();
                HttpClientSpec http = expandClient(oas, capabilityDir, own, warnings);
                if (own.isEmpty() && http != null) {
                    consumes.set(i, http);
                }
                errors.addAll(own);
            }
        }
    }

    /**
     * @return the HTTP adapter, or {@code null} when {@code errors} got a message
     */
    static HttpClientSpec expandClient(OasClientSpec oas, Path capabilityDir,
            List<String> errors, List<String> warnings) {
        String where = "Consumed OpenAPI adapter '" + oas.getNamespace() + "'";
        OpenAPI openApi = read(oas.getSpec(), capabilityDir, where, errors);
        if (openApi == null) {
            return null;
        }
        String baseUri = baseUri(oas, openApi, where, errors);
        if (baseUri == null) {
            return null;
        }
        if (oas.getAuthentication() instanceof ConsumedMtlsAuthenticationSpec
                && (oas.getBaseUri() == null || oas.getBaseUri().isBlank())
                && !baseUri.regionMatches(true, 0, "https://", 0, 8)) {
            // Found here rather than when the adapter is built, so ikanos validate reports it too
            errors.add(where + ": mtls authentication needs an https:// baseUri, but the spec's"
                    + " server is '" + baseUri + "': declare baseUri");
            return null;
        }
        HttpClientSpec http;
        try {
            http = new HttpClientSpec(oas.getNamespace(), baseUri, oas.getAuthentication());
        } catch (IllegalArgumentException e) {
            errors.add(where + ": " + e.getMessage());
            return null;
        }
        http.setTunnel(oas.getTunnel());
        Map<String, InputParameterSpec> adapterInputs = new LinkedHashMap<>();
        for (InputParameterSpec input : oas.getInputParameters()) {
            adapterInputs.put(input.getName(), input);
        }
        http.setInputParameters(adapterInputs);

        Map<String, Located> byOperationId = operationsById(openApi);
        Set<String> requirements = new HashSet<>();
        for (OasOperationSpec operation : oas.getOperations().values()) {
            String id = operation.contractOperationId();
            Located located = byOperationId.get(id);
            String opWhere = where + " operation '" + operation.getName() + "'";
            if (located == null) {
                errors.add(opWhere + ": operationId '" + id + "' is not in " + oas.getSpec());
                continue;
            }
            HttpClientOperationSpec expanded =
                    new OperationExpander(oas, openApi, located, operation, opWhere, errors,
                            warnings).expand();
            if (expanded == null) {
                continue;
            }
            HttpClientResourceSpec resource =
                    (HttpClientResourceSpec) expanded.getParentResource();
            Map<String, HttpClientOperationSpec> operations = new LinkedHashMap<>();
            operations.put(operation.getName(), expanded);
            resource.setOperations(operations);
            http.getResources().put(operation.getName(), resource);
            requirements.addAll(securityRequirements(openApi, located.operation()));
        }
        warnings.addAll(authenticationWarnings(oas, openApi, requirements, where));
        return errors.isEmpty() ? http : null;
    }

    // ---------------------------------------------------------------------------------------
    // Reading the contract
    // ---------------------------------------------------------------------------------------

    static OpenAPI read(String specPath, Path capabilityDir, String where, List<String> errors) {
        if (specPath == null || specPath.isBlank()) {
            errors.add(where + " requires spec");
            return null;
        }
        if (!SPEC_FILE.matcher(specPath).matches()) {
            errors.add(where + " spec '" + specPath
                    + "' must be a .yaml, .yml or .json file, without placeholders");
            return null;
        }
        Path base = (capabilityDir != null ? capabilityDir : Path.of("")).toAbsolutePath()
                .normalize();
        Path file = contained(base, base, specPath, where + " spec", errors);
        if (file == null) {
            return null;
        }
        Map<Path, JsonNode> checked = new LinkedHashMap<>();
        if (!checkReferences(base, file, where, errors, checked)) {
            return null;
        }
        if (!isOpenApiOrSwagger2(checked.get(file))) {
            // swagger-parser would try the other formats it knows, among them Swagger 1.2,
            // whose resource listing names API declarations by paths this check never reads
            errors.add(where + " spec '" + specPath
                    + "' must declare either openapi: 3.0.x or 3.1.x, or swagger: '2.0'");
            return null;
        }
        Path sandbox = null;
        try {
            // swagger-parser reads copies of the trees the check read, as ASCII JSON: never the
            // files themselves, which its YAML reader could read otherwise than this check's
            sandbox = Files.createTempDirectory("ikanos-oas-");
            for (Map.Entry<Path, JsonNode> entry : checked.entrySet()) {
                Path copy = sandbox.resolve(base.relativize(entry.getKey()).toString());
                Files.createDirectories(copy.getParent());
                Files.write(copy, json(entry.getValue()));
            }
            return parse(sandbox.resolve(base.relativize(file).toString()), specPath, where,
                    errors);
        } catch (IOException e) {
            errors.add(where + " cannot read spec '" + specPath + "': " + e.getMessage());
            return null;
        } finally {
            delete(sandbox);
        }
    }

    /** Writes the sandbox copies: JSON, which swagger-parser reads with Jackson, in ASCII. */
    private static final JsonMapper SANDBOX_WRITER = JsonMapper.builder()
            .enable(JsonWriteFeature.ESCAPE_NON_ASCII).build();

    /**
     * @return the tree as ASCII JSON with DEL escaped too: a file whose root is not an object
     *         is read by swagger-parser's YAML reader, which refuses a raw DEL. A raw DEL can
     *         only be inside a string, where its escape means the same
     */
    static byte[] json(JsonNode tree) {
        byte[] raw = SANDBOX_WRITER.writeValueAsBytes(tree);
        ByteArrayOutputStream out = new ByteArrayOutputStream(raw.length);
        for (byte b : raw) {
            if (b == 0x7F) {
                out.writeBytes("\\u007f".getBytes(StandardCharsets.US_ASCII));
            } else {
                out.write(b);
            }
        }
        return out.toByteArray();
    }

    /**
     * @return whether the root document declares OpenAPI 3.0 or 3.1, or Swagger 2.0, and only
     *         one of them: any other root falls through swagger-parser's readers to Swagger 1.2
     */
    static boolean isOpenApiOrSwagger2(JsonNode root) {
        if (root == null || !root.isObject() || root.has("swaggerVersion")) {
            return false;
        }
        JsonNode openapi = root.get("openapi");
        JsonNode swagger = root.get("swagger");
        boolean v3 = openapi != null && openapi.isString()
                && (openapi.asString().startsWith("3.0.") || openapi.asString().startsWith("3.1."));
        boolean v2 = swagger != null && (swagger.isString() || swagger.isNumber())
                && "2.0".equals(swagger.asString());
        return v3 ? swagger == null : v2 && openapi == null;
    }

    private static OpenAPI parse(Path copy, String specPath, String where, List<String> errors) {
        raiseParserYamlLimit();
        ParseOptions options = new ParseOptions();
        options.setResolve(true);
        options.setResolveFully(true);
        SwaggerParseResult result;
        try {
            // A file: URI, not a path: the 3.1 reference resolver reads the location as a URI,
            // and a Windows path (C:\...) is not one
            result = new OpenAPIParser().readLocation(copy.toUri().toString(), null, options);
        } catch (RuntimeException e) {
            errors.add(where + " cannot read spec '" + specPath + "': " + e.getMessage());
            return null;
        }
        if (result == null || result.getOpenAPI() == null) {
            errors.add(where + " cannot read spec '" + specPath + "'" + messages(result));
            return null;
        }
        return result.getOpenAPI();
    }

    /** Deletes the sandbox directory and its copies; a failure leaves them to the OS. */
    private static void delete(Path sandbox) {
        if (sandbox == null) {
            return;
        }
        try (var paths = Files.walk(sandbox)) {
            paths.sorted(Comparator.reverseOrder()).forEach(path -> {
                try {
                    Files.deleteIfExists(path);
                } catch (IOException e) {
                    throw new UncheckedIOException(e);
                }
            });
        } catch (IOException | UncheckedIOException e) {
            sandbox.toFile().deleteOnExit();
        }
    }

    /** @return the parser's messages, as a suffix for an error, or an empty string */
    static String messages(SwaggerParseResult result) {
        return result != null && result.getMessages() != null && !result.getMessages().isEmpty()
                ? ": " + String.join("; ", result.getMessages()) : "";
    }

    /**
     * @return the file {@code reference} names, relative to {@code from}, when it is a regular
     *         file inside {@code base} ({@link ContractFiles#contained}); otherwise {@code null},
     *         with a message in {@code errors}
     */
    static Path contained(Path base, Path from, String reference, String what,
            List<String> errors) {
        if (URI_SCHEME.matcher(reference).matches()) {
            errors.add(what + " '" + reference
                    + "' must be a relative path: contracts are never fetched");
            return null;
        }
        Path resolved;
        try {
            resolved = ContractFiles.contained(base, from, reference, what);
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
            return null;
        }
        if (!Files.isRegularFile(resolved)) {
            errors.add(what + " '" + reference + "' is not a file");
            return null;
        }
        return resolved;
    }

    /** Code points a YAML contract may hold: as many as the bytes the size cap lets in. */
    static final int MAX_YAML_CODE_POINTS = (int) ContractFiles.MAX_CONTRACT_BYTES;

    /**
     * Reads a contract file as JSON when it starts like JSON, since JSON indented with tabs is
     * not YAML, and as YAML otherwise, up to {@link #MAX_YAML_CODE_POINTS} rather than the
     * parser's default of 3 Mi code points.
     */
    static JsonNode readTree(byte[] content) {
        int i = 0;
        if (content.length >= 3 && (content[0] & 0xFF) == 0xEF && (content[1] & 0xFF) == 0xBB
                && (content[2] & 0xFF) == 0xBF) {
            i = 3;
        }
        while (i < content.length && Character.isWhitespace(content[i])) {
            i++;
        }
        if (i < content.length && (content[i] == '{' || content[i] == '[')) {
            return JsonMapper.builder().build().readTree(content);
        }
        YAMLFactory factory = YAMLFactory.builder().loadSettings(LoadSettings.builder()
                .setCodePointLimit(MAX_YAML_CODE_POINTS).build()).build();
        YAMLMapper mapper = YAMLMapper.builder(factory).build();
        rejectAliasesAndTags(mapper, content);
        return mapper.readTree(content);
    }

    /**
     * Refuses a YAML alias: swagger-parser expands aliases with no bound, so nested ones can
     * exhaust the heap, and Ikanos documents do not support them either ({@code YamlAliases}).
     */
    private static void rejectAliasesAndTags(YAMLMapper mapper, byte[] content) {
        try (JsonParser parser = mapper.createParser(content)) {
            while (parser.nextToken() != null) {
                if (!(parser instanceof YAMLParser yaml)) {
                    continue;
                }
                if (yaml.isCurrentAlias()) {
                    throw new IllegalArgumentException("YAML alias '*" + parser.getString()
                            + "' at line " + parser.currentTokenLocation().getLineNr()
                            + " is not supported: repeat the anchored content instead");
                }
                // A tag makes the two YAML readers disagree on a value: '$ref: !!binary ...'
                // is binary to this check and its base64 text, a path, to swagger-parser
                String tag = yaml.getRawTag();
                if (tag != null) {
                    throw new IllegalArgumentException("YAML tag '" + tag + "' at line "
                            + parser.currentTokenLocation().getLineNr()
                            + " is not supported: write the value untagged");
                }
            }
        }
    }

    /**
     * Lets swagger-parser read a YAML contract as large as the size cap: its default limit is
     * 3 Mi code points, in its OpenAPI 3.x parser and in the Swagger 2.0 parser its converter
     * uses. A higher limit set by the operator ({@code -DmaxYamlCodePoints}) stays.
     */
    static void raiseParserYamlLimit() {
        DeserializationUtils.Options v3 = DeserializationUtils.getOptions();
        if (v3.getMaxYamlCodePoints() == null || v3.getMaxYamlCodePoints() < MAX_YAML_CODE_POINTS) {
            v3.setMaxYamlCodePoints(MAX_YAML_CODE_POINTS);
        }
        io.swagger.parser.util.DeserializationUtils.Options v2 =
                io.swagger.parser.util.DeserializationUtils.getOptions();
        if (v2.getMaxYamlCodePoints() == null || v2.getMaxYamlCodePoints() < MAX_YAML_CODE_POINTS) {
            v2.setMaxYamlCodePoints(MAX_YAML_CODE_POINTS);
        }
    }

    /**
     * Checks every external {@code $ref} of the document and of the files it references,
     * before the parser follows any: each must name a file inside {@code base}. A {@code $id}
     * other than a fragment is refused, since OpenAPI 3.1 resolves the {@code $ref}s below it
     * against it, which could name a remote document or a file outside {@code base}. Each file
     * read goes into {@code checked} with its tree, which is all the parser gets to read.
     */
    static boolean checkReferences(Path base, Path root, String where, List<String> errors,
            Map<Path, JsonNode> checked) {
        Set<Path> seen = new HashSet<>();
        Deque<Path> pending = new ArrayDeque<>();
        pending.add(root);
        seen.add(root);
        int before = errors.size();
        while (!pending.isEmpty()) {
            Path file = pending.poll();
            String name = base.relativize(file).toString();
            JsonNode tree;
            try {
                tree = readTree(ContractFiles.read(file, where + " '" + name + "'"));
            } catch (RuntimeException e) {
                errors.add(where + " cannot read '" + name + "': " + e.getMessage());
                return false;
            }
            checked.put(file, tree);
            List<String> refs = new ArrayList<>();
            List<String> ids;
            try {
                ids = keywords(tree, "$id", refs);
            } catch (IllegalArgumentException e) {
                errors.add(where + " '" + name + "': " + e.getMessage());
                return false;
            }
            for (String id : ids) {
                if (!id.startsWith("#")) {
                    errors.add(where + " '" + name + "' has $id '" + id
                            + "', which would change where its $refs resolve: remove it");
                }
            }
            for (String ref : refs) {
                int hash = ref.indexOf('#');
                String target = hash >= 0 ? ref.substring(0, hash) : ref;
                String fragment = hash >= 0 ? ref.substring(hash + 1) : "";
                boolean pointer = fragment.isEmpty() || fragment.startsWith("/");
                if (fragment.indexOf('#') >= 0
                        || !pointer && (!target.isEmpty() || !ANCHOR.matcher(fragment).matches())) {
                    // The OpenAPI 3.0 resolver splits a $ref at its first "#/", not its first
                    // '#': with any other fragment, its file part is not the one checked here
                    errors.add(where + " $ref '" + ref + "' in '" + name
                            + "' has a fragment that is not a JSON pointer"
                            + (target.isEmpty() ? " nor a plain name" : ""));
                    continue;
                }
                if (target.isEmpty()) {
                    continue;
                }
                if (!file.getParent().equals(root.getParent())) {
                    // swagger-parser resolves some references of a file in another directory
                    // against the contract's own directory, and when that path does not exist
                    // its fallback rebuilds one from the text of the $ref, outside of any check
                    errors.add(where + " '" + name + "' references '" + target
                            + "', but only the files in the directory of the contract itself"
                            + " may reference other files");
                    continue;
                }
                if (target.indexOf('%') >= 0 || target.indexOf('?') >= 0) {
                    // The OpenAPI 3.1 resolver reads a $ref as a URI: it decodes %2e%2e and
                    // drops a ?query, so either would load a file other than the literal
                    // path this check keeps inside the directory
                    errors.add(where + " $ref '" + target + "' in '" + name
                            + "' is percent-encoded or has a query: write its path plainly");
                    continue;
                }
                Path next = contained(base, file.getParent(), target, where + " $ref", errors);
                if (next != null && seen.add(next)) {
                    pending.add(next);
                }
            }
        }
        return errors.size() == before;
    }

    /**
     * @return the string values of {@code keyword} anywhere in {@code tree}; the {@code $ref}
     *         values are added to {@code refs}, and so are the discriminator mapping values
     *         that are not bare schema names, which the OpenAPI 3.0 resolver loads as
     *         {@code $ref}s
     */
    private static List<String> keywords(JsonNode tree, String keyword, List<String> refs) {
        List<String> values = new ArrayList<>();
        Deque<JsonNode> nodes = new ArrayDeque<>();
        if (tree != null) {
            nodes.add(tree);
        }
        while (!nodes.isEmpty()) {
            JsonNode node = nodes.poll();
            if (node.isObject()) {
                JsonNode ref = node.get("$ref");
                if (ref != null && ref.isValueNode()) {
                    refs.add(text(ref, "$ref"));
                }
                JsonNode mapping = node.path("discriminator").path("mapping");
                if (mapping.isObject()) {
                    for (JsonNode target : mapping.values()) {
                        String value = target.isValueNode()
                                ? text(target, "discriminator mapping value") : "";
                        if (!value.isEmpty() && !SCHEMA_NAME.matcher(value).matches()) {
                            refs.add(value);
                        }
                    }
                }
                JsonNode value = node.get(keyword);
                if (value != null && value.isValueNode()) {
                    values.add(text(value, keyword));
                }
                node.values().forEach(nodes::add);
            } else if (node.isArray()) {
                node.values().forEach(nodes::add);
            }
        }
        return values;
    }

    /**
     * @return the text of a value the parser reads as a reference; anything else is refused,
     *         since the parser may still turn it into a path this check never saw
     */
    private static String text(JsonNode value, String what) {
        if (!value.isString()) {
            throw new IllegalArgumentException(what + " " + value
                    + " is not a string: write it as one");
        }
        return value.asString();
    }

    /**
     * The declared {@code baseUri}, or the contract's first server with its variables set to
     * their defaults.
     */
    static String baseUri(OasClientSpec oas, OpenAPI openApi, String where, List<String> errors) {
        String declared = oas.getBaseUri();
        if (declared != null && !declared.isBlank()) {
            return stripSlash(declared);
        }
        List<Server> servers = openApi.getServers();
        Server server = servers != null && !servers.isEmpty() ? servers.get(0) : null;
        String url = server != null ? server.getUrl() : null;
        if (url != null && server.getVariables() != null) {
            Matcher matcher = SERVER_VARIABLE.matcher(url);
            StringBuilder resolved = new StringBuilder();
            while (matcher.find()) {
                ServerVariable variable = server.getVariables().get(matcher.group(1));
                String value = variable != null ? variable.getDefault() : null;
                matcher.appendReplacement(resolved,
                        Matcher.quoteReplacement(value != null ? value : matcher.group()));
            }
            matcher.appendTail(resolved);
            url = resolved.toString();
        }
        if (url == null || !OasImportConverter.ABSOLUTE_HTTP_URL.matcher(stripSlash(url))
                .matches()) {
            errors.add(where + " has no baseUri, and the first server of its spec"
                    + (url == null ? " is missing" : ", '" + url + "', is not an absolute"
                            + " http(s) URL")
                    + ": declare baseUri");
            return null;
        }
        return stripSlash(url);
    }

    private static String stripSlash(String url) {
        return url.endsWith("/") ? url.substring(0, url.length() - 1) : url;
    }

    record Located(String path, String method, PathItem pathItem, Operation operation) {
    }

    static Map<String, Located> operationsById(OpenAPI openApi) {
        Map<String, Located> found = new LinkedHashMap<>();
        if (openApi.getPaths() == null) {
            return found;
        }
        for (Map.Entry<String, PathItem> path : openApi.getPaths().entrySet()) {
            PathItem item = path.getValue();
            if (item == null) {
                continue;
            }
            for (Map.Entry<PathItem.HttpMethod, Operation> op
                    : item.readOperationsMap().entrySet()) {
                String id = op.getValue().getOperationId();
                if (id != null) {
                    found.putIfAbsent(id, new Located(path.getKey(), op.getKey().name(), item,
                            op.getValue()));
                }
            }
        }
        return found;
    }

    // ---------------------------------------------------------------------------------------
    // Authentication
    // ---------------------------------------------------------------------------------------

    /** @return the names of the security schemes the operation requires, empty when none */
    static Set<String> securityRequirements(OpenAPI openApi, Operation operation) {
        List<SecurityRequirement> requirements = operation.getSecurity() != null
                ? operation.getSecurity() : openApi.getSecurity();
        Set<String> names = new HashSet<>();
        if (requirements == null) {
            return names;
        }
        for (SecurityRequirement requirement : requirements) {
            if (requirement == null || requirement.isEmpty()) {
                // {} makes security optional
                return new HashSet<>();
            }
            names.addAll(requirement.keySet());
        }
        return names;
    }

    static List<String> authenticationWarnings(OasClientSpec oas, OpenAPI openApi,
            Set<String> required, String where) {
        Map<String, SecurityScheme> schemes = openApi.getComponents() != null
                && openApi.getComponents().getSecuritySchemes() != null
                        ? openApi.getComponents().getSecuritySchemes() : Map.of();
        AuthenticationSpec auth = oas.getAuthentication();
        List<String> warnings = new ArrayList<>();
        if (auth == null) {
            if (!required.isEmpty()) {
                warnings.add(where + " declares no authentication, but its spec requires "
                        + String.join(" or ", required.stream().sorted().toList()));
            }
            return warnings;
        }
        if (schemes.isEmpty() || "awsSigV4".equals(auth.getType())) {
            return warnings;
        }
        for (SecurityScheme scheme : schemes.values()) {
            if (matches(auth, scheme)) {
                return warnings;
            }
        }
        warnings.add(where + " authentication '" + auth.getType()
                + "' matches none of the securitySchemes of its spec: "
                + String.join(", ", schemes.keySet()));
        return warnings;
    }

    static boolean matches(AuthenticationSpec auth, SecurityScheme scheme) {
        if (scheme == null || scheme.getType() == null) {
            return false;
        }
        String type = auth.getType() == null ? "" : auth.getType();
        String httpScheme = scheme.getScheme() == null ? ""
                : scheme.getScheme().toLowerCase(Locale.ROOT);
        return switch (scheme.getType()) {
            case HTTP -> type.equals(httpScheme);
            case APIKEY -> "apikey".equals(type) && auth instanceof ApiKeyAuthenticationSpec key
                    && scheme.getName() != null && scheme.getName().equalsIgnoreCase(key.getKey())
                    && scheme.getIn() != null
                    && scheme.getIn().toString().equalsIgnoreCase(
                            key.getPlacement() == null ? "header" : key.getPlacement());
            // An OAuth2 or OpenID Connect access token is sent as a bearer token
            case OAUTH2, OPENIDCONNECT -> "oauth2".equals(type) || "bearer".equals(type);
            // OpenAPI 3.1's mutualTLS: a client certificate presented during the handshake
            case MUTUALTLS -> "mtls".equals(type);
            default -> false;
        };
    }

    // ---------------------------------------------------------------------------------------
    // One operation
    // ---------------------------------------------------------------------------------------

    /** An input the contract operation offers. */
    static final class ContractInput {
        final String in;
        final String wireName;
        final String type;
        final boolean required;
        final String description;
        final Parameter parameter;
        final Schema<?> schema;
        boolean claimed;

        ContractInput(String in, String wireName, Schema<?> schema, boolean required,
                String description, Parameter parameter) {
            this.in = in;
            this.wireName = wireName;
            this.schema = schema;
            this.type = schema != null ? ikanosType(schema) : null;
            this.required = required;
            this.description = description;
            this.parameter = parameter;
        }
    }

    /** An input of the expanded operation: a contract input under its key. */
    record Bound(String key, ContractInput contract, List<String> bodyPath,
            InputParameterSpec local) {
    }

    /** Header parameters OpenAPI 3.x says to ignore, in lower case. */
    static final Set<String> IGNORED_HEADERS = Set.of("authorization", "accept", "content-type");

    static final class OperationExpander {
        private final OasClientSpec oas;
        private final OpenAPI openApi;
        private final Located located;
        private final OasOperationSpec operation;
        private final String where;
        private final List<String> errors;
        private final List<String> warnings;
        private final int errorsBefore;
        /** Every parameter the document declares, before the expansion leaves any out. */
        private List<Parameter> documentParameters = List.of();
        /** Whether undeclared fields are added to a free-form object body (#1427). */
        private boolean fieldsOnWholeBody;
        /** The inputs the document does not declare, for the warning once the operation loads. */
        private final List<String> undeclaredNamesSent = new ArrayList<>();
        /** Body fields the document marks readOnly: never sent, so never an input. */
        private final Set<String> readOnlyFields = new HashSet<>();
        /** Required wrapping objects whose fields are inputs: sent as {} when none is bound. */
        private final Set<String> keptWrappers = new HashSet<>();

        OperationExpander(OasClientSpec oas, OpenAPI openApi, Located located,
                OasOperationSpec operation, String where, List<String> errors,
                List<String> warnings) {
            this.warnings = warnings;
            this.oas = oas;
            this.openApi = openApi;
            this.located = located;
            this.operation = operation;
            this.where = where;
            this.errors = errors;
            this.errorsBefore = errors.size();
        }

        HttpClientOperationSpec expand() {
            if (!HTTP_METHODS.contains(located.method())) {
                errors.add(where + ": method " + located.method() + " of operationId '"
                        + operation.contractOperationId()
                        + "' is not supported (GET, HEAD, POST, PUT, PATCH and DELETE are)");
                return null;
            }
            List<ContractInput> contract = new ArrayList<>(parameters());
            boolean shaped = operation.getBody() != null;
            int beforeBody = errors.size();
            // A shaped body keeps the document's default body only to know its field names
            BodyShape body = bodyShape(shaped ? null : operation.getContentType());
            if (shaped) {
                // The contract's body is replaced: its problems do not matter, and contentType
                // may name a media type the contract does not offer
                errors.subList(beforeBody, errors.size()).clear();
                io.swagger.v3.oas.models.parameters.RequestBody documented =
                        located.operation().getRequestBody();
                if (documented == null || documented.getContent() == null
                        || documented.getContent().isEmpty()) {
                    warnings.add(where + ": body is set, but the contract operation has no"
                            + " request body");
                }
                String contentType = operation.getContentType();
                if (contentType != null && (body == null
                        || !contentType.equals(body.mediaType()))) {
                    body = new BodyShape(contentType, kind(contentType), false,
                            body != null ? body.inputs() : List.of());
                }
            } else if (body != null) {
                contract.addAll(body.inputs());
            }
            List<Bound> bound = bind(contract, body, shaped);
            if (errors.size() > errorsBefore) {
                return null;
            }
            HttpClientOperationSpec http = build(bound, body, shaped);
            if (http != null && !undeclaredNamesSent.isEmpty() && oas.warnUndeclaredInputs()) {
                warnings.add(where + ": " + String.join(", ", undeclaredNamesSent)
                        + (undeclaredNamesSent.size() == 1 ? " is" : " are")
                        + " not in the contract operation (undeclaredInputs: ignore leaves this"
                        + " out)");
            }
            return http;
        }

        // -- contract inputs ----------------------------------------------------------------

        private List<ContractInput> parameters() {
            Map<String, Parameter> merged = new LinkedHashMap<>();
            for (List<Parameter> level : java.util.Arrays.asList(
                    located.pathItem().getParameters(), located.operation().getParameters())) {
                if (level != null) {
                    for (Parameter parameter : level) {
                        if (parameter != null && (parameter.get$ref() != null
                                || parameter.getName() == null || parameter.getIn() == null)) {
                            // Left as is by the parser when it cannot resolve it
                            errors.add(where + ": a parameter has a $ref that does not resolve"
                                    + (parameter.get$ref() != null
                                            ? ": " + parameter.get$ref() : ""));
                        } else if (parameter != null) {
                            merged.put(parameter.getIn() + ":" + parameter.getName(), parameter);
                        }
                    }
                }
            }
            documentParameters = new ArrayList<>(merged.values());
            List<ContractInput> inputs = new ArrayList<>();
            for (Parameter parameter : merged.values()) {
                if (isIgnoredHeader(parameter) || isSecurityParameter(parameter)
                        || isAdapterParameter(parameter)) {
                    continue;
                }
                String in = parameter.getIn();
                if ("cookie".equals(in)) {
                    // The HTTP adapter sends no cookie input
                    if (Boolean.TRUE.equals(parameter.getRequired())) {
                        errors.add(where + ": cookie parameter '" + parameter.getName()
                                + "' is required, but the HTTP adapter sends no cookie");
                    } else {
                        warnings.add(where + ": optional cookie parameter '"
                                + parameter.getName() + "' is left out: the HTTP adapter"
                                + " sends no cookie");
                    }
                    continue;
                }
                if (unresolved(parameter.getSchema())) {
                    errors.add(where + ": " + in + " parameter '" + parameter.getName()
                            + "' has a schema $ref that does not resolve: "
                            + parameter.getSchema().get$ref());
                    continue;
                }
                String unsupported = unsupportedSerialization(parameter);
                if (unsupported != null) {
                    errors.add(where + ": " + in + " parameter '" + parameter.getName()
                            + "' is " + unsupported + ", which the HTTP adapter cannot send");
                    continue;
                }
                boolean required = "path".equals(in) || Boolean.TRUE.equals(parameter.getRequired());
                inputs.add(new ContractInput(in, parameter.getName(), parameter.getSchema(),
                        required, parameter.getDescription(), parameter));
            }
            return inputs;
        }

        private boolean isSecurityParameter(Parameter parameter) {
            return isSecurityName(parameter.getIn(), parameter.getName());
        }

        /** @return whether an API key of the document's securitySchemes is sent here */
        private boolean isSecurityName(String in, String name) {
            if (openApi.getComponents() == null
                    || openApi.getComponents().getSecuritySchemes() == null) {
                return false;
            }
            for (SecurityScheme scheme : openApi.getComponents().getSecuritySchemes().values()) {
                if (scheme != null && scheme.getType() == SecurityScheme.Type.APIKEY
                        && scheme.getIn() != null && scheme.getName() != null
                        && scheme.getIn().toString().equalsIgnoreCase(in)
                        && scheme.getName().equalsIgnoreCase(name)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * @return whether this is an {@code Authorization}, {@code Accept} or
         *         {@code Content-Type} header parameter, which OpenAPI 3.x says to ignore: they
         *         come from {@code authentication}, the response handling and the request body
         */
        static boolean isIgnoredHeader(Parameter parameter) {
            return "header".equals(parameter.getIn())
                    && IGNORED_HEADERS.contains(parameter.getName().toLowerCase(Locale.ROOT));
        }

        /**
         * @return whether the adapter's own {@code inputParameters} already send this header
         *         or query parameter on every request, so the operation must not ask for it
         *         again. A path parameter the adapter fills stays, for the path, but is not
         *         required ({@link #adapterFillsPath}); a cookie never counts, since the HTTP
         *         adapter sends none.
         */
        boolean isAdapterParameter(Parameter parameter) {
            return ("header".equals(parameter.getIn()) || "query".equals(parameter.getIn()))
                    && adapterSends(parameter.getIn(), parameter.getName());
        }

        /**
         * @return whether the adapter's own {@code inputParameters} hold an {@code in: path}
         *         entry named {@code key} with a fixed {@code value} or a {@code template}: the
         *         engine stores its value under its name, which the path reads as
         *         {@code {{key}}}
         */
        boolean adapterFillsPath(String key) {
            for (InputParameterSpec input : oas.getInputParameters()) {
                if ("path".equalsIgnoreCase(input.getIn()) && key.equals(input.getName())
                        && !(isBlank(input.getValue()) && isBlank(input.getTemplate()))) {
                    return true;
                }
            }
            return false;
        }

        /**
         * @return whether the adapter's own {@code inputParameters} hold an entry in {@code in}
         *         for this wire name with a fixed {@code value} or a {@code template}: an entry
         *         without one sends only what the caller gives
         */
        boolean adapterSends(String in, String name) {
            for (InputParameterSpec input : oas.getInputParameters()) {
                if (isBlank(input.getValue()) && isBlank(input.getTemplate())) {
                    continue;
                }
                String wire = input.getWireName() != null && !input.getWireName().isBlank()
                        ? input.getWireName() : input.getName();
                if (wire == null || !in.equalsIgnoreCase(input.getIn())) {
                    continue;
                }
                if ("header".equals(in) ? wire.equalsIgnoreCase(name) : wire.equals(name)) {
                    return true;
                }
            }
            return false;
        }

        private static boolean isBlank(String value) {
            return value == null || value.isBlank();
        }

        /**
         * @return whether the parser left a {@code $ref} in place, which a fully resolved
         *         document only holds when it does not resolve
         */
        static boolean unresolved(Schema<?> schema) {
            return schema != null && schema.get$ref() != null;
        }

        private static String unsupportedSerialization(Parameter parameter) {
            if (parameter.getContent() != null && !parameter.getContent().isEmpty()) {
                return "content-encoded";
            }
            if (parameter.getStyle() == null) {
                return null;
            }
            String style = parameter.getStyle().toString();
            return switch (parameter.getIn()) {
                case "query" -> "form".equals(style) || "spaceDelimited".equals(style)
                        || "pipeDelimited".equals(style) ? null : "style " + style;
                case "path", "header" -> "simple".equals(style) ? null : "style " + style;
                default -> null;
            };
        }

        record BodyShape(String mediaType, String kind, boolean required,
                List<ContractInput> inputs) {
        }

        /**
         * @param contentType the media type the operation chooses, or {@code null} for the
         *        default: {@code application/json}, or the only one offered
         * @return the request body: its media type, its kind ({@code json}, {@code json-whole},
         *         {@code formUrlEncoded}, {@code multipartForm}, {@code text}, {@code xml},
         *         {@code binary}) and its inputs, or {@code null} for an operation without one
         */
        private BodyShape bodyShape(String contentType) {
            io.swagger.v3.oas.models.parameters.RequestBody requestBody =
                    located.operation().getRequestBody();
            if (requestBody != null && requestBody.get$ref() != null) {
                errors.add(where + ": the request body has a $ref that does not resolve: "
                        + requestBody.get$ref());
                return null;
            }
            if (requestBody == null || requestBody.getContent() == null
                    || requestBody.getContent().isEmpty()) {
                if (contentType != null) {
                    errors.add(where + ": contentType '" + contentType
                            + "' is set, but the operation has no request body");
                }
                return null;
            }
            Map<String, MediaType> content = requestBody.getContent();
            String mediaType = contentType;
            if (mediaType != null) {
                if (!content.containsKey(mediaType)) {
                    errors.add(where + ": contentType '" + mediaType + "' is not one of "
                            + content.keySet());
                    return null;
                }
            } else if (content.containsKey(JSON)) {
                mediaType = JSON;
            } else if (content.size() == 1) {
                mediaType = content.keySet().iterator().next();
            } else {
                errors.add(where + ": the request body has no " + JSON
                        + " media type: choose one of " + content.keySet()
                        + " with contentType");
                return null;
            }
            boolean bodyRequired = Boolean.TRUE.equals(requestBody.getRequired());
            Schema<?> schema = content.get(mediaType) != null
                    ? content.get(mediaType).getSchema() : null;
            if (unresolved(schema)) {
                errors.add(where + ": the request body schema has a $ref that does not"
                        + " resolve: " + schema.get$ref());
                return null;
            }
            String kind = kind(mediaType);
            List<ContractInput> inputs = new ArrayList<>();
            boolean structured = "json".equals(kind) || "formUrlEncoded".equals(kind)
                    || "multipartForm".equals(kind);
            if (structured && schema != null && schema.getProperties() != null
                    && "object".equals(ikanosType(schema))) {
                List<String> required = schema.getRequired() != null ? schema.getRequired()
                        : List.of();
                for (Map.Entry<String, Schema> property : schema.getProperties().entrySet()) {
                    Schema<?> propertySchema = property.getValue();
                    if (unresolved(propertySchema)) {
                        errors.add(where + ": body property '" + property.getKey()
                                + "' has a $ref that does not resolve: "
                                + propertySchema.get$ref());
                        continue;
                    }
                    if (propertySchema != null
                            && Boolean.TRUE.equals(propertySchema.getReadOnly())) {
                        readOnlyFields.add(property.getKey());
                        continue;
                    }
                    inputs.add(new ContractInput(BODY, property.getKey(), propertySchema,
                            bodyRequired && required.contains(property.getKey()),
                            propertySchema != null ? propertySchema.getDescription() : null,
                            null));
                }
            } else {
                if ("json".equals(kind)) {
                    kind = "json-whole";
                } else if (!"text".equals(kind) && !"xml".equals(kind)) {
                    kind = "binary";
                }
                // The whole body is one input: a JSON value, a text, or base64 bytes
                Schema<?> whole = "binary".equals(kind) ? null : schema;
                ContractInput input = new ContractInput(BODY, "", whole, bodyRequired,
                        requestBody.getDescription(), null);
                inputs.add(input);
            }
            return new BodyShape(mediaType, kind, bodyRequired, inputs);
        }

        private static String kind(String mediaType) {
            // Parameters such as charset do not change the kind
            int semicolon = mediaType.indexOf(';');
            String type = (semicolon >= 0 ? mediaType.substring(0, semicolon) : mediaType)
                    .trim().toLowerCase(Locale.ROOT);
            if (type.equals(JSON) || type.endsWith("+json")) {
                return "json";
            } else if (type.equals("application/x-www-form-urlencoded")) {
                return "formUrlEncoded";
            } else if (type.startsWith("multipart/")) {
                return "multipartForm";
            } else if (type.equals("text/plain")) {
                return "text";
            } else if (type.equals("application/xml") || type.equals("text/xml")) {
                return "xml";
            }
            return "binary";
        }

        // -- binding ------------------------------------------------------------------------

        /**
         * @param body the contract's request body, or the one a shaped {@code body} is sent as
         * @param shaped whether the operation's own {@code body} replaces the contract's, whose
         *        fields are then no inputs and may not be named
         */
        private List<Bound> bind(List<ContractInput> contract, BodyShape body, boolean shaped) {
            // Bound in the contract's order, so parameters are sent as the contract lists them
            Map<ContractInput, List<Bound>> local = new java.util.IdentityHashMap<>();
            Set<String> nestedProperties = new HashSet<>();
            // Inputs the contract does not declare, sent after its own (#1427)
            List<Bound> undeclared = new ArrayList<>();
            Set<String> undeclaredNames = new HashSet<>();
            for (InputParameterSpec entry : operation.getInputParameters()) {
                String key = entry.getName();
                String wire = entry.getWireName() != null && !entry.getWireName().isBlank()
                        ? entry.getWireName() : key;
                List<ContractInput> candidates = new ArrayList<>();
                for (ContractInput input : contract) {
                    if (!input.wireName.isEmpty() && sameName(input.in, input.wireName, wire)
                            && (entry.getIn() == null || entry.getIn().equals(input.in))) {
                        candidates.add(input);
                    }
                }
                if (shaped && candidates.isEmpty() && (BODY.equals(entry.getIn())
                        || (entry.getIn() == null && namesBodyField(body, wire)))) {
                    errors.add(where + ": input '" + key + "' writes the request body, which"
                            + " body replaces: its template names the values it sends");
                    continue;
                }
                if (candidates.isEmpty() && body != null && "json".equals(body.kind())
                        && wire.contains(".")
                        && (entry.getIn() == null || BODY.equals(entry.getIn()))) {
                    List<String> path = List.of(wire.split("\\.", -1));
                    ContractInput top = bodyProperty(contract, path.get(0));
                    ContractInput nested = top != null
                            ? nestedProperty(top, wire, path.subList(1, path.size())) : null;
                    String readOnly = top != null ? readOnlyOnPath(top, path) : null;
                    if (readOnly != null) {
                        errors.add(where + ": input '" + key + "' names the body field '"
                                + readOnly + "', which the contract marks readOnly");
                        continue;
                    }
                    if (nested != null) {
                        nestedProperties.add(top.wireName);
                        top.claimed = true;
                        checkType(key, entry, nested);
                        local.computeIfAbsent(top, k -> new ArrayList<>())
                                .add(new Bound(key, nested, path, entry));
                        continue;
                    }
                }
                if (candidates.isEmpty() && body != null && BODY.equals(wire)
                        && body.inputs().size() == 1 && body.inputs().get(0).wireName.isEmpty()
                        && (entry.getIn() == null || BODY.equals(entry.getIn()))) {
                    candidates.add(body.inputs().get(0));
                }
                if (candidates.isEmpty() && entry.getIn() != null) {
                    Bound added = undeclared(entry, key, wire, contract, body, nestedProperties);
                    if (added == null) {
                        continue;
                    }
                    String in = added.contract().in;
                    // A body member written twice is caught when the body is built
                    if (!BODY.equals(in) && !undeclaredNames.add(in + ":"
                            + ("header".equals(in) ? wire.toLowerCase(Locale.ROOT) : wire))) {
                        errors.add(where + ": two inputs name the " + in + " parameter '"
                                + wire + "'");
                        continue;
                    }
                    undeclared.add(added);
                    continue;
                }
                if (candidates.isEmpty()) {
                    String reason = null;
                    boolean reported = false;
                    for (Parameter parameter : documentParameters) {
                        if (reason == null && !reported
                                && sameName(parameter.getIn(), parameter.getName(), wire)) {
                            String left = leftOutReason(parameter);
                            if (left == null && !isIgnoredHeader(parameter)) {
                                // parameters() already said why it is no input
                                reported = true;
                                continue;
                            }
                            reason = "the " + parameter.getIn() + " parameter '"
                                    + parameter.getName() + "', which " + (left != null ? left
                                            : "OpenAPI says to ignore in the document: add in: "
                                                    + parameter.getIn() + " to send it");
                        }
                    }
                    if (reported) {
                        continue;
                    }
                    if (reason == null && readOnlyFields.contains(wire.split("\\.", -1)[0])) {
                        reason = "the body field '" + wire.split("\\.", -1)[0]
                                + "', which the contract marks readOnly";
                    }
                    errors.add(where + ": input '" + key + "' names " + (reason != null ? reason
                            : "'" + wire + "', which the contract operation does not have: add"
                                    + " in to send it anyway"));
                    continue;
                }
                if (candidates.size() > 1) {
                    errors.add(where + ": input '" + key + "' names '" + wire
                            + "', which the contract uses in " + locations(candidates)
                            + ": add in to choose one");
                    continue;
                }
                ContractInput input = candidates.get(0);
                if (input.claimed) {
                    errors.add(where + ": two inputs name the " + input.in + " parameter '"
                            + wire + "'");
                    continue;
                }
                input.claimed = true;
                checkType(key, entry, input);
                local.computeIfAbsent(input, k -> new ArrayList<>())
                        .add(new Bound(key, input, bodyPath(input), entry));
            }
            List<Bound> bound = new ArrayList<>();
            for (ContractInput input : contract) {
                if (local.containsKey(input)) {
                    bound.addAll(local.get(input));
                }
                if (input.claimed || nestedProperties.contains(input.wireName)) {
                    continue;
                }
                String key = input.wireName.isEmpty() ? BODY
                        : OasImportConverter.deriveParameterKey(input.wireName);
                if (key == null) {
                    errors.add(where + ": " + input.in + " parameter '" + input.wireName
                            + "' has no valid input name: declare an entry with a key and"
                            + " wireName");
                    continue;
                }
                bound.add(new Bound(key, input, bodyPath(input), null));
            }
            bound.addAll(undeclared);
            unwrap(bound, body);
            if (fieldsOnWholeBody && local.containsKey(body.inputs().get(0))) {
                errors.add(where + ": input '" + local.get(body.inputs().get(0)).get(0).key()
                        + "' writes the whole request body, but other inputs add fields to it");
            }
            for (Bound b : undeclared) {
                if (!declaredByDocument(b.contract().in, b.contract().wireName)) {
                    undeclaredNamesSent.add(b.contract().in + " '" + b.contract().wireName
                            + "'");
                }
            }
            Map<String, Bound> byKey = new LinkedHashMap<>();
            for (Bound b : bound) {
                Bound previous = byKey.putIfAbsent(b.key(), b);
                if (previous != null) {
                    errors.add(where + ": input '" + b.key() + "' is both the "
                            + describe(previous) + " and the " + describe(b)
                            + ": declare entries with distinct keys, each with wireName and in");
                }
            }
            return bound;
        }

        /**
         * Replaces the input of a JSON body's wrapping object with inputs for its fields
         * (#1511): when the body has a single property, an object with properties, such as
         * Lago's {@code {"invoice": {...}}}, each of its fields is an input, keyed by its contract
         * name, written inside it, as a dotted {@code wireName} is. The wrapper stays one input
         * when an entry selects it by {@code wireName}, or when a field's key is no valid input
         * name or is already the key of another input. Fields that dotted entries bind are left
         * to them, and the other fields are still inputs. A wrapper the contract requires is
         * sent as {@code {}} when the call binds none of its fields.
         *
         * @param bound the inputs of the operation, changed in place
         * @param body the contract's request body, or {@code null}
         */
        @SuppressWarnings("rawtypes")
        void unwrap(List<Bound> bound, BodyShape body) {
            if (body == null || !"json".equals(body.kind()) || body.inputs().size() != 1) {
                return;
            }
            ContractInput top = body.inputs().get(0);
            if (top.schema == null || top.schema.getProperties() == null
                    || top.schema.getProperties().isEmpty()
                    || !"object".equals(ikanosType(top.schema))) {
                return;
            }
            int at = -1;
            Set<String> taken = new HashSet<>();
            Set<String> nestedBound = new HashSet<>();
            for (int i = 0; i < bound.size(); i++) {
                Bound b = bound.get(i);
                List<String> path = b.bodyPath();
                if (b.contract() == top) {
                    if (b.local() != null) {
                        // An entry selects the whole wrapper
                        return;
                    }
                    at = i;
                    continue;
                }
                if (path != null && path.size() > 1 && path.get(0).equals(top.wireName)) {
                    nestedBound.add(path.get(1));
                    at = i;
                }
                taken.add(b.key());
            }
            if (at < 0) {
                return;
            }
            List<Bound> fields = new ArrayList<>();
            for (Map.Entry<String, Schema> property : top.schema.getProperties().entrySet()) {
                String name = property.getKey();
                if (nestedBound.contains(name) || property.getValue() != null
                        && Boolean.TRUE.equals(property.getValue().getReadOnly())) {
                    continue;
                }
                String key = OasImportConverter.deriveParameterKey(name);
                if (key == null || !taken.add(key)) {
                    // Not every field can be an input: the wrapper stays one
                    return;
                }
                ContractInput field = nestedProperty(top, top.wireName + "." + name,
                        List.of(name));
                fields.add(new Bound(key, field, List.of(top.wireName, name), null));
            }
            if (fields.isEmpty()) {
                // Every field is bound already, or none can be sent: nothing changes
                return;
            }
            if (bound.get(at).contract() == top) {
                bound.remove(at);
                bound.addAll(at, fields);
            } else {
                bound.addAll(at + 1, fields);
            }
            if (top.required) {
                keptWrappers.add(top.wireName);
            }
        }

        /**
         * @return whether {@code wire} names a field of the contract's request body, or the
         *         whole body ({@code body}), or a member inside a field ({@code owner.email})
         */
        private static boolean namesBodyField(BodyShape body, String wire) {
            if (body == null) {
                return false;
            }
            String top = wire.split("\\.", -1)[0];
            for (ContractInput input : body.inputs()) {
                if (input.wireName.isEmpty() ? BODY.equals(wire) : input.wireName.equals(top)) {
                    return true;
                }
            }
            return false;
        }

        /**
         * Binds an entry whose {@code wireName} the contract operation does not declare, sent
         * where its {@code in} says, as on a {@code type: http} operation (#1427).
         *
         * @return the bound input, or {@code null} after adding an error
         */
        private Bound undeclared(InputParameterSpec entry, String key, String wire,
                List<ContractInput> contract, BodyShape body, Set<String> nestedProperties) {
            String in = entry.getIn();
            String reserved = reservedReason(in, wire);
            if (reserved != null) {
                errors.add(where + ": input '" + key + "' names the " + in + " parameter '"
                        + wire + "', which " + reserved);
                return null;
            }
            // Checked against every parameter the document declares, the ones the expansion
            // leaves out included (security, ignored headers, adapter-sent, cookie)
            List<String> declaredIn = new ArrayList<>();
            for (Parameter parameter : documentParameters) {
                if (!sameName(parameter.getIn(), parameter.getName(), wire)) {
                    continue;
                }
                if (!parameter.getIn().equals(in)) {
                    declaredIn.add(parameter.getIn());
                    continue;
                }
                String reason = leftOutReason(parameter);
                if (reason != null) {
                    errors.add(where + ": input '" + key + "' names the " + in + " parameter '"
                            + parameter.getName() + "', which " + reason);
                    return null;
                }
                if (!isIgnoredHeader(parameter)) {
                    // Left out for an error parameters() already reported
                    return null;
                }
            }
            for (ContractInput input : contract) {
                if (BODY.equals(input.in) && input.wireName.equals(wire)) {
                    declaredIn.add(BODY);
                }
            }
            if (!declaredIn.isEmpty()) {
                errors.add(where + ": input '" + key + "' names '" + wire + "' in " + in
                        + ", but the contract has it in " + String.join(" and ", declaredIn)
                        + ": an input the contract declares is sent where it says");
                return null;
            }
            if (("query".equals(in) || "header".equals(in)) && adapterSends(in, wire)) {
                errors.add(where + ": input '" + key + "' names the " + in + " parameter '"
                        + wire + "', which the adapter's own inputParameters already send");
                return null;
            }
            switch (in) {
                case "query", "header" -> {
                    ContractInput input = new ContractInput(in, wire, null, entry.isRequired(),
                            null, null);
                    input.claimed = true;
                    return new Bound(key, input, null, entry);
                }
                case "path" -> {
                    if (!located.path().contains("{" + wire + "}")) {
                        errors.add(where + ": input '" + key + "' names '" + wire
                                + "' in path, but the path has no placeholder '{" + wire
                                + "}'");
                        return null;
                    }
                    ContractInput input = new ContractInput(in, wire, null, true, null, null);
                    input.claimed = true;
                    return new Bound(key, input, null, entry);
                }
                case BODY -> {
                    boolean freeForm = isFreeFormObjectBody(body);
                    if (body == null || !("json".equals(body.kind()) || freeForm)) {
                        errors.add(where + ": input '" + key + "' names '" + wire
                                + "' in body, but the contract operation has no JSON object"
                                + " body to add it to");
                        return null;
                    }
                    List<String> path = List.of(wire.split("\\.", -1));
                    if (path.contains("")) {
                        errors.add(where + ": input '" + key + "' names '" + wire
                                + "', which has an empty segment");
                        return null;
                    }
                    if (readOnlyFields.contains(path.get(0))) {
                        errors.add(where + ": input '" + key + "' names the body field '"
                                + path.get(0) + "', which the contract marks readOnly");
                        return null;
                    }
                    if (freeForm) {
                        // Fields of a free-form object body: the whole body is no input then
                        fieldsOnWholeBody = true;
                        nestedProperties.add(body.inputs().get(0).wireName);
                    }
                    ContractInput top = bodyProperty(contract, path.get(0));
                    if (top != null) {
                        String readOnly = readOnlyOnPath(top, path);
                        if (readOnly != null) {
                            errors.add(where + ": input '" + key + "' names the body field '"
                                    + readOnly + "', which the contract marks readOnly");
                            return null;
                        }
                        String scalar = scalarOnPath(top, path);
                        if (scalar != null) {
                            errors.add(where + ": input '" + key + "' names '" + wire
                                    + "' in body, but the contract types '" + scalar
                                    + "' as no object, so nothing can be added below it");
                            return null;
                        }
                        // A member below a declared field: the field is no input of its own
                        nestedProperties.add(top.wireName);
                        top.claimed = true;
                    }
                    ContractInput input = new ContractInput(BODY, wire, null,
                            entry.isRequired(), null, null);
                    input.claimed = true;
                    return new Bound(key, input, path, entry);
                }
                default -> {
                    errors.add(where + ": input '" + key + "' names '" + wire + "' in " + in
                            + ", which an OpenAPI operation input cannot use");
                    return null;
                }
            }
        }

        /**
         * @return whether the document declares this parameter, though the expansion left it
         *         out (an {@code Accept} header an entry sends anyway)
         */
        private boolean declaredByDocument(String in, String wire) {
            for (Parameter parameter : documentParameters) {
                if (parameter.getIn().equals(in)
                        && sameName(in, parameter.getName(), wire)) {
                    return true;
                }
            }
            return false;
        }

        /** @return whether two names name one parameter: header names ignore case */
        static boolean sameName(String in, String a, String b) {
            return "header".equals(in) ? a.equalsIgnoreCase(b) : a.equals(b);
        }

        /**
         * @return why no entry may send this parameter, declared by the document or not: the
         *         {@code Authorization} and {@code Content-Type} headers and the API keys of the
         *         document's {@code securitySchemes}; {@code null} when an entry may
         */
        private String reservedReason(String in, String name) {
            if ("header".equals(in) && "authorization".equalsIgnoreCase(name)) {
                return "authentication sends";
            }
            if ("header".equals(in) && "content-type".equalsIgnoreCase(name)) {
                return "comes from the request body: set contentType instead";
            }
            if (isSecurityName(in, name)) {
                return "is an API key of the document's securitySchemes: authentication sends it";
            }
            return null;
        }

        /**
         * @return why a parameter the document declares is no input of the operation, or
         *         {@code null} when an entry may still send it ({@code Accept}, which OpenAPI
         *         says to ignore in the document, but a capability may set)
         */
        private String leftOutReason(Parameter parameter) {
            if (isSecurityParameter(parameter)) {
                return "is an API key of the document's securitySchemes: authentication sends it";
            }
            if (isIgnoredHeader(parameter) && !"accept".equalsIgnoreCase(parameter.getName())) {
                return "comes from authentication or the request body, as OpenAPI says";
            }
            if (isAdapterParameter(parameter)) {
                return "the adapter's own inputParameters already send";
            }
            if ("cookie".equals(parameter.getIn())) {
                return "is a cookie, which the HTTP adapter does not send";
            }
            return null;
        }

        /**
         * @return whether the request body is a JSON object the document gives no properties
         *         for (no schema, or an object without {@code properties}), so fields may be
         *         added to it
         */
        private static boolean isFreeFormObjectBody(BodyShape body) {
            if (body == null || !"json-whole".equals(body.kind()) || body.inputs().size() != 1) {
                return false;
            }
            Schema<?> schema = body.inputs().get(0).schema;
            String type = schema != null ? ikanosType(schema) : null;
            return schema == null || type == null || "object".equals(type);
        }

        /**
         * @return the dotted name of the first field below {@code top} along {@code path} that
         *         the contract marks {@code readOnly}, or {@code null}
         */
        @SuppressWarnings("rawtypes")
        static String readOnlyOnPath(ContractInput top, List<String> path) {
            Schema<?> current = top.schema;
            for (int i = 1; i < path.size() && current != null; i++) {
                Map<String, Schema> properties = current.getProperties();
                current = properties != null ? properties.get(path.get(i)) : null;
                if (current != null && Boolean.TRUE.equals(current.getReadOnly())) {
                    return String.join(".", path.subList(0, i + 1));
                }
            }
            return null;
        }

        /**
         * @return the dotted name of the first field along {@code path} that the contract
         *         types as something other than an object, with more segments below it, or
         *         {@code null} when every declared field on the way is an object or free-form
         */
        @SuppressWarnings("rawtypes")
        static String scalarOnPath(ContractInput top, List<String> path) {
            Schema<?> current = top.schema;
            for (int i = 1; i < path.size() && current != null; i++) {
                String type = ikanosType(current);
                if (type != null && !"object".equals(type)) {
                    return String.join(".", path.subList(0, i));
                }
                Map<String, Schema> properties = current.getProperties();
                current = properties != null ? properties.get(path.get(i)) : null;
            }
            return null;
        }

        private static ContractInput bodyProperty(List<ContractInput> contract, String name) {
            for (ContractInput input : contract) {
                if (BODY.equals(input.in) && input.wireName.equals(name)) {
                    return input;
                }
            }
            return null;
        }

        /**
         * @return the property a dotted {@code wireName} names inside the JSON body property
         *         {@code top}, with its contract type and description, required when it and
         *         every property above it are; a member of a free-form object is untyped and
         *         optional; {@code null} when the contract has no such property
         */
        @SuppressWarnings("rawtypes")
        static ContractInput nestedProperty(ContractInput top, String wire, List<String> path) {
            Schema<?> current = top.schema;
            boolean required = top.required;
            for (String segment : path) {
                if (segment.isEmpty()) {
                    return null;
                }
                if (current == null) {
                    // Below a free-form object: any member, untyped
                    required = false;
                    continue;
                }
                String type = ikanosType(current);
                if (current.getProperties() == null) {
                    if (type != null && !"object".equals(type)) {
                        return null;
                    }
                    current = null;
                    required = false;
                    continue;
                }
                Map<String, Schema> properties = current.getProperties();
                required = required && current.getRequired() != null
                        && current.getRequired().contains(segment);
                current = properties.get(segment);
                if (current == null) {
                    return null;
                }
            }
            return new ContractInput(BODY, wire, current, required,
                    current != null ? current.getDescription() : null, null);
        }

        private static List<String> bodyPath(ContractInput input) {
            if (!BODY.equals(input.in)) {
                return null;
            }
            return input.wireName.isEmpty() ? List.of() : List.of(input.wireName);
        }

        private static String locations(List<ContractInput> candidates) {
            List<String> in = new ArrayList<>();
            for (ContractInput candidate : candidates) {
                in.add(candidate.in);
            }
            return String.join(" and ", in);
        }

        private static String describe(Bound bound) {
            ContractInput input = bound.contract();
            return input.wireName.isEmpty() ? "request body"
                    : input.in + " parameter '" + input.wireName + "'";
        }

        private void checkType(String key, InputParameterSpec local, ContractInput input) {
            String declared = local.getType();
            if (declared == null || input.type == null || declared.equals(input.type)
                    || ("integer".equals(declared) && "number".equals(input.type))) {
                return;
            }
            errors.add(where + ": input '" + key + "' declares type " + declared
                    + ", but the contract's " + input.in + " parameter '" + input.wireName
                    + "' is " + input.type + ": a type can only be narrowed");
        }

        // -- building -----------------------------------------------------------------------

        private HttpClientOperationSpec build(List<Bound> bound, BodyShape body,
                boolean shaped) {
            HttpClientOperationSpec http = new HttpClientOperationSpec();
            http.setName(operation.getName());
            http.setMethod(located.method());
            http.setTitle(operation.getTitle());
            http.getTags().addAll(operation.getTags());
            http.setDescription(description(operation.getDescription(),
                    located.operation().getDescription() != null
                            ? located.operation().getDescription()
                            : located.operation().getSummary()));
            http.setOutputParameters(operation.getOutputParameters());

            Map<String, String> pathKeys = new LinkedHashMap<>();
            Map<String, InputParameterSpec> httpInputs = new LinkedHashMap<>();
            List<InputParameterSpec> typed = new ArrayList<>();
            Map<String, Object> jsonData = new LinkedHashMap<>();
            List<Object> parts = new ArrayList<>();
            Object wholeBody = null;

            for (Bound b : bound) {
                ContractInput input = b.contract();
                InputParameterSpec local = b.local();
                String fixed = local != null ? local.getValue() : null;
                String placeholder = "{{" + b.key() + "}}";
                if (fixed == null) {
                    typed.add(typedInput(b));
                }
                switch (input.in) {
                    case "path" -> {
                        pathKeys.put(input.wireName, b.key());
                        if (fixed != null) {
                            InputParameterSpec spec = new InputParameterSpec();
                            spec.setName(b.key());
                            spec.setIn("path");
                            spec.setValue(fixed);
                            httpInputs.put("path:" + b.key(), spec);
                        }
                    }
                    case "query", "header", "cookie" -> {
                        InputParameterSpec spec = new InputParameterSpec();
                        spec.setName(b.key());
                        spec.setIn(input.in);
                        if (!input.wireName.equals(b.key())) {
                            spec.setWireName(input.wireName);
                        }
                        if (fixed != null) {
                            spec.setValue(fixed);
                        }
                        spec.setRequired(input.required);
                        Parameter parameter = input.parameter;
                        if ("query".equals(input.in) && parameter != null) {
                            if (parameter.getStyle() != null) {
                                spec.setStyle(parameter.getStyle().toString());
                            }
                            if (parameter.getExplode() != null) {
                                spec.setExplode(parameter.getExplode());
                            }
                        }
                        httpInputs.put(input.in + ":" + b.key(), spec);
                    }
                    default -> {
                        List<String> path = b.bodyPath();
                        boolean json = "json".equals(body.kind())
                                || "json-whole".equals(body.kind());
                        Object value = fixed == null ? placeholder
                                : json ? typedValue(fixed, input.type != null ? input.type
                                        : local != null ? local.getType() : null) : fixed;
                        if (path.isEmpty()) {
                            wholeBody = value;
                        } else if ("multipartForm".equals(body.kind())) {
                            Map<String, Object> part = new LinkedHashMap<>();
                            part.put("name", path.get(0));
                            part.put("value", value);
                            if (input.schema != null && "binary".equals(input.schema.getFormat())) {
                                part.put("filename", path.get(0));
                                part.put("contentType", "application/octet-stream");
                                part.put("encoding", "base64");
                            }
                            parts.add(part);
                        } else {
                            put(jsonData, json ? escaped(path) : path, value);
                        }
                    }
                }
            }

            for (String wrapper : keptWrappers) {
                // Sent as {} when the call binds none of its fields (#1511)
                Object node = jsonData.computeIfAbsent(escaped(wrapper),
                        k -> new LinkedHashMap<>());
                if (node instanceof Map<?, ?> map) {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> members = (Map<String, Object>) map;
                    members.put(KEEP, Boolean.TRUE);
                }
            }

            HttpClientResourceSpec resource = new HttpClientResourceSpec(
                    path(located.path(), pathKeys), operation.getName(), null);
            http.setParentResource(resource);
            if (shaped) {
                http.setBody(operation.getBody());
            } else if (body != null) {
                // Fields added to a free-form object body make it an object of fields
                BodyShape sent = fieldsOnWholeBody
                        ? new BodyShape(body.mediaType(), "json", body.required(), body.inputs())
                        : body;
                http.setBody(body(sent, jsonData, parts, wholeBody));
            }
            String contentType = contentTypeHeader(body, shaped);
            for (InputParameterSpec spec : contentType != null ? httpInputs.values()
                    : List.<InputParameterSpec>of()) {
                if ("Content-Type".equalsIgnoreCase(spec.getName())) {
                    errors.add(where + ": input '" + spec.getName() + "' has the name of the"
                            + " Content-Type header the body is sent with: give it another key");
                }
            }
            if (contentType != null) {
                InputParameterSpec header = new InputParameterSpec();
                header.setName("Content-Type");
                header.setIn("header");
                header.setValue(contentType);
                httpInputs.put("header:Content-Type", header);
            }
            // Keyed by name, as a declared map is: the keys of the bound inputs are unique
            Map<String, InputParameterSpec> inputs = new LinkedHashMap<>();
            httpInputs.values().forEach(spec -> inputs.putIfAbsent(spec.getName(), spec));
            http.setInputParameters(inputs);
            http.setContractInputs(typed);
            return errors.size() > errorsBefore ? null : http;
        }

        /**
         * @return the media type to send as a {@code Content-Type} header, or {@code null} when
         *         the HTTP adapter's own one for the body is right: a JSON body is sent as
         *         {@code application/json}, an XML one as {@code application/xml}, and form,
         *         multipart and binary bodies set their own. A shaped body is sent with the
         *         document's media type, or {@code contentType}, whatever its form.
         */
        private String contentTypeHeader(BodyShape body, boolean shaped) {
            if (body == null) {
                return null;
            }
            String kind = shaped ? shapedKind(operation.getBody()) : body.kind();
            if (kind == null || "formUrlEncoded".equals(kind) || "multipartForm".equals(kind)
                    || "binary".equals(kind)) {
                return null;
            }
            String mediaType = body.mediaType();
            boolean json = "json".equals(kind) || "json-whole".equals(kind);
            if ((json && mediaType.equalsIgnoreCase(JSON))
                    || ("xml".equals(kind) && "application/xml".equalsIgnoreCase(mediaType))) {
                return null;
            }
            return mediaType;
        }

        /**
         * @return the kind of a shaped body ({@code json}, {@code text}, ...): its {@code type},
         *         or {@code json} for a raw string, which the HTTP adapter sends as a JSON
         *         template
         */
        private static String shapedKind(Object body) {
            if (body instanceof String) {
                return "json";
            }
            return body instanceof Map<?, ?> map && map.get("type") instanceof String type
                    ? type : null;
        }

        /**
         * @return a fixed JSON body value with the contract property's type, so {@code "5"} is
         *         sent as the number {@code 5} for an {@code integer}; a template or a value that
         *         does not parse stays a string
         */
        static Object typedValue(String fixed, String type) {
            if (fixed.contains("{{") || type == null) {
                return fixed;
            }
            try {
                return switch (type) {
                    case "integer" -> new java.math.BigInteger(fixed.trim());
                    case "number" -> new java.math.BigDecimal(fixed.trim());
                    case "boolean" -> "true".equals(fixed.trim()) ? Boolean.TRUE
                            : "false".equals(fixed.trim()) ? Boolean.FALSE : fixed;
                    default -> fixed;
                };
            } catch (NumberFormatException e) {
                return fixed;
            }
        }

        private InputParameterSpec typedInput(Bound b) {
            ContractInput input = b.contract();
            InputParameterSpec local = b.local();
            InputParameterSpec typed = new InputParameterSpec();
            typed.setName(b.key());
            typed.setIn(input.in);
            String type = local != null && local.getType() != null ? local.getType()
                    : input.type;
            if (type != null) {
                typed.setType(type);
            }
            JsonNode defaultValue = local != null ? local.getDefaultValue() : null;
            if (defaultValue != null) {
                typed.setDefaultValue(defaultValue);
            }
            boolean required = defaultValue == null && (input.required
                    || (local != null && local.isRequired()))
                    && !("path".equals(input.in) && adapterFillsPath(b.key()));
            typed.setRequired(required);
            typed.setDescription(description(local != null ? local.getDescription() : null,
                    input.description));
            if (local != null && !local.getEnumeration().isEmpty()) {
                typed.getEnumeration().addAll(local.getEnumeration());
            } else if (input.schema != null && input.schema.getEnum() != null) {
                for (Object value : input.schema.getEnum()) {
                    if (value != null) {
                        typed.getEnumeration().add(value.toString());
                    }
                }
            }
            return typed;
        }

        private String description(String local, String contract) {
            if (local != null && !local.isBlank()) {
                return local;
            }
            return oas.contractDescriptions() ? contract : null;
        }

        private String path(String contractPath, Map<String, String> keys) {
            Matcher matcher = PATH_VARIABLE.matcher(contractPath);
            StringBuilder path = new StringBuilder();
            while (matcher.find()) {
                String key = keys.get(matcher.group(1));
                if (key == null) {
                    errors.add(where + ": path variable '{" + matcher.group(1)
                            + "}' has no path parameter in the contract");
                    key = matcher.group(1);
                }
                matcher.appendReplacement(path, Matcher.quoteReplacement("{{" + key + "}}"));
            }
            matcher.appendTail(path);
            return path.toString();
        }

        /**
         * @return {@code path} with each field named like a body marker, or written with the
         *         {@code $$} escape, escaped once more, so the request sends it under its own name
         */
        private static List<String> escaped(List<String> path) {
            List<String> keys = new ArrayList<>(path.size());
            for (String key : path) {
                keys.add(escaped(key));
            }
            return keys;
        }

        /** @return the key structured JSON body data sends as {@code name} */
        private static String escaped(String name) {
            return BODY_MARKERS.contains(name) || name.startsWith("$$") ? "$" + name : name;
        }

        @SuppressWarnings("unchecked")
        private void put(Map<String, Object> data, List<String> path, Object value) {
            Map<String, Object> node = data;
            for (int i = 0; i < path.size() - 1; i++) {
                Object child = node.get(path.get(i));
                if (child == null) {
                    Map<String, Object> created = new LinkedHashMap<>();
                    node.put(path.get(i), created);
                    node = created;
                } else if (child instanceof Map<?, ?> map) {
                    node = (Map<String, Object>) map;
                } else {
                    errors.add(where + ": two inputs write the body member '"
                            + String.join(".", path) + "'");
                    return;
                }
            }
            if (node.putIfAbsent(path.get(path.size() - 1), value) != null) {
                errors.add(where + ": two inputs write the body member '"
                        + String.join(".", path) + "'");
            }
        }

        private static Object body(BodyShape body, Map<String, Object> jsonData,
                List<Object> parts, Object wholeBody) {
            Map<String, Object> spec = new LinkedHashMap<>();
            switch (body.kind()) {
                case "json" -> {
                    spec.put("type", "json");
                    spec.put("data", jsonData);
                }
                case "json-whole" -> {
                    spec.put("type", "json");
                    spec.put("data", wholeBody);
                }
                case "formUrlEncoded" -> {
                    spec.put("type", "formUrlEncoded");
                    spec.put("data", jsonData);
                }
                case "multipartForm" -> {
                    spec.put("type", "multipartForm");
                    spec.put("data", parts);
                }
                case "text", "xml" -> {
                    spec.put("type", body.kind());
                    spec.put("data", wholeBody);
                }
                default -> {
                    spec.put("type", "binary");
                    spec.put("data", wholeBody);
                    spec.put("contentType", body.mediaType());
                }
            }
            return spec;
        }
    }

    /**
     * @return the Ikanos type of an OpenAPI schema ({@code integer} kept, unlike
     *         {@link OasImportConverter#mapSchemaType}), or {@code null} when it has none
     */
    static String ikanosType(Schema<?> schema) {
        String type = OasImportConverter.resolveSchemaType(schema);
        if (type == null) {
            return null;
        }
        return switch (type) {
            case "integer", "number", "boolean", "array", "object", "string" -> type;
            default -> null;
        };
    }
}
