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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A resolved JDBC URL: the hardening checks, and the parts that name the database in telemetry.
 *
 * <p>JDBC URLs have no common grammar beyond {@code jdbc:<subprotocol>:}. The parts are read on a
 * best-effort basis for the common shapes ({@code jdbc:postgresql://host:5432/db?…},
 * {@code jdbc:sqlserver://host:1433;databaseName=db}, {@code jdbc:oracle:thin:@//host:1521/svc},
 * {@code jdbc:sqlite:/path/file.db}). Credentials and driver properties are never part of
 * them.</p>
 */
final class JdbcUrl {

    /**
     * Driver properties that load classes, read local files, deserialize objects or run scripts
     * (PostgreSQL, MySQL Connector/J, MariaDB, SQL Server, H2, SQLite). The URL comes from the operator, so
     * refusing them is defense in depth, in the URL and in {@code connection.properties} alike.
     * Compared case-insensitively.
     */
    static final Set<String> DENIED_PROPERTIES = Set.of(
            // PostgreSQL
            "socketfactory", "socketfactoryarg", "sslfactory", "sslfactoryarg",
            "sslhostnameverifier", "sslpasswordcallback", "authenticationpluginclassname",
            "loggerfile",
            // MySQL Connector/J and MariaDB (MariaDB names its local-infile switch allowLocalInfile)
            "allowloadlocalinfile", "allowlocalinfile", "allowurlinlocalinfile",
            "allowloadlocalinfileinpath",
            "autodeserialize", "queryinterceptors", "statementinterceptors",
            "exceptioninterceptors", "connectionlifecycleinterceptors", "authenticationplugins",
            "defaultauthenticationplugin", "clientinfoprovider", "propertiestransform",
            "ha.loadbalancestrategy", "loadbalanceexceptionchecker", "serverconfigcachefactory",
            "parseinfocachefactory",
            // SQL Server
            "socketfactoryclass", "socketfactoryconstructorarg", "trustmanagerclass",
            "trustmanagerconstructorarg", "accesstokencallbackclass",
            // H2
            "init",
            // SQLite (Xerial): lets SELECT load_extension(...) load a native library
            "enable_load_extension");

    /**
     * A property name: after {@code ?&;:} (query string and {@code ;key=value} forms) or after
     * {@code (,} (MySQL's {@code (host=…,key=value)} and {@code address=(key=value)} forms).
     */
    private static final Pattern PROPERTY_NAME =
            Pattern.compile("[?&;:(,]\\s*([A-Za-z][A-Za-z0-9_.-]*)\\s*=");

    /** A SQL Server braced property value, in which "}}" stands for "}". */
    private static final Pattern BRACED_VALUE = Pattern.compile("\\{(?:\\}\\}|[^}])*\\}");

    /** The braced value of a SQL Server setting, which starts right after its {@code =}. */
    private static final Pattern BRACED_SETTING =
            Pattern.compile("=\\s*\\{(?:\\}\\}|[^}])*+\\}");

    /** A setting in the host part of a MySQL URL: {@code (host=…,key=…)}, {@code (key=…)}. */
    private static final Pattern HOST_SETTING = Pattern.compile("[(,]([^(),=]+)=");

    /**
     * {@code //[userinfo@]host[:port][/database]}. The user information runs to the last
     * {@code @} before the path or the properties, as MySQL reads {@code //app:p@ss@db/sales}, so
     * no part of a password becomes the host. It never starts a key-value authority, whose
     * {@code (…)} may hold an {@code @} inside a password.
     */
    private static final Pattern HOST_FORM =
            Pattern.compile("^(?:[^/]*@)?//(?:[^/?;(]*@)?([^/:?;]+)(?::\\d+)?(?:/([^?;/]*))?");

    /**
     * The subprotocol, its variants and an Oracle thin or OCI driver type, before the
     * {@code //authority} or the Oracle {@code user/password@} connect string.
     */
    private static final Pattern AUTHORITY_START =
            Pattern.compile("(?i)^jdbc:[a-z0-9+._-]+(?::[a-z0-9+._-]+)*:(//)?");

    private final String system;
    private final String host;
    private final String database;

    private JdbcUrl(String system, String host, String database) {
        this.system = system;
        this.host = host;
        this.database = database;
    }

    /**
     * Check a resolved URL and its driver properties.
     *
     * @param namespace the consumes namespace, for error messages
     * @param url the resolved JDBC URL
     * @param properties the driver properties, may be null
     * @return the parsed URL
     * @throws IllegalArgumentException when the URL is not a JDBC URL or names a denied driver
     *     property. The URL itself is never echoed, as it may come from a secret store.
     */
    static JdbcUrl check(String namespace, String url, Map<String, String> properties) {
        return check(namespace, url, properties, true);
    }

    /**
     * @param quoted whether an error may quote the name of a refused setting of the URL, when it
     *     cannot be a piece of the user information
     */
    static JdbcUrl check(String namespace, String url, Map<String, String> properties,
            boolean quoted) {
        if (url == null || !url.regionMatches(true, 0, "jdbc:", 0, 5) || url.length() < 7) {
            throw new IllegalArgumentException("consumes '" + namespace
                    + "' connection.url must resolve to a JDBC URL (jdbc:<driver>:...)");
        }
        String decoded = percentDecoded(url);
        Matcher name = PROPERTY_NAME.matcher(decoded);
        while (name.find()) {
            if (quoted && mayBeQuoted(decoded.substring(name.end()))) {
                refuseIfDenied(namespace, name.group(1), "connection.url");
            } else if (isDenied(name.group(1))) {
                throw new IllegalArgumentException("consumes '" + namespace + "' connection.url"
                        + " sets a driver property which can load classes, read local files or run"
                        + " scripts; it is refused. If it is a piece of a password, escape the"
                        + " password");
            }
        }
        JdbcUrl parsed = parse(url);
        if (!settingNames(parsed.system, url).stream().allMatch(SqlTokenDriver::isAscii)) {
            throw new IllegalArgumentException("consumes '" + namespace + "' connection.url sets a"
                    + " driver property whose name is not in ASCII; it is refused");
        }
        if (properties != null) {
            properties.keySet().forEach(key -> {
                refuseUnlessAscii(namespace, key, "connection.properties");
                refuseIfDenied(namespace, key, "connection.properties");
            });
        }
        return parsed;
    }

    /**
     * @param url a URL, or its part after a name read in it
     * @return whether an error may quote that name. Before an {@code @} it may be a piece of the
     *     user information: a password that is not escaped can hold any separator.
     */
    static boolean mayBeQuoted(String url) {
        return url.indexOf('@') < 0 && !url.contains("%40");
    }

    /**
     * No driver has a setting named outside ASCII, but some fold case in a way that turns such a
     * letter into an ASCII one (the long s, U+017F, into {@code s}), which would hide a refused
     * setting from {@link #DENIED_PROPERTIES}.
     */
    private static void refuseUnlessAscii(String namespace, String setting, String where) {
        if (!SqlTokenDriver.isAscii(setting)) {
            throw new IllegalArgumentException("consumes '" + namespace + "' " + where
                    + " sets driver property '" + setting.trim() + "', whose name is not in ASCII;"
                    + " it is refused");
        }
    }

    /**
     * The names of the settings in a URL, split as its driver splits them, so that a value (a
     * password, which may hold any letter) is never taken for a name.
     */
    static List<String> settingNames(String system, String url) {
        List<String> names = new ArrayList<>();
        boolean sqlServer = "sqlserver".equals(system);
        boolean mysql = system.startsWith("mysql") || "mariadb".equals(system);
        boolean query = mysql || "postgresql".equals(system);
        String text = sqlServer ? BRACED_SETTING.matcher(url).replaceAll("=") : url;
        int start = indexOfAny(text, 0, sqlServer ? ";" : query ? "?" : "?;");
        if (mysql) {
            // Only between parentheses: before one, a comma is part of a password or splits hosts
            int open = text.indexOf('(');
            Matcher hostSetting = HOST_SETTING.matcher(
                    open < 0 || open > start ? "" : text.substring(open, start));
            while (hostSetting.find()) {
                names.add(percentDecoded(hostSetting.group(1)));
            }
        }
        String separators = sqlServer ? ";" : query ? "&" : "[&;]";
        for (String pair : text.substring(Math.min(start + 1, text.length()))
                .split(separators)) {
            int eq = pair.indexOf('=');
            if (eq > 0) {
                names.add(percentDecoded(pair.substring(0, eq)));
            }
        }
        return names;
    }

    /** Drivers decode {@code %xx} in property names, so the check reads the decoded URL. */
    static String percentDecoded(String url) {
        if (url.indexOf('%') < 0) {
            return url;
        }
        try {
            return URLDecoder.decode(url.replace("+", "%2B"), StandardCharsets.UTF_8);
        } catch (IllegalArgumentException malformed) {
            return url;
        }
    }

    /** @return whether the database reads backslash escapes in literals and {@code #} comments */
    boolean mysqlDialect() {
        return dialect() == SqlStatement.Dialect.MYSQL;
    }

    /** @return the dialect statements are read in, from the driver subprotocol */
    SqlStatement.Dialect dialect() {
        return switch (system) {
            case "mysql", "mariadb" -> SqlStatement.Dialect.MYSQL;
            case "postgresql" -> SqlStatement.Dialect.POSTGRESQL;
            case "sqlserver", "jtds" -> SqlStatement.Dialect.SQLSERVER;
            case "sqlite" -> SqlStatement.Dialect.SQLITE;
            case "oracle" -> SqlStatement.Dialect.ORACLE;
            default -> SqlStatement.Dialect.STANDARD;
        };
    }

    private static boolean isDenied(String property) {
        return DENIED_PROPERTIES.contains(property.trim().toLowerCase(Locale.ROOT));
    }

    static void refuseIfDenied(String namespace, String property, String where) {
        if (property != null && isDenied(property)) {
            throw new IllegalArgumentException("consumes '" + namespace + "' " + where
                    + " sets driver property '" + property.trim()
                    + "', which can load classes, read local files or run scripts; it is refused");
        }
    }

    /**
     * The query keys pgjdbc reads only from the URL. In the query, {@code host}, {@code port} and
     * {@code dbname} (and their {@code PGHOST}, {@code PGPORT} and {@code PGDBNAME} forms) replace
     * the host, port and database the URL names, and {@code service} reads
     * {@code pg_service.conf}; given as driver properties, pgjdbc ignores them. They stay in the
     * URL, so the connection still goes where the URL says; none of them holds a credential.
     * Every other key reads the same in the query and as a property. Compared as written, as
     * pgjdbc compares them.
     */
    static final Set<String> PGJDBC_URL_ONLY_KEYS = Set.of("host", "port", "dbname", "service",
            "PGHOST", "PGPORT", "PGDBNAME");

    /**
     * @param url a JDBC URL
     * @param kept the query keys to keep
     * @return the URL with only the query parameters whose key is in {@code kept}, as written
     *     and in their order, and without a query string when none is left
     */
    static String withQueryKeysOnly(String url, Set<String> kept) {
        int query = url.indexOf('?');
        if (query < 0) {
            return url;
        }
        StringJoiner pairs = new StringJoiner("&");
        for (String pair : url.substring(query + 1).split("&")) {
            int eq = pair.indexOf('=');
            if (kept.contains(eq < 0 ? pair : pair.substring(0, eq))) {
                pairs.add(pair);
            }
        }
        String base = url.substring(0, query);
        return pairs.length() == 0 ? base : base + "?" + pairs;
    }

    /**
     * The query parameters of a pgjdbc URL that may move to driver properties, read as pgjdbc
     * reads them: split at {@code &} and the first {@code =}, a key without {@code =} has an
     * empty value, values are URL-decoded, and a key given twice keeps its last value. The keys
     * of {@link #PGJDBC_URL_ONLY_KEYS} are left out: they stay in the URL.
     *
     * @param namespace the consumes namespace, for error messages
     * @param url a JDBC URL
     * @return the parameters in their order, empty when the URL has no query
     * @throws IllegalArgumentException when a value holds a malformed {@code %} escape; the
     *     message never quotes the value, which may be a secret, and names the key only when it
     *     cannot be a piece of the user information
     */
    static Map<String, String> queryParameters(String namespace, String url) {
        Map<String, String> parameters = new LinkedHashMap<>();
        int query = url.indexOf('?');
        if (query < 0) {
            return parameters;
        }
        for (String pair : url.substring(query + 1).split("&")) {
            if (pair.isEmpty()) {
                continue;
            }
            int eq = pair.indexOf('=');
            String key = eq < 0 ? pair : pair.substring(0, eq);
            if (PGJDBC_URL_ONLY_KEYS.contains(key)) {
                continue;
            }
            String value = eq < 0 ? "" : pair.substring(eq + 1);
            try {
                parameters.put(key, URLDecoder.decode(value, StandardCharsets.UTF_8));
            } catch (IllegalArgumentException malformed) {
                throw new IllegalArgumentException("consumes '" + namespace
                        + "' connection.url has a malformed % escape in the value of "
                        + (mayBeQuoted(url.substring(query)) ? "its query parameter '" + key + "'"
                                : "a query parameter"));
            }
        }
        return parameters;
    }

    /**
     * A URL without its user information, and the user and password that information carried.
     *
     * @param url the URL to hand the driver, without credentials when they could be moved
     * @param user the user the URL named, or {@code null}
     * @param password the password the URL named, or {@code null}
     */
    record WithoutUserInfo(String url, String user, String password) {
    }

    /**
     * Take the user information out of a URL, so that the URL can be logged (HikariCP logs it at
     * DEBUG and masks only {@code password=}) while the credentials go to the driver as the
     * {@code user} and {@code password} properties, which every driver reads.
     *
     * <ul>
     *   <li>{@code jdbc:<driver>://user:password@host…}: the user information runs to the last
     *       {@code @} before the path or the properties, as {@link #parse} reads it, and is
     *       percent-decoded as Connector/J decodes it ({@code +} is kept).</li>
     *   <li>{@code jdbc:oracle:thin:user/password@…} (and {@code oci}): split at the first
     *       {@code /}, kept as written.</li>
     * </ul>
     *
     * <p>Left as they are: a multi-host authority with user information ({@code //u:p@h1,h2},
     * {@code //u1:p1@h1,u2:p2@h2}) and a key-value authority ({@code //(host=…,user=…)}), whose
     * credentials apply per host; an Oracle quoted user or password ({@code scott/"p@ss"@…}),
     * whose quotes are URL syntax; and Oracle {@code /@alias}, which carries no credentials.</p>
     *
     * @param url a URL already known to start with {@code jdbc:}
     * @return the URL without its user information, and that information
     */
    static WithoutUserInfo withoutUserInfo(String url) {
        WithoutUserInfo unchanged = new WithoutUserInfo(url, null, null);
        Matcher start = AUTHORITY_START.matcher(url);
        if (!start.find()) {
            return unchanged;
        }
        int from = start.end();
        if (start.group(1) != null) {
            int end = indexOfAny(url, from, "/?;");
            String authority = url.substring(from, end);
            int at = authority.lastIndexOf('@');
            if (at < 0) {
                return unchanged;
            }
            String userInfo = authority.substring(0, at);
            String hosts = authority.substring(at + 1);
            if (userInfo.isEmpty() || hosts.isEmpty() || userInfo.indexOf(',') >= 0
                    || userInfo.indexOf('(') >= 0 || hosts.indexOf(',') >= 0) {
                return unchanged;
            }
            int colon = userInfo.indexOf(':');
            String user = colon < 0 ? userInfo : userInfo.substring(0, colon);
            String password = colon < 0 ? null : userInfo.substring(colon + 1);
            return new WithoutUserInfo(url.substring(0, from) + url.substring(from + at + 1),
                    emptyToNull(percentDecoded(user)),
                    password == null ? null : percentDecoded(password));
        }
        String lower = url.toLowerCase(Locale.ROOT);
        if (!lower.startsWith("jdbc:oracle:thin:") && !lower.startsWith("jdbc:oracle:oci")) {
            return unchanged;
        }
        // jdbc:oracle:thin:user/password@connect-string; the password may be quoted with an @
        if (from >= url.length() || url.charAt(from) == '@') {
            return unchanged;
        }
        int end = indexOfAny(url, from, "?");
        int at = url.lastIndexOf('@', end - 1);
        int slash = url.indexOf('/', from);
        if (at <= from || slash < 0 || slash > at) {
            return unchanged;
        }
        String user = url.substring(from, slash);
        String password = url.substring(slash + 1, at);
        if (user.isEmpty() || user.startsWith("\"") || password.startsWith("\"")) {
            // /@alias (wallet or OS authentication) has no credentials to move, and a quoted
            // user or password is URL syntax that the driver reads only in the URL
            return unchanged;
        }
        return new WithoutUserInfo(url.substring(0, from) + url.substring(at), user, password);
    }

    private static int indexOfAny(String text, int from, String characters) {
        for (int i = from; i < text.length(); i++) {
            if (characters.indexOf(text.charAt(i)) >= 0) {
                return i;
            }
        }
        return text.length();
    }

    /** Parse the telemetry parts of a URL already known to start with {@code jdbc:}. */
    static JdbcUrl parse(String url) {
        String rest = url.substring(5);
        int colon = rest.indexOf(':');
        String system = (colon < 0 ? rest : rest.substring(0, colon)).toLowerCase(Locale.ROOT);
        String afterSystem = colon < 0 ? "" : rest.substring(colon + 1);
        // Oracle: jdbc:oracle:thin:@//host:1521/service or jdbc:oracle:thin:@host:1521:sid
        if (afterSystem.startsWith("thin:")) {
            afterSystem = afterSystem.substring(5);
            // jdbc:oracle:thin:user/password@host:1521:sid: drop the credentials
            int at = afterSystem.lastIndexOf('@');
            if (at > 0) {
                afterSystem = afterSystem.substring(at);
            }
        }
        String host = null;
        String database = null;
        Matcher hostForm = HOST_FORM.matcher(afterSystem);
        if (hostForm.find()) {
            host = hostOf(hostForm.group(1));
            database = emptyToNull(hostForm.group(2));
        } else if (afterSystem.startsWith("@")) {
            // Drop the properties first: their values, such as a password, are never a name.
            String[] parts = afterSystem.substring(1).split("[?;]", 2)[0].split("[:/]");
            host = parts.length > 0 ? emptyToNull(parts[0]) : null;
            database = parts.length > 2 ? emptyToNull(parts[2]) : null;
        } else if (!afterSystem.isEmpty()) {
            // A file or in-memory database: the last path segment, without its properties.
            // A shape with an @ is not one of those and may carry credentials: it is not read.
            String path = afterSystem.split("[?;]", 2)[0];
            int slash = Math.max(path.lastIndexOf('/'), path.lastIndexOf('\\'));
            database = path.indexOf('@') >= 0 ? null
                    : emptyToNull(slash < 0 ? path : path.substring(slash + 1));
        }
        if (database == null) {
            // SQL Server braces a value that holds ; or = (a "}" inside it is written "}}"):
            // a braced value, such as a password, is masked so none of it is read as a name.
            Matcher named = Pattern.compile("(?i)[;?&](?:databaseName|database)=([^;&]+)")
                    .matcher(BRACED_VALUE.matcher(afterSystem).replaceAll("{}"));
            if (named.find() && named.group(1).indexOf('{') < 0) {
                database = named.group(1);
            }
        }
        return new JdbcUrl(system, host, database);
    }

    /**
     * @return the host name of an authority: MySQL's {@code (host=db,user=…,password=…)} and
     *     {@code address=(host=db)(password=…)} forms give only their {@code host} value, and an
     *     authority of another shape with {@code =} or {@code (} gives none, as it may carry
     *     credentials
     */
    private static String hostOf(String authority) {
        if (authority.indexOf('=') < 0 && authority.indexOf('(') < 0) {
            return authority;
        }
        Matcher host = Pattern.compile("(?i)(?:^|[(,])\\s*host\\s*=\\s*([^,()\\s]+)")
                .matcher(authority);
        return host.find() ? host.group(1) : null;
    }

    private static String emptyToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** @return the driver subprotocol, such as {@code postgresql}, {@code sqlserver} */
    String system() {
        return system;
    }

    /** @return the database host, or {@code null} for a file or in-memory database */
    String host() {
        return host;
    }

    /** @return the database name, or {@code null} when the URL does not say */
    String database() {
        return database;
    }

    /** @return the client span target: {@code <system>://<host>/<database>}, no credentials */
    String spanTarget() {
        StringBuilder target = new StringBuilder(system).append("://");
        target.append(host != null ? host : "local");
        if (database != null) {
            target.append('/').append(database);
        }
        return target.toString();
    }
}
