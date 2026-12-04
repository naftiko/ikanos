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

import java.net.InetAddress;
import java.net.URI;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;
import io.ikanos.spec.exposes.mcp.McpServerSpec;

/**
 * The {@code Host} and {@code Origin} values an HTTP MCP adapter accepts, against DNS rebinding
 * (issue #1209). A page on another site whose name resolves to a loopback or private address can
 * otherwise reach the adapter from the victim's browser: its requests carry the page's name in
 * {@code Host} and its origin in {@code Origin}, which this policy refuses.
 *
 * <ul>
 * <li>Every adapter accepts by default only the {@code http} and {@code https} origins on
 * {@code localhost}, {@code 127.0.0.1}, {@code [::1]}, its own address and its {@code hosts}, on
 * any port: the MCP transport spec asks servers to validate {@code Origin} on every incoming
 * connection, whatever the bind address.</li>
 * <li>An adapter bound to loopback ({@code localhost}, 127.0.0.0/8, {@code ::1}) also accepts by
 * default only the {@code Host} values on those names, on any port, as the MCP transport
 * security guidance asks. An adapter bound to any other address accepts any {@code Host} unless
 * {@code allowedHosts} is declared: behind a gateway or in a container its public name is not
 * known.</li>
 * <li>{@code allowedHosts} and {@code allowedOrigins} each replace their default.</li>
 * </ul>
 *
 * A request without {@code Origin}, as sent by non-browser clients, is never refused for it. The
 * adapter serves no CORS, so a browser page on another origin could not use it anyway.
 */
final class HostOriginPolicy {

    /** Accepts any value of a header. */
    static final String ANY = "*";

    private static final List<String> LOOPBACK_NAMES = List.of("localhost", "127.0.0.1", "[::1]");

    private static final Pattern NAME =
            Pattern.compile("(\\*\\.)?[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?)*");
    private static final Pattern IPV6_LITERAL = Pattern.compile("\\[[0-9a-f:.]+\\]");
    private static final Pattern PORT = Pattern.compile("[0-9]{1,5}");
    private static final Pattern IPV4_LITERAL = Pattern.compile("[0-9]{1,3}(\\.[0-9]{1,3}){3}");

    /** The port of a request {@code Host} that carries none. */
    static final int NO_PORT = -2;

    /**
     * A host name, wildcard or bracketed IPv6 literal, and its port: -1 in an entry for any port,
     * {@link #NO_PORT} in a request {@code Host} without one.
     */
    record HostEntry(String host, int port) {

        /**
         * A request {@code Host} without a port matches an entry on port 80 or 443: a browser
         * omits the port only for its scheme's default, and behind a TLS proxy the connector
         * cannot tell which scheme the client used.
         */
        boolean matches(HostEntry actual) {
            if (!hostMatches(host, actual.host())) {
                return false;
            }
            if (port < 0) {
                return true;
            }
            if (actual.port() == NO_PORT) {
                return port == 80 || port == 443;
            }
            return port == actual.port();
        }
    }

    /** An origin: lower-case scheme and host, and the port, the scheme's default when omitted. */
    record Origin(String scheme, String host, int port) {
    }

    /** {@code null} accepts any Host. */
    private final List<HostEntry> hosts;
    /** The declared origins, or empty when the default applies: then {@link #originHosts}. */
    private final List<Origin> origins;
    /** For the loopback default only: the hosts whose http and https origins are accepted. */
    private final List<HostEntry> originHosts;
    /** Whether {@code allowedHosts} is declared, rather than the loopback default applied. */
    private final boolean hostsDeclared;

    private HostOriginPolicy(List<HostEntry> hosts, boolean hostsDeclared, List<Origin> origins,
            List<HostEntry> originHosts) {
        this.hosts = hosts;
        this.hostsDeclared = hostsDeclared;
        this.origins = origins;
        this.originHosts = originHosts;
    }

    /**
     * @param spec the adapter
     * @param resolvedHosts the adapter's {@code hosts}, resolved and lower-cased, empty for none
     * @return the policy
     * @throws IllegalArgumentException for an entry that is not a host or an origin
     */
    static HostOriginPolicy of(McpServerSpec spec, List<String> resolvedHosts) {
        String address = spec.getAddress() != null ? spec.getAddress() : "localhost";
        List<String> allowedHosts = spec.getAllowedHosts();
        List<String> allowedOrigins = spec.getAllowedOrigins();
        boolean loopback = isLoopback(address);

        Set<String> names = new LinkedHashSet<>(LOOPBACK_NAMES);
        names.add(hostOfAddress(address));
        names.addAll(resolvedHosts);
        List<HostEntry> defaults = new ArrayList<>();
        for (String name : names) {
            defaults.add(new HostEntry(name, -1));
        }

        List<HostEntry> hosts = null;
        if (allowedHosts != null) {
            hosts = parseHostEntries(allowedHosts, spec);
        } else if (loopback) {
            hosts = defaults;
        }
        List<Origin> origins;
        List<HostEntry> originHosts = null;
        if (allowedOrigins != null) {
            origins = parseOriginEntries(allowedOrigins, spec);
        } else {
            origins = List.of();
            originHosts = defaults;
        }
        return new HostOriginPolicy(hosts == null ? null : List.copyOf(hosts),
                allowedHosts != null, origins, originHosts == null ? null : List.copyOf(originHosts));
    }

