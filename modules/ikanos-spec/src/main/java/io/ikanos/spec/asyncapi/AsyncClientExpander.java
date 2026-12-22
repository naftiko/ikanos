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
package io.ikanos.spec.asyncapi;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import io.ikanos.spec.CapabilitySpec;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.ClientSpec;
import io.ikanos.spec.consumes.ContractFiles;
import io.ikanos.spec.consumes.async.AsyncClientSpec;
import io.ikanos.spec.consumes.http.HttpClientOperationSpec;
import io.ikanos.spec.consumes.http.HttpClientResourceSpec;
import io.ikanos.spec.consumes.http.HttpClientSpec;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.events.EventDeliverySpec;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.EventSourceSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.YamlAliases;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;

/**
 * Expands each {@code consumes: type: async} entry into the adapter its local AsyncAPI 3.x
 * document describes (plan item 36), once, when the capability loads, as
 * {@link io.ikanos.spec.openapi.OasClientExpander} does for OpenAPI: the engine, the load-time
 * checks and {@code ikanos validate} then see an ordinary adapter with ordinary event sources.
 *
 * <p>One server of the document is read ({@code server}, or its only one), and its protocol
 * decides the adapter: {@code kafka} and {@code kafka-secure} a {@code type: kafka} adapter whose
 * brokers are the server's {@code host}, each source delivered by {@code kafka} from its
 * channel's Kafka binding {@code topic}, else its address, as topic; {@code ws} and {@code wss} a {@code type: http} adapter whose base
 * URI is the server's {@code host} and {@code pathname}, with one {@code GET} operation per
 * source at its channel's address, each source a WebSocket {@code stream} of it. Every other
 * protocol fails the load, naming it.</p>
 *
 * <p>Each operation whose {@code action} is the upstream's {@code send} ({@code perspective:
 * provider}, the default) or Ikanos's {@code receive} ({@code consumer}), among
 * {@code operations.include} when given, becomes a source named after its {@code operationId} in
 * kebab-case. Its payload fields are the top-level properties of its one message's JSON Schema
 * payload, each read from {@code $.data}; a message with several payloads, or none, leaves the
 * payload as delivered. An {@code events} entry overrides the source generated from the
 * operation its {@code from} names: its name, delivery fields, event ID, time, key, payload
 * fields and {@code onFailure}. A WebSocket source needs its {@code eventId} there, since
 * AsyncAPI has none.</p>
 *
 * <p>The document is read from the capability's directory only, as the {@code oas} adapter's is,
 * and only its own {@code $ref}s ({@code #/...}) are followed. A payload in another schema format
 * than JSON Schema, such as Avro or Protobuf, a channel address with parameters, and an
 * {@code include} or {@code from} that names no operation fail the load.</p>
 */
public final class AsyncClientExpander {

    /** The protocols of the servers this engine reads, by the adapter they become. */
    static final Set<String> KAFKA_PROTOCOLS = Set.of("kafka", "kafka-secure");
    static final Set<String> WEBSOCKET_PROTOCOLS = Set.of("ws", "wss");

    private static final Pattern FIELD = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Set<String> JSON_TYPES =
            Set.of("string", "number", "integer", "boolean", "object", "array");
    /** How deep the payload's nested objects and arrays are typed. */
    private static final int MAX_DEPTH = 8;

    /**
     * @param errors one message per problem, each naming the adapter
     * @param warnings one message per part of the document that is left out
     */
    public record Result(List<String> errors, List<String> warnings) {
    }

    private AsyncClientExpander() {
    }

