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
import java.security.PublicKey;
import java.security.SecureRandom;
import java.security.Signature;
import java.security.interfaces.RSAKey;
import java.security.cert.Certificate;
import java.security.cert.CertificateException;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.security.spec.AlgorithmParameterSpec;
import java.security.spec.InvalidKeySpecException;
import java.security.spec.MGF1ParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.PSSParameterSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collection;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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

    /**
     * The key families whose key and certificate {@link #requireMatchingKey} can check, each with
     * the signature it checks them with. {@link #KEY_ALGORITHMS} reads a key of each.
     */
    private static final Map<String, String> SIGNATURES = Map.of(
            "RSA", "SHA256withRSA",
            "RSASSA-PSS", "RSASSA-PSS",
            "EC", "SHA256withECDSA",
            "EdDSA", "EdDSA",
            "ML-DSA", "ML-DSA");

    /** The key families {@link #requireMatchingKey} supports, as its errors list them. */
    private static final String SUPPORTED = "RSA, RSASSA-PSS, EC, EdDSA or ML-DSA";

    /**
     * The key algorithms tried, in turn, on a PKCS#8 key: the families of {@link #SIGNATURES},
     * and XDH, which is read so that {@link #requireMatchingKey} can name it when it refuses it.
     */
    private static final List<String> KEY_ALGORITHMS = List.of("RSA", "EC", "EdDSA",
            "RSASSA-PSS", "ML-DSA", "XDH");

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
        throw new IllegalArgumentException(what + " is not an " + SUPPORTED + " PKCS#8 key");
    }

    /**
     * Checks that a private key belongs to a certificate, by signing a random challenge with the
     * key and verifying it with the certificate's public key, so a key of another certificate
     * fails when it is loaded rather than at every handshake. The exposed {@code tls} and the
     * consumed {@code mtls} share this check.
     *
     * @param key the private key
     * @param certificateKey the public key of the certificate the key is given with
     * @param what how errors name the key, such as "the clientPrivateKey"
     * @param mismatch the error when the key is not the certificate's, such as "the
     *        clientPrivateKey does not match the clientCertificate"
     * @throws IllegalArgumentException when the key is not the certificate's, or is of a type this
     *         check does not support
     */
    public static void requireMatchingKey(PrivateKey key, PublicKey certificateKey, String what,
            String mismatch) {
        String keyFamily = family(key.getAlgorithm());
        if (keyFamily == null) {
            throw new IllegalArgumentException(what + " is a " + key.getAlgorithm()
                    + " key, which is not supported: use an " + SUPPORTED + " key");
        }
        String certificateFamily = family(certificateKey.getAlgorithm());
        if (!compatible(keyFamily, certificateFamily)) {
            throw new IllegalArgumentException(mismatch + " (a " + key.getAlgorithm()
                    + " key for a " + certificateKey.getAlgorithm() + " certificate)");
        }
        // An RSA key signs RSASSA-PSS too: check with PSS when either side is a PSS key
        String family = "RSASSA-PSS".equals(certificateFamily) ? certificateFamily : keyFamily;
        boolean matches;
        try {
            byte[] challenge = new byte[32];
            new SecureRandom().nextBytes(challenge);
            Signature signer = signature(family, key);
            signer.initSign(key);
            signer.update(challenge);
            byte[] signed = signer.sign();
            Signature verifier = signature(family, key);
            verifier.initVerify(certificateKey);
            verifier.update(challenge);
            matches = verifier.verify(signed);
        } catch (GeneralSecurityException e) {
            matches = false;
        }
        if (!matches) {
            throw new IllegalArgumentException(mismatch);
        }
    }

    /** The family of a key algorithm in {@link #SIGNATURES}, or {@code null}. */
    private static String family(String algorithm) {
        String upper = algorithm.toUpperCase(Locale.ROOT);
        return switch (upper) {
            case "RSA", "RSASSA-PSS", "EC" -> upper;
            case "EDDSA", "ED25519", "ED448" -> "EdDSA";
            default -> upper.startsWith("ML-DSA") ? "ML-DSA" : null;
        };
    }

    private static boolean compatible(String keyFamily, String certificateFamily) {
        return keyFamily.equals(certificateFamily)
                || ("RSA".equals(keyFamily) || "RSASSA-PSS".equals(keyFamily))
                        && ("RSA".equals(certificateFamily)
                                || "RSASSA-PSS".equals(certificateFamily));
    }

    private static Signature signature(String family, PrivateKey key)
            throws GeneralSecurityException {
        Signature signature = Signature.getInstance(SIGNATURES.get(family));
        if ("RSASSA-PSS".equals(family)) {
            // A PSS key may restrict its parameters: sign with those, or with SHA-256 by default
            AlgorithmParameterSpec parameters = key instanceof RSAKey rsa ? rsa.getParams() : null;
            signature.setParameter(parameters instanceof PSSParameterSpec ? parameters
                    : new PSSParameterSpec("SHA-256", "MGF1", MGF1ParameterSpec.SHA256, 32,
                            PSSParameterSpec.TRAILER_FIELD_BC));
        }
        return signature;
    }
}
