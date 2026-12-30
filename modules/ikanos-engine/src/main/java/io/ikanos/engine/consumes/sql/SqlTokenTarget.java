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
package io.ikanos.engine.consumes.sql;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Where a cloud login sends its token: one host, over TLS that checks the server's certificate.
 *
 * <p>The token is a password for the database, so nothing in the URL or in
 * {@code connection.properties} may send it elsewhere, in clear, or to a server that was not
 * checked. The settings of the URL are read here and handed to the driver as properties, so that
 * the driver sees one set of them, the one that was checked.</p>
 *
 * @param driver the driver subprotocol
 * @param url the URL without any setting: the driver, the host, the port and the database
 * @param host the host name, in lower case
 * @param port the port
 * @param properties the driver properties, without a credential
 */
record SqlTokenTarget(String driver, String url, String host, int port,
        Map<String, String> properties) {

    private static final Map<String, Integer> DEFAULT_PORTS = Map.of("postgresql", 5432,
            "mysql", 3306, "mariadb", 3306, "sqlserver", 1433);

    /** One host by name or address: no user information, list of hosts, or named instance. */
    private static final Pattern URL = Pattern.compile("jdbc:(postgresql|mysql|mariadb|sqlserver)"
            + "://([A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+\\])(?::([0-9]{1,5}))?(/[^?;]*)?([?;].*)?",
            Pattern.DOTALL);

    /** Settings that carry another credential. */
    private static final Set<String> CREDENTIALS = Set.of("user", "username", "uid", "password",
            "pwd", "password1", "password2", "password3", "accesstoken", "authentication",
            "authenticationscheme", "integratedsecurity", "trusted_connection",
            "credentialtype", "msiclientid");

    /** Settings that replace the host of the URL, or lead to another one. */
    private static final Set<String> ROUTES = Set.of("host", "port", "dbname", "service",
            "pghost", "pgport", "pgdbname", "server", "servername", "portnumber",
            "instancename", "failoverpartner", "dnssrv", "localsocket", "pipe",
            "permitmysqlscheme");

    /** Older TLS switches, which could weaken or contradict the mode this class sets. */
    private static final Map<String, List<String>> OLDER_TLS_SWITCHES = Map.of(
            "postgresql", List.of("ssl"),
            "mysql", List.of("useSSL", "requireSSL", "verifyServerCertificate"),
            "mariadb", List.of("useSsl", "trustServerCertificate",
                    "disableSslHostnameVerification"),
            "sqlserver", List.of());

    /**
     * @param where the start of an error message
     * @param url the resolved URL, already through {@link JdbcUrl#check}
     * @param declared {@code connection.properties}, resolved
     * @param certificateAuthorityOnly whether a TLS mode that checks the certificate authority but
     *     not the host name is accepted, when it is asked for
     * @param callTimeoutSeconds the longest time a procedure may take
     * @throws IllegalArgumentException when the URL or a property is not safe for a token. The
     *     message never quotes the URL or a value.
     */
    static SqlTokenTarget of(String where, String url, Map<String, String> declared,
            boolean certificateAuthorityOnly, int callTimeoutSeconds) {
        Matcher parts = URL.matcher(url);
        if (!parts.matches()) {
            throw new IllegalArgumentException(where + " needs a connection.url of the form"
                    + " jdbc:<postgresql, mysql, mariadb or sqlserver>://<host>:<port>, with one"
                    + " host and no credentials");
        }
        String driver = parts.group(1);
        boolean sqlServer = "sqlserver".equals(driver);
        String path = parts.group(4) == null ? "" : parts.group(4);
        String settings = parts.group(5) == null ? "" : parts.group(5);
        if ((sqlServer && !path.isEmpty())
                || (!settings.isEmpty() && settings.charAt(0) != (sqlServer ? ';' : '?'))) {
            throw new IllegalArgumentException(where + " cannot read the settings of"
                    + " connection.url: they follow " + (sqlServer ? "';'" : "'?'")
                    + " for this driver");
        }
        Map<String, String> properties = new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        properties.putAll(declared);
        if (sqlServer) {
            readSemicolons(where, settings, properties);
        } else if (!settings.isEmpty()) {
            readQuery(where, settings.substring(1), properties);
        }
        for (String name : properties.keySet()) {
            String lower = name.toLowerCase(Locale.ROOT);
            if (CREDENTIALS.contains(lower)) {
                throw new IllegalArgumentException(where + " signs in with a token: remove the '"
                        + name + "' setting");
            }
            if (ROUTES.contains(lower)) {
                throw new IllegalArgumentException(where + " sends its token to the host of"
                        + " connection.url only: remove the '" + name + "' setting");
            }
        }
        for (String older : OLDER_TLS_SWITCHES.get(driver)) {
            if (properties.containsKey(older)) {
                throw new IllegalArgumentException(where + " sets TLS itself: remove the '" + older
                        + "' setting" + ("postgresql".equals(driver) ? " or use sslmode"
                                : " or use sslMode"));
            }
        }
        switch (driver) {
            case "postgresql" -> postgres(where, properties, certificateAuthorityOnly);
            case "mysql" -> {
                require(where, properties, "sslMode", certificateAuthorityOnly
                        ? List.of("VERIFY_IDENTITY", "VERIFY_CA") : List.of("VERIFY_IDENTITY"));
                // Connector/J enforces a query timeout by signing in again with the token of the
                // connection, which may have expired since. This bounds the call even so.
                properties.putIfAbsent("socketTimeout",
                        String.valueOf((callTimeoutSeconds + 5) * 1000L));
            }
            case "mariadb" -> {
                require(where, properties, "sslMode", certificateAuthorityOnly
                        ? List.of("verify-full", "verify-ca") : List.of("verify-full"));
                require(where, properties, "permitRedirect", List.of("false"));
            }
            default -> {
                require(where, properties, "encrypt", List.of("true", "strict", "mandatory"));
                require(where, properties, "trustServerCertificate", List.of("false"));
            }
        }
        requireOwnAuthority(where, driver, properties);
        String host = parts.group(2).toLowerCase(Locale.ROOT);
        int port = parts.group(3) == null ? DEFAULT_PORTS.get(driver)
                : Integer.parseInt(parts.group(3));
        return new SqlTokenTarget(driver, "jdbc:" + driver + "://" + host + ":" + port + path,
                host, port, Collections.unmodifiableMap(properties));
    }

    private static void postgres(String where, Map<String, String> properties,
            boolean certificateAuthorityOnly) {
        require(where, properties, "sslmode", certificateAuthorityOnly
                ? List.of("verify-full", "verify-ca") : List.of("verify-full"));
        // GSS encryption would be tried before TLS
        require(where, properties, "gssEncMode", List.of("disable"));
        // pgjdbc reads its settings by exact case
        canonical(properties, "sslrootcert");
        canonical(properties, "sslcert");
        canonical(properties, "sslkey");
        if (!properties.containsKey("sslrootcert") && !properties.containsKey("sslcert")
                && !properties.containsKey("sslkey")) {
            // Trust what the JVM trusts, as the other drivers do, rather than a file in the home
            // directory. pgjdbc still checks the host name.
            properties.put("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
        }
        if (!properties.containsKey("readOnlyMode")) {
            // pgjdbc ignores setReadOnly(true) in autocommit unless readOnlyMode is always
            properties.put("readOnlyMode", "always");
        }
    }

    /**
     * Keep a setting that has one of the accepted values, set the first one when it is absent, and
     * refuse any other. It is written under its exact name, which some drivers compare by case.
     */
    private static void require(String where, Map<String, String> properties, String name,
            List<String> accepted) {
        String value = properties.remove(name);
        if (value == null) {
            properties.put(name, accepted.get(0));
            return;
        }
        for (String one : accepted) {
            if (one.equalsIgnoreCase(value.trim())) {
                properties.put(name, one);
                return;
            }
        }
        throw new IllegalArgumentException(where + " sends a token to the database, which needs a"
                + " connection that checks the server: '" + name + "' must be "
                + String.join(" or ", accepted));
    }

    /**
     * A mode that does not check the host name is only as good as its certificate authority: with
     * the public ones, which the JVM trusts, any site's certificate would do.
     */
    private static void requireOwnAuthority(String where, String driver,
            Map<String, String> properties) {
        String mode = properties.get("postgresql".equals(driver) ? "sslmode" : "sslMode");
        List<String> authority = switch (driver) {
            case "postgresql" -> List.of("sslrootcert");
            case "mysql" -> List.of("trustCertificateKeyStoreUrl");
            default -> List.of("serverSslCert", "trustStore");
        };
        if (mode != null && mode.toLowerCase(Locale.ROOT).replace('_', '-').equals("verify-ca")
                && authority.stream().allMatch(
                        name -> properties.getOrDefault(name, "").isBlank())) {
            throw new IllegalArgumentException(where + " cannot check the server with " + mode
                    + " alone: name the certificate authority of the instance with "
                    + String.join(" or ", authority));
        }
    }

    private static void canonical(Map<String, String> properties, String name) {
        String value = properties.remove(name);
        if (value != null) {
            properties.put(name, value);
        }
    }

    private static void readQuery(String where, String query, Map<String, String> into) {
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            try {
                put(into, URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq),
                        StandardCharsets.UTF_8), eq < 0 ? ""
                                : URLDecoder.decode(pair.substring(eq + 1),
                                        StandardCharsets.UTF_8));
            } catch (IllegalArgumentException malformed) {
                throw new IllegalArgumentException(where
                        + " cannot read connection.url: it has a malformed % escape");
            }
        }
    }

    /** {@code ;name=value;name={value}}, where a braced value writes {@code }} as {@code }}}}. */
    private static void readSemicolons(String where, String settings, Map<String, String> into) {
        int at = 0;
        while (at < settings.length()) {
            if (settings.charAt(at) == ';') {
                at++;
                continue;
            }
            int eq = settings.indexOf('=', at);
            int end = settings.indexOf(';', at);
            if (eq < 0 || (end >= 0 && end < eq)) {
                if (settings.substring(at, end < 0 ? settings.length() : end).isBlank()) {
                    at = end < 0 ? settings.length() : end;
                    continue;
                }
                throw unreadable(where);
            }
            String name = settings.substring(at, eq);
            at = eq + 1;
            if (at < settings.length() && settings.charAt(at) == '{') {
                StringBuilder value = new StringBuilder();
                at++;
                while (true) {
                    int close = settings.indexOf('}', at);
                    if (close < 0) {
                        throw unreadable(where);
                    }
                    value.append(settings, at, close);
                    at = close + 1;
                    if (at < settings.length() && settings.charAt(at) == '}') {
                        value.append('}');
                        at++;
                        continue;
                    }
                    break;
                }
                if (at < settings.length() && settings.charAt(at) != ';') {
                    throw unreadable(where);
                }
                put(into, name, value.toString());
            } else {
                end = settings.indexOf(';', at);
                end = end < 0 ? settings.length() : end;
                put(into, name, settings.substring(at, end));
                at = end;
            }
        }
    }

    private static IllegalArgumentException unreadable(String where) {
        return new IllegalArgumentException(where + " cannot read connection.url: its settings are"
                + " not a list of ;name=value");
    }

    /** The URL wins over {@code connection.properties}, and keeps the case it writes a name in. */
    private static void put(Map<String, String> into, String name, String value) {
        String trimmed = name.trim();
        into.remove(trimmed);
        into.put(trimmed, value);
    }
}
