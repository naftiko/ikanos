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
package io.ikanos.engine.util;

import java.nio.ByteBuffer;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * AES-GCM sealing under the capability's sealing key, shared by everything the engine seals: an
 * MCP {@code requestState}, the credentials of an upstream task, the client state entries and the
 * journal payloads. A sealed value is a random 12-byte IV followed by the ciphertext and its
 * 128-bit tag; the associated data, when given, binds it to where it belongs (a namespace, a key),
 * so it cannot be opened anywhere else.
 */
public final class AesGcm {

    /** The length of the IV that starts a sealed value. */
    public static final int IV_BYTES = 12;

    private static final int TAG_BITS = 128;
    private static final SecureRandom RANDOM = new SecureRandom();

    private AesGcm() {
    }

    /**
     * Seals {@code plain} under {@code key}.
     *
     * @param aad the associated data it is bound to, or {@code null} for none
     * @return the IV followed by the ciphertext and tag
     * @throws IllegalStateException when the JDK cannot seal, which a valid AES key never causes
     */
    public static byte[] seal(SecretKey key, byte[] aad, byte[] plain) {
        try {
            byte[] iv = new byte[IV_BYTES];
            RANDOM.nextBytes(iv);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv));
            if (aad != null) {
                cipher.updateAAD(aad);
            }
            byte[] sealed = cipher.doFinal(plain);
            return ByteBuffer.allocate(iv.length + sealed.length).put(iv).put(sealed).array();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException("Cannot seal with AES-GCM", e);
        }
    }

    /**
     * Opens what {@link #seal} sealed, from {@code offset} in {@code sealed}.
     *
     * @param aad the associated data it was bound to, or {@code null} for none
     * @return the plain bytes
     * @throws GeneralSecurityException when it was sealed under another key, bound to other data,
     *         tampered with, or is too short to hold an IV and a tag
     */
    public static byte[] open(SecretKey key, byte[] aad, byte[] sealed, int offset)
            throws GeneralSecurityException {
        if (sealed.length - offset <= IV_BYTES) {
            throw new GeneralSecurityException("The sealed value is too short");
        }
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, sealed, offset,
                IV_BYTES));
        if (aad != null) {
            cipher.updateAAD(aad);
        }
        return cipher.doFinal(sealed, offset + IV_BYTES, sealed.length - offset - IV_BYTES);
    }
}
