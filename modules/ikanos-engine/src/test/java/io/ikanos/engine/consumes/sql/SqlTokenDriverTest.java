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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.net.URISyntaxException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Driver;
import java.sql.DriverManager;
import java.sql.DriverPropertyInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;
import java.util.ServiceLoader;
import java.util.jar.Attributes;
import java.util.jar.JarEntry;
import java.util.jar.JarFile;
import java.util.jar.JarOutputStream;
import java.util.jar.Manifest;
import java.util.logging.Logger;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.boot.loader.launch.LaunchedClassLoader;

/** Which drivers get a token. */
class SqlTokenDriverTest {

    @ParameterizedTest
    @CsvSource({"postgresql,42,2,42.2.5", "postgresql,42,2,42.2.5.jre7",
        "postgresql,42,3,42.3.0", "postgresql,43,0,43.0.0", "mysql,8,0,8.0.13", "mysql,8,1,8.1.0",
        "mariadb,3,5,3.5.9", "mariadb,4,0,4.0.0", "sqlserver,13,2,13.2.1",
        "sqlserver,13,2,13.2.1.jre11", "sqlserver,14,0,14.0.0.jre11"})
    void problemShouldAcceptTheMinimumAndLater(String driver, int major, int minor,
            String full) {
        assertNull(SqlTokenDriver.of(driver).problem(major, minor, full));
    }

    @ParameterizedTest
    @CsvSource({"postgresql,42,2,42.2.4,42.2.5", "postgresql,42,1,42.1.4,42.2.5",
        "postgresql,9,4,9.4.1212,42.2.5", "mysql,5,1,5.1.49,8.0.13", "mysql,8,0,8.0.12,8.0.13",
        "mariadb,2,7,2.7.12,3.5.9", "mariadb,3,0,3.0.11,3.5.9", "mariadb,3,3,3.3.4,3.5.9",
        "mariadb,3,5,3.5.8,3.5.9", "sqlserver,10,2,10.2.4,13.2.1",
        "sqlserver,11,2,11.2.4,13.2.1", "sqlserver,12,2,12.2.1,13.2.1",
        "sqlserver,12,10,12.10.2,13.2.1", "sqlserver,13,2,13.2.0,13.2.1"})
    void problemShouldRefuseAnOlderVersionAndNameItAndTheMinimum(String driver, int major,
            int minor, String full, String minimum) {
        assertEquals("the " + driver + " driver " + full + " is too old to get a token: use the jar"
                + " of its vendor, in version " + minimum + " or later",
                SqlTokenDriver.of(driver).problem(major, minor, full));
    }

    @ParameterizedTest
    @CsvSource({"postgresql,42,7,", "mysql,9,7,", "mysql,8,1,unknown", "mysql,8,1,8.1",
        "mariadb,3,6,", "mariadb,5,5,", "sqlserver,13,4,"})
    void problemShouldRefuseAVersionThatTheManifestDoesNotGive(String driver, int major, int minor,
            String full) {
        assertEquals("the " + driver + " driver says it is version " + major + "." + minor
                + ", and its jar gives no full version, so it gets no token: use"
                + " the jar of its vendor, in version " + SqlTokenDriver.of(driver).minimum()
                + " or later", SqlTokenDriver.of(driver).problem(major, minor, full));
    }

    /** The MariaDB driver says 5.5 when it has lost the file that holds its version. */
    @ParameterizedTest
    @CsvSource({"mariadb,5,5,3.5.8", "mariadb,5,5,3.5.11", "mariadb,3,5,4.0.0",
        "mysql,9,7,8.0.13", "postgresql,42,7,43.7.1", "sqlserver,13,4,13.6.0.jre11"})
    void problemShouldRefuseAVersionThatTheManifestContradicts(String driver, int major,
            int minor, String full) {
        String problem = SqlTokenDriver.of(driver).problem(major, minor, full);

        assertTrue(problem.startsWith("the " + driver + " driver says it is version " + major + "."
                + minor + ", and its jar says " + full.replace(".jre11", "")),
                problem);
        assertTrue(problem.endsWith("in version " + SqlTokenDriver.of(driver).minimum()
                + " or later"), problem);
    }

