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
package io.ikanos.engine.exposes.mcp;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import javax.crypto.spec.GCMParameterSpec;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The {@code requestState} of a stateless multi round-trip request (MCP {@code 2026-07-28}).
 *
 * <p>The state passes through the client, so it is attacker-controlled input. It is sealed with
 * AES-GCM, which protects both its integrity and the answers it carries, and bound to the
 * principal, an expiry, a digest of the request (method, tool and arguments) and the digest of the
 * capability spec (the scope). State that fails any check is rejected. It carries the answers
 * collected so far and the keys still outstanding; it never carries step outputs or secrets.</p>
 *
 * <p>The key is the capability's sealing key ({@code durability.sealingKey} on the control port,
 * resolved from {@code binds}), shared by its MCP adapters and by replicas that declare the same
 * key. Without one, the key is random per process, so state does not survive a restart: the
 * client then gets an error and starts the call again.</p>
 */
public final class McpRequestState {

    /** How long a state stays valid. */
    static final Duration TTL = Duration.ofMinutes(10);

    private static final int IV_BYTES = 12;
    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();
    private static final ObjectMapper MAPPER = IkanosMappers.json();

    private final SecretKey key;
    private final Clock clock;
    private final String scope;

    /**
     * The content of a verified state.
     *
     * @param answers the answers collected so far, by input request key
     * @param pending the keys asked in the last round, still outstanding
     * @param executionId the journal-backed execution the call resumes, or {@code null} when the
     *        call replays from the start with the answers
     * @param round the round of that execution whose questions the state answers; 0 when the
     *        state names no execution
     * @param bound what the call was bound to beyond the request digest, such as the REST
     *        operation and its input parameters; {@code null} when nothing was
     * @param carried the state a replay needs, such as an upstream's {@code requestState}, by
     *        key: kept apart from the answers, so no answer can overwrite it
     * @param uploads the upload request the state answers (files extension): the files to
     *        confirm and their stored objects; {@code null} when it answers none
     * @param expiresAt when the state expires, as it was sealed
     */
    public record Content(ObjectNode answers, List<String> pending, String executionId,
            int round, JsonNode bound, ObjectNode carried, JsonNode uploads, Instant expiresAt) {
    }

    McpRequestState(SecretKey key, Clock clock) {
        this(key, clock, "");
    }

    McpRequestState(SecretKey key, Clock clock, String scope) {
        this.key = key;
        this.clock = clock;
        this.scope = scope;
    }

    /** How long a state stays valid once sealed, unless sealed with its own expiry. */
    public Duration ttl() {
        return TTL;
    }

    /** The current time of this sealer's clock. */
    public Instant now() {
        return clock.instant();
    }

    /**
     * Seals the state of an upload request (files extension): the record that it was issued,
     * with the files to confirm and their stored objects, bound to a principal and a request.
     * A retry that presents it answers the upload request, and never gets another one.
     *
     * @param expiresAt when the state expires, the latest an upload target may stay valid
     */
    public String sealUploads(String principal, String requestDigest, JsonNode uploads,
            Instant expiresAt) {
        return seal(principal, requestDigest, MAPPER.createObjectNode(), null, List.of(), null,
                0, null, expiresAt, uploads);
    }

    /** A state sealer with a fresh random key. */
    public static McpRequestState withRandomKey() {
        return withKey(randomKey());
    }

    /** A state sealer with the given key. */
    public static McpRequestState withKey(SecretKey key) {
        return withKey(key, "");
    }

    /**
     * A state sealer with the given key, whose states only open under the same scope. The scope
     * is the digest of the capability spec: a state sealed by a replica running another version
     * of the capability is rejected, so its answers are never replayed into changed steps.
     */
    public static McpRequestState withKey(SecretKey key, String scope) {
        return new McpRequestState(key, Clock.systemUTC(), scope);
    }