    /**
     * Replace every {@code type: async} entry of {@code capability.consumes} and of a standalone
     * file's root {@code consumes} with its expanded adapter.
     *
     * @param spec the spec, changed in place; {@code null} is a no-op
     * @param capabilityDir the directory the document resolves against, or {@code null} for the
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
            if (consumes.get(i) instanceof AsyncClientSpec async) {
                List<String> own = new ArrayList<>();
                ClientSpec expanded = expandClient(async, capabilityDir, own, warnings);
                if (own.isEmpty() && expanded != null) {
                    consumes.set(i, expanded);
                }
                errors.addAll(own);
            }
        }
    }

    /** @return the adapter, or {@code null} when {@code errors} got a message */
    static ClientSpec expandClient(AsyncClientSpec async, Path capabilityDir,
            List<String> errors, List<String> warnings) {
        String where = "Consumed AsyncAPI adapter '" + async.getNamespace() + "'";
        JsonNode document = read(async.getSpec(), capabilityDir, where, errors);
        if (document == null) {
            return null;
        }
        String version = document.path("asyncapi").asString("");
        if (!version.startsWith("3.")) {
            errors.add(where + ": " + async.getSpec() + " is not an AsyncAPI 3.x document"
                    + (version.isEmpty() ? "" : " (asyncapi: " + version + ")"));
            return null;
        }
        JsonNode server = server(async, document, where, errors);
        if (server == null) {
            return null;
        }
        String protocol = server.path("protocol").asString("").toLowerCase(Locale.ROOT);
        boolean kafka = KAFKA_PROTOCOLS.contains(protocol);
        if (!kafka && !WEBSOCKET_PROTOCOLS.contains(protocol)) {
            errors.add(where + ": the protocol of server '" + serverName(async, document)
                    + "' is '" + protocol + "', which this engine has no connector for: it"
                    + " reads kafka, kafka-secure, ws and wss servers");
            return null;
        }
        String host = server.path("host").asString("");
        if (host.isBlank()) {
            errors.add(where + ": server '" + serverName(async, document) + "' has no host");
            return null;
        }
        if (host.contains("{") || server.path("pathname").asString("").contains("{")) {
            errors.add(where + ": server '" + serverName(async, document) + "' has variables in"
                    + " its host or pathname, which this engine does not substitute: declare"
                    + " the adapter by hand instead");
            return null;
        }

        Map<String, EventSourceSpec> sources = new LinkedHashMap<>();
        Map<String, String> paths = new LinkedHashMap<>();
        Map<String, String> byOperation = new LinkedHashMap<>();
        String action = async.providerPerspective() ? "send" : "receive";
        Set<String> include = async.getOperations() == null ? Set.of()
                : new LinkedHashSet<>(async.getOperations().getInclude());
        JsonNode operations = document.path("operations");
        for (String id : include) {
            if (!operations.has(id)) {
                errors.add(where + ": operations.include names '" + id + "', which is not an"
                        + " operation of " + async.getSpec());
            }
        }
        for (Map.Entry<String, JsonNode> entry : operations.properties()) {
            String id = entry.getKey();
            JsonNode operation = entry.getValue();
            if (!include.isEmpty() && !include.contains(id)) {
                continue;
            }
            if (!action.equals(operation.path("action").asString(""))) {
                if (include.contains(id)) {
                    errors.add(where + ": operation '" + id + "' is a "
                            + operation.path("action").asString("") + ", not a " + action
                            + " (perspective: " + (async.providerPerspective() ? "provider"
                                    : "consumer") + ")");
                }
                continue;
            }
            String opWhere = where + " operation '" + id + "'";
            JsonNode channel = resolve(document, operation.path("channel"), opWhere, errors);
            if (channel == null) {
                continue;
            }
            String address = channel.path("address").asString("");
            if (kafka) {
                // The Kafka channel binding names the topic when it differs from the address
                JsonNode bindings = channel.path("bindings");
                if (!bindings.isMissingNode()) {
                    // The bindings object may itself be a $ref, to components.channelBindings
                    bindings = resolve(document, bindings, opWhere + " bindings", errors);
                    if (bindings == null) {
                        continue;
                    }
                }
                JsonNode binding = bindings.path("kafka");
                if (!binding.isMissingNode()) {
                    binding = resolve(document, binding, opWhere + " kafka binding", errors);
                    if (binding == null) {
                        continue;
                    }
                    String topic = binding.path("topic").asString("");
                    if (!topic.isBlank()) {
                        address = topic;
                    }
                }
            }
            if (address.isBlank() || address.contains("{")) {
                errors.add(opWhere + ": its channel's " + (kafka ? "topic" : "address") + " '"
                        + address + "' is "
                        + (address.isBlank() ? "empty" : "parameterized") + ": declare the"
                        + " source by hand instead");
                continue;
            }
            String name = kebab(id);
            if (sources.containsKey(name)) {
                String other = byOperation.entrySet().stream()
                        .filter(e -> e.getValue().equals(name)).map(Map.Entry::getKey)
                        .findFirst().orElse(name);
                errors.add(where + ": operations '" + other + "' and '" + id + "' both become"
                        + " event source '" + name + "': import one of them only, with"
                        + " operations.include");
                continue;
            }
            EventSourceSpec source = new EventSourceSpec();
            source.setName(name);
            source.setDescription(text(operation, "summary", "description"));
            EventDeliverySpec delivery;
            if (kafka) {
                delivery = new EventDeliverySpec(EventDeliverySpec.KAFKA);
                delivery.setTopic(address);
            } else {
                delivery = new EventDeliverySpec(EventDeliverySpec.STREAM);
                delivery.setProtocol(EventDeliverySpec.WEBSOCKET);
                delivery.setCall(async.getNamespace() + "." + name);
                paths.put(name, address.startsWith("/") ? address : "/" + address);
            }
            source.setDelivery(delivery);
            Map<String, EventPayloadParameterSpec> fields =
                    payload(document, operation, channel, opWhere, errors, warnings);
            if (fields != null && !fields.isEmpty()) {
                source.setOutputParameters(fields);
            }
            sources.put(name, source);
            byOperation.put(id, name);
        }

        Map<String, EventSourceSpec> named = override(async, sources, byOperation, paths, where,
                errors);
        if (!kafka) {
            for (EventSourceSpec source : named.values()) {
                if (source.getEventId() == null) {
                    errors.add(where + ": WebSocket event source '" + source.getName()
                            + "' needs an eventId, which AsyncAPI does not give: declare it"
                            + " under events, with from");
                }
            }
        }
        if (named.isEmpty() && errors.isEmpty()) {
            warnings.add(where + ": " + async.getSpec() + " has no " + action
                    + " operation to read");
        }
        if (!errors.isEmpty()) {
            return null;
        }
        if (kafka) {
            KafkaClientSpec client = new KafkaClientSpec();
            client.setNamespace(async.getNamespace());
            client.setDescription(async.getDescription());
            client.setBootstrapServers(host);
            client.setTls("kafka-secure".equals(protocol) || Boolean.TRUE.equals(async.getTls())
                    ? Boolean.TRUE : null);
            client.setAuthentication(async.getAuthentication());
            client.setProperties(async.getProperties());
            client.setEvents(named);
            return client;
        }
        String baseUri = ("wss".equals(protocol) ? "https://" : "http://") + host
                + server.path("pathname").asString("");
        HttpClientSpec http;
        try {
            http = new HttpClientSpec(async.getNamespace(), baseUri, null);
        } catch (IllegalArgumentException e) {
            errors.add(where + ": " + e.getMessage());
            return null;
        }
        for (EventSourceSpec source : named.values()) {
            String operationName = source.getDelivery().getCall()
                    .substring(async.getNamespace().length() + 1);
            HttpClientResourceSpec resource = new HttpClientResourceSpec(
                    paths.get(operationName), operationName, null);
            HttpClientOperationSpec get = new HttpClientOperationSpec(resource, "GET",
                    operationName, null);
            Map<String, HttpClientOperationSpec> resourceOperations = new LinkedHashMap<>();
            resourceOperations.put(operationName, get);
            resource.setOperations(resourceOperations);
            http.getResources().put(operationName, resource);
        }
        http.setEvents(named);
        return http;
    }

