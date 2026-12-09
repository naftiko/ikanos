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

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.PKCS8EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import javax.crypto.Cipher;
import javax.crypto.EncryptedPrivateKeyInfo;
import javax.crypto.SecretKey;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;

/**
 * Reads PEM certificates and private keys with the JDK alone, so the engine needs no BouncyCastle
 * dependency.
 *
 * <p>Private keys are read from PKCS#8 ({@code BEGIN PRIVATE KEY}) and encrypted PKCS#8
 * ({@code BEGIN ENCRYPTED PRIVATE KEY}, as {@code openssl pkcs8 -topk8} writes it). A PKCS#1 or
 * SEC1 key ({@code BEGIN RSA PRIVATE KEY}, {@code BEGIN EC PRIVATE KEY}) is refused with the
 * command that converts it. Errors never quote the key or the passphrase.</p>
 */
public final class Pem {

    /** The command that converts a PKCS#1 or SEC1 PEM to PKCS#8. */
    public static final String CONVERT =
            "openssl pkcs8 -topk8 -nocrypt -in key.pem -out key-pkcs8.pem";

    // Built from parts: a whole PEM marker in the source reads as a key to secret scanners
    private static final String DASHES = "-----";
    private static final String BEGIN = DASHES + "BEGIN ";
    private static final String KEY = "PRIVATE KEY";
    private static final String ENCRYPTED_KEY = "ENCRYPTED " + KEY;

    /** The key algorithms tried, in turn, on a PKCS#8 key. */
    private static final List<String> KEY_ALGORITHMS = List.of("RSA", "EC", "EdDSA", "XDH",
            "RSASSA-PSS");

    private Pem() {
    }

