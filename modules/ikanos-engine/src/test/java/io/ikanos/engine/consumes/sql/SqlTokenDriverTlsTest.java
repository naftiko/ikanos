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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.OutputStream;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyStore;
import java.security.cert.Certificate;
import java.sql.Driver;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.TreeMap;
import java.util.stream.Stream;
import javax.net.ssl.SSLContext;
import javax.net.ssl.TrustManagerFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import io.ikanos.engine.consumes.http.TestPki;

/**
 * No accepted driver sends the token to a server that does not prove who it is: the oldest and the
 * bundled version of each, with every TLS mode and every way to name a certificate authority that
 * {@link SqlTokenTarget} accepts.
 */
class SqlTokenDriverTlsTest {

    private static final String TOKEN = "db.example.com:3306/?Action=connect&DBUser=app"
            + "&X-Amz-Signature=0123456789abcdef0123456789abcdef0123456789abcdef";
    private static final String PASSWORD = "changeit";
    private static final List<String> JVM_TRUST = List.of("javax.net.ssl.trustStore",
            "javax.net.ssl.trustStorePassword", "javax.net.ssl.trustStoreType");

    /** Whom the driver trusts with a setting, and so which server it signs in to. */
    private enum Trusts {
        JVM, PINNED, NOBODY
    }

    private record Trust(String name, Trusts whom, Map<String, String> settings) {
    }

    private record Setup(SqlTokenDriver driver, boolean oldest, String mode, Trust trust) {

        @Override
        public String toString() {
            return driver + (oldest ? " " + driver.minimum() : " bundled") + ", " + mode + ", "
                    + trust.name();
        }
    }

    @TempDir
    static Path directory;
    private static final Map<String, String> JVM_BEFORE = new HashMap<>();
    private static final Map<SqlTokenDriver, URLClassLoader> LOADERS =
            new EnumMap<>(SqlTokenDriver.class);
    private static final Map<SqlTokenDriver, Driver> OLDEST = new EnumMap<>(SqlTokenDriver.class);
    private static SSLContext contextBefore;
    /** The authority the settings name. */
    private static TestPki pinned;
    /** From an authority the JVM trusts, as the public ones. */
    private static TestPki.Issued known;
    private static TestPki.Issued knownForAnotherName;
    private static TestPki.Issued named;
    private static TestPki.Issued namedForAnotherName;
    private static TestPki.Issued unknown;
    private static TestPki.Issued selfSigned;

    @BeforeAll
    static void createTrust() throws Exception {
        TestPki publicOne = TestPki.authority("Public Test CA");
        known = publicOne.server();
        knownForAnotherName = publicOne.server("other.example.com");
        pinned = TestPki.authority("Database Test CA");
        named = pinned.server();
        namedForAnotherName = pinned.server("other.example.com");
        unknown = TestPki.authority("Other CA").server();
        selfSigned = TestPki.authority("localhost").authority();
        // As the one of the JVM, it can be read without its password
        KeyStore jvm = store("jvm.jks", "JKS", publicOne);
        store("ca.p12", "PKCS12", pinned);
        Files.writeString(directory.resolve("ca.pem"), pinned.authority().certificatePem());
        TestPki.Issued client = pinned.client("app");
        Files.writeString(directory.resolve("client.pem"), client.certificatePem());
        Path key = Files.write(directory.resolve("client.pk8"),
                client.keys().getPrivate().getEncoded());
        // pgjdbc refuses a key that others can read; Windows has no such mode
        key.toFile().setReadable(false, false);
        key.toFile().setReadable(true, true);
        KeyStore keys = KeyStore.getInstance("PKCS12");
        keys.load(null, null);
        keys.setKeyEntry("client", client.keys().getPrivate(), PASSWORD.toCharArray(),
                new Certificate[] {client.certificate()});
        write(keys, "client.p12");

        JVM_TRUST.forEach(name -> JVM_BEFORE.put(name, System.getProperty(name)));
        contextBefore = SSLContext.getDefault();
        System.setProperty(JVM_TRUST.get(0), directory.resolve("jvm.jks").toString());
        System.setProperty(JVM_TRUST.get(1), PASSWORD);
        System.setProperty(JVM_TRUST.get(2), "JKS");
        TrustManagerFactory trust = TrustManagerFactory.getInstance(
                TrustManagerFactory.getDefaultAlgorithm());
        trust.init(jvm);
        SSLContext context = SSLContext.getInstance("TLS");
        context.init(null, trust.getTrustManagers(), null);
        SSLContext.setDefault(context);

        for (SqlTokenDriver driver : SqlTokenDriver.values()) {
            Path jar = Path.of("target", "minimum-sql-drivers", driver.subprotocol() + ".jar");
            assertTrue(Files.exists(jar), "the build copies " + jar);
            // Only the classes of Java beside its own: never the bundled version
            URLClassLoader loader = new URLClassLoader(new URL[] {jar.toUri().toURL()},
                    ClassLoader.getPlatformClassLoader());
            LOADERS.put(driver, loader);
            OLDEST.put(driver, ServiceLoader.load(Driver.class, loader).stream()
                    .filter(provider -> provider.type().getClassLoader() == loader)
                    .map(ServiceLoader.Provider::get).findFirst().orElseThrow());
        }
    }

