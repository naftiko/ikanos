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
import java.util.LinkedHashMap;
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

    /** One host by name or address: no user information, list of hosts, or named instance. */
    private static final Pattern URL = Pattern.compile("jdbc:(postgresql|mysql|mariadb|sqlserver)"
            + "://([A-Za-z0-9._-]+|\\[[0-9A-Fa-f:.]+\\])(?::([0-9]{1,5}))?(/[^?;]*)?([?;].*)?",
            Pattern.DOTALL);

    /** Settings that carry another credential, refused first so that no error quotes a part. */
    private static final Set<String> CREDENTIALS = Set.of("user", "username", "uid", "password",
            "pwd", "password1", "password2", "password3", "accesstoken");

    /**
     * @param where the start of an error message
     * @param connectionUrl the resolved URL, already through {@link JdbcUrl#check}
     * @param declared {@code connection.properties}, resolved
     * @param certificateAuthorityOnly whether a TLS mode that checks the certificate authority but
     *     not the host name is accepted, when it is asked for
     * @param callTimeoutSeconds the longest time a procedure may take
     * @throws IllegalArgumentException when the URL or a property is not safe for a token. The
     *     message never quotes the URL or a value.
     */
    static SqlTokenTarget of(String where, String connectionUrl,
            Map<String, String> declared, boolean certificateAuthorityOnly,
            int callTimeoutSeconds) {
        Matcher parts = URL.matcher(connectionUrl);
        if (!parts.matches()) {
            throw new IllegalArgumentException(where + " needs a connection.url of the form"
                    + " jdbc:<postgresql, mysql, mariadb or sqlserver>://<host>:<port>, with one"
                    + " host and no credentials");
        }
        SqlTokenDriver driver = SqlTokenDriver.of(parts.group(1));
        boolean sqlServer = driver == SqlTokenDriver.SQLSERVER;
        String path = parts.group(4) == null ? "" : parts.group(4);
        String settings = parts.group(5) == null ? "" : parts.group(5);
        if ((sqlServer && !path.isEmpty())
                || (!settings.isEmpty() && settings.charAt(0) != (sqlServer ? ';' : '?'))) {
            throw new IllegalArgumentException(where + " cannot read the settings of"
                    + " connection.url: they follow " + (sqlServer ? "';'" : "'?'")
                    + " for this driver");
        }
        // By exact name: the driver decides which names are the same one
        Map<String, String> url = new LinkedHashMap<>();
        if (sqlServer) {
            readSemicolons(where, settings, url);
        } else if (!settings.isEmpty()) {
            readQuery(where, settings.substring(1), url);
        }
        for (String name : declared.keySet()) {
            if (CREDENTIALS.contains(name.toLowerCase(Locale.ROOT))) {
                throw new IllegalArgumentException(where + " signs in with a token: remove the '"
                        + name + "' setting");
            }
        }
        // The names in the URL are not quoted: see SqlTokenDriver.acceptFromUrl
        if (url.keySet().stream().anyMatch(
                name -> CREDENTIALS.contains(name.toLowerCase(Locale.ROOT)))) {
            throw new IllegalArgumentException(where + " signs in with a token: remove the user,"
                    + " password or token from the settings of connection.url");
        }
        Map<String, String> properties = new TreeMap<>();
        // The URL wins over connection.properties
        declared.forEach((name, value) -> properties.put(driver.accept(where, name), value));
        url.forEach((name, value) -> properties.put(driver.acceptFromUrl(where, name), value));
        SqlTokenFiles.requireLocal(where, driver, properties);
        switch (driver) {
            case POSTGRESQL -> postgres(where, properties, certificateAuthorityOnly);
            case MYSQL -> {
                require(where, properties, "sslMode", certificateAuthorityOnly
                        ? List.of("VERIFY_IDENTITY", "VERIFY_CA") : List.of("VERIFY_IDENTITY"));
                boundReads(properties, callTimeoutSeconds);
            }
            case MARIADB -> {
                require(where, properties, "sslMode", certificateAuthorityOnly
                        ? List.of("verify-full", "verify-ca") : List.of("verify-full"));
                properties.put("permitRedirect", "false");
                boundReads(properties, callTimeoutSeconds);
            }
            case SQLSERVER -> {
                require(where, properties, "encrypt", List.of("true", "strict", "mandatory"));
                require(where, properties, "trustServerCertificate", List.of("false"));
            }
        }
        requireOwnAuthority(where, driver, properties);
        String host = parts.group(2).toLowerCase(Locale.ROOT);
        int port = parts.group(3) == null ? driver.defaultPort()
                : Integer.parseInt(parts.group(3));
        return new SqlTokenTarget(driver.subprotocol(), "jdbc:" + driver.subprotocol() + "://"
                + host + ":" + port + path, host, port, Collections.unmodifiableMap(properties));
    }

    /**
     * The MySQL and MariaDB drivers end a query that takes too long by signing in again, with the
     * token of the connection, which may have expired since. This bounds the call even so.
     */
    private static void boundReads(Map<String, String> properties, int callTimeoutSeconds) {
        properties.putIfAbsent("socketTimeout", String.valueOf((callTimeoutSeconds + 5) * 1000L));
    }

    private static void postgres(String where, Map<String, String> properties,
            boolean certificateAuthorityOnly) {
        require(where, properties, "sslmode", certificateAuthorityOnly
                ? List.of("verify-full", "verify-ca") : List.of("verify-full"));
        // GSS encryption would be tried before TLS
        properties.put("gssEncMode", "disable");
        if (!properties.containsKey("sslrootcert") && !properties.containsKey("sslcert")
                && !properties.containsKey("sslkey")) {
            // Trust what the JVM trusts, as the other drivers do, rather than a file in the home
            // directory. pgjdbc still checks the host name.
            properties.put("sslfactory", "org.postgresql.ssl.DefaultJavaSSLFactory");
        }
        // pgjdbc ignores setReadOnly(true) in autocommit unless readOnlyMode is always
        properties.putIfAbsent("readOnlyMode", "always");
    }

    /**
     * Keep a setting that has one of the accepted values, set the first one when it is absent, and
     * refuse any other.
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
     * the public ones, which the JVM trusts, any site's certificate would do. Whether the one named
     * signs for a single instance cannot be told from here: the documentation says it must.
     */
    private static void requireOwnAuthority(String where, SqlTokenDriver driver,
            Map<String, String> properties) {
        String mode = properties.get(driver == SqlTokenDriver.POSTGRESQL ? "sslmode" : "sslMode");
        List<String> authority = switch (driver) {
            case POSTGRESQL -> List.of("sslrootcert");
            case MYSQL -> List.of("trustCertificateKeyStoreUrl");
            default -> List.of("serverSslCert", "trustStore");
        };
        if (mode != null && mode.toLowerCase(Locale.ROOT).replace('_', '-').equals("verify-ca")
                && authority.stream().noneMatch(properties::containsKey)) {
            throw new IllegalArgumentException(where + " cannot check the server with " + mode
                    + " alone: name the certificate authority of the instance with "
                    + String.join(" or ", authority));
        }
    }

    private static void readQuery(String where, String query, Map<String, String> into) {
        for (String pair : query.split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            try {
                into.put(URLDecoder.decode(eq < 0 ? pair : pair.substring(0, eq),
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
            at = afterSpaces(settings, eq + 1);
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
                at = afterSpaces(settings, at);
                if (at < settings.length() && settings.charAt(at) != ';') {
                    throw unreadable(where);
                }
                into.put(name.trim(), value.toString());
            } else {
                end = settings.indexOf(';', at);
                end = end < 0 ? settings.length() : end;
                into.put(name.trim(), settings.substring(at, end).trim());
                at = end;
            }
        }
    }

    private static IllegalArgumentException unreadable(String where) {
        return new IllegalArgumentException(where + " cannot read connection.url: its settings are"
                + " not a list of ;name=value");
    }

    private static int afterSpaces(String text, int from) {
        int at = from;
        while (at < text.length() && text.charAt(at) <= ' ') {
            at++;
        }
        return at;
    }
}
