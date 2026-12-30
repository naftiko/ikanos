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
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

/**
 * Callers for the tests of {@code propagation: exchange} (#1631), as an exposed adapter that
 * validated their token binds them. Shared by the consumed adapters' tests through the
 * ikanos-engine test-jar.
 */
public final class LiveCallers {

    private LiveCallers() {
    }

    /** A caller of {@code https://idp.example.com} with a token valid for an hour. */
    public static LiveCaller caller(String subject, String token) {
        return new LiveCaller(token, "https://idp.example.com", subject, "agent",
                Instant.now().plusSeconds(3600));
    }

    /**
     * Calls an adapter at once for Alice with two tokens and for Bob with one, and checks that
     * each call carried a token issued for the caller token of that very call, that each caller
     * token was exchanged once, and that a call without a caller sends nothing.
     *
     * @param server the authorization server the adapter exchanges tokens at
     * @param call   makes one call, and gives back the {@code Authorization} header the API got
     */
    public static void assertEachCallCarriesItsOwnToken(ExchangeEndpoint server,
            Callable<String> call) throws Exception {
        List<LiveCaller> callers = List.of(caller("alice", "alice-1"),
                caller("alice", "alice-2"), caller("bob", "bob-1"));
        List<String> expected = new ArrayList<>();
        List<Future<String>> headers = new ArrayList<>();
        try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int i = 0; i < 10; i++) {
                for (LiveCaller caller : callers) {
                    expected.add(caller.token());
                    headers.add(pool.submit(LiveCaller.carry(caller, call)));
                }
            }
        }
        for (int i = 0; i < expected.size(); i++) {
            assertEquals(expected.get(i), server.subjectOfHeader(headers.get(i).get()));
        }
        assertEquals(callers.size(), server.requests.size());

        assertThrows(CallerTokenException.class, call::call);
        assertEquals(callers.size(), server.requests.size());
    }
}
