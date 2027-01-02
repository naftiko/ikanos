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
package io.ikanos.bootstrap;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.LoggerFactory;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import tools.jackson.databind.JsonNode;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/**
 * {@link CapabilityRuntime} validates a capability as {@code ikanos validate} does before serving
 * it, and refuses an invalid one unless told to allow it (#1549).
 */
class CapabilityRuntimeValidationTest {

    private static final String IKANOS = VersionHelper.getSchemaVersion();

    @TempDir
    Path tempDir;

    private static JsonNode yaml(String text) {
        return IkanosMappers.yaml().readTree(text);
    }

    private static String valid() {
        return """
                ikanos: "%s"
                info:
                  title: Valid
                  description: A capability that validates.
                capability:
                  exposes:
                    - type: control
                      address: localhost
                      port: 9199
                """.formatted(IKANOS);
    }

    /** No {@code info.description}, an unknown top-level key: two schema errors. */
    private static String invalid() {
        return """
                ikanos: "%s"
                info:
                  title: Invalid
                surprise: true
                capability:
                  exposes:
                    - type: control
                      address: localhost
                      port: 9199
                """.formatted(IKANOS);
    }

    /** Accepted by the schema, refused by a load-time check: Content-Length can't be sent. */
    private static String loadTimeError(String version) {
        return """
                ikanos: "%s"
                info:
                  title: Items
                  description: Items, for agents.
                capability:
                  consumes:
                    - namespace: up
                      type: http
                      baseUri: https://api.example.com
                      resources:
                        items:
                          path: /items
                          operations:
                            update:
                              method: PUT
                              inputParameters:
                                Content-Length:
                                  in: header
                  exposes:
                    - type: rest
                      port: 3000
                      namespace: demo
                      resources:
                        items:
                          path: /items
                          operations:
                            put:
                              method: PUT
                              call: up.update
                """.formatted(version);
    }