    /** A fresh random 256-bit AES key. */
    public static SecretKey randomKey() {
        try {
            KeyGenerator generator = KeyGenerator.getInstance("AES");
            generator.init(256, RANDOM);
            return generator.generateKey();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("AES is not available", e);
        }
    }

    /**
     * Parses a declared sealing key: base64 (standard or URL-safe) of 16, 24 or 32 bytes.
     *
     * @throws IllegalArgumentException when the value is not such a key; the message never
     *         carries the value
     */
    public static SecretKey parseKey(String base64) {
        byte[] bytes;
        try {
            String text = base64.trim();
            bytes = text.indexOf('-') >= 0 || text.indexOf('_') >= 0
                    ? Base64.getUrlDecoder().decode(text)
                    : Base64.getDecoder().decode(text);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("durability.sealingKey is not valid base64");
        }
        if (bytes.length != 16 && bytes.length != 24 && bytes.length != 32) {
            throw new IllegalArgumentException("durability.sealingKey must be an AES key of 128, "
                    + "192 or 256 bits; it has " + (bytes.length * 8) + " bits");
        }
        return new SecretKeySpec(bytes, "AES");
    }

    /** Seals the answers so far and the outstanding keys, bound to a principal and a request. */
    public String seal(String principal, String requestDigest, ObjectNode answers,
            List<String> pending) {
        return seal(principal, requestDigest, answers, pending, null, 0, null);
    }

    /**
     * Seals the state of a call that replays from the start: the answers so far, the state the
     * replay needs apart from them ({@code carried}), the outstanding keys and what the call is
     * bound to, or {@code null}.
     */
    public String sealReplay(String principal, String requestDigest, ObjectNode answers,
            ObjectNode carried, List<String> pending, JsonNode bound) {
        return seal(principal, requestDigest, answers, carried, pending, null, 0, bound, null,
                null);
    }

    /**
     * Seals the outstanding keys and, for a journal-backed call, the execution that keeps its
     * progress and the round whose questions they are, so the state answers that round only.
     * It may also carry what the call is bound to, such as a REST operation and its input
     * parameters, for a later request that does not repeat them.
     *
     * @param executionId the journal-backed execution, or {@code null} for a call that replays
     * @param round the round of that execution that asked; ignored without an execution
     * @param bound what the call is bound to, or {@code null}
     */
    public String seal(String principal, String requestDigest, ObjectNode answers,
            List<String> pending, String executionId, int round, JsonNode bound) {
        return seal(principal, requestDigest, answers, pending, executionId, round, bound, null);
    }

    /**
     * Seals a state as {@link #seal(String, String, ObjectNode, List, String, int, JsonNode)}
     * does, expiring at {@code expiresAt} instead of {@link #TTL} from now: a state issued again
     * for a round keeps that round's expiry, the one its unanswered call is swept at.
     *
     * @param expiresAt when the state expires, or {@code null} for {@link #TTL} from now
     */
    public String seal(String principal, String requestDigest, ObjectNode answers,
            List<String> pending, String executionId, int round, JsonNode bound,
            Instant expiresAt) {
        return seal(principal, requestDigest, answers, null, pending, executionId, round, bound,
                expiresAt, null);
    }

