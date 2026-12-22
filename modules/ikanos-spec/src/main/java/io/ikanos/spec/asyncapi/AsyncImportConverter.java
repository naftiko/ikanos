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
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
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
 * The mapping of a local AsyncAPI 3.x document to the Ikanos adapter it describes, shared by
 * {@link AsyncClientExpander} ({@code consumes: type: async}, at load time) and
 * {@code ikanos import asyncapi}, so both give the same adapter and sources, as
 * {@link io.ikanos.spec.openapi.OasImportConverter} is shared for OpenAPI.
 *
 * <p>One server of the document is read ({@code server}, or its only one), and its protocol
 * decides the adapter: {@code kafka} and {@code kafka-secure} a {@code type: kafka} adapter whose
 * brokers are the server's {@code host}, each source delivered by {@code kafka} from its
 * channel's Kafka binding {@code topic}, else its address, as topic; {@code ws} and {@code wss} a
 * {@code type: http} adapter whose base URI is the server's {@code host} and {@code pathname},
 * with one {@code GET} operation per source at its channel's address, each source a WebSocket
 * {@code stream} of it. Every other protocol is refused, naming it.</p>
 *
 * <p>Each operation whose {@code action} is the upstream's {@code send} ({@code perspective:
 * provider}, the default) or Ikanos's {@code receive} ({@code consumer}), among
 * {@code operations.include} when given, becomes a source named after its {@code operationId} in
 * kebab-case. Its payload fields are the top-level properties of its one message's JSON Schema
 * payload, each read from {@code $.data}; a message with several payloads, or none, leaves the
 * payload as delivered. An {@code events} entry overrides the source generated from the
 * operation its {@code from} names: its name, delivery fields, event ID, time, key, payload
 * fields and {@code onFailure}.</p>
 *
 * <p>Only the document's own {@code $ref}s ({@code #/...}) are followed. Four parts of a document
 * have no Ikanos form: variables in the server's host or pathname, a channel address with
 * parameters, a payload in another schema format than JSON Schema (Avro, Protobuf) and the event
 * ID of a WebSocket source, which AsyncAPI does not give. At load time they are errors. An import,
 * whose output is meant to be edited, writes a placeholder instead and reports each one as a
 * to-do: a server variable becomes the binding {@code {{NAME}}}, a parameterized address is kept
 * as written, a payload is left untyped and an event ID is {@code TODO}.</p>
 */
public final class AsyncImportConverter {

    /** The protocols of the servers this engine reads, by the adapter they become. */
    static final Set<String> KAFKA_PROTOCOLS = Set.of("kafka", "kafka-secure");
    static final Set<String> WEBSOCKET_PROTOCOLS = Set.of("ws", "wss");

    /** The event ID written for a WebSocket source by an import, for the author to replace. */
    public static final String EVENT_ID_PLACEHOLDER = "TODO";

    private static final Pattern FIELD = Pattern.compile("^[A-Za-z_][A-Za-z0-9_]*$");
    private static final Pattern VARIABLE = Pattern.compile("\\{([^{}]+)\\}");
    private static final Set<String> JSON_TYPES =
            Set.of("string", "number", "integer", "boolean", "object", "array");
    /** How deep the payload's nested objects and arrays are typed. */
    private static final int MAX_DEPTH = 8;

    /**
     * An imported adapter.
     *
     * @param client the adapter, {@code null} when there are errors
     * @param title the document's {@code info.title}, or {@code null}
     * @param description the document's {@code info.description}, or {@code null}
     * @param errors one message per problem that leaves no adapter
     * @param warnings one message per part of the document that is left out
     * @param todos one message per placeholder written, for the author to fill in
     */
    public record Conversion(ClientSpec client, String title, String description,
            List<String> errors, List<String> warnings, List<String> todos) {
    }

    private AsyncImportConverter() {
    }

