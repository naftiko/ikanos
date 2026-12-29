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
package io.ikanos.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.ByteArrayInputStream;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.URI;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.engine.consumes.oauth2.SignInException;

/** Which redirect addresses and answers a sign-in takes (#1336). */
class RedirectListenerTest {

    private static final URI ANY_PORT = URI.create("http://127.0.0.1:0/callback");

    @ParameterizedTest
    @ValueSource(strings = {"https://127.0.0.1:1/cb", "http://example.com:1/cb",
        "http://127.0.0.1/cb",
        "http://localhost.evil.com:1/cb", "http://u@127.0.0.1:1/cb", "http://127.0.0.1:1/cb?x=1",
        "http://127.0.0.1:1/cb#x", "http://0.0.0.0:1/cb", "http://127.0.0.1:99999/cb", "::"})
    void redirectShouldRefuseAnAddressThatIsNotOfThisMachine(String uri) {
        assertThrows(IllegalArgumentException.class, () -> AuthLoginCommand.redirect(uri));
    }

    @Test
    void openShouldTakeAFreePortAndSayWhichOne() throws Exception {
        try (RedirectListener listener = RedirectListener.open(ANY_PORT)) {
            assertTrue(listener.redirectUri().matches("http://127\\.0\\.0\\.1:[1-9]\\d+/callback"),
                    listener.redirectUri());
        }
    }

    @Test
    void openShouldSayWhatToDoWhenThePortIsTaken() throws Exception {
        try (RedirectListener listener = RedirectListener.open(ANY_PORT)) {
            URI taken = URI.create(listener.redirectUri());
            assertTrue(assertThrows(SignInException.class, () -> RedirectListener.open(taken))
                    .getMessage().contains("--redirect-uri"));
        }
    }

    @Test
    void openShouldRefuseLocalhostWhenItsIpv6PortIsTaken() throws Exception {
        InetAddress ipv6 = InetAddress.getByName("::1");
        Assumptions.assumeTrue(NetworkInterface.getByInetAddress(ipv6) != null, "No IPv6 here");
        try (ServerSocket other = new ServerSocket(0, 1, ipv6)) {
            URI taken = URI.create("http://localhost:" + other.getLocalPort() + "/callback");
            assertThrows(SignInException.class, () -> RedirectListener.open(taken));
        }
    }

    @Test
    void pastedAddressShouldBeReadWithoutItsFragment() throws Exception {
        try (RedirectListener listener = RedirectListener.open(ANY_PORT)) {
            listener.accept(answer -> List.of("mine").equals(answer.get("state")));
            listener.readPasted(new ByteArrayInputStream(
                    "http://127.0.0.1:1/callback?code=c&state=mine#x\n".getBytes()));
            assertEquals(List.of("c"), listener.await(Duration.ofSeconds(5)).get("code"));
        }
    }

    @Test
    void listenerShouldTakeOnlyTheFirstAnswerItExpects() throws Exception {
        try (RedirectListener listener = RedirectListener.open(ANY_PORT)) {
            assertFalse(listener.offer("state=mine&code=early"), "Nothing is expected yet");
            listener.accept(answer -> List.of("mine").equals(answer.get("state")));
            assertFalse(listener.offer("state=other&code=x"));
            assertNull(listener.await(Duration.ofMillis(10)));
            assertTrue(listener.offer("state=mine&code=a%2Bb"));
            assertFalse(listener.offer("state=mine&code=second"));
            assertEquals(List.of("a+b"), listener.await(Duration.ZERO).get("code"));
        }
    }
}