    /** The generated sources, with the {@code events} overrides applied, by name. */
    private static Map<String, EventSourceSpec> override(AsyncClientSpec async,
            Map<String, EventSourceSpec> sources, Map<String, String> byOperation,
            Map<String, String> paths, String where, List<String> errors) {
        Map<String, EventSourceSpec> named = new LinkedHashMap<>(sources);
        for (Map.Entry<String, EventSourceSpec> entry : async.getEvents().entrySet()) {
            EventSourceSpec given = entry.getValue();
            String generatedName = given.getFrom() == null ? null
                    : byOperation.get(given.getFrom());
            if (generatedName == null) {
                errors.add(where + ": events entry '" + entry.getKey() + "' is from '"
                        + given.getFrom() + "', which is no imported operation of "
                        + async.getSpec());
                continue;
            }
            EventSourceSpec source = named.remove(generatedName);
            if (source == null) {
                errors.add(where + ": two events entries are from operation '"
                        + given.getFrom() + "'");
                continue;
            }
            source.setName(entry.getKey());
            if (given.getDescription() != null) {
                source.setDescription(given.getDescription());
            }
            if (given.getEventId() != null) {
                source.setEventId(given.getEventId());
            }
            if (given.getTimestamp() != null) {
                source.setTimestamp(given.getTimestamp());
            }
            if (given.getKey() != null) {
                source.setKey(given.getKey());
            }
            if (given.getOutputParameters() != null && !given.getOutputParameters().isEmpty()) {
                source.setOutputParameters(given.getOutputParameters());
            }
            if (given.getOnFailure() != null) {
                source.setOnFailure(given.getOnFailure());
            }
            if (given.getDelivery() != null) {
                merge(source.getDelivery(), given.getDelivery());
            }
            if (named.containsKey(entry.getKey())) {
                errors.add(where + ": two event sources are named '" + entry.getKey() + "'");
                continue;
            }
            named.put(entry.getKey(), source);
        }
        return named;
    }