    private String seal(String principal, String requestDigest, ObjectNode answers,
            ObjectNode carried, List<String> pending, String executionId, int round,
            JsonNode bound, Instant expiresAt, JsonNode uploads) {
        ObjectNode payload = MAPPER.createObjectNode();
        if (uploads != null) {
            payload.set("u", uploads);
        }
        if (carried != null && !carried.isEmpty()) {
            payload.set("c", carried);
        }
        if (executionId != null) {
            payload.put("x", executionId);
            payload.put("r", round);
        }
        if (bound != null) {
            payload.set("b", bound);
        }
        payload.put("p", principal);
        payload.put("d", scope + "\n" + requestDigest);
        payload.put("e", expiresAt != null ? expiresAt.toEpochMilli()
                : clock.millis() + TTL.toMillis());
        payload.set("a", answers);
        payload.set("k", MAPPER.valueToTree(pending));
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            byte[] sealed = cipher.doFinal(MAPPER.writeValueAsBytes(payload));
            return Base64.getUrlEncoder().withoutPadding().encodeToString(
                    ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array());
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot seal requestState", e);
        }
    }

    /**
     * Opens a state presented by a client.
     *
     * @throws IllegalArgumentException when the state is malformed, tampered with, expired, or
     *         bound to another principal or request
     */
    public Content open(String token, String principal, String requestDigest) {
        JsonNode payload;
        try {
            byte[] bytes = Base64.getUrlDecoder().decode(token);
            if (bytes.length <= IV_BYTES) {
                throw new IllegalArgumentException("Invalid requestState");
            }
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, key,
                    new GCMParameterSpec(TAG_BITS, bytes, 0, IV_BYTES));
            payload = MAPPER.readTree(cipher.doFinal(bytes, IV_BYTES, bytes.length - IV_BYTES));
        } catch (GeneralSecurityException | IllegalArgumentException e) {
            throw new IllegalArgumentException("Invalid requestState", e);
        }
        if (!principal.equals(payload.path("p").asString())
                || !(scope + "\n" + requestDigest).equals(payload.path("d").asString())) {
            throw new IllegalArgumentException("requestState does not match this request");
        }
        if (clock.millis() > payload.path("e").asLong()) {
            throw new IllegalArgumentException("requestState has expired");
        }
        List<String> pending = new ArrayList<>();
        payload.path("k").forEach(key -> pending.add(key.asString()));
        JsonNode answers = payload.path("a");
        return new Content(answers.isObject() ? (ObjectNode) answers : MAPPER.createObjectNode(),
                pending, payload.path("x").asString(null), payload.path("r").asInt(0),
                payload.has("b") ? payload.get("b") : null,
                payload.path("c").isObject() ? (ObjectNode) payload.get("c")
                        : MAPPER.createObjectNode(),
                payload.has("u") ? payload.get("u") : null,
                Instant.ofEpochMilli(payload.path("e").asLong()));
    }

    /**
     * Digest of a request: method, name and arguments, with object keys sorted so that the same
     * arguments in another order give the same digest.
     */
    public static String digest(String method, String name, JsonNode arguments) {
        StringBuilder text = new StringBuilder(method).append('\n').append(name).append('\n');
        canonical(arguments, text);
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.toString().getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("SHA-256 is not available", e);
        }
    }

    static void canonical(JsonNode node, StringBuilder out) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            out.append("null");
        } else if (node.isObject()) {
            Map<String, JsonNode> sorted = new TreeMap<>();
            node.properties().forEach(entry -> sorted.put(entry.getKey(), entry.getValue()));
            out.append('{');
            sorted.forEach((name, value) -> {
                out.append(MAPPER.writeValueAsString(name)).append(':');
                canonical(value, out);
                out.append(',');
            });
            out.append('}');
        } else if (node.isArray()) {
            out.append('[');
            node.forEach(item -> {
                canonical(item, out);
                out.append(',');
            });
            out.append(']');
        } else if (node.isNumber() && node.isFloatingPointNumber()
                && !Double.isFinite(node.doubleValue())) {
            // 1e400 reads as an infinite double, which has no BigDecimal: write its text, which
            // no finite number shares
            out.append("n:").append(node.doubleValue());
        } else if (node.isNumber()) {
            // JSON Schema instance equality: 1, 1.0 and 1e0 are one number, so they hash alike
            java.math.BigDecimal number = node.decimalValue();
            if (number.signum() == 0) {
                out.append('0');
            } else {
                number = number.stripTrailingZeros();
                out.append(number.unscaledValue()).append('e').append(-number.scale());
            }
        } else {
            out.append(MAPPER.writeValueAsString(node));
        }
    }
}
