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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Method;
import org.restlet.data.Status;
import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.spec.consumes.http.AuthenticationSpec;
import io.ikanos.spec.consumes.http.BearerAuthenticationSpec;
import io.ikanos.spec.consumes.http.OAuth2AuthenticationSpec;
import io.ikanos.spec.exposes.AuthorizationSpec;
import io.ikanos.spec.exposes.mcp.McpServerPromptSpec;
import io.ikanos.spec.exposes.mcp.McpServerResourceSpec;
import io.ikanos.spec.exposes.mcp.McpServerSpec;
import io.ikanos.spec.exposes.mcp.McpServerToolSpec;
import io.ikanos.spec.exposes.rest.RestServerOperationSpec;
import io.ikanos.spec.exposes.rest.RestServerResourceSpec;
import io.ikanos.spec.exposes.rest.RestServerSpec;
import io.ikanos.validation.CallerRoot;

/** Unit tests for {@link AccessControl}, the {@code authorization} check of exposed adapters (#999). */
class AccessControlTest {

    private static AuthorizationSpec scopes(String... scopes) {
        return new AuthorizationSpec(List.of(scopes), null);
    }

    private static AuthorizationSpec claim(String name, String... values) {
        return new AuthorizationSpec(null, Map.of(name, List.of(values)));
    }

    // ─── Scopes ─────────────────────────────────────────────────────────────────

    @Test
    void allowsShouldAcceptATokenThatMeetsTheRequirementWithoutAnsweringAnything() {
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE,
                new JWTClaimsSet.Builder().claim("scope", "records.read").build());

