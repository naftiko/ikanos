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

import java.net.ConnectException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.DoubleSupplier;
import java.util.function.LongSupplier;
import javax.net.ssl.SSLException;
import org.restlet.Context;
import org.restlet.data.Status;
import io.ikanos.engine.execution.DurableScope;
import io.ikanos.spec.consumes.ResiliencySpec;
import io.ikanos.spec.consumes.RetrySpec;

/**
 * When a consumed call is sent again, and after how long (#384): the {@code resiliency.retry} of a
 * consumed adapter, whatever its protocol. {@link #run} is the loop: around each attempt of
 * {@link ConsumedInvocation#invoke()}, or, for an MCP call in a journaled run, around the send in
 * its journaled action.
 *
 * <p>An answer is retried when the upstream gave none, or answered {@code 429}, {@code 502},
 * {@code 503} or {@code 504}. The delay before attempt {@code n + 1} is drawn between 0 and 200 ms
 * doubled at each attempt (full jitter), and is never shorter than the answer's
 * {@code Retry-After}. No attempt starts more than {@link #LIMIT_MILLIS} after the first.</p>
 */
public final class RetryPolicy {

    static final long FIRST_DELAY_MILLIS = 200;
    /** Not reached with the 5 attempts the schema allows; it bounds the doubling. */
    static final long MAX_DELAY_MILLIS = 5_000;
    static final long LIMIT_MILLIS = 30_000;

    /** How often a wait looks at whether the call is still wanted. */
    static final long WAIT_SLICE_MILLIS = 500;

    /** How Restlet's client words a connection that opened and could not be used, and its loss. */
    private static final String NOT_ESTABLISHED = "Unable to establish the connection";
    private static final String CLOSED = "Connection closed by peer";

