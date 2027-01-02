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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.events.AgentSchedules;
import io.ikanos.engine.exposes.ScheduleOwners.Caller;

/**
 * Who owns the schedules a caller creates: one owner across adapters for a known issuer and
 * subject, one owner per adapter for anyone else, and never the same owner for two callers.
 */
class ScheduleOwnersTest {

    private static final String ISSUER = "https://idp.example";

    private static Caller token(String issuer, String subject, String clientId) {
        Map<String, Object> claims = new HashMap<>();
        claims.put("iss", issuer);
        claims.put("sub", subject);
        claims.put("client_id", clientId);
        return new Caller(false, claims, null);
    }

    private static Caller forwarded(String identity) {
        return new Caller(false, null, identity);
    }

    private static String owner(String namespace, Caller caller) {
        return ScheduleOwners.resolve(namespace, false, caller).owner();
    }

    private static String refusal(boolean sharedOwner, Caller caller) {
        return assertThrows(AgentSchedules.RefusedException.class,
                () -> ScheduleOwners.resolve("desk", sharedOwner, caller)).getMessage();
    }

    // ── Across adapters ──

    @Test
    void theSameIssuerAndSubjectShouldBeOneOwnerOnEveryAdapter() {
        assertEquals(owner("desk", token(ISSUER, "alice", "web")),
                owner("mobile", token(ISSUER, "alice", "phone")),
                "Whatever client the token was issued to");
    }

    @Test
    void theSameSubjectOfAnotherIssuerShouldBeAnotherOwner() {
        assertNotEquals(owner("desk", token(ISSUER, "alice", null)),
                owner("desk", token("https://partner.example", "alice", null)));
        assertNotEquals(owner("desk", token(ISSUER, "alice", null)),
                owner("desk", token(ISSUER + "/", "alice", null)),
                "An issuer is compared as its tokens write it");
    }

    @Test
    void aSubjectWithoutAKnownIssuerShouldBeAnOwnerOfItsAdapterOnly() {
        for (String unknown : new String[] {null, "", " "}) {
            Caller alice = token(unknown, "alice", null);

            assertEquals(owner("desk", alice), owner("desk", alice));
            assertNotEquals(owner("desk", alice), owner("mobile", alice));
            assertNotEquals(owner("desk", alice), owner("desk", token(ISSUER, "alice", null)));
        }
    }

    @Test
    void aClientWithoutASubjectShouldBeAnOwnerOfItsAdapterOnly() {
        Caller client = token(ISSUER, null, "batch");

        assertEquals(owner("desk", client), owner("desk", client));
        assertNotEquals(owner("desk", client), owner("mobile", client));
        assertNotEquals(owner("desk", client),
                owner("desk", token("https://partner.example", null, "batch")));
    }

    @Test
    void aClientShouldNeverBeTheSubjectSpelledLikeIt() {
        for (String issuer : new String[] {ISSUER, null}) {
            assertNotEquals(owner("desk", token(issuer, null, "alice")),
                    owner("desk", token(issuer, "alice", null)));
        }
    }

    @Test
    void aForwardedIdentityShouldBeAnOwnerOfItsAdapterOnly() {
        assertEquals(owner("desk", forwarded("alice")), owner("desk", forwarded("alice")));
        assertNotEquals(owner("desk", forwarded("alice")), owner("mobile", forwarded("alice")));
        assertNotEquals(owner("desk", forwarded("alice")),
                owner("desk", token(null, "alice", null)));
        assertNotEquals(owner("desk", forwarded("alice")),
                owner("desk", token(ISSUER, "alice", null)));
    }

    // ── A shared owner ──

    @Test
    void theCallersOfAnAdapterWithASharedOwnerShouldBeOneOwnerOfThatAdapter() {
        Caller unnamed = new Caller(false, null, null);

        String desk = ScheduleOwners.resolve("desk", true, unnamed).owner();

        assertEquals(desk, ScheduleOwners.resolve("desk", true, token(ISSUER, "alice", null))
                .owner());
        assertNotEquals(desk, ScheduleOwners.resolve("mobile", true, unnamed).owner());
        assertNotEquals(desk, owner("desk", forwarded("shared")));
        assertNotEquals(desk, owner("desk", token(null, "shared", null)));
    }

    @Test
    void aSharedOwnerShouldNameNoCreatorEvenWithAToken() {
        AgentSchedules.Principal shared = ScheduleOwners.resolve("desk", true,
                token(ISSUER, "gateway", "gateway-client"));

        assertNull(shared.subject());
        assertNull(shared.clientId());
    }

    // ── Refused ──

    @Test
    void aCallerNothingNamesShouldBeRefusedWithoutASharedOwner() {
        assertTrue(refusal(false, new Caller(false, null, null)).contains("who is calling"));
        assertTrue(refusal(false, forwarded(" ")).contains("who is calling"));
    }

