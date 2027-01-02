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
package io.ikanos.engine.events;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import io.ikanos.spec.events.WebhooksSpec;

class WebhookVerifierTest {

    private static final long NOW = 1_766_300_000L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochSecond(NOW), ZoneOffset.UTC);
    private static final byte[] BODY = "{\"id\":\"evt-1\"}".getBytes(StandardCharsets.UTF_8);
    private static final String SECRET = "a-shared-secret";
    private static final String WHSEC = "whsec_" + Base64.getEncoder().encodeToString(
            SECRET.getBytes(StandardCharsets.UTF_8));

    private static WebhooksSpec.Verification preset(String preset) {
        WebhooksSpec.Verification verification = new WebhooksSpec.Verification();
        verification.setPreset(preset);
        return verification;
    }

    private static WebhookVerifier verifier(WebhooksSpec.Verification verification,
            String... secrets) {
        return new WebhookVerifier(verification, List.of(secrets), CLOCK, 10_000);
    }

    private static byte[] hmac(String content) {
        return WebhookVerifier.hmac("HmacSHA256", SECRET.getBytes(StandardCharsets.UTF_8),
                content.getBytes(StandardCharsets.UTF_8));
    }

    private static Map<String, String> standard(long time, String signature) {
        return Map.of("webhook-id", "msg-1", "webhook-timestamp", Long.toString(time),
                "webhook-signature", signature);
    }

    private static String standardSignature(long time) {
        return "v1," + Base64.getEncoder().encodeToString(hmac("msg-1." + time + "."
                + new String(BODY, StandardCharsets.UTF_8)));
    }

    @Test
    void verifyShouldAcceptAStandardWebhooksSignatureByDefault() {
        assertTrue(verifier(null, WHSEC).verify(standard(NOW, standardSignature(NOW)), BODY));
    }

    @Test
    void verifyShouldAcceptAnyOfSeveralSignaturesAndSecrets() {
        String signatures = "v1,bm90LWl0 " + standardSignature(NOW);
        assertTrue(verifier(preset("standard-webhooks"), "whsec_b2xk", WHSEC)
                .verify(standard(NOW, signatures), BODY));
    }

    @Test
    void verifyShouldRefuseAStandardWebhooksDeliveryOutsideTheTolerance() {
        long old = NOW - 301;
        assertFalse(verifier(null, WHSEC).verify(standard(old, standardSignature(old)), BODY));
    }

    @Test
    void verifyShouldRefuseAChangedBody() {
        assertFalse(verifier(null, WHSEC).verify(standard(NOW, standardSignature(NOW)),
                "{\"id\":\"evt-2\"}".getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void verifyShouldRefuseADeliveryWithoutItsHeaders() {
        assertFalse(verifier(null, WHSEC).verify(Map.of(), BODY));
    }

    @Test
    void verifyShouldAcceptAStripeSignature() {
        String signature = HexFormat.of().formatHex(hmac(NOW + "."
                + new String(BODY, StandardCharsets.UTF_8)));
        assertTrue(verifier(preset("stripe"), SECRET).verify(
                Map.of("stripe-signature", "t=" + NOW + ",v1=" + signature), BODY));
        assertFalse(verifier(preset("stripe"), SECRET).verify(
                Map.of("stripe-signature", "t=" + (NOW - 1000) + ",v1=" + signature), BODY));
    }

    @Test
    void verifyShouldAcceptAGithubSignatureWithoutATime() {
        WebhookVerifier github = verifier(preset("github"), SECRET);
        String signature = "sha256=" + HexFormat.of().formatHex(hmac(
                new String(BODY, StandardCharsets.UTF_8)));
        assertTrue(github.verify(Map.of("x-hub-signature-256", signature), BODY));
        assertFalse(github.hasSignedTime());
    }

    @Test
    void verifyShouldEvaluateACustomSchemeOverTheRawBody() {
        WebhooksSpec.Verification custom = preset("custom");
        custom.setHeader("X-Registry-Signature");
        custom.setSignedContent("headers['x-registry-timestamp'] + '.' + body");
        custom.setTimestamp("int(headers['x-registry-timestamp'])");
        String signature = HexFormat.of().formatHex(hmac(NOW + "."
                + new String(BODY, StandardCharsets.UTF_8)));
        WebhookVerifier verifier = verifier(custom, SECRET);

        assertTrue(verifier.verify(Map.of("x-registry-signature", "sha256=" + signature,
                "x-registry-timestamp", Long.toString(NOW)), BODY));
        assertFalse(verifier.verify(Map.of("x-registry-signature", "sha256=" + signature,
                "x-registry-timestamp", Long.toString(NOW - 1000)), BODY));
        assertTrue(verifier.hasSignedTime());
    }

    @Test
    void constructorShouldRefuseAVerificationWithoutASecretWithoutQuotingOne() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> verifier(null, ""));
        assertTrue(e.getMessage().contains("secret"), e.getMessage());
        IllegalArgumentException invalid = assertThrows(IllegalArgumentException.class,
                () -> verifier(null, "whsec_!!not-base64!!"));
        assertFalse(invalid.getMessage().contains("not-base64"), invalid.getMessage());
    }
}
