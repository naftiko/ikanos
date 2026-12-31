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

import java.io.IOException;
import java.io.InputStream;
import java.net.URL;
import java.net.URLConnection;
import java.security.CodeSource;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.jar.Attributes;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The JDBC drivers a cloud login hands a token to: the first version of each that gets one, and
 * the settings it may get.
 *
 * <p>There is one minimum for each driver, and no older line of maintenance releases: each version
 * reads the TLS settings in its own way, and only the minimum and the bundled version are tried
 * with every setting that is accepted ({@code SqlTokenDriverTlsTest}).</p>
 *
 * <p>The settings are the ones that cannot change the TLS checks, the name they check, the route,
 * the credentials, the pooling or the classes loaded. A driver has hundreds of settings and adds
 * more in each version, so any that is not listed is refused, known to be harmful or not.</p>
 */
enum SqlTokenDriver {

    /**
     * 42.2.5 is the first to check the host name whatever the socket factory (CVE-2018-10936), and
     * the first with the factory that trusts what the JVM trusts.
     */
    POSTGRESQL("postgresql", 5432, List.of("org.postgresql.Driver"), null,
            new Version(42, 2, 5),
            List.of("sslmode", "sslrootcert", "sslcert", "sslkey", "ApplicationName",
                    "connectTimeout", "loginTimeout", "socketTimeout", "tcpKeepAlive",
                    "currentSchema", "readOnlyMode", "escapeSyntaxCallMode", "prepareThreshold"),
            Map.of()),

    /** 8.0.13 brought {@code sslMode}. An older one ignores it, and any server gets the token. */
    MYSQL("mysql", 3306, List.of("com.mysql.cj.jdbc.Driver", "com.mysql.jdbc.Driver"),
            "com.mysql.cj",
            new Version(8, 0, 13),
            List.of("sslMode", "trustCertificateKeyStoreUrl", "trustCertificateKeyStoreType",
                    "trustCertificateKeyStorePassword", "clientCertificateKeyStoreUrl",
                    "clientCertificateKeyStoreType", "clientCertificateKeyStorePassword",
                    "connectTimeout", "socketTimeout", "tcpKeepAlive", "connectionAttributes",
                    "connectionTimeZone", "databaseTerm"),
            Map.of()),

    /**
     * From 3.4.0, the driver takes a certificate it cannot check when no certificate authority is
     * named, and checks it against the password later. 3.5.9 is the first that never sends the
     * password in clear to such a server. Before 3.4.0, it ignores {@code trustStore}.
     */
    MARIADB("mariadb", 3306, List.of("org.mariadb.jdbc.Driver"), "mariadb-java-client",
            new Version(3, 5, 9),
            List.of("sslMode", "serverSslCert", "trustStore", "trustStoreType",
                    "trustStorePassword", "keyStore", "keyStoreType", "keyStorePassword",
                    "connectTimeout", "socketTimeout", "tcpKeepAlive", "connectionAttributes"),
            Map.of()),

    /**
     * The first version of the current line that reads the name of a certificate correctly
     * (CVE-2025-59250). Before it, a certificate for another name could pass for the one of the
     * server. Older lines have that fix too, but some of them do not check the certificate
     * authority with {@code encrypt=strict}.
     */
    SQLSERVER("sqlserver", 1433, List.of("com.microsoft.sqlserver.jdbc.SQLServerDriver"),
            "com.microsoft.sqlserver.mssql-jdbc",
            new Version(13, 2, 1),
            List.of("encrypt", "trustServerCertificate", "trustStore", "trustStoreType",
                    "trustStorePassword", "databaseName", "applicationName", "loginTimeout",
                    "socketTimeout", "connectRetryCount", "connectRetryInterval",
                    "sendStringParametersAsUnicode"),
            Map.of("database", "databaseName", "app", "applicationName"));

    /** A released version. */
    record Version(int major, int minor, int patch) {

        boolean isBefore(Version other) {
            return major != other.major ? major < other.major
                    : minor != other.minor ? minor < other.minor : patch < other.patch;
        }

        @Override
        public String toString() {
            return major + "." + minor + "." + patch;
        }
    }

    private static final Pattern RELEASE = Pattern.compile("(\\d{1,6})\\.(\\d{1,6})\\.(\\d{1,6})"
            + "(?:[.-].*)?");

