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
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.ServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;

/**
 * The load-time rules of the {@code authorization} blocks of exposed adapters, resources,
 * operations, tools and prompts (#999): where they are declared, which one applies, and what
 * the engine refuses or warns about when it loads a capability. The engine's
 * {@code AccessControl} extends it with what checks a call.
 */
public class AuthorizationRules {

    /** Utility class: extended by the engine's {@code AccessControl} only. */
    protected AuthorizationRules() {
    }

    // ─── Load-time validation ───────────────────────────────────────────────────

    /** Every {@code authorization} declared in a REST adapter, keyed by where it is declared. */
    public static Map<String, AuthorizationSpec> declaredIn(RestServerSpec adapter) {
        Map<String, AuthorizationSpec> declared = new LinkedHashMap<>();
        put(declared, "the adapter", adapter.getAuthorization());
        adapter.getResources().forEach((resourceName, resource) -> {
            put(declared, "resource '" + resourceName + "'", resource.getAuthorization());
            resource.getOperations().forEach((operationName, operation) -> put(declared,
                    "operation '" + resourceName + "." + operationName + "'",
                    operation.getAuthorization()));
        });
        return declared;
    }

    /** Every {@code authorization} declared in an MCP adapter, keyed by where it is declared. */
    public static Map<String, AuthorizationSpec> declaredIn(McpServerSpec adapter) {
        Map<String, AuthorizationSpec> declared = new LinkedHashMap<>();
        put(declared, "the adapter", adapter.getAuthorization());
        adapter.getTools().forEach((toolName, tool) ->
                put(declared, "tool '" + toolName + "'", tool.getAuthorization()));
        adapter.getResources().forEach((resourceName, resource) ->
                put(declared, "resource '" + resourceName + "'", resource.getAuthorization()));
        adapter.getPrompts().forEach((promptName, prompt) ->
                put(declared, "prompt '" + promptName + "'", prompt.getAuthorization()));
        return declared;
    }

    /** Every scope required by at least one of the {@code declared} requirements. */
    public static Set<String> requiredScopes(Map<String, AuthorizationSpec> declared) {
        Set<String> scopes = new LinkedHashSet<>();
        declared.values().forEach(requirement -> scopes.addAll(requirement.getScopes()));
        return scopes;
    }

    /**
     * The warning for an adapter whose {@code authentication.scopes} were required on every call
     * up to 1.0.0-beta9 and are no longer required by anything (#999): it lists scopes, but
     * declares no {@code authorization} at any level, so any valid token gets through.
     *
     * @return the warning, or {@code null} when the adapter lists no scope or requires one
     */
    public static String unenforcedScopesWarning(ServerSpec adapter,
            Map<String, AuthorizationSpec> declared) {
        // An 'access' alone requires no scope (#1291)
        if (declared.values().stream().anyMatch(AuthorizationSpec::requiresClaims)
                || !(adapter.getAuthentication() instanceof OAuth2AuthenticationSpec oauth2)
                || oauth2.getScopes() == null || oauth2.getScopes().isEmpty()
                || schedulesAdminScope(adapter).containsAll(oauth2.getScopes())) {
            return null;
        }
        return adapter.getType().toUpperCase(Locale.ROOT) + " adapter '"
                + adapter.getNamespace() + "' lists 'authentication.scopes' "
                + oauth2.getScopes() + " but declares no 'authorization': since 1.0.0-beta10"
                + " these scopes are no longer required, so any valid token is accepted. Declare"
                + " 'authorization: {scopes: [...]}' on the adapter to keep requiring them.";
    }

    /**
     * {@link #unenforcedScopesWarning} for every REST and MCP adapter of a document, for
     * {@code ikanos validate}. An MCP adapter on stdio is left out: it validates no token.
     */
    public static List<String> findWarnings(IkanosSpec spec) {
        List<String> warnings = new ArrayList<>();
        for (ServerSpec adapter : exposesOf(spec)) {
            String warning = null;
            if (adapter instanceof RestServerSpec rest) {
                warning = unenforcedScopesWarning(rest, declaredIn(rest));
            } else if (adapter instanceof McpServerSpec mcp && !mcp.isStdio()) {
                warning = unenforcedScopesWarning(mcp, declaredIn(mcp));
            }
            if (warning != null) {
                warnings.add(warning);
            }
        }
        return warnings;
    }

