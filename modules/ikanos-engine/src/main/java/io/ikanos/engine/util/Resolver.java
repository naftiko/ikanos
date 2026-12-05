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
package io.ikanos.engine.util;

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
import org.restlet.Request;
import org.restlet.data.Form;
import tools.jackson.databind.DeserializationFeature;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.JsonNodeFactory;
import tools.jackson.databind.node.NullNode;
import tools.jackson.databind.node.ObjectNode;
import com.samskivert.mustache.Mustache;
import com.samskivert.mustache.MustacheException;
import com.samskivert.mustache.Template;
import io.ikanos.engine.consumes.http.StandardRequestHeaders;
import io.ikanos.spec.InputParameterSpec;
import io.ikanos.spec.OutputParameterSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Utility class for resolving Mustache-style template strings with provided parameters.
 */
public class Resolver {

    private static final Logger logger = LoggerFactory.getLogger(Resolver.class);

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

    private Resolver() {
        // Utility class, no instantiation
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
        }, valueEncoder == null ? Resolver::wireText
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
                || parameters.keySet().stream().anyMatch(Resolver::shadowsCallerClaims))) {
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
        Mustache.Compiler compiler = Mustache.compiler().escapeHTML(false)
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
    static String wholeValueVariable(String template) {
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
        Mustache.Compiler compiler = Mustache.compiler().withFormatter(value -> {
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
        return compileTemplate(Mustache.compiler().escapeHTML(false), template);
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
    static boolean rendersEmptyVariable(String template, Map<String, Object> parameters) {
        if (template == null || !template.contains("{{")) {
            return false;
        }
        // The formatter also receives the default value written for a missing variable
        Mustache.Compiler compiler = Mustache.compiler().escapeHTML(false)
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
        return render(template, parameters, Resolver::wrapJsonCollections,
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
        Mustache.Compiler compiler = Mustache.compiler().escapeHTML(false).defaultValue("")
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
     * Resolve a single InputParameterSpec from a request, extracting the value based on the
     * parameter location (path, query, header, environment, or body).
     * 
     * @param spec The input parameter specification
     * @param request The HTTP request
     * @param root The parsed JSON root from the request body (may be null)
     * @param mapper The ObjectMapper for JSON conversion
     * @return The resolved parameter value, or null if not found or cannot be resolved
     */
    public static Object resolveInputParameterFromRequest(InputParameterSpec spec, Request request,
            JsonNode root, ObjectMapper mapper) {
        Object value = resolveUncheckedInputParameterFromRequest(spec, request, root, mapper);
        if (value instanceof String text && isReadAsText(spec)) {
            value = typedScalar(spec, text, mapper);
        }
        return requireDeclaredInputType(spec, value);
    }

    /**
     * Whether a caller value of this input is read from the request as text: a path, query or
     * header input without a static {@code value}. A body input keeps its JSON type.
     */
    private static boolean isReadAsText(InputParameterSpec spec) {
        if (spec == null || spec.getIn() == null || spec.getValue() != null) {
            return false;
        }
        String in = spec.getIn().toLowerCase();
        return "path".equals(in) || "query".equals(in) || "header".equals(in);
    }

    /**
     * Read a text value as the declared {@code integer}, {@code number} or {@code boolean} of its
     * input, as a JSON number or boolean is read from an MCP tool's arguments, so a flow receives
     * {@code 5} for {@code ?limit=5}, as it does over MCP, never {@code "5"}. Other types keep the
     * text. MCP resource URI template variables passed to a flow are read the same way.
     *
     * @param spec the declared input
     * @param text the text read from the request
     * @param mapper the mapper that reads the value, as it reads a JSON body
     * @return the typed value, or {@code text} for another type
     * @throws IllegalArgumentException when the text is not a value of the declared type, such as
     *         {@code abc} for an {@code integer}; the message names the parameter but not the
     *         value, which is caller data
     */
    public static Object typedScalar(InputParameterSpec spec, String text, ObjectMapper mapper) {
        String type = spec.getType() == null ? "" : spec.getType().toLowerCase();
        if (!"integer".equals(type) && !"number".equals(type) && !"boolean".equals(type)) {
            return text;
        }
        JsonNode node = null;
        // JSON's grammar for numbers and booleans, without the whitespace JSON would allow
        if (!text.isEmpty() && text.equals(text.strip())) {
            try {
                node = mapper.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text);
            } catch (JacksonException e) {
                node = null;
            }
        }
        boolean matches = node != null && switch (type) {
            case "boolean" -> node.isBoolean();
            case "integer" -> node.isNumber() && isIntegral(node);
            // A number too large for a double (1e400) is read as an infinity, not a JSON number
            default -> node.isNumber() && Double.isFinite(node.doubleValue());
        };
        if (!matches) {
            throw new IllegalArgumentException("Input parameter '" + spec.getName()
                    + "' must be " + ("integer".equals(type) ? "an integer"
                            : "number".equals(type) ? "a number" : "true or false"));
        }
        return mapper.convertValue(node, Object.class);
    }

    /**
     * Check a caller value against the declared {@code type} of an exposed input parameter. A
     * structured JSON body sends a placeholder's value with its JSON type, so without this check
     * a caller could send an object, an array or a boolean where the capability declares a string
     * (GHSA-6359-rp48-m9j6).
     *
     * <ul>
     * <li>A string is accepted for every type, and a string stays a JSON string. A path, query
     * or header value of a declared {@code integer}, {@code number} or {@code boolean} is read as
     * one before this check ({@link #typedScalar}); other path, query and header values are
     * strings.</li>
     * <li>{@code string}: a number or boolean is written as text; an object or array is
     * rejected.</li>
     * <li>{@code number}: a number is accepted; {@code integer}: a number without a fractional
     * part. {@code boolean}, {@code object}, {@code array}: a value of that type.</li>
     * <li>A null value, and a parameter with no declared or an unknown type, are left
     * unchanged.</li>
     * </ul>
     *
     * @param spec the declared parameter, may be null
     * @param value the caller value, may be null
     * @return the value to use: unchanged, or written as text for a declared {@code string}
     * @throws IllegalArgumentException when the value does not match the declared type; the
     *         message names the parameter but not the value, which is caller data
     */
    public static Object requireDeclaredInputType(InputParameterSpec spec, Object value) {
        if (spec == null || spec.getType() == null || value == null) {
            return value;
        }
        String kind = jsonKindOf(value);
        if ("string".equals(kind) || kind == null) {
            return value;
        }
        String type = spec.getType().toLowerCase();
        boolean matches = switch (type) {
            case "string" -> "number".equals(kind) || "boolean".equals(kind);
            case "number" -> "number".equals(kind);
            case "integer" -> "number".equals(kind) && isIntegral(value);
            case "boolean", "object", "array" -> type.equals(kind);
            default -> true;
        };
        if (!matches) {
            throw new IllegalArgumentException("Input parameter '" + spec.getName()
                    + "' does not match its declared type '" + spec.getType() + "'");
        }
        if ("string".equals(type)) {
            return value instanceof JsonNode node ? node.asString() : String.valueOf(value);
        }
        return value;
    }

    /**
     * @return the JSON type of a caller value ({@code string}, {@code number}, {@code boolean},
     *         {@code object} or {@code array}), or {@code null} when it has none
     */
    private static String jsonKindOf(Object value) {
        if (value instanceof JsonNode node) {
            if (node.isString()) {
                return "string";
            } else if (node.isNumber()) {
                return "number";
            } else if (node.isBoolean()) {
                return "boolean";
            } else if (node.isObject()) {
                return "object";
            } else if (node.isArray()) {
                return "array";
            }
            return null;
        }
        if (value instanceof CharSequence || value instanceof Character) {
            return "string";
        } else if (value instanceof Number) {
            return "number";
        } else if (value instanceof Boolean) {
            return "boolean";
        } else if (value instanceof Map<?, ?>) {
            return "object";
        } else if (value instanceof java.util.Collection<?> || value instanceof Object[]) {
            return "array";
        }
        return null;
    }

    private static boolean isIntegral(Object value) {
        Number number = value instanceof JsonNode node ? node.numberValue() : (Number) value;
        try {
            return new BigDecimal(number.toString()).stripTrailingZeros().scale() <= 0;
        } catch (NumberFormatException e) {
            // NaN or an infinity
            return false;
        }
    }

    private static Object resolveUncheckedInputParameterFromRequest(InputParameterSpec spec,
            Request request, JsonNode root, ObjectMapper mapper) {
        if (spec == null || spec.getName() == null) {
            return null;
        }

        // value provides a static override when not a JSONPath expression
        if (spec.getValue() != null && !spec.getValue().trim().startsWith("$")) {
            return spec.getValue();
        }

        String in = spec.getIn() == null ? "body" : spec.getIn();
        String name = spec.getName();

        if ("query".equalsIgnoreCase(in) && spec.isJsonInQuery()
                && request.getResourceRef() != null) {
            // Outside the catch-all below: a value that is not of the declared JSON type is the
            // caller's error, not an absent value
            return queryValue(spec, request.getResourceRef().getQueryAsForm(), mapper);
        }

        try {
            switch (in.toLowerCase()) {
                case "path": {
                    Object attr = request.getAttributes().get(name);
                    return attr == null ? null : attr;
                }

                case "query": {
                    if (request.getResourceRef() != null
                            && request.getResourceRef().getQueryAsForm() != null) {
                        return queryValue(spec, request.getResourceRef().getQueryAsForm(),
                                mapper);
                    }
                    return null;
                }

                case "header": {
                    String hv = request.getHeaders().getFirstValue(name, true);
                    return hv;
                }

                case "environment": {
                    String ev = System.getenv(name);
                    return ev;
                }

                case "body":
                default: {
                    if (root == null) {
                        return null;
                    }

                    // Prefer `value` for JSONPath extraction while keeping `template` backward
                    // compatible for existing specs.
                    String tmpl = spec.getValue() != null ? spec.getValue() : spec.getTemplate();

                    if (tmpl != null && tmpl.trim().startsWith("$")) {
                        JsonNode extracted = Converter.jsonPathExtract(root, tmpl.trim());

                        if (extracted == null || extracted.isNull()) {
                            return null;
                        }

                        if (extracted.isString()) {
                            return extracted.asString();
                        } else {
                            return mapper.convertValue(extracted, Object.class);
                        }
                    }

                    // When a field name is given with no explicit path, extract that field
                    // from the body by name so that named body parameters bind to individual
                    // request fields (e.g. name: shipImo → $.shipImo).
                    if (name != null && root.has(name)) {
                        JsonNode field = root.get(name);
                        if (field.isString()) {
                            return field.asString();
                        } else if (!field.isNull()) {
                            return mapper.convertValue(field, Object.class);
                        }
                        return null;
                    }

                    // Otherwise return the raw body node, when it can be the declared type: a
                    // missing string parameter is absent, not the whole body.
                    if (spec.getType() == null
                            || spec.getType().equalsIgnoreCase(jsonKindOf(root))) {
                        return root;
                    }
                    return null;
                }
            }
        } catch (RuntimeException e) {
            logger.debug("Input parameter resolution failed, returning null", e);
            return null;
        }
    }

    /**
     * Read a query input as its declared type, the way the OpenAPI export describes it
     * (#1078): an object, or an array of objects, is one JSON value
     * ({@link InputParameterSpec#isJsonInQuery}); another array takes every value of a repeated
     * parameter ({@code ?ids=A&ids=B}, OpenAPI's default form style); any other type takes the
     * first value.
     *
     * @return the value, or {@code null} when the parameter is absent
     * @throws IllegalArgumentException when a JSON input is not JSON, or is JSON of another type
     *         (a quoted string for an object, for example); the message names the parameter but
     *         not the value, which is caller data
     */
    static Object queryValue(InputParameterSpec spec, Form query, ObjectMapper mapper) {
        String name = spec.getName();
        if (spec.isJsonInQuery()) {
            String text = query.getFirstValue(name);
            if (text == null) {
                return null;
            }
            boolean object = "object".equalsIgnoreCase(spec.getType());
            JsonNode node;
            try {
                // One JSON document: trailing JSON or text fails, as for a consumed JSON body
                node = mapper.readerFor(JsonNode.class)
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).readValue(text);
            } catch (JacksonException e) {
                node = null;
            }
            if (node == null || (object ? !node.isObject() : !isArrayOfObjects(node))) {
                throw new IllegalArgumentException("Input parameter '" + name + "' must be "
                        + (object ? "a JSON object" : "a JSON array of objects"));
            }
            return mapper.convertValue(node, Object.class);
        }
        if ("array".equalsIgnoreCase(spec.getType())) {
            String[] values = query.getValuesArray(name);
            if (values.length == 0) {
                return null;
            }
            // A valueless occurrence (?ids=A&ids) is an empty value, as in an HTML form
            List<String> list = new ArrayList<>(values.length);
            for (String value : values) {
                list.add(value != null ? value : "");
            }
            return list;
        }
        return query.getFirstValue(name);
    }

    private static boolean isArrayOfObjects(JsonNode node) {
        if (!node.isArray()) {
            return false;
        }
        for (JsonNode element : node) {
            if (!element.isObject()) {
                return false;
            }
        }
        return true;
    }


    /**
     * Write the operator's {@code in: environment} parameters into {@code parameters}, before any
     * URI, body or authentication template is rendered (GHSA-23xc-9c84-r6qv). A parameter without
     * {@code value} or {@code template} takes the environment variable of its name; when the
     * variable is unset, a caller value with the same name is removed, so that no template uses it
     * instead.
     *
     * <p>Nothing is caught here: a map that cannot be updated fails the call rather than leave a
     * caller value in place.</p>
     */
    public static void applyEnvironmentParameters(List<InputParameterSpec> specs,
            Map<String, Object> parameters) {
        if (specs == null || parameters == null) {
            return;
        }
        for (InputParameterSpec spec : specs) {
            if (!"environment".equalsIgnoreCase(spec.getIn()) || spec.getValue() != null
                    || spec.getTemplate() != null) {
                continue;
            }
            String value = System.getenv(spec.getName());
            if (value != null) {
                parameters.put(spec.getName(), value);
            } else {
                parameters.remove(spec.getName());
            }
        }
    }

    /**
     * Apply a list of input parameter specs to a client request (headers and query params).
     * 
     * Resolution priority for parameter values:
     * 1. 'value' field - resolved with Mustache template syntax ({{paramName}}) for dynamic resolution
     * 2. 'template' field - resolved with Mustache syntax
     * 3. Environment variables - for 'environment' location, never the parameters map
     * 4. Parameters map - direct lookup by parameter name
     */
    public static void resolveInputParametersToRequest(Request clientRequest,
            List<InputParameterSpec> specs, Map<String, Object> parameters) {
        resolveInputParametersToRequest(clientRequest, specs, parameters, Set.of());
    }

    /**
     * Same, but the parameters in {@code notSent} are only resolved: their value is added to
     * {@code parameters}, for the templates that use it, and they are not sent (#909). Such a
     * value never overwrites one the caller supplied, so that the narrower parameter that
     * replaces it still sends the caller's value.
     */
    public static void resolveInputParametersToRequest(Request clientRequest,
            List<InputParameterSpec> specs, Map<String, Object> parameters,
            Set<InputParameterSpec> notSent) {

        if (specs == null || specs.isEmpty() || clientRequest == null) {
            return;
        }
        applyInputParametersToRequest(clientRequest,
                resolveInputParameterValues(clientRequest, specs, parameters, notSent, null));
    }

    /** One input parameter to send, with its value resolved once. */
    public record ResolvedInputParameter(InputParameterSpec spec, Object value) {
    }

    /**
     * Resolves the input parameters in order, without sending any: each value is written into
     * {@code parameters}, so a later template, the URI and the body see it (#978). The parameters
     * in {@code notSent} are resolved the same way, but their value never overwrites one the
     * caller supplied (#909). Each template is resolved exactly once, so the URI and the request
     * that {@link #applyInputParametersToRequest} completes see the same value.
     *
     * <p>It also collects into {@code pathValues} the value of each {@code in: path} parameter
     * that has a {@code value} or {@code template}, for the URI (#978). A query or header
     * parameter of the same name then never changes the path. A path parameter that replaces the
     * caller's value must resolve: when its template uses a variable that is absent or resolves to
     * nothing, nested references such as {@code pet-{{selected.id}}} included, or it cannot be
     * rendered, the call fails rather than fall back to the caller's value or send a partial one.
     * A replaced (broader) one is only a default and is left out instead.</p>
     *
     * <p>A templated precondition header ({@code If-Match}, {@code If-None-Match},
     * {@code If-Unmodified-Since}, {@code If-Range}) of a request whose method is not safe must
     * resolve too: omitting it would make the write unconditional, so the call fails (#1001). A
     * template that cannot be rendered counts as unresolved. The call fails only once every input
     * is resolved, and only when no input with the same wire name, earlier or later, sets it. On a
     * safe request, such a precondition is left out rather than sent with an empty value.</p>
     *
     * @param clientRequest the request the values are for, whose method tells whether a
     *        precondition guards a write; {@code null} when there is none
     * @param pathValues receives the path values, or {@code null} when no URI is rendered
     * @return the parameters to send, with their values, in declaration order
     * @throws IllegalArgumentException when an effective path value cannot be resolved
     * @throws StandardRequestHeaders.InvalidPreconditionException when a precondition of a
     *         request that is not safe has no value
     */
    public static List<ResolvedInputParameter> resolveInputParameterValues(Request clientRequest,
            List<InputParameterSpec> specs, Map<String, Object> parameters,
            Set<InputParameterSpec> notSent, Map<String, Object> pathValues) {
        List<ResolvedInputParameter> resolved = new java.util.ArrayList<>();
        if (specs == null || specs.isEmpty()) {
            return resolved;
        }
        applyEnvironmentParameters(specs, parameters);
        Set<String> supplied = parameters == null ? Set.of()
                : new HashSet<>(parameters.keySet());
        // A precondition with no value is only refused once every input is resolved: a later
        // input with the same wire name can still set it (#1001)
        Set<String> refusedPreconditions = new java.util.LinkedHashSet<>();
        boolean ifRangeRefused = false;

        for (InputParameterSpec spec : specs) {
            // Before the try below, which skips a parameter it cannot resolve: a caller value
            // that is missing fails the call instead (#998), with or without other parameters.
            requireCallerValues(spec.getValue() != null ? spec.getValue() : spec.getTemplate(),
                    parameters);
            String pathTemplate = "path".equalsIgnoreCase(spec.getIn())
                    ? (spec.getValue() != null ? spec.getValue() : spec.getTemplate()) : null;
            boolean pathOverride = pathValues != null && pathTemplate != null
                    && !notSent.contains(spec);
            if (pathOverride) {
                List<String> missing = unresolvedVariables(pathTemplate, parameters);
                if (!missing.isEmpty()) {
                    throw new IllegalArgumentException("Unresolved template parameters in path"
                            + " parameter '" + spec.getName() + "': " + missing);
                }
            }
            String template = spec.getValue() != null ? spec.getValue() : spec.getTemplate();
            String wireName = spec.getWireName() != null && !spec.getWireName().isBlank()
                    ? spec.getWireName() : spec.getName();
            // A precondition of an unsafe request that has no value is refused, like one that
            // cannot be parsed: omitting it would make the write unconditional (#1001). Not when
            // the input says required: false, nor when the request already carries that
            // precondition, such as the caller's own trusted header in forward mode
            boolean precondition = clientRequest != null && !notSent.contains(spec)
                    && "header".equalsIgnoreCase(spec.getIn())
                    && StandardRequestHeaders.isConditional(wireName);
            boolean conditionalWrite = precondition
                    && clientRequest.getMethod() != null
                    && !clientRequest.getMethod().isSafe();
            // Whatever the method: an If-Range the request carries keeps its Range. An earlier
            // input with the same wire name counts too: it is only sent once all are resolved
            boolean carried = precondition
                    && (StandardRequestHeaders.carriesPrecondition(clientRequest, wireName)
                            || resolvesHeader(resolved, wireName));
            // A consumed input is required unless it says required: false; only MCP tool
            // inputs default to optional (#977)
            boolean guardsWrite = conditionalWrite && spec.isRequiredOrDefault(true) && !carried;
            // Only a precondition is checked: rendering the template again costs a pass
            boolean unresolved = template != null && precondition
                    && (!missingVariables(template, parameters).isEmpty()
                            || rendersEmptyVariable(template, parameters));
            if (guardsWrite && unresolved) {
                refusedPreconditions.add(wireName);
                continue;
            }
            if (unresolved && carried) {
                // The precondition already on the request is kept as is
                continue;
            }
            if (unresolved && "If-Range".equalsIgnoreCase(wireName)) {
                // Left out, the If-Range would let a Range return part of a changed
                // representation: the request asks for the whole one instead (#1001)
                ifRangeRefused = true;
                continue;
            }
            if (unresolved) {
                // A safe request, or required: false: left out. Rendered, it could send an empty
                // entity tag such as "" that the upstream would answer with 412
                continue;
            }
            Object val;
            try {
                val = resolveInputParameterValue(spec, parameters);
            } catch (CallerRootExposedException e) {
                // The caller root whole fails the call rather than leaving the parameter out
                // (#998)
                throw e;
            } catch (RuntimeException e) {
                if (pathOverride) {
                    // Never fall back to the caller's value. The message quotes no value: a
                    // rendering error could.
                    throw new IllegalArgumentException("Unresolved template parameters in path"
                            + " parameter '" + spec.getName() + "': rendering failed", e);
                }
                logger.debug("Skipping parameter '{}' due to resolution error", spec.getName(), e);
                // A precondition that cannot be rendered has no value, as one whose variable is
                // missing: skipping it must not make a write unconditional (#1001)
                if (guardsWrite) {
                    refusedPreconditions.add(wireName);
                } else if (precondition && !carried && "If-Range".equalsIgnoreCase(wireName)) {
                    ifRangeRefused = true;
                }
                continue;
            }
            if (carried && (val == null || val.toString().isBlank())) {
                // The precondition already on the request is kept as is
                continue;
            }
            // A required precondition the caller left out (or sent empty) of a request that is
            // not safe: sending the write without it would make it unconditional (#1001)
            if (conditionalWrite && (val == null || val.toString().isBlank())) {
                if (guardsWrite) {
                    refusedPreconditions.add(wireName);
                } else if (val != null && "If-Range".equalsIgnoreCase(wireName)) {
                    // required: false and sent blank: left out, but its Range must not go
                    // alone, as for a blank If-Range of a safe request (#1001)
                    ifRangeRefused = true;
                }
                continue;
            }
            if (val == null) {
                if (pathOverride) {
                    // Defensive: unresolvedVariables already rejects a whole-value reference
                    // that resolves to nothing
                    String variable = wholeValueVariable(pathTemplate);
                    throw new IllegalArgumentException("Unresolved template parameters in path"
                            + " parameter '" + spec.getName() + "': ["
                            + (variable != null ? variable : pathTemplate) + "]");
                }
                continue;
            }
            try {
                if (notSent.contains(spec)) {
                    if (parameters != null && !supplied.contains(spec.getName())) {
                        parameters.put(spec.getName(), val);
                        if (pathValues != null && pathTemplate != null) {
                            pathValues.put(spec.getName(), val);
                        }
                    }
                    continue;
                }
                if (parameters != null) {
                    parameters.put(spec.getName(), val);
                }
                if (pathValues != null && pathTemplate != null) {
                    pathValues.put(spec.getName(), val);
                }
                resolved.add(new ResolvedInputParameter(spec, val));
            } catch (RuntimeException e) {
                if (pathOverride) {
                    // An override that cannot be recorded (an immutable call parameter map) would
                    // leave the caller's value in the path: fail rather than call another resource
                    throw new IllegalArgumentException("Cannot apply path parameter '"
                            + spec.getName() + "'", e);
                }
                logger.debug("Skipping parameter '{}' due to resolution error", spec.getName(), e);
            }
        }
        for (String wireName : refusedPreconditions) {
            if (!resolvesHeader(resolved, wireName)) {
                throw unresolvedPrecondition(wireName);
            }
        }
        if (ifRangeRefused && !resolvesHeader(resolved, "If-Range")) {
            StandardRequestHeaders.refuseIfRange(clientRequest);
        }
        return resolved;
    }

    /**
     * The value of one input parameter: its rendered {@code value} or {@code template}, the
     * operator's environment value, or the call parameter of the same name.
     *
     * @return the value, or {@code null} when the parameter is left out
     * @throws RuntimeException when the template cannot be rendered
     */
    static Object resolveInputParameterValue(InputParameterSpec spec,
            Map<String, Object> parameters) {
        String in = spec.getIn() == null ? "body" : spec.getIn();
        String template = spec.getValue() != null ? spec.getValue() : spec.getTemplate();

        if (template != null) {
            // The caller root alone is no input (#998)
            if (hasNoInputs(parameters) && !missingVariables(template, parameters).isEmpty()) {
                // Nothing can be substituted: omit the parameter, so an optional one is not sent
                // with its raw template text. The check is on the template, not on the rendered
                // value, so a caller value that itself contains "{{" is still sent (#858).
                return null;
            }
            // A whole-value placeholder keeps the parameter's type (#880)
            return Resolver.resolveValue(template, parameters);
        }
        if ("environment".equalsIgnoreCase(in)) {
            // The operator's value, never a call parameter (GHSA-23xc-9c84-r6qv)
            return System.getenv(spec.getName());
        }
        if (parameters != null && parameters.containsKey(spec.getName())) {
            Object value = parameters.get(spec.getName());
            // The caller root is no call parameter: taken by name, it would send every claim of
            // the token upstream (#998)
            return value instanceof CallerRoot ? null : value;
        }
        return null;
    }

    /**
     * Sends the resolved header and query parameters on {@code clientRequest}: a header under its
     * wire name, a query parameter appended to the request URI. Call it once the URI is set. Other
     * locations are not sent from here.
     */
    public static void applyInputParametersToRequest(Request clientRequest,
            List<ResolvedInputParameter> resolved) {
        for (ResolvedInputParameter parameter : resolved) {
            InputParameterSpec spec = parameter.spec();
            Object val = parameter.value();
            try {
                String in = spec.getIn() == null ? "body" : spec.getIn();
                String wireName = spec.getWireName() != null && !spec.getWireName().isBlank()
                        ? spec.getWireName() : spec.getName();
                if ("header".equalsIgnoreCase(in)) {
                    // A list is comma-separated, the OpenAPI "simple" style for headers
                    List<String> elements = listElements(val);
                    // A standard header (Accept, …) through its Restlet property (#1001). A
                    // value that cannot be parsed is not sent, except a precondition of an
                    // unsafe request, which fails the call as bad input. Either way, a copy with
                    // other letter case (a forwarded trusted header) is replaced rather than sent
                    // alongside (#998)
                    if (!StandardRequestHeaders.setOrDrop(clientRequest, wireName,
                            elements != null ? String.join(",", elements) : wireText(val))) {
                        logger.debug("Header parameter '{}' was not sent: its value cannot be "
                                + "parsed", spec.getName());
                    }
                } else if ("query".equalsIgnoreCase(in)) {
                    String ref = clientRequest.getResourceRef().toString();
                    for (String value : queryValues(spec, val)) {
                        ref = appendQueryParameter(ref, wireName, value);
                    }
                    clientRequest.setResourceRef(ref);
                }
            } catch (CallerClaimMissingException | CallerRootExposedException
                    | StandardRequestHeaders.InvalidPreconditionException e) {
                // A missing caller value, or the caller root whole, fails the call (#998),
                // rather than leaving the parameter out; sending the write without its
                // precondition would make it unconditional (#1001)
                throw e;
            } catch (RuntimeException e) {
                logger.debug("Skipping parameter '{}' due to resolution error", spec.getName(), e);
            }
        }
    }

    /**
     * @return {@code true} when an input already in {@code resolved} sends the header
     *         {@code wireName} with a non-blank value
     */
    private static boolean resolvesHeader(List<ResolvedInputParameter> resolved,
            String wireName) {
        for (ResolvedInputParameter parameter : resolved) {
            InputParameterSpec spec = parameter.spec();
            String name = spec.getWireName() != null && !spec.getWireName().isBlank()
                    ? spec.getWireName() : spec.getName();
            if ("header".equalsIgnoreCase(spec.getIn()) && wireName.equalsIgnoreCase(name)
                    && parameter.value() != null && !parameter.value().toString().isBlank()) {
                return true;
            }
        }
        return false;
    }

    private static StandardRequestHeaders.InvalidPreconditionException unresolvedPrecondition(
            String header) {
        // Names the header, never a value
        return new StandardRequestHeaders.InvalidPreconditionException(
                "No value for the " + header + " header of a request that is not safe");
    }

    /**
     * Appends one query parameter to a URL, with its name and value percent-encoded as RFC 3986
     * does ({@link #encodeQueryComponent}), after {@code ?} or {@code &} as the URL needs. Every
     * consumed query parameter goes through here, an API key placed in the query included (#841),
     * so a value with {@code +}, {@code &}, {@code =} or {@code #} reaches the API unchanged.
     *
     * @param ref the URL, which may already have a query
     * @param name the parameter name, not encoded
     * @param value the parameter value, not encoded
     * @return the URL with the parameter appended
     */
    public static String appendQueryParameter(String ref, String name, String value) {
        return ref + (ref.contains("?") ? '&' : '?')
                + encodeQueryComponent(name) + '=' + encodeQueryComponent(value);
    }

    /**
     * Percent-encodes a query parameter name or value as RFC 3986 does: a space is sent as
     * {@code %20}, never {@code +}, and a literal {@code +} as {@code %2B}. A {@code +} for a space
     * is a form-encoding convention that servers read differently: an AWS SigV4 signer reads it as
     * a literal plus sign while MinIO and S3 read it as a space, so the signature would not match
     * (#954).
     */
    static String encodeQueryComponent(String value) {
        return java.net.URLEncoder.encode(value, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
    }

    /**
     * The values of one query parameter, serialized as in OpenAPI (#851). A scalar gives one
     * value. A list, array or JSON array is serialized by {@code style}: {@code form} with
     * {@code explode} (the default) gives one value per element, so the parameter is repeated;
     * {@code form} without {@code explode} joins the elements with commas; {@code spaceDelimited}
     * and {@code pipeDelimited} join them with a space or {@code |}. An empty list gives no value,
     * so the parameter is left out.
     */
    static List<String> queryValues(InputParameterSpec spec, Object value) {
        List<String> elements = listElements(value);
        if (elements == null) {
            return List.of(wireText(value));
        }
        if (elements.isEmpty()) {
            return List.of();
        }
        String style = spec.getStyle() == null ? "form" : spec.getStyle();
        switch (style) {
            case "spaceDelimited":
                return List.of(String.join(" ", elements));
            case "pipeDelimited":
                return List.of(String.join("|", elements));
            default:
                return Boolean.FALSE.equals(spec.getExplode())
                        ? List.of(String.join(",", elements))
                        : elements;
        }
    }

    /** The elements of a list-like value as text, or {@code null} for a scalar. */
    private static List<String> listElements(Object value) {
        Iterable<?> items;
        if (value instanceof java.util.Collection<?> collection) {
            items = collection;
        } else if (value instanceof Object[] array) {
            items = java.util.Arrays.asList(array);
        } else if (value instanceof ArrayNode array) {
            items = array;
        } else {
            return null;
        }
        List<String> elements = new java.util.ArrayList<>();
        for (Object item : items) {
            if (item != null) {
                elements.add(wireText(item));
            }
        }
        return elements;
    }

    /**
     * The text sent for one value in a URI, a query parameter or a header: a map, or a JSON
     * object or array, as JSON (#1078), so an object input forwarded upstream stays
     * {@code {"flag":"NO"}} and is never written as {@code {flag=NO}}; a JSON scalar as its
     * text; anything else as {@code String.valueOf}.
     */
    static String wireText(Object value) {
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

    /**
     * Build a mapped JSON node from the output parameter specification and the client response
     * root.
     */
    public static JsonNode resolveOutputMappings(OutputParameterSpec spec, JsonNode clientRoot,
            ObjectMapper mapper) {
        return resolveOutputMappings(spec, clientRoot, mapper, null);
    }

    /**
     * Build a mapped JSON node from the output parameter specification and the client response
     * root, optionally resolving Mustache templates in {@code value} fields.
     *
     * <p>Extracted values are passed through with their upstream JSON type. Use
     * {@link #resolveExposedOutputMappings} for an exposed output contract, where values must be
     * coerced to their declared type.</p>
     *
     * @param parameters input parameters for Mustache resolution (may be null)
     */
    public static JsonNode resolveOutputMappings(OutputParameterSpec spec, JsonNode clientRoot,
            ObjectMapper mapper, Map<String, Object> parameters) {
        return resolveOutputMappings(spec, clientRoot, mapper, parameters, false,
                MappedOutputSize.budget("The mapped output", clientRoot));
    }

    /**
     * Build a mapped JSON node as {@link #resolveOutputMappings(OutputParameterSpec, JsonNode,
     * ObjectMapper)} does, charging every placed value to {@code budget}, so one result built
     * from several specifications (a consumed output projection) is bounded as a whole.
     *
     * @throws MappedOutputSize.TooLargeException once the result passes the budget
     */
    public static JsonNode resolveChargedOutputMappings(OutputParameterSpec spec,
            JsonNode clientRoot, ObjectMapper mapper, MappedOutputSize.Budget budget) {
        return resolveOutputMappings(spec, clientRoot, mapper, null, false, budget);
    }

    /**
     * Build a mapped JSON node for an <em>exposed</em> output contract (MCP tool result, REST
     * response, aggregate flow output): same shaping as {@link #resolveOutputMappings}, but every
     * extracted value is coerced to its declared type with {@link #coerceToDeclaredType}, so the
     * result conforms to the types the contract advertises.
     *
     * <p>Every placed value is charged to a {@link MappedOutputSize.Budget} as it is resolved:
     * properties that each map a large value fail the call once the result passes the bound,
     * before the next value is extracted.</p>
     *
     * @throws MappedOutputSize.TooLargeException once the result passes the bound
     */
    public static JsonNode resolveExposedOutputMappings(OutputParameterSpec spec,
            JsonNode clientRoot, ObjectMapper mapper) {
        return resolveOutputMappings(spec, clientRoot, mapper, null, true,
                MappedOutputSize.budget("The mapped output", clientRoot));
    }

    /**
     * Same as {@link #resolveExposedOutputMappings(OutputParameterSpec, JsonNode, ObjectMapper)},
     * with the caller's inputs, which the {@code {{name}}} placeholders of a mapping's filters
     * read (#1104).
     *
     * @param parameters the caller's inputs (may be {@code null})
     * @throws OutputSelectionException when a {@code select: single} mapping matches no element,
     *         or several
     */
    public static JsonNode resolveExposedOutputMappings(OutputParameterSpec spec,
            JsonNode clientRoot, ObjectMapper mapper, Map<String, Object> parameters) {
        return resolveOutputMappings(spec, clientRoot, mapper, parameters, true);
    }

    static JsonNode resolveOutputMappings(OutputParameterSpec spec, JsonNode clientRoot,
            ObjectMapper mapper, Map<String, Object> parameters, boolean coerce) {
        return resolveOutputMappings(spec, clientRoot, mapper, parameters, coerce,
                MappedOutputSize.budget("The mapped output", clientRoot));
    }

    /**
     * Build a mapped JSON node, charging each value to {@code budget} as it is placed: an
     * extracted value is a copy of what it selects (or the node itself for {@code $}), so it is
     * charged before the next one is extracted.
     */
    static JsonNode resolveOutputMappings(OutputParameterSpec spec, JsonNode clientRoot,
            ObjectMapper mapper, Map<String, Object> parameters, boolean coerce,
            MappedOutputSize.Budget budget) {
        if (spec == null) {
            return NullNode.instance;
        }

        String type = spec.getType();

        // value takes precedence — used for static/mock values
        if (spec.getValue() != null) {
            String resolved = resolveMustacheTemplate(spec.getValue(), parameters);
            JsonNode text = mapper.getNodeFactory().stringNode(resolved);
            budget.charge(text);
            return text;
        }

        if ("array".equalsIgnoreCase(type)) {
            JsonNode arrayRoot = OutputSelection.extract(spec, clientRoot, parameters);

            if (arrayRoot == null || !arrayRoot.isArray()) {
                return NullNode.instance;
            }

            ArrayNode outArray = mapper.createArrayNode();
            OutputParameterSpec items = spec.getItems();

            for (JsonNode element : arrayRoot) {
                if (items != null) {
                    // If item is an object with properties, build object
                    if ("object".equalsIgnoreCase(items.getType()) && items.getProperties() != null
                            && !items.getProperties().isEmpty()) {
                        ObjectNode outObj = mapper.createObjectNode();

                        for (OutputParameterSpec prop : items.getProperties()) {
                            String propName = prop.getName();
                            budget.charge(keySize(propName));
                            JsonNode val = resolveNestedProperty(prop, element, mapper, parameters,
                                    coerce, budget);

                            if (val == null || val instanceof NullNode) {
                                outObj.putNull(propName);
                            } else {
                                outObj.set(propName, val);
                            }
                        }

                        outArray.add(outObj);
                    } else {
                        // primitive or item-level mapping
                        if (items.getMapping() != null) {
                            JsonNode val = OutputSelection.extract(items, element, parameters);
                            val = Converter.applyMaxLengthIfNeeded(items, val);
                            if (coerce) {
                                val = coerceToDeclaredType(items, val, mapper);
                            }
                            outArray.add(charged(budget,
                                    val == null ? NullNode.instance : val));
                        } else {
                            outArray.add(charged(budget,
                                    coerce ? coerceToDeclaredType(items, element, mapper)
                                            : element));
                        }
                    }
                } else {
                    outArray.add(charged(budget, element));
                }
            }

            return outArray;
        } else if ("object".equalsIgnoreCase(type)) {
            // If this object represents a map of values, support spec.values
            if (spec.getValues() != null && spec.getMapping() != null) {
                JsonNode mapRoot = OutputSelection.extract(spec, clientRoot, parameters);

                if (mapRoot == null || !mapRoot.isObject()) {
                    return NullNode.instance;
                }

                ObjectNode outObj = mapper.createObjectNode();
                OutputParameterSpec valuesSpec = spec.getValues();

                mapRoot.properties().forEach(entry -> {
                    JsonNode mappedVal = null;
                    if (valuesSpec.getMapping() != null) {
                        mappedVal = OutputSelection.extract(valuesSpec, entry.getValue(),
                                parameters);
                    } else {
                        mappedVal = entry.getValue();
                    }
                    mappedVal = Converter.applyMaxLengthIfNeeded(valuesSpec, mappedVal);
                    if (coerce) {
                        mappedVal = coerceToDeclaredType(valuesSpec, mappedVal, mapper);
                    }
                    budget.charge(keySize(entry.getKey()));
                    outObj.set(entry.getKey(), charged(budget,
                            mappedVal == null ? NullNode.instance : mappedVal));
                });

                return outObj;
            }

            // An object without properties returns what its mapping selects (#1104)
            if (spec.getProperties().isEmpty() && spec.getMapping() != null) {
                JsonNode v = OutputSelection.extract(spec, clientRoot, parameters);
                return charged(budget, coerce ? coerceToDeclaredType(spec, v, mapper)
                        : v == null ? NullNode.instance : v);
            }

            ObjectNode outObj = mapper.createObjectNode();
            for (OutputParameterSpec prop : spec.getProperties()) {
                String propName = prop.getName();
                budget.charge(keySize(propName));
                JsonNode val = resolveNestedProperty(prop, clientRoot, mapper, parameters, coerce,
                        budget);
                if (val == null || val instanceof NullNode) {
                    outObj.putNull(propName);
                } else {
                    outObj.set(propName, val);
                }
            }
            return outObj;
        } else {
            // primitive/value mapping
            JsonNode v = OutputSelection.extract(spec, clientRoot, parameters);
            v = Converter.applyMaxLengthIfNeeded(spec, v);
            if (coerce) {
                v = coerceToDeclaredType(spec, v, mapper);
            }
            return charged(budget, v == null ? NullNode.instance : v);
        }
    }

    /** Charges {@code placed} to {@code budget} and returns it. */
    private static JsonNode charged(MappedOutputSize.Budget budget, JsonNode placed) {
        budget.charge(placed);
        return placed;
    }

    /** The characters a member key adds to a serialized object: quotes, colon and comma. */
    private static long keySize(String key) {
        return (key == null ? 4 : key.length()) + 4L;
    }

    /**
     * Coerce an extracted value to the parameter's declared type, so an exposed output conforms to
     * the type it advertises. Values that cannot be represented in the declared type become
     * {@code null} (every advertised value type is nullable):
     *
     * <ul>
     *   <li>{@code string} — text is kept; numbers and booleans become their text; objects and
     *       arrays become their JSON text;</li>
     *   <li>{@code number} — numbers are kept; numeric text is parsed; anything else is
     *       {@code null};</li>
     *   <li>{@code boolean} — booleans are kept; the text {@code true}/{@code false} (any case) is
     *       parsed; anything else is {@code null};</li>
     *   <li>{@code object} / {@code array} — kept only when the value has that JSON type;</li>
     *   <li>missing or unknown declared type — the value is returned unchanged.</li>
     * </ul>
     *
     * @param spec   the declared parameter (may be {@code null})
     * @param node   the extracted value (may be {@code null})
     * @param mapper Jackson mapper used to serialize containers declared as {@code string}
     * @return the coerced value, {@link NullNode} when not representable, or {@code node} as-is
     *         when it is {@code null}/JSON null or no known type is declared
     */
    public static JsonNode coerceToDeclaredType(OutputParameterSpec spec, JsonNode node,
            ObjectMapper mapper) {
        if (node == null || node.isNull() || node.isMissingNode() || spec == null
                || spec.getType() == null) {
            return node == null || node.isMissingNode() ? NullNode.instance : node;
        }

        JsonNodeFactory factory = JsonNodeFactory.instance;
        switch (spec.getType().toLowerCase()) {
            case "string":
                if (node.isString()) {
                    return node;
                }
                if (node.isValueNode()) {
                    return factory.stringNode(node.asString());
                }
                try {
                    return factory.stringNode(mapper.writeValueAsString(node));
                } catch (JacksonException e) {
                    return NullNode.instance;
                }
            case "number":
                if (node.isNumber()) {
                    return node;
                }
                if (node.isString()) {
                    try {
                        // Validate as a decimal, then parse its canonical form as JSON so the
                        // coerced node has the same type (int, long, double...) as a number that
                        // arrived as a JSON number.
                        String canonical = new BigDecimal(node.asString().trim()).toString();
                        return mapper.readTree(canonical);
                    } catch (NumberFormatException | JacksonException e) {
                        return NullNode.instance;
                    }
                }
                return NullNode.instance;
            case "boolean":
                if (node.isBoolean()) {
                    return node;
                }
                if (node.isString()) {
                    String text = node.asString().trim();
                    if ("true".equalsIgnoreCase(text)) {
                        return factory.booleanNode(true);
                    }
                    if ("false".equalsIgnoreCase(text)) {
                        return factory.booleanNode(false);
                    }
                }
                return NullNode.instance;
            case "object":
                return node.isObject() ? node : NullNode.instance;
            case "array":
                return node.isArray() ? node : NullNode.instance;
            default:
                return node;
        }
    }

    /**
     * Shape the object assembled by orchestrated step {@code mappings} against the declared
     * (orchestrated) {@code outputParameters}, so it conforms to the output contract they
     * advertise:
     *
     * <ul>
     *   <li>every declared parameter is present — {@code null} when its mapping did not
     *       resolve;</li>
     *   <li>a declared {@code object} with {@code properties} keeps every declared property
     *       (null-filled) and is {@code null} when the mapped value is not an object;</li>
     *   <li>a declared {@code array} with {@code items} has each element shaped by its
     *       {@code items} declaration and is {@code null} when the mapped value is not an
     *       array;</li>
     *   <li>leaf values are coerced with {@link #coerceToDeclaredType}.</li>
     * </ul>
     *
     * <p>Keys that are mapped but not declared are kept unchanged, so the shaping never removes
     * data a caller already receives.</p>
     *
     * @param outputParameters the declared orchestrated output parameters (may be {@code null})
     * @param assembled        the object assembled from step mappings
     * @param mapper           Jackson mapper
     * @return the shaped object, or {@code assembled} unchanged when nothing is declared
     */
    public static ObjectNode shapeStepOutput(List<OutputParameterSpec> outputParameters,
            ObjectNode assembled, ObjectMapper mapper) {
        if (outputParameters == null || outputParameters.isEmpty() || assembled == null) {
            return assembled;
        }
        ObjectNode shaped = assembled.deepCopy();
        for (OutputParameterSpec param : outputParameters) {
            if (param != null && param.getName() != null) {
                shaped.set(param.getName(),
                        shapeStepValue(param, assembled.get(param.getName()), mapper));
            }
        }
        return shaped;
    }

    /**
     * Shape one orchestrated output value against its declaration.
     *
     * @see #shapeStepOutput(List, ObjectNode, ObjectMapper)
     */
    static JsonNode shapeStepValue(OutputParameterSpec param, JsonNode value,
            ObjectMapper mapper) {
        if (value == null || value.isNull() || value.isMissingNode()) {
            return NullNode.instance;
        }
        String type = param.getType() != null ? param.getType().toLowerCase() : null;

        if ("object".equals(type)) {
            if (!value.isObject()) {
                return NullNode.instance;
            }
            if (param.getProperties() == null || param.getProperties().isEmpty()) {
                return value;
            }
            ObjectNode out = ((ObjectNode) value).deepCopy();
            for (OutputParameterSpec prop : param.getProperties()) {
                if (prop != null && prop.getName() != null) {
                    out.set(prop.getName(), shapeStepValue(prop, value.get(prop.getName()), mapper));
                }
            }
            return out;
        }

        if ("array".equals(type)) {
            if (!value.isArray()) {
                return NullNode.instance;
            }
            if (param.getItems() == null) {
                return value;
            }
            ArrayNode out = mapper.createArrayNode();
            for (JsonNode element : value) {
                out.add(shapeStepValue(param.getItems(), element, mapper));
            }
            return out;
        }

        return coerceToDeclaredType(param, value, mapper);
    }

    /**
     * Build a mock JSON object from output parameter {@code value} fields.
     * Mustache templates in values are resolved against the given parameters.
     *
     * @param outputParameters the output parameter specs
     * @param mapper           Jackson mapper
     * @param parameters       input parameters for Mustache resolution (may be null)
     * @return a JSON object, or {@code null} if no values could be built
     */
    public static JsonNode buildMockData(List<OutputParameterSpec> outputParameters,
            ObjectMapper mapper, Map<String, Object> parameters) {
        if (outputParameters == null || outputParameters.isEmpty()) {
            return null;
        }

        ObjectNode result = mapper.createObjectNode();

        for (OutputParameterSpec param : outputParameters) {
            JsonNode paramValue = buildMockValue(param, mapper, parameters);
            if (paramValue != null && !(paramValue instanceof NullNode)) {
                String fieldName = param.getName() != null ? param.getName() : "value";
                result.set(fieldName, paramValue);
            }
        }

        return result.size() > 0 ? result : null;
    }

    /**
     * Build a mock JSON node for a single output parameter. Resolves Mustache templates
     * in {@code value} fields and recurses into nested objects and arrays.
     *
     * @param param      the output parameter spec
     * @param mapper     Jackson mapper
     * @param parameters input parameters for Mustache resolution (may be null)
     * @return the mock JSON node, or {@link NullNode} if no value could be built
     */
    public static JsonNode buildMockValue(OutputParameterSpec param, ObjectMapper mapper,
            Map<String, Object> parameters) {
        if (param == null) {
            return NullNode.instance;
        }

        if (param.getValue() != null) {
            String resolved = resolveMustacheTemplate(param.getValue(), parameters);
            return mapper.getNodeFactory().stringNode(resolved);
        }

        String type = param.getType();

        if ("array".equalsIgnoreCase(type)) {
            ArrayNode arrayNode = mapper.createArrayNode();
            OutputParameterSpec items = param.getItems();
            if (items != null) {
                JsonNode itemValue = buildMockValue(items, mapper, parameters);
                if (itemValue != null && !(itemValue instanceof NullNode)) {
                    arrayNode.add(itemValue);
                }
            }
            return arrayNode;
        }

        if ("object".equalsIgnoreCase(type)) {
            ObjectNode objectNode = mapper.createObjectNode();
            if (param.getProperties() != null) {
                for (OutputParameterSpec prop : param.getProperties()) {
                    JsonNode propValue = buildMockValue(prop, mapper, parameters);
                    if (propValue != null && !(propValue instanceof NullNode)) {
                        String propName = prop.getName() != null ? prop.getName() : "property";
                        objectNode.set(propName, propValue);
                    }
                }
            }
            return objectNode.size() > 0 ? objectNode : NullNode.instance;
        }

        return NullNode.instance;
    }

    /**
     * Resolve a nested output property (an object property or an array item property) against
     * {@code root}, honouring its declared shape the same way a root-level parameter is honoured:
     *
     * <ul>
     *   <li>a static {@code value} is emitted as-is (Mustache-resolved);</li>
     *   <li>an {@code array} with a {@code mapping} and {@code items} is shaped element by element;
     *   </li>
     *   <li>an {@code object} with {@code values} and a {@code mapping} is shaped as a map;</li>
     *   <li>an {@code object} with {@code properties} is assembled from them — against
     *       {@code root} when it has no {@code mapping}, or against the extracted node when it
     *       has one (the same relative rule that applies to array {@code items});</li>
     *   <li>anything else is extracted by its {@code mapping} and passed through.</li>
     * </ul>
     */
    static JsonNode resolveNestedProperty(OutputParameterSpec prop, JsonNode root,
            ObjectMapper mapper, Map<String, Object> parameters) {
        return resolveNestedProperty(prop, root, mapper, parameters, false);
    }

    static JsonNode resolveNestedProperty(OutputParameterSpec prop, JsonNode root,
            ObjectMapper mapper, Map<String, Object> parameters, boolean coerce) {
        return resolveNestedProperty(prop, root, mapper, parameters, coerce,
                MappedOutputSize.budget("The mapped output", root));
    }

    static JsonNode resolveNestedProperty(OutputParameterSpec prop, JsonNode root,
            ObjectMapper mapper, Map<String, Object> parameters, boolean coerce,
            MappedOutputSize.Budget budget) {
        if (prop.getValue() != null) {
            return resolveOutputMappings(prop, root, mapper, parameters, coerce, budget);
        }

        String type = prop.getType();
        String mapping = prop.getMapping();

        if ("array".equalsIgnoreCase(type) && mapping != null && prop.getItems() != null) {
            return resolveOutputMappings(prop, root, mapper, parameters, coerce, budget);
        }

        if ("object".equalsIgnoreCase(type)) {
            if (prop.getValues() != null && mapping != null) {
                return resolveOutputMappings(prop, root, mapper, parameters, coerce, budget);
            }
            if (prop.getProperties() != null && !prop.getProperties().isEmpty()) {
                if (mapping == null) {
                    return resolveOutputMappings(prop, root, mapper, parameters, coerce, budget);
                }
                JsonNode subRoot = OutputSelection.extract(prop, root, parameters);
                if (subRoot == null || !subRoot.isObject()) {
                    return NullNode.instance;
                }
                return resolveOutputMappings(prop, subRoot, mapper, parameters, coerce, budget);
            }
        }

        JsonNode val = OutputSelection.extract(prop, root, parameters);
        val = Converter.applyMaxLengthIfNeeded(prop, val);
        return charged(budget, coerce ? coerceToDeclaredType(prop, val, mapper) : val);
    }
}
