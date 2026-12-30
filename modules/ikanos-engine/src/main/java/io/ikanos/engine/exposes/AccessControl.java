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

import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.validation.AuthorizationRules;

/**
 * Checks the {@code authorization} block of an exposed adapter, resource, operation or tool: what
 * the caller's token, validated by {@link OAuth2AuthenticationRestlet}, must carry to make the call
 * (#999).
 *
 * <p>Shared by the REST and MCP adapters. The nearest level wins ({@link #nearest}). A call that
 * does not meet it is refused with {@code 403} before any upstream request: {@link #enforce} marks
 * the response with a {@link Denial}, and the OAuth2 restlet in front of the adapter turns it into
 * the {@code WWW-Authenticate: Bearer error="insufficient_scope"} challenge (RFC 6750 §3.1), so
 * the MCP adapter's challenge keeps its {@code resource_metadata} parameter.</p>
 */
public final class AccessControl extends AuthorizationRules {

    /** Response attribute holding the {@link Denial} of a call refused by {@link #enforce}. */
    public static final String DENIAL_ATTRIBUTE = "io.ikanos.oauth2.accessDenial";

    /**
     * Request attribute set by the authentication restlet of an adapter with
     * {@code authentication.required: false} when it lets a request without a credential through
     * (#1291). Only such a restlet sets it: a request that reaches the adapter without it carried a
     * valid credential, or the adapter has no authentication.
     */
    public static final String ANONYMOUS_ATTRIBUTE = "io.ikanos.auth.anonymous";

    /**
     * Response attribute set by {@link #requireCredential} on a request without a credential that
     * reached a call needing one: the authentication restlet in front of the adapter answers it with
     * the challenge of its scheme, so the client signs in at that point (#1291).
     */
    public static final String CHALLENGE_ATTRIBUTE = "io.ikanos.auth.challenge";

    /**
     * Why a call was refused.
     *
     * @param scopes the scopes sent back in the challenge's {@code scope} parameter so the client
     *        can ask for them: those the call requires, then, for MCP, the ones the token already
     *        holds that the adapter still requires elsewhere; empty when the token holds every
     *        required scope and only a claim falls short
     * @param description the challenge's {@code error_description}; it names what is missing,
     *        never a value of the token or the allowed claim values
     */
    public record Denial(List<String> scopes, String description) {
    }

    private AccessControl() {}

    /** Marks a request without a credential let through by an optional authentication. */
    public static void markAnonymous(Request request) {
        request.getAttributes().put(ANONYMOUS_ATTRIBUTE, Boolean.TRUE);
    }

    /** @return whether an optional authentication let this request through without a credential. */
    public static boolean isAnonymous(Request request) {
        return request != null
                && Boolean.TRUE.equals(request.getAttributes().get(ANONYMOUS_ATTRIBUTE));
    }

    /**
     * Refuses a request without a credential that needs one: sets the response to {@code 401} and
     * asks the authentication restlet in front of the adapter for the challenge of its scheme.
     */
    public static void requireCredential(Response response) {
        response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
        response.setEntity("Unauthorized", MediaType.TEXT_PLAIN);
        response.getAttributes().put(CHALLENGE_ATTRIBUTE, Boolean.TRUE);
    }

    /** @return whether {@link #requireCredential} refused this response. */
    public static boolean isChallengeRequired(Response response) {
        return Boolean.TRUE.equals(response.getAttributes().get(CHALLENGE_ATTRIBUTE));
    }

    /**
     * Lets the call through when the validated token meets the requirement. Otherwise sets the
     * response to {@code 403}, attaches the {@link Denial} under {@link #DENIAL_ATTRIBUTE} and
     * returns {@code false}: the caller must stop handling the request.
     *
     * @param requirement the requirement that applies, or {@code null} for none
     * @return {@code true} when the call may proceed
     */
    public static boolean enforce(AuthorizationSpec requirement, Request request,
            Response response) {
        return enforce(requirement, Set.of(), request, response);
    }

