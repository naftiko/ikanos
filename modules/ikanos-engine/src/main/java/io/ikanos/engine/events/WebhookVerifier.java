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

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import io.ikanos.spec.events.WebhooksSpec;
import io.ikanos.validation.EventExpressions;
import dev.cel.common.types.CelType;
import dev.cel.common.types.SimpleType;
import io.ikanos.validation.StepGuard;

/**
 * Verifies the signature of an inbound webhook delivery, with the preset its {@code webhooks}
 * block names (plan item 12):
 *
 * <ul>
 * <li>{@code standard-webhooks} (the default): {@code webhook-id}, {@code webhook-timestamp} and
 * {@code webhook-signature} ({@code v1,<base64>}, several separated by spaces), HMAC-SHA256 over
 * {@code <id>.<timestamp>.<body>} with the key a {@code whsec_} secret encodes in base64;</li>
 * <li>{@code stripe}: {@code Stripe-Signature} ({@code t=<seconds>,v1=<hex>,...}), HMAC-SHA256
 * over {@code <t>.<body>};</li>
 * <li>{@code github}: {@code X-Hub-Signature-256} ({@code sha256=<hex>}), HMAC-SHA256 over the
 * body, with no signed time: replay protection rests on deduplication by delivery ID;</li>
 * <li>{@code custom}: the {@code header} holds the signature, {@code algorithm} names the HMAC,
 * and CEL expressions over {@code headers} and the raw {@code body} give the signed content and,
 * optionally, the signed time in seconds.</li>
 * </ul>
 *
 * <p>The signature is checked against each secret, so an old and a new secret overlap during a
 * rotation, and compared in constant time. A signed time outside {@code toleranceMs} of now
 * fails the delivery. A {@code custom} header may hold several signatures separated by spaces or
 * commas, each in hex or base64 and optionally prefixed with a label ({@code sha256=},
 * {@code v1,}).</p>
 */
final class WebhookVerifier {

    static final String STANDARD_WEBHOOKS = "standard-webhooks";
    static final String STRIPE = "stripe";
    static final String GITHUB = "github";
    static final String CUSTOM = "custom";

    private static final String WHSEC = "whsec_";

    private final String preset;
    private final String header;
    private final String algorithm;
    private final String signedContent;
    private final String timestamp;
    private final long toleranceMs;
    private final List<byte[]> keys;
    private final Clock clock;
    private final long evaluationLimit;

    /** The roots of {@code signedContent} and {@code timestamp}, typed as the load checks them. */
    static final Map<String, CelType> RAW_TYPES = Map.of(EventExpressions.HEADERS,
            EventExpressions.STRING_MAP, EventExpressions.BODY, SimpleType.STRING);

    /**
     * @param verification the block, or {@code null} for the default preset
     * @param secrets the secrets, resolved from the bindings, in order
     */
    WebhookVerifier(WebhooksSpec.Verification verification, List<String> secrets, Clock clock,
            long evaluationLimit) {
        WebhooksSpec.Verification spec = verification != null ? verification
                : new WebhooksSpec.Verification();
        this.preset = spec.getPreset() != null ? spec.getPreset()
                : WebhooksSpec.Verification.DEFAULT_PRESET;
        this.header = spec.getHeader();
        this.algorithm = spec.getAlgorithm() != null ? spec.getAlgorithm() : "hmac-sha256";
        this.signedContent = spec.getSignedContent();
        this.timestamp = spec.getTimestamp();
        this.toleranceMs = spec.getToleranceMs() != null ? spec.getToleranceMs()
                : WebhooksSpec.Verification.DEFAULT_TOLERANCE_MS;
        this.clock = Objects.requireNonNull(clock, "clock");
        this.evaluationLimit = evaluationLimit;
        List<byte[]> resolved = new ArrayList<>();
        for (String secret : secrets) {
            if (secret != null && !secret.isEmpty()) {
                resolved.add(keyOf(secret));
            }
        }
        if (resolved.isEmpty()) {
            throw new IllegalArgumentException("A webhooks verification needs at least one"
                    + " secret: declare 'verification.secrets', bound in capability.binds");
        }
        this.keys = List.copyOf(resolved);
    }

    /** Whether the delivery's signed time can be replayed: no preset or expression gives one. */
    boolean hasSignedTime() {
        return !GITHUB.equals(preset) && !(CUSTOM.equals(preset) && timestamp == null);
    }

    /**
     * Whether a delivery is authentic.
     *
     * @param headers its headers, names lower-cased
     * @param body its raw body
     */
    boolean verify(Map<String, String> headers, byte[] body) {
        try {
            return switch (preset) {
                case STRIPE -> verifyStripe(headers, body);
                case GITHUB -> verifyGithub(headers, body);
                case CUSTOM -> verifyCustom(headers, body);
                default -> verifyStandard(headers, body);
            };
        } catch (RuntimeException e) {
            // A malformed header or an expression that cannot be evaluated: not authentic
            return false;
        }
    }

    private boolean verifyStandard(Map<String, String> headers, byte[] body) {
        String id = headers.get("webhook-id");
        String time = headers.get("webhook-timestamp");
        String signatures = headers.get("webhook-signature");
        if (id == null || time == null || signatures == null || !withinTolerance(time)) {
            return false;
        }
        byte[] signed = concat((id + "." + time + ".").getBytes(StandardCharsets.UTF_8), body);
        List<byte[]> given = new ArrayList<>();
        for (String token : signatures.trim().split("\\s+")) {
            if (token.startsWith("v1,")) {
                decodeBase64(token.substring(3), given);
            }
        }
        return anyMatches("HmacSHA256", signed, given);
    }

