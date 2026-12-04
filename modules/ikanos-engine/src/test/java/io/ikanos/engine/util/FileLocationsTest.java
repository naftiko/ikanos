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
package io.ikanos.engine.util;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Unit tests for {@link FileLocations}.
 */
class FileLocationsTest {

    private static final Path WORKING_DIRECTORY = Path.of(System.getProperty("user.dir"));

    @TempDir
    Path tempDir;

    @Test
    void toPathShouldResolveARelativeLocationAgainstTheWorkingDirectory() {
        assertEquals(WORKING_DIRECTORY.resolve("shared/views/manifest"),
                FileLocations.toPath("file:///./shared/views/manifest"));
    }

    @Test
    void toPathShouldResolveTheShortRelativeFormAgainstTheWorkingDirectory() {
        assertEquals(WORKING_DIRECTORY.resolve("shared/secrets.yaml"),
                FileLocations.toPath("file://./shared/secrets.yaml"));
    }

    @Test
    void toPathShouldNameAnAbsoluteLocationDirectly() {
        assertEquals(tempDir, FileLocations.toPath(tempDir.toUri().toString()));
    }

    @Test
    void toPathShouldRefuseALocationThatIsNotAFileUri() {
        assertThrows(IllegalArgumentException.class,
                () -> FileLocations.toPath("https://example.com/views"));
    }
}
