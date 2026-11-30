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
package io.ikanos.engine.consumes.oauth2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.data.Header;
import org.restlet.data.Status;

/**
 * Reading the {@code Bearer} challenge of an upstream (#1220).
 */
class BearerChallengeTest {

    private static Response answering(String challenge) {
        Response response = new Response(new Request());
        response.setStatus(Status.CLIENT_ERROR_UNAUTHORIZED);
        response.getHeaders().add(new Header("WWW-Authenticate", challenge));
        return response;
    }

    @Test
    void parametersShouldReadQuotedAndBareValues() {
        Map<String, String> parameters = BearerChallenge.parameters(answering(
                "Bearer realm=\"mcp\", error=\"insufficient_scope\", scope=\"a:read b:write\","
                        + " resource_metadata=\"https://mcp.example.com/.well-known/"
                        + "oauth-protected-resource\""));

        assertEquals("insufficient_scope", parameters.get("error"));
        assertEquals("a:read b:write", parameters.get("scope"));
        assertEquals("https://mcp.example.com/.well-known/oauth-protected-resource",
                parameters.get("resource_metadata"));
    }

    @Test
    void parametersShouldIgnoreAnotherSchemeAndAMissingHeader() {
        assertTrue(BearerChallenge.parameters(answering("Basic realm=\"x\"")).isEmpty());
        assertTrue(BearerChallenge.parameters(new Response(new Request())).isEmpty());
        assertTrue(BearerChallenge.parameters(null).isEmpty());
    }

    @Test
    void parametersShouldReadAnEightKilobyteQuotedValueWithoutOverflowingTheStack() {
        // The connector accepts response headers up to 8 KB: any upstream can send one. A greedy
        // group of alternatives recurses once per character, and overflows at about 2,000
        String value = "ab".repeat(2_000) + "x".repeat(4_000);
        String escaped = "a\\\"b".repeat(1_500);

        Map<String, String> plain = BearerChallenge.parse("error=\"" + value + "\", scope=ok");
        Map<String, String> quotes = BearerChallenge.parse("error=\"" + escaped + "\", scope=ok");

        assertEquals(value, plain.get("error"));
        assertEquals("ok", plain.get("scope"));
        assertEquals("a\"b".repeat(1_500), quotes.get("error"));
        assertEquals("ok", quotes.get("scope"));
        assertEquals(value, BearerChallenge.parameters(answering("Bearer error=\"" + value + "\""))
                .get("error"));
    }

    @Test
    void parametersShouldKeepTheFirstOfARepeatedName() {
        assertEquals("first", BearerChallenge.parse("scope=first, scope=second").get("scope"));
    }

    @Test
    void scopesShouldKeepOnlyWellFormedUniqueTokens() {
        assertEquals(List.of("a:read", "b"), BearerChallenge.scopes("a:read  b a:read \"bad\""));
        assertTrue(BearerChallenge.scopes(null).isEmpty());
        assertTrue(BearerChallenge.scopes("  ").isEmpty());
    }

    @Test
    void scopesShouldBeBounded() {
        StringBuilder many = new StringBuilder();
        for (int i = 0; i < 100; i++) {
            many.append("s").append(i).append(' ');
        }
        assertEquals(BearerChallenge.MAX_SCOPES, BearerChallenge.scopes(many.toString()).size());
        assertTrue(BearerChallenge.scopes("x".repeat(200)).isEmpty(), "A token over 128 is not one");
    }
}
