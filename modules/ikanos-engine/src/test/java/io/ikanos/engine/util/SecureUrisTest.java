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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * The loopback reading behind {@code allowLoopbackHttpDiscovery} (#1337): only a host that is the
 * loopback interface as written, never a name that merely starts like one.
 */
class SecureUrisTest {

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost:9000/mcp", "http://LOCALHOST/", "https://localhost",
        "http://127.0.0.1:1/", "http://127.255.255.254/x", "http://127.1.2.3",
        "http://[::1]:8080/", "http://[0:0:0:0:0:0:0:1]/"})
    void isLoopbackShouldAcceptTheLoopbackInterface(String uri) {
        assertTrue(SecureUris.isLoopback(uri), uri);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://localhost.evil.com/", "http://127.0.0.1.nip.io/",
        "http://localhost:pw@evil.com/", "http://127.0.0.1:x@evil.com/", "http://128.0.0.1/",
        "http://127.256.0.1/", "http://127.0.0/", "http://127.0.0.01.2/", "http://10.0.0.1/",
        "http://[::2]/", "http://evil.com/?localhost", "not a uri", "/relative", "mailto:a@b",
        // Restlet's Reference, which the connector dials, reads this host as evil.com
        "http://localhost\\@evil.com/",
        // Non-canonical forms a resolver may still map to the loopback interface
        "http://2130706433/", "http://0177.0.0.1/", "http://0x7f.1/", "http://127.1/",
        "http://[::ffff:127.0.0.1]/", "http://localhost./", "http://localhost%2e/"})
    void isLoopbackShouldRefuseAnyOtherHost(String uri) {
        assertFalse(SecureUris.isLoopback(uri), uri);
    }

    @ParameterizedTest
    @ValueSource(strings = {"https://idp.example.com/token", "http://localhost:9001/token",
        "http://127.0.0.2/.well-known/oauth-authorization-server", "http://[::1]/token",
        // The same loopback range as isLoopback, for a declared endpoint or token endpoint
        "http://127.0.0.2:9000/mcp", "http://[0:0:0:0:0:0:0:1]/token"})
    void isHttpsOrLoopbackShouldAcceptHttpsAndLoopbackHttp(String uri) {
        assertTrue(SecureUris.isHttpsOrLoopback(uri), uri);
    }

    @ParameterizedTest
    @ValueSource(strings = {"http://idp.example.com/token", "http://localhost.evil.com/token",
        "http://localhost:pw@evil.com/token", "http://localhost\\@evil.com/token",
        "ftp://localhost/token", "file:///etc/passwd"})
    void isHttpsOrLoopbackShouldRefusePlainHttpElsewhereAndOtherSchemes(String uri) {
        assertFalse(SecureUris.isHttpsOrLoopback(uri), uri);
    }
}