    @ParameterizedTest
    @CsvSource({"postgresql,jdbc:postgresql://h/d", "mysql,jdbc:mysql://h/d",
        "mariadb,jdbc:mariadb://h/d", "sqlserver,jdbc:sqlserver://h"})
    void findShouldAcceptTheDriversOfTheseTests(String name, String url) {
        Driver driver = SqlTokenDriver.of(name).find(url, null);

        assertTrue(SqlTokenDriver.of(name).fullVersion(driver.getClass()).startsWith(
                driver.getMajorVersion() + "." + driver.getMinorVersion() + "."));
        assertNotNull(SqlTokenDriver.of(name).find(url, driver.getClass().getName()));
    }

    @Test
    void fullVersionShouldBeAbsentOutsideAJar() {
        assertNull(SqlTokenDriver.MYSQL.fullVersion(SqlTokenDriver.class));
        assertNull(SqlTokenDriver.MYSQL.fullVersion(String.class));
    }

    /** In an executable Spring Boot jar, a driver comes from a jar inside a jar. */
    @Test
    void checkedShouldReadTheVersionOfADriverInAJarInsideAJar(@TempDir Path directory)
            throws Exception {
        Path outer = directory.resolve("app.jar");
        List<String> command = new ArrayList<>(List.of(
                Path.of(System.getProperty("java.home"), "bin", "java").toString(), "-cp",
                Stream.of(SqlTokenDriver.class, NestedDriverProbe.class, LaunchedClassLoader.class)
                        .map(SqlTokenDriverTest::source).collect(Collectors.joining(
                                File.pathSeparator)),
                NestedDriverProbe.class.getName(), outer.toString()));
        List<String> expected = new ArrayList<>();
        try (JarOutputStream out = new JarOutputStream(Files.newOutputStream(outer))) {
            for (SqlTokenDriver driver : SqlTokenDriver.values()) {
                byte[] jar = Files.readAllBytes(Path.of("target", "minimum-sql-drivers",
                        driver.subprotocol() + ".jar"));
                JarEntry entry = new JarEntry("BOOT-INF/lib/" + driver.subprotocol() + ".jar");
                CRC32 checksum = new CRC32();
                checksum.update(jar);
                // Spring Boot reads a jar in place, so it is not compressed
                entry.setMethod(ZipEntry.STORED);
                entry.setSize(jar.length);
                entry.setCrc(checksum.getValue());
                out.putNextEntry(entry);
                out.write(jar);
                command.add(driver.subprotocol());
                expected.add(driver.subprotocol() + "=" + driver.minimum());
            }
        }
        Path output = directory.resolve("output.txt");

        int exit = new ProcessBuilder(command).redirectErrorStream(true)
                .redirectOutput(output.toFile()).start().waitFor();

        List<String> lines = Files.readAllLines(output);
        assertEquals(0, exit, lines::toString);
        assertEquals(expected, lines.stream().filter(line -> line.contains("=")).toList());
    }

    /** An application that merges its libraries in one jar, without the manifest of the vendor. */
    @Test
    void checkedShouldNameTheFileOfADriverWithoutItsManifest(@TempDir Path directory)
            throws Exception {
        assertEquals("the mariadb driver says it is version 3.5, and its jar gives no full version,"
                + " so it gets no token: use the jar of its vendor, in version 3.5.9 or later. The"
                + " driver in use comes from merged-app.jar: of two copies, the first on the class"
                + " path is used", refusalOfMerged(directory, "mariadb", "mariadb", null));
    }

