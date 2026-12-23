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

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.aggregates.AggregateSpec;
import io.ikanos.spec.events.EventContractSpec;
import io.ikanos.spec.events.EventPayloadParameterSpec;
import io.ikanos.spec.events.McpExposedEventSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * Whether an event type changed compatibly (plan items 26 and 32). SEP-3415 puts no version on
 * the wire: a type evolves additively, and a breaking change ends its subscriptions with
 * {@code schema_changed}. The comparison reads two JSON Schemas, as {@code events/list} gives
 * them, in one of two directions:
 *
 * <ul>
 * <li>a payload ({@link Direction#PAYLOAD}) is read by subscribers: removing a field, changing
 * its type, making a required field optional, opening a typed field, or widening an enum breaks
 * them; adding a field, or making an optional one required, does not;</li>
 * <li>the subscription arguments ({@link Direction#INPUT}) are written by subscribers: removing
 * an input, changing its type, typing an untyped one, adding a required input, making an optional
 * one required, or narrowing an enum breaks them; adding an optional input, or making a required
 * one optional, does not.</li>
 * </ul>
 *
 * <p>{@link #lint} compares a capability with its previous release under the rule
 * {@value #RULE}; the engine compares the schemas a stored webhook subscription was made against
 * with the current ones each time a replica takes it up for delivery. Neither reads the version
 * at run time: it only tells the lint whether a breaking change was announced.
 */
public final class EventCompatibility {

    /** The rule id of the lint. */
    public static final String RULE = "ikanos-event-contract-compatible";

    private static final Pattern VERSION =
            Pattern.compile("(0|[1-9][0-9]*)(\\.(0|[1-9][0-9]*)){0,2}");
    private static final ObjectMapper JSON = IkanosMappers.json();

    /** Which side writes what the schema describes. */
    public enum Direction {
        /** Written by the capability, read by subscribers. */
        PAYLOAD,
        /** Written by subscribers, read by the capability. */
        INPUT
    }

    /** One breaking change, at a JSON path below the schema's root such as {@code $.imo}. */
    public record Change(String path, String message) {

        @Override
        public String toString() {
            return path + ": " + message;
        }
    }

    /** What the lint found: errors fail the validation, warnings do not. */
    public record Findings(List<String> errors, List<String> warnings) {

        public Findings {
            errors = List.copyOf(errors);
            warnings = List.copyOf(warnings);
        }
    }

    private EventCompatibility() {
    }

    /** The breaking changes from {@code before} to {@code after}, two JSON Schemas. */
    public static List<Change> breaking(JsonNode before, JsonNode after, Direction direction) {
        List<Change> changes = new ArrayList<>();
        compare("$", before == null ? JSON.createObjectNode() : before,
                after == null ? JSON.createObjectNode() : after, direction, changes);
        return changes;
    }

    private static void compare(String path, JsonNode before, JsonNode after, Direction direction,
            List<Change> changes) {
        String beforeType = text(before, "type");
        String afterType = text(after, "type");
        if (beforeType != null && afterType != null && !beforeType.equals(afterType)) {
            changes.add(new Change(path, "type changed from " + beforeType + " to " + afterType));
            return;
        }
        if (beforeType == null && afterType != null && direction == Direction.INPUT) {
            changes.add(new Change(path, "an untyped input is now " + afterType));
        }
        if (beforeType != null && afterType == null && direction == Direction.PAYLOAD) {
            changes.add(new Change(path, "a " + beforeType + " field is now untyped"));
        }
        compareEnums(path, before.get("enum"), after.get("enum"), direction, changes);
        JsonNode beforeItems = before.get("items");
        JsonNode afterItems = after.get("items");
        if (beforeItems != null && afterItems != null) {
            compare(path + "[]", beforeItems, afterItems, direction, changes);
        }
        compareProperties(path, before, after, direction, changes);
    }

    private static void compareEnums(String path, JsonNode before, JsonNode after,
            Direction direction, List<Change> changes) {
        Set<String> beforeValues = values(before);
        Set<String> afterValues = values(after);
        if (direction == Direction.INPUT) {
            // A value a subscriber could send is refused now
            if (afterValues != null && (beforeValues == null
                    || !afterValues.containsAll(beforeValues))) {
                changes.add(new Change(path, "the accepted values narrowed"));
            }
        } else if (beforeValues != null && (afterValues == null
                || !beforeValues.containsAll(afterValues))) {
            // A value a subscriber does not expect can come now
            changes.add(new Change(path, "the possible values widened"));
        }
    }

    private static void compareProperties(String path, JsonNode before, JsonNode after,
            Direction direction, List<Change> changes) {
        JsonNode beforeProperties = before.get("properties");
        JsonNode afterProperties = after.get("properties");
        Set<String> beforeRequired = names(before.get("required"));
        Set<String> afterRequired = names(after.get("required"));
        if (beforeProperties != null && beforeProperties.isObject()) {
            for (String name : beforeProperties.propertyNames()) {
                String at = path + "." + name;
                JsonNode afterProperty = afterProperties == null ? null : afterProperties.get(name);
                if (afterProperty == null) {
                    changes.add(new Change(at, direction == Direction.PAYLOAD ? "field removed"
                            : "input removed"));
                    continue;
                }
                boolean wasRequired = beforeRequired.contains(name);
                boolean isRequired = afterRequired.contains(name);
                if (direction == Direction.PAYLOAD && wasRequired && !isRequired) {
                    changes.add(new Change(at, "a required field is now optional"));
                } else if (direction == Direction.INPUT && !wasRequired && isRequired) {
                    changes.add(new Change(at, "an optional input is now required"));
                }
                compare(at, beforeProperties.get(name), afterProperty, direction, changes);
            }
        }
        if (direction == Direction.INPUT && afterProperties != null && afterProperties.isObject()) {
            for (String name : afterProperties.propertyNames()) {
                boolean added = beforeProperties == null || beforeProperties.get(name) == null;
                if (added && afterRequired.contains(name)) {
                    changes.add(new Change(path + "." + name, "a required input was added"));
                }
            }
        }
    }

    /**
     * The JSON Schema of the subscription arguments of an exposed event, as {@code events/list}
     * gives it ({@link InputSchemas}); a file input reads as an object.
     */
    public static JsonNode inputSchema(Map<String, InputParameterSpec> inputs) {
        List<InputParameterSpec> named = new ArrayList<>();
        if (inputs != null) {
            inputs.forEach((name, input) -> {
                if (input.getName() == null) {
                    input.setName(name);
                }
                named.add(input);
            });
        }
        return JSON.valueToTree(InputSchemas.forParameters(named,
                file -> Map.of("type", "object")));
    }

    /** The JSON Schema of a payload with {@code fields}, as {@code events/list} gives it. */
    public static JsonNode payloadSchema(Map<String, EventPayloadParameterSpec> fields) {
        return JSON.valueToTree(EventSchemas.payloadSchema(fields));
    }

    /**
     * Compares the event contracts and exposed events of {@code current} with those of
     * {@code baseline}, its previous release. A breaking change is an error unless the major
     * version was raised, then a warning (its subscriptions end with {@code schema_changed});
     * a lowered or invalid version is an error; a removed contract or exposed event is a
     * warning.
     */
    public static Findings lint(IkanosSpec baseline, IkanosSpec current) {
        List<String> errors = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        Map<String, EventContractSpec> beforeContracts = contracts(baseline);
        Map<String, EventContractSpec> afterContracts = contracts(current);
        beforeContracts.forEach((name, before) -> {
            EventContractSpec after = afterContracts.get(name);
            if (after == null) {
                warnings.add(message("event contract '" + name + "' was removed"));
                return;
            }
            judge("event contract '" + name + "'", before.getVersion(), after.getVersion(),
                    breaking(payloadSchema(before.getOutputParameters()),
                            payloadSchema(after.getOutputParameters()), Direction.PAYLOAD),
                    List.of(), errors, warnings);
        });
        Map<String, McpExposedEventSpec> beforeEvents = exposed(baseline);
        Map<String, McpExposedEventSpec> afterEvents = exposed(current);
        beforeEvents.forEach((name, before) -> {
            McpExposedEventSpec after = afterEvents.get(name);
            if (after == null) {
                warnings.add(message("exposed event '" + name + "' was removed: its"
                        + " subscriptions end"));
                return;
            }
            boolean unresolvedBefore = unresolved(before, beforeContracts);
            boolean unresolvedAfter = unresolved(after, afterContracts);
            if (unresolvedBefore || unresolvedAfter) {
                // An imported aggregate's contract is resolved by the engine only
                String ref = unresolvedAfter ? after.getRef() : before.getRef();
                warnings.add(message("exposed event '" + name + "' serves contract '" + ref
                        + "', which is not declared in the "
                        + (unresolvedAfter ? "document" : "baseline")
                        + ": its payload was not checked"));
            }
            judge("exposed event '" + name + "'", versionOf(before, beforeContracts),
                    versionOf(after, afterContracts),
                    unresolvedBefore || unresolvedAfter ? List.of()
                            : breaking(payloadOf(before, beforeContracts),
                                    payloadOf(after, afterContracts), Direction.PAYLOAD),
                    breaking(inputSchema(before.getInputParameters()),
                            inputSchema(after.getInputParameters()), Direction.INPUT),
                    errors, warnings);
        });
        return new Findings(errors, warnings);
    }

    private static void judge(String what, String beforeVersion, String afterVersion,
            List<Change> payload, List<Change> input, List<String> errors,
            List<String> warnings) {
        for (String version : new String[] {beforeVersion, afterVersion}) {
            if (version != null && !VERSION.matcher(version).matches()) {
                errors.add(message(what + " has version '" + version + "', which is not one to"
                        + " three dot-separated numbers"));
                return;
            }
        }
        if (beforeVersion != null && afterVersion != null
                && compareVersions(afterVersion, beforeVersion) < 0) {
            errors.add(message(what + " lowered its version from " + beforeVersion + " to "
                    + afterVersion));
            return;
        }
        if (payload.isEmpty() && input.isEmpty()) {
            return;
        }
        List<String> changes = new ArrayList<>();
        payload.forEach(change -> changes.add("payload " + change));
        input.forEach(change -> changes.add("input " + change));
        String listed = String.join("; ", changes);
        if (majorOf(afterVersion) > majorOf(beforeVersion)) {
            warnings.add(message(what + " changed incompatibly under a new major version ("
                    + listed + "): its webhook subscriptions end with schema_changed when the"
                    + " capability restarts"));
        } else {
            errors.add(message(what + " changed incompatibly (" + listed + ") without raising"
                    + " its major version" + (afterVersion == null ? " (declare `version`)" : "")
                    + "; make the change additive, or raise the major version"));
        }
    }

    private static String message(String text) {
        return "[" + RULE + "] " + text;
    }

    /** The major part of a version, {@code 0} when there is none. */
    static int majorOf(String version) {
        if (version == null) {
            return 0;
        }
        int dot = version.indexOf('.');
        try {
            return Integer.parseInt(dot < 0 ? version : version.substring(0, dot));
        } catch (NumberFormatException e) {
            return 0;
        }
    }

    /** Compares two versions part by part, a missing part reading as {@code 0}. */
    static int compareVersions(String left, String right) {
        String[] a = left.split("\\.");
        String[] b = right.split("\\.");
        for (int i = 0; i < Math.max(a.length, b.length); i++) {
            long x = i < a.length ? Long.parseLong(a[i]) : 0;
            long y = i < b.length ? Long.parseLong(b[i]) : 0;
            if (x != y) {
                return Long.compare(x, y);
            }
        }
        return 0;
    }

    /** The event contracts of a capability, by {@code namespace.contract}. */
    static Map<String, EventContractSpec> contracts(IkanosSpec spec) {
        Map<String, EventContractSpec> contracts = new LinkedHashMap<>();
        if (spec == null || spec.getCapability() == null) {
            return contracts;
        }
        for (AggregateSpec aggregate : spec.getCapability().getAggregates().values()) {
            aggregate.getEvents().forEach((key, contract) ->
                    contracts.put(aggregate.getNamespace() + "." + key, contract));
        }
        return contracts;
    }

    /** The exposed events of a capability, by wire name {@code namespace.key}. */
    static Map<String, McpExposedEventSpec> exposed(IkanosSpec spec) {
        Map<String, McpExposedEventSpec> events = new LinkedHashMap<>();
        if (spec == null || spec.getCapability() == null) {
            return events;
        }
        for (ServerSpec server : spec.getCapability().getExposes()) {
            if (server instanceof McpServerSpec mcp && mcp.getEvents() != null) {
                mcp.getEvents().forEach((key, event) ->
                        events.put(mcp.getNamespace() + "." + key, event));
            }
        }
        return events;
    }

    /** The version of an exposed event: its own, else its contract's. */
    public static String versionOf(McpExposedEventSpec event,
            Map<String, EventContractSpec> contracts) {
        if (event.getVersion() != null || event.getRef() == null) {
            return event.getVersion();
        }
        EventContractSpec contract = contracts.get(event.getRef());
        return contract == null ? null : contract.getVersion();
    }

    /** Whether an exposed event serves a contract the document does not declare. */
    private static boolean unresolved(McpExposedEventSpec event,
            Map<String, EventContractSpec> contracts) {
        return event.getRef() != null && !contracts.containsKey(event.getRef());
    }

    private static JsonNode payloadOf(McpExposedEventSpec event,
            Map<String, EventContractSpec> contracts) {
        if (event.getRef() != null) {
            EventContractSpec contract = contracts.get(event.getRef());
            return payloadSchema(contract == null ? Map.of() : contract.getOutputParameters());
        }
        return payloadSchema(event.getOutputParameters());
    }

    private static String text(JsonNode node, String name) {
        JsonNode value = node == null ? null : node.get(name);
        return value == null || !value.isString() ? null : value.asString();
    }

    private static Set<String> values(JsonNode node) {
        if (node == null || !node.isArray()) {
            return null;
        }
        Set<String> values = new LinkedHashSet<>();
        node.forEach(value -> values.add(value.toString()));
        return values;
    }

    private static Set<String> names(JsonNode node) {
        Set<String> names = new HashSet<>();
        if (node != null && node.isArray()) {
            node.forEach(value -> names.add(value.asString()));
        }
        return names;
    }
}
