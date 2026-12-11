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
import picocli.CommandLine.Parameters;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import com.networknt.schema.Schema;
import com.networknt.schema.SchemaRegistry;
import com.networknt.schema.SpecificationVersion;
import io.ikanos.engine.consumes.BodyConditionValidator;
import io.ikanos.engine.consumes.ConsumedQueryParameterValidator;
import io.ikanos.engine.consumes.ConsumedTemplateValidator;
import io.ikanos.engine.util.OutputMappingValidator;
import io.ikanos.engine.consumes.http.ConsumedHeaderValidator;
import io.ikanos.engine.definitions.DefinitionsExpander;
import io.ikanos.spec.openapi.OasClientExpander;
import io.ikanos.engine.exposes.AccessControl;
import io.ikanos.engine.exposes.mcp.GuestSharedState;
import io.ikanos.engine.exposes.mcp.McpResourceIdentifier;
import io.ikanos.engine.exposes.mcp.InferredToolCallResolver;
import io.ikanos.engine.exposes.rest.ForwardTrustedHeadersValidator;
import io.ikanos.engine.exposes.rest.ForwardResponseHeaders;
import io.ikanos.engine.execution.StepGuardValidator;
import io.ikanos.engine.imports.RootSectionsValidator;
import io.ikanos.spec.util.OperationStepMapDeserializer;
import io.ikanos.engine.util.InputDefaults;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.exposes.ServerSpecDeserializer;
import io.ikanos.spec.util.IkanosMetaSchemaFactory;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.OperationStepElicitSpec;
import io.ikanos.spec.util.RemovedDisplayKeyHandler;
import io.ikanos.spec.util.YamlAliases;

@Command(
    name = "validate",
    mixinStandardHelpOptions = true,
    aliases = {"v", "val"},
    description = "Validate a YAML capability configuration file against a JSON Schema"
)
public class ValidateCommand implements Callable<Integer> {

    private static final Logger logger = LoggerFactory.getLogger(ValidateCommand.class);

    /** Reported for each {@code steps} in the form used before steps became a list (#1166). */
    static final String EARLIER_STEPS_MESSAGE = "'steps' is a list of steps, each with a 'name',"
            + " and a call step names what it calls with 'what:', not 'call:'. "
            + OperationStepMapDeserializer.MIGRATE_HINT;

    @Parameters(index = "0", description = "Path to the YAML capability configuration file to validate")
    private String filePath;

    @Parameters(index = "1", description = "Version of the schema to use for validation (expected format: x.x). If not set this is the lastest.", defaultValue = "")
    private String schemaVersion;
    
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
            JsonNode toValidate = withoutSections(dataNode, rootSections);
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
                            && removedDisplayKeys.isEmpty() && earlierSteps.isEmpty();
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
                    ? OasClientExpander.expandAll(spec,
                            fileToValidate.toAbsolutePath().getParent())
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
                    ? ForwardResponseHeaders.findErrors(spec) : List.of();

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
                    spec != null ? AccessControl.findErrors(spec) : List.of();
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
                warnings.addAll(AccessControl.findWarnings(spec));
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

