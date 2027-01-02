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
package io.ikanos.client.kafka;

import java.nio.charset.StandardCharsets;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import org.apache.kafka.clients.producer.ProducerRecord;
import com.samskivert.mustache.Mustache;
import io.ikanos.engine.consumes.ConsumedOperationView;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.consumes.kafka.KafkaOperationSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.validation.CallerRoot;
import io.ikanos.validation.GuardNames;
import io.ikanos.validation.JsonBodyMarkers;
import io.ikanos.validation.Templates;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

/**
 * One publishing operation of a {@link KafkaClientAdapter}, checked when the adapter is built, and
 * the record each call makes of it.
 *
 * <p>The key, the headers and the value are templates of the declared inputs, the bindings and the
 * caller's claims only: any other name is refused at load, so a misspelled input cannot publish
 * an empty field (a name inside a section is optional, and may be unknown). So is what would
 * publish every value it holds: a whole bind namespace, in a section too, a section opened on
 * one, {@code {{.}}} where it may be the whole scope, or {@code {{entrySet}}}. A block tag is
 * refused too, since its content is not checked. The topic is resolved from the bindings
 * once: a caller never chooses it.</p>
 */
final class KafkaOperation {

    /** What Kafka accepts as a topic name ({@code org.apache.kafka.common.internals.Topic}). */
    private static final Pattern TOPIC = Pattern.compile("[a-zA-Z0-9._-]{1,249}");

    /** The input types whose section reads the input itself: a boolean keeps the outer scope. */
    private static final Set<String> OWN_SCOPE =
            Set.of("string", "number", "integer", "object", "array");

    /** The name JMustache answers on any map, with its entries. */
    private static final String ENTRY_SET = "entrySet";

    private static final ObjectMapper JSON = IkanosMappers.json();

    private final KafkaOperationSpec spec;
    private final String where;
    private final String topic;
    private final Map<String, Object> bindings;
    private final ConsumedOperationView view;

    /**
     * @param namespace the adapter's namespace
     * @param spec the operation as declared
     * @param topic its topic, resolved from the bindings
     * @param bindings the capability's bindings, may be null
     * @throws IllegalArgumentException when the operation cannot make a record
     */
    KafkaOperation(String namespace, KafkaOperationSpec spec, String topic,
            Map<String, Object> bindings) {
        this.spec = spec;
        this.where = "Kafka operation " + namespace + "." + spec.getName();
        this.topic = topic;
        this.bindings = bindings != null ? bindings : Map.of();
        this.view = ConsumedOperationView.of(spec, null, null);
        check();
    }

    private void check() {
        if (topic == null || !TOPIC.matcher(topic).matches() || ".".equals(topic)
                || "..".equals(topic)) {
            throw new IllegalArgumentException(where + " needs a topic of 1 to 249 letters,"
                    + " digits, '.', '_' and '-'");
        }
        boolean tombstone = spec.publishesTombstone();
        if (tombstone == (spec.getValue() != null)) {
            throw new IllegalArgumentException(where
                    + " requires exactly one of value and tombstone: true");
        }
        if (tombstone && spec.getKey() == null) {
            throw new IllegalArgumentException(where + " publishes a tombstone, which needs the"
                    + " key of the records it deletes");
        }
        if (!(spec.getValue() == null || spec.getValue() instanceof String || !isText())) {
            throw new IllegalArgumentException(where + " declares valueFormat: string, whose"
                    + " value is one template, not an object or a list");
        }
        Set<String> inputs = new HashSet<>();
        for (InputParameterSpec input : spec.getInputParameters()) {
            inputs.add(input.getName());
        }
        checkTemplate("key", spec.getKey(), inputs);
        spec.getHeaders().forEach((name, template) -> checkTemplate("header '" + name + "'",
                template, inputs));
        checkValue(spec.getValue(), inputs);
        if (spec.getValue() instanceof Map<?, ?> || spec.getValue() instanceof Collection<?>) {
            // As the call resolves them, on the inputs and the bindings together
            Set<String> names = new HashSet<>(inputs);
            names.addAll(bindings.keySet());
            for (String condition : JsonBodyMarkers.conditions(spec.getValue())) {
                String head = GuardNames.head(condition);
                if (Templates.CALLER_ROOT.equals(head)) {
                    continue;
                }
                List<String> matches = GuardNames.matches(names, head);
                if (matches.size() > 1) {
                    throw new IllegalArgumentException(where + " value has '"
                            + JsonBodyMarkers.ONLY_IF + ": " + condition + "', but "
                            + GuardNames.ambiguityError(head, matches));
                }
                if (matches.isEmpty()) {
                    throw undeclared("value", List.of(condition));
                }
            }
        }
    }

    private void checkValue(Object value, Set<String> inputs) {
        if (value instanceof String template) {
            checkTemplate("value", template, inputs);
        } else if (value instanceof Map<?, ?> map) {
            map.forEach((name, member) -> {
                checkTemplate("value", String.valueOf(name), inputs);
                checkValue(member, inputs);
            });
        } else if (value instanceof Collection<?> items) {
            items.forEach(item -> checkValue(item, inputs));
        }
    }

