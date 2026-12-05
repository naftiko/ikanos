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
package io.ikanos.engine.exposes.mcp;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.Method;
import org.restlet.data.Status;
import io.ikanos.spec.exposes.mcp.McpServerSpec;

class DnsRebindingFilterTest {

    private final AtomicLong clock = new AtomicLong();

    private DnsRebindingFilter filter() {
        return filter(new McpServerSpec("localhost", 3000, "rebinding", null));
    }

    private DnsRebindingFilter filter(McpServerSpec spec) {
        Restlet next = new Restlet() {
            @Override
            public void handle(Request request, Response response) {
                response.setStatus(Status.SUCCESS_OK);
            }
        };
        return new DnsRebindingFilter(new Context(), HostOriginPolicy.of(spec, List.of()),
                "rebinding", next, clock::get);
    }

    private static Response send(DnsRebindingFilter filter, String host) {
        Request request = new Request(Method.POST, "http://localhost:3000/");
        request.getHeaders().add("Host", host);
        Response response = new Response(request);
        filter.handle(request, response);
        return response;
    }

    @Test
    void shouldWarnShouldAllowOneWarningPerInterval() {
        DnsRebindingFilter filter = filter();
        assertTrue(filter.shouldWarn(0));
        assertFalse(filter.shouldWarn(1_000));
        assertFalse(filter.shouldWarn(DnsRebindingFilter.WARNING_INTERVAL_MILLIS - 1));
        assertTrue(filter.shouldWarn(DnsRebindingFilter.WARNING_INTERVAL_MILLIS));
    }

    @Test
    void handleShouldCountRefusalsWhoseWarningWasSuppressed() {
        DnsRebindingFilter filter = filter();
        assertEquals(Status.CLIENT_ERROR_FORBIDDEN, send(filter, "evil.example.com").getStatus());
        clock.set(1_000);
        send(filter, "evil.example.com");
        send(filter, "other.example.com");
        assertEquals(2, filter.suppressedWarnings());
    }

    @Test
    void handleShouldNotCountAnAcceptedRequest() {
        DnsRebindingFilter filter = filter();
        assertEquals(Status.SUCCESS_OK, send(filter, "localhost:3000").getStatus());
        assertEquals(0, filter.suppressedWarnings());
    }

    @Test
    void reasonShouldNameTheOriginDefaultAndItsFixesBeyondLoopback() {
        String reason = filter(new McpServerSpec("0.0.0.0", 3000, "rebinding", null))
                .reason("Origin");
        assertTrue(reason.contains("the adapter's address or one of its hosts"), reason);
        assertTrue(reason.contains("'hosts'") && reason.contains("'allowedOrigins'"), reason);
    }

    @Test
    void reasonShouldNameTheDeclaredListWhenAllowedOriginsIsDeclared() {
        McpServerSpec spec = new McpServerSpec("0.0.0.0", 3000, "rebinding", null);
        spec.setAllowedOrigins(List.of("https://claude.ai"));
        assertEquals("not in allowedOrigins", filter(spec).reason("Origin"));
    }

    @Test
    void reasonShouldNameTheHostDefaultAndItsFixesOnLoopback() {
        String reason = filter().reason("Host");
        assertTrue(reason.contains("the default on a loopback adapter"), reason);
        assertTrue(reason.contains("'hosts'") && reason.contains("'allowedHosts'"), reason);
    }

    @Test
    void reasonShouldNameTheDeclaredListWhenAllowedHostsIsDeclared() {
        McpServerSpec spec = new McpServerSpec("localhost", 3000, "rebinding", null);
        spec.setAllowedHosts(List.of("mcp.example.org"));
        assertEquals("not in allowedHosts", filter(spec).reason("Host"));
    }
}