    /** Sets the delivery fields an override gives. */
    private static void merge(EventDeliverySpec generated, EventDeliverySpec given) {
        if (given.getGroup() != null) {
            generated.setGroup(given.getGroup());
        }
        if (given.getGroupId() != null) {
            generated.setGroupId(given.getGroupId());
        }
        if (given.getStartFrom() != null) {
            generated.setStartFrom(given.getStartFrom());
        }
        if (given.getValueFormat() != null) {
            generated.setValueFormat(given.getValueFormat());
        }
        if (given.getTombstones() != null) {
            generated.setTombstones(given.getTombstones());
        }
        if (given.getMatch() != null) {
            generated.setMatch(given.getMatch());
        }
        if (given.getCursor() != null) {
            generated.setCursor(given.getCursor());
        }
        if (given.getWith() != null) {
            generated.setWith(given.getWith());
        }
        if (given.getSubscribe() != null) {
            generated.setSubscribe(given.getSubscribe());
        }
    }

    // ---------------------------------------------------------------------------------------
    // Reading the document
    // ---------------------------------------------------------------------------------------

    static JsonNode read(String specPath, Path capabilityDir, String where,
            List<String> errors) {
        if (specPath == null || specPath.isBlank()) {
            errors.add(where + ": spec is required");
            return null;
        }
        Path base = (capabilityDir != null ? capabilityDir : Path.of("")).toAbsolutePath()
                .normalize();
        try {
            Path file = ContractFiles.contained(base, base, specPath, where + " spec");
            byte[] bytes = YamlAliases.reject(ContractFiles.read(file, where + " spec"));
            JsonNode document = IkanosMappers.yaml().readTree(bytes);
            if (document == null || !document.isObject()) {
                errors.add(where + ": " + specPath + " is not an AsyncAPI document");
                return null;
            }
            return document;
        } catch (IllegalArgumentException e) {
            errors.add(e.getMessage());
            return null;
        } catch (JacksonException e) {
            errors.add(where + ": " + specPath + " does not parse: " + e.getOriginalMessage());
            return null;
        }
    }

