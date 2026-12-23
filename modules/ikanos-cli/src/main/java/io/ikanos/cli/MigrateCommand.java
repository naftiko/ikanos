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

import java.io.IOException;
import java.io.PrintWriter;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.SpecDocuments;
import picocli.CommandLine.Command;
import picocli.CommandLine.Model.CommandSpec;
import picocli.CommandLine.Option;
import picocli.CommandLine.Parameters;
import picocli.CommandLine.Spec;

import io.ikanos.validation.StepsMigrator;
/**
 * {@code ikanos migrate}: rewrites capability documents written before steps became a list.
 *
 * <p>See {@link StepsMigrator} for what changes. Files are rewritten in place; with
 * {@code --dry-run} they are only listed, and the command exits with {@code 1} when one needs a
 * change, so it can guard a build.</p>
 */
@Command(
    name = "migrate",
    mixinStandardHelpOptions = true,
    description = "Rewrite capability documents to the current format: 'steps' as a list of named"
            + " steps, and 'what' instead of 'call' in a call step. Comments and layout are kept."
)
public class MigrateCommand implements Callable<Integer> {

    @Parameters(arity = "1..*", paramLabel = "PATH",
            description = "Capability files, or directories searched for .yml, .yaml and .json"
                    + " files")
    private List<Path> paths;

    @Option(names = "--dry-run",
            description = "List the files that need a change without writing them; exit with 1"
                    + " when there is one")
    private boolean dryRun;

    @Spec
    private CommandSpec spec;

    @Override
    public Integer call() {
        PrintWriter out = spec.commandLine().getOut();
        PrintWriter err = spec.commandLine().getErr();
        List<Path> files = new ArrayList<>();
        for (Path path : paths) {
            if (!Files.exists(path)) {
                err.println("Not found: " + path);
                return 2;
            }
            try {
                files.addAll(documents(path));
            } catch (IOException e) {
                err.println("Cannot read " + path + ": " + e.getMessage());
                return 2;
            }
        }
        int changed = 0;
        int failed = 0;
        for (Path file : files) {
            try {
                String text;
                String migrated;
                List<String> left;
                try {
                    // Read up to the size limit of an Ikanos document, never past it, and
                    // fail on bytes that are not UTF-8 rather than rewrite them
                    text = StandardCharsets.UTF_8.newDecoder()
                            .decode(ByteBuffer.wrap(SpecDocuments.readWithinSize(file)))
                            .toString();
                    migrated = migrate(file, text);
                    // A form the text rewrite does not handle (a flow-style 'steps: {...}', a
                    // step written as a '{...}' map over several lines) is reported, not passed
                    // over.
                    left = remaining(file, migrated);
                } catch (RuntimeException e) {
                    // Not a document that can be read (a template, a broken fixture): nothing
                    // in it can be migrated or checked, so it is skipped with a warning.
                    err.println("Skipped " + file + ": not valid YAML or JSON ("
                            + e.getMessage() + ")");
                    continue;
                }
                if (!left.isEmpty()) {
                    err.println("Cannot migrate " + file + " fully: rewrite "
                            + String.join(", ", left) + " by hand ('steps' as a list of named"
                            + " steps, 'what' instead of 'call').");
                    failed++;
                }
                if (!migrated.equals(text)) {
                    changed++;
                    if (dryRun) {
                        out.println("Needs migration: " + file);
                    } else {
                        Files.writeString(file, migrated, StandardCharsets.UTF_8);
                        out.println("Migrated: " + file);
                    }
                }
            } catch (IOException | RuntimeException e) {
                // Keep going: one unreadable file should not leave the others unmigrated.
                err.println("Cannot migrate " + file + ": " + e.getMessage());
                failed++;
            }
        }
        if (changed == 0 && failed == 0) {
            out.println("Nothing to migrate in " + files.size() + " file(s).");
        }
        if (failed > 0) {
            return 2;
        }
        return dryRun && changed > 0 ? 1 : 0;
    }

    static String migrate(Path file, String text) {
        // Within the limits of every Ikanos document, or skipped as one that cannot be read
        if (file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json")) {
            SpecDocuments.checkJson(text.getBytes(StandardCharsets.UTF_8), file.toString());
            return StepsMigrator.migrateJson(text);
        }
        SpecDocuments.check(text, file.toString());
        return StepsMigrator.migrateYaml(text);
    }

    /** The {@code steps} still in the earlier form once {@code migrated} is read back. */
    static List<String> remaining(Path file, String migrated) {
        boolean json = file.getFileName().toString().toLowerCase(Locale.ROOT).endsWith(".json");
        return StepsMigrator.findEarlierForms(json
                ? IkanosMappers.json().readTree(migrated)
                : IkanosMappers.yaml().readTree(migrated));
    }

    private static List<Path> documents(Path path) throws IOException {
        if (!Files.isDirectory(path)) {
            return List.of(path);
        }
        try (Stream<Path> walk = Files.walk(path)) {
            return walk.filter(Files::isRegularFile)
                    .filter(MigrateCommand::isDocument)
                    .sorted()
                    .toList();
        }
    }

    private static boolean isDocument(Path file) {
        String name = file.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".yml") || name.endsWith(".yaml") || name.endsWith(".json");
    }
}
