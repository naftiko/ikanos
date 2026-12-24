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

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import com.samskivert.mustache.BasicCollector;
import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.MustacheException;
import com.samskivert.mustache.Template;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Mustache-style templates as the engine renders them: rendering, the caller's claims
 * ({@code {{auth.claims...}}}, #998), the checks on a template's variables, and JSON body
 * templates. Moved from the engine's {@code Templates} so that the load-time checks run without
 * the engine (#1280); {@code Resolver} extends it with what needs a request.
 */
public class Templates {

    private static final Logger logger = LoggerFactory.getLogger(Templates.class);

    /**
     * Shared by every template and mapping: a mapper is costly to build, with a cold serializer
     * cache, and a Jackson 3 mapper cannot change once built (#919).
     */
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    /**
     * JMustache default value used when there are no parameters at all: JMustache replaces
     * {@code {{name}}} in a default value with the missing variable's name, so a missing variable
     * is rendered back as {@code {{name}}}. Unescaped and spaced forms ({@code {{{x}}}},
     * {@code {{&x}}}, {@code {{ x }}}) are normalised to {@code {{x}}}. The braces are kept so an
     * exposes-side credential template never collapses to an empty string; to reject a missing
     * required value, call {@link #missingVariables(String, Map)} on the template instead of
     * checking the rendered output.
     */
    private static final String UNRESOLVED_VARIABLE = "{{{{name}}}}";

    /**
     * Resolves a name on a map, a list, an array or an iterator only (an index for the last
     * three), never through reflection on another value (#1461). JMustache's default collector
     * reads the zero-argument methods and the fields of any value, so {@code {{param.length}}}
     * rendered the length of a string and a dotted name could walk from a value into the classes
     * behind it. Every template is rendered from maps, lists and scalars, so nothing an author
     * writes relies on that lookup, and a template that is not the author's (a submitted flow)
     * cannot use it.
     */
    static final Mustache.Collector COLLECTOR = new BasicCollector() {
        @Override
        public <K, V> Map<K, V> createFetcherCache() {
            return new java.util.concurrent.ConcurrentHashMap<>();
        }
    };

    /**
     * A JMustache compiler with the {@link #COLLECTOR}: every template is compiled from here.
     *
     * @return a new compiler, to be configured further
     */
    public static Mustache.Compiler compiler() {
        return Mustache.compiler().withCollector(COLLECTOR);
    }

    /** Utility class: extended by the engine's {@code Resolver} only. */
    protected Templates() {
    }

    /**
     * Resolve Mustache-style templates in a string using provided parameters. Replaces
     * {{paramName}} with the corresponding parameter value from the map using JMustache.
     *
     * <p>Sections are always rendered: {@code {{#x}}...{{/x}}} disappears and
     * {@code {{^x}}...{{/x}}} is kept when {@code x} is absent, even when {@code parameters} is
     * null or empty. A bare variable that is missing renders as an empty string when other
     * parameters are present. When there are no parameters at all, it is rendered back as
     * {@code {{name}}} (unescaped and spaced forms are normalised to that form), so an
     * exposes-side credential template never collapses to an empty string; a string that is not
     * a valid template is then returned unchanged. To reject a missing required value, call
     * {@link #missingVariables(String, Map)} on the template.</p>
     *
     * @param template The template string containing {{...}} placeholders
     * @param parameters Map of parameter names to values for template resolution, may be null
     * @return The rendered template, or {@code null} if {@code template} is null
     */
    public static String resolveMustacheTemplate(String template, Map<String, Object> parameters) {
        return resolveMustacheTemplate(template, parameters, null);
    }

    /**
     * Same as {@link #resolveMustacheTemplate(String, Map)}, with a transformation applied to the
     * text of every value a variable tag renders: top-level parameters, nested paths such as
     * {@code {{step.field}}}, unescaped tags ({@code {{{x}}}}, {@code {{&x}}}) and section items
     * alike. Sections are evaluated on the untransformed values, so a section on a
     * {@code Boolean} behaves exactly as without a transformation. The template's literal text is
     * never transformed. Used, for example, to percent-encode values substituted into a
     * pre-encoded form body. The transformation is not applied when there are no parameters,
     * since no caller value is substituted then.
     *
     * @param template the template string containing {{...}} placeholders
     * @param parameters map of parameter names to values for template resolution, may be null
     * @param valueEncoder transformation of each rendered value, or {@code null} for none
     * @return the rendered template, or {@code null} if {@code template} is null
     */
    public static String resolveMustacheTemplate(String template, Map<String, Object> parameters,
            java.util.function.UnaryOperator<String> valueEncoder) {
        // JSON-serialize non-scalar values so that Mustache substitution produces valid JSON
        // instead of calling toString() (e.g. [CREW-001, CREW-003]): a top-level list here, and a
        // map where it is rendered (wireText), so {{filter.flag}} still reads into the map.
        ObjectMapper jsonMapper = MAPPER;
        return render(template, parameters, val -> {
            if (val instanceof java.util.Collection || val instanceof Object[]) {
                // Written as text here, so the formatter would no longer see the root (#998)
                requireNoCallerRoot(val);
                try {
                    return jsonMapper.writeValueAsString(val);
                } catch (JacksonException e) {
                    // keep the plain value
                }
            }
            return val;
        }, valueEncoder == null ? Templates::wireText
                : value -> valueEncoder.apply(wireText(value)));
    }

    /**
     * Shared rendering behind {@link #resolveMustacheTemplate(String, Map, java.util.function.UnaryOperator)}
     * and {@link #resolveJsonTemplate(String, Map)}, so both follow the same rules for sections,
     * missing variables and empty parameter maps.
     *
     * @param template the template string containing {{...}} placeholders
     * @param parameters map of parameter names to values, may be null
     * @param prepare transformation of each top-level parameter value before rendering
     * @param formatter text written for each rendered value, or {@code null} for
     *        {@code String.valueOf}; never applied when there are no parameters
     * @return the rendered template, or {@code null} if {@code template} is null
     */
    /**
     * Template root holding the caller's validated identity, for example
     * {@code {{auth.claims.sub}}} (#998). The exposed adapters put a {@link CallerRoot} under this
     * name, built from the token they validated, unless an input already uses the name.
     */
    public static final String CALLER_ROOT = "auth";

    /**
     * The reserved part of the caller root: {@code auth.claims}. Only references under it are
     * checked; anything else named {@code auth} (an input, a step, a {@code with} key, a binding)
     * keeps working as before #998.
     */
    public static final String CALLER_CLAIMS = CALLER_ROOT + ".claims";

    /**
     * Fails when {@code template} reads a caller claim ({@code {{auth.claims...}}}) that the
     * parameters do not hold as a non-blank string, a number or a boolean, so a consumed API never
     * receives an empty, partial or whole-object identity (#998). Checked for every template,
     * whatever the parameter, credential or body it renders.
     *
     * <ul>
     * <li>Claims are only read from the engine's {@link CallerRoot}: when an input, a step, a
     * {@code with} key or a binding uses the name {@code auth}, or a dotted key starts with
     * {@code auth.claims} ({@code this} steps skipped, see {@link #shadowsCallerClaims}), reading
     * a claim fails.</li>
     * <li>A claim is read as a single value, {@code {{auth.claims.x}}}, never through a section:
     * not inside another section ({@code {{#x}}...{{/x}}}), where a key {@code auth} of the
     * section's value (a client object, a step output) would be read instead, and not as a section
     * itself ({@code {{#auth.claims...}}}), whose inner names fall back to the other parameters
     * when the claim is missing.</li>
     * <li>Nor relative to a section over the root: when a template has a section named
     * {@code auth}, such as {@code {{#auth}}{{claims.sub}}{{/auth}}}, it may not read
     * {@code claims} anywhere, since such a read skips these checks and falls back to the other
     * parameters when the claim is missing.</li>
     * <li>Nor the root whole: a value or a section named {@code auth}, such as {@code {{auth}}}
     * or {@code {{#auth}}{{.}}{{/auth}}}, would send every claim of the token, so it is refused
     * while {@code auth} is the engine's {@link CallerRoot}. A template that reads no claim is
     * checked for this too.</li>
     * </ul>
     *
     * @throws CallerClaimMissingException naming the missing references
     * @throws IllegalArgumentException when a claim is read inside a section, the root is read
     *         whole, or the name {@code auth} is taken by something else than the caller root
     */
    public static void requireCallerValues(String template, Map<String, Object> parameters) {
        if (!mayReadCallerClaims(template)) {
            requireCallerRootNotWhole(template, parameters);
            return;
        }
        if (readsClaimsRelativeToRoot(template)) {
            throw new IllegalArgumentException("A template reads 'claims' inside a section"
                    + " named '" + CALLER_ROOT + "', which skips the checks on the caller's"
                    + " claims. Read each claim outside any section, such as {{" + CALLER_CLAIMS
                    + ".sub}}");
        }
        requireCallerRootNotWhole(template, parameters);
        CallerTags everywhere = callerTags(template, true);
        if (everywhere.isEmpty()) {
            return;
        }
        if (!everywhere.sections().isEmpty()) {
            throw new IllegalArgumentException("A template uses '" + CALLER_CLAIMS
                    + "' as a section, whose inner names could read other parameters. Read each"
                    + " claim as a value, such as {{" + CALLER_CLAIMS + ".sub}}");
        }
        if (everywhere.size() != callerTags(template, false).size()) {
            throw new IllegalArgumentException("A template reads '" + CALLER_CLAIMS
                    + "' inside a section, where a value of the section could replace it."
                    + " Read it outside any {{#...}} section");
        }
        if (parameters != null && (!(parameters.get(CALLER_ROOT) == null
                || parameters.get(CALLER_ROOT) instanceof CallerRoot)
                || parameters.keySet().stream().anyMatch(Templates::shadowsCallerClaims))) {
            throw new IllegalArgumentException("An input, a step, a 'with' key or a binding uses"
                    + " the name '" + CALLER_ROOT + "', so {{" + CALLER_CLAIMS + "...}} cannot read"
                    + " the caller's validated claims. Rename it");
        }
        List<String> missing = everywhere.variables().stream().distinct()
                .filter(reference -> !isClaimValue(
                        parameters != null ? lookupVariable(reference, parameters) : null))
                .toList();
        if (!missing.isEmpty()) {
            throw new CallerClaimMissingException(missing);
        }
    }

    /**
     * Whether a parameter named {@code key} would be read instead of the caller's claims.
     * JMustache looks a dotted name up whole before it follows the path, so a key such as
     * {@code auth.claims.sub}, {@code this.auth.claims.sub} or {@code auth.this.claims.sub}
     * would replace the claim a template reads under that same name.
     *
     * @param key a parameter name, may be null
     * @return {@code true} when the key, without its {@code this} steps, starts with
     *         {@link #CALLER_CLAIMS}
     */
    public static boolean shadowsCallerClaims(String key) {
        return key != null && canonicalName(key).startsWith(CALLER_CLAIMS);
    }

    /** Name of the claims under {@link #CALLER_ROOT}, as a section over the root reads them. */
    private static final String CLAIMS = "claims";

    /**
     * Whether {@code template} may read a caller claim: it names both {@link #CALLER_ROOT} and
     * {@code claims}, however it reaches them, such as {@code {{auth.claims.sub}}},
     * {@code {{auth.this.claims.sub}}} or a section over the root. A template that does not is
     * never checked by {@link #requireCallerValues}.
     *
     * @param template the template, may be null
     * @return {@code true} when the template may read a caller claim
     */
    public static boolean mayReadCallerClaims(String template) {
        return template != null && template.contains(CALLER_ROOT) && template.contains(CLAIMS);
    }

    /**
     * Whether {@code template} reads a caller claim: a value or a section under
     * {@link #CALLER_CLAIMS}, inside a section too, or {@code claims} relative to a section over
     * the root. Unlike {@link #mayReadCallerClaims}, which only looks for the two names, it parses
     * the template, so text such as a description that mentions both is not counted.
     *
     * @param template the template, may be null
     * @return {@code true} when rendering the template may read a claim of the caller's token
     */
    public static boolean readsCallerClaims(String template) {
        return mayReadCallerClaims(template)
                && (readsClaimsRelativeToRoot(template) || !callerTags(template, true).isEmpty());
    }

    /**
     * The name JMustache reads for {@code name}: trimmed, without the {@code this} steps it skips
     * anywhere in a dotted name, so {@code this.auth.claims.sub} and {@code auth.this.claims.sub}
     * both read {@code auth.claims.sub}. Empty steps are dropped too, so {@code auth.}, which
     * JMustache renders as the root, counts as {@code auth}, and a name such as
     * {@code auth..claims.sub} is checked as the claim it may reach.
     */
    private static String canonicalName(String name) {
        String reference = name.trim();
        if (!reference.contains(THIS) && !reference.contains(".")) {
            return reference;
        }
        return java.util.Arrays.stream(reference.split("\\.", -1))
                .map(String::trim)
                .filter(step -> !step.isEmpty() && !THIS.equals(step))
                .collect(java.util.stream.Collectors.joining("."));
    }

    /** The name JMustache reads as the current context, also as a step of a dotted name. */
    private static final String THIS = "this";

    /**
     * Whether template parameters hold nothing but the caller root: no input, step or binding.
     * The guards that omit a parameter or reject a template with nothing to substitute apply
     * then, as they did before the root was added to every authenticated call (#998).
     */
    public static boolean hasNoInputs(Map<String, Object> parameters) {
        return parameters == null || parameters.isEmpty() || parameters.size() == 1
                && parameters.get(CALLER_ROOT) instanceof CallerRoot;
    }

    /**
     * Whether {@code template} has a section named {@link #CALLER_ROOT} and reads {@code claims}
     * (a value, a path or a section) anywhere: inside that section, it would read the claims
     * relative to the section. JMustache's visitor does not report where a section ends, so a read
     * outside the section counts too.
     */
    private static boolean readsClaimsRelativeToRoot(String template) {
        boolean[] found = new boolean[2];
        try {
            compileTemplate(template).visit(new Mustache.Visitor() {
                @Override
                public void visitText(String text) {
                    // literal text holds no variable
                }

                @Override
                public void visitVariable(String name) {
                    found[1] |= isClaimsReference(name);
                }

                @Override
                public boolean visitInclude(String name) {
                    return false;
                }

                @Override
                public boolean visitSection(String name) {
                    found[0] |= CALLER_ROOT.equals(canonicalName(name));
                    found[1] |= isClaimsReference(name);
                    return true;
                }

                @Override
                public boolean visitInvertedSection(String name) {
                    return visitSection(name);
                }
            });
        } catch (RuntimeException e) {
            logger.debug("Template is not valid Mustache ({})", e.getClass().getSimpleName());
            return false;
        }
        return found[0] && found[1];
    }

    /**
     * Fails when {@code template} reads the engine's {@link CallerRoot} whole, as a value or as a
     * section, which would write out every claim of the caller's token (#998). An inverted
     * section ({@code {{^auth}}}) writes nothing of it and is allowed.
     *
     * @throws IllegalArgumentException when the root is read whole
     */
    private static void requireCallerRootNotWhole(String template,
            Map<String, Object> parameters) {
        if (template == null || !template.contains(CALLER_ROOT) || parameters == null
                || !(parameters.get(CALLER_ROOT) instanceof CallerRoot)) {
            return;
        }
        boolean[] whole = new boolean[1];
        try {
            compileTemplate(template).visit(new Mustache.Visitor() {
                @Override
                public void visitText(String text) {
                    // literal text holds no variable
                }

                @Override
                public void visitVariable(String name) {
                    whole[0] |= CALLER_ROOT.equals(canonicalName(name));
                }

                @Override
                public boolean visitInclude(String name) {
                    return false;
                }

                @Override
                public boolean visitSection(String name) {
                    whole[0] |= CALLER_ROOT.equals(canonicalName(name));
                    return true;
                }

                @Override
                public boolean visitInvertedSection(String name) {
                    return true;
                }
            });
        } catch (RuntimeException e) {
            // Not valid Mustache: rendering reports it on its own
            return;
        }
        if (whole[0]) {
            throw new IllegalArgumentException("A template reads '" + CALLER_ROOT + "' whole,"
                    + " which would send every claim of the caller's token. Read each claim as a"
                    + " value, such as {{" + CALLER_CLAIMS + ".sub}}");
        }
    }

    /**
     * Fails when {@code value}, about to be rendered or passed on as a parameter value, is the
     * engine's {@link CallerRoot} or holds it: in a map, a collection or an array, at any depth
     * (#998). It guards the value rather than the template's names, so the root cannot leave
     * whole however a template reaches it: {@code {{.}}} or {@code {{this}}}, which render every
     * parameter, a name JMustache reads as the root ({@code {{auth.}}}), or a {@code with} alias
     * that copied it under another name.
     *
     * @param value the value, may be null
     * @throws CallerRootExposedException when the value is or holds the caller root
     */
    public static void requireNoCallerRoot(Object value) {
        if (holdsCallerRoot(value, java.util.Collections.newSetFromMap(
                new java.util.IdentityHashMap<>()))) {
            throw new CallerRootExposedException();
        }
    }

    private static boolean holdsCallerRoot(Object value, Set<Object> seen) {
        Object raw = value instanceof JsonValue json ? json.value() : value;
        if (raw instanceof CallerRoot) {
            return true;
        }
        if (raw == null || !(raw instanceof Map || raw instanceof java.util.Collection
                || raw instanceof Object[]) || !seen.add(raw)) {
            return false;
        }
        Iterable<?> elements = raw instanceof Map<?, ?> map ? map.values()
                : raw instanceof java.util.Collection<?> collection ? collection
                        : java.util.Arrays.asList((Object[]) raw);
        for (Object element : elements) {
            if (holdsCallerRoot(element, seen)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isClaimsReference(String name) {
        String reference = canonicalName(name);
        return reference.equals(CLAIMS) || reference.startsWith(CLAIMS + ".");
    }

    private static boolean isClaimValue(Object value) {
        return value instanceof String text ? !text.isBlank()
                : value instanceof Number || value instanceof Boolean;
    }

    private static boolean isCallerClaims(String name) {
        String reference = canonicalName(name);
        return reference.equals(CALLER_CLAIMS) || reference.startsWith(CALLER_CLAIMS + ".");
    }

    /** The caller-claim variables and section names of a template. */
    private record CallerTags(List<String> variables, List<String> sections) {
        boolean isEmpty() {
            return variables.isEmpty() && sections.isEmpty();
        }

        int size() {
            return variables.size() + sections.size();
        }
    }

    /**
     * The tags of {@code template} that read a caller claim, in order: with
     * {@code insideSections}, also the ones inside sections; without, only the top-level ones
     * (a top-level section's own name included).
     */
    private static CallerTags callerTags(String template, boolean insideSections) {
        List<String> variables = new java.util.ArrayList<>();
        List<String> sections = new java.util.ArrayList<>();
        try {
            compileTemplate(template).visit(new Mustache.Visitor() {
                @Override
                public void visitText(String text) {
                    // literal text holds no variable
                }

                @Override
                public void visitVariable(String name) {
                    if (isCallerClaims(name)) {
                        variables.add(canonicalName(name));
                    }
                }

                @Override
                public boolean visitInclude(String name) {
                    return false;
                }

                @Override
                public boolean visitSection(String name) {
                    if (isCallerClaims(name)) {
                        sections.add(canonicalName(name));
                    }
                    return insideSections;
                }

                @Override
                public boolean visitInvertedSection(String name) {
                    return visitSection(name);
                }
            });
        } catch (RuntimeException e) {
            logger.debug("Template is not valid Mustache ({})", e.getClass().getSimpleName());
            return new CallerTags(List.of(), List.of());
        }
        return new CallerTags(variables, sections);
    }

    private static String render(String template, Map<String, Object> parameters,
            java.util.function.UnaryOperator<Object> prepare, Mustache.Formatter formatter) {
        if (template == null) {
            return template;
        }
        requireCallerValues(template, parameters);

        boolean noParameters = parameters == null || parameters.isEmpty();
        // The caller root alone is no input: a missing variable is written back as before (#998)
        boolean noInputs = hasNoInputs(parameters);

        Map<String, Object> serialized = new HashMap<>();
        if (!noParameters) {
            for (Map.Entry<String, Object> entry : parameters.entrySet()) {
                serialized.put(entry.getKey(), prepare.apply(entry.getValue()));
            }
        }

        // escapeHTML(false): JMustache escapes HTML entities by default (e.g. " → &quot;).
        // This is desirable for HTML output, but templates here produce JSON bodies or URI strings —
        // never HTML. Without this, serialized array values like ["CREW-001"] would be rendered
        // as [&quot;CREW-001&quot;], producing invalid JSON.
        //
        // With no parameters at all, sections are still rendered (so an optional part over an
        // absent key disappears, #847), but a bare missing variable is written back as its own
        // {{name}}, so an exposes-side credential template never collapses to an empty string.
        // Required-value checks do not read this leftover: they call missingVariables(...).
        Mustache.Compiler compiler = compiler().escapeHTML(false)
                .defaultValue(noInputs ? UNRESOLVED_VARIABLE : "");
        if (!noParameters) {
            // The formatter runs on every rendered value, whatever its path or tag, and only on
            // rendering: sections still see the original values. It first refuses the caller
            // root, or a value holding it, such as the whole parameter map of {{.}} (#998).
            Mustache.Formatter format = formatter;
            compiler = compiler.withFormatter(value -> {
                requireNoCallerRoot(value);
                return format != null ? format.format(value) : String.valueOf(value);
            });
        }
        if (noInputs) {
            // Nothing can be substituted: a string that is not a valid template (for example a
            // static credential containing "{{}}") is returned as-is, as it was before #847.
            try {
                return compileTemplate(compiler, template).execute(serialized);
            } catch (CallerRootExposedException e) {
                throw e;
            } catch (RuntimeException e) {
                // Log the exception type only: JMustache messages quote tag names, which could
                // echo part of a static credential.
                logger.debug("Template is not valid Mustache ({}); returning it unchanged",
                        e.getClass().getSimpleName());
                return template;
            }
        }
        return compileTemplate(compiler, template).execute(serialized);
    }

    /**
     * A string that is exactly one variable tag: {@code {{x}}}, {@code {{ x }}}, {@code {{{x}}}}
     * or {@code {{&x}}}, where {@code x} is a name or a dotted path.
     */
    private static final java.util.regex.Pattern WHOLE_VALUE_VARIABLE = java.util.regex.Pattern
            .compile("\\{\\{\\s*(?:&\\s*)?([^\\s{}#^/!=>&]+)\\s*\\}\\}"
                    + "|\\{\\{\\{\\s*([^\\s{}]+)\\s*\\}\\}\\}");

    /**
     * Resolve a value that may be a whole-value placeholder (#880). When {@code template} is
     * exactly one variable tag ({@code {{x}}}, {@code {{ x }}}, {@code {{{x}}}}, {@code {{&x}}},
     * dotted paths included), the parameter value itself is returned, so a list, a number or a
     * boolean keeps its type; it is looked up as Mustache would look it up, and {@code null} is
     * returned when it is absent or null, also when there are no parameters at all (a missing
     * value is flagged on the consumed template, see {@link #missingVariables}). Any other
     * template is rendered to text by {@link #resolveMustacheTemplate(String, Map)}.
     *
     * @param template the value, may be null
     * @param parameters map of parameter names to values, may be null
     * @return the parameter value, the rendered text, or {@code null}
     */
    public static Object resolveValue(String template, Map<String, Object> parameters) {
        if (template == null) {
            return null;
        }
        requireCallerValues(template, parameters);
        String name = wholeValueVariable(template);
        if (name == null) {
            return resolveMustacheTemplate(template, parameters);
        }
        if (".".equals(name) || "this".equals(name)) {
            return resolveMustacheTemplate(template, parameters);
        }
        if (parameters == null || parameters.isEmpty()) {
            return null;
        }
        Object value = lookupVariable(name, parameters);
        // Passed on with its type: never the caller root, whatever name reached it (#998)
        requireNoCallerRoot(value);
        return value;
    }

    /**
     * The variable of a whole-value placeholder ({@code {{x}}}, {@code {{ x }}},
     * {@code {{{x}}}}, {@code {{&x}}}, dotted paths included), or {@code null} when
     * {@code template} is not exactly one variable tag.
     */
    protected static String wholeValueVariable(String template) {
        java.util.regex.Matcher matcher = WHOLE_VALUE_VARIABLE.matcher(template);
        if (!matcher.matches()) {
            return null;
        }
        return matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
    }

    /**
     * The value JMustache would render for {@code {{name}}}, before formatting, or {@code null}
     * when it is absent or null. A dotted name such as {@code secrets.CRM_TOKEN} is looked up the
     * way JMustache does, through the nested maps (#942).
     */
    public static Object lookupVariable(String name, Map<String, Object> parameters) {
        Object[] found = new Object[1];
        // No default value: a missing or null variable makes JMustache throw.
        Mustache.Compiler compiler = compiler().withFormatter(value -> {
            found[0] = value;
            return "";
        });
        try {
            compileTemplate(compiler, "{{" + name + "}}").execute(parameters);
        } catch (MustacheException e) {
            return null;
        }
        return found[0];
    }

    /**
     * Compiles a template exactly as {@link #resolveMustacheTemplate(String, Map)} parses it,
     * literal braces before section tags included (#848). Every code path that compiles a
     * consumed template, to render it or only to inspect it, goes through here, so that checking
     * a template and rendering it cannot disagree.
     *
     * @param template the template, not null
     * @return the compiled template
     * @throws com.samskivert.mustache.MustacheException if the template cannot be parsed
     */
    public static Template compileTemplate(String template) {
        return compileTemplate(compiler().escapeHTML(false), template);
    }

    /**
     * Same as {@link #compileTemplate(String)}, with the given compiler settings.
     *
     * @param compiler the compiler to use
     * @param template the template, not null
     * @return the compiled template
     * @throws com.samskivert.mustache.MustacheException if the template cannot be parsed
     */
    public static Template compileTemplate(Mustache.Compiler compiler, String template) {
        return compiler.compile(protectLiteralBraces(template));
    }

    /**
     * Matches a literal "{" written before a section, inverted-section, close or comment tag
     * ({@code {{{#x}}}, {@code {{{^x}}}, {@code {{{/x}}}, {@code {{{!x}}}), including each brace
     * of a run such as {@code {{{{#x}}}. JMustache would otherwise read the brace and the tag as
     * the start of a triple-mustache tag.
     */
    private static final java.util.regex.Pattern BRACE_BEFORE_TAG =
            java.util.regex.Pattern.compile("\\{(?=\\{*\\{\\{[#^/!])");

    /**
     * A literal "{" written with a temporary switch of delimiters: plain template text that needs
     * nothing from the render context, so no parameter can hide it and no value formatter sees it.
     */
    private static final String LITERAL_BRACE = "{{=<% %>=}}{<%={{ }}=%>";

    /**
     * Rewrite every literal "{" written right before a section, inverted-section, close or comment
     * tag as {@link #LITERAL_BRACE} (#848). Unescaped variable tags ({@code {{{x}}}}) are left as
     * they are. A template that sets its own delimiters ({@code {{=...=}}}) is left unchanged:
     * the rewrite assumes the default {@code {{ }}} delimiters.
     */
    static String protectLiteralBraces(String template) {
        if (template == null || !template.contains("{{{") || template.contains("{{=")) {
            return template;
        }
        return BRACE_BEFORE_TAG.matcher(template)
                .replaceAll(java.util.regex.Matcher.quoteReplacement(LITERAL_BRACE));
    }

    /**
     * Lists the top-level variables of a template that have no value in {@code parameters}, in
     * template order (#858). Variables inside a section or an inverted section are not listed:
     * they are optional by construction. For a dotted variable ({@code {{step.id}}}) only the
     * first segment is checked. Checking the template, rather than scanning the rendered output
     * for leftover braces, lets a caller value contain {@code {{...}}} as plain data.
     *
     * <p>An invalid template (for example {@code {{#a}}unclosed}) yields an empty list. This is
     * deliberate: a malformed template is an authoring error, not caller data. With parameters,
     * rendering it fails on its own; with no parameters at all,
     * {@link #resolveMustacheTemplate(String, Map)} returns it unchanged, so it is sent as is
     * rather than rejected (the same rule that keeps a static credential containing
     * {@code {{}}} intact). Consumed templates never get that far:
     * {@code ConsumedTemplateValidator} rejects a malformed one when the capability is loaded
     * (#849).</p>
     *
     * @param template the Mustache template, may be null
     * @param parameters the parameters the template is rendered with, may be null
     * @return the missing variable names, or an empty list (also for an invalid template, which
     *         rendering reports on its own)
     */
    public static List<String> missingVariables(String template, Map<String, Object> parameters) {
        if (template == null || !template.contains("{{")) {
            return List.of();
        }
        java.util.Set<String> missing = new java.util.LinkedHashSet<>();
        try {
            compileTemplate(template).visit(new Mustache.Visitor() {
                @Override
                public void visitText(String text) {
                    // literal text holds no variable
                }

                @Override
                public void visitVariable(String name) {
                    String first = name.split("\\.", 2)[0].trim();
                    if (!first.isEmpty() && !".".equals(name.trim())
                            && (parameters == null || parameters.get(first) == null)) {
                        missing.add(first);
                    }
                }

                @Override
                public boolean visitInclude(String name) {
                    return false;
                }

                @Override
                public boolean visitSection(String name) {
                    return false;
                }

                @Override
                public boolean visitInvertedSection(String name) {
                    return false;
                }
            });
        } catch (RuntimeException e) {
            logger.debug("Template is not valid Mustache ({})", e.getClass().getSimpleName());
            return List.of();
        }
        return List.copyOf(missing);
    }

    /** Written for a variable with no usable value, so it can be found in the output. */
    private static final String EMPTY_VARIABLE = "\0empty\0";

    /**
     * Tells whether rendering {@code template} with {@code parameters} writes a variable that has
     * no usable value: absent, null or blank. Unlike {@link #missingVariables(String, Map)}, this
     * checks every variable that is rendered, whole dotted paths ({@code {{order.etag}}} when
     * {@code order} has no {@code etag}) and variables inside a section that renders included.
     * Variables of a section that does not render are not checked: they are optional by
     * construction. A precondition of a write is refused on this (#1001): rendered empty, as in
     * {@code W/""}, it would be sent as an entity tag the caller never meant.
     *
     * @param template the template, may be null
     * @param parameters the parameters the template is rendered with, may be null
     * @return {@code true} when a rendered variable has no usable value; {@code false} also for
     *         an invalid template, which rendering reports on its own
     */
    protected static boolean rendersEmptyVariable(String template, Map<String, Object> parameters) {
        if (template == null || !template.contains("{{")) {
            return false;
        }
        // The formatter also receives the default value written for a missing variable
        Mustache.Compiler compiler = compiler().escapeHTML(false)
                .defaultValue(EMPTY_VARIABLE)
                .withFormatter(value -> value == null || EMPTY_VARIABLE.equals(value)
                        || String.valueOf(value).isBlank() ? EMPTY_VARIABLE : "x");
        try {
            return compileTemplate(compiler, template)
                    .execute(parameters == null ? Map.of() : parameters)
                    .contains(EMPTY_VARIABLE);
        } catch (RuntimeException e) {
            logger.debug("Template is not valid Mustache ({})", e.getClass().getSimpleName());
            return false;
        }
    }

    /**
     * Lists the variables of a credential template that have no usable value: absent, null or
     * blank in {@code values}, in template order. Each is named by its full reference, so
     * {@code {{secrets.CRM_TOKEN}}} is reported as {@code secrets.CRM_TOKEN}, not {@code secrets}.
     * Variables inside a section or an inverted section are not listed, as in
     * {@link #missingVariables(String, Map)}.
     *
     * <p>This is the one rule both sides apply to credentials: an exposed adapter refuses to
     * start with such a credential (#856), and a consumed adapter refuses to send one (#843). A
     * blank value counts as missing because rendering it would give an empty or guessable
     * credential, such as {@code sk-} for {@code sk-{{API_KEY}}}.</p>
     *
     * @param template the credential template, may be null
     * @param values the values available to it, may be null (then every variable is listed)
     * @return the variables with no usable value, or an empty list (also for an invalid template,
     *         which rendering reports on its own)
     */
    public static List<String> emptyVariables(String template, Map<String, Object> values) {
        return variablesWhere(template, reference -> {
            Object value = values == null ? null : lookupVariable(reference, values);
            return value == null || value.toString().isBlank();
        });
    }

    /**
     * Lists the variables of a template that resolve to nothing in {@code parameters}: absent or
     * null, in template order, each named by its full reference ({@code selected.id}, not
     * {@code selected}). Unlike {@link #missingVariables(String, Map)}, a nested reference whose
     * first segment is present is checked to its end. Unlike
     * {@link #emptyVariables(String, Map)}, an empty value counts as resolved. Variables inside a
     * section or an inverted section are not listed: they are optional by construction.
     *
     * @param template the template, may be null
     * @param parameters the parameters the template is rendered with, may be null (then every
     *        variable is listed)
     * @return the unresolved variables, or an empty list (also for an invalid template, which
     *         rendering reports on its own)
     */
    public static List<String> unresolvedVariables(String template,
            Map<String, Object> parameters) {
        return variablesWhere(template,
                reference -> parameters == null || lookupVariable(reference, parameters) == null);
    }

    /**
     * Lists the variables of a credential template that name a whole bind namespace rather than
     * one of its keys, such as {@code tenant} in {@code {{tenant}}} when {@code values} holds the
     * {@code tenant} namespace as a map (#942). Rendering one would write out every value the
     * namespace holds, so a credential must name a key, as in {@code {{tenant.TOKEN}}}. Variables
     * inside a section or an inverted section are not listed, as in {@link #emptyVariables}.
     *
     * <p>A caller claim read from the engine's {@link CallerRoot}, such as
     * {@code {{auth.claims.tenant}}}, is not listed either: whether it is an object depends on the
     * caller's token (a nested claim, or a dotted claim such as {@code tenant.id}), not on the
     * configuration, so {@link #requireCallerValues} refuses it as a claim the token does not
     * carry as one value (#998).</p>
     *
     * @param template the credential template, may be null
     * @param values the values available to it, may be null (then nothing is listed)
     * @return the variables whose value is a map, or an empty list
     */
    public static List<String> namespaceVariables(String template, Map<String, Object> values) {
        if (values == null) {
            return List.of();
        }
        boolean callerRoot = values.get(CALLER_ROOT) instanceof CallerRoot;
        return variablesWhere(template,
                reference -> !(callerRoot && readsOneCallerClaim(reference))
                        && lookupVariable(reference, values) instanceof Map);
    }

    /** Whether {@code name} reads one claim under {@link #CALLER_CLAIMS}, {@code this} skipped. */
    private static boolean readsOneCallerClaim(String name) {
        return canonicalName(name).startsWith(CALLER_CLAIMS + ".");
    }

    /**
     * Says that a credential uses the given {@link #namespaceVariables}, never their values.
     *
     * @param namespaces the variables that name a bind namespace, not empty
     * @return such as {@code "uses {{tenant}}, a whole bind namespace rather than one value: name
     *         one of its keys, as in {{tenant.KEY}}"}
     */
    public static String describeNamespaceVariables(List<String> namespaces) {
        List<String> tags = namespaces.stream().map(name -> "{{" + name + "}}").toList();
        String what = namespaces.size() == 1 ? "a whole bind namespace" : "whole bind namespaces";
        return "uses " + String.join(", ", tags) + ", " + what
                + " rather than one value: name one of its keys, as in {{" + namespaces.get(0)
                + ".KEY}}";
    }

    /**
     * The top-level variables of a template, outside sections, that match {@code unusable}, by
     * full reference and in template order.
     */
    private static List<String> variablesWhere(String template,
            java.util.function.Predicate<String> unusable) {
        if (template == null || !template.contains("{{")) {
            return List.of();
        }
        java.util.Set<String> found = new java.util.LinkedHashSet<>();
        try {
            compileTemplate(template).visit(new Mustache.Visitor() {
                @Override
                public void visitText(String text) {
                    // literal text holds no variable
                }

                @Override
                public void visitVariable(String name) {
                    String reference = name.trim();
                    if (!reference.isEmpty() && !".".equals(reference)
                            && unusable.test(reference)) {
                        found.add(reference);
                    }
                }

                @Override
                public boolean visitInclude(String name) {
                    return false;
                }

                @Override
                public boolean visitSection(String name) {
                    return false;
                }

                @Override
                public boolean visitInvertedSection(String name) {
                    return false;
                }
            });
        } catch (RuntimeException e) {
            logger.debug("Template is not valid Mustache ({})", e.getClass().getSimpleName());
            return List.of();
        }
        return List.copyOf(found);
    }

    /**
     * Lists the top-level names a template may read, in template order: the first segment of
     * every variable, section and inverted section, including those nested in a section. So
     * {@code {{#auth}}{{token}}{{/auth}}} gives {@code auth} and {@code token}, since a variable
     * inside a section resolves against the section's value, then against the outer values.
     * Unlike {@link #emptyVariables}, which validates only what renders unconditionally, this
     * finds every value the template depends on.
     *
     * @param template the template, may be null
     * @return the names, or an empty list (also for an invalid template)
     */
    public static List<String> referencedNames(String template) {
        if (template == null || !template.contains("{{")) {
            return List.of();
        }
        java.util.Set<String> names = new java.util.LinkedHashSet<>();
        java.util.function.Consumer<String> add = name -> {
            String reference = name.trim();
            if (!reference.isEmpty() && !".".equals(reference)) {
                names.add(reference.split("\\.", 2)[0].trim());
            }
        };
        try {
            compileTemplate(template).visit(new Mustache.Visitor() {
                @Override
                public void visitText(String text) {
                    // literal text holds no variable
                }

                @Override
                public void visitVariable(String name) {
                    add.accept(name);
                }

                @Override
                public boolean visitInclude(String name) {
                    return false;
                }

                @Override
                public boolean visitSection(String name) {
                    add.accept(name);
                    return true;
                }

                @Override
                public boolean visitInvertedSection(String name) {
                    add.accept(name);
                    return true;
                }
            });
        } catch (RuntimeException e) {
            logger.debug("Template is not valid Mustache ({})", e.getClass().getSimpleName());
            return List.of();
        }
        return List.copyOf(names);
    }

    /**
     * Compiles a template through {@link #compileTemplate(String)}, as rendering does, without
     * rendering it, and reports why it cannot be parsed (#849).
     *
     * @param template the template, may be null
     * @return {@code null} when the template compiles (or is null), otherwise the kind of parse
     *         error and its line, for example {@code Section missing close tag (line 1)}
     */
    public static String templateError(String template) {
        if (template == null || !template.contains("{{")) {
            return null;
        }
        try {
            compileTemplate(template);
            return null;
        } catch (RuntimeException e) {
            return describeTemplateError(e);
        }
    }

    private static final java.util.regex.Pattern PARSE_ERROR_LINE =
            java.util.regex.Pattern.compile(" @ line (\\d+)$");

    /**
     * Reduces a JMustache error to its kind and line. JMustache messages quote tag names and
     * template text ({@code Invalid triple-mustache tag: {{{#x}}"}), which could echo part of a
     * static credential, so everything from the first quote, colon or brace on is dropped.
     */
    static String describeTemplateError(RuntimeException e) {
        String message = e.getMessage();
        if (message == null) {
            return e.getClass().getSimpleName();
        }
        java.util.regex.Matcher line = PARSE_ERROR_LINE.matcher(message);
        String location = line.find() ? " (line " + line.group(1) + ")" : "";
        String kind = message.split("[:'{]", 2)[0].trim();
        return (kind.isEmpty() ? e.getClass().getSimpleName() : kind) + location;
    }

    /**
     * Render a template that produces a JSON document (a {@code type: json} request body), so that
     * substituted values cannot change the document's structure.
     *
     * <ul>
     * <li>A string value is JSON-escaped (quotes, backslashes, control characters) and written
     * without surrounding quotes, so the template keeps quoting it: {@code "{{v}}"} stays one JSON
     * string whatever {@code v} contains.</li>
     * <li>A map, list or array value is written as JSON ({@code {{props}}} becomes
     * {@code {"tokens":5}}), with every nested string escaped.</li>
     * <li>Numbers and booleans are written as is; NaN and infinities are written as
     * {@code null}.</li>
     * </ul>
     *
     * <p>Template authors must still quote string placeholders. An unquoted {@code {{v}}} where
     * {@code v} is a caller string cannot add a member (its quotes are escaped), but it can still
     * inject JSON syntax such as {@code true}, {@code [..]} or {@code {..}} in place of the value,
     * or make the document invalid. Leave a placeholder unquoted only when the parameter is
     * declared as a number, boolean, object or array.</p>
     *
     * <p>The escaping applies to every rendered value, including nested values such as step
     * outputs ({@code {{step.field}}}). Sections and missing variables behave as in
     * {@link #resolveMustacheTemplate(String, Map)}, including when there are no parameters at
     * all. A section over a top-level list or array renders once, as an "if present" guard; a list
     * nested in a map ({@code {{#step.items}}}) is still iterated, as before.</p>
     *
     * @param template the JSON template containing {{...}} placeholders
     * @param parameters map of parameter names to values for template resolution, may be null
     * @return the rendered JSON text, or {@code null} if {@code template} is null
     */
    public static String resolveJsonTemplate(String template, Map<String, Object> parameters) {
        ObjectMapper jsonMapper = MAPPER;
        return render(template, parameters, Templates::wrapJsonCollections,
                value -> toJsonFragment(value, jsonMapper));
    }

    /**
     * Wrap top-level lists and arrays so a section over them is a single "if present" guard
     * instead of a loop over the elements. Maps stay maps, so {@code {{step.field}}} still works.
     * Inside such a section, {@code {{.}}} refers to the whole list and is written as JSON.
     */
    private static Object wrapJsonCollections(Object value) {
        if (value instanceof java.util.Collection || value instanceof Object[]) {
            return new JsonValue(value);
        }
        return value;
    }

    /**
     * Text written for one substituted value in a JSON template.
     */
    static String toJsonFragment(Object value, ObjectMapper jsonMapper) {
        Object raw = value instanceof JsonValue json ? json.value() : value;
        if (raw instanceof CharSequence || raw instanceof Character) {
            String quoted = jsonMapper.writeValueAsString(raw.toString());
            return quoted.substring(1, quoted.length() - 1);
        }
        if (raw instanceof Boolean) {
            return String.valueOf(raw);
        }
        if (raw instanceof Number number) {
            // NaN and infinities are not valid JSON numbers.
            if ((number instanceof Double d && !Double.isFinite(d))
                    || (number instanceof Float f && !Float.isFinite(f))) {
                return "null";
            }
            return String.valueOf(raw);
        }
        return jsonMapper.writeValueAsString(raw);
    }

    /**
     * A list or array parameter of a JSON template. Truthy for a section, rendered as JSON.
     */
    private record JsonValue(Object value) {
    }

    /** A string that is exactly one variable tag, e.g. {@code "{{name}}"} or {@code "{{a.b}}"}. */
    private static final java.util.regex.Pattern SINGLE_PLACEHOLDER =
            java.util.regex.Pattern.compile("^\\{\\{\\s*([A-Za-z0-9_.\\-]+)\\s*\\}\\}$");

    /**
     * Build a JSON body from structured {@code data} (a YAML object or array), #850.
     *
     * <ul>
     * <li>A string that is exactly one placeholder ({@code "{{x}}"}, {@code "{{step.field}}"})
     * becomes the value of {@code x} with its JSON type: string, number, boolean, object or
     * array. When {@code x} is absent or null, the member (or array element) is left out.</li>
     * <li>An object or array that ends up empty because all its members were left out is left
     * out too, recursively (#985), so an optional filter whose values are all absent sends no
     * condition. An object or array written empty ({@code {}}, {@code []}) is kept, and so is a
     * placeholder whose value is an empty string, object or array: it is a value, not an
     * absence. A root object or array is always sent, empty if need be.</li>
     * <li>Three markers of the authored data are never sent (#1132, {@link JsonBodyMarkers}):
     * an object with {@code $onlyIf: x} is left out unless {@code x} is present and not
     * {@code false}; a value {@code {$first: [variants]}} takes the first variant whose
     * {@code $onlyIf} holds, or that has none, and is left out when none applies or when the
     * chosen one resolves to nothing (later variants are not tried), while a {@code $first}
     * whose value is not a list, such as a MongoDB accumulator, is sent as written; an object with
     * {@code $keep: true} is sent as {@code {}} instead of being left out when emptied. A key
     * written {@code $$...} is sent with one {@code $} less.</li>
     * <li>Any other string containing placeholders stays a JSON string: its text is kept exactly
     * (quotes and backslashes included) and each substituted value is inserted as text, a list,
     * map or array value as its JSON text.</li>
     * <li>Numbers, booleans, null and nested objects or arrays are kept, recursively.</li>
     * <li>Placeholders in object keys are resolved the same way as interpolated strings. Two
     * members that resolve to the same key are rejected, so a caller value cannot replace a
     * member the capability author fixed.</li>
     * </ul>
     *
     * @param data the structured body data, as read from the capability
     * @param parameters the request parameters, may be null
     * @return the JSON node to send
     */
    public static JsonNode resolveJsonData(Object data, Map<String, Object> parameters) {
        ObjectMapper jsonMapper = MAPPER;
        JsonNode resolved = resolveJsonDataNode(data, parameters, jsonMapper);
        if (resolved != null) {
            return resolved;
        }
        // The root is still sent when all its members were left out.
        if (data instanceof Map<?, ?>) {
            return jsonMapper.createObjectNode();
        }
        if (data instanceof java.util.Collection<?>) {
            return jsonMapper.createArrayNode();
        }
        return NullNode.instance;
    }

    /**
     * @return the resolved node, or {@code null} when it must be left out: the value is a
     *         placeholder for an absent parameter, or an object or array whose members were all
     *         left out
     */
    private static JsonNode resolveJsonDataNode(Object data, Map<String, Object> parameters,
            ObjectMapper jsonMapper) {
        if (data instanceof Map<?, ?> map) {
            // The markers are read from the authored keys, before any key is resolved, so a
            // caller value can never become one (#1132)
            if (JsonBodyMarkers.isChoice(map)) {
                return resolveJsonChoice(map.get(JsonBodyMarkers.FIRST), parameters, jsonMapper);
            }
            if (!JsonBodyMarkers.applies(map, parameters)) {
                // Left out, but its caller claims are still checked, as for any member (#998)
                requireCallerValuesIn(map, parameters);
                return null;
            }
            ObjectNode object = jsonMapper.createObjectNode();
            int members = 0;
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String authoredKey = String.valueOf(entry.getKey());
                if (JsonBodyMarkers.isMarkerIn(map, authoredKey)) {
                    continue;
                }
                members++;
                // A caller claim in the key is checked even when the member is left out (#998)
                requireCallerValues(authoredKey, parameters);
                JsonNode value = resolveJsonDataNode(entry.getValue(), parameters, jsonMapper);
                if (value != null) {
                    String key = resolveJsonKey(JsonBodyMarkers.unescape(authoredKey), parameters,
                            jsonMapper);
                    // A placeholder key must not replace another member, in particular one the
                    // capability author fixed. The key is not echoed: it may be caller data.
                    if (object.has(key)) {
                        throw new IllegalArgumentException(
                                "Two members of structured JSON body data resolve to the same key");
                    }
                    object.set(key, value);
                }
            }
            // Emptied by left-out members, not written empty by the author (#985), unless the
            // author asked to keep it (#1132).
            return object.isEmpty() && members > 0 && !JsonBodyMarkers.keeps(map) ? null
                    : object;
        }
        if (data instanceof java.util.Collection<?> items) {
            ArrayNode array = jsonMapper.createArrayNode();
            for (Object item : items) {
                JsonNode value = resolveJsonDataNode(item, parameters, jsonMapper);
                if (value != null) {
                    array.add(value);
                }
            }
            return array.isEmpty() && !items.isEmpty() ? null : array;
        }
        if (data instanceof String text) {
            requireCallerValues(text, parameters);
            java.util.regex.Matcher single = SINGLE_PLACEHOLDER.matcher(text);
            if (single.matches()) {
                Object value = lookupReference(single.group(1), parameters);
                return value == null ? null : toJsonNode(value, jsonMapper);
            }
            if (text.contains("{{")) {
                return jsonMapper.getNodeFactory().stringNode(
                        renderAsJsonStringContent(text, parameters, jsonMapper));
            }
            return jsonMapper.getNodeFactory().stringNode(text);
        }
        return jsonMapper.valueToTree(data);
    }

    /**
     * Resolve a {@code $first} choice (#1132): the first variant whose {@code $onlyIf} holds, or
     * that has none, is resolved as the value. A chosen variant that resolves to nothing leaves
     * the value out; the variants after it are not tried.
     *
     * @return the resolved variant, or {@code null} when no variant applies
     */
    private static JsonNode resolveJsonChoice(Object variants, Map<String, Object> parameters,
            ObjectMapper jsonMapper) {
        if (!(variants instanceof java.util.Collection<?> list)) {
            throw new IllegalArgumentException(
                    "$first in structured JSON body data must be a list of objects");
        }
        JsonNode chosen = null;
        boolean found = false;
        for (Object variant : list) {
            if (found || variant instanceof Map<?, ?> object
                    && !JsonBodyMarkers.applies(object, parameters)) {
                // Not sent, but its caller claims are still checked, as for any member (#998)
                requireCallerValuesIn(variant, parameters);
                continue;
            }
            found = true;
            chosen = resolveJsonDataNode(variant, parameters, jsonMapper);
        }
        return chosen;
    }

    /**
     * Check the caller claims that structured body data reads, without resolving it: every key,
     * every string value and every {@code $onlyIf} name (#998). Called on data that is left out,
     * so a missing claim fails the call whether or not its member is sent. An {@code $onlyIf}
     * name is checked as when its object is sent: a claim the validated token lacks would leave
     * the object out, so only a request without a validated token fails (#1132). For the same
     * reason, the claim an {@code $onlyIf} names is optional inside its object: a key or a
     * string there may read it while the validated token lacks it, as a step skipped by its
     * guard never evaluates its own {@code with}. Every other claim is still checked.
     */
    static void requireCallerValuesIn(Object data, Map<String, Object> parameters) {
        requireCallerValuesIn(data, parameters, Set.of());
    }

    /**
     * @param guarded the canonical names of the caller claims that an {@code $onlyIf} of an
     *        enclosing object, or of {@code data} itself, names
     */
    private static void requireCallerValuesIn(Object data, Map<String, Object> parameters,
            Set<String> guarded) {
        if (data instanceof Map<?, ?> map) {
            Set<String> inside = guarded;
            if (map.get(JsonBodyMarkers.ONLY_IF) instanceof String name && isCallerClaims(name)) {
                inside = new HashSet<>(guarded);
                inside.add(canonicalName(name));
            }
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = String.valueOf(entry.getKey());
                if (JsonBodyMarkers.ONLY_IF.equals(key) && entry.getValue() instanceof String name) {
                    JsonBodyMarkers.requireCallerValues(name, parameters);
                } else {
                    requireCallerValuesExcept(key, parameters, inside);
                    requireCallerValuesIn(entry.getValue(), parameters, inside);
                }
            }
        } else if (data instanceof java.util.Collection<?> items) {
            for (Object item : items) {
                requireCallerValuesIn(item, parameters, guarded);
            }
        } else if (data instanceof String text) {
            requireCallerValuesExcept(text, parameters, guarded);
        }
    }

    /**
     * {@link #requireCallerValues}, except that a claim of {@code guarded} the validated token
     * lacks does not fail the call. A request with no validated token still fails.
     */
    private static void requireCallerValuesExcept(String template,
            Map<String, Object> parameters, Set<String> guarded) {
        try {
            requireCallerValues(template, parameters);
        } catch (CallerClaimMissingException e) {
            if (guarded.isEmpty() || parameters == null
                    || !(parameters.get(CALLER_ROOT) instanceof CallerRoot)) {
                throw e;
            }
            List<String> missing = e.getReferences().stream()
                    .filter(reference -> !guarded.contains(reference)).toList();
            if (!missing.isEmpty()) {
                throw new CallerClaimMissingException(missing);
            }
        }
    }

    /**
     * The value of a whole-value reference of structured body data: the {@code x} of a
     * {@code "{{x}}"} placeholder, or the input an {@code $onlyIf} names. Called after
     * {@link #requireCallerValues} checked it.
     *
     * @return the value, or {@code null} when it is absent or null
     */
    static Object lookupReference(String reference, Map<String, Object> parameters) {
        // A caller claim is read as requireCallerValues checked it, 'this' steps skipped, never
        // through an input named 'this' (#998)
        Object value = isCallerClaims(reference) ? lookupVariable(reference, parameters)
                : lookupPath(parameters, reference);
        // {{.}} looks up the whole parameter map, {{auth.}} the root (#998)
        requireNoCallerRoot(value);
        return value;
    }

    /**
     * Resolve placeholders in an object key of structured data; the key always stays a string.
     */
    private static String resolveJsonKey(String key, Map<String, Object> parameters,
            ObjectMapper jsonMapper) {
        requireCallerValues(key, parameters);
        return key.contains("{{") ? renderAsJsonStringContent(key, parameters, jsonMapper) : key;
    }

    /**
     * Render a template whose result is the content of one JSON string. The template text is
     * first written as a JSON string literal, so its own quotes and backslashes are escaped like
     * the substituted values, then the rendered literal is read back as a plain string.
     */
    private static String renderAsJsonStringContent(String text, Map<String, Object> parameters,
            ObjectMapper jsonMapper) {
        String quoted = jsonMapper.writeValueAsString(text);
        String rendered = renderInsideJsonString(quoted, parameters, jsonMapper);
        return jsonMapper.readValue(rendered, String.class);
    }

    /**
     * Render a template that is the body of one JSON string literal: every substituted value is
     * escaped as string content, a list, map or array value as the escaped text of its JSON.
     */
    private static String renderInsideJsonString(String quotedTemplate,
            Map<String, Object> parameters, ObjectMapper jsonMapper) {
        if (parameters == null || parameters.isEmpty()) {
            return quotedTemplate;
        }
        Map<String, Object> wrapped = new HashMap<>();
        for (Map.Entry<String, Object> entry : parameters.entrySet()) {
            wrapped.put(entry.getKey(), wrapJsonCollections(entry.getValue()));
        }
        Mustache.Compiler compiler = compiler().escapeHTML(false).defaultValue("")
                .withFormatter(value -> {
                    requireNoCallerRoot(value);
                    Object raw = value instanceof JsonValue json ? json.value() : value;
                    String text = raw instanceof Map<?, ?> || raw instanceof java.util.Collection<?>
                            || raw instanceof Object[]
                                    ? jsonMapper.writeValueAsString(raw)
                                    : String.valueOf(raw);
                    String quoted = jsonMapper.writeValueAsString(text);
                    return quoted.substring(1, quoted.length() - 1);
                });
        return compiler.compile(quotedTemplate).execute(wrapped);
    }

    /**
     * Look up a dotted path ({@code a.b.c}) as Mustache does: the whole name first, then each
     * segment through nested maps.
     */
    private static Object lookupPath(Map<String, Object> parameters, String path) {
        if (parameters == null) {
            return null;
        }
        if (parameters.containsKey(path)) {
            return parameters.get(path);
        }
        Object current = parameters;
        for (String segment : path.split("\\.")) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(segment);
        }
        return current;
    }

    /**
     * Convert a parameter value to a JSON node, keeping its type. Non-finite numbers become null.
     */
    private static JsonNode toJsonNode(Object value, ObjectMapper jsonMapper) {
        if ((value instanceof Double d && !Double.isFinite(d))
                || (value instanceof Float f && !Float.isFinite(f))) {
            return NullNode.instance;
        }
        if (value instanceof Character c) {
            return jsonMapper.getNodeFactory().stringNode(c.toString());
        }
        return jsonMapper.valueToTree(value);
    }

    /**
     * The text sent for one value in a URI, a query parameter or a header: a map, or a JSON
     * object or array, as JSON (#1078), so an object input forwarded upstream stays
     * {@code {"flag":"NO"}} and is never written as {@code {flag=NO}}; a JSON scalar as its
     * text; anything else as {@code String.valueOf}.
     */
    protected static String wireText(Object value) {
        if (value instanceof JsonNode node) {
            return node.isValueNode() ? node.asString() : node.toString();
        }
        if (value instanceof Map<?, ?>) {
            try {
                return MAPPER.writeValueAsString(value);
            } catch (JacksonException e) {
                // keep the plain text
            }
        }
        return String.valueOf(value);
    }
}
