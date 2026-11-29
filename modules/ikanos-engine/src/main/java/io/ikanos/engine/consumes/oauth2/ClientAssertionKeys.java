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

import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.RSAPrivateKey;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.Base64;
import com.nimbusds.jose.jwk.Curve;

/**
 * Reads the private key of a consumed {@code oauth2} adapter with {@code privateKeyJwt} (#1102),
 * and checks it against {@code signingAlgorithm}.
 *
 * <p>Only a PKCS#8 PEM (a {@code BEGIN PRIVATE KEY} block) is read, with the JDK's
 * {@link KeyFactory}, so no BouncyCastle dependency is needed. A PKCS#1 or SEC1 PEM
 * ({@code BEGIN RSA PRIVATE KEY}, {@code BEGIN EC PRIVATE KEY}) is refused with the command that
 * converts it. Messages never quote the key.</p>
 */
public final class ClientAssertionKeys {

    /** The command that converts a PKCS#1 or SEC1 PEM to PKCS#8. */
    static final String CONVERT = "openssl pkcs8 -topk8 -nocrypt -in key.pem -out key-pkcs8.pem";

    /** The PEM label of a PKCS#8 key. */
    private static final String LABEL = "PRIVATE KEY";

    // Built from parts: a whole PEM marker in the source reads as a key to secret scanners
    private static final String BEGIN = "-----" + "BEGIN " + LABEL + "-----";
    private static final String END = "-----" + "END " + LABEL + "-----";

    private ClientAssertionKeys() {
    }

    /**
     * @param pem       the PEM text of the key
     * @param algorithm {@code RS256}, {@code RS384}, {@code ES256} or {@code ES384}
     * @return the key, checked against {@code algorithm}
     * @throws IllegalArgumentException naming what is wrong, never quoting the key
     */
    public static PrivateKey read(String pem, String algorithm) {
        if (pem == null || pem.isBlank()) {
            throw new IllegalArgumentException("the private key is empty");
        }
        if (pem.contains("BEGIN RSA PRIVATE KEY") || pem.contains("BEGIN EC PRIVATE KEY")) {
            throw new IllegalArgumentException("the private key is a PKCS#1 or SEC1 PEM; "
                    + "convert it to PKCS#8 with: " + CONVERT);
        }
        if (pem.contains("BEGIN ENCRYPTED PRIVATE KEY")) {
            throw new IllegalArgumentException("the private key is encrypted; give it "
                    + "unencrypted, from a secret store: " + CONVERT);
        }
        int begin = pem.indexOf(BEGIN);
        int end = pem.indexOf(END);
        if (begin < 0 || end < begin) {
            throw new IllegalArgumentException(
                    "the private key is not a PKCS#8 PEM (a BEGIN PRIVATE KEY block)");
        }
        byte[] der;
        try {
            der = Base64.getMimeDecoder().decode(pem.substring(begin + BEGIN.length(), end));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("the private key's PEM body is not Base64");
        }
        PrivateKey key = parse(der, algorithm);
        check(key, algorithm);
        return key;
    }

    private static PrivateKey parse(byte[] der, String algorithm) {
        String type = algorithm != null && algorithm.startsWith("ES") ? "EC" : "RSA";
        try {
            return KeyFactory.getInstance(type).generatePrivate(new PKCS8EncodedKeySpec(der));
        } catch (InvalidKeySpecException e) {
            throw new IllegalArgumentException("the private key is not an " + type
                    + " key, which " + algorithm + " needs");
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(type + " keys are not supported by this JDK", e);
        }
    }

    /**
     * Checks {@code key} against {@code algorithm}. An EC key is checked by its curve, not its
     * size: secp256k1 is 256 bits too, but ES256 is P-256 only, and the signer would refuse it on
     * every token request. Package-private for tests.
     */
    static void check(PrivateKey key, String algorithm) {
        if (key instanceof RSAPrivateKey rsa) {
            int bits = rsa.getModulus().bitLength();
            if (bits < 2048) {
                throw new IllegalArgumentException("the RSA private key has " + bits
                        + " bits; " + algorithm + " needs at least 2048");
            }
        } else if (key instanceof ECPrivateKey ec) {
            Curve expected = "ES384".equals(algorithm) ? Curve.P_384 : Curve.P_256;
            Curve actual = Curve.forECParameterSpec(ec.getParams());
            if (!expected.equals(actual)) {
                throw new IllegalArgumentException("the EC private key is on "
                        + (actual != null ? actual.getName() : "another curve") + "; "
                        + algorithm + " needs " + expected.getName());
            }
        }
    }
}