    private final String subprotocol;
    private final int defaultPort;
    private final List<String> classes;
    /** What names the vendor's jar in its manifest, or {@code null} when that is not read. */
    private final String bundle;
    private final Version minimum;
    private final List<String> settings;
    /** What the driver reads as a setting, to the name it is handed under. */
    private final Map<String, String> names;

    /**
     * @param bundle the {@code Bundle-SymbolicName} of every jar the vendor published from the
     *     minimum on
     * @param minimum the first version that gets a token
     * @param settings the settings accepted, as the driver writes them
     * @param synonyms other names the driver reads for them
     */
    SqlTokenDriver(String subprotocol, int defaultPort, List<String> classes, String bundle,
            Version minimum, List<String> settings, Map<String, String> synonyms) {
        this.subprotocol = subprotocol;
        this.defaultPort = defaultPort;
        this.classes = classes;
        this.bundle = bundle;
        this.minimum = minimum;
        this.settings = settings;
        // pgjdbc compares its settings by exact case, the others do not
        this.names = "postgresql".equals(subprotocol) ? new TreeMap<>()
                : new TreeMap<>(String.CASE_INSENSITIVE_ORDER);
        settings.forEach(name -> names.put(name, name));
        names.putAll(synonyms);
    }

    static SqlTokenDriver of(String subprotocol) {
        return valueOf(subprotocol.toUpperCase(Locale.ROOT));
    }

    String subprotocol() {
        return subprotocol;
    }

    Version minimum() {
        return minimum;
    }

    int defaultPort() {
        return defaultPort;
    }

    /**
     * @return the name to hand a setting to the driver under
     * @throws IllegalArgumentException when the setting is not one of those accepted
     */
    String accept(String where, String name) {
        return accept(where, name, "the '" + name + "' setting");
    }

    /**
     * The same for a setting of the URL, whose name the error does not quote: it is a piece of a
     * secret when a separator in a password or a store password is not escaped.
     */
    String acceptFromUrl(String where, String name) {
        return accept(where, name, "one of the settings of connection.url");
    }

    private String accept(String where, String name, String called) {
        // The drivers fold case in several ways, by which some letters outside ASCII become an
        // ASCII one: such a name would not be found here, and could be by the driver
        String accepted = isAscii(name) ? names.get(name) : null;
        if (accepted == null) {
            throw new IllegalArgumentException(where + " does not accept " + called
                    + ": with a token, the " + subprotocol + " driver takes only "
                    + String.join(", ", settings));
        }
        return accepted;
    }

    static boolean isAscii(String name) {
        return name.chars().allMatch(c -> c < 128);
    }

    /**
     * @param url a URL of this driver
     * @param className {@code connection.driverClassName}, or {@code null}
     * @return the driver, of the vendor and of a version that checks the server
     * @throws IllegalStateException when there is none
     */
    Driver find(String url, String className) {
        return checked(className == null ? registered(url) : named(url, className));
    }

    /** @throws IllegalStateException when this driver does not get a token */
    Driver checked(Driver found) {
        String type = found.getClass().getName();
        if (!classes.contains(type)) {
            throw new IllegalStateException("a token goes only to the driver of the vendor ("
                    + classes.get(0) + "), not to " + type);
        }
        String problem = problem(found.getMajorVersion(), found.getMinorVersion(),
                fullVersion(found.getClass()));
        if (problem != null) {
            String file = fileName(location(found.getClass()));
            throw new IllegalStateException(problem + (file == null ? "" : ". The driver in use"
                    + " comes from " + file + ": of two copies, the first on the class path is"
                    + " used"));
        }
        return found;
    }

    /** The driver of the vendor when there is one: another may accept its URLs too. */
    private Driver registered(String url) {
        List<Driver> accepting = DriverManager.drivers().filter(driver -> accepts(driver, url))
                .toList();
        return accepting.stream().filter(driver -> classes.contains(driver.getClass().getName()))
                .findFirst().or(() -> accepting.stream().findFirst())
                .orElseThrow(() -> new IllegalStateException("no JDBC driver accepts"
                        + " connection.url; add the driver to the extension directory"));
    }