    /** The version of the application agrees with the one of the driver by coincidence. */
    @ParameterizedTest
    @CsvSource({"mysql,8.0,8.0.40", "mariadb,3.5,3.5.20", "sqlserver,13.2,13.2.5"})
    void checkedShouldNotTakeTheVersionOfAnApplicationForTheOneOfItsDriver(String name,
            String told, String application, @TempDir Path directory) throws Exception {
        Manifest manifest = new Manifest();
        manifest.getMainAttributes().put(Attributes.Name.MANIFEST_VERSION, "1.0");
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_TITLE, "app");
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, application);

        String message = refusalOfMerged(directory, name, name + "-too-old", manifest);

        assertTrue(message.startsWith("the " + name + " driver says it is version " + told
                + ", and its jar gives no full version, so it gets no token: "), message);
    }

    /** A merge that keeps the manifest of the vendor, and writes the version of the application. */
    @ParameterizedTest
    @CsvSource({"mysql,8.0.12,8.0.40", "mariadb,3.5.8,3.5.20", "sqlserver,13.2.0,13.2.5"})
    void checkedShouldReadTheVersionOfTheDriverWhenAnApplicationWroteItsOwnBesideIt(String name,
            String old, String application, @TempDir Path directory) throws Exception {
        Manifest manifest;
        try (JarFile vendor = new JarFile("target/minimum-sql-drivers/" + name + "-too-old.jar")) {
            manifest = new Manifest(vendor.getManifest());
        }
        manifest.getMainAttributes().put(Attributes.Name.IMPLEMENTATION_VERSION, application);

        String message = refusalOfMerged(directory, name, name + "-too-old", manifest);

        assertTrue(message.startsWith("the " + name + " driver " + old
                + " is too old to get a token: "), message);
    }

    /** @return why the driver of a vendor jar gets no token once merged with other files */
    private static String refusalOfMerged(Path directory, String name, String file,
            Manifest manifest) throws Exception {
        Path merged = directory.resolve("merged-app.jar");
        try (JarFile vendor = new JarFile("target/minimum-sql-drivers/" + file + ".jar");
                JarOutputStream out = new JarOutputStream(Files.newOutputStream(merged))) {
            if (manifest != null) {
                out.putNextEntry(new JarEntry(JarFile.MANIFEST_NAME));
                manifest.write(out);
            }
            for (JarEntry entry : vendor.stream().toList()) {
                // A merge drops the signature of a signed jar too: it no longer holds
                if (!entry.getName().equals(JarFile.MANIFEST_NAME)
                        && !entry.getName().endsWith(".SF")) {
                    out.putNextEntry(new JarEntry(entry.getName()));
                    vendor.getInputStream(entry).transferTo(out);
                }
            }
        }
        try (URLClassLoader loader = new URLClassLoader(new URL[] {merged.toUri().toURL()},
                ClassLoader.getPlatformClassLoader())) {
            Driver driver = ServiceLoader.load(Driver.class, loader).stream()
                    .filter(provider -> provider.type().getClassLoader() == loader)
                    .map(ServiceLoader.Provider::get).findFirst().orElseThrow();
            return assertThrows(IllegalStateException.class,
                    () -> SqlTokenDriver.of(name).checked(driver)).getMessage();
        }
    }

    private static String source(Class<?> type) {
        try {
            return Path.of(type.getProtectionDomain().getCodeSource().getLocation().toURI())
                    .toString();
        } catch (URISyntaxException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A driver of someone else for the same URLs. */
    public static class Other implements Driver {

        @Override
        public Connection connect(String url, Properties info) {
            throw new IllegalStateException("must not be asked");
        }

        @Override
        public boolean acceptsURL(String url) {
            return url.startsWith("jdbc:mysql:");
        }

        @Override
        public DriverPropertyInfo[] getPropertyInfo(String url, Properties info) {
            return new DriverPropertyInfo[0];
        }

        @Override
        public int getMajorVersion() {
            return 99;
        }

        @Override
        public int getMinorVersion() {
            return 0;
        }

        @Override
        public boolean jdbcCompliant() {
            return false;
        }

        @Override
        public Logger getParentLogger() {
            return Logger.getGlobal();
        }
    }

    private static String problem(String url, String className) {
        return assertThrows(IllegalStateException.class,
                () -> SqlTokenDriver.MYSQL.find(url, className)).getMessage();
    }

    @Test
    void findShouldRefuseADriverThatIsNotTheOneOfTheVendor() {
        assertEquals("a token goes only to the driver of the vendor (com.mysql.cj.jdbc.Driver),"
                + " not to " + Other.class.getName(),
                problem("jdbc:mysql://x", Other.class.getName()));
    }

    @Test
    void findShouldPreferTheDriverOfTheVendorAmongThoseThatAccept() throws Exception {
        Driver other = new Other();
        DriverManager.registerDriver(other);
        try {
            assertEquals("com.mysql.cj.jdbc.Driver", SqlTokenDriver.MYSQL
                    .find("jdbc:mysql://x", null).getClass().getName());
        } finally {
            DriverManager.deregisterDriver(other);
        }
    }

    @Test
    void findShouldSayThatNoDriverAcceptsTheUrl() {
        assertTrue(problem("jdbc:none://x", null)
                .contains("no JDBC driver accepts connection.url"));
        assertTrue(problem("jdbc:mysql://x", "org.postgresql.Driver")
                .contains("does not accept connection.url"));
        assertTrue(problem("jdbc:mysql://x", "no.such.Driver").contains("cannot load"));
    }
}
