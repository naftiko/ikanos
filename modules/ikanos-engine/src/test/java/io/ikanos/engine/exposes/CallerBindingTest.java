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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import com.nimbusds.jwt.JWTClaimsSet;
import io.ikanos.engine.consumes.oauth2.LiveCaller;

/** Who comes back for what a call left behind (#1631). */
class CallerBindingTest {

    private static final String ALICE = "[\"api\",\"sub\",\"https://idp\",\"alice\"]";
    private static final String BOB = "[\"api\",\"sub\",\"https://idp\",\"bob\"]";

    /** The binding of a token with these claims, as the exposed adapter validated it. */
    private static String binding(String owner, Map<String, Object> claims) {
        JWTClaimsSet.Builder token = new JWTClaimsSet.Builder().issuer("https://idp")
                .subject("alice");
        claims.forEach(token::claim);
        Request request = new Request();
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_CLAIMS_ATTRIBUTE,
                token.build());
        request.getAttributes().put(OAuth2AuthenticationRestlet.VALIDATED_TOKEN_ATTRIBUTE,
                "the-raw-token");
        return CallerBinding.of(owner, LiveCaller.of(request));
    }

    @Test
    void admitsShouldNeedTheSameClientAndAllTheScopesOfTheStart() {
        String start = binding(ALICE, Map.of("azp", "app", "scope", "read write"));

        assertTrue(CallerBinding.admits(start,
                binding(ALICE, Map.of("azp", "app", "scope", "write more read"))));
        assertFalse(CallerBinding.admits(start,
                binding(ALICE, Map.of("azp", "app", "scope", "read"))));
        assertFalse(CallerBinding.admits(start,
                binding(ALICE, Map.of("azp", "other", "scope", "read write"))));
        assertFalse(CallerBinding.admits(start, binding(ALICE, Map.of("scope", "read write"))));
        assertFalse(CallerBinding.admits(start,
                binding(BOB, Map.of("azp", "app", "scope", "read write"))));
        assertFalse(CallerBinding.admits(start, CallerBinding.of(ALICE, null)));
    }

    @Test
    void admitsShouldCompareTheOwnerOnlyWhenNothingElseIsBound() {
        assertTrue(CallerBinding.admits(ALICE, binding(ALICE, Map.of("azp", "app"))));
        assertFalse(CallerBinding.admits(ALICE, binding(BOB, Map.of("azp", "app"))));
    }

    @Test
    void raiseShouldAddTheScopesOfTheTokenThatComesBack() {
        String narrow = binding(ALICE, Map.of("azp", "app", "scope", "read"));
        String wide = binding(ALICE, Map.of("azp", "app", "scope", "write read"));

        assertEquals(wide, CallerBinding.raise(narrow, wide));
        assertEquals(wide, CallerBinding.raise(wide, narrow), "it never goes down");
        assertEquals(CallerBinding.identity(narrow), CallerBinding.identity(wide));
    }

    @Test
    void raiseShouldLeaveABindingToTheOwnerAlone() {
        assertEquals(ALICE, CallerBinding.raise(ALICE,
                binding(ALICE, Map.of("azp", "app", "scope", "read"))));
    }

    /** Microsoft Entra ID names the client in azp or appid, and the scopes in scp. */
    @Test
    void ofShouldReadTheClientAndTheScopesWhateverClaimHoldsThem() {
        String start = binding(ALICE, Map.of("appid", "app", "scp", "read"));

        assertTrue(CallerBinding.admits(start,
                binding(ALICE, Map.of("client_id", "app", "scope", "read"))));
        assertFalse(CallerBinding.admits(start, binding(ALICE, Map.of("appid", "other",
                "scp", "read"))));
        assertFalse(CallerBinding.admits(start, binding(ALICE, Map.of("appid", "app"))));
    }

    @Test
    void ofShouldNotHoldTheToken() {
        String binding = binding(ALICE, Map.of("azp", "app", "scope", "read"));

        assertFalse(binding.contains("the-raw-token"), binding);
        assertEquals(ALICE, CallerBinding.owner(binding));
    }
}
