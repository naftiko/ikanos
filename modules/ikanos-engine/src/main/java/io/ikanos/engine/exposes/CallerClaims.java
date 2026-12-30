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
package io.ikanos.engine.exposes;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.restlet.Request;
import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.validation.CallerRoot;
import io.ikanos.engine.util.Resolver;

/**
 * The caller's validated identity, as templates read it: {@code {{auth.claims.sub}}},
 * {@code {{auth.claims.roles}}} (#998).
 *
 * <p>Built once per request, where the request enters the adapter, from the claims of the OAuth 2.1
 * token that {@link OAuth2AuthenticationRestlet} validated. Never from anything the client sends:
 * a client value can never stand in for the claims ({@link Resolver#requireCallerValues}).</p>
 *
 * <p>Each claim value is reduced to text a consumed API can receive in a header, a query or a
 * body: a string, number or boolean as is; a date ({@code exp}, {@code iat}), as a {@code Date} or
 * an {@code Instant}, as seconds since the epoch; an array of them joined with commas; an object as a
 * nested map, so {@code {{auth.claims.realm_access.roles}}} works. A claim whose name holds dots,
 * such as {@code tenant.id} or {@code https://example.com/roles}, is also placed at that path, so
 * a template reads it as an identity header does ({@link #claim}): the claim of that exact name
 * first. A value outside {@link IdentityValues#strict} (too long, surrounded by whitespace, or
 * with characters that could split a header or a list) is left out, so a template that reads it
 * fails the call ({@code CallerClaimMissingException}) instead of sending it.</p>
 */
public final class CallerClaims {

    /** Key of the claims map under {@link Resolver#CALLER_ROOT}. */
    public static final String CLAIMS = "claims";

    /**
     * The caller root of the MCP request being dispatched on this thread. The MCP transport sets
     * it around the dispatch, since the protocol handlers only see the JSON-RPC message; it is read
     * once, before any upstream call. It is this class's own: Restlet's current request is replaced
     * by the first outbound call on the thread.
     */
    private static final ThreadLocal<Map<String, Object>> CURRENT = new ThreadLocal<>();

    /**
     * Whether the MCP request being dispatched on this thread came without a credential, let
     * through by {@code authentication.required: false} ({@link AccessControl#isAnonymous}). Set
     * next to {@link #CURRENT} by {@link #runAs(Map, boolean, Supplier)}.
     */
    private static final ThreadLocal<Boolean> ANONYMOUS = new ThreadLocal<>();

    private CallerClaims() {}

    /**
     * @return the caller root of a request ({@code {claims: {...}}}), or {@code null} when the
     *         request carries no validated OAuth 2.1 token
     */
    public static Map<String, Object> of(Request request) {
        Object claims = request == null ? null
                : request.getAttributes().get(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE);
        if (!(claims instanceof JWTClaimsSet validated)) {
            return null;
        }
        return of(validated.getClaims());
    }

    /**
     * The caller root of claims an application that embeds the engine has validated itself, such
     * as the claims of the JWT a Spring Security resource server accepted, for a call it makes
     * directly to a handler with no exposed server in between (#1126). Built with the same rules
     * as {@link #of(Request)}; bind it to the call with {@link #runAs}.
     *
     * <p>The engine does not validate these claims: passing them asserts that the caller holds
     * them.</p>
     *
     * <p>A claim with a {@code null} value, as a token's {@code "tenant": null}, reads as a claim
     * the caller does not hold: a template that reads it fails and an access check that requires
     * it denies the call. A claim without a name is left out.</p>
     *
     * @param claims the validated claims, by claim name, or {@code null}
     * @return the caller root ({@code {claims: {...}}}), or {@code null} for {@code null} claims
     */
    public static Map<String, Object> of(Map<String, Object> claims) {
        return claims == null ? null
                : new CallerRoot(Map.of(CLAIMS, view(claims)), claims);
    }