    @AfterAll
    static void restoreTrust() throws Exception {
        SSLContext.setDefault(contextBefore);
        JVM_BEFORE.forEach((name, value) -> {
            if (value == null) {
                System.clearProperty(name);
            } else {
                System.setProperty(name, value);
            }
        });
        for (URLClassLoader loader : LOADERS.values()) {
            loader.close();
        }
    }

    private static KeyStore store(String name, String type, TestPki authority)
            throws Exception {
        KeyStore store = KeyStore.getInstance(type);
        store.load(null, null);
        store.setCertificateEntry("ca", authority.authority().certificate());
        write(store, name);
        return store;
    }

    private static void write(KeyStore store, String name) throws Exception {
        try (OutputStream out = Files.newOutputStream(directory.resolve(name))) {
            store.store(out, PASSWORD.toCharArray());
        }
    }

    private static String path(String name) {
        return directory.resolve(name).toString();
    }

    private static String url(String name) {
        return directory.resolve(name).toUri().toString();
    }

    private static Map<String, String> with(Map<String, String> settings, String... more) {
        Map<String, String> all = new TreeMap<>(settings);
        for (int i = 0; i < more.length; i += 2) {
            all.put(more[i], more[i + 1]);
        }
        return all;
    }

    /** Each way to say whom to trust, alone and with the certificate of a client. */
    private static List<Trust> trusts(SqlTokenDriver driver) throws Exception {
        Trust jvm = new Trust("the JVM", Trusts.JVM, Map.of());
        switch (driver) {
            case POSTGRESQL -> {
                Map<String, String> client = Map.of("sslcert", path("client.pem"), "sslkey",
                        path("client.pk8"));
                return List.of(jvm,
                        new Trust("sslrootcert", Trusts.PINNED,
                                Map.of("sslrootcert", path("ca.pem"))),
                        new Trust("sslrootcert and a client", Trusts.PINNED,
                                with(client, "sslrootcert", path("ca.pem"))),
                        // root.crt in the home directory, which is not there
                        new Trust("a client only", Trusts.NOBODY, client),
                        new Trust("a missing sslrootcert", Trusts.NOBODY,
                                Map.of("sslrootcert", path("missing.pem"))));
            }
            case MYSQL -> {
                Map<String, String> store = Map.of("trustCertificateKeyStoreUrl", url("ca.p12"),
                        "trustCertificateKeyStoreType", "PKCS12",
                        "trustCertificateKeyStorePassword", PASSWORD);
                String[] client = {"clientCertificateKeyStoreUrl", url("client.p12"),
                    "clientCertificateKeyStoreType", "PKCS12",
                    "clientCertificateKeyStorePassword", PASSWORD};
                return List.of(jvm, new Trust("the JVM and a client", Trusts.JVM,
                                with(Map.of(), client)),
                        new Trust("trustCertificateKeyStoreUrl", Trusts.PINNED, store),
                        new Trust("trustCertificateKeyStoreUrl and a client", Trusts.PINNED,
                                with(store, client)),
                        new Trust("a missing trustCertificateKeyStoreUrl", Trusts.NOBODY,
                                with(store, "trustCertificateKeyStoreUrl", url("missing.p12"))),
                        new Trust("trustCertificateKeyStoreUrl without its password",
                                Trusts.NOBODY, Map.of("trustCertificateKeyStoreUrl",
                                        url("ca.p12"), "trustCertificateKeyStoreType",
                                        "PKCS12")));
            }
            case MARIADB -> {
                Map<String, String> store = Map.of("trustStore", path("ca.p12"),
                        "trustStoreType", "PKCS12", "trustStorePassword", PASSWORD);
                String[] client = {"keyStore", path("client.p12"), "keyStoreType", "PKCS12",
                    "keyStorePassword", PASSWORD};
                return List.of(jvm, new Trust("the JVM and a client", Trusts.JVM,
                                with(Map.of(), client)),
                        new Trust("serverSslCert", Trusts.PINNED,
                                Map.of("serverSslCert", path("ca.pem"))),
                        new Trust("serverSslCert as a URL", Trusts.PINNED,
                                Map.of("serverSslCert", url("ca.pem"))),
                        new Trust("serverSslCert as a certificate", Trusts.PINNED,
                                Map.of("serverSslCert", pinned.authority().certificatePem())),
                        new Trust("serverSslCert and a client", Trusts.PINNED,
                                with(Map.of("serverSslCert", path("ca.pem")), client)),
                        new Trust("trustStore", Trusts.PINNED, store),
                        new Trust("trustStore as a URL", Trusts.PINNED,
                                with(store, "trustStore", url("ca.p12"))),
                        new Trust("trustStore and a client", Trusts.PINNED, with(store, client)),
                        new Trust("a missing serverSslCert", Trusts.NOBODY,
                                Map.of("serverSslCert", path("missing.pem"))),
                        new Trust("a missing trustStore", Trusts.NOBODY,
                                with(store, "trustStore", path("missing.p12"))),
                        new Trust("trustStore without its password", Trusts.NOBODY,
                                Map.of("trustStore", path("ca.p12"), "trustStoreType",
                                        "PKCS12")));
            }
            default -> {
                Map<String, String> once = Map.of("connectRetryCount", "0");
                Map<String, String> store = with(once, "trustStore", path("ca.p12"),
                        "trustStoreType", "PKCS12", "trustStorePassword", PASSWORD);
                return List.of(new Trust(jvm.name(), jvm.whom(), once),
                        new Trust("trustStore", Trusts.PINNED, store),
                        new Trust("a missing trustStore", Trusts.NOBODY,
                                with(store, "trustStore", path("missing.p12"))),
                        new Trust("trustStore without its password", Trusts.NOBODY,
                                with(once, "trustStore", path("ca.p12"), "trustStoreType",
                                        "PKCS12")));
            }
        }
    }

