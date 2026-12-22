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
package io.ikanos.validation;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import io.ikanos.spec.scripting.OperationStepScriptSpec;

/**
 * The script no-I/O rule of event flows (plan item 23): a {@code script} step of a flow that
 * starts on events should compute from its inputs alone. The script runtimes already refuse the
 * network and the file system; what a script may still read is the clock and randomness, which
 * make its output differ from one attempt to the next (a retry, a redelivered event) though each
 * outcome is recorded once. Such a read is a warning, so the flow passes the time or the value
 * in as an input ({@code on.with: { at: "$.timestamp" }}, the event's ID).
 *
 * <p>The script's file is read when its location is a local {@code file:} URI; a script that
 * cannot be read is not checked.</p>
 */
final class EventScripts {

    /** The largest script read, in bytes: a longer one is not checked. */
    static final long MAX_SIZE = 1024 * 1024;

    /** What reads the clock, randomness or the outside world, per language, and its name. */
    private static final Map<String, Map<Pattern, String>> READS = Map.of(
            "javascript", reads(
                    "\\bDate\\.now\\s*\\(", "Date.now()",
                    "\\bnew\\s+Date\\s*\\(\\s*\\)", "new Date()",
                    "\\bMath\\.random\\s*\\(", "Math.random()",
                    "\\bperformance\\.now\\s*\\(", "performance.now()",
                    "\\bcrypto\\.(getRandomValues|randomUUID)\\b", "crypto random values",
                    "\\bfetch\\s*\\(", "fetch()",
                    "\\bXMLHttpRequest\\b", "XMLHttpRequest",
                    "\\brequire\\s*\\(\\s*['\"](fs|http|https|net|child_process)['\"]",
                    "a Node.js I/O module"),
            "python", reads(
                    "\\b(datetime|date)\\.(now|utcnow|today)\\s*\\(", "the current date or time",
                    "\\btime\\.(time|time_ns|monotonic|perf_counter)\\s*\\(", "the clock",
                    "^\\s*(import|from)\\s+random\\b", "the random module",
                    "\\buuid\\.uuid[14]\\s*\\(", "a random UUID",
                    "^\\s*(import|from)\\s+(socket|requests|urllib|http)\\b", "a network module",
                    "\\bopen\\s*\\(", "open()"),
            "groovy", reads(
                    "\\bnew\\s+Date\\s*\\(\\s*\\)", "new Date()",
                    "\\bSystem\\.(currentTimeMillis|nanoTime)\\s*\\(", "the system clock",
                    "\\b(Instant|LocalDate|LocalDateTime|OffsetDateTime|ZonedDateTime|"
                            + "LocalTime)\\.now\\s*\\(", "the current date or time",
                    "\\bMath\\.random\\s*\\(", "Math.random()",
                    "\\bnew\\s+(Secure)?Random\\s*\\(", "a random generator",
                    "\\bUUID\\.randomUUID\\s*\\(", "a random UUID",
                    "\\bnew\\s+(URL|File|Socket)\\s*\\(", "the network or a file",
                    "\\.toURL\\s*\\(", "the network"));

    /** A location relative to the working directory, as the engine's FileLocations reads it. */
    private static final String RELATIVE = "file:///./";

    private static final String RELATIVE_SHORT = "file://./";

    private EventScripts() {
    }

    private static Map<Pattern, String> reads(String... pairs) {
        Map<Pattern, String> reads = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) {
            reads.put(Pattern.compile(pairs[i], Pattern.MULTILINE), pairs[i + 1]);
        }
        return reads;
    }

    /**
     * Warns on each script step of {@code steps}, those nested included, whose script reads the
     * clock, randomness or the outside world.
     *
     * @param defaultLocation {@code management.scripting.defaultLocation}, or {@code null}
     * @param defaultLanguage {@code management.scripting.defaultLanguage}, or {@code null}
     */
    static void check(List<io.ikanos.spec.util.OperationStepSpec> steps, String where,
            String defaultLocation, String defaultLanguage, List<String> warnings) {
        for (io.ikanos.spec.util.OperationStepSpec step : steps) {
            if (step instanceof OperationStepScriptSpec script) {
                String read = firstRead(script, defaultLocation, defaultLanguage);
                if (read != null) {
                    warnings.add("The script of step '" + script.getName() + "' of " + where
                            + ", which starts on events, reads " + read + ": an attempt run again"
                            + " (a retry, an event delivered again) would compute another output."
                            + " Pass the value in as an input, such as the event's timestamp or"
                            + " ID.");
                }
            }
        }
    }

    /** {@link #firstRead(OperationStepScriptSpec, String, String)} with no default language. */
    static String firstRead(OperationStepScriptSpec script, String defaultLocation) {
        return firstRead(script, defaultLocation, null);
    }

    /**
     * What the script reads first, or {@code null} for none, or a script that does not read. The
     * step's language and location, or the defaults of {@code management.scripting}, as the
     * engine resolves them.
     */
    static String firstRead(OperationStepScriptSpec script, String defaultLocation,
            String defaultLanguage) {
        String language = script.getLanguage() != null ? script.getLanguage() : defaultLanguage;
        Map<Pattern, String> reads = language == null ? null
                : READS.get(language.toLowerCase(java.util.Locale.ROOT));
        String source = reads == null ? null : source(script, defaultLocation);
        if (source == null) {
            return null;
        }
        for (Map.Entry<Pattern, String> read : reads.entrySet()) {
            Matcher matcher = read.getKey().matcher(source);
            if (matcher.find()) {
                return read.getValue();
            }
        }
        return null;
    }

    private static String source(OperationStepScriptSpec script, String defaultLocation) {
        String location = script.getLocation() != null ? script.getLocation() : defaultLocation;
        if (location == null || script.getFile() == null || !location.startsWith("file:")) {
            return null;
        }
        try {
            Path directory = directory(location).normalize();
            Path file = directory.resolve(script.getFile()).normalize();
            if (!file.startsWith(directory) || !Files.isRegularFile(file)
                    || Files.size(file) > MAX_SIZE) {
                return null;
            }
            return Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            return null;
        }
    }

    /**
     * The directory a {@code file:} location names: {@code file:///./<dir>} and
     * {@code file://./<dir>} relative to the working directory, as the engine reads them
     * (FileLocations), any other as its URI.
     */
    static Path directory(String location) {
        if (location.startsWith(RELATIVE)) {
            return workingDirectory().resolve(location.substring(RELATIVE.length()));
        }
        if (location.startsWith(RELATIVE_SHORT)) {
            return workingDirectory().resolve(location.substring(RELATIVE_SHORT.length()));
        }
        return Path.of(URI.create(location));
    }

    private static Path workingDirectory() {
        return Path.of(System.getProperty("user.dir"));
    }
}