    /** The scope an MCP adapter reads for {@code schedules.adminScope}, which requires nothing. */
    private static List<String> schedulesAdminScope(ServerSpec adapter) {
        return adapter instanceof McpServerSpec mcp && mcp.getSchedules() != null
                && mcp.getSchedules().getAdminScope() != null
                        ? List.of(mcp.getSchedules().getAdminScope()) : List.of();
    }

    private static void put(Map<String, AuthorizationSpec> declared, String where,
            AuthorizationSpec requirement) {
        if (requirement != null) {
            declared.put(where, requirement);
        }
    }

    /**
     * Fails the capability at load time when an {@code authorization} cannot be enforced: scopes or
     * claims on an adapter that does not validate OAuth 2.1 tokens (other authentication, none, or
     * the MCP stdio transport), a required scope the adapter does not recognize
     * ({@code authentication.scopes}), a requirement that says nothing, or a claim that lists no
     * allowed value. Also, for {@code access} (#1291): {@code access} anywhere but on an MCP adapter
     * with {@code authentication}, {@code access: anonymous} together with scopes or claims, and
     * {@code access: anonymous} on an adapter whose {@code authentication} is required. The schema
     * and the ruleset report the same problems at lint time.
     *
     * @param adapter the exposed adapter
     * @param stdio whether the adapter is an MCP adapter on the stdio transport
     * @param declared every {@code authorization} of the adapter, keyed by where it is declared
     * @throws IllegalArgumentException naming the adapter, the location and the problem
     */
    public static void validate(ServerSpec adapter, boolean stdio,
            Map<String, AuthorizationSpec> declared) {
        if (declared.isEmpty()) {
            return;
        }
        List<String> errors = new ArrayList<>();
        AuthenticationSpec authentication = adapter.getAuthentication();
        boolean mcp = adapter instanceof McpServerSpec;
        if (stdio) {
            String where = declared.keySet().iterator().next();
            errors.add(where + " declares 'authorization', which the stdio transport cannot"
                    + " enforce: it carries no access token");
        } else {
            if (!(authentication instanceof OAuth2AuthenticationSpec)) {
                declared.entrySet().stream()
                        .filter(entry -> entry.getValue().requiresClaims()).findFirst()
                        .ifPresent(entry -> errors.add(entry.getKey() + " declares"
                                + " 'authorization', which needs 'authentication: oauth2'"));
            } else {
                OAuth2AuthenticationSpec oauth2 = (OAuth2AuthenticationSpec) authentication;
                List<String> recognized =
                        oauth2.getScopes() != null ? oauth2.getScopes() : List.of();
                declared.forEach((location, requirement) -> {
                    for (String scope : requirement.getScopes()) {
                        if (!recognized.contains(scope)) {
                            errors.add(location + " requires scope '" + scope
                                    + "', which is not listed in 'authentication.scopes'");
                        }
                    }
                });
            }
            declared.forEach((location, requirement) ->
                    validateAccess(location, requirement, mcp, authentication, errors));
        }
        declared.forEach((location, requirement) -> {
            if (!requirement.requiresClaims() && requirement.getAccess() == null) {
                // An empty block would replace a broader requirement and let any token through.
                errors.add(location + " declares an 'authorization' that requires nothing:"
                        + (mcp ? " list 'scopes' or 'claims', or set 'access'"
                                : " list 'scopes' or 'claims'"));
            }
        });
        declared.forEach((location, requirement) -> requirement.getClaims().forEach(
                (claim, values) -> {
                    if (claim == null || claim.isBlank()) {
                        errors.add(location + " requires a claim with a blank name");
                    } else if (values.isEmpty()) {
                        errors.add(location + " requires claim '" + claim
                                + "' without listing any allowed value");
                    }
                }));
        if (!errors.isEmpty()) {
            throw new IllegalArgumentException("Exposed adapter '" + adapter.getNamespace()
                    + "': " + String.join("; ", errors));
        }
    }