    /**
     * Puts the caller root into template parameters, after the request inputs: unless an input
     * already uses the name {@code auth}, in which case the input is kept (as before #998) and
     * {@code {{auth.claims...}}} templates fail rather than read it. Dotted keys starting with
     * {@code auth.claims}, {@code this} steps skipped (such as {@code this.auth.claims.sub}),
     * which a template would read before the root, are removed.
     *
     * @param parameters the parameters templates are rendered with, changed in place
     * @param root the caller root from {@link #of}, or {@code null}
     */
    public static void putInto(Map<String, Object> parameters, Map<String, Object> root) {
        parameters.keySet().removeIf(Resolver::shadowsCallerClaims);
        if (root != null && !parameters.containsKey(Resolver.CALLER_ROOT)) {
            parameters.put(Resolver.CALLER_ROOT, root);
        }
    }

    /**
     * Runs {@code work} with {@code root} as the caller root of this thread (MCP over HTTP), and
     * clears it afterwards. Whether the caller came without a credential ({@link #isAnonymous})
     * stays as it is on this thread: unset, such as for an application that embeds the engine
     * and calls a handler with the claims it validated itself (#1126), it is not anonymous.
     */
    public static <T> T runAs(Map<String, Object> root, Supplier<T> work) {
        return runAs(root, isAnonymous(), work);
    }

    /**
     * Runs {@code work} with {@code root} as the caller root of this thread (MCP over HTTP), and
     * {@code anonymous} as whether the request came without a credential, let through by
     * {@code authentication.required: false} ({@link AccessControl#isAnonymous}); clears both
     * afterwards. A read made while the request runs, such as of a resource a prompt embeds,
     * checks both against the resource's requirement, as a {@code resources/read} would.
     */
    public static <T> T runAs(Map<String, Object> root, boolean anonymous, Supplier<T> work) {
        Map<String, Object> previous = CURRENT.get();
        Boolean previousAnonymous = ANONYMOUS.get();
        CURRENT.set(root);
        ANONYMOUS.set(anonymous);
        try {
            return work.get();
        } finally {
            if (previous == null) {
                CURRENT.remove();
            } else {
                CURRENT.set(previous);
            }
            if (previousAnonymous == null) {
                ANONYMOUS.remove();
            } else {
                ANONYMOUS.set(previousAnonymous);
            }
        }
    }

    /**
     * @return whether the request dispatched on this thread came without a credential
     *         ({@link #runAs(Map, boolean, Supplier)}); {@code false} outside of one
     */
    public static boolean isAnonymous() {
        return Boolean.TRUE.equals(ANONYMOUS.get());
    }

    /**
     * The validated claims of the caller of this thread, as its token carries them, for an access
     * check made while the request runs ({@link AccessControl#check}); {@code null} when there is
     * none: no token, or no {@link #runAs}.
     */
    public static Map<String, Object> currentValidatedClaims() {
        return CURRENT.get() instanceof CallerRoot root
                ? root.validatedClaims() : null;
    }

    /** @return the caller root set by {@link #runAs} on this thread, or {@code null}. */
    public static Map<String, Object> current() {
        return CURRENT.get();
    }

    /**
     * The text of one claim, for an identity header. A name that is a claim of its own (such as
     * Auth0's {@code https://example.com/roles}) is read as is; otherwise a dotted name is a path
     * into nested claims, such as {@code realm_access.roles}.
     *
     * @param root the caller root from {@link #of}, may be {@code null}
     * @return the claim text, or {@code null} when the token does not carry a usable value
     */
    public static String claim(Map<String, Object> root, String name) {
        if (root == null || !(root.get(CLAIMS) instanceof Map<?, ?> claims) || name == null) {
            return null;
        }
        Object value = claims.get(name);
        if (value == null && name.contains(".")) {
            Object current = claims;
            for (String segment : name.split("\\.", -1)) {
                current = current instanceof Map<?, ?> map ? map.get(segment) : null;
            }
            value = current;
        }
        return value instanceof String text ? text
                : value instanceof Boolean flag ? flag.toString() : null;
    }

