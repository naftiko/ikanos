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

import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * Resolves the {@code file:} locations a capability declares, for {@code binds}, skills, static
 * MCP resources, file-based prompts and script steps alike: an absolute {@code file:///} URI
 * names the file or directory directly, and {@code file:///./<path>} (or
 * {@code file://./<path>}) is relative to the working directory of the Ikanos process, so it
 * depends on where {@code ikanos serve} is launched.
 */
public final class FileLocations {

    /** Prefix of a location relative to the working directory. */
    public static final String RELATIVE = "file:///./";

    private static final String RELATIVE_SHORT = "file://./";

    private FileLocations() {}

    /**
     * The path a location names.
     *
     * @throws IllegalArgumentException if the location is not a {@code file:} URI
     */
    public static Path toPath(String location) {
        if (location.startsWith(RELATIVE)) {
            return workingDirectory().resolve(location.substring(RELATIVE.length()));
        }
        if (location.startsWith(RELATIVE_SHORT)) {
            return workingDirectory().resolve(location.substring(RELATIVE_SHORT.length()));
        }
        URI uri = URI.create(location);
        if (!"file".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("Not a file: location: " + location);
        }
        return Paths.get(uri);
    }

    private static Path workingDirectory() {
        return Path.of(System.getProperty("user.dir"));
    }
}