    /**
     * @param value the request's single {@code Host} value, or {@code null} when it has none or
     *        several
     * @return whether the adapter accepts it
     */
    boolean acceptsHost(String value) {
        if (hosts == null || hosts.stream().anyMatch(entry -> ANY.equals(entry.host()))) {
            return true;
        }
        HostEntry actual = value != null ? parseHost(value, NO_PORT) : null;
        return actual != null && hosts.stream().anyMatch(entry -> entry.matches(actual));
    }

    /**
     * @param value the request's {@code Origin} value; {@code null} when it has none, which is
     *        always accepted
     * @return whether the adapter accepts it
     */
    boolean acceptsOrigin(String value) {
        if (value == null
                || origins.stream().anyMatch(origin -> ANY.equals(origin.scheme()))) {
            return true;
        }
        Origin actual = parseOrigin(value);
        if (actual == null) {
            return false;
        }
        if (originHosts != null) {
            HostEntry host = new HostEntry(actual.host(), actual.port());
            return ("http".equals(actual.scheme()) || "https".equals(actual.scheme()))
                    && originHosts.stream().anyMatch(entry -> entry.matches(host));
        }
        return origins.contains(actual);
    }

    /** @return whether {@code allowedHosts} replaces the default */
    boolean declaresHosts() {
        return hostsDeclared;
    }

    /** @return whether {@code allowedOrigins} replaces the default */
    boolean declaresOrigins() {
        return originHosts == null;
    }

    /** @return whether this policy checks {@code Host} */
    boolean checksHost() {
        return hosts != null;
    }

    /**
     * An omitted address defaults to localhost. Other values count as loopback only when they are
     * {@code localhost}, an IPv4 literal in 127.0.0.0/8 or the IPv6 literal {@code ::1} (in any
     * spelling, IPv4-mapped 127.x.x.x included); a host name such as {@code 127.example.com} or
     * a name that resolves to loopback does not, so nothing is looked up. The Polychro rule
     * {@code ikanos-mcp-dns-rebinding-public-address} reads addresses the same way.
     */
    static boolean isLoopback(String address) {
        if (address == null) {
            return true;
        }
        String value = stripBrackets(address.trim().toLowerCase(Locale.ROOT));
        if ("localhost".equals(value)) {
            return true;
        }
        InetAddress literal = literal(value);
        return literal != null && literal.isLoopbackAddress();
    }

    /** The bind address as a Host value: an IPv6 literal in brackets, in its canonical form. */
    static String hostOfAddress(String address) {
        String value = address.trim().toLowerCase(Locale.ROOT);
        if (value.contains(":")) {
            return canonicalIpv6("[" + stripBrackets(value) + "]");
        }
        return value;
    }

    /**
     * Parses a {@code Host} value or entry: {@code name}, {@code *.domain}, an IPv4 literal or a
     * bracketed IPv6 literal, then an optional {@code :port}.
     *
     * @param missingPort the port of a value without one
     * @return the entry, or {@code null} when the value is malformed
     */
    static HostEntry parseHost(String value, int missingPort) {
        String text = value.trim().toLowerCase(Locale.ROOT);
        String host;
        String port = null;
        if (text.startsWith("[")) {
            int end = text.indexOf(']');
            if (end < 0) {
                return null;
            }
            host = text.substring(0, end + 1);
            String rest = text.substring(end + 1);
            if (!rest.isEmpty()) {
                if (!rest.startsWith(":")) {
                    return null;
                }
                port = rest.substring(1);
            }
            if (!IPV6_LITERAL.matcher(host).matches()) {
                return null;
            }
            host = canonicalIpv6(host);
            if (host == null) {
                return null;
            }
        } else {
            int colon = text.indexOf(':');
            if (colon >= 0) {
                port = text.substring(colon + 1);
                text = text.substring(0, colon);
            }
            if (!NAME.matcher(text).matches()) {
                return null;
            }
            host = text;
        }
        if (port == null) {
            return new HostEntry(host, missingPort);
        }
        if (!PORT.matcher(port).matches() || Integer.parseInt(port) > 65_535) {
            return null;
        }
        return new HostEntry(host, Integer.parseInt(port));
    }

    /**
     * Parses an {@code Origin} value: {@code scheme://host[:port]}, without a path, query or user
     * information.
     *
     * @return the origin, or {@code null} when the value is malformed or {@code null} (an opaque
     *         origin)
     */
    static Origin parseOrigin(String value) {
        URI uri;
        try {
            uri = new URI(value.trim());
        } catch (URISyntaxException e) {
            return null;
        }
        if (uri.getScheme() == null || uri.getRawAuthority() == null
                || uri.getRawUserInfo() != null || uri.getRawQuery() != null
                || uri.getRawFragment() != null
                || (uri.getRawPath() != null && !uri.getRawPath().isEmpty())) {
            return null;
        }
        String scheme = uri.getScheme().toLowerCase(Locale.ROOT);
        String authority = uri.getRawAuthority();
        HostEntry host = parseHost(authority, defaultPort(scheme));
        if (host == null || host.host().startsWith("*.")) {
            return null;
        }
        return new Origin(scheme, host.host(), host.port());
    }

