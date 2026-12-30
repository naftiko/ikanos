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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.data.Method;
import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.validation.CallerClaimMissingException;
import io.ikanos.validation.CallerRoot;
import io.ikanos.engine.util.Resolver;
import io.ikanos.spec.exposes.AuthorizationSpec;

/** Unit tests for {@link CallerClaims}, the {@code {{auth.claims...}}} template root (#998). */
class CallerClaimsTest {

    private static Map<String, Object> rootOf(JWTClaimsSet claims) {
        Request request = new Request(Method.GET, "http://localhost/records");
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE, claims);
        return CallerClaims.of(request);
    }

    @Test
    void ofShouldReturnNullWithoutAValidatedToken() {
        assertNull(CallerClaims.of(new Request(Method.GET, "http://localhost/records")));
    }

    @Test
    void ofShouldKeepScalarClaimsAsText() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder().subject("alice")
                .claim("level", 3).claim("admin", true).build());

        assertEquals("alice", CallerClaims.claim(root, "sub"));
        assertEquals("3", CallerClaims.claim(root, "level"));
        assertEquals("true", CallerClaims.claim(root, "admin"));
    }

    @Test
    void ofShouldRenderDateClaimsAsEpochSeconds() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder()
                .expirationTime(new java.util.Date(1_800_000_000_000L)).build());

        assertEquals("1800000000", CallerClaims.claim(root, "exp"));
    }

    // ─── Claims validated by an embedding application (#1126) ───────────────────

    @Test
    void ofClaimsShouldReturnNullWhenThereAreNoClaims() {
        assertNull(CallerClaims.of((Map<String, Object>) null));
    }

    @Test
    void ofClaimsShouldReturnACallerRoot() {
        assertInstanceOf(CallerRoot.class, CallerClaims.of(Map.of("sub", "alice")));
    }

    @Test
    void ofClaimsShouldKeepScalarClaimsAsText() {
        Map<String, Object> root = CallerClaims.of(Map.of("sub", "alice", "level", 3));

        assertEquals("alice", CallerClaims.claim(root, "sub"));
        assertEquals("3", CallerClaims.claim(root, "level"));
    }

    @Test
    void ofClaimsShouldRenderInstantClaimsAsEpochSeconds() {
        Map<String, Object> root = CallerClaims.of(
                Map.of("exp", java.time.Instant.ofEpochSecond(1_800_000_000L)));

        assertEquals("1800000000", CallerClaims.claim(root, "exp"));
    }

    @Test
    void ofClaimsShouldBuildTheSameRootAsAValidatedTokenWithTheSameClaims() {
        Map<String, Object> claims = Map.of("sub", "alice", "tenant.id", "acme",
                "realm_access", Map.of("roles", List.of("editor", "viewer")));

        assertEquals(rootOf(new JWTClaimsSet.Builder().subject("alice").claim("tenant.id", "acme")
                .claim("realm_access", Map.of("roles", List.of("editor", "viewer"))).build()),
                CallerClaims.of(claims));
    }

    @Test
    void ofClaimsShouldLeaveOutAClaimWithANullValue() {
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", "alice");
        claims.put("tenant", null);

        Map<String, Object> root = CallerClaims.of(claims);

        assertEquals("alice", CallerClaims.claim(root, "sub"));
        assertFalse(((Map<?, ?>) root.get(CallerClaims.CLAIMS)).containsKey("tenant"),
                "#1556: a null claim is not in the caller root");
    }

    @Test
    void ofClaimsShouldFailATemplateThatReadsANullClaim() {
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", "alice");
        claims.put("tenant", null);
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, CallerClaims.of(claims));

        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveMustacheTemplate("{{auth.claims.tenant}}", parameters),
                "#1556: a null claim reads as a missing one");
    }

    @Test
    void ofClaimsShouldDenyAnAccessCheckOnANullClaim() {
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", "alice");
        claims.put("tenant", null);
        Map<String, Object> root = CallerClaims.of(claims);

        assertNotNull(AccessControl.check(
                new AuthorizationSpec(null, Map.of("tenant", List.of("acme"))),
                ((CallerRoot) root).validatedClaims()));
    }

    @Test
    void ofClaimsShouldLetANullDottedClaimHideItsPathAsAValidatedTokenDoes() {
        // A claim of the exact name wins even when null, for templates and access checks alike,
        // as it does for a validated token (AccessControl.claimValue)
        Map<String, Object> claims = new HashMap<>();
        claims.put("tenant.id", null);
        claims.put("tenant", Map.of("id", "acme"));
        Map<String, Object> root = CallerClaims.of(claims);
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, root);
        AuthorizationSpec requirement =
                new AuthorizationSpec(null, Map.of("tenant.id", List.of("acme")));

        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveMustacheTemplate("{{auth.claims.tenant.id}}", parameters));
        assertNotNull(AccessControl.check(requirement, ((CallerRoot) root).validatedClaims()));
    }

    @Test
    void ofClaimsShouldLeaveOutAClaimWithoutAName() {
        Map<String, Object> claims = new HashMap<>();
        claims.put("sub", "alice");
        claims.put(null, "orphan");

        Map<String, Object> root = CallerClaims.of(claims);

        assertFalse(((Map<?, ?>) root.get(CallerClaims.CLAIMS)).containsKey(null));
        assertFalse(((CallerRoot) root).validatedClaims().containsKey(null));
    }

    @Test
    void ofClaimsShouldBeReadByAuthClaimsTemplates() {
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, CallerClaims.of(Map.of("sub", "alice")));

        assertEquals("alice", Resolver.resolveMustacheTemplate("{{auth.claims.sub}}", parameters));
    }

    @Test
    void putIntoShouldRemoveDottedKeysThatWouldShadowTheRoot() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("auth.claims.sub", "mallory");

        CallerClaims.putInto(parameters, rootOf(new JWTClaimsSet.Builder().subject("a").build()));

        assertFalse(parameters.containsKey("auth.claims.sub"));
    }

    @Test
    void putIntoShouldRemoveDottedKeysThatWouldShadowTheRootThroughThis() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("this.auth.claims.sub", "mallory");
        parameters.put("auth.this.claims.sub", "mallory");
        parameters.put("this.auth.name", "kept");

        CallerClaims.putInto(parameters,
                rootOf(new JWTClaimsSet.Builder().subject("alice").build()));

        assertEquals(Set.of(Resolver.CALLER_ROOT, "this.auth.name"), parameters.keySet());
        assertEquals("alice",
                Resolver.resolveMustacheTemplate("{{this.auth.claims.sub}}", parameters));
        assertEquals("alice",
                Resolver.resolveMustacheTemplate("{{auth.this.claims.sub}}", parameters));
    }

    @Test
    void structuredAndFormBodiesShouldKeepEveryAliasOfAClaim() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put("id", "42");
        CallerClaims.putInto(parameters, rootOf(new JWTClaimsSet.Builder()
                .claim("tenant.id", "acme").claim("admin", false).build()));

        for (String alias : List.of("auth.claims", "this.auth.claims", "auth.this.claims")) {
            Map<String, Object> data = new java.util.LinkedHashMap<>();
            data.put("tenant", "{{" + alias + ".tenant.id}}");
            data.put("admin", "{{" + alias + ".admin}}");
            var body = Resolver.resolveJsonData(data, parameters);
            assertEquals("acme", body.get("tenant").asString(),
                    "#998: a dotted claim read as '" + alias + "' must not be left out");
            assertFalse(body.get("admin").asBoolean());
            assertEquals("tenant=acme&admin=false",
                    io.ikanos.engine.consumes.http.FormUrlEncodedBody.encode(data, parameters));
        }
    }

    @Test
    void ofShouldJoinArrayClaimsWithCommas() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder()
                .claim("roles", List.of("editor", "admin")).build());

        assertEquals("editor,admin", CallerClaims.claim(root, "roles"));
    }

    @Test
    void ofShouldLeaveOutAValueThatCouldSplitAHeader() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder()
                .subject("alice\r\nX-Admin: true").claim("name", "Alice Smith").build());

        assertNull(CallerClaims.claim(root, "sub"));
        assertNull(CallerClaims.claim(root, "name"));
    }

    @Test
    void ofShouldLeaveOutAnArrayWithOneUnsafeElement() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder()
                .claim("roles", List.of("editor", "admin,root")).build());

        assertNull(CallerClaims.claim(root, "roles"),
                "a comma inside an element would forge another role once joined");
    }

    @Test
    void ofShouldLeaveOutAValueLongerThanTheIdentityLimit() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder()
                .subject("a".repeat(IdentityValues.MAX_LENGTH + 1)).build());

        assertNull(CallerClaims.claim(root, "sub"));
    }

    @Test
    void claimShouldReadADottedNameAsAPathIntoNestedClaims() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder()
                .claim("realm_access", Map.of("roles", List.of("editor"))).build());

        assertEquals("editor", CallerClaims.claim(root, "realm_access.roles"));
    }

    @Test
    void claimShouldReadANamespacedClaimAsIs() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder()
                .claim("https://example.com/tenant", "acme").build());

        assertEquals("acme", CallerClaims.claim(root, "https://example.com/tenant"));
    }

    @Test
    void putIntoShouldAddTheRootAfterTheInputs() {
        Map<String, Object> parameters = new HashMap<>(Map.of("id", "42"));
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder().subject("alice").build());
        assertInstanceOf(CallerRoot.class, root);

        CallerClaims.putInto(parameters, root);

        assertSame(root, parameters.get(Resolver.CALLER_ROOT));
    }

    @Test
    void putIntoShouldKeepAnInputNamedAuthAndLeaveTheClaimsUnreadable() {
        Map<String, Object> parameters = new HashMap<>();
        parameters.put(Resolver.CALLER_ROOT, Map.of("claims", Map.of("sub", "mallory")));

        CallerClaims.putInto(parameters,
                rootOf(new JWTClaimsSet.Builder().subject("alice").build()));

        assertEquals(Map.of("claims", Map.of("sub", "mallory")),
                parameters.get(Resolver.CALLER_ROOT), "an input named auth keeps working");
        assertThrows(IllegalArgumentException.class,
                () -> Resolver.resolveMustacheTemplate("{{auth.claims.sub}}", parameters),
                "#998: a client value must never be read as the caller's claims");
    }

    @Test
    void ofShouldKeepABooleanClaimABoolean() {
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters,
                rootOf(new JWTClaimsSet.Builder().claim("admin", false).build()));

        assertEquals(Boolean.FALSE,
                ((Map<?, ?>) ((Map<?, ?>) parameters.get(Resolver.CALLER_ROOT)).get("claims"))
                        .get("admin"));
        assertEquals("false", Resolver.resolveMustacheTemplate("{{auth.claims.admin}}",
                parameters));
    }

    @Test
    void templatesShouldRenderClaimsFromTheRoot() {
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, rootOf(new JWTClaimsSet.Builder().subject("alice")
                .claim("roles", List.of("editor", "admin")).build()));

        assertEquals("user=alice;roles=editor,admin", Resolver.resolveMustacheTemplate(
                "user={{auth.claims.sub}};roles={{auth.claims.roles}}", parameters));
    }

    @Test
    void runAsShouldSetTheThreadRootOnlyWhileTheWorkRuns() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder().subject("alice").build());

        assertSame(root, CallerClaims.runAs(root, CallerClaims::current));
        assertNull(CallerClaims.current());
    }

    @Test
    void ofShouldLeaveOutAValueWithSurroundingWhitespaceRatherThanTrimIt() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder().subject(" alice")
                .claim("email", "alice@example.com\r\n")
                .claim("roles", List.of("editor", " admin")).build());

        assertNull(CallerClaims.claim(root, "sub"),
                "#998: a signed ' alice' must not be passed on as another principal's 'alice'");
        assertNull(CallerClaims.claim(root, "email"));
        assertNull(CallerClaims.claim(root, "roles"));
    }

    @Test
    void templatesShouldReadADottedClaimAsAnIdentityHeaderDoes() {
        Map<String, Object> parameters = new HashMap<>();
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder().claim("tenant.id", "acme")
                .claim("https://example.com/role", "editor")
                .claim("org", Map.of("id", "nested")).claim("org.id", "exact").build());
        CallerClaims.putInto(parameters, root);

        assertEquals("acme", CallerClaims.claim(root, "tenant.id"));
        assertEquals("acme", Resolver.resolveJsonData(
                Map.of("tenant", "{{auth.claims.tenant.id}}"), parameters).get("tenant")
                .asString(), "#998: a structured body reads a dotted claim by its exact name");
        assertEquals("acme/editor", Resolver.resolveMustacheTemplate(
                "{{auth.claims.tenant.id}}/{{auth.claims.https://example.com/role}}",
                parameters));
        assertEquals(CallerClaims.claim(root, "org.id"),
                Resolver.resolveMustacheTemplate("{{auth.claims.org.id}}", parameters),
                "#998: the claim of that exact name is read first, as for an identity header");
    }

    @Test
    void bodyOnlyIfShouldReadANamespacedClaimByItsExactName() {
        // #1132: an $onlyIf names a claim as the token writes it, as a placeholder does
        Map<String, Object> data = Map.of("admin", Map.of(
                "$onlyIf", "auth.claims.https://example.com/role", "include", true));
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, rootOf(new JWTClaimsSet.Builder()
                .claim("https://example.com/role", "editor").build()));

        assertEquals("{\"admin\":{\"include\":true}}",
                Resolver.resolveJsonData(data, parameters).toString());
    }

    @Test
    void bodyOnlyIfShouldLeaveTheObjectOutWhenTheNamespacedClaimIsMissing() {
        // As an absent value skips a step guard; without a validated token, the call fails
        Map<String, Object> data = Map.of("admin", Map.of(
                "$onlyIf", "auth.claims.https://example.com/role", "include", true));
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, rootOf(new JWTClaimsSet.Builder()
                .claim("sub", "alice").build()));

        assertEquals("{}", Resolver.resolveJsonData(data, parameters).toString());
        assertThrows(CallerClaimMissingException.class,
                () -> Resolver.resolveJsonData(data, new HashMap<>()));
    }

    @Test
    void bodyOnlyIfShouldLetTheObjectReadTheNamespacedClaimItGuards() {
        // The guarded claim is optional inside its object: sent with the claim, left out without
        Map<String, Object> data = Map.of("admin", Map.of(
                "$onlyIf", "auth.claims.https://example.com/role",
                "role", "{{auth.claims.https://example.com/role}}"));
        Map<String, Object> withRole = new HashMap<>();
        CallerClaims.putInto(withRole, rootOf(new JWTClaimsSet.Builder()
                .claim("https://example.com/role", "editor").build()));
        Map<String, Object> withoutRole = new HashMap<>();
        CallerClaims.putInto(withoutRole, rootOf(new JWTClaimsSet.Builder()
                .claim("sub", "alice").build()));

        assertEquals("{\"admin\":{\"role\":\"editor\"}}",
                Resolver.resolveJsonData(data, withRole).toString());
        assertEquals("{}", Resolver.resolveJsonData(data, withoutRole).toString());
    }

    @Test
    void ofShouldAcceptANamespacedClaimHoldingNestedObjects() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder()
                .claim("https://example.com/profile",
                        Map.of("address", Map.of("country", "US")))
                .build());
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, root);

        assertEquals("US", CallerClaims.claim(root, "https://example.com/profile.address.country"));
        assertEquals("US", Resolver.resolveMustacheTemplate(
                "{{auth.claims.https://example.com/profile.address.country}}", parameters),
                "#998: a dotted claim and its path share nested objects, frozen once each");
    }

    @Test
    void ofShouldNotLetANestedClaimStandInForARejectedDottedClaim() {
        Map<String, Object> root = rootOf(new JWTClaimsSet.Builder()
                .claim("profile.id", " invalid-user")
                .claim("profile", Map.of("id", "nested-user")).build());
        Map<String, Object> parameters = new HashMap<>();
        CallerClaims.putInto(parameters, root);

        assertNull(CallerClaims.claim(root, "profile.id"),
                "#998: an identity header must not send the nested claim instead");
        assertThrows(io.ikanos.validation.CallerClaimMissingException.class,
                () -> Resolver.resolveMustacheTemplate("{{auth.claims.profile.id}}", parameters),
                "#998: a template must not send the nested claim instead");
    }
}