            // Display validation result.
            if (schemaValid && elicitErrors.isEmpty() && oas.errors().isEmpty()
                    && templateErrors.isEmpty() && queryParameterErrors.isEmpty()
                    && headerErrors.isEmpty() && forwardErrors.isEmpty()
                    && definitions.errors().isEmpty()
                    && inferredCallErrors.isEmpty() && defaultErrors.isEmpty()
                    && authorizationErrors.isEmpty() && exampleErrors.isEmpty()
                    && bodyConditionErrors.isEmpty() && outputMappingErrors.isEmpty()
                    && guardErrors.isEmpty()) {
                System.out.println("✓ Validation successful!");
                System.out.println("  File: " + filePath);
                System.out.println("  Status: OK");
                printWarnings(warnings);
                return 0;
            } else {
                System.err.println("✗ Validation failed!");
                System.err.println("  File: " + filePath);
                System.err.println("\nErrors found:");
                
                int errorCount = 1;
                for (String section : rootSections) {
                    System.err.println("\n  [" + errorCount + "] "
                            + RootSectionsValidator.message(section));
                    System.err.println("      Path: $." + section);
                    errorCount++;
                }
                for (String path : earlierSteps) {
                    System.err.println("\n  [" + errorCount + "] " + EARLIER_STEPS_MESSAGE);
                    System.err.println("      Path: " + path);
                    errorCount++;
                }
                for (String path : removedAdapters) {
                    System.err.println("\n  [" + errorCount + "] "
                            + ServerSpecDeserializer.SKILL_ADAPTER_REMOVED);
                    System.err.println("      Path: " + path);
                    errorCount++;
                }
                for (String path : removedDisplayKeys) {
                    System.err.println("\n  [" + errorCount + "] "
                            + RemovedDisplayKeyHandler.MESSAGE);
                    System.err.println("      Path: " + path);
                    errorCount++;
                }
                for (com.networknt.schema.Error error : errors) {
                    System.err.println("\n  [" + errorCount + "] " + error.getMessage());
                    System.err.println("      Path: " + error.getInstanceLocation());
                    errorCount++;
                }
                for (String error : elicitErrors) {
                    System.err.println("\n  [" + errorCount + "] " + error);
                    errorCount++;
                }
                for (String error : oas.errors()) {
                    System.err.println("\n  [" + errorCount + "] " + error);
                    errorCount++;
                }
                for (String error : templateErrors) {
                    System.err.println("\n  [" + errorCount + "] Invalid consumed template: "
                            + error);
                    errorCount++;
                }
                for (String error : queryParameterErrors) {
                    System.err.println("\n  [" + errorCount
                            + "] Invalid consumed query parameter: " + error);
                    errorCount++;
                }
                for (String error : headerErrors) {
                    System.err.println("\n  [" + errorCount + "] Invalid header: "
                            + error);
                    errorCount++;
                }
                for (String error : forwardErrors) {
                    System.err.println("\n  [" + errorCount + "] " + error);
                    errorCount++;
                }
                for (String error : definitions.errors()) {
                    System.err.println("\n  [" + errorCount + "] Invalid definitions: " + error);
                    errorCount++;
                }
                for (String error : inferredCallErrors) {
                    System.err.println("\n  [" + errorCount + "] " + error);
                    errorCount++;
                }
                for (String error : outputMappingErrors) {
                    System.err.println("\n  [" + errorCount + "] Invalid output mapping: "
                            + error);
                    errorCount++;
                }
                for (String error : guardErrors) {
                    System.err.println("\n  [" + errorCount + "] Invalid step guard: " + error);
                    errorCount++;
                }
                for (String error : defaultErrors) {
                    System.err.println("\n  [" + errorCount + "] Invalid input default: "
                            + error);
                    errorCount++;
                }
                for (String error : authorizationErrors) {
                    System.err.println("\n  [" + errorCount + "] Invalid authorization: "
                            + error);
                    errorCount++;
                }
                for (String error : exampleErrors) {
                    System.err.println("\n  [" + errorCount + "] Invalid input example: "
                            + error);
                    errorCount++;
                }
                for (String error : bodyConditionErrors) {
                    System.err.println("\n  [" + errorCount + "] Invalid body $onlyIf: "
                            + error);
                    errorCount++;
                }
                printWarnings(warnings);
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

    /**
     * Root sections declared next to {@code capability}: a capability document keeps them under
     * {@code capability} (#955). A standalone file has no {@code capability} key, so its root
     * section is never reported.
     */
    static List<String> misplacedRootSections(JsonNode dataNode) {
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
    static List<String> removedSkillAdapters(JsonNode dataNode) {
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
    static List<String> collectRemovedDisplayKeys(JsonNode document, JsonNode schema) {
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

    private static boolean isWithin(String location, List<String> paths) {
        for (String path : paths) {
            if (location.equals(path) || location.startsWith(path + ".")
                    || location.startsWith(path + "[")) {
                return true;
            }
        }
        return false;
    }

    JsonNode loadFile(File file) throws IOException {
        String fileName = file.getName().toLowerCase();
        
        if (fileName.endsWith(".yaml") || fileName.endsWith(".yml")) {
            // Parse YAML
            ObjectMapper yamlMapper = IkanosMappers.yaml();
            return yamlMapper.readTree(YamlAliases.reject(Files.readAllBytes(file.toPath())));
        } else {
            throw new IllegalArgumentException(
                "Unsupported file format. Only .yaml and .yml are supported."
            );
        }
    }
}