    private boolean verifyStripe(Map<String, String> headers, byte[] body) {
        String value = headers.get("stripe-signature");
        if (value == null) {
            return false;
        }
        String time = null;
        List<byte[]> given = new ArrayList<>();
        for (String part : value.split(",")) {
            int equals = part.indexOf('=');
            if (equals < 0) {
                continue;
            }
            String key = part.substring(0, equals).trim();
            String item = part.substring(equals + 1).trim();
            if ("t".equals(key)) {
                time = item;
            } else if ("v1".equals(key)) {
                decodeHex(item, given);
            }
        }
        if (time == null || !withinTolerance(time)) {
            return false;
        }
        byte[] signed = concat((time + ".").getBytes(StandardCharsets.UTF_8), body);
        return anyMatches("HmacSHA256", signed, given);
    }

    private boolean verifyGithub(Map<String, String> headers, byte[] body) {
        String value = headers.get("x-hub-signature-256");
        if (value == null || !value.startsWith("sha256=")) {
            return false;
        }
        List<byte[]> given = new ArrayList<>();
        decodeHex(value.substring("sha256=".length()), given);
        return anyMatches("HmacSHA256", body, given);
    }

    private boolean verifyCustom(Map<String, String> headers, byte[] body) {
        String value = header == null ? null : headers.get(header.toLowerCase(Locale.ROOT));
        if (value == null) {
            return false;
        }
        Map<String, Object> roots = new HashMap<>();
        roots.put(EventExpressions.HEADERS, headers);
        roots.put(EventExpressions.BODY, new String(body, StandardCharsets.UTF_8));
        if (timestamp != null) {
            Object time = StepGuard.value("The verification timestamp", timestamp, roots,
                    evaluationLimit, RAW_TYPES);
            if (!(time instanceof Number number) || !withinTolerance(number.longValue())) {
                return false;
            }
        }
        Object content = StepGuard.value("The verification signedContent", signedContent, roots,
                evaluationLimit, RAW_TYPES);
        if (!(content instanceof String text)) {
            return false;
        }
        List<byte[]> given = new ArrayList<>();
        for (String token : value.trim().split("[\\s,]+")) {
            String signature = token;
            // A label such as sha256=, told apart from the padding that ends a base64 value
            int equals = signature.indexOf('=');
            if (equals > 0 && !signature.substring(equals).chars().allMatch(c -> c == '=')) {
                signature = signature.substring(equals + 1);
            }
            decodeHex(signature, given);
            decodeBase64(signature, given);
        }
        return anyMatches(macName(algorithm), text.getBytes(StandardCharsets.UTF_8), given);
    }

    /** The JCA name of an {@code algorithm} of the schema. */
    static String macName(String algorithm) {
        return switch (algorithm) {
            case "hmac-sha1" -> "HmacSHA1";
            case "hmac-sha512" -> "HmacSHA512";
            default -> "HmacSHA256";
        };
    }

    private boolean withinTolerance(String seconds) {
        try {
            return withinTolerance(Long.parseLong(seconds.trim()));
        } catch (NumberFormatException e) {
            return false;
        }
    }

    private boolean withinTolerance(long seconds) {
        long skew = Math.abs(clock.millis() - seconds * 1000L);
        return skew <= toleranceMs;
    }

    private boolean anyMatches(String mac, byte[] signed, List<byte[]> given) {
        if (given.isEmpty()) {
            return false;
        }
        boolean matched = false;
        for (byte[] key : keys) {
            byte[] expected = hmac(mac, key, signed);
            for (byte[] signature : given) {
                // Every comparison runs, so the time taken does not tell which one matched
                matched |= MessageDigest.isEqual(expected, signature);
            }
        }
        return matched;
    }

    static byte[] hmac(String mac, byte[] key, byte[] content) {
        try {
            Mac instance = Mac.getInstance(mac);
            instance.init(new SecretKeySpec(key, mac));
            return instance.doFinal(content);
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(mac + " is not available", e);
        }
    }

    /** The key bytes of a secret: a {@code whsec_} secret holds them in base64. */
    static byte[] keyOf(String secret) {
        if (secret.startsWith(WHSEC)) {
            try {
                return Base64.getDecoder().decode(secret.substring(WHSEC.length()));
            } catch (IllegalArgumentException e) {
                // Never quotes the secret
                throw new IllegalArgumentException("A whsec_ webhook secret is not valid base64",
                        e);
            }
        }
        return secret.getBytes(StandardCharsets.UTF_8);
    }

    private static void decodeHex(String text, List<byte[]> into) {
        if (text.isEmpty() || text.length() % 2 != 0) {
            return;
        }
        try {
            into.add(HexFormat.of().parseHex(text));
        } catch (IllegalArgumentException e) {
            // Not hex
        }
    }

    private static void decodeBase64(String text, List<byte[]> into) {
        if (text.isEmpty()) {
            return;
        }
        try {
            into.add(Base64.getDecoder().decode(text));
        } catch (IllegalArgumentException e) {
            // Not base64
        }
    }

    private static byte[] concat(byte[] head, byte[] tail) {
        byte[] all = new byte[head.length + tail.length];
        System.arraycopy(head, 0, all, 0, head.length);
        System.arraycopy(tail, 0, all, head.length, tail.length);
        return all;
    }
}