    /**
     * Same as {@link #enforce(AuthorizationSpec, Request, Response)}, except that a challenge
     * for missing scopes also asks for the scopes the token already holds and that are in
     * {@code stillRequired}, as MCP's Scope Challenge Handling (2025-11-25) asks, so a client that
     * steps up its authorization does not lose the scopes its other calls need.
     *
     * @param stillRequired every scope the adapter requires somewhere ({@link #requiredScopes})
     */
    public static boolean enforce(AuthorizationSpec requirement, Collection<String> stillRequired,
            Request request, Response response) {
        // 'access' alone is checked before, from whether the request carries a credential (#1291)
        if (requirement == null || !requirement.requiresClaims()) {
            return true;
        }
        Object claims = request.getAttributes()
                .get(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE);
        Denial denial = claims instanceof JWTClaimsSet validated
                ? check(requirement, validated, stillRequired)
                : noToken(requirement);
        if (denial == null) {
            return true;
        }
        response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
        response.setEntity("Forbidden", MediaType.TEXT_PLAIN);
        response.getAttributes().put(DENIAL_ATTRIBUTE, denial);
        return false;
    }

    /**
     * Checks a requirement against claims an application that embeds the engine has validated
     * itself, for a call it makes directly to a handler with no exposed server in between (#1126).
     * The rules are those of {@link #enforce}: scopes from {@code scope} and {@code scp}, dotted
     * claim paths, one of the allowed values.
     *
     * <p>The engine does not validate these claims: passing them asserts that the caller holds
     * them.</p>
     *
     * <p>This applies {@code authorization} only and never stands in for {@code authentication}:
     * a {@code null} requirement passes whatever the claims, even none. When the adapter declares
     * {@code authentication}, the embedding application must itself refuse a caller without
     * validated claims, as the authentication chain refuses a request without a token over
     * HTTP.</p>
     *
     * @param requirement the requirement that applies, or {@code null} for none: for an MCP tool,
     *        {@link io.ikanos.engine.exposes.mcp.McpServerAdapter#requirementFor}, which finds the
     *        tool by the name {@code handleToolCall} receives
     * @param claims the validated claims, by claim name, or {@code null} when the caller has none
     * @return {@code null} when the call may proceed, always so for a {@code null} requirement or
     *         one with {@code access: anonymous}, else why it may not: when a requirement applies,
     *         missing claims get the denial of a request without a validated token
     */
    public static Denial check(AuthorizationSpec requirement, Map<String, Object> claims) {
        if (requirement == null || requirement.isAnonymous()) {
            return null;
        }
        if (claims == null) {
            return noToken(requirement);
        }
        JWTClaimsSet.Builder validated = new JWTClaimsSet.Builder();
        claims.forEach(validated::claim);
        return check(requirement, validated.build(), Set.of());
    }

    /** The denial of a call whose caller holds no validated token. */
    private static Denial noToken(AuthorizationSpec requirement) {
        return new Denial(requirement.getScopes(), "No validated access token");
    }

    /**
     * Whether the request's validated token meets the requirement, without answering anything:
     * for a decision that is not a refusal of the request, such as which tasks a subscription
     * may watch.
     *
     * @param requirement the requirement that applies, or {@code null} for none
     */
    public static boolean allows(AuthorizationSpec requirement, Request request) {
        if (requirement == null) {
            return true;
        }
        Object claims = request.getAttributes()
                .get(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE);
        return claims instanceof JWTClaimsSet validated && check(requirement, validated) == null;
    }

    /**
     * Checks a requirement against validated claims.
     *
     * @return {@code null} when the claims meet the requirement, else why they don't
     */
    static Denial check(AuthorizationSpec requirement, JWTClaimsSet claims) {
        return check(requirement, claims, Set.of());
    }

