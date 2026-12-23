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
package io.ikanos.engine.events;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import io.ikanos.engine.exposes.mcp.McpServerAdapter;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InfoSpec;
import io.ikanos.spec.events.EventContractSpec;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.control.ControlServerSpec;
import io.ikanos.spec.exposes.control.DurabilitySpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.EventCompatibility;
import io.ikanos.validation.EventSchemas;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

/**
 * The AsyncAPI 3.1 document of a capability's exposed events (plan item 27): one server per MCP
 * adapter that serves events, and per exposed event one channel, one message (its payload is the
 * event's {@code data}, with the schema {@code events/list} gives) and one {@code send}
 * operation. What AsyncAPI has no field for goes in a proposed {@code mcp} binding: the server's
 * extension and protocol version, the channel's subscription arguments ({@code inputSchema}),
 * the operation's delivery modes, and the message's envelope and webhook headers. The contract's
 * kind and version go in {@code x-ikanos-contract}. The binding is a draft of this project
 * ({@value #BINDING_VERSION}), documented in {@code ikanos-docs/asyncapi-mcp-binding.md}.
 */
public final class AsyncApiExport {

    /** The AsyncAPI version of the document. */
    public static final String ASYNCAPI_VERSION = "3.1.0";
    /** The version of the draft {@code mcp} binding. */
    public static final String BINDING_VERSION = "0.1.0";
    /** The MCP Events extension (SEP-3415). */
    static final String EXTENSION = "io.modelcontextprotocol/events";
    /** The MCP protocol version that carries extensions. */
    static final String PROTOCOL_VERSION = "2026-07-28";

    private static final ObjectMapper JSON = IkanosMappers.json();

    private AsyncApiExport() {
    }

