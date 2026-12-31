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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import io.ikanos.engine.LogCapture;
import io.ikanos.engine.observability.OtelTestFixtures;
import io.ikanos.engine.observability.TelemetryBootstrap;
import io.opentelemetry.sdk.OpenTelemetrySdk;
import io.opentelemetry.sdk.testing.exporter.InMemorySpanExporter;

/** The retry loop of {@link ConsumedInvocation#invoke()} (#384), on a clock that never waits. */
class ConsumedInvocationRetryTest {

    private final InMemorySpanExporter spans = InMemorySpanExporter.create();
    private final FakeRetryTiming timing = new FakeRetryTiming();

    @BeforeEach
    void setUp() {
        TelemetryBootstrap.init(OpenTelemetrySdk.builder()
                .setTracerProvider(OtelTestFixtures.tracerProvider(spans)).build());
    }

    @AfterEach
    void tearDown() {
        TelemetryBootstrap.reset();
        Thread.interrupted();
    }

    /** Answers in turn; an exception is thrown. */
    private class Call extends ConsumedInvocation {
        final Deque<Object> answers;
        final List<ConsumedResult> metrics = new ArrayList<>();
        RetryPolicy policy = timing.policy(3);
        boolean idempotent = true;
        boolean prepared = true;
        boolean stopped;
        long took;
        int sends;

        Call(Object... answers) {
            this.answers = new ArrayDeque<>(List.of(answers));
        }

        @Override
        public String namespace() {
            return "aria";
        }

        @Override
        public ConsumedOperationView operation() {
            return ConsumedOperationView.NONE;
        }

        @Override
        public boolean idempotent() {
            return idempotent;
        }

        @Override
        protected RetryPolicy retryPolicy() {
            return policy;
        }

        @Override
        protected boolean prepareToRetry() {
            return prepared;
        }

        @Override
        protected boolean isStopped() {
            return stopped;
        }

        @Override
        protected ConsumedResult doInvoke() throws Exception {
            sends++;
            timing.advance(took);
            Object answer = answers.pop();
            if (answer instanceof Exception e) {
                throw e;
            }
            return (ConsumedResult) answer;
        }

        @Override
        protected ClientSpanDescriptor spanDescriptor() {
            return new ClientSpanDescriptor("GET", "http://aria.example.com/Patient?name=secret");
        }

        @Override
        protected void recordMetrics(TelemetryBootstrap telemetry, ConsumedResult result,
                double durationSec) {
            metrics.add(result);
        }
    }

    @Test
    void invokeShouldSendAgainUntilAnAnswerSucceeds() throws Exception {
        StubResult first = new StubResult(503);
        StubResult second = new StubResult(429);
        StubResult last = new StubResult(200);
        Call call = new Call(first, second, last);

        assertSame(last, call.invoke());
        assertEquals(List.of(200L, 400L), timing.sleeps);
        assertEquals(List.of(1, 1, 0), List.of(first.releases, second.releases, last.releases));
    }

    @Test
    void invokeShouldReturnTheLastAnswerUnreleasedOnceAttemptsRunOut() throws Exception {
        StubResult last = new StubResult(504);
        Call call = new Call(new StubResult(503), new StubResult(502), last, new StubResult(200));

        assertSame(last, call.invoke());
        assertEquals(3, call.sends);
        assertEquals(0, last.releases);
    }

    @Test
    void invokeShouldSendOnceWithoutAPolicy() throws Exception {
        Call call = new Call(new StubResult(503), new StubResult(200));
        call.policy = null;

        assertEquals(503, call.invoke().status());
        assertEquals(1, call.sends);
    }

    @Test
    void invokeShouldNeverSendANonIdempotentCallTwice() throws Exception {
        Call call = new Call(new StubResult(1001), new StubResult(200));
        call.idempotent = false;

        assertEquals(1001, call.invoke().status());
        assertEquals(1, call.sends);
    }

    @Test
    void invokeShouldSendOnceACallThatCannotBeKept() throws Exception {
        Call call = new Call(new StubResult(503), new StubResult(200));
        call.prepared = false;

        assertEquals(503, call.invoke().status());
        assertEquals(1, call.sends);
    }

