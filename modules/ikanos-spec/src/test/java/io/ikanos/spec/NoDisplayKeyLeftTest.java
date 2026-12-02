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
package io.ikanos.spec;

import static org.junit.jupiter.api.Assertions.assertTrue;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Guards the {@code display} to {@code title} rename (#1164) where nothing else would: the Polychro
 * rule fixtures, which the capability lint excludes, the tutorial trees, the e2e features, and the
 * rule functions, where a leftover {@code info.display} read silently stops a check instead of
 * failing. A branch
 * that adds a {@code display} use and merges after the rename fails here.
 */
class NoDisplayKeyLeftTest {

    private static final Pattern DISPLAY_KEY = Pattern.compile("^\\s*-?\\s*display\\s*:");
    private static final Pattern DISPLAY_READ = Pattern.compile("\\.display\\b|\\[\"display\"]");

    @Test
    void ruleFixturesAndTutorialsShouldDeclareNoDisplayKey() throws IOException {
        List<String> found = new ArrayList<>();
        for (Path root : List.of(Path.of("src/test/resources/rules"),
                Path.of("../ikanos-docs/tutorial"),
                Path.of("../ikanos-engine/src/test/resources/tutorial"),
                Path.of("../../.github/e2e/resources/features"))) {
            collect(root, DISPLAY_KEY, found, ".yml", ".yaml");
        }

        assertTrue(found.isEmpty(), "display was renamed to title (#1164): " + found);
    }

    @Test
    void ruleFunctionsShouldReadNoDisplayField() throws IOException {
        List<String> found = new ArrayList<>();
        collect(Path.of("src/main/resources/rules/functions"), DISPLAY_READ, found, ".js");

        assertTrue(found.isEmpty(), "display was renamed to title (#1164): " + found);
    }

    private static void collect(Path root, Pattern pattern, List<String> found,
            String... extensions) throws IOException {
        assertTrue(Files.isDirectory(root), "Missing directory " + root.toAbsolutePath());
        try (Stream<Path> files = Files.walk(root)) {
            for (Path file : files.filter(Files::isRegularFile)
                    .filter(f -> Stream.of(extensions)
                            .anyMatch(e -> f.getFileName().toString().endsWith(e)))
                    .toList()) {
                List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
                for (int i = 0; i < lines.size(); i++) {
                    if (pattern.matcher(lines.get(i)).find()) {
                        found.add(file + ":" + (i + 1));
                    }
                }
            }
        }
    }
}