    private void checkTemplate(String field, String template, Set<String> inputs) {
        String error = Templates.templateError(template);
        if (error != null) {
            throw new IllegalArgumentException(where + " " + field
                    + " is not a valid template: " + error);
        }
        checkTags(field, template);
        // An input hides the binding of its name, and is only known at the call
        Map<String, Object> bound = new HashMap<>(bindings);
        bound.keySet().removeAll(inputs);
        List<String> unknown = Templates.unresolvedVariables(template, bound).stream()
                .filter(name -> !inputs.contains(GuardNames.head(name))
                        && !Templates.CALLER_ROOT.equals(GuardNames.head(name)))
                .toList();
        if (!unknown.isEmpty()) {
            throw undeclared(field, unknown);
        }
        List<String> namespaces = wholeNamespaces(template, bound);
        if (!namespaces.isEmpty()) {
            throw new IllegalArgumentException(where + " " + field + " "
                    + Templates.describeNamespaceVariables(namespaces));
        }
        if (rendersEverything(template)) {
            throw new IllegalArgumentException(where + " " + field + " uses {{.}} or {{this}},"
                    + " which may hold every input and binding there: name one of them, or use it"
                    + " in a section on an input declared with a type other than boolean, such as"
                    + " {{#order}}{{#items}}{{.}}{{/items}}{{/order}}");
        }
    }

    /**
     * Refuses the tags that would pass the checks on names, or fail every call. JMustache reads
     * {@code entrySet} on a map without that key as all its entries, so it is refused as any step
     * of a name: an input may be absent, or keep the outer scope in a section. It renders a block
     * tag, {@code {{$name}}...{{/name}}}, in place, but its visitors skip the content; a block
     * only serves template inheritance, which has no use here. A partial or parent tag names
     * another template, and there is none to load.
     */
    private void checkTags(String field, String template) {
        visit(template, new TagVisitor() {
            @Override
            public void visitVariable(String name) {
                for (String step : name.split("\\.")) {
                    if (ENTRY_SET.equals(step.trim())) {
                        throw new IllegalArgumentException(where + " " + field + " uses "
                                + ENTRY_SET + ", which reads every entry of a map: name each"
                                + " value to publish");
                    }
                }
            }

            @Override
            public boolean visitSection(String name) {
                visitVariable(name);
                return true;
            }

            @Override
            public boolean visitBlock(String name) {
                throw new IllegalArgumentException(where + " " + field + " uses a block tag, {{$"
                        + name.trim() + "}}, which is not supported: write its content directly");
            }

            @Override
            public boolean visitInclude(String name) {
                throw noOtherTemplate(">", name);
            }

            @Override
            public boolean visitParent(String name) {
                throw noOtherTemplate("<", name);
            }

            private IllegalArgumentException noOtherTemplate(String sign, String name) {
                return new IllegalArgumentException(where + " " + field + " includes another"
                        + " template, {{" + sign + name.trim() + "}}, which is not supported:"
                        + " write its content directly");
            }
        });
    }

    /**
     * Whether {@code {{.}}} or {@code {{this}}} is used where it may be every value of the call:
     * outside a section, or in one that keeps the outer scope, as an inverted section and one on
     * {@code true} do. Only a section on an input declared with another type is known to have its
     * own scope: a member of an input, a binding, a claim or an input without a type may be
     * {@code true}.
     */
    private boolean rendersEverything(String template) {
        boolean[] found = new boolean[1];
        visit(template, new TagVisitor() {
            @Override
            public void visitVariable(String name) {
                found[0] |= isCurrentScope(name);
            }

            @Override
            public boolean visitSection(String name) {
                found[0] |= isCurrentScope(name);
                return spec.getInputParameters().stream().noneMatch(input ->
                        name.trim().equals(input.getName()) && input.getType() != null
                                && OWN_SCOPE.contains(input.getType().toLowerCase(Locale.ROOT)));
            }
        });
        return found[0];
    }

    /**
     * The whole bind namespaces a template reads, as a variable or as a section, in which
     * {@code {{.}}} is every value the namespace holds. Those inside a section are listed too.
     */
    private static List<String> wholeNamespaces(String template, Map<String, Object> bound) {
        Set<String> found = new LinkedHashSet<>();
        visit(template, new TagVisitor() {
            @Override
            public void visitVariable(String name) {
                // Inside a section, the current scope is its value: see rendersEverything
                if (!isCurrentScope(name)
                        && Templates.lookupVariable(name, bound) instanceof Map) {
                    found.add(name);
                }
            }

            @Override
            public boolean visitSection(String name) {
                visitVariable(name);
                return true;
            }
        });
        return List.copyOf(found);
    }

    private static boolean isCurrentScope(String name) {
        return ".".equals(name.trim()) || "this".equals(name.trim());
    }

