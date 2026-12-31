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
package io.ikanos.engine.consumes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Restlet;
import io.ikanos.engine.consumes.oauth2.CallerTokenException;
import io.ikanos.engine.consumes.oauth2.LiveCaller;
import io.ikanos.engine.consumes.oauth2.LiveCallers;
import io.ikanos.engine.consumes.oauth2.OAuth2TokenManager;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;

/** Which transport the call of a caller runs on, and how long one is kept (#1631). */
class CallerTransportsTest {

    private final List<RestletUpstreamTransport> created = new ArrayList<>();
    /** Counted down when the transport of the same rank is stopped, on whatever thread. */
    private final List<CountDownLatch> stopped = new ArrayList<>();
    private CallerTransports transports;

    @BeforeEach
    void open() {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setPropagation("exchange");
        spec.setTokenEndpoint("https://idp.example.com/token");
        spec.setClientId("gateway");
        spec.setClientSecret("gateway-secret");
        transports = new CallerTransports(
                new OAuth2TokenManager("tools", spec, Map.of(), null, mock(Restlet.class)), () -> {
                    RestletUpstreamTransport transport = mock(RestletUpstreamTransport.class);
                    CountDownLatch stop = new CountDownLatch(1);
                    doAnswer(call -> {
                        stop.countDown();
                        return null;
                    }).when(transport).stop();
                    created.add(transport);
                    stopped.add(stop);
                    return transport;
                });
        transports.open();
    }

    /**
     * Waits for a stop on another thread. Mockito's timeout() would hold the monitor of the
     * synchronized stop() it waits for.
     */
    private void assertStopped(int rank) throws InterruptedException {
        assertTrue(stopped.get(rank).await(10, TimeUnit.SECONDS), "transport " + rank);
    }

    private <T> T use(String subject, String token, Function<RestletUpstreamTransport, T> work) {
        return LiveCaller.runAs(LiveCallers.caller(subject, token), () -> transports.use(work));
    }

    @Test
    void useShouldKeepOneTransportPerCallerToken() {
        RestletUpstreamTransport first = use("alice", "alice-1", Function.identity());

        assertSame(first, use("alice", "alice-1", Function.identity()));
        assertNotSame(first, use("alice", "alice-2", Function.identity()));
        assertNotSame(first, use("bob", "bob-1", Function.identity()));
        assertEquals(3, transports.size());
    }

    @Test
    void useShouldFailWithoutACaller() {
        assertThrows(CallerTokenException.class, () -> transports.use(Function.identity()));

        assertEquals(List.of(), created);
    }

    @Test
    void useShouldStopTheLeastRecentlyUsedTransportPastTheBound() throws Exception {
        for (int i = 0; i < CallerTransports.MAX_CALLERS; i++) {
            use("caller-" + i, "token-" + i, Function.identity());
        }
        use("caller-0", "token-0", Function.identity());

        use("one-more", "token-one-more", Function.identity());

        assertEquals(CallerTransports.MAX_CALLERS, transports.size());
        verify(created.get(0), never()).stop();
        assertStopped(1);
    }

    @Test
    void aTransportDroppedDuringACallShouldBeStoppedOnceTheCallEnds() throws Exception {
        use("alice", "alice-1", mine -> {
            for (int i = 0; i < CallerTransports.MAX_CALLERS; i++) {
                use("caller-" + i, "token-" + i, Function.identity());
            }
            verify(mine, never()).stop();
            return null;
        });

        assertStopped(0);
    }

    @Test
    void useShouldNotWaitForTheStopOfTheTransportOfAnotherCaller() throws Exception {
        use("slow", "token-slow", Function.identity());
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch ended = new CountDownLatch(1);
        doAnswer(stop -> {
            stopped.get(0).countDown();
            release.await(30, TimeUnit.SECONDS);
            ended.countDown();
            return null;
        }).when(created.get(0)).stop();

        for (int i = 0; i < CallerTransports.MAX_CALLERS; i++) {
            use("caller-" + i, "token-" + i, Function.identity());
        }

        assertStopped(0);
        assertEquals(1, ended.getCount(), "the calls came back while the stop still waits");
        release.countDown();
    }

    @Test
    void aTransportThatFailsToStopShouldNotKeepAnotherFromBeingStopped() {
        use("alice", "alice-1", Function.identity());
        use("bob", "bob-1", Function.identity());
        created.forEach(one -> doThrow(new IllegalStateException("broken")).when(one).stop());

        transports.stop();

        verify(created.get(0)).stop();
        verify(created.get(1)).stop();
    }

    @Test
    void stopShouldStopEveryTransportAndRefuseCalls() {
        use("alice", "alice-1", Function.identity());

        transports.stop();

        verify(created.get(0)).stop();
        assertThrows(McpClientException.class,
                () -> use("alice", "alice-1", Function.identity()));
    }
}