        assertTrue(AccessControl.allows(scopes("records.read"), request));
    }

    @Test
    void allowsShouldRefuseATokenMissingARequiredScope() {
        Request request = new Request(Method.POST, "http://localhost/mcp");
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE,
                new JWTClaimsSet.Builder().claim("scope", "records.read").build());

        assertFalse(AccessControl.allows(scopes("records.write"), request));
    }

    @Test
    void allowsShouldRefuseARequestWithoutAValidatedToken() {
        assertFalse(AccessControl.allows(scopes("records.read"),
                new Request(Method.POST, "http://localhost/mcp")));
    }

    @Test
    void allowsShouldAcceptAnyRequestWhenNothingIsRequired() {
        assertTrue(AccessControl.allows(null, new Request(Method.POST, "http://localhost/mcp")));
    }

    @Test
    void checkShouldAcceptTokenCarryingEveryRequiredScope() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("scope", "records.read records.write admin").build();

        assertNull(AccessControl.check(scopes("records.read", "records.write"), claims));
    }

    @Test
    void checkShouldRefuseTokenMissingOneRequiredScope() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().claim("scope", "records.read").build();

        AccessControl.Denial denial =
                AccessControl.check(scopes("records.read", "records.write"), claims);

        assertNotNull(denial);
        assertEquals(List.of("records.read", "records.write"), denial.scopes());
        assertTrue(denial.description().contains("records.write"));
    }

    @Test
    void checkShouldRefuseTokenWithoutAnyScopeClaim() {
        assertNotNull(AccessControl.check(scopes("records.read"),
                new JWTClaimsSet.Builder().subject("alice").build()));
    }

    @Test
    void tokenScopesShouldReadScpClaimAsAnArray() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("scp", List.of("records.read", "records.write")).build();

        assertEquals(Set.of("records.read", "records.write"), AccessControl.tokenScopes(claims));
    }

    @Test
    void tokenScopesShouldMergeScopeAndScpClaims() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("scope", "  records.read  ").claim("scp", "records.write").build();

        assertEquals(Set.of("records.read", "records.write"), AccessControl.tokenScopes(claims));
    }

    @Test
    void checkShouldNotTreatAScopeAsASubstringMatch() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().claim("scope", "records.readonly").build();

        assertNotNull(AccessControl.check(scopes("records.read"), claims));
    }

    // ─── Claims validated by an embedding application (#1126) ───────────────────

    @Test
    void checkClaimsShouldAcceptClaimsCarryingEveryRequiredScope() {
        assertNull(AccessControl.check(scopes("records.read", "records.write"),
                Map.<String, Object>of("scope", "records.read records.write")));
    }

    @Test
    void checkClaimsShouldRefuseClaimsMissingARequiredScope() {
        AccessControl.Denial denial = AccessControl.check(scopes("records.write"),
                Map.<String, Object>of("scope", "records.read"));

        assertNotNull(denial);
        assertTrue(denial.description().contains("'records.write'"));
    }

    @Test
    void checkClaimsShouldReadScpAsAList() {
        assertNull(AccessControl.check(scopes("records.read"),
                Map.<String, Object>of("scp", List.of("records.read"))));
    }

    @Test
    void checkClaimsShouldReadANestedClaimPath() {
        assertNull(AccessControl.check(claim("realm_access.roles", "editor"),
                Map.<String, Object>of("realm_access", Map.of("roles", List.of("editor")))));
    }

    @Test
    void checkClaimsShouldRefuseMissingClaimsAsARequestWithoutAToken() {
        AccessControl.Denial denial = AccessControl.check(scopes("records.read"),
                (Map<String, Object>) null);

        assertEquals(new AccessControl.Denial(List.of("records.read"), "No validated access token"),
                denial);
    }

    @Test
    void checkClaimsShouldAcceptAnyClaimsWhenThereIsNoRequirement() {
        assertNull(AccessControl.check(null, (Map<String, Object>) null));
    }

    // ─── Claims ─────────────────────────────────────────────────────────────────

    @Test
    void checkShouldAcceptArrayClaimHoldingOneAllowedValue() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("roles", List.of("viewer", "editor")).build();

        assertNull(AccessControl.check(claim("roles", "editor", "admin"), claims));
    }

    @Test
    void checkShouldRefuseArrayClaimHoldingNoAllowedValue() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().claim("roles", List.of("viewer")).build();

        AccessControl.Denial denial = AccessControl.check(claim("roles", "editor", "admin"), claims);

        assertNotNull(denial);
        assertTrue(denial.scopes().isEmpty());
        assertTrue(denial.description().contains("'roles'"));
        assertFalse(denial.description().contains("editor"),
                "The challenge must not list the allowed values");
    }

    @Test
    void checkShouldAcceptStringClaimEqualToAnAllowedValue() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().claim("department", "finance").build();

        assertNull(AccessControl.check(claim("department", "finance"), claims));
    }

    @Test
    void checkShouldRefuseMissingClaim() {
        assertNotNull(AccessControl.check(claim("roles", "editor"),
                new JWTClaimsSet.Builder().subject("alice").build()));
    }

    @Test
    void checkShouldReadDottedNameAsPathIntoNestedClaims() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("realm_access", Map.of("roles", List.of("editor"))).build();

        assertNull(AccessControl.check(claim("realm_access.roles", "editor"), claims));
    }

    @Test
    void checkShouldReadDottedNameAsIsWhenTheTokenHasThatClaim() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("https://example.com/roles", List.of("editor")).build();

        assertNull(AccessControl.check(claim("https://example.com/roles", "editor"), claims));
    }

    @Test
    void checkShouldNotFallBackToANestedPathWhenTheLiteralClaimIsNull() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("realm_access", Map.of("roles", List.of("editor")))
                .claim("realm_access.roles", null).build();
        assertTrue(claims.getClaims().containsKey("realm_access.roles"));

        assertNotNull(AccessControl.check(claim("realm_access.roles", "editor"), claims));
    }

    @Test
    void checkShouldNotFallBackToANestedPathWhenTheCallerRootHoldsTheLiteralClaimAsNull() {
        Map<String, Object> claims = new HashMap<>();
        claims.put("realm_access", Map.of("roles", List.of("editor")));
        claims.put("realm_access.roles", null);
        CallerRoot root = (CallerRoot) CallerClaims.of(claims);

        assertNotNull(AccessControl.check(claim("realm_access.roles", "editor"),
                root.validatedClaims()));
    }

    @Test
    void checkShouldNotMatchAnObjectClaimByItsText() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("roles", Map.of("editor", true)).build();

        assertNotNull(AccessControl.check(claim("roles", "{editor=true}"), claims));
    }

    @Test
    void checkShouldRequireEveryListedClaimAndScope() {
        AuthorizationSpec requirement = new AuthorizationSpec(List.of("records.write"),
                Map.of("roles", List.of("editor"), "tenant", List.of("acme")));
        JWTClaimsSet claims = new JWTClaimsSet.Builder().claim("scope", "records.write")
                .claim("roles", List.of("editor")).claim("tenant", "other").build();

        AccessControl.Denial denial = AccessControl.check(requirement, claims);

        assertNotNull(denial);
        assertTrue(denial.description().contains("'tenant'"));
    }

    @Test
    void checkShouldNotAskForScopesWhenOnlyAClaimIsMissing() {
        // The token holds the required scope: a challenge naming scopes could not help it
        AuthorizationSpec requirement = new AuthorizationSpec(List.of("records.write"),
                Map.of("roles", List.of("editor")));
        JWTClaimsSet claims = new JWTClaimsSet.Builder().claim("scope", "records.write")
                .claim("roles", List.of("viewer")).build();

        assertEquals(List.of(), AccessControl.check(requirement, claims).scopes());
    }

    // ─── Scope challenge ────────────────────────────────────────────────────────

    @Test
    void checkShouldAlsoAskForGrantedScopesStillRequiredElsewhere() {
        // MCP 2025-11-25, Scope Challenge Handling: keep what the client already holds and
        // still needs, so stepping up for records.write does not lose records.read
        JWTClaimsSet claims = new JWTClaimsSet.Builder()
                .claim("scope", "records.read profile").build();

        AccessControl.Denial denial = AccessControl.check(scopes("records.write"), claims,
                Set.of("records.read", "records.write", "records.admin"));

        assertEquals(List.of("records.write", "records.read"), denial.scopes());
    }

    @Test
    void checkShouldNotAddGrantedScopesToAClaimDenial() {
        JWTClaimsSet claims = new JWTClaimsSet.Builder().claim("scope", "records.read")
                .claim("roles", List.of("viewer")).build();

        AccessControl.Denial denial = AccessControl.check(claim("roles", "editor"), claims,
                Set.of("records.read"));

        assertEquals(List.of(), denial.scopes());
    }

    @Test
    void requiredScopesShouldCollectTheScopesOfEveryLevel() {
        McpServerSpec adapter = new McpServerSpec();
        adapter.setAuthorization(scopes("tools.read"));
        McpServerToolSpec tool = new McpServerToolSpec("update", null, null);
        tool.setAuthorization(new AuthorizationSpec(List.of("tools.write"),
                Map.of("roles", List.of("editor"))));
        adapter.getTools().put("update", tool);

        assertEquals(Set.of("tools.read", "tools.write"),
                AccessControl.requiredScopes(AccessControl.declaredIn(adapter)));
    }

    // ─── enforce ────────────────────────────────────────────────────────────────

    @Test
    void enforceShouldLetCallThroughWhenNoRequirementApplies() {
        Request request = new Request(Method.GET, "http://localhost/records");
        Response response = new Response(request);

        assertTrue(AccessControl.enforce(null, request, response));
        assertNull(response.getAttributes().get(AccessControl.DENIAL_ATTRIBUTE));
    }

    @Test
    void enforceShouldMarkResponseForbiddenWhenTokenFallsShort() {
        Request request = new Request(Method.GET, "http://localhost/records");
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE,
                new JWTClaimsSet.Builder().claim("scope", "records.read").build());
        Response response = new Response(request);

        assertFalse(AccessControl.enforce(scopes("records.write"), request, response));
        assertEquals(Status.CLIENT_ERROR_FORBIDDEN, response.getStatus());
        assertInstanceOf(AccessControl.Denial.class,
                response.getAttributes().get(AccessControl.DENIAL_ATTRIBUTE));
    }

    @Test
    void enforceShouldRefuseRequestWithoutValidatedClaims() {
        Request request = new Request(Method.GET, "http://localhost/records");
        Response response = new Response(request);

        assertFalse(AccessControl.enforce(claim("roles", "editor"), request, response));
        assertEquals(Status.CLIENT_ERROR_FORBIDDEN, response.getStatus());
    }

    // ─── Inheritance ────────────────────────────────────────────────────────────

    @Test
    void effectiveShouldPreferOperationThenResourceThenAdapter() {
        RestServerSpec adapter = new RestServerSpec();
        RestServerResourceSpec resource = new RestServerResourceSpec("/records");
        RestServerOperationSpec operation = new RestServerOperationSpec();
        adapter.setAuthorization(scopes("a"));

        assertEquals(List.of("a"),
                AccessControl.effective(adapter, resource, operation).getScopes());
        resource.setAuthorization(scopes("r"));
        assertEquals(List.of("r"), AccessControl.effective(adapter, resource, null).getScopes());
        operation.setAuthorization(scopes("o"));
        assertEquals(List.of("o"),
                AccessControl.effective(adapter, resource, operation).getScopes());
    }

    @Test
    void effectiveShouldPreferToolOverMcpAdapter() {
        McpServerSpec adapter = new McpServerSpec();
        McpServerToolSpec tool = new McpServerToolSpec("update", null, null);
        adapter.setAuthorization(scopes("a"));

        assertEquals(List.of("a"), AccessControl.effective(adapter, tool).getScopes());
        tool.setAuthorization(scopes("t"));
        assertEquals(List.of("t"), AccessControl.effective(adapter, tool).getScopes());
        assertEquals(List.of("a"), AccessControl.effective(adapter, null).getScopes());
    }

    // ─── Load-time validation ───────────────────────────────────────────────────

    private static RestServerSpec restAdapter(AuthorizationSpec operationAuthorization) {
        RestServerSpec adapter = new RestServerSpec("localhost", 8080, "records");
        RestServerResourceSpec resource = new RestServerResourceSpec("/records");
        RestServerOperationSpec operation = new RestServerOperationSpec();
        operation.setMethod("PUT");
        operation.setAuthorization(operationAuthorization);
        resource.setOperations(Map.of("update", operation));
        adapter.getResources().put("records", resource);
        return adapter;
    }

    private static OAuth2AuthenticationSpec oauth2(String... scopes) {
        OAuth2AuthenticationSpec oauth2 = new OAuth2AuthenticationSpec();
        oauth2.setAuthorizationServerUri("https://idp.example.org");
        oauth2.setResource("https://app.example.org/api");
        oauth2.setScopes(List.of(scopes));
        return oauth2;
    }

    @Test
    void validateShouldAcceptRequiredScopesListedByOAuth2() {
        RestServerSpec adapter = restAdapter(scopes("records.write"));
        adapter.setAuthentication(oauth2("records.read", "records.write"));

        assertDoesNotThrow(() -> AccessControl.validate(adapter, false,
                AccessControl.declaredIn(adapter)));
    }

    @Test
    void validateShouldRefuseAuthorizationWithoutOAuth2() {
        RestServerSpec adapter = restAdapter(scopes("records.write"));
        adapter.setAuthentication(new BearerAuthenticationSpec());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
        assertTrue(error.getMessage().contains("operation 'records.update'"), error.getMessage());
        assertTrue(error.getMessage().contains("oauth2"), error.getMessage());
    }

    @Test
    void validateShouldRefuseAuthorizationWithoutAuthentication() {
        RestServerSpec adapter = restAdapter(claim("roles", "editor"));

        assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
    }

    @Test
    void validateShouldRefuseScopeNotListedByOAuth2() {
        RestServerSpec adapter = restAdapter(scopes("records.delete"));
        adapter.setAuthentication(oauth2("records.read"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
        assertTrue(error.getMessage().contains("'records.delete'"), error.getMessage());
    }

    @Test
    void validateShouldRefuseClaimWithoutAllowedValue() {
        RestServerSpec adapter = restAdapter(
                new AuthorizationSpec(null, Map.of("roles", List.of())));
        adapter.setAuthentication(oauth2("records.read"));

        assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
    }

    @Test
    void validateShouldRefuseAuthorizationRequiringNothing() {
        RestServerSpec adapter = restAdapter(new AuthorizationSpec(null, null));
        adapter.setAuthentication(oauth2("records.read"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
        assertTrue(error.getMessage().contains("operation 'records.update'"), error.getMessage());
        assertTrue(error.getMessage().contains("requires nothing"), error.getMessage());
    }

    @Test
    void validateShouldRefuseAuthorizationOnTheStdioTransport() {
        McpServerSpec adapter = new McpServerSpec();
        McpServerToolSpec tool = new McpServerToolSpec("update", null, null);
        tool.setAuthorization(claim("roles", "editor"));
        adapter.getTools().put("update", tool);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, true, AccessControl.declaredIn(adapter)));
        assertTrue(error.getMessage().contains("stdio"), error.getMessage());
    }

    // ─── Scopes no longer enforced (1.0.0-beta9 migration) ──────────────────────

    @Test
    void unenforcedScopesWarningShouldNameTheAdapterWhenNoAuthorizationIsDeclared() {
        RestServerSpec adapter = restAdapter(null);
        adapter.setAuthentication(oauth2("records.read"));

        String warning =
                AccessControl.unenforcedScopesWarning(adapter, AccessControl.declaredIn(adapter));

        assertNotNull(warning);
        assertTrue(warning.contains("'records'"), warning);
        assertTrue(warning.contains("authorization"), warning);
    }

    @Test
    void unenforcedScopesWarningShouldBeNullWhenAnAuthorizationIsDeclared() {
        RestServerSpec adapter = restAdapter(scopes("records.read"));
        adapter.setAuthentication(oauth2("records.read"));

        assertNull(AccessControl.unenforcedScopesWarning(adapter,
                AccessControl.declaredIn(adapter)));
    }

    @Test
    void unenforcedScopesWarningShouldBeNullWhenOAuth2ListsNoScope() {
        RestServerSpec adapter = restAdapter(null);
        adapter.setAuthentication(oauth2());

        assertNull(AccessControl.unenforcedScopesWarning(adapter,
                AccessControl.declaredIn(adapter)));
    }

    @Test
    void validateShouldIgnoreAdapterWithoutAuthorization() {
        RestServerSpec adapter = restAdapter(null);
        adapter.setAuthentication(new BearerAuthenticationSpec());

        assertDoesNotThrow(() -> AccessControl.validate(adapter, false,
                AccessControl.declaredIn(adapter)));
    }

    // ─── Anonymous access (#1291) ───────────────────────────────────────────────

    private static AuthorizationSpec access(String access) {
        AuthorizationSpec requirement = new AuthorizationSpec();
        requirement.setAccess(access);
        return requirement;
    }

    /** An MCP adapter with a tool {@code search} whose authorization is {@code toolAuthorization}. */
    private static McpServerSpec mcpAdapter(AuthenticationSpec authentication,
            AuthorizationSpec toolAuthorization) {
        McpServerSpec adapter = new McpServerSpec();
        adapter.setNamespace("shop");
        adapter.setAuthentication(authentication);
        McpServerToolSpec tool = new McpServerToolSpec("search", null, null);
        tool.setAuthorization(toolAuthorization);
        adapter.getTools().put("search", tool);
        return adapter;
    }

    private static OAuth2AuthenticationSpec optionalOAuth2(String... scopes) {
        OAuth2AuthenticationSpec oauth2 = oauth2(scopes);
        oauth2.setRequired(false);
        return oauth2;
    }

    @Test
    void validateShouldAcceptAnonymousToolWhenAuthenticationIsNotRequired() {
        McpServerSpec adapter = mcpAdapter(optionalOAuth2(), access("anonymous"));

        assertDoesNotThrow(() -> AccessControl.validate(adapter, false,
                AccessControl.declaredIn(adapter)));
    }

    @Test
    void validateShouldAcceptAccessWithAnAuthenticationOtherThanOAuth2() {
        BearerAuthenticationSpec bearer = new BearerAuthenticationSpec();
        bearer.setRequired(false);
        McpServerSpec adapter = mcpAdapter(bearer, access("anonymous"));

        assertDoesNotThrow(() -> AccessControl.validate(adapter, false,
                AccessControl.declaredIn(adapter)));
    }

    @Test
    void validateShouldRefuseAnonymousToolWhenAuthenticationIsRequired() {
        McpServerSpec adapter = mcpAdapter(oauth2(), access("anonymous"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
        assertTrue(error.getMessage().contains("tool 'search'"), error.getMessage());
        assertTrue(error.getMessage().contains("authentication.required: false"),
                error.getMessage());
    }

    @Test
    void validateShouldRefuseAnonymousAccessTogetherWithScopes() {
        AuthorizationSpec requirement = scopes("orders.read");
        requirement.setAccess("anonymous");
        McpServerSpec adapter = mcpAdapter(optionalOAuth2("orders.read"), requirement);

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
        assertTrue(error.getMessage().contains("never meet"), error.getMessage());
    }

    @Test
    void validateShouldRefuseAccessWithoutAuthentication() {
        McpServerSpec adapter = mcpAdapter(null, access("authenticated"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
        assertTrue(error.getMessage().contains("needs 'authentication'"), error.getMessage());
    }

    @Test
    void validateShouldRefuseAccessOnARestAdapter() {
        RestServerSpec adapter = restAdapter(access("authenticated"));
        adapter.setAuthentication(oauth2());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
        assertTrue(error.getMessage().contains("only an MCP adapter"), error.getMessage());
    }

    @Test
    void validateShouldRefuseAnAdapterDefaultAnonymousWhenAuthenticationIsRequired() {
        McpServerSpec adapter = mcpAdapter(oauth2(), null);
        adapter.setAuthorization(access("anonymous"));

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validate(adapter, false, AccessControl.declaredIn(adapter)));
        assertTrue(error.getMessage().contains("the adapter"), error.getMessage());
    }

    @Test
    void validateOptionalAuthenticationShouldRefuseItOnARestAdapter() {
        RestServerSpec adapter = restAdapter(null);
        adapter.setAuthentication(optionalOAuth2());

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> AccessControl.validateOptionalAuthentication(adapter));
        assertTrue(error.getMessage().contains("only supported on an MCP adapter"),
                error.getMessage());
    }

    @Test
    void validateOptionalAuthenticationShouldAcceptItOnAnMcpAdapter() {
        McpServerSpec adapter = mcpAdapter(optionalOAuth2(), null);

        assertDoesNotThrow(() -> AccessControl.validateOptionalAuthentication(adapter));
    }

    @Test
    void declaredInShouldCollectTheAuthorizationOfResourcesAndPrompts() {
        McpServerSpec adapter = mcpAdapter(optionalOAuth2(), null);
        McpServerResourceSpec resource = new McpServerResourceSpec();
        resource.setAuthorization(access("anonymous"));
        adapter.getResources().put("catalog", resource);
        McpServerPromptSpec prompt = new McpServerPromptSpec();
        prompt.setAuthorization(access("anonymous"));
        adapter.getPrompts().put("assistant", prompt);

        Map<String, AuthorizationSpec> declared = AccessControl.declaredIn(adapter);

        assertTrue(declared.containsKey("resource 'catalog'"), declared.keySet().toString());
        assertTrue(declared.containsKey("prompt 'assistant'"), declared.keySet().toString());
    }

    @Test
    void effectiveShouldPreferThePromptAndResourceOverTheAdapter() {
        McpServerSpec adapter = mcpAdapter(optionalOAuth2(), null);
        adapter.setAuthorization(access("authenticated"));
        McpServerPromptSpec prompt = new McpServerPromptSpec();
        prompt.setAuthorization(access("anonymous"));
        McpServerResourceSpec resource = new McpServerResourceSpec();

        assertTrue(AccessControl.effectiveForPrompt(adapter, prompt).isAnonymous());
        assertFalse(AccessControl.effectiveForResource(adapter, resource).isAnonymous(),
                "A resource without authorization inherits the adapter's access");
    }

    @Test
    void checkClaimsShouldAcceptACallerWithoutClaimsOnAnAnonymousRequirement() {
        assertNull(AccessControl.check(access("anonymous"), (Map<String, Object>) null));
    }

    @Test
    void checkClaimsShouldRefuseACallerWithoutClaimsOnAnAuthenticatedRequirement() {
        assertNotNull(AccessControl.check(access("authenticated"), (Map<String, Object>) null));
    }

    @Test
    void enforceShouldNotRequireClaimsForAnAccessOnlyRequirement() {
        // A caller authenticated with basic or apikey carries no token claims
        Request request = new Request(Method.POST, "http://localhost/");
        Response response = new Response(request);

        assertTrue(AccessControl.enforce(access("authenticated"), request, response));
    }

    @Test
    void unenforcedScopesWarningShouldStillWarnWhenOnlyAnAccessIsDeclared() {
        McpServerSpec adapter = mcpAdapter(optionalOAuth2("orders.read"), access("anonymous"));

        assertNotNull(AccessControl.unenforcedScopesWarning(adapter,
                AccessControl.declaredIn(adapter)));
    }

    @Test
    void requireCredentialShouldMarkTheResponseForTheChallenge() {
        Response response = new Response(new Request(Method.POST, "http://localhost/"));

        AccessControl.requireCredential(response);

        assertEquals(Status.CLIENT_ERROR_UNAUTHORIZED, response.getStatus());
        assertTrue(AccessControl.isChallengeRequired(response));
    }
}