    private static String serverName(AsyncClientSpec async, JsonNode document) {
        if (async.getServer() != null) {
            return async.getServer();
        }
        JsonNode servers = document.path("servers");
        return servers.size() == 1 ? servers.propertyNames().iterator().next() : "";
    }

    private static JsonNode server(AsyncClientSpec async, JsonNode document, String where,
            List<String> errors) {
        JsonNode servers = document.path("servers");
        JsonNode server;
        if (async.getServer() != null) {
            server = servers.get(async.getServer());
            if (server == null) {
                errors.add(where + ": server '" + async.getServer() + "' is not in "
                        + async.getSpec());
                return null;
            }
        } else if (servers.size() == 1) {
            server = servers.values().iterator().next();
        } else {
            errors.add(where + ": " + async.getSpec() + " has " + servers.size()
                    + " servers: name the one to read with server");
            return null;
        }
        return resolve(document, server, where + " server", errors);
    }

    /**
     * The node itself, or the one its local {@code $ref} names, followed a few times at most.
     *
     * @return {@code null} when {@code errors} got a message
     */
    static JsonNode resolve(JsonNode document, JsonNode node, String where,
            List<String> errors) {
        JsonNode current = node;
        for (int hops = 0; hops < 16; hops++) {
            if (current == null || current.isMissingNode() || current.isNull()) {
                errors.add(where + ": a reference leads nowhere");
                return null;
            }
            JsonNode ref = current.get("$ref");
            if (ref == null) {
                return current;
            }
            String pointer = ref.asString("");
            if (!pointer.startsWith("#/")) {
                errors.add(where + ": $ref '" + pointer + "' is not inside the document, which"
                        + " is all this engine reads");
                return null;
            }
            current = document.at(pointer.substring(1));
            if (current.isMissingNode()) {
                errors.add(where + ": $ref '" + pointer + "' names nothing in the document");
                return null;
            }
        }
        errors.add(where + ": too many $ref in a row");
        return null;
    }

    /**
     * The payload fields of an operation's one message, read from {@code $.data}.
     *
     * @return the fields; empty when the payload is left as delivered; {@code null} on an error
     */
    private static Map<String, EventPayloadParameterSpec> payload(JsonNode document,
            JsonNode operation, JsonNode channel, String where, List<String> errors,
            List<String> warnings) {
        JsonNode messages = operation.path("messages");
        List<JsonNode> list = new ArrayList<>();
        if (messages.isArray() && !messages.isEmpty()) {
            messages.forEach(list::add);
        } else {
            channel.path("messages").forEach(list::add);
        }
        if (list.size() != 1) {
            if (!list.isEmpty()) {
                warnings.add(where + " has " + list.size() + " messages: its payload is"
                        + " delivered as is, without typed fields");
            }
            return Map.of();
        }
        JsonNode message = resolve(document, list.get(0), where + " message", errors);
        if (message == null) {
            return null;
        }
        JsonNode payload = message.path("payload");
        if (payload.isMissingNode()) {
            return Map.of();
        }
        String format = message.path("schemaFormat").asString("");
        // Resolved first: a multi-format schema may itself sit behind a $ref
        String payloadRef = payload.has("$ref") ? payload.path("$ref").asString("") : null;
        JsonNode resolvedPayload = resolve(document, payload, where + " payload", errors);
        if (resolvedPayload == null) {
            return null;
        }
        if (resolvedPayload.has("schemaFormat")) {
            // A multi-format schema: {schemaFormat, schema}
            format = resolvedPayload.path("schemaFormat").asString("");
            payload = resolvedPayload.path("schema");
            payloadRef = payload.has("$ref") ? payload.path("$ref").asString("") : null;
        }
        if (!format.isEmpty() && !format.startsWith("application/vnd.aai.asyncapi")
                && !format.startsWith("application/schema+json")
                && !format.startsWith("application/schema+yaml")) {
            errors.add(where + ": its message's payload is in '" + format + "', which this"
                    + " engine does not read: only JSON Schema payloads are");
            return null;
        }
        JsonNode schema = resolve(document, payload, where + " payload", errors);
        if (schema == null) {
            return null;
        }
        // The schemas being expanded, by $ref: one that refers back to them is not expanded
        Set<String> expanding = new HashSet<>();
        if (payloadRef != null) {
            expanding.add(payloadRef);
        }
        Set<String> required = new LinkedHashSet<>();
        schema.path("required").forEach(name -> required.add(name.asString("")));
        Map<String, EventPayloadParameterSpec> fields = new LinkedHashMap<>();
        for (Map.Entry<String, JsonNode> property : schema.path("properties").properties()) {
            String name = property.getKey();
            if (!FIELD.matcher(name).matches()) {
                warnings.add(where + ": payload field '" + name + "' is no CEL name, so it is"
                        + " left out: declare it under events with outputParameters");
                continue;
            }
            EventPayloadParameterSpec field = field(document, property.getValue(), where,
                    errors, 0, expanding);
            if (field == null) {
                continue;
            }
            field.setMapping("$.data." + name);
            if (required.contains(name)) {
                field.setRequired(Boolean.TRUE);
            }
            fields.put(name, field);
        }
        return fields;
    }