    private static List<HostEntry> parseHostEntries(List<String> entries, McpServerSpec spec) {
        List<HostEntry> result = new ArrayList<>();
        for (String entry : entries) {
            if (entry != null && ANY.equals(entry.trim())) {
                result.add(new HostEntry(ANY, -1));
                continue;
            }
            HostEntry parsed = entry != null ? parseHost(entry, -1) : null;
            if (parsed == null) {
                throw new IllegalArgumentException("Invalid 'allowedHosts' entry '" + entry
                        + "' on MCP adapter '" + spec.getNamespace() + "'. Use a host name or IP"
                        + " address, IPv6 in brackets, optionally with ':port', a '*.domain'"
                        + " wildcard, or '*'.");
            }
            result.add(parsed);
        }
        return result;
    }

    private static List<Origin> parseOriginEntries(List<String> entries, McpServerSpec spec) {
        List<Origin> result = new ArrayList<>();
        for (String entry : entries) {
            if (entry != null && ANY.equals(entry.trim())) {
                result.add(new Origin(ANY, ANY, -1));
                continue;
            }
            Origin parsed = entry != null ? parseOrigin(entry) : null;
            if (parsed == null) {
                throw new IllegalArgumentException("Invalid 'allowedOrigins' entry '" + entry
                        + "' on MCP adapter '" + spec.getNamespace() + "'. Use"
                        + " 'scheme://host[:port]' without a path, such as"
                        + " 'https://claude.ai', or '*'.");
            }
            result.add(parsed);
        }
        return result;
    }

    /** Exact match, or one label under a {@code *.domain} wildcard. */
    static boolean hostMatches(String pattern, String host) {
        if (pattern.startsWith("*.")) {
            String suffix = pattern.substring(1);
            if (!host.endsWith(suffix)) {
                return false;
            }
            String label = host.substring(0, host.length() - suffix.length());
            return !label.isEmpty() && label.indexOf('.') < 0 && !label.startsWith("[");
        }
        return pattern.equals(host);
    }

    /** The port of a URL without one: 80 for http and ws, 443 for https and wss, else -1. */
    static int defaultPort(String scheme) {
        return switch (scheme) {
            case "http", "ws" -> 80;
            case "https", "wss" -> 443;
            default -> -1;
        };
    }

    private static String stripBrackets(String value) {
        return value.startsWith("[") && value.endsWith("]")
                ? value.substring(1, value.length() - 1)
                : value;
    }

    /** {@code [::1]} for every spelling of an IPv6 literal, or {@code null} when not one. */
    private static String canonicalIpv6(String bracketed) {
        InetAddress address = literal(stripBrackets(bracketed));
        if (address == null) {
            return null;
        }
        if (address instanceof java.net.Inet4Address) {
            // An IPv4-mapped literal, such as [::ffff:127.0.0.1], reads as its IPv4 address.
            return "[::ffff:" + address.getHostAddress() + "]";
        }
        String full = address.getHostAddress();
        int zone = full.indexOf('%');
        return "[" + compress(zone >= 0 ? full.substring(0, zone) : full) + "]";
    }

    /** Parses an IP literal without any name lookup, or returns {@code null}. */
    private static InetAddress literal(String value) {
        boolean ipv4 = IPV4_LITERAL.matcher(value).matches();
        boolean ipv6 = value.indexOf(':') >= 0 && value.matches("[0-9a-f:.]+");
        if (!ipv4 && !ipv6) {
            return null;
        }
        try {
            // ofLiteral never resolves: getByName would look up an invalid literal such as
            // 999.1.1.1 as a name, from a header, before authentication.
            return InetAddress.ofLiteral(value);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /** Compresses the longest run of zero groups of a full IPv6 address, as RFC 5952 does. */
    private static String compress(String full) {
        String[] groups = full.split(":");
        int bestStart = -1;
        int bestLength = 0;
        for (int i = 0; i < groups.length;) {
            if (Integer.parseInt(groups[i], 16) != 0) {
                i++;
                continue;
            }
            int start = i;
            while (i < groups.length && Integer.parseInt(groups[i], 16) == 0) {
                i++;
            }
            if (i - start > bestLength && i - start > 1) {
                bestStart = start;
                bestLength = i - start;
            }
        }
        StringBuilder result = new StringBuilder();
        for (int i = 0; i < groups.length; i++) {
            if (i == bestStart) {
                result.append(i == 0 ? "::" : ":");
                i += bestLength - 1;
                continue;
            }
            result.append(Integer.toHexString(Integer.parseInt(groups[i], 16)));
            if (i < groups.length - 1) {
                result.append(':');
            }
        }
        return result.toString();
    }
}
