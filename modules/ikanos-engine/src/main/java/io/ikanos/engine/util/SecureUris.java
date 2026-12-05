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
     * Whether {@code uri} targets the loopback interface, whatever its scheme: its host is
     * {@code localhost}, an IPv4 literal in {@code 127.0.0.0/8}, or {@code [::1]}. The host is
     * read after any user information, so {@code http://localhost:pw@evil.com} is refused, and it
     * must be the whole host: {@code localhost.evil.com} and {@code 127.0.0.1.nip.io} are not
     * loopback. No name is resolved.
     *
     * @param uri an absolute URI
     * @return {@code true} for a loopback host; {@code false} otherwise, also for a URI that does
     *         not parse or has no host
     */
    public static boolean isLoopback(String uri) {
        try {
            return isLoopbackHost(URI.create(uri).getHost());
        } catch (IllegalArgumentException | NullPointerException e) {
            return false;
        }
    }

    /**
     * Whether {@code uri} is {@code https://}, or {@code http://} to the loopback interface as
     * {@link #isLoopback(String)} reads it. For the URLs authorization discovery reads when the
     * adapter opted into loopback HTTP discovery (#1337).
     *
     * @param uri an absolute URI
     * @return {@code true} for {@code https://} or loopback {@code http://}; {@code false}
     *         otherwise, also for a URI that does not parse
     */
    public static boolean isHttpsOrLoopbackHttp(String uri) {
        URI parsed;
        try {
            parsed = URI.create(uri);
        } catch (IllegalArgumentException | NullPointerException e) {
            return false;
        }
        if ("https".equalsIgnoreCase(parsed.getScheme())) {
            return true;
        }
        return "http".equalsIgnoreCase(parsed.getScheme()) && isLoopbackHost(parsed.getHost());
    }

    static boolean isLoopbackHost(String host) {
        if (host == null) {
            return false;
        }
        if ("localhost".equalsIgnoreCase(host) || "[::1]".equals(host)
                || "[0:0:0:0:0:0:0:1]".equals(host)) {
            return true;
        }
        String[] octets = host.split("\\.", -1);
        if (octets.length != 4 || !"127".equals(octets[0])) {
            return false;
        }
        for (String octet : octets) {
            if (octet.isEmpty() || octet.length() > 3 || !octet.chars().allMatch(c -> c >= '0'
                    && c <= '9') || Integer.parseInt(octet) > 255) {
                return false;
            }
        }
        return true;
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
