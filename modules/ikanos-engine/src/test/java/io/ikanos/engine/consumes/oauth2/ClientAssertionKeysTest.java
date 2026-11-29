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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.math.BigInteger;
import java.security.spec.ECFieldFp;
import java.security.spec.ECParameterSpec;
import java.security.spec.ECPoint;
import java.security.spec.EllipticCurve;
import java.security.KeyPair;
import java.security.PrivateKey;
import java.security.interfaces.ECPrivateKey;
import java.security.interfaces.RSAPrivateKey;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Reading and checking the private key of {@code privateKeyJwt} (#1102).
 */
class ClientAssertionKeysTest {

    private static final KeyPair RSA = TestKeys.rsa(2048);
    private static final KeyPair P256 = TestKeys.ec("secp256r1");
    private static final KeyPair P384 = TestKeys.ec("secp384r1");

    @ParameterizedTest
    @ValueSource(strings = {"RS256", "RS384"})
    void readShouldAcceptAnRsaKeyOfAtLeast2048Bits(String algorithm) {
        PrivateKey key = ClientAssertionKeys.read(TestKeys.pem(RSA.getPrivate()), algorithm);
        assertInstanceOf(RSAPrivateKey.class, key);
    }

    @Test
    void readShouldAcceptAnEcKeyOnTheCurveOfItsAlgorithm() {
        assertInstanceOf(ECPrivateKey.class,
                ClientAssertionKeys.read(TestKeys.pem(P256.getPrivate()), "ES256"));
        assertInstanceOf(ECPrivateKey.class,
                ClientAssertionKeys.read(TestKeys.pem(P384.getPrivate()), "ES384"));
    }

    @Test
    void readShouldRefuseAnEcKeyOnAnotherCurve() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClientAssertionKeys.read(TestKeys.pem(P256.getPrivate()), "ES384"));
        assertTrue(e.getMessage().contains("P-384"), e.getMessage());
    }

    @Test
    void readShouldRefuseAKeyOfTheWrongType() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClientAssertionKeys.read(TestKeys.pem(P256.getPrivate()), "RS256"));
        assertTrue(e.getMessage().contains("not an RSA key"), e.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> ClientAssertionKeys.read(TestKeys.pem(RSA.getPrivate()), "ES256"));
    }

    @Test
    void readShouldRefuseAnRsaKeyShorterThan2048Bits() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClientAssertionKeys.read(TestKeys.pem(TestKeys.rsa(1024).getPrivate()),
                        "RS256"));
        assertTrue(e.getMessage().contains("1024 bits"), e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"RSA PRIVATE KEY", "EC PRIVATE KEY"})
    void readShouldRefuseAPkcs1OrSec1KeyWithTheCommandThatConvertsIt(String type) {
        String pem = TestKeys.pem(type, RSA.getPrivate().getEncoded());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClientAssertionKeys.read(pem, "RS256"));

        assertTrue(e.getMessage().contains("openssl pkcs8 -topk8"), e.getMessage());
    }

    @Test
    void readShouldRefuseAnEncryptedKey() {
        String encrypted = TestKeys.pem("ENCRYPTED PRIVATE KEY", RSA.getPrivate().getEncoded());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClientAssertionKeys.read(encrypted, "RS256"));

        assertTrue(e.getMessage().contains("encrypted"), e.getMessage());
    }

    @Test
    void readShouldRefuseTextThatIsNotAPem() {
        assertThrows(IllegalArgumentException.class,
                () -> ClientAssertionKeys.read("not a key", "RS256"));
        assertThrows(IllegalArgumentException.class, () -> ClientAssertionKeys.read("", "RS256"));
    }

    @Test
    void messagesShouldNeverQuoteTheKey() {
        String pem = TestKeys.pem(P256.getPrivate());
        String body = pem.split("\n")[1];

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClientAssertionKeys.read(pem, "RS384"));

        assertFalse(e.getMessage().contains(body), e.getMessage());
        assertEquals(-1, e.getMessage().indexOf("MII"), e.getMessage());
    }

    /**
     * A key on secp256k1, a 256-bit curve that is not P-256. The JDK can't generate one any more,
     * so it is built from the curve's public domain parameters (SEC 2), with a private value of 1:
     * the check only reads the curve.
     */
    private static ECPrivateKey secp256k1Key() {
        BigInteger p = new BigInteger(
                "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEFFFFFC2F", 16);
        EllipticCurve curve =
                new EllipticCurve(new ECFieldFp(p), BigInteger.ZERO, BigInteger.valueOf(7));
        ECPoint generator = new ECPoint(
                new BigInteger("79BE667EF9DCBBAC55A06295CE870B07029BFCDB2DCE28D959F2815B16F81798",
                        16),
                new BigInteger("483ADA7726A3C4655DA4FBFC0E1108A8FD17B448A68554199C47D08FFB10D4B8",
                        16));
        BigInteger order = new BigInteger(
                "FFFFFFFFFFFFFFFFFFFFFFFFFFFFFFFEBAAEDCE6AF48A03BBFD25E8CD0364141", 16);
        ECParameterSpec params = new ECParameterSpec(curve, generator, order, 1);
        return new ECPrivateKey() {
            private static final long serialVersionUID = 1L;

            @Override
            public BigInteger getS() {
                return BigInteger.ONE;
            }

            @Override
            public ECParameterSpec getParams() {
                return params;
            }

            @Override
            public String getAlgorithm() {
                return "EC";
            }

            @Override
            public String getFormat() {
                return null;
            }

            @Override
            public byte[] getEncoded() {
                return null;
            }
        };
    }

    @Test
    void checkShouldRefuseA256BitCurveThatIsNotP256() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> ClientAssertionKeys.check(secp256k1Key(), "ES256"));

        assertTrue(e.getMessage().contains("ES256 needs P-256"), e.getMessage());
    }
}
