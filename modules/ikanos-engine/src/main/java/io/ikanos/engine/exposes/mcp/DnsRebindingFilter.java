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

import static io.ikanos.engine.util.JsonRpcResponseBuilder.buildJsonRpcError;
import java.util.function.LongSupplier;
import java.util.function.Predicate;
import java.util.logging.Level;
import org.restlet.Context;
import org.restlet.Request;
import org.restlet.Response;
import org.restlet.Restlet;
import org.restlet.data.MediaType;
import org.restlet.data.Status;
import org.restlet.routing.Filter;

/**
 * Refuses, with HTTP 403, a request whose {@code Host} or {@code Origin} header the MCP adapter's
 * {@link HostOriginPolicy} does not accept, against DNS rebinding (issue #1209).
 *
 * The filter is the outermost Restlet of the adapter's chain, in front of authentication, so a
 * refused request gets no authentication challenge, is never parsed and never runs a tool. It
 * covers every path the adapter serves, the OAuth protected resource metadata included. The body
 * is a JSON-RPC error with a {@code null} id, as the MCP SDKs answer. The warning is a
 * {@link RateLimitedWarning}, so callers cannot flood the log, and it shows the refused value only
 * once sanitized.
 *
 * <p>On the server card's path only {@code Host} is checked: the card is served to every origin
 * ({@code Access-Control-Allow-Origin: *}) so that registries and browser clients can read it,
 * and an {@code Origin} check there would refuse exactly those readers without stopping a rebound
 * request, whose {@code Host} is the attacker's name.
 */
class DnsRebindingFilter extends Filter {

    /** JSON-RPC implementation-defined server error, as the MCP SDKs use for this refusal. */
    static final int SERVER_ERROR = -32000;

    static final long WARNING_INTERVAL_MILLIS = RateLimitedWarning.INTERVAL_MILLIS;

    private static final int MAX_LOGGED_LENGTH = 100;

    private final HostOriginPolicy policy;
    private final String namespace;
    private final RateLimitedWarning warning;
    private final Predicate<String> anyOrigin;

    /**
     * @param anyOrigin the paths served to every origin (the server card's), where only
     *        {@code Host} is checked
     */
    DnsRebindingFilter(Context context, HostOriginPolicy policy, String namespace,
            Predicate<String> anyOrigin, Restlet next) {
        this(context, policy, namespace, anyOrigin, next, new RateLimitedWarning());
    }

    DnsRebindingFilter(Context context, HostOriginPolicy policy, String namespace, Restlet next,
            LongSupplier clock) {
        this(context, policy, namespace, path -> false, next, new RateLimitedWarning(clock));
    }

    private DnsRebindingFilter(Context context, HostOriginPolicy policy, String namespace,
            Predicate<String> anyOrigin, Restlet next, RateLimitedWarning warning) {
        super(context, next);
        this.policy = policy;
        this.namespace = namespace;
        this.anyOrigin = anyOrigin;
        this.warning = warning;
    }

    @Override
    protected int beforeHandle(Request request, Response response) {
        if (policy.checksHost()) {
            String[] hosts = request.getHeaders().getValuesArray("Host", true);
            String host = hosts.length == 1 ? hosts[0] : null;
            if (!policy.acceptsHost(host)) {
                return refuse(response, "Host", hosts.length > 1 ? "(several)" : host);
            }
        }
        if (anyOrigin.test(request.getResourceRef() != null
                ? request.getResourceRef().getPath() : null)) {
            return CONTINUE;
        }
        String[] origins = request.getHeaders().getValuesArray("Origin", true);
        if (origins.length > 1) {
            return refuse(response, "Origin", "(several)");
        }
        String origin = origins.length == 1 ? origins[0] : null;
        if (!policy.acceptsOrigin(origin)) {
            return refuse(response, "Origin", origin);
        }
        return CONTINUE;
    }

    private int refuse(Response response, String header, String value) {
        long dropped = warning.acquire();
        if (dropped >= 0) {
            Context.getCurrentLogger().log(Level.WARNING, "Refused MCP request with " + header
                    + " '" + sanitize(value) + "' (namespace: " + namespace + "): "
                    + reason(header) + " (DNS rebinding protection); " + dropped
                    + " more refusals since the last warning");
        }
        response.setStatus(Status.CLIENT_ERROR_FORBIDDEN);
        response.setEntity(buildJsonRpcError(null, SERVER_ERROR,
                "Forbidden: " + header + " header not allowed").toString(),
                MediaType.APPLICATION_JSON);
        return STOP;
    }

    /** Why a value of {@code header} was refused, and how to accept it. */
    String reason(String header) {
        boolean origin = "Origin".equals(header);
        if (origin ? policy.declaresOrigins() : policy.declaresHosts()) {
            return "not in allowed" + header + "s";
        }
        return origin
                ? "not an http or https origin on localhost, 127.0.0.1, [::1], the adapter's"
                        + " address or one of its hosts, the default; add the name to 'hosts'"
                        + " or declare 'allowedOrigins'"
                : "not localhost, 127.0.0.1, [::1], the adapter's address or one of its hosts,"
                        + " the default on a loopback adapter; add the name to 'hosts' or"
                        + " declare 'allowedHosts'";
    }

    /**
     * The value as it may be logged: at most {@value #MAX_LOGGED_LENGTH} characters, each outside
     * the characters of a host or an origin replaced by {@code ?}, so a caller cannot forge log
     * lines.
     */
    static String sanitize(String value) {
        if (value == null) {
            return "(none)";
        }
        String text = value.length() > MAX_LOGGED_LENGTH
                ? value.substring(0, MAX_LOGGED_LENGTH) + "..."
                : value;
        StringBuilder result = new StringBuilder(text.length());
        for (char c : text.toCharArray()) {
            boolean safe = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || ".-:/[]()*".indexOf(c) >= 0;
            result.append(safe ? c : '?');
        }
        return result.toString();
    }

    /** @see RateLimitedWarning#shouldWarn(long) */
    boolean shouldWarn(long now) {
        return warning.shouldWarn(now);
    }

    /** @return refusals whose warning was suppressed since the last one logged. */
    long suppressedWarnings() {
        return warning.suppressed();
    }
}