    /**
     * Returns PEM text as given, or decoded from base64 when it holds no PEM block: a PEM text
     * is often base64-encoded once more to fit on one line, such as in an environment variable.
     *
     * @param text PEM text, or base64 of one
     * @param what how errors name the value, such as "the client certificate"
     * @return the PEM text
     * @throws IllegalArgumentException when it is empty, or neither PEM nor base64 of a PEM
     */
    public static String text(String text, String what) {
        if (text == null || text.isBlank()) {
            throw new IllegalArgumentException(what + " is empty");
        }
        if (text.contains(BEGIN)) {
            return text;
        }
        String decoded;
        try {
            decoded = new String(Base64.getMimeDecoder().decode(text.strip()),
                    StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(what + " is neither PEM nor base64-encoded PEM");
        }
        if (!decoded.contains(BEGIN)) {
            throw new IllegalArgumentException(what + " is neither PEM nor base64-encoded PEM");
        }
        return decoded;
    }

    /**
     * Reads the certificates of a PEM text, in order.
     *
     * @param pem PEM text, or base64 of one
     * @param what how errors name the value
     * @return at least one certificate
     * @throws IllegalArgumentException when no certificate can be read
     */
    public static List<X509Certificate> certificates(String pem, String what) {
        String text = text(pem, what);
        if (!text.contains(BEGIN + "CERTIFICATE" + DASHES)) {
            throw new IllegalArgumentException(what + " holds no PEM certificate (a BEGIN "
                    + "CERTIFICATE block)");
        }
        Collection<? extends Certificate> read;
        try {
            read = CertificateFactory.getInstance("X.509")
                    .generateCertificates(new ByteArrayInputStream(
                            certificateBlocks(text).getBytes(StandardCharsets.US_ASCII)));
        } catch (CertificateException e) {
            throw new IllegalArgumentException(what + " is not a valid PEM certificate", e);
        }
        List<X509Certificate> certificates = new ArrayList<>();
        for (Certificate certificate : read) {
            if (certificate instanceof X509Certificate x509) {
                certificates.add(x509);
            }
        }
        if (certificates.isEmpty()) {
            throw new IllegalArgumentException(what + " holds no X.509 certificate");
        }
        return certificates;
    }

    /**
     * The {@code CERTIFICATE} blocks of a PEM text, without what lies around them, such as the
     * {@code Bag Attributes} lines {@code openssl pkcs12} writes, which the JDK refuses.
     */
    private static String certificateBlocks(String text) {
        String begin = BEGIN + "CERTIFICATE" + DASHES;
        String end = DASHES + "END CERTIFICATE" + DASHES;
        StringBuilder blocks = new StringBuilder();
        int from = text.indexOf(begin);
        while (from >= 0) {
            int to = text.indexOf(end, from);
            if (to < 0) {
                break;
            }
            blocks.append(text, from, to + end.length()).append('\n');
            from = text.indexOf(begin, to);
        }
        return blocks.toString();
    }

    /**
     * Reads the DER body of the PEM block with {@code label}, such as {@code PRIVATE KEY}.
     *
     * @param pem PEM text
     * @param label the block label
     * @param what how errors name the value
     * @return the decoded body, or {@code null} when the text has no such block
     * @throws IllegalArgumentException when the block's body is not base64
     */
    public static byte[] block(String pem, String label, String what) {
        String begin = BEGIN + label + DASHES;
        String end = DASHES + "END " + label + DASHES;
        int from = pem.indexOf(begin);
        int to = from < 0 ? -1 : pem.indexOf(end, from);
        if (from < 0 || to < 0) {
            return null;
        }
        try {
            return Base64.getMimeDecoder().decode(pem.substring(from + begin.length(), to));
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException(what + "'s PEM body is not base64");
        }
    }

    /**
     * Reads a private key from PKCS#8 PEM, decrypting it with {@code passphrase} when it is an
     * encrypted PKCS#8 key.
     *
     * @param pem PEM text, or base64 of one
     * @param passphrase the passphrase of an encrypted key, or {@code null}
     * @param what how errors name the value, such as "the client private key"
     * @return the private key
     * @throws IllegalArgumentException naming what is wrong, never quoting the key or passphrase
     */
    public static PrivateKey privateKey(String pem, char[] passphrase, String what) {
        String text = text(pem, what);
        if (text.contains(BEGIN + "RSA " + KEY) || text.contains(BEGIN + "EC " + KEY)) {
            throw new IllegalArgumentException(what + " is a PKCS#1 or SEC1 PEM; convert it to "
                    + "PKCS#8 with: " + CONVERT);
        }
        byte[] encrypted = block(text, ENCRYPTED_KEY, what);
        if (encrypted != null) {
            if (passphrase == null || passphrase.length == 0) {
                throw new IllegalArgumentException(what + " is encrypted and no passphrase is "
                        + "given");
            }
            byte[] der = decrypt(encrypted, passphrase, what);
            try {
                return pkcs8(der, what);
            } finally {
                Arrays.fill(der, (byte) 0);
            }
        }
        byte[] der = block(text, KEY, what);
        if (der == null) {
            throw new IllegalArgumentException(what + " is not a PKCS#8 PEM (a BEGIN PRIVATE KEY "
                    + "or BEGIN ENCRYPTED PRIVATE KEY block)");
        }
        if (passphrase != null && passphrase.length > 0) {
            throw new IllegalArgumentException(what + " is not encrypted, but a passphrase is "
                    + "given");
        }
        try {
            return pkcs8(der, what);
        } finally {
            Arrays.fill(der, (byte) 0);
        }
    }

    /** Decrypts an encrypted PKCS#8 key (PBES2, or a PBES1 algorithm the JDK knows). */
    private static byte[] decrypt(byte[] encrypted, char[] passphrase, String what) {
        EncryptedPrivateKeyInfo info;
        try {
            info = new EncryptedPrivateKeyInfo(encrypted);
        } catch (java.io.IOException e) {
            throw new IllegalArgumentException(what + " is not a valid encrypted PKCS#8 key");
        }
        String algorithm = info.getAlgName();
        PBEKeySpec keySpec = new PBEKeySpec(passphrase);
        try {
            SecretKey secret = SecretKeyFactory.getInstance(algorithm).generateSecret(keySpec);
            Cipher cipher = Cipher.getInstance(algorithm);
            cipher.init(Cipher.DECRYPT_MODE, secret, info.getAlgParameters());
            return info.getKeySpec(cipher).getEncoded();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalArgumentException(what + " is encrypted with " + algorithm
                    + ", which this JDK cannot decrypt");
        } catch (InvalidKeySpecException e) {
            // The decrypted bytes are not a key: a wrong passphrase, almost always
            throw new IllegalArgumentException("the passphrase of " + what + " is wrong");
        } catch (GeneralSecurityException e) {
            throw new IllegalArgumentException("the passphrase of " + what + " is wrong, or "
                    + "the key cannot be decrypted");
        } finally {
            keySpec.clearPassword();
        }
    }

    /** Reads a PKCS#8 key, trying each key algorithm in turn. */
    private static PrivateKey pkcs8(byte[] der, String what) {
        PKCS8EncodedKeySpec spec = new PKCS8EncodedKeySpec(der);
        for (String algorithm : KEY_ALGORITHMS) {
            try {
                return KeyFactory.getInstance(algorithm).generatePrivate(spec);
            } catch (InvalidKeySpecException | NoSuchAlgorithmException e) {
                // Not this algorithm: try the next one
            }
        }
        throw new IllegalArgumentException(what + " is not an RSA, EC or EdDSA PKCS#8 key");
    }
}
