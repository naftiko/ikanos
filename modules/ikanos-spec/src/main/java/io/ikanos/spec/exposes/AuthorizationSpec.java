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
package io.ikanos.spec.exposes;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * Authorization Specification Element ({@code authorization}).
 *
 * <p>What the caller's validated OAuth 2.1 token must carry to reach an exposed adapter, resource,
 * operation or tool: every listed scope, and for each listed claim one of its allowed values. The
 * nearest level wins: a tool's or an operation's requirement replaces the broader ones.</p>
 *
 * <p>On an MCP adapter, {@code access} also says whether a caller without a credential may make
 * the call (#1291): {@value #ANONYMOUS}, or {@value #AUTHENTICATED}, the default, which a block
 * that lists scopes or claims implies.</p>
 *
 * <p>On a REST resource or operation and on an MCP tool, {@code policy} also asks a consumed
 * operation whether this request may go through, once the scopes and claims pass (#1068).</p>
 */
public class AuthorizationSpec {

    /** {@code access} of a call a caller without a credential may make. */
    public static final String ANONYMOUS = "anonymous";

    /** {@code access} of a call that needs a validated credential, the default. */
    public static final String AUTHENTICATED = "authenticated";

    private volatile List<String> scopes = List.of();
    private volatile Map<String, List<String>> claims = Map.of();
    private volatile String access;
    private volatile AuthorizationPolicySpec policy;

    public AuthorizationSpec() {}

    /**
     * Returns the requirement that applies: the narrowest one declared. Pass the levels from the
     * broadest to the narrowest (adapter, resource, operation; or adapter, tool). Shared by the
     * engine and the OpenAPI export so both read the same inheritance.
     *
     * @return the last non-null requirement, or {@code null} when no level declares one
     */
    public static AuthorizationSpec nearest(AuthorizationSpec... broadestToNarrowest) {
        AuthorizationSpec found = null;
        for (AuthorizationSpec requirement : broadestToNarrowest) {
            if (requirement != null) {
                found = requirement;
            }
        }
        return found;
    }

    public AuthorizationSpec(List<String> scopes, Map<String, List<String>> claims) {
        setScopes(scopes);
        setClaims(claims);
    }

    /** @return the scopes the token must all carry, never {@code null}. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public List<String> getScopes() {
        return scopes;
    }

    public void setScopes(List<String> scopes) {
        this.scopes = scopes != null ? List.copyOf(scopes) : List.of();
    }

    /** @return the allowed values of each required claim, by claim name, never {@code null}. */
    @JsonInclude(JsonInclude.Include.NON_EMPTY)
    public Map<String, List<String>> getClaims() {
        return claims;
    }

    /**
     * @return {@value #ANONYMOUS}, {@value #AUTHENTICATED}, or {@code null} when this block does not
     *         say, which means {@value #AUTHENTICATED}
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public String getAccess() {
        return access;
    }

    public void setAccess(String access) {
        this.access = access;
    }

    /**
     * @return the decision that reads the request, asked once the scopes and claims pass, or
     *         {@code null} when this block declares none
     */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public AuthorizationPolicySpec getPolicy() {
        return policy;
    }

    public void setPolicy(AuthorizationPolicySpec policy) {
        this.policy = policy;
    }

    /** @return whether this block declares a {@code policy}. */
    @JsonIgnore
    public boolean hasPolicy() {
        return policy != null;
    }

    /** @return whether a caller without a credential may make the call this block applies to. */
    @JsonIgnore
    public boolean isAnonymous() {
        return ANONYMOUS.equals(access);
    }

    /** @return whether this block requires any scope or claim of the caller's token. */
    @JsonIgnore
    public boolean requiresClaims() {
        return !scopes.isEmpty() || !claims.isEmpty();
    }

    public void setClaims(Map<String, List<String>> claims) {
        if (claims == null) {
            this.claims = Map.of();
            return;
        }
        Map<String, List<String>> copy = new LinkedHashMap<>();
        claims.forEach((name, values) -> copy.put(name,
                values != null ? List.copyOf(values) : List.of()));
        this.claims = Collections.unmodifiableMap(copy);
    }

}