    private static void visit(String template, Mustache.Visitor visitor) {
        if (template != null && template.contains("{{")) {
            Templates.compileTemplate(template).visit(visitor);
        }
    }

    /** Visits the tags of a template, nested ones included, and does nothing. */
    private static class TagVisitor implements Mustache.Visitor {

        @Override
        public void visitText(String text) {
            // literal text holds no tag
        }

        @Override
        public void visitVariable(String name) {
            // nothing by default
        }

        @Override
        public boolean visitInclude(String name) {
            return false;
        }

        @Override
        public boolean visitSection(String name) {
            return true;
        }

        @Override
        public boolean visitInvertedSection(String name) {
            return true;
        }
    }

    private IllegalArgumentException undeclared(String field, List<String> names) {
        return new IllegalArgumentException(where + " " + field + " uses " + names
                + ", which matches no declared input or binding");
    }

    String name() {
        return spec.getName();
    }

    String topic() {
        return topic;
    }

    ConsumedOperationView view() {
        return view;
    }

    private boolean isText() {
        return KafkaOperationSpec.STRING.equals(spec.getValueFormat());
    }

    /**
     * The record one call publishes.
     *
     * @param parameters the call's parameters, may be null
     * @return the record, without the trace context
     * @throws IllegalArgumentException when a required input is missing or has another type, the
     *         key is empty, or the value is not JSON; the message holds no caller value. A
     *         {@code CallerClaimMissingException} when the caller has no value for a claim
     */
    ProducerRecord<byte[], byte[]> record(Map<String, Object> parameters) {
        Map<String, Object> scope = scope(parameters != null ? parameters : Map.of());
        ProducerRecord<byte[], byte[]> record =
                new ProducerRecord<>(topic, key(scope), value(scope));
        spec.getHeaders().forEach((name, template) -> {
            // A caller claim is never optional (#998)
            Templates.requireCallerValues(template, scope);
            // As an absent member of the value: a header an optional input leaves without its
            // value is not sent, rather than sent half empty
            if (Templates.unresolvedVariables(template, scope).isEmpty()) {
                record.headers().add(name, utf8(render(template, scope)));
            }
        });
        return record;
    }

    /** The bindings, the caller's claims and the declared inputs, nothing else. */
    private Map<String, Object> scope(Map<String, Object> parameters) {
        Map<String, Object> scope = new HashMap<>(bindings);
        if (parameters.get(Templates.CALLER_ROOT) instanceof CallerRoot caller) {
            scope.put(Templates.CALLER_ROOT, caller);
        }
        for (InputParameterSpec input : spec.getInputParameters()) {
            Object value = parameters.get(input.getName());
            if (value instanceof CallerRoot) {
                // The caller root is no call parameter: an input named after it is absent, as
                // for a SQL procedure (#998)
                value = null;
            }
            if (value == null) {
                if (input.isRequiredOrDefault(true)) {
                    throw new IllegalArgumentException("Missing required input '"
                            + input.getName() + "' for " + where);
                }
                scope.remove(input.getName());
                continue;
            }
            if (value instanceof String text) {
                value = Resolver.typedScalar(input, text, JSON);
            }
            scope.put(input.getName(), Resolver.requireDeclaredInputType(input, value));
        }
        return scope;
    }

    private byte[] key(Map<String, Object> scope) {
        if (spec.getKey() == null) {
            return null;
        }
        requireAll("key", spec.getKey(), scope);
        String key = render(spec.getKey(), scope);
        if (key.isEmpty()) {
            // Every such record would go to one partition, and a compacted topic keep only one
            throw new IllegalArgumentException("The key of " + where + " is empty");
        }
        return utf8(key);
    }

    private byte[] value(Map<String, Object> scope) {
        Object value = spec.getValue();
        if (value == null) {
            return null;
        }
        if (!(value instanceof String template)) {
            return JSON.writeValueAsBytes(Templates.resolveJsonData(value, scope));
        }
        requireAll("value", template, scope);
        if (isText()) {
            return utf8(render(template, scope));
        }
        String json = Templates.resolveJsonTemplate(template, scope);
        try {
            JsonNode parsed = JSON.readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(json);
            if (parsed == null || parsed.isMissingNode()) {
                throw new IllegalArgumentException("The value of " + where + " is empty");
            }
        } catch (JacksonException e) {
            // Without the cause, whose message quotes the value
            throw new IllegalArgumentException("The value of " + where + " is not valid JSON");
        }
        return utf8(json);
    }

    private void requireAll(String field, String template, Map<String, Object> scope) {
        Templates.requireCallerValues(template, scope);
        List<String> missing = Templates.unresolvedVariables(template, scope);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Unresolved template parameters in the " + field
                    + " of " + where + ": " + missing);
        }
    }

    private static String render(String template, Map<String, Object> scope) {
        return Templates.resolveMustacheTemplate(template, scope);
    }

    private static byte[] utf8(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }
}
