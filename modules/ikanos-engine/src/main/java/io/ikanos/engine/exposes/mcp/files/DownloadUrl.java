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
package io.ikanos.engine.exposes.mcp.files;

import tools.jackson.databind.JsonNode;

/**
 * The URL a {@code download} says its mapped JSON output carries, read the one way for every
 * adapter that hands it to a client: the MCP adapter as a {@code credentials: omit} target, the
 * REST adapter as the {@code Location} of a redirect. The origin allowlist is checked whatever the
 * scheme, since the mapped output would hand the URL over all the same; whether the URL is
 * {@code https} is a separate question ({@link #https()}) that only a client-facing target asks.
 *
 * @param url the URL, or {@code null} when the property is missing, not a string or blank
 * @param refused whether the adapter's {@code files.allowedOrigins} excludes the URL
 */
public record DownloadUrl(String url, boolean refused) {

    /**
     * Reads the URL of {@code property} in {@code output}.
     *
     * @param allowed the adapter's allowlist, or {@code null} when it declares none
     */
    public static DownloadUrl of(JsonNode output, String property, OriginAllowlist allowed) {
        JsonNode value = property != null ? output.get(property) : null;
        String url = value != null && value.isString() && !value.asString().isBlank()
                ? value.asString() : null;
        return new DownloadUrl(url, url != null && allowed != null && !allowed.allows(url));
    }

    /** Whether the URL is an absolute {@code https} URL with a host and no user info. */
    public boolean https() {
        return url != null && McpFileDownloads.isHttps(url);
    }
}
