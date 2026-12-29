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
package io.ikanos.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.AclFileAttributeView;
import java.nio.file.attribute.PosixFileAttributeView;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import io.ikanos.engine.consumes.oauth2.SignInException;
import io.ikanos.spec.util.BindingSpec;
import io.ikanos.spec.util.IkanosMappers;

/** How a login is written to the file its bind reads (#1336). */
class LoginStoreTest {

    /** A value with what YAML and JSON both care about. */
    private static final String VALUE = "{\"issuer\":\"https://i\",\"x\":\"it's #1\"}";

    @TempDir
    Path directory;

    private static List<BindingSpec> binds(String location) {
        return List.of(IkanosMappers.yaml().readValue("""
                namespace: secrets
                description: Secrets.
                %s
                keys: { LOGIN: login }
                """.formatted(location == null ? "" : "location: \"" + location + "\""),
                BindingSpec.class));
    }

    private Path write(String name, String before) throws Exception {
        Path file = directory.resolve(name);
        if (before != null) {
            Files.writeString(file, before);
        }
        LoginStore.of("{{secrets.LOGIN}}", binds(file.toUri().toString()), null).write(VALUE);
        try (var files = Files.list(directory)) {
            assertFalse(files.anyMatch(path -> path.toString().endsWith(".tmp")));
        }
        return file;
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "`a: 1 # one\n`|`a: 1 # one\nX\n`",
        "`a: 1`|`a: 1\nX\n`",
        "`# only a comment\n`|`# only a comment\nX\n`",
        "`é😀: 1\nlogin: old # why\nb: [2]\n`|`é😀: 1\nlogin: V # why\nb: [2]\n`",
        "`login: >\n  old\n  text\nb: 2\n`|`login: V\nb: 2\n`",
        "`login:\nb: 2\n`|`login: V\nb: 2\n`",
        "`{login: old, b: 2}\n`|`{login: V, b: 2}\n`",
    })
    void yamlShouldChangeOnlyItsKey(String before, String after) throws Exception {
        String scalar = "'" + VALUE.replace("'", "''") + "'";
        Path file = write("secrets.yaml", before);
        assertEquals(after.replace("X", "'login': " + scalar).replace("V", scalar),
                Files.readString(file));
        assertEquals(VALUE, IkanosMappers.yaml().readTree(Files.readString(file)).path("login")
                .asString());
    }

    @Test
    void fileShouldBeCreatedWhenThereIsNone() throws Exception {
        assertEquals(VALUE, IkanosMappers.yaml().readTree(Files.readString(write("new.yml", null)))
                .path("login").asString());
        assertEquals(VALUE, IkanosMappers.json().readTree(Files.readString(write("new.json",
                null))).path("login").asString());
    }

    @Test
    void jsonShouldKeepItsOtherKeys() throws Exception {
        Path file = write("secrets.json", "{\"b\":[2],\"login\":\"old\"}");
        assertEquals(Map.of("b", List.of(2), "login", VALUE),
                IkanosMappers.json().readValue(Files.readString(file), Map.class));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
        "secrets.yaml|`- t0psecret\n`", "secrets.yaml|`a: [t0psecret\n`",
        "secrets.yaml|`{a: t0psecret}\n`", "secrets.json|`{t0psecret`"})
    void fileShouldStayAsItIsWhenItsKeyCannotBeSetSafely(String name, String before)
            throws Exception {
        SignInException refused = assertThrows(SignInException.class, () -> write(name, before));
        assertFalse(refused.getMessage().contains("t0psecret"), refused.getMessage());
        assertEquals(before, Files.readString(directory.resolve(name)));
    }

    @Test
    void checkShouldRefuseAMissingDirectoryAndWriteNothing() throws Exception {
        SignInException refused = assertThrows(SignInException.class, () -> LoginStore.of(
                "{{LOGIN}}", binds(null), directory.resolve("none/login.json")).check());
        assertTrue(refused.getMessage().contains("none"), refused.getMessage());
        LoginStore.of("{{LOGIN}}", binds(null), directory.resolve("login.json")).check();
        assertFalse(Files.exists(directory.resolve("login.json")));
    }

    @Test
    void fileShouldBeReadableByItsOwnerOnly() throws Exception {
        Path file = write("secrets.yaml", "a: 1\n");
        if (Files.getFileAttributeView(file, PosixFileAttributeView.class) != null) {
            assertEquals("rw-------",
                    PosixFilePermissions.toString(Files.getPosixFilePermissions(file)));
            return;
        }
        AclFileAttributeView acl = Files.getFileAttributeView(file, AclFileAttributeView.class);
        assumeTrue(acl != null, "No permissions on this file system");
        assertTrue(acl.getAcl().stream().allMatch(entry -> {
            try {
                return entry.principal().equals(Files.getOwner(file)) || entry.principal()
                        .getName().endsWith("\\" + System.getProperty("user.name"));
            } catch (java.io.IOException e) {
                throw new java.io.UncheckedIOException(e);
            }
        }), acl.getAcl().toString());
    }

    @Test
    void checkShouldWarnWhenOthersReadTheFileAndRefuseADirectoryItCannotWrite() throws Exception {
        Path file = directory.resolve("secrets.yaml");
        Files.writeString(file, "a: 1\n");
        assumeTrue(Files.getFileAttributeView(file, PosixFileAttributeView.class) != null,
                "Needs POSIX permissions");
        LoginStore store = LoginStore.of("{{LOGIN}}", binds(file.toUri().toString()), null);
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        assertNull(store.check());
        Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-r-----"));
        assertTrue(store.check().contains("only by its owner"));

        Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("r-x------"));
        try {
            assumeTrue(!Files.isWritable(directory), "Run as root");
            assertTrue(assertThrows(SignInException.class, store::check).getMessage()
                    .contains("--output"));
        } finally {
            Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
        }
    }

    @Test
    void linkShouldStayALinkToTheChangedFile() throws Exception {
        Path real = directory.resolve("real.yaml");
        Files.writeString(real, "a: 1\n");
        Path link = directory.resolve("link.yaml");
        try {
            Files.createSymbolicLink(link, real);
        } catch (java.io.IOException | UnsupportedOperationException e) {
            assumeTrue(false, "No symbolic links here");
        }
        write("link.yaml", null);
        assertTrue(Files.isSymbolicLink(link));
        assertTrue(Files.readString(real).contains("'login'"));
    }

    @Test
    void sourceThatIsNotALocalFileShouldNeedAnOutput() {
        String message = assertThrows(SignInException.class,
                () -> LoginStore.of("{{LOGIN}}", binds(null), null)).getMessage();
        assertTrue(message.contains("environment variable login")
                && message.contains("--output"), message);
        assertTrue(LoginStore.of("{{LOGIN}}", binds(null), directory.resolve("x.json")).describe()
                .contains("environment variable login"));
        assertThrows(SignInException.class,
                () -> LoginStore.of("{{LOGIN}}", binds("vault://kv/crm"), null));
        assertThrows(SignInException.class, () -> LoginStore.of("{{OTHER}}", binds(null), null));
    }
}
