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
package io.ikanos.durable;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/**
 * Deterministic IDs of the events a flow publishes, so a replayed execution publishes the same
 * IDs and a client that deduplicates by {@code eventId} sees each event once.
 *
 * <p>An ID is {@code evt_} and the first 16 bytes (32 hex digits) of the SHA-256 of its inputs.
 * Each input is written with its length before it, and each kind of ID with its own tag, so two
 * different sets of inputs never encode to the same bytes, whatever characters they hold.</p>
 */
public final class EventIds {

    /** What every ID starts with. */
    public static final String PREFIX = "evt_";

    private static final int ID_BYTES = 16;
    private static final byte EMITTED = 1;
    private static final byte COLLECTED = 2;

    private EventIds() {
    }

    /**
     * The ID of an event an {@code emit} step publishes.
     *
     * @param flow the name that scopes the event, such as the flow's qualified name or, as the
     *        engine passes it, the qualified name of the event contract
     * @param idempotencyKey what identifies the execution for good, such as its idempotency key
     *        or, as the engine passes it, its execution ID
     * @param stepKey the step's key in the execution, such as its node path
     * @param itemIndex the index of the item inside a {@code forEach}, or {@code null} outside one
     */
    public static String emitted(String flow, String idempotencyKey, String stepKey,
            Integer itemIndex) {
        Encoder encoder = new Encoder(EMITTED).text(flow).text(idempotencyKey).text(stepKey);
        if (itemIndex == null) {
            encoder.flag(false);
        } else {
            encoder.flag(true).number(itemIndex);
        }
        return encoder.id();
    }

    /**
     * The ID of the event a correlation or a window publishes once complete.
     *
     * @param flow the flow's qualified name
     * @param correlationKey the correlation or window key
     * @param startMs when the window, or the correlation, started, in epoch milliseconds as the
     *        engine recorded it
     */
    public static String collected(String flow, String correlationKey, long startMs) {
        return new Encoder(COLLECTED).text(flow).text(correlationKey).number(startMs).id();
    }

    /** The length-prefixed encoding of the inputs of an ID. */
    static final class Encoder {
        private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();

        Encoder(byte kind) {
            bytes.write(kind);
        }

        Encoder text(String value) {
            byte[] utf8 = Objects.requireNonNull(value, "An event ID input is null")
                    .getBytes(StandardCharsets.UTF_8);
            number(utf8.length);
            bytes.writeBytes(utf8);
            return this;
        }

        Encoder number(long value) {
            for (int shift = 56; shift >= 0; shift -= 8) {
                bytes.write((int) (value >>> shift));
            }
            return this;
        }

        Encoder flag(boolean value) {
            bytes.write(value ? 1 : 0);
            return this;
        }

        byte[] encoded() {
            return bytes.toByteArray();
        }

        String id() {
            try {
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(encoded());
                return PREFIX + HexFormat.of().formatHex(hash, 0, ID_BYTES);
            } catch (NoSuchAlgorithmException e) {
                throw new IllegalStateException("SHA-256 is not available", e);
            }
        }
    }
}