    @Test
    void aGuestShouldBeRefusedEvenUnderASharedOwner() {
        assertTrue(refusal(false, new Caller(true, null, null)).contains("no credential"));
        assertTrue(refusal(true, new Caller(true, null, null)).contains("no credential"));
        assertTrue(refusal(false, new Caller(true, null, "alice")).contains("no credential"));
    }

    @Test
    void aTokenThatNamesNobodyShouldBeRefused() {
        assertTrue(refusal(false, token(ISSUER, null, null)).contains("names neither"));
        assertTrue(refusal(false, token(ISSUER, " ", "")).contains("names neither"));
    }

    // ── Ambiguous values ──

    @Test
    void noTwoCallersShouldGetTheSameOwnerWhateverTheirClaimsSpell() {
        String quote = "\",\"sub\",\"";
        List<Caller> callers = List.of(token("a", "b" + quote + "c", null),
                token("a" + quote + "b", "c", null), token("a\"", "b", null),
                token("a", "\"b", null), token("a\\", "b", null), token("a", "\\b", null),
                token("a\\\"", "b", null), token("ab", "c", null), token("a", "bc", null),
                token("a,b", "c", null), token("a", "b,c", null), token("a\u0000", "b", null),
                token("a", "\u0000b", null), token("a", "b", null), token("a", "b ", null),
                token("a", " b", null), token("a", "B", null), token("a", "\\u0062", null),
                token("adapter", "desk", null), token(null, "b", null),
                token("null", "b", null), token("a", null, "b"), token(null, null, "b"),
                token(null, "[\"issuer\",\"a\",\"sub\",\"b\"]", null),
                forwarded("b"), forwarded("[\"issuer\",\"a\",\"sub\",\"b\"]"));
        List<String> owners = new ArrayList<>();
        for (Caller caller : callers) {
            owners.add(owner("desk", caller));
        }

        assertEquals(callers.size(), owners.stream().distinct().count(), owners.toString());
    }

    @Test
    void anOwnerShouldSurviveAStoreEncodingThatReplacesWhatItCannotWrite() {
        // An unpaired surrogate is legal in JSON, and becomes '?' in UTF-8
        String first = owner("desk", token(ISSUER, "a\ud800", null));
        String second = owner("desk", token(ISSUER, "a\ud801", null));
        String composed = owner("desk", token(ISSUER, "\u00e9", null));
        String decomposed = owner("desk", token(ISSUER, "e\u0301", null));

        assertNotEquals(first, second);
        assertNotEquals(composed, decomposed);
        for (String owner : List.of(first, second, composed, decomposed)) {
            assertEquals(owner, new String(owner.getBytes(StandardCharsets.US_ASCII),
                    StandardCharsets.US_ASCII));
        }
    }

    // ── What is recorded beside the owner ──

    @Test
    void theOriginShouldTellApartTheSameSubjectOfTwoIssuersOrAdapters() {
        assertEquals(new ScheduleOwners.Origin(ISSUER, null),
                ScheduleOwners.originOf(owner("desk", token(ISSUER, "alice", null))));
        assertEquals(new ScheduleOwners.Origin(null, "desk"),
                ScheduleOwners.originOf(owner("desk", token(null, "alice", null))));
        assertEquals(new ScheduleOwners.Origin(ISSUER, "desk"),
                ScheduleOwners.originOf(owner("desk", token(ISSUER, null, "batch"))));
        assertEquals(new ScheduleOwners.Origin(null, "desk"),
                ScheduleOwners.originOf(owner("desk", forwarded("alice"))));
        assertEquals(new ScheduleOwners.Origin(null, "desk"), ScheduleOwners.originOf(
                ScheduleOwners.resolve("desk", true, new Caller(false, null, null)).owner()));
        for (String other : List.of("owner", "[]", "[\"desk\",\"sub\",\"a\",\"b\"]", "")) {
            assertEquals(new ScheduleOwners.Origin(null, null), ScheduleOwners.originOf(other));
        }
    }

    @Test
    void thePrincipalShouldCarryTheSubjectAndTheClientForAudit() {
        AgentSchedules.Principal user = ScheduleOwners.resolve("desk", false,
                token(ISSUER, "alice", "web"));
        AgentSchedules.Principal client = ScheduleOwners.resolve("desk", false,
                token(ISSUER, null, "batch"));

        assertEquals("alice", user.subject());
        assertEquals("web", user.clientId());
        assertNull(client.subject());
        assertEquals("batch", client.clientId());
        assertEquals("agent-7", ScheduleOwners.resolve("desk", false, forwarded("agent-7"))
                .subject());
    }
}