    private static Driver named(String url, String className) {
        Driver named;
        try {
            named = (Driver) Class.forName(className).getDeclaredConstructor().newInstance();
        } catch (ReflectiveOperationException | ClassCastException | LinkageError e) {
            throw new IllegalStateException("cannot load the connection.driverClassName driver ("
                    + e.getClass().getName() + ")", e);
        }
        if (!accepts(named, url)) {
            throw new IllegalStateException(
                    "the connection.driverClassName driver does not accept connection.url");
        }
        return named;
    }

    private static boolean accepts(Driver driver, String url) {
        try {
            return driver.acceptsURL(url);
        } catch (SQLException e) {
            return false;
        }
    }

    /**
     * @param major what the driver says of itself
     * @param minor what the driver says of itself
     * @param full the version its jar gives, or {@code null}
     * @return why this version does not get a token, or {@code null} when it does
     */
    String problem(int major, int minor, String full) {
        // The driver does not tell the third number, and one that lost its version file may tell
        // any (MariaDB says 5.5): the two must agree
        Matcher release = full == null ? null : RELEASE.matcher(full.trim());
        if (release == null || !release.matches()) {
            return "the " + subprotocol + " driver says it is version " + major + "." + minor
                    + ", and its jar gives no full version, so it gets no token: "
                    + advice();
        }
        Version found = new Version(Integer.parseInt(release.group(1)),
                Integer.parseInt(release.group(2)), Integer.parseInt(release.group(3)));
        if (found.major() != major || found.minor() != minor) {
            return "the " + subprotocol + " driver says it is version " + major + "." + minor
                    + ", and its jar says " + found + ", so it gets no token: "
                    + advice();
        }
        return found.isBefore(minimum) ? "the " + subprotocol + " driver " + found
                + " is too old to get a token: " + advice() : null;
    }

    private String advice() {
        return "use the jar of its vendor, in version " + minimum + " or later";
    }

    /** @return the version this copy of the driver has, or {@code null} when it does not say */
    String fullVersion(Class<?> type) {
        return this == POSTGRESQL ? pgjdbcVersion(type) : manifestVersion(type);
    }

    /**
     * pgjdbc holds its full version in a class of its own, which stays with the driver in a jar
     * that merges others, as {@code ikanos.jar} does: the manifest there is not the vendor's. It is
     * read by name, from the loader of the driver, so it is never the one of another copy or a
     * constant of the compiler.
     */
    private static String pgjdbcVersion(Class<?> type) {
        try {
            return (String) Class.forName("org.postgresql.util.DriverInfo", true,
                    type.getClassLoader()).getField("DRIVER_VERSION").get(null);
        } catch (ReflectiveOperationException | ClassCastException | LinkageError none) {
            return null;
        }
    }

    /**
     * The manifest must be the vendor's: an application that merges its libraries in one jar has
     * its own there, with its own version.
     *
     * @return the version in the manifest of the jar a class comes from, or {@code null}
     */
    @SuppressWarnings("deprecation") // the constructor that keeps the protocol handler of a URL
    private String manifestVersion(Class<?> type) {
        URL source = location(type);
        if (source == null) {
            return null;
        }
        try {
            // A jar in a jar is a URL that ends with "!/", of a protocol its own loader handles
            URL file = source.toString().endsWith("!/") ? new URL(source, JarFile.MANIFEST_NAME)
                    : new URL("jar:" + source + "!/" + JarFile.MANIFEST_NAME);
            URLConnection connection = file.openConnection();
            // Else the jar would stay open
            connection.setUseCaches(false);
            try (InputStream in = connection.getInputStream()) {
                Attributes attributes = new Manifest(in).getMainAttributes();
                if (!bundle.equals(attributes.getValue("Bundle-SymbolicName"))) {
                    return null;
                }
                String version = attributes.getValue(Attributes.Name.IMPLEMENTATION_VERSION);
                return version != null ? version : attributes.getValue("Bundle-Version");
            }
        } catch (IOException | RuntimeException unreadable) {
            return null;
        }
    }

    private static URL location(Class<?> type) {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        return source == null ? null : source.getLocation();
    }

    /** @return the last name in a URL, such as {@code ikanos.jar}, or {@code null} */
    private static String fileName(URL location) {
        if (location == null) {
            return null;
        }
        String[] names = location.toString().split("[!/\\\\]+");
        return names[names.length - 1];
    }
}
