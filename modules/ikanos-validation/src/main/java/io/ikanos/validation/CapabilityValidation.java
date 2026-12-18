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

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.ServerSpecDeserializer;
import io.ikanos.spec.exposes.mcp.McpMetaSpec;
import io.ikanos.spec.openapi.OasClientExpander;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.OperationStepMapDeserializer;
import io.ikanos.spec.util.RemovedDisplayKeyHandler;
import io.ikanos.spec.util.YamlAliases;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * Validates a capability document as the engine loads it, without the engine (#1280): the JSON
 * Schema of {@code ikanos-spec}, then every load-time check the engine applies, with the same
 * reasons. {@code ikanos validate} prints this report.
 *
 * <p>Tools are meant to reach these checks through the Ikanos ruleset, whose Java functions call
 * this module (naftiko/polychro#247), so {@code polychro lint}, an editor and the Naftiko CLI get
 * them as they get the other rules. Until those functions exist, the Naftiko CLI calls this API
 * directly: an interim path, removed once they do. Don't build a new tool on it.
 *
 * <pre>{@code
 * Path file = Path.of("capability.yml").toAbsolutePath();
 * CapabilityValidation.Report report =
 *         CapabilityValidation.validate(CapabilityValidation.read(file), file.getParent());
 * report.errors().forEach(problem -> System.err.println(problem.message()));
 * }</pre>
 */
public final class CapabilityValidation {

    /** Reported for each {@code steps} in the form used before steps became a list (#1166). */
    public static final String EARLIER_STEPS_MESSAGE = "'steps' is a list of steps, each with a"
            + " 'name', and a call step names what it calls with 'what:', not 'call:'. "
            + OperationStepMapDeserializer.MIGRATE_HINT;

    /**
     * One reason a document is refused.
     *
     * @param message the reason, as {@code ikanos validate} prints it
     * @param path where it is, such as {@code $.capability.exposes[0]}, or {@code null} when the
     *        reason names it
     */
    public record Problem(String message, String path) {
    }

    /**
     * What a validation found.
     *
     * @param errors the reasons the document is refused, in the order {@code ikanos validate}
     *        prints them; empty when it is valid
     * @param warnings what does not refuse the document but should be looked at
     */
    public record Report(List<Problem> errors, List<String> warnings) {

        public Report {
            errors = List.copyOf(errors);
            warnings = List.copyOf(warnings);
        }

        /** @return {@code true} when the document has no error */
        public boolean isValid() {
            return errors.isEmpty();
        }
    }

    private CapabilityValidation() {
    }

    /**
     * Reads a capability document as {@code ikanos validate} does: YAML only, with aliases
     * refused.
     *
     * @param file a {@code .yml} or {@code .yaml} file
     * @return the document
     * @throws IOException when the file cannot be read
     * @throws IllegalArgumentException when the file is not YAML or uses an alias
     */
    public static JsonNode read(Path file) throws IOException {
        String fileName = file.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
        if (!fileName.endsWith(".yaml") && !fileName.endsWith(".yml")) {
            throw new IllegalArgumentException(
                    "Unsupported file format. Only .yaml and .yml are supported.");
        }
        return IkanosMappers.yaml().readTree(YamlAliases.reject(Files.readAllBytes(file)));
    }

    /**
     * Validates a document against the JSON Schema this version of {@code ikanos-spec} ships.
     *
     * @param document the document, as read
     * @param directory the capability file's folder, where a consumed OpenAPI adapter's local
     *        document is read (#1417)
     * @return what the validation found
     */
    public static Report validate(JsonNode document, Path directory) {
        try (InputStream schema = CapabilityValidation.class.getClassLoader()
                .getResourceAsStream("schemas/ikanos-schema.json")) {
            return validate(document, IkanosMappers.json().readTree(schema), directory);
        } catch (IOException e) {
            throw new IllegalStateException("The schema of ikanos-spec cannot be read", e);
        }
    }

    /**
     * Validates a document against {@code schemaNode}, then with every load-time check of the
     * engine once the document matches it.
     *
     * @param dataNode the document, as read
     * @param schemaNode the JSON Schema
     * @param directory the capability file's folder, where a consumed OpenAPI adapter's local
     *        document is read (#1417)
     * @return what the validation found
     */
    public static Report validate(JsonNode dataNode, JsonNode schemaNode, Path directory) {
        // Create JSON Schema validator. Read version from $schema of file.
        SchemaRegistry factory;
        JsonNode schemaField = schemaNode.get("$schema");
        if (schemaField != null && schemaField.asString().contains("2020-12")) {
            factory = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2020_12);
        } else if (schemaField != null && schemaField.asString().contains("2019-09")) {
            factory = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_2019_09);
        } else {
            factory = IkanosMetaSchemaFactory.getInstance(SpecificationVersion.DRAFT_7);
        }
        Schema schema = factory.getSchema(schemaNode);
        
        // Validate. Adapters of a removed type are reported with their migration message
        // instead of the schema's mismatch against every remaining adapter type. Root
        // sections of a capability document are reported with where to move them, and the
        // rest of the document is validated without them, for the same reason (#955).
        // Steps written before they became a list are reported with the migrate hint, and the
        // rest of the document is validated as 'ikanos migrate' would rewrite it (#1166).
        List<String> rootSections = misplacedRootSections(dataNode);
        List<String> removedAdapters = removedSkillAdapters(dataNode);
        List<String> earlierSteps = StepsMigrator.findEarlierForms(dataNode);
        // A ui block left outside meta (#1290) is reported with its migration message too
        List<String> movedUi = movedUiBlocks(dataNode);
        JsonNode toValidate = withoutSections(dataNode, rootSections);
        if (!movedUi.isEmpty()) {
            toValidate = withoutMovedUi(toValidate);
        }
        if (!earlierSteps.isEmpty()) {
            toValidate = toValidate.deepCopy();
            StepsMigrator.migrateNode(toValidate);
        }
        // A leftover `display` key is reported with the rename message, and removed from
        // the validated document, because the schema reports it as a generic mismatch
        // that says nothing about `title` (#1164).
        List<String> removedDisplayKeys = List.of();
        if (!schema.validate(toValidate).isEmpty()) {
            removedDisplayKeys = collectRemovedDisplayKeys(toValidate, schemaNode);
            toValidate = withoutDisplayKeys(toValidate, removedDisplayKeys);
        }
        List<com.networknt.schema.Error> errors = schema.validate(toValidate).stream()
                .filter(error -> !isWithin(error.getInstanceLocation().toString(),
                        removedAdapters))
                .toList();

        // Compile consumed templates the way the engine renders them (#849), only once the
        // document matches the schema, so the spec can be read.
        boolean schemaValid =
                errors.isEmpty() && removedAdapters.isEmpty() && rootSections.isEmpty()
                        && removedDisplayKeys.isEmpty() && earlierSteps.isEmpty()
                        && movedUi.isEmpty();
        // Elicit steps the engine refuses at load (#1151), which reading the document into
        // the spec would report as a read error: a mode without its shape, a URL whose
        // scheme or host is a value.
        List<String> elicitErrors = schemaValid
                ? OperationStepElicitSpec.findErrors(dataNode) : List.of();
        IkanosSpec spec = schemaValid && elicitErrors.isEmpty()
                ? IkanosMappers.lenientYaml().treeToValue(dataNode, IkanosSpec.class)
                : null;
        // A consumed OpenAPI adapter is checked against its local document and expanded
        // into the HTTP adapter it describes, as at load (#1417), so every check below
        // reads the expanded operations
        OasClientExpander.Result oas = spec != null
                ? OasClientExpander.expandAll(spec, directory)
                : new OasClientExpander.Result(List.of(), List.of());
        List<String> templateErrors = spec != null
                ? ConsumedTemplateValidator.findErrors(spec) : List.of();
        List<String> queryParameterErrors = spec != null
                ? ConsumedQueryParameterValidator.findErrors(spec) : List.of();
        // Headers the engine can never send (#1001), same condition
        List<String> headerErrors = new ArrayList<>();
        if (spec != null) {
            headerErrors.addAll(ForwardTrustedHeadersValidator.findErrors(spec));
            headerErrors.addAll(ConsumedHeaderValidator.findErrors(spec));
        }
        // The trustedResponseHeaders lists the engine refuses at load time (#1002)
        List<String> forwardErrors = spec != null
                ? TrustedResponseHeaders.findErrors(spec) : List.of();

        // Expand the shared definitions the way the engine does at load time (#910), on the
        // document's own MCP adapters and aggregates: imported ones are checked on load.
        DefinitionsExpander.Result definitions = spec != null
                ? DefinitionsExpander.expandAll(spec)
                : new DefinitionsExpander.Result(List.of(), List.of());

        // An MCP tool without call, steps, ref or mock outputs calls the consumed operation
        // named like the tool: exactly one consumed namespace must have it (#988). Checked on
        // the expanded tools, in the engine's order.
        List<String> inferredCallErrors = spec != null && definitions.errors().isEmpty()
                ? InferredToolCallResolver.findErrors(spec) : List.of();

        // Check MCP tool input defaults against their type and enum (#979), which the
        // schema cannot express, on the expanded inputs. A default on a required input is a
        // warning only.
        List<String> defaultErrors =
                spec != null ? InputDefaults.findErrors(spec) : List.of();
        // Output mappings that do not compile, and misplaced input placeholders (#1104), on
        // the expanded outputs
        List<String> outputMappingErrors = spec != null && definitions.errors().isEmpty()
                ? OutputMappingValidator.findErrors(spec) : List.of();
        // An authorization the engine would refuse at load: on an adapter without oauth2,
        // on stdio, empty, or naming a scope authentication.scopes does not list (#999).
        List<String> authorizationErrors =
                spec != null ? AuthorizationRules.findErrors(spec) : List.of();
        // Their examples too, read as the tool's inputSchema advertises them
        List<String> exampleErrors =
                spec != null ? InputDefaults.findExampleErrors(spec) : List.of();
        // Step guards (onlyIf) that do not parse as CEL, which the engine refuses at load
        List<String> guardErrors =
                spec != null ? StepGuardValidator.findErrors(spec) : List.of();
        List<String> warnings = new ArrayList<>(definitions.warnings());
        warnings.addAll(oas.warnings());
        // A body $onlyIf that matches more than one input of its caller (#1132)
        List<String> bodyConditionErrors = new ArrayList<>();
        if (spec != null) {
            warnings.addAll(InputDefaults.findWarnings(spec));
            // authentication.scopes no longer required on every call (#999)
            warnings.addAll(AuthorizationRules.findWarnings(spec));
            // A resource no token can be bound to, for MCP authorization clients (#1153)
            warnings.addAll(McpResourceIdentifier.findWarnings(spec));
            // State that callers without a credential share as one guest (#1291)
            warnings.addAll(GuestSharedState.findWarnings(spec));
            // A body $onlyIf that names no input of its caller (#1132), on the expanded inputs
            if (definitions.errors().isEmpty()) {
                // As at load: a tool with no call reaches the operation it is named after
                if (inferredCallErrors.isEmpty()) {
                    try {
                        InferredToolCallResolver.resolve(spec);
                    } catch (IllegalArgumentException e) {
                        // An operation in an import is not visible here; such a tool is
                        // checked when the capability loads
                    }
                }
                warnings.addAll(BodyConditionValidator.findWarnings(spec));
                bodyConditionErrors.addAll(BodyConditionValidator.findErrors(spec));
                warnings.addAll(OutputMappingValidator.findWarnings(spec));
            }
            warnings.addAll(StepGuardValidator.findWarnings(spec));
        }

        List<Problem> problems = new ArrayList<>();
        for (String section : rootSections) {
            problems.add(new Problem(RootSectionsValidator.message(section), "$." + section));
        }
        for (String path : earlierSteps) {
            problems.add(new Problem(EARLIER_STEPS_MESSAGE, path));
        }
        for (String path : removedAdapters) {
            problems.add(new Problem(ServerSpecDeserializer.SKILL_ADAPTER_REMOVED, path));
        }
        for (String path : removedDisplayKeys) {
            problems.add(new Problem(RemovedDisplayKeyHandler.MESSAGE, path));
        }
        for (String path : movedUi) {
            problems.add(new Problem(McpMetaSpec.UI_MOVED, path));
        }
        for (com.networknt.schema.Error error : errors) {
            problems.add(new Problem(error.getMessage(), error.getInstanceLocation().toString()));
        }
        add(problems, "", elicitErrors);
        add(problems, "", oas.errors());
        add(problems, "Invalid consumed template: ", templateErrors);
        add(problems, "Invalid consumed query parameter: ", queryParameterErrors);
        add(problems, "Invalid header: ", headerErrors);
        add(problems, "", forwardErrors);
        add(problems, "Invalid definitions: ", definitions.errors());
        add(problems, "", inferredCallErrors);
        add(problems, "Invalid output mapping: ", outputMappingErrors);
        add(problems, "Invalid step guard: ", guardErrors);
        add(problems, "Invalid input default: ", defaultErrors);
        add(problems, "Invalid authorization: ", authorizationErrors);
        add(problems, "Invalid input example: ", exampleErrors);
        add(problems, "Invalid body $onlyIf: ", bodyConditionErrors);
        return new Report(problems, warnings);
    }

    private static void add(List<Problem> problems, String prefix, List<String> messages) {
        for (String message : messages) {
            problems.add(new Problem(prefix + message, null));
        }
    }

    /**
     * Root sections declared next to {@code capability}: a capability document keeps them under
     * {@code capability} (#955). A standalone file has no {@code capability} key, so its root
     * section is never reported.
     */
    public static List<String> misplacedRootSections(JsonNode dataNode) {
        if (!dataNode.has("capability")) {
            return List.of();
        }
        return RootSectionsValidator.SECTIONS.stream().filter(dataNode::has).toList();
    }

    private static JsonNode withoutSections(JsonNode dataNode, List<String> sections) {
        if (sections.isEmpty() || !(dataNode instanceof ObjectNode object)) {
            return dataNode;
        }
        ObjectNode copy = object.deepCopy();
        sections.forEach(copy::remove);
        return copy;
    }

    /**
     * Paths of the exposed adapters that still declare the removed {@code skill} type, both in a
     * capability and at the root of a standalone exposes file (#898).
     */
    public static List<String> removedSkillAdapters(JsonNode dataNode) {
        List<String> paths = new ArrayList<>();
        collectRemovedSkillAdapters(dataNode.path("capability").path("exposes"),
                "$.capability.exposes", paths);
        // Root exposes next to capability is reported as a misplaced root section instead.
        if (!dataNode.has("capability")) {
            collectRemovedSkillAdapters(dataNode.path("exposes"), "$.exposes", paths);
        }
        return paths;
    }

    private static void collectRemovedSkillAdapters(JsonNode exposes, String basePath,
            List<String> paths) {
        if (!exposes.isArray()) {
            return;
        }
        for (int i = 0; i < exposes.size(); i++) {
            JsonNode entry = exposes.get(i);
            if (!entry.has("from") && ServerSpecDeserializer.REMOVED_SKILL_TYPE
                    .equals(entry.path("type").asString(null))) {
                paths.add(basePath + "[" + i + "]");
            }
        }
    }

    /**
     * Paths of the {@code display} keys left on the spec elements that used to declare one, the
     * keys a load refuses with {@link RemovedDisplayKeyHandler#MESSAGE}. The document is walked
     * along {@code schema}: a {@code display} key is reported only on an object whose schema
     * declares {@code title} (and no {@code display}), so a {@code display} key in user data,
     * such as a {@code mappings} entry, a skill's {@code metadata}, a form body's {@code data}
     * or a property of an output schema, is left alone, whatever key it sits under.
     *
     * @param document the document, as read
     * @param schema the JSON Schema it is validated against
     * @return the paths, such as {@code $.capability.exposes[0].tools.hello.display}
     */
    public static List<String> collectRemovedDisplayKeys(JsonNode document, JsonNode schema) {
        Set<String> paths = new LinkedHashSet<>();
        walkForDisplayKeys(document, schema, schema, "$", paths);
        return List.copyOf(paths);
    }

    private static void walkForDisplayKeys(JsonNode node, JsonNode subschema, JsonNode root,
            String path, Set<String> paths) {
        if (!node.isObject() && !node.isArray()) {
            return;
        }
        List<JsonNode> schemas = new ArrayList<>();
        expandSchema(subschema, node, root, schemas, 0);
        if (node.isObject()) {
            if (node.has("display") && schemas.stream().anyMatch(s -> declares(s, "title"))
                    && schemas.stream().noneMatch(s -> declares(s, "display"))) {
                paths.add(path + ".display");
            }
            for (String name : node.propertyNames()) {
                Set<JsonNode> children = java.util.Collections.newSetFromMap(
                        new java.util.IdentityHashMap<>());
                for (JsonNode schema : schemas) {
                    JsonNode child = propertySchema(schema, name);
                    if (child != null) {
                        children.add(child);
                    }
                }
                for (JsonNode child : children) {
                    walkForDisplayKeys(node.get(name), child, root, path + "." + name, paths);
                }
            }
        } else {
            Set<JsonNode> items = java.util.Collections.newSetFromMap(
                    new java.util.IdentityHashMap<>());
            for (JsonNode schema : schemas) {
                if (schema.path("items").isObject()) {
                    items.add(schema.get("items"));
                }
            }
            for (JsonNode item : items) {
                for (int i = 0; i < node.size(); i++) {
                    walkForDisplayKeys(node.get(i), item, root, path + "[" + i + "]", paths);
                }
            }
        }
    }

    /**
     * Adds to {@code out} the schemas {@code schema} applies to {@code node}: itself, with its
     * {@code $ref} resolved, and the {@code allOf}, {@code then}, {@code else} and
     * {@code dependentSchemas} members, and the {@code oneOf} and {@code anyOf} branches that
     * can match it (a branch whose {@code type} property is a constant must match the node's
     * {@code type}).
     */
    private static void expandSchema(JsonNode schema, JsonNode node, JsonNode root,
            List<JsonNode> out, int depth) {
        if (schema == null || !schema.isObject() || depth > 32) {
            return;
        }
        if (schema.has("$ref")) {
            expandSchema(resolveRef(schema.get("$ref").asString(), root), node, root, out,
                    depth + 1);
        }
        out.add(schema);
        for (JsonNode member : schema.path("allOf")) {
            expandSchema(member, node, root, out, depth + 1);
        }
        expandSchema(schema.get("then"), node, root, out, depth + 1);
        expandSchema(schema.get("else"), node, root, out, depth + 1);
        for (JsonNode member : schema.path("dependentSchemas")) {
            expandSchema(member, node, root, out, depth + 1);
        }
        for (String keyword : List.of("oneOf", "anyOf")) {
            for (JsonNode branch : schema.path(keyword)) {
                if (canMatch(branch, node, root)) {
                    expandSchema(branch, node, root, out, depth + 1);
                }
            }
        }
    }

    /** Whether {@code branch} can match {@code node}: its {@code type} constant, if any, agrees. */
    private static boolean canMatch(JsonNode branch, JsonNode node, JsonNode root) {
        List<JsonNode> schemas = new ArrayList<>();
        JsonNode resolved = branch.has("$ref")
                ? resolveRef(branch.get("$ref").asString(), root) : branch;
        if (resolved == null) {
            return false;
        }
        schemas.add(resolved);
        for (JsonNode member : resolved.path("allOf")) {
            schemas.add(member.has("$ref") ? resolveRef(member.get("$ref").asString(), root)
                    : member);
        }
        String jsonType = node.isObject() ? "object" : "array";
        for (JsonNode schema : schemas) {
            if (schema == null) {
                continue;
            }
            JsonNode type = schema.get("type");
            if (type != null && type.isString() && !jsonType.equals(type.asString())) {
                return false;
            }
            JsonNode constant = schema.path("properties").path("type").get("const");
            if (constant != null && node.isObject() && node.path("type").isString()
                    && !constant.asString("").equals(node.get("type").asString())) {
                return false;
            }
        }
        return true;
    }

    /** The schema of the property {@code name} under {@code schema}, or {@code null}. */
    private static JsonNode propertySchema(JsonNode schema, String name) {
        JsonNode declared = schema.path("properties").get(name);
        if (declared != null) {
            return declared;
        }
        for (java.util.Map.Entry<String, JsonNode> pattern
                : schema.path("patternProperties").properties()) {
            if (Pattern.compile(pattern.getKey()).matcher(name).find()) {
                return pattern.getValue();
            }
        }
        JsonNode additional = schema.get("additionalProperties");
        if (additional != null && additional.isObject()) {
            return additional;
        }
        JsonNode unevaluated = schema.get("unevaluatedProperties");
        return unevaluated != null && unevaluated.isObject() ? unevaluated : null;
    }

    private static boolean declares(JsonNode schema, String property) {
        return schema.path("properties").has(property);
    }

    /** Resolves a local reference such as {@code #/$defs/McpTool}, else {@code null}. */
    private static JsonNode resolveRef(String ref, JsonNode root) {
        if (ref == null || !ref.startsWith("#")) {
            return null;
        }
        JsonNode target = root.at(ref.substring(1));
        return target.isMissingNode() ? null : target;
    }

    private static JsonNode withoutDisplayKeys(JsonNode node, List<String> paths) {
        if (paths.isEmpty()) {
            return node;
        }
        JsonNode copy = node.deepCopy();
        removeDisplayKeys(copy, "$", Set.copyOf(paths));
        return copy;
    }

    private static void removeDisplayKeys(JsonNode node, String path, Set<String> paths) {
        if (node instanceof ObjectNode object) {
            if (paths.contains(path + ".display")) {
                object.remove("display");
            }
            for (String name : List.copyOf(object.propertyNames())) {
                removeDisplayKeys(object.get(name), path + "." + name, paths);
            }
        } else if (node.isArray()) {
            for (int i = 0; i < node.size(); i++) {
                removeDisplayKeys(node.get(i), path + "[" + i + "]", paths);
            }
        }
    }

    /**
     * Paths of the {@code ui} blocks still declared on an MCP tool or resource outside
     * {@code meta}, which moved to {@code meta.ui} (#1290), in a capability and at the root of a
     * standalone exposes file.
     */
    public static List<String> movedUiBlocks(JsonNode dataNode) {
        List<String> paths = new ArrayList<>();
        collectMovedUiBlocks(dataNode.path("capability").path("exposes"),
                "$.capability.exposes", paths);
        if (!dataNode.has("capability")) {
            collectMovedUiBlocks(dataNode.path("exposes"), "$.exposes", paths);
        }
        return paths;
    }

    private static void collectMovedUiBlocks(JsonNode exposes, String basePath,
            List<String> paths) {
        if (!exposes.isArray()) {
            return;
        }
        for (int i = 0; i < exposes.size(); i++) {
            JsonNode entry = exposes.get(i);
            if ("mcp".equals(entry.path("type").asString(null))) {
                String adapterPath = basePath + "[" + i + "]";
                collectUiEntries(entry.path("tools"), adapterPath + ".tools", paths);
                collectUiEntries(entry.path("resources"), adapterPath + ".resources", paths);
            }
        }
    }

    private static void collectUiEntries(JsonNode collection, String basePath,
            List<String> paths) {
        if (collection.isArray()) {
            for (int i = 0; i < collection.size(); i++) {
                if (collection.get(i).has("ui")) {
                    paths.add(basePath + "[" + i + "].ui");
                }
            }
        } else if (collection.isObject()) {
            for (String name : collection.propertyNames()) {
                if (collection.get(name).has("ui")) {
                    paths.add(basePath + "." + name + ".ui");
                }
            }
        }
    }

    /**
     * A copy of the document without the {@code ui} blocks reported by {@link #movedUiBlocks}, so
     * that the schema does not also report each one, through the {@code oneOf} over adapter
     * types, as a mismatch against every adapter type. The document itself is left untouched.
     */
    static JsonNode withoutMovedUi(JsonNode dataNode) {
        JsonNode copy = dataNode.deepCopy();
        stripMovedUi(copy.path("capability").path("exposes"));
        if (!copy.has("capability")) {
            stripMovedUi(copy.path("exposes"));
        }
        return copy;
    }

    private static void stripMovedUi(JsonNode exposes) {
        if (!exposes.isArray()) {
            return;
        }
        for (JsonNode entry : exposes) {
            if ("mcp".equals(entry.path("type").asString(null))) {
                stripUiEntries(entry.path("tools"));
                stripUiEntries(entry.path("resources"));
            }
        }
    }

    private static void stripUiEntries(JsonNode collection) {
        if (collection.isArray() || collection.isObject()) {
            for (JsonNode item : collection) {
                if (item instanceof ObjectNode object) {
                    object.remove("ui");
                }
            }
        }
    }

    private static boolean isWithin(String location, List<String> paths) {
        for (String path : paths) {
            if (location.equals(path) || location.startsWith(path + ".")
                    || location.startsWith(path + "[")) {
                return true;
            }
        }
        return false;
    }
}
