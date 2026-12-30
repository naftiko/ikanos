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
package io.ikanos.engine.consumes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.net.ConnectException;
import java.security.cert.CertificateException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.spec.consumes.ResiliencySpec;
import io.ikanos.spec.consumes.RetrySpec;

/** What a retry covers and how long it waits (#384). */
class RetryPolicyTest {

    private static final long NOW = FakeRetryTiming.START.toEpochMilli();

    private final FakeRetryTiming timing = new FakeRetryTiming();

    private static RetryPolicy.Answer answer(StubResult result) {
        return RetryPolicy.Answer.of(result);
    }

    @ParameterizedTest
    @CsvSource({"429, true", "502, true", "503, true", "504, true", "0, true", "1000, true",
        "1001, true", "1002, false", "200, false", "304, false", "400, false", "401, false",
        "403, false", "404, false", "408, false", "409, false", "500, false", "501, false",
        "505, false"})
    void coversShouldAcceptOnlyAnswersThatMayImprove(int status, boolean expected) {
        assertEquals(expected, RetryPolicy.covers(answer(new StubResult(status))));
    }

    @Test
    void coversShouldRefuseATlsFailureAnywhereInTheCauseChain() {
        Throwable failure = new IOException("closed", new SSLHandshakeException("refused"));

        assertFalse(RetryPolicy.covers(answer(new StubResult(1001, failure))));
        // As gRPC reports it: UNAVAILABLE
        assertFalse(RetryPolicy.covers(new RetryPolicy.Answer(503, null, failure)));
        assertTrue(RetryPolicy.covers(answer(new StubResult(1000, new ConnectException("refused")))));
    }

    /** What Restlet's client throws when a handshake fails, the TLS error left out. */
    @Test
    void failedInHandshakeShouldRecognizeAConnectionLostBeforeItWasEstablished() {
        assertTrue(RetryPolicy.failedInHandshake(new IOException(connectFailure(
                "Unable to establish the connection: java.io.IOException: Connection closed by"
                        + " peer", new IOException("Connection closed by peer")))));
        assertTrue(RetryPolicy.failedInHandshake(connectFailure(
                "Unable to establish the connection: timed out", null)));

        assertFalse(RetryPolicy.failedInHandshake(connectFailure(
                "Unable to establish the connection: refused", new IOException("proxy"))));
        assertFalse(RetryPolicy.failedInHandshake(connectFailure(
                "Unable to connect to localhost:1: timed out", null)));
        assertFalse(RetryPolicy.failedInHandshake(new ConnectException()));
        assertFalse(RetryPolicy.failedInHandshake(new IOException("Connection closed by peer")));
        assertFalse(RetryPolicy.failedInHandshake(null));
    }

    private static ConnectException connectFailure(String message, Throwable cause) {
        ConnectException failure = new ConnectException(message);
        failure.initCause(cause);
        return failure;
    }

    @Test
    void isTlsFailureShouldEndOnACauseChainWithoutTlsError() {
        assertFalse(RetryPolicy.isTlsFailure(null));
        assertFalse(RetryPolicy.isTlsFailure(new IOException(new CertificateException("other"))));
    }

    @ParameterizedTest
    @CsvSource({"1, 200", "2, 400", "3, 800", "4, 1600", "6, 5000"})
    void delayShouldDoubleItsUpperBoundUpToTheCap(int attempts, long expected) {
        assertEquals(expected, timing.policy(5).delayMillis(attempts, answer(new StubResult(503))));
    }

    @Test
    void delayShouldBeDrawnFromZero() {
        timing.random(0);

        assertEquals(0, timing.policy(5).delayMillis(1, answer(new StubResult(503))));
    }

    @Test
    void delayShouldTakeRetryAfterAsAMinimumOnly() {
        RetryPolicy policy = timing.policy(5);

        assertEquals(2000, policy.delayMillis(1, answer(new StubResult(429).retryAfter("2"))));
        assertEquals(1600, policy.delayMillis(4, answer(new StubResult(429).retryAfter("1"))));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {"0 | 0", " 7 | 7000", "120 | 120000",
        "Wed, 30 Dec 2026 10:00:05 GMT | 5000", "Wednesday, 30-Dec-26 10:00:05 GMT | 5000",
        "Wed Dec 30 10:00:05 2026 | 5000", "Wed, 30 Dec 2026 09:00:00 GMT | 0",
        "-3 | 0", "1.5 | 0", "soon | 0", "٣ | 0"})
    void retryAfterShouldReadSecondsAndDates(String value, long expected) {
        assertEquals(expected, RetryPolicy.retryAfterMillis(value, NOW));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = "")
    void retryAfterShouldBeZeroWithoutAValue(String value) {
        assertEquals(0, RetryPolicy.retryAfterMillis(value, NOW));
    }

    @Test
    void retryAfterShouldStayPastTheLimitWithMoreDigitsThanALong() {
        long delay = RetryPolicy.retryAfterMillis("99999999999999999999999", NOW);

        assertTrue(timing.policy(2).isPastLimit(0, delay));
    }

    @Test
    void isPastLimitShouldCountFromTheFirstAttempt() {
        RetryPolicy policy = timing.policy(3);
        long first = policy.now();
        timing.advance(29_000);

        assertFalse(policy.isPastLimit(first, 1000));
        assertTrue(policy.isPastLimit(first, 1001));
    }

    @Test
    void ofShouldSendCallsOnceWithoutRetry() {
        assertNull(RetryPolicy.of("aria", null));
        assertNull(RetryPolicy.of("aria", new ResiliencySpec()));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = {-1, 0, 1, 6})
    void ofShouldRefuseAttemptsOutOfBounds(Integer maxAttempts) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> RetryPolicy.of("aria", retry(maxAttempts)));

        assertTrue(error.getMessage().contains("consumes 'aria'")
                && error.getMessage().contains("from 2 to 5"), error.getMessage());
    }

    @ParameterizedTest
    @ValueSource(ints = {2, 5})
    void ofShouldKeepTheDeclaredAttempts(int maxAttempts) {
        assertEquals(maxAttempts, RetryPolicy.of("aria", retry(maxAttempts)).maxAttempts());
    }

    private static ResiliencySpec retry(Integer maxAttempts) {
        RetrySpec retry = new RetrySpec();
        retry.setMaxAttempts(maxAttempts);
        ResiliencySpec resiliency = new ResiliencySpec();
        resiliency.setRetry(retry);
        return resiliency;
    }
}
