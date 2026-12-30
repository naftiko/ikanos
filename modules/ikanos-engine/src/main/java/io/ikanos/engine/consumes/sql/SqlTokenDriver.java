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
import java.net.URISyntaxException;
import java.nio.file.Path;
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
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * The JDBC drivers a cloud login hands a token to: which versions check the server as told, and
 * which settings they may get.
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
    POSTGRESQL("postgresql", 5432, List.of("org.postgresql.Driver"),
            List.of(new Version(42, 2, 5)),
            List.of("sslmode", "sslrootcert", "sslcert", "sslkey", "ApplicationName",
                    "connectTimeout", "loginTimeout", "socketTimeout", "tcpKeepAlive",
                    "currentSchema", "readOnlyMode", "escapeSyntaxCallMode", "prepareThreshold"),
            Map.of()),

    /** 8.0.13 brought {@code sslMode}. An older one ignores it, and any server gets the token. */
    MYSQL("mysql", 3306, List.of("com.mysql.cj.jdbc.Driver", "com.mysql.jdbc.Driver"),
            List.of(new Version(8, 0, 13)),
            List.of("sslMode", "trustCertificateKeyStoreUrl", "trustCertificateKeyStoreType",
                    "trustCertificateKeyStorePassword", "clientCertificateKeyStoreUrl",
                    "clientCertificateKeyStoreType", "clientCertificateKeyStorePassword",
                    "connectTimeout", "socketTimeout", "tcpKeepAlive", "connectionAttributes",
                    "connectionTimeZone", "databaseTerm"),
            Map.of()),

    /**
     * 3.0 brought {@code sslMode}; 2.x ignores it, and 3.0.3 cannot send a password in clear. From
     * 3.4.0, the driver takes a certificate it cannot check when no certificate authority is
     * named, and checks it against the password later. The token went to any such server until
     * 3.5.3, and until 3.5.9 to one that asks for it in its greeting.
     */
    MARIADB("mariadb", 3306, List.of("org.mariadb.jdbc.Driver"),
            List.of(new Version(3, 0, 4), new Version(3, 1, 0), new Version(3, 2, 0),
                    new Version(3, 3, 0), new Version(3, 5, 9)),
            List.of("sslMode", "serverSslCert", "trustStore", "trustStoreType",
                    "trustStorePassword", "keyStore", "keyStoreType", "keyStorePassword",
                    "connectTimeout", "socketTimeout", "tcpKeepAlive", "connectionAttributes"),
            Map.of()),

    /**
     * The versions that read the name of a certificate correctly (CVE-2025-59250). Before them,
     * a certificate for another name could pass for the one of the server. The fix went into
     * these releases, not into every later number.
     */
    SQLSERVER("sqlserver", 1433, List.of("com.microsoft.sqlserver.jdbc.SQLServerDriver"),
            List.of(new Version(10, 2, 4), new Version(11, 2, 4), new Version(12, 2, 1),
                    new Version(12, 4, 3), new Version(12, 6, 5), new Version(12, 8, 2),
                    new Version(12, 10, 2), new Version(13, 2, 1)),
            List.of("encrypt", "trustServerCertificate", "trustStore", "trustStoreType",
                    "trustStorePassword", "databaseName", "applicationName", "loginTimeout",
                    "socketTimeout", "connectRetryCount", "connectRetryInterval",
                    "sendStringParametersAsUnicode"),
            Map.of("database", "databaseName", "app", "applicationName"));

    /** A released version. */
    record Version(int major, int minor, int patch) {

        boolean sameLine(int otherMajor, int otherMinor) {
            return major == otherMajor && minor == otherMinor;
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
    private final List<Version> minimums;
    private final List<String> settings;
    /** What the driver reads as a setting, to the name it is handed under. */
    private final Map<String, String> names;

    /**
     * @param minimums the first good version of each line of releases, in order; a line after the
     *     last one is good as a whole, and one that is missing is not good at all
     * @param settings the settings accepted, as the driver writes them
     * @param synonyms other names the driver reads for them
     */
    SqlTokenDriver(String subprotocol, int defaultPort, List<String> classes,
            List<Version> minimums, List<String> settings, Map<String, String> synonyms) {
        this.subprotocol = subprotocol;
        this.defaultPort = defaultPort;
        this.classes = classes;
        this.minimums = minimums;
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

    int defaultPort() {
        return defaultPort;
    }

    /**
     * @return the name to hand a setting to the driver under
     * @throws IllegalArgumentException when the setting is not one of those accepted
     */
    String accept(String where, String name) {
        // The drivers fold case in several ways, by which some letters outside ASCII become an
        // ASCII one: such a name would not be found here, and could be by the driver
        String accepted = isAscii(name) ? names.get(name) : null;
        if (accepted == null) {
            throw new IllegalArgumentException(where + " does not accept the '" + name
                    + "' setting: with a token, the " + subprotocol + " driver takes only "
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
        Driver found = className == null ? registered(url) : named(url, className);
        String type = found.getClass().getName();
        if (!classes.contains(type)) {
            throw new IllegalStateException("a token goes only to the driver of the vendor ("
                    + classes.get(0) + "), not to " + type);
        }
        String problem = problem(found.getMajorVersion(), found.getMinorVersion(),
                manifestVersion(found.getClass()));
        if (problem != null) {
            throw new IllegalStateException(problem);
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
     * @param full the version in the manifest of its jar, or {@code null}
     * @return why this version does not get a token, or {@code null} when it does
     */
    String problem(int major, int minor, String full) {
        Version last = minimums.get(minimums.size() - 1);
        if (major > last.major() || (major == last.major() && minor > last.minor())) {
            return null;
        }
        Version line = minimums.stream().filter(one -> one.sameLine(major, minor)).findFirst()
                .orElse(null);
        if (line == null) {
            return tooOld(major + "." + minor);
        }
        if (line.patch() == 0) {
            return null;
        }
        // The driver does not tell the third number, which decides here
        Matcher release = full == null ? null : RELEASE.matcher(full.trim());
        if (release == null || !release.matches()
                || !line.sameLine(Integer.parseInt(release.group(1)),
                        Integer.parseInt(release.group(2)))) {
            return "cannot read the full version of the " + subprotocol + " driver " + major + "."
                    + minor + " in the manifest of its jar, so it gets no token: use the jar as"
                    + " its vendor publishes it, in version " + versions();
        }
        return Integer.parseInt(release.group(3)) >= line.patch() ? null : tooOld(full.trim());
    }

    private String tooOld(String version) {
        return "the " + subprotocol + " driver " + version + " does not check the server as a"
                + " token needs: use version " + versions();
    }

    private String versions() {
        Version last = minimums.get(minimums.size() - 1);
        Stream<Version> earlier = minimums.stream().limit(minimums.size() - 1L);
        String fixes = earlier.map(Version::toString).collect(Collectors.joining(", "));
        return last + " or later" + (fixes.isEmpty() ? "" : ", or a later release of the same line"
                + " as one of " + fixes);
    }

    /** @return the version in the manifest of the jar a class comes from, or {@code null} */
    static String manifestVersion(Class<?> type) {
        CodeSource source = type.getProtectionDomain().getCodeSource();
        if (source == null || source.getLocation() == null) {
            return null;
        }
        try (JarFile jar = new JarFile(Path.of(source.getLocation().toURI()).toFile())) {
            Manifest manifest = jar.getManifest();
            if (manifest == null) {
                return null;
            }
            Attributes attributes = manifest.getMainAttributes();
            String version = attributes.getValue(Attributes.Name.IMPLEMENTATION_VERSION);
            return version != null ? version : attributes.getValue("Bundle-Version");
        } catch (IOException | URISyntaxException | RuntimeException unreadable) {
            return null;
        }
    }
}