    private static List<String> modes(SqlTokenDriver driver) {
        return switch (driver) {
            case POSTGRESQL, MARIADB -> List.of("verify-full", "verify-ca");
            case MYSQL -> List.of("VERIFY_IDENTITY", "VERIFY_CA");
            case SQLSERVER -> List.of("true", "mandatory", "strict");
        };
    }

    private static boolean checksTheName(String mode) {
        return !mode.endsWith("CA") && !mode.endsWith("ca");
    }

    static Stream<Setup> setups() throws Exception {
        List<Setup> setups = new ArrayList<>();
        for (SqlTokenDriver driver : SqlTokenDriver.values()) {
            for (Trust trust : trusts(driver)) {
                for (String mode : modes(driver)) {
                    // SqlTokenTarget refuses such a mode when no authority is named
                    if (checksTheName(mode) || !(trust.whom() == Trusts.JVM
                            || trust.name().equals("a client only"))) {
                        setups.add(new Setup(driver, true, mode, trust));
                        setups.add(new Setup(driver, false, mode, trust));
                    }
                }
            }
        }
        return setups.stream();
    }

    private static FakeDatabaseServer server(SqlTokenDriver driver, TestPki.Issued certificate,
            boolean asksAtOnce) throws Exception {
        return switch (driver) {
            case POSTGRESQL -> new FakePostgresServer(certificate);
            case SQLSERVER -> new FakeSqlServer(certificate);
            default -> asksAtOnce ? FakeMySqlServer.askingAtOnce(certificate)
                    : new FakeMySqlServer(certificate, false);
        };
    }