    @Test
    void invokeShouldNotRetryAnException() {
        IllegalStateException failure = new IllegalStateException("no token");
        Call call = new Call(new StubResult(503), failure, new StubResult(200));

        assertSame(failure, assertThrows(IllegalStateException.class, call::invoke));
        assertEquals(2, call.sends);
    }

    @Test
    void invokeShouldWaitTheRetryAfterOfTheAnswer() throws Exception {
        Call call = new Call(new StubResult(429).retryAfter("3"), new StubResult(200));

        assertEquals(200, call.invoke().status());
        assertEquals(3000, timing.slept());
    }

    @Test
    void invokeShouldReturnAtOnceWhenRetryAfterPassesTheLimit() throws Exception {
        StubResult answer = new StubResult(429).retryAfter("31");
        Call call = new Call(answer, new StubResult(200));

        assertSame(answer, call.invoke());
        assertEquals(0, timing.slept());
        assertEquals(0, answer.releases, "Its body still reaches the caller");
    }

    @Test
    void invokeShouldNotStartAnAttemptPastTheLimit() throws Exception {
        Call call = new Call(new StubResult(1001), new StubResult(1001), new StubResult(200));
        call.took = 16_000;

        assertEquals(1001, call.invoke().status());
        assertEquals(2, call.sends);
    }

    @Test
    void invokeShouldReturnTheLastAnswerWhenInterruptedDuringTheWait() throws Exception {
        StubResult answer = new StubResult(503);
        Call call = new Call(answer, new StubResult(200));
        timing.onSleep(() -> Thread.currentThread().interrupt());

        assertSame(answer, call.invoke());
        assertEquals(1, call.sends);
        assertTrue(Thread.interrupted(), "The interrupt is kept for the caller");
    }

    @Test
    void invokeShouldNotRetryACallInterruptedInFlight() throws Exception {
        StubResult answer = new StubResult(1001);
        Call call = new Call(answer, new StubResult(200)) {
            @Override
            protected ConsumedResult doInvoke() throws Exception {
                Thread.currentThread().interrupt();
                return super.doInvoke();
            }
        };

        assertSame(answer, call.invoke());
        assertEquals(1, call.sends);
    }

    @Test
    void invokeShouldStopRetryingWhenTheAdapterStopsDuringTheWait() throws Exception {
        Call call = new Call(new StubResult(503).retryAfter("10"), new StubResult(200));
        timing.onSleep(() -> call.stopped = true);

        assertEquals(503, call.invoke().status());
        assertEquals(1, call.sends);
        assertEquals(1, timing.sleeps.size(), "Noticed within one slice of the wait");
    }

    @Test
    void invokeShouldTraceAndMeasureEachAttempt() throws Exception {
        Call call = new Call(new StubResult(503), new StubResult(503), new StubResult(200));

        call.invoke();

        assertEquals(3, call.metrics.size());
        var attempts = spans.getFinishedSpanItems();
        assertEquals(3, attempts.size());
        assertNull(attempts.get(0).getAttributes()
                .get(TelemetryBootstrap.ATTR_HTTP_RESEND_COUNT));
        assertEquals(1L, attempts.get(1).getAttributes()
                .get(TelemetryBootstrap.ATTR_HTTP_RESEND_COUNT));
        assertEquals(2L, attempts.get(2).getAttributes()
                .get(TelemetryBootstrap.ATTR_HTTP_RESEND_COUNT));
    }

    @Test
    void invokeShouldLogOneLinePerRetryWithoutTheUrl() throws Exception {
        List<String> lines;
        try (LogCapture log = new LogCapture()) {
            new Call(new StubResult(1000), new StubResult(503), new StubResult(200)).invoke();
            // Restlet logs to the same logger from other threads, such as a client that the
            // garbage collector stops: keep only what the call logs, on this thread.
            String thread = Thread.currentThread().getName();
            lines = log.events().stream().filter(event -> thread.equals(event.getThreadName()))
                    .map(event -> event.getFormattedMessage()).toList();
        }

        assertEquals(List.of(
                "Sending the call to aria again (attempt 2 of 3) 200 ms after no answer",
                "Sending the call to aria again (attempt 3 of 3) 400 ms after status 503"), lines);
    }
}