    /** Waits, as {@link Thread#sleep(long)} does. */
    @FunctionalInterface
    public interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }

    /**
     * The clocks, the wait and the randomness of a policy, replaced in tests.
     *
     * @param nanoTime a monotonic clock, in nanoseconds
     * @param currentTimeMillis the wall clock a {@code Retry-After} date is read against
     * @param sleeper waits between two attempts
     * @param random draws the jitter, from 0 (included) to 1 (excluded)
     */
    public record Timing(LongSupplier nanoTime, LongSupplier currentTimeMillis, Sleeper sleeper,
            DoubleSupplier random) {

        public static final Timing SYSTEM = new Timing(System::nanoTime,
                System::currentTimeMillis, Thread::sleep,
                () -> ThreadLocalRandom.current().nextDouble());
    }

    /**
     * What the upstream answered to one attempt, as far as a retry needs it.
     *
     * @param status the HTTP status, or a status that means no answer
     *        ({@link ConsumedResult#noResponseReceived(int)})
     * @param retryAfter the {@code Retry-After} header, or {@code null}
     * @param cause why there was no answer, or {@code null}
     */
    public record Answer(int status, String retryAfter, Throwable cause) {

        static Answer of(ConsumedResult result) {
            return new Answer(result.status(), result.header("Retry-After"),
                    result.failureCause());
        }
    }

    /**
     * A failure of a protocol that reports the upstream's answers as exceptions, such as MCP. Any
     * other exception ends the call: it is no answer of the upstream.
     */
    public interface AnsweredFailure {

        /** @return the answer that failed the call, or {@code null} when it was not sent */
        Answer upstreamAnswer();
    }

    /**
     * A call as {@link #run} sends it, attempt after attempt.
     *
     * @param <T> what an attempt gives
     */
    public interface Call<T> {

        /**
         * Sends the call once.
         *
         * @param resends how many times it was sent before
         */
        T attempt(int resends) throws Exception;

        /** The answer behind what an attempt gave, or {@code null} when it needs no other. */
        Answer answerOf(T given);

        /** Whether sending the call again is safe, asked only when another attempt is wanted. */
        boolean mayBeSentAgain();

        /** Whether the adapter was stopped, so that nothing more may be sent. */
        boolean isStopped();

        /** Releases what an attempt gave, which another attempt replaces. */
        void discard(T given);

        /** The call in messages, such as {@code namespace.operation}. */
        String target();
    }

    private final int maxAttempts;
    private final Timing timing;

    public RetryPolicy(int maxAttempts, Timing timing) {
        this.maxAttempts = maxAttempts;
        this.timing = timing;
    }

    /**
     * The policy an adapter declares. The engine loads a capability without checking the schema,
     * so the bounds are checked here too.
     *
     * @param namespace the adapter's namespace, for the error message
     * @param resiliency the adapter's {@code resiliency}, or {@code null}
     * @return the policy, or {@code null} when each call is sent once
     * @throws IllegalArgumentException when {@code maxAttempts} is missing or out of bounds
     */
    public static RetryPolicy of(String namespace, ResiliencySpec resiliency) {
        if (resiliency == null || resiliency.getRetry() == null) {
            return null;
        }
        Integer declared = resiliency.getRetry().getMaxAttempts();
        if (declared == null || declared < RetrySpec.MIN_ATTEMPTS
                || declared > RetrySpec.MAX_ATTEMPTS) {
            throw new IllegalArgumentException("consumes '" + namespace
                    + "': resiliency.retry.maxAttempts must be an integer from "
                    + RetrySpec.MIN_ATTEMPTS + " to " + RetrySpec.MAX_ATTEMPTS
                    + (declared == null ? ", and is missing" : ", not " + declared));
        }
        return new RetryPolicy(declared, Timing.SYSTEM);
    }

    /** @return how many times a call may be sent, the first one included */
    public int maxAttempts() {
        return maxAttempts;
    }

    /**
     * Sends a call until an answer is not one to retry, the attempts or the time run out, or the
     * call is no longer wanted.
     *
     * @return what the last attempt gave
     * @throws Exception what the last attempt threw
     */
    public <T> T run(Call<T> call) throws Exception {
        long firstSent = now();
        for (int attempts = 1;; attempts++) {
            T given = null;
            Exception failure = null;
            Answer answer;
            try {
                given = call.attempt(attempts - 1);
                answer = call.answerOf(given);
            } catch (Exception e) {
                failure = e;
                answer = e instanceof AnsweredFailure answered ? answered.upstreamAnswer() : null;
            }
            if (attempts >= maxAttempts || answer == null || !covers(answer)
                    || !call.mayBeSentAgain() || call.isStopped()
                    || Thread.currentThread().isInterrupted()) {
                return end(given, failure);
            }
            long delay = delayMillis(attempts, answer);
            if (isPastLimit(firstSent, delay)) {
                return end(given, failure);
            }
            if (given != null) {
                // Before the wait, so its connection serves other calls meanwhile
                call.discard(given);
            }
            if (!await(delay, call::isStopped) || isPastLimit(firstSent, 0)) {
                return end(given, failure);
            }
            Context.getCurrentLogger().info("Sending the call to " + call.target()
                    + " again (attempt " + (attempts + 1) + " of " + maxAttempts + ") " + delay
                    + " ms after " + (ConsumedResult.noResponseReceived(answer.status())
                            ? "no answer" : "status " + answer.status()));
        }
    }

    private static <T> T end(T given, Exception failure) throws Exception {
        if (failure != null) {
            throw failure;
        }
        return given;
    }

    long now() {
        return timing.nanoTime().getAsLong();
    }

    /**
     * Whether an answer says the upstream may do better in a moment. A connection failure does,
     * except on a TLS error (the certificate will be the same) and on an error inside the
     * connector, such as a request it cannot write.
     */
    static boolean covers(Answer answer) {
        int status = answer.status();
        if (failedInHandshake(answer.cause())) {
            // Whatever the status: gRPC reports it as UNAVAILABLE, 503
            return false;
        }
        if (ConsumedResult.noResponseReceived(status)) {
            return status != Status.CONNECTOR_ERROR_INTERNAL.getCode();
        }
        return status == 429 || status == 502 || status == 503 || status == 504;
    }

    /** Whether a call failed on a TLS error, such as an untrusted or a refused certificate. */
    public static boolean isTlsFailure(Throwable failure) {
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof SSLException) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    /**
     * Whether a call failed before its TLS handshake ended. Restlet closes a connection whose
     * handshake fails before it reads why, so that a certificate that is not trusted reaches us
     * as a connection "closed by peer" while it was being established, without the TLS error.
     * A plain connection is established as soon as it is open.
     */
    static boolean failedInHandshake(Throwable failure) {
        if (isTlsFailure(failure)) {
            return true;
        }
        for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
            if (cause instanceof ConnectException && cause.getMessage() != null
                    && cause.getMessage().startsWith(NOT_ESTABLISHED)
                    // Not a failure Restlet gives another cause to, which is no lost handshake
                    && (cause.getCause() == null
                            || CLOSED.equals(cause.getCause().getMessage()))) {
                return true;
            }
            if (cause.getCause() == cause) {
                break;
            }
        }
        return false;
    }

    /**
     * How long to wait before the next attempt.
     *
     * @param attempts how many attempts were made
     * @param answer the answer to the last one
     */
    long delayMillis(int attempts, Answer answer) {
        long ceiling = Math.min(MAX_DELAY_MILLIS, FIRST_DELAY_MILLIS << (attempts - 1));
        long jittered = (long) (timing.random().getAsDouble() * ceiling);
        return Math.max(jittered, retryAfterMillis(answer.retryAfter(),
                timing.currentTimeMillis().getAsLong()));
    }

    /**
     * Reads a {@code Retry-After} header (RFC 9110 10.2.3): a number of seconds or a date.
     *
     * @return the milliseconds to wait, 0 when it is absent, past or not valid
     */
    static long retryAfterMillis(String value, long nowMillis) {
        if (value == null) {
            return 0;
        }
        String trimmed = value.trim();
        if (trimmed.matches("[0-9]+")) {
            // More digits than any wait the limit allows: only has to be past it
            return trimmed.length() > 9 ? Long.MAX_VALUE / 4 : Long.parseLong(trimmed) * 1000;
        }
        Long date = Freshness.httpDate(trimmed);
        return date == null ? 0 : Math.max(0, date - nowMillis);
    }

    /** Whether an attempt {@code delayMillis} from now would start past the overall limit. */
    boolean isPastLimit(long firstSentNanos, long delayMillis) {
        long elapsed = TimeUnit.NANOSECONDS.toMillis(now() - firstSentNanos);
        return delayMillis > LIMIT_MILLIS - elapsed;
    }

    /**
     * Waits before the next attempt, looking every {@link #WAIT_SLICE_MILLIS} at whether the call
     * is still wanted.
     *
     * @param abandoned whether the adapter can no longer send
     * @return {@code false} when the thread was interrupted (its flag is set again) or the call
     *         abandoned: it is not sent again
     * @throws DurableScope.Stopped in a journaled run that is cancelled or shutting down: the call
     *         has no recorded outcome, so a next process sends it again
     */
    boolean await(long delayMillis, BooleanSupplier abandoned) {
        long start = now();
        while (true) {
            DurableScope.stopIfStopping();
            if (abandoned.getAsBoolean()) {
                return false;
            }
            long left = delayMillis - TimeUnit.NANOSECONDS.toMillis(now() - start);
            if (left <= 0) {
                return true;
            }
            try {
                timing.sleeper().sleep(Math.min(left, WAIT_SLICE_MILLIS));
            } catch (InterruptedException e) {
                // Read before the flag is set again: an interrupted thread cannot read the store
                DurableScope.stopIfStopping();
                Thread.currentThread().interrupt();
                return false;
            }
        }
    }
}