    /** The warnings {@link CapabilityRuntime} logs while {@code action} runs. */
    private static List<String> warningsOf(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(CapabilityRuntime.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            action.run();
        } finally {
            logger.detachAppender(appender);
        }
        return appender.list.stream().filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage).toList();
    }

    @Test
    void validateShouldAcceptAValidCapability() {
        assertDoesNotThrow(() -> CapabilityRuntime.validate("valid.yml", yaml(valid()), tempDir,
                false));
    }

    @Test
    void validateShouldRefuseAnInvalidCapabilityAndListItsErrors() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CapabilityRuntime.validate("invalid.yml", yaml(invalid()), tempDir, false));

        assertTrue(e.getMessage().startsWith("invalid.yml is not a valid capability ("),
                e.getMessage());
        assertTrue(e.getMessage().contains("[1] "), e.getMessage());
        assertTrue(e.getMessage().contains("description"), e.getMessage());
        assertTrue(e.getMessage().contains("surprise"), e.getMessage());
        assertTrue(e.getMessage().contains(
                "serve it anyway with --allow-invalid (IKANOS_ALLOW_INVALID=true"),
                e.getMessage());
    }

    @Test
    void validateShouldLetAnInvalidCapabilityThroughWhenAllowed() {
        assertDoesNotThrow(() -> CapabilityRuntime.validate("invalid.yml", yaml(invalid()),
                tempDir, true));
    }

    @Test
    void validateShouldShowOnlyTheFirstErrorsAndPointToIkanosValidate() {
        StringBuilder tags = new StringBuilder();
        for (int i = 0; i < CapabilityRuntime.ERRORS_SHOWN + 5; i++) {
            tags.append("unknown").append(i).append(": true\n");
        }
        String document = invalid() + tags;

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CapabilityRuntime.validate("many.yml", yaml(document), tempDir, false));

        assertTrue(e.getMessage().contains("[" + CapabilityRuntime.ERRORS_SHOWN + "] "),
                e.getMessage());
        assertFalse(e.getMessage().contains("[" + (CapabilityRuntime.ERRORS_SHOWN + 1) + "] "),
                e.getMessage());
        assertTrue(e.getMessage().contains("run ikanos validate many.yml for all"),
                e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"1.0.0-beta9", "0.9.0", "99.1.0-rc.1"})
    void validateShouldAcceptAValidCapabilityOfAnotherRelease(String version) {
        String document = valid().replace(IKANOS, version);

        List<String> warnings = warningsOf(() -> CapabilityRuntime.validate("other.yml",
                yaml(document), tempDir, false));

        assertEquals(List.of("other.yml declares ikanos: " + version + " and was checked against "
                + IKANOS + ", the version of this release. Set the field to " + IKANOS
                + ", then run ikanos validate."), warnings);
    }

    @Test
    void validateShouldLogNoVersionWarningForTheCurrentVersion() {
        assertEquals(List.of(), warningsOf(() -> CapabilityRuntime.validate("valid.yml",
                yaml(valid()), tempDir, false)));
    }

    @Test
    void validateShouldLogTheVersionAndTheErrorsOfAnAllowedCapabilityOfAnotherRelease() {
        String document = invalid().replace(IKANOS, "1.0.0-beta9");

        List<String> warnings = warningsOf(() -> CapabilityRuntime.validate("other.yml",
                yaml(document), tempDir, true));

        assertEquals(4, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).contains("declares ikanos: 1.0.0-beta9"), warnings.toString());
        assertTrue(warnings.get(1).contains("fails validation with 2 error(s)"),
                warnings.toString());
    }

    @Test
    void validateShouldPointToTheVersionFirstWhenItCutsTheErrorsShort() {
        StringBuilder tags = new StringBuilder();
        for (int i = 0; i < CapabilityRuntime.ERRORS_SHOWN + 5; i++) {
            tags.append("unknown").append(i).append(": true\n");
        }
        String document = invalid().replace(IKANOS, "1.0.0-beta9") + tags;

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CapabilityRuntime.validate("many.yml", yaml(document), tempDir, false));

        assertTrue(e.getMessage().contains("more: set ikanos to " + IKANOS
                + ", then run ikanos validate many.yml for all"), e.getMessage());
    }

    @Test
    void validateShouldRefuseTheOtherErrorsOfACapabilityOfAnotherRelease() {
        String document = invalid().replace(IKANOS, "1.0.0-beta9");

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CapabilityRuntime.validate("other.yml", yaml(document), tempDir, false));

        assertTrue(e.getMessage().contains("(2 errors)"), e.getMessage());
        assertTrue(e.getMessage().contains("surprise"), e.getMessage());
        assertTrue(e.getMessage().contains("declares ikanos: 1.0.0-beta9 and was checked against "
                + IKANOS), e.getMessage());
    }

    /** The checks that run only on a document the schema accepts must not be skipped. */
    @Test
    void validateShouldRunTheLoadTimeChecksOnACapabilityOfAnotherRelease() {
        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CapabilityRuntime.validate("other.yml", yaml(loadTimeError("1.0.0-beta9")),
                        tempDir, false));

        assertTrue(e.getMessage().contains("(1 error)"), e.getMessage());
        assertTrue(e.getMessage().contains("Content-Length is set by the HTTP connector"),
                e.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = {"\"latest\"", "\"\"", "1.0", "true", "\"1.0.0 beta\""})
    void validateShouldRefuseAValueThatIsNotAVersion(String value) {
        String document = valid().replace("\"" + IKANOS + "\"", value);

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> CapabilityRuntime.validate("v.yml", yaml(document), tempDir, false));

        assertTrue(e.getMessage().contains("ikanos"), e.getMessage());
    }

    @Test
    void validateShouldRefuseACapabilityWithoutAVersion() {
        String document = valid().replaceFirst("ikanos: .*\\R", "");

        assertThrows(IllegalArgumentException.class,
                () -> CapabilityRuntime.validate("v.yml", yaml(document), tempDir, false));
    }

    @Test
    void loadShouldRefuseAnInvalidFileBeforeBuildingTheCapability() throws Exception {
        Path file = tempDir.resolve("invalid.yml");
        Files.writeString(file, invalid());

        IllegalArgumentException e = assertThrows(IllegalArgumentException.class,
                () -> new CapabilityRuntime().load(file.toString(), null, false));

        assertTrue(e.getMessage().contains("is not a valid capability"), e.getMessage());
    }

    @Test
    void serveShouldExitWithOneForAnInvalidFile() throws Exception {
        Path file = tempDir.resolve("invalid.yml");
        Files.writeString(file, invalid());

        assertEquals(1, new CapabilityRuntime().serve(file.toString()));
    }
}