    /**
     * The AsyncAPI document of the exposed events of {@code spec}, or of the MCP adapter of
     * namespace {@code adapter} only.
     *
     * @throws IllegalArgumentException when no MCP adapter (of that namespace) exposes events
     */
    public static ObjectNode build(IkanosSpec spec, String adapter) {
        Map<String, EventContractSpec> contracts = contracts(spec);
        List<String> modes = modes(spec);

        ObjectNode document = JSON.createObjectNode();
        document.put("asyncapi", ASYNCAPI_VERSION);
        ObjectNode info = document.putObject("info");
        InfoSpec infoSpec = spec.getInfo();
        info.put("title", infoSpec != null && infoSpec.getTitle() != null ? infoSpec.getTitle()
                : "Ikanos capability");
        info.put("version", infoSpec != null && infoSpec.getVersion() != null
                ? infoSpec.getVersion() : "0.0.0");
        if (infoSpec != null && infoSpec.getDescription() != null) {
            info.put("description", infoSpec.getDescription());
        }
        document.put("defaultContentType", "application/json");
        ObjectNode servers = document.putObject("servers");
        ObjectNode channels = document.putObject("channels");
        ObjectNode operations = document.putObject("operations");
        ObjectNode messages = document.putObject("components").putObject("messages");

        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (!(server instanceof McpServerSpec mcp) || mcp.getEvents() == null
                    || mcp.getEvents().isEmpty()
                    || (adapter != null && !adapter.equals(mcp.getNamespace()))) {
                continue;
            }
            servers.set(mcp.getNamespace(), server(mcp));
            mcp.getEvents().forEach((key, event) -> {
                String name = mcp.getNamespace() + "." + key;
                EventContractSpec contract = event.getRef() == null ? null
                        : contracts.get(event.getRef());
                messages.set(name, message(name, event, contract));
                channels.set(name, channel(name, mcp.getNamespace(), event));
                operations.set(name, operation(name, modes));
            });
        }
        if (servers.isEmpty()) {
            throw new IllegalArgumentException(adapter == null
                    ? "No MCP adapter of this capability exposes events"
                    : "No MCP adapter of namespace '" + adapter + "' exposes events");
        }
        return document;
    }

    /**
     * Warnings for the exposed events of {@code spec} (of the MCP adapter of namespace
     * {@code adapter} only, when given) whose {@code ref} names a contract the document does not
     * declare, such as one of an imported aggregate that the engine resolves at load time: their
     * message has an open payload and no contract kind, and a version only when the exposed event
     * declares one.
     */
    public static List<String> unresolved(IkanosSpec spec, String adapter) {
        Map<String, EventContractSpec> contracts = contracts(spec);
        List<String> warnings = new ArrayList<>();
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (!(server instanceof McpServerSpec mcp) || mcp.getEvents() == null
                    || (adapter != null && !adapter.equals(mcp.getNamespace()))) {
                continue;
            }
            mcp.getEvents().forEach((key, event) -> {
                if (event.getRef() != null && !contracts.containsKey(event.getRef())) {
                    warnings.add("exposed event '" + mcp.getNamespace() + "." + key
                            + "' serves contract '" + event.getRef() + "', which is not declared"
                            + " in the document: its payload is exported as an open object, without the"
                            + " contract's kind or version");
                }
            });
        }
        return warnings;
    }

    private static Map<String, EventContractSpec> contracts(IkanosSpec spec) {
        Map<String, EventContractSpec> contracts = new LinkedHashMap<>();
        spec.getCapability().getAggregates().values().forEach(aggregate -> aggregate.getEvents()
                .forEach((key, contract) -> contracts.put(aggregate.getNamespace() + "." + key,
                        contract)));
        return contracts;
    }

    /**
     * The delivery modes the engine offers: poll and push (a stream) always, webhooks on a
     * durable store only ({@code local}, {@code distributed}).
     */
    static List<String> modes(IkanosSpec spec) {
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (server instanceof ControlServerSpec control && control.getDurability() != null) {
                String mode = control.getDurability().effectiveMode();
                if (DurabilitySpec.MODE_LOCAL.equals(mode)
                        || DurabilitySpec.MODE_DISTRIBUTED.equals(mode)) {
                    return List.of("poll", "push", "webhook");
                }
            }
        }
        return List.of("poll", "push");
    }

    private static ObjectNode server(McpServerSpec mcp) {
        ObjectNode server = JSON.createObjectNode();
        if (mcp.isStdio()) {
            server.put("host", "stdio");
            server.put("description", "Served over the standard input and output of the"
                    + " capability's process");
        } else {
            server.put("host", (mcp.getAddress() == null ? "localhost" : mcp.getAddress()) + ":"
                    + mcp.getPort());
            if (mcp.getPath() != null) {
                server.put("pathname", mcp.getPath());
            }
        }
        server.put("protocol", "mcp");
        server.put("protocolVersion", PROTOCOL_VERSION);
        if (mcp.getDescription() != null) {
            server.put("description", mcp.getDescription());
        }
        ObjectNode binding = server.putObject("bindings").putObject("mcp");
        binding.put("extension", EXTENSION);
        binding.put("protocolVersion", PROTOCOL_VERSION);
        binding.put("bindingVersion", BINDING_VERSION);
        return server;
    }

    private static ObjectNode channel(String name, String namespace, McpExposedEventSpec event) {
        ObjectNode channel = JSON.createObjectNode();
        channel.put("address", name);
        if (event.getDescription() != null) {
            channel.put("description", event.getDescription());
        }
        channel.putObject("messages").putObject(name).put("$ref",
                "#/components/messages/" + escape(name));
        channel.putArray("servers").addObject().put("$ref", "#/servers/" + escape(namespace));
        ObjectNode binding = channel.putObject("bindings").putObject("mcp");
        binding.set("arguments", JSON.valueToTree(McpServerAdapter.inputSchemaOf(
                ServedEvent.named(event.getInputParameters()))));
        if (!event.getScopes().isEmpty()) {
            ArrayNode scopes = binding.putArray("scopes");
            event.getScopes().forEach(scopes::add);
        }
        binding.put("bindingVersion", BINDING_VERSION);
        return channel;
    }

    private static ObjectNode operation(String name, List<String> modes) {
        ObjectNode operation = JSON.createObjectNode();
        operation.put("action", "send");
        operation.putObject("channel").put("$ref", "#/channels/" + escape(name));
        operation.putArray("messages").addObject().put("$ref",
                "#/channels/" + escape(name) + "/messages/" + escape(name));
        ObjectNode binding = operation.putObject("bindings").putObject("mcp");
        ArrayNode deliveryModes = binding.putArray("deliveryModes");
        modes.forEach(deliveryModes::add);
        binding.put("bindingVersion", BINDING_VERSION);
        return operation;
    }

    private static ObjectNode message(String name, McpExposedEventSpec event,
            EventContractSpec contract) {
        ObjectNode message = JSON.createObjectNode();
        message.put("name", name);
        String description = event.getDescription() != null ? event.getDescription()
                : contract != null ? contract.getDescription() : null;
        if (description != null) {
            message.put("summary", description);
        }
        message.put("contentType", "application/json");
        Map<String, EventPayloadParameterSpec> payload = contract != null
                ? contract.getOutputParameters() : event.getOutputParameters();
        message.set("payload", JSON.valueToTree(EventSchemas.payloadSchema(payload)));
        ObjectNode binding = message.putObject("bindings").putObject("mcp");
        ObjectNode envelope = binding.putObject("envelope");
        envelope.put("type", "object");
        envelope.putArray("required").add("eventId").add("name").add("timestamp").add("data");
        ObjectNode fields = envelope.putObject("properties");
        fields.putObject("eventId").put("type", "string");
        fields.putObject("name").put("type", "string").put("const", name);
        fields.putObject("timestamp").put("type", "string").put("format", "date-time");
        fields.putObject("data").put("$ref", "#/components/messages/" + escape(name)
                + "/payload");
        fields.putObject("_meta").put("type", "object");
        ArrayNode headers = binding.putArray("webhookHeaders");
        headers.add("webhook-id").add("webhook-timestamp").add("webhook-signature")
                .add("X-MCP-Subscription-Id");
        binding.put("bindingVersion", BINDING_VERSION);
        ObjectNode extension = message.putObject("x-ikanos-contract");
        if (event.getRef() != null) {
            extension.put("ref", event.getRef());
            if (contract != null) {
                extension.put("kind", contract.getKind() == null
                        ? EventContractSpec.DEFAULT_KIND : contract.getKind());
            }
        } else {
            extension.put("source", event.getSource());
        }
        String version = EventCompatibility.versionOf(event, contract == null ? Map.of()
                : Map.of(event.getRef(), contract));
        if (version != null) {
            extension.put("version", version);
        }
        return message;
    }

    /** A name as a JSON Pointer token. */
    static String escape(String name) {
        return name.replace("~", "~0").replace("/", "~1");
    }
}