    /**
     * A payload field of a schema, {@code null} when its type cannot be told. A schema that
     * refers back to one being expanded ({@code expanding}, by {@code $ref}) is typed without
     * its nested fields, so a recursive schema stays small.
     */
    private static EventPayloadParameterSpec field(JsonNode document, JsonNode node,
            String where, List<String> errors, int depth, Set<String> expanding) {
        String ref = node.has("$ref") ? node.path("$ref").asString("") : null;
        boolean recursive = ref != null && expanding.contains(ref);
        List<String> ignored = new ArrayList<>();
        JsonNode schema = resolve(document, node, where, ignored);
        if (schema == null) {
            errors.addAll(ignored);
            return null;
        }
        String type = schema.path("type").asString("");
        if (!JSON_TYPES.contains(type)) {
            // No type, or several: typed as an object would refuse a scalar, so left out
            return null;
        }
        EventPayloadParameterSpec field = new EventPayloadParameterSpec(type);
        field.setDescription(text(schema, "description"));
        if (depth >= MAX_DEPTH || recursive) {
            return field;
        }
        Set<String> inner = expanding;
        if (ref != null) {
            inner = new HashSet<>(expanding);
            inner.add(ref);
        }
        if ("object".equals(type) && schema.has("properties")) {
            Set<String> required = new LinkedHashSet<>();
            schema.path("required").forEach(name -> required.add(name.asString("")));
            Map<String, EventPayloadParameterSpec> nested = new LinkedHashMap<>();
            for (Map.Entry<String, JsonNode> property : schema.path("properties").properties()) {
                if (!FIELD.matcher(property.getKey()).matches()) {
                    continue;
                }
                EventPayloadParameterSpec child = field(document, property.getValue(), where,
                        errors, depth + 1, inner);
                if (child != null) {
                    if (required.contains(property.getKey())) {
                        child.setRequired(Boolean.TRUE);
                    }
                    nested.put(property.getKey(), child);
                }
            }
            if (!nested.isEmpty()) {
                field.setProperties(nested);
            }
        } else if ("array".equals(type) && schema.has("items")) {
            EventPayloadParameterSpec items = field(document, schema.path("items"), where,
                    errors, depth + 1, inner);
            if (items != null) {
                field.setItems(items);
            }
        }
        return field;
    }

    private static String text(JsonNode node, String... names) {
        for (String name : names) {
            String value = node.path(name).asString(null);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /** {@code publishPositionReported} as {@code publish-position-reported}. */
    static String kebab(String id) {
        String spaced = id.replaceAll("([a-z0-9])([A-Z])", "$1-$2")
                .replaceAll("[^A-Za-z0-9]+", "-");
        String kebab = spaced.toLowerCase(Locale.ROOT).replaceAll("^-+|-+$", "");
        return kebab.isEmpty() ? "operation" : kebab;
    }
}