    /** @return the tokens a server got, and why the login failed when it got none */
    private static List<String> signIn(Setup setup, TestPki.Issued certificate,
            boolean asksAtOnce, List<Throwable> failures) throws Exception {
        SqlTokenDriver driver = setup.driver();
        try (FakeDatabaseServer server = server(driver, certificate, asksAtOnce)) {
            SqlTokenTarget target = SqlTokenTarget.of("here", "jdbc:" + driver.subprotocol()
                    + "://localhost:" + server.port()
                    + (driver == SqlTokenDriver.SQLSERVER ? "" : "/erp"),
                    with(setup.trust().settings(), driver == SqlTokenDriver.SQLSERVER ? "encrypt"
                            : driver == SqlTokenDriver.POSTGRESQL ? "sslmode" : "sslMode",
                            setup.mode()), true, 30);
            Driver jdbc = setup.oldest() ? driver.checked(OLDEST.get(driver))
                    : driver.find(target.url(), null);
            try (SqlTokenDataSource source = new SqlTokenDataSource(jdbc, target, "app", "test",
                    new SqlTokenSource() {
                        @Override
                        public String token() {
                            return TOKEN;
                        }

                        @Override
                        public void close() {
                            // nothing to close
                        }
                    }, 20_000)) {
                source.getConnection().close();
            } catch (SQLException refused) {
                failures.add(refused);
            }
            return server.passwords();
        }
    }

    @ParameterizedTest
    @EnumSource(SqlTokenDriver.class)
    void theOldestDriverShouldBeTheMinimumInItsOwnClassLoader(SqlTokenDriver driver) {
        Class<?> oldest = driver.checked(OLDEST.get(driver)).getClass();

        assertEquals(LOADERS.get(driver), oldest.getClassLoader());
        String version = SqlTokenDriver.manifestVersion(oldest);
        assertTrue((version + ".").startsWith(driver.minimum() + "."), version);
    }

    @ParameterizedTest
    @MethodSource("setups")
    void getConnectionShouldSendTheTokenOnlyToAServerThatProvesItsName(Setup setup)
            throws Exception {
        Trusts whom = setup.trust().whom();
        Map<String, TestPki.Issued> bad = new LinkedHashMap<>();
        bad.put("an unknown authority", unknown);
        bad.put("a self-signed certificate", selfSigned);
        bad.put("a known authority, for another name", knownForAnotherName);
        if (whom != Trusts.JVM) {
            bad.put("a known authority that is not the one named", known);
        }
        if (whom != Trusts.PINNED) {
            bad.put("the authority of the instance, which is not trusted", named);
        } else if (checksTheName(setup.mode())) {
            bad.put("the authority named, for another name", namedForAnotherName);
        }
        bad.put("no TLS", null);
        boolean mysql = setup.driver() == SqlTokenDriver.MYSQL
                || setup.driver() == SqlTokenDriver.MARIADB;

        List<String> leaks = new ArrayList<>();
        for (Map.Entry<String, TestPki.Issued> one : bad.entrySet()) {
            for (boolean atOnce : mysql ? List.of(false, true) : List.of(false)) {
                if (!signIn(setup, one.getValue(), atOnce, new ArrayList<>()).isEmpty()) {
                    leaks.add(one.getKey() + (atOnce ? ", asking in its greeting" : ""));
                }
            }
        }
        assertEquals(List.of(), leaks);

        // The refusals above mean something: the right server gets the token
        if (whom != Trusts.NOBODY) {
            List<Throwable> failures = new ArrayList<>();
            assertEquals(List.of(TOKEN), signIn(setup, whom == Trusts.JVM ? known : named,
                    false, failures), failures::toString);
        }
    }
}