    /**
     * Checks a requirement against validated claims. A denial for a missing scope asks for the
     * required scopes, then for the granted ones in {@code stillRequired}; a denial for a claim
     * asks for no scope, since the token already holds every required one.
     *
     * @return {@code null} when the claims meet the requirement, else why they don't
     */
    static Denial check(AuthorizationSpec requirement, JWTClaimsSet claims,
            Collection<String> stillRequired) {
        Set<String> granted = tokenScopes(claims);
        for (String scope : requirement.getScopes()) {
            if (!granted.contains(scope)) {
                Set<String> challenged = new LinkedHashSet<>(requirement.getScopes());
                for (String held : granted) {
                    if (stillRequired.contains(held)) {
                        challenged.add(held);
                    }
                }
                return new Denial(List.copyOf(challenged),
                        "Required scope '" + scope + "' not present in token");
            }
        }
        for (Map.Entry<String, List<String>> claim : requirement.getClaims().entrySet()) {
            if (!holdsOneOf(claimValue(claims, claim.getKey()), claim.getValue())) {
                return new Denial(List.of(),
                        "Token claim '" + claim.getKey() + "' does not hold an allowed value");
            }
        }
        return null;
    }

    /**
     * The scopes granted by a token: its {@code scope} claim (RFC 8693 / RFC 9068, space-separated)
     * and its {@code scp} claim (Azure AD, Okta), each read as a string or an array of strings.
     */
    public static Set<String> tokenScopes(JWTClaimsSet claims) {
        Set<String> scopes = new LinkedHashSet<>();
        addScopes(claims.getClaim("scope"), scopes);
        addScopes(claims.getClaim("scp"), scopes);
        return scopes;
    }

    private static void addScopes(Object claim, Set<String> scopes) {
        if (claim instanceof String value) {
            for (String scope : value.trim().split("\\s+")) {
                if (!scope.isEmpty()) {
                    scopes.add(scope);
                }
            }
        } else if (claim instanceof Collection<?> values) {
            for (Object value : values) {
                addScopes(value, scopes);
            }
        }
    }

    /**
     * The value of a claim. A name that is a claim of its own (such as the namespaced
     * {@code https://example.com/roles} of Auth0) is read as is; otherwise a dotted name is a path
     * into nested claims, such as Keycloak's {@code realm_access.roles}.
     *
     * @return the value, or {@code null} when the token does not carry it
     */
    static Object claimValue(JWTClaimsSet claims, String name) {
        // A claim of that exact name wins, even when its value is null: a dotted name falls back to
        // a nested path only when the token has no claim of that name at all.
        if (claims.getClaims().containsKey(name) || !name.contains(".")) {
            return claims.getClaim(name);
        }
        Object current = claims.getClaims();
        for (String segment : name.split("\\.", -1)) {
            if (!(current instanceof Map<?, ?> map)) {
                return null;
            }
            current = map.get(segment);
        }
        return current;
    }

    /**
     * Whether a claim value is one of the allowed values, or, for an array, contains one. Values
     * are compared as exact strings; a number or a boolean is compared by its text.
     */
    static boolean holdsOneOf(Object value, List<String> allowed) {
        if (value instanceof Collection<?> values) {
            for (Object element : values) {
                if (isScalar(element) && allowed.contains(String.valueOf(element))) {
                    return true;
                }
            }
            return false;
        }
        return isScalar(value) && allowed.contains(String.valueOf(value));
    }

    private static boolean isScalar(Object value) {
        return value instanceof String || value instanceof Number || value instanceof Boolean;
    }

    /**
     * Checks an adapter as it starts: {@link #validate} refuses an {@code authorization} that
     * cannot be enforced, and {@link #unenforcedScopesWarning} is logged as a warning, since a
     * capability written for 1.0.0-beta9 otherwise starts accepting tokens it used to refuse
     * without a word.
     *
     * @throws IllegalArgumentException as {@link #validate} does
     */
    public static void checkAtStartup(ServerSpec adapter, boolean stdio,
            Map<String, AuthorizationSpec> declared) {
        validate(adapter, stdio, declared);
        String warning = stdio ? null : unenforcedScopesWarning(adapter, declared);
        if (warning != null) {
            Context.getCurrentLogger().warning(warning);
        }
    }
}