    /**
     * Import the AsyncAPI document {@code file} as {@code ikanos import asyncapi} does: as
     * {@code type: async} would expand it with the options of {@code request} (namespace,
     * server, perspective, operations, events), writing a placeholder where the expansion would
     * fail on a part of the document that has no Ikanos form.
     *
     * @param file the AsyncAPI 3.x document, read with its own {@code $ref}s only
     * @param request the options; its {@code spec} is ignored, and a {@code null} namespace is
     *        the document's {@code info.title} in kebab-case ({@code events} without one)
     * @return the adapter or the errors, with the warnings and to-dos
     */
    public static Conversion importFile(Path file, AsyncClientSpec request) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        List<String> todos = new ArrayList<>();
        Path absolute = file.toAbsolutePath().normalize();
        request.setSpec(absolute.getFileName().toString());
        JsonNode document = read(request.getSpec(), absolute.getParent(),
                "AsyncAPI document", errors);
        if (document == null) {
            return new Conversion(null, null, null, List.copyOf(errors), List.of(), List.of());
        }
        JsonNode info = document.path("info");
        if (request.getNamespace() == null) {
            request.setNamespace(deriveNamespace(info.path("title").asString("")));
        }
        ClientSpec client = convert(request, document, errors, warnings, todos);
        return new Conversion(errors.isEmpty() ? client : null, text(info, "title"),
                text(info, "description"), List.copyOf(errors), List.copyOf(warnings),
                List.copyOf(todos));
    }

    /** A title in kebab-case, or {@code events} when it has no ASCII letter or digit. */
    static String deriveNamespace(String title) {
        return title.matches("(?s).*[A-Za-z0-9].*") ? kebab(title) : "events";
    }

    /**
     * The adapter of {@code async}'s document.
     *
     * @param todos {@code null} at load time, where a part of the document without an Ikanos
     *        form is an error; else, for an import, where each placeholder written is reported
     * @return the adapter, or {@code null} when {@code errors} got a message
     */
    static ClientSpec convert(AsyncClientSpec async, Path capabilityDir,
            List<String> errors, List<String> warnings, List<String> todos) {
        String where = where(async);
        JsonNode document = read(async.getSpec(), capabilityDir, where, errors);
        if (document == null) {
            return null;
        }
        return convert(async, document, errors, warnings, todos);
    }

    private static String where(AsyncClientSpec async) {
        return "Consumed AsyncAPI adapter '" + async.getNamespace() + "'";
    }

    /** As {@link #convert(AsyncClientSpec, Path, List, List, List)}, of a document read. */
    static ClientSpec convert(AsyncClientSpec async, JsonNode document, List<String> errors,
            List<String> warnings, List<String> todos) {
        String where = where(async);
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
        String pathname = server.path("pathname").asString("");
        if (host.contains("{") || pathname.contains("{")) {
            if (todos == null) {
                errors.add(where + ": server '" + serverName(async, document) + "' has variables"
                        + " in its host or pathname, which this engine does not substitute:"
                        + " declare the adapter by hand instead");
                return null;
            }
            Map<String, String> bindings = new LinkedHashMap<>();
            host = bindVariables(host, document, server, serverName(async, document), bindings,
                    todos);
            pathname = bindVariables(pathname, document, server, serverName(async, document),
                    bindings,
                    todos);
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
            if (todos != null && !address.isBlank() && address.contains("{")) {
                todos.add("event source '" + kebab(id) + "': its channel's "
                        + (kafka ? "topic" : "address") + " '" + address + "' has parameters,"
                        + " kept as written: replace them with the " + (kafka ? "topic" : "path")
                        + " to read");
            } else if (address.isBlank() || address.contains("{")) {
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
            Map<String, EventPayloadParameterSpec> fields = payload(document, operation, channel,
                    opWhere, errors, warnings, todos == null ? null
                            : message -> todos.add("event source '" + name + "': " + message));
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
                if (source.getEventId() == null && todos != null) {
                    source.setEventId(EVENT_ID_PLACEHOLDER);
                    todos.add("event source '" + source.getName() + "': AsyncAPI gives no event"
                            + " ID, which a WebSocket source needs: replace eventId "
                            + EVENT_ID_PLACEHOLDER + " with the JSONPath or CEL expression of"
                            + " the field that identifies each message");
                } else if (source.getEventId() == null) {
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
        String baseUri = ("wss".equals(protocol) ? "https://" : "http://") + host + pathname;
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
            List<String> warnings, Consumer<String> todo) {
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
            if (todo != null) {
                todo.accept("its message's payload is in '" + format + "', which this engine"
                        + " does not read: the payload is delivered as is, declare its"
                        + " outputParameters by hand");
                return Map.of();
            }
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

    /**
     * {@code text} with each server variable {@code {name}} as the binding
     * {@code {{NAME}}}, reporting each one, with its default and its values when the document
     * gives them: once per binding, across the calls that share {@code bindings} (by binding,
     * the variable it was first written for), and naming the variables that share one.
     */
    static String bindVariables(String text, JsonNode document, JsonNode server,
            String serverName,
            Map<String, String> bindings, List<String> todos) {
        Matcher matcher = VARIABLE.matcher(text);
        StringBuilder bound = new StringBuilder();
        while (matcher.find()) {
            String variable = matcher.group(1);
            String binding = variable.replaceAll("([a-z0-9])([A-Z])", "$1_$2")
                    .replaceAll("[^A-Za-z0-9]+", "_").toUpperCase(Locale.ROOT);
            matcher.appendReplacement(bound, Matcher.quoteReplacement("{{" + binding + "}}"));
            String first = bindings.putIfAbsent(binding, variable);
            if (first != null) {
                if (!first.equals(variable)) {
                    todos.add("server '" + serverName + "': variables '" + first + "' and '"
                            + variable + "' are both written as the binding {{" + binding
                            + "}}: rename one if they differ");
                }
                continue;
            }
            // A variable may be a $ref, to components.serverVariables
            JsonNode declared = server.path("variables").path(variable);
            if (!declared.isMissingNode()) {
                declared = resolve(document, declared, "", new ArrayList<>());
                if (declared == null) {
                    declared = server.path("variables").path(variable);
                }
            }
            StringBuilder todo = new StringBuilder("server '" + serverName + "': variable '"
                    + variable + "' is written as the binding {{" + binding + "}}: provide it"
                    + " through binds (capability.binds, or a binds file the capability"
                    + " imports)");
            String fallback = declared.path("default").asString("");
            if (!fallback.isEmpty()) {
                todo.append(" (default '").append(fallback).append("')");
            }
            if (declared.path("enum").isArray() && !declared.path("enum").isEmpty()) {
                List<String> values = new ArrayList<>();
                declared.path("enum").forEach(value -> values.add(value.asString("")));
                todo.append(" (one of ").append(String.join(", ", values)).append(")");
            }
            todos.add(todo.toString());
        }
        matcher.appendTail(bound);
        return bound.toString();
    }

    /** {@code publishPositionReported} as {@code publish-position-reported}. */
    static String kebab(String id) {
        String spaced = id.replaceAll("([a-z0-9])([A-Z])", "$1-$2")
                .replaceAll("[^A-Za-z0-9]+", "-");
        String kebab = spaced.toLowerCase(Locale.ROOT).replaceAll("^-+|-+$", "");
        return kebab.isEmpty() ? "operation" : kebab;
    }
}
