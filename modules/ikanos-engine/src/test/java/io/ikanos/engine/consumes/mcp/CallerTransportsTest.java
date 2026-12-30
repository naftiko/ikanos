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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
                    created.add(transport);
                    return transport;
                });
        transports.open();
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
    void useShouldStopTheLeastRecentlyUsedTransportPastTheBound() {
        for (int i = 0; i < CallerTransports.MAX_CALLERS; i++) {
            use("caller-" + i, "token-" + i, Function.identity());
        }
        use("caller-0", "token-0", Function.identity());

        use("one-more", "token-one-more", Function.identity());

        assertEquals(CallerTransports.MAX_CALLERS, transports.size());
        verify(created.get(0), never()).stop();
        verify(created.get(1)).stop();
    }

    @Test
    void aTransportDroppedDuringACallShouldBeStoppedOnceTheCallEnds() {
        use("alice", "alice-1", mine -> {
            for (int i = 0; i < CallerTransports.MAX_CALLERS; i++) {
                use("caller-" + i, "token-" + i, Function.identity());
            }
            verify(mine, never()).stop();
            return null;
        });

        verify(created.get(0)).stop();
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