    /** The claims as templates read them: see the class description. */
    static Map<String, Object> view(Map<String, Object> claims) {
        Map<String, Object> view = new LinkedHashMap<>();
        List<String> rejected = new ArrayList<>();
        if (claims != null) {
            claims.forEach((name, value) -> {
                // A claim without a name, or with a null value (#1556), is not in the view
                Object text = name == null ? null : text(value);
                if (text != null) {
                    view.put(name, text);
                } else if (name != null && name.contains(".")) {
                    rejected.add(name);
                }
            });
            // A template reads {{auth.claims.tenant.id}} as a path: place each dotted claim at
            // its path too, over a nested claim of the same path, as claim(...) reads it first
            new ArrayList<>(view.entrySet()).forEach(entry -> {
                if (entry.getKey() != null && entry.getKey().contains(".")) {
                    placeAtPath(view, entry.getKey().split("\\.", -1), entry.getValue());
                }
            });
            // A dotted claim left out still hides its path, so a nested claim never stands in for
            // it: reading it fails, or omits the identity header, as the exact name would
            rejected.forEach(name -> removeAtPath(view, name.split("\\.", -1)));
        }
        return unmodifiable(view);
    }

    /** Removes the value at {@code path} in {@code view}, if any. */
    private static void removeAtPath(Map<String, Object> view, String[] path) {
        Map<?, ?> current = view;
        for (int i = 0; i < path.length - 1; i++) {
            if (!(current.get(path[i]) instanceof Map<?, ?> next)) {
                return;
            }
            current = next;
        }
        current.remove(path[path.length - 1]);
    }

    /**
     * Puts {@code value} at {@code path} in {@code view}, unless a step of the path is a value
     * rather than an object, or empty: the claim is then only read by its exact name.
     */
    @SuppressWarnings("unchecked")
    private static void placeAtPath(Map<String, Object> view, String[] path, Object value) {
        for (String step : path) {
            if (step.isEmpty()) {
                return;
            }
        }
        Map<String, Object> current = view;
        for (int i = 0; i < path.length - 1; i++) {
            Object next = current.get(path[i]);
            if (next == null) {
                next = new LinkedHashMap<String, Object>();
                current.put(path[i], next);
            } else if (!(next instanceof Map)) {
                return;
            }
            current = (Map<String, Object>) next;
        }
        String last = path[path.length - 1];
        if (!(current.get(last) instanceof Map)) {
            current.put(last, value);
        }
    }

    /**
     * @return an unmodifiable copy of {@code view} and its nested maps; a copy, since a dotted
     *         claim and its path share their nested maps
     */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> unmodifiable(Map<String, Object> view) {
        Map<String, Object> copy = new LinkedHashMap<>();
        view.forEach((name, value) -> copy.put(name, value instanceof Map<?, ?> nested
                ? unmodifiable((Map<String, Object>) nested) : value));
        return Collections.unmodifiableMap(copy);
    }

    /** @return the text of a claim value, a nested view, or {@code null} to leave it out */
    @SuppressWarnings("unchecked")
    private static Object text(Object value) {
        if (value instanceof java.util.Date date) {
            // exp, iat, nbf and auth_time: seconds since the epoch, as in the token
            return String.valueOf(date.getTime() / 1000);
        }
        if (value instanceof java.time.Instant instant) {
            // the same claims as an embedding application holds them (Spring Security's Jwt)
            return String.valueOf(instant.getEpochSecond());
        }
        if (value instanceof Boolean) {
            // kept a boolean, so a section over a false claim does not render
            return value;
        }
        if (value instanceof String || value instanceof Number) {
            return IdentityValues.strict(String.valueOf(value));
        }
        if (value instanceof Map<?, ?> nested) {
            Map<String, Object> view = new LinkedHashMap<>();
            ((Map<String, Object>) nested).forEach((name, element) -> {
                Object text = text(element);
                if (text != null) {
                    view.put(name, text);
                }
            });
            return view;
        }
        if (value instanceof Collection<?> values) {
            List<String> elements = new ArrayList<>();
            for (Object element : values) {
                boolean scalar = element instanceof String || element instanceof Number
                        || element instanceof Boolean;
                String text = scalar ? IdentityValues.strict(String.valueOf(element)) : null;
                if (text == null) {
                    return null;
                }
                elements.add(text);
            }
            String joined = String.join(",", elements);
            return elements.isEmpty() || joined.length() > IdentityValues.MAX_LENGTH ? null : joined;
        }
        return null;
    }
}