    /** Adds the errors of the {@code access} of one {@code authorization} block (#1291). */
    static void validateAccess(String location, AuthorizationSpec requirement, boolean mcp,
            AuthenticationSpec authentication, List<String> errors) {
        String access = requirement.getAccess();
        if (access == null) {
            return;
        }
        if (!mcp) {
            errors.add(location + " declares 'access', which only an MCP adapter supports");
        } else if (!AuthorizationSpec.ANONYMOUS.equals(access)
                && !AuthorizationSpec.AUTHENTICATED.equals(access)) {
            errors.add(location + " declares 'access: " + access
                    + "': use 'anonymous' or 'authenticated'");
        } else if (authentication == null || authentication.getType() == null) {
            errors.add(location + " declares 'access', which needs 'authentication' on the"
                    + " adapter");
        } else if (requirement.isAnonymous() && requirement.requiresClaims()) {
            errors.add(location + " declares 'access: anonymous' together with 'scopes' or"
                    + " 'claims', which a caller without a token can never meet");
        } else if (requirement.isAnonymous() && authentication.requiresCredential()) {
            errors.add(location + " declares 'access: anonymous', which needs"
                    + " 'authentication.required: false' on the adapter: every request must"
                    + " carry a credential otherwise");
        }
    }

    /**
     * Fails the capability at load time when an adapter declares
     * {@code authentication.required: false} but is not an MCP adapter, the only one that can let
     * a request without a credential through (#1291). The schema reports the same at lint time.
     *
     * @throws IllegalArgumentException naming the adapter
     */
    public static void validateOptionalAuthentication(ServerSpec adapter) {
        AuthenticationSpec authentication = adapter.getAuthentication();
        if (authentication != null && !authentication.requiresCredential()
                && !(adapter instanceof McpServerSpec)) {
            throw new IllegalArgumentException("Exposed adapter '" + adapter.getNamespace()
                    + "': 'authentication.required: false' is only supported on an MCP adapter");
        }
    }


    /**
     * Runs {@link #validate} on every REST and MCP adapter of a document, for
     * {@code ikanos validate}, which must refuse what loading the capability refuses (#999).
     *
     * @return the error of each adapter whose {@code authorization} blocks are invalid, empty
     *         when all are valid
     */
    public static List<String> findErrors(IkanosSpec spec) {
        List<String> errors = new ArrayList<>();
        for (ServerSpec adapter : exposesOf(spec)) {
            try {
                validateOptionalAuthentication(adapter);
                if (adapter instanceof RestServerSpec rest) {
                    validate(rest, false, declaredIn(rest));
                } else if (adapter instanceof McpServerSpec mcp) {
                    validate(mcp, mcp.isStdio(), declaredIn(mcp));
                }
            } catch (IllegalArgumentException e) {
                errors.add(e.getMessage());
            }
        }
        return errors;
    }

    /** The exposed adapters of a document: its capability's, then its own. */
    public static List<ServerSpec> exposesOf(IkanosSpec spec) {
        List<ServerSpec> exposes = new ArrayList<>();
        if (spec != null && spec.getCapability() != null
                && spec.getCapability().getExposes() != null) {
            exposes.addAll(spec.getCapability().getExposes());
        }
        if (spec != null && spec.getExposes() != null) {
            exposes.addAll(spec.getExposes());
        }
        return exposes;
    }

    /**
     * The requirement of a call to a REST resource: the operation's, else the resource's, else the
     * adapter's. Pass a {@code null} operation for a forwarded call.
     */
    public static AuthorizationSpec effective(RestServerSpec adapter,
            RestServerResourceSpec resource, RestServerOperationSpec operation) {
        return AuthorizationSpec.nearest(adapter.getAuthorization(), resource.getAuthorization(),
                operation != null ? operation.getAuthorization() : null);
    }

    /**
     * The requirement of a {@code tools/call}: the tool's, else the adapter's. Pass a {@code null}
     * tool for any other MCP request, or a call to an unknown tool.
     */
    public static AuthorizationSpec effective(McpServerSpec adapter, McpServerToolSpec tool) {
        return AuthorizationSpec.nearest(adapter.getAuthorization(),
                tool != null ? tool.getAuthorization() : null);
    }

    /**
     * The requirement of a {@code resources/read}: the resource's, else the adapter's. Pass a
     * {@code null} resource for a URI no resource matches.
     */
    public static AuthorizationSpec effectiveForResource(McpServerSpec adapter,
            McpServerResourceSpec resource) {
        return AuthorizationSpec.nearest(adapter.getAuthorization(),
                resource != null ? resource.getAuthorization() : null);
    }

    /**
     * The requirement of a {@code prompts/get}: the prompt's, else the adapter's. Pass a
     * {@code null} prompt for an unknown name.
     */
    public static AuthorizationSpec effectiveForPrompt(McpServerSpec adapter,
            McpServerPromptSpec prompt) {
        return AuthorizationSpec.nearest(adapter.getAuthorization(),
                prompt != null ? prompt.getAuthorization() : null);
    }
}
