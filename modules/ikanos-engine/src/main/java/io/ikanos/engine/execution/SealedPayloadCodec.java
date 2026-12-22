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
package io.ikanos.engine.execution;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.Objects;
import javax.crypto.SecretKey;
import io.ikanos.durable.store.PayloadCodec;
import io.ikanos.engine.util.AesGcm;

/**
 * A {@link PayloadCodec} that seals what another one encodes, with AES-GCM under the declared
 * {@code durability.sealingKey}: the journal and the inbox then hold step results, elicitation
 * answers and upstream results only sealed.
 *
 * <p>A sealed payload starts with the two bytes {@code 0x00 0x01}, which no JSON text starts
 * with. A payload without them was written before the key was declared, or by an Ikanos that did
 * not seal, and is decoded as it is, so a store needs no migration. A sealed payload that cannot
 * be opened, under another key, fails the decode: the execution it belongs to cannot resume.</p>
 *
 * <p>Not sealed: failure records ({@code ACTION_FAILED}, {@code EXECUTION_FAILED}), which the
 * runner writes as an error class and message without a codec, and idempotency keys. Every payload
 * shares one associated data, so sealing keeps payloads secret but does not bind one to its
 * execution.</p>
 */
final class SealedPayloadCodec implements PayloadCodec {

    /** The bytes a sealed payload starts with: a NUL, then the format version. */
    static final byte[] MARK = {0x00, 0x01};

    private static final byte[] AAD = "ikanos journal payload".getBytes(StandardCharsets.UTF_8);

    private final PayloadCodec codec;
    private final SecretKey key;

    SealedPayloadCodec(PayloadCodec codec, SecretKey key) {
        this.codec = Objects.requireNonNull(codec, "codec");
        this.key = Objects.requireNonNull(key, "key");
    }

    @Override
    public byte[] encode(Object value) {
        byte[] sealed = AesGcm.seal(key, AAD, codec.encode(value));
        byte[] payload = new byte[MARK.length + sealed.length];
        System.arraycopy(MARK, 0, payload, 0, MARK.length);
        System.arraycopy(sealed, 0, payload, MARK.length, sealed.length);
        return payload;
    }

    @Override
    public Object decode(byte[] bytes) {
        if (!isSealed(bytes)) {
            return codec.decode(bytes);
        }
        try {
            return codec.decode(AesGcm.open(key, AAD, bytes, MARK.length));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("A journaled payload is sealed under another "
                    + "durability.sealingKey than this one: the execution cannot be read");
        }
    }

    static boolean isSealed(byte[] bytes) {
        return bytes.length > MARK.length && bytes[0] == MARK[0] && bytes[1] == MARK[1];
    }
}
