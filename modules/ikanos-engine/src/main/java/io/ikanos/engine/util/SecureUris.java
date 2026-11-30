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

import java.net.URI;

/**
 * Whether a URI that receives a credential is safe to call: {@code https://}, or plain HTTP to the
 * loopback interface for tests and sidecars. Shared by the consumed MCP {@code endpoint} and the
 * consumed {@code oauth2} {@code tokenEndpoint} checks, so both read the host the same way.
 */
public final class SecureUris {

    private SecureUris() {
    }

    /**
     * @param uri an absolute URI
     * @return {@code true} for {@code https://} only, also for a URI an upstream chose, such as the
     *         ones authorization discovery reads: the loopback exception is for a URI the
     *         operator declared. {@code false} for a URI that does not parse.
     */
    public static boolean isHttps(String uri) {
        try {
            return "https".equalsIgnoreCase(URI.create(uri).getScheme());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * @param uri an absolute URI, after binding resolution
     * @return {@code true} for {@code https://}, or for HTTP to {@code localhost},
     *         {@code 127.0.0.1} or {@code [::1]}; {@code false} otherwise, also for a URI that
     *         does not parse. The host is read after any user information, so
     *         {@code http://localhost:pw@evil.com} is refused.
     */
    public static boolean isHttpsOrLoopback(String uri) {
        URI parsed;
        try {
            parsed = URI.create(uri);
        } catch (IllegalArgumentException e) {
            return false;
        }
        if ("https".equalsIgnoreCase(parsed.getScheme())) {
            return true;
        }
        if (!"http".equalsIgnoreCase(parsed.getScheme())) {
            return false;
        }
        String host = parsed.getHost();
        return "localhost".equalsIgnoreCase(host) || "127.0.0.1".equals(host)
                || "[::1]".equals(host);
    }
}
