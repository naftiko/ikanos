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

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.restlet.Response;
import org.restlet.data.ChallengeRequest;
import org.restlet.data.Header;
import org.restlet.data.Status;

/**
 * Reads the parameters of the {@code Bearer} challenge an upstream answered with
 * ({@code WWW-Authenticate}, RFC 6750 §3): {@code error}, {@code scope}, and the
 * {@code resource_metadata} of RFC 9728 (#1220). The values come from the upstream, so
 * {@link #scopes} keeps only well-formed scope tokens.
 */
public final class BearerChallenge {

    /**
     * One auth-param. The quoted value uses possessive quantifiers: {@code java.util.regex}
     * recurses once per character in a greedy group of alternatives, so a quoted value of a few
     * thousand characters, which an upstream can send within the connector's header limit, would
     * overflow the stack with a {@code StackOverflowError}.
     */
    private static final Pattern PARAMETER = Pattern.compile(
            "([A-Za-z_][A-Za-z0-9_-]*)\\s*=\\s*(?:\"((?:[^\"\\\\]++|\\\\.)*+)\"|([^\\s,\"]+))");

    /** A scope token of RFC 6749 §3.3, bounded. */
    private static final Pattern SCOPE_TOKEN = Pattern.compile("[\\x21\\x23-\\x5B\\x5D-\\x7E]{1,128}");

    /** The most scopes kept from one challenge. */
    static final int MAX_SCOPES = 32;

    private BearerChallenge() {
    }

    /**
     * @param response an upstream's answer
     * @return the parameters of its first {@code Bearer} challenge, keyed by lower-case name;
     *         empty when it has none
     */
    public static Map<String, String> parameters(Response response) {
        if (response == null) {
            return Map.of();
        }
        for (Header header : response.getHeaders()) {
            if ("WWW-Authenticate".equalsIgnoreCase(header.getName())
                    && header.getValue() != null) {
                String value = header.getValue().trim();
                if (value.regionMatches(true, 0, "Bearer", 0, 6)) {
                    return parse(value.substring(6));
                }
            }
        }
        // A connector that parsed the header keeps the parameters as the raw value
        for (ChallengeRequest challenge : response.getChallengeRequests()) {
            if (challenge.getScheme() != null
                    && "Bearer".equalsIgnoreCase(challenge.getScheme().getTechnicalName())
                    && challenge.getRawValue() != null) {
                return parse(challenge.getRawValue());
            }
        }
        return Map.of();
    }

    /** Parses the auth-params that follow the scheme. Package-private for tests. */
    static Map<String, String> parse(String parameters) {
        Map<String, String> parsed = new LinkedHashMap<>();
        Matcher matcher = PARAMETER.matcher(parameters);
        while (matcher.find()) {
            String value = matcher.group(2) != null
                    ? matcher.group(2).replaceAll("\\\\(.)", "$1") : matcher.group(3);
            parsed.putIfAbsent(matcher.group(1).toLowerCase(Locale.ROOT), value);
        }
        return parsed;
    }

    /**
     * @param scope a space-separated {@code scope} value, may be {@code null}
     * @return its well-formed scope tokens, at most {@value #MAX_SCOPES}; never {@code null}
     */
    public static List<String> scopes(String scope) {
        return scopes(scope, MAX_SCOPES);
    }

    /** {@link #scopes(String)}, keeping at most {@code max}. */
    static List<String> scopes(String scope, int max) {
        List<String> scopes = new ArrayList<>();
        if (scope == null) {
            return scopes;
        }
        for (String token : scope.trim().split("\\s+")) {
            if (scopes.size() < max && isScope(token)
                    && !scopes.contains(token)) {
                scopes.add(token);
            }
        }
        return scopes;
    }

    /** Whether {@code text} is a scope token (RFC 6749 §3.3), of at most 128 characters. */
    public static boolean isScope(String text) {
        return SCOPE_TOKEN.matcher(text).matches();
    }

    /** Whether {@code response} refuses the token for want of a scope (RFC 6750 §3.1). */
    public static boolean isInsufficientScope(Response response) {
        return Status.CLIENT_ERROR_FORBIDDEN.equals(response.getStatus())
                && "insufficient_scope".equals(parameters(response).get("error"));
    }
}
