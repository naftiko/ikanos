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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.spec.scripting.OperationStepScriptSpec;

/** The script no-I/O rule of event flows (plan item 23). */
class EventScriptsTest {

    @TempDir
    Path scripts;

    private OperationStepScriptSpec script(String language, String file, String source)
            throws IOException {
        Files.writeString(scripts.resolve(file), source);
        return new OperationStepScriptSpec("compute", language, null, file);
    }

    private String location() {
        return scripts.toUri().toString();
    }

    @Test
    void firstReadShouldNameTheClockOrRandomnessAScriptReads() throws IOException {
        assertEquals("Date.now()", EventScripts.firstRead(script("javascript", "a.js",
                "const at = Date.now();\nresult = { at };"), location()));
        assertEquals("Math.random()", EventScripts.firstRead(script("javascript", "b.js",
                "result = Math.random() > 0.5;"), location()));
        assertEquals("the random module", EventScripts.firstRead(script("python", "c.py",
                "import random\nresult = random.choice(items)"), location()));
        assertEquals("the current date or time", EventScripts.firstRead(script("python",
                "d.py", "from datetime import datetime\nresult = datetime.now()"), location()));
        assertEquals("the system clock", EventScripts.firstRead(script("groovy", "e.groovy",
                "return System.currentTimeMillis()"), location()));
    }

    @Test
    void firstReadShouldFindNothingInAScriptThatComputesFromItsInputs() throws IOException {
        assertNull(EventScripts.firstRead(script("javascript", "pure.js",
                "result = items.map(item => item.weight).reduce((a, b) => a + b, 0);"),
                location()));
        assertNull(EventScripts.firstRead(script("python", "pure.py",
                "result = sum(item['weight'] for item in items)"), location()));
    }

    @Test
    void firstReadShouldNotReadAScriptItCannotReachSafely() throws IOException {
        OperationStepScriptSpec outside = new OperationStepScriptSpec("compute", "javascript",
                location(), "../elsewhere.js");
        Files.writeString(scripts.getParent().resolve("elsewhere.js"), "Date.now()");
        assertNull(EventScripts.firstRead(outside, null), "outside its location");
        assertNull(EventScripts.firstRead(new OperationStepScriptSpec("compute", "javascript",
                "https://example.com/scripts", "a.js"), null), "not a local location");
        assertNull(EventScripts.firstRead(new OperationStepScriptSpec("compute", "javascript",
                location(), "missing.js"), null), "missing");
    }

    @Test
    void checkShouldWarnOnAScriptStepOfAnEventFlowWithItsDefaultLocation() throws IOException {
        List<String> warnings = new ArrayList<>();
        EventScripts.check(List.of(script("javascript", "f.js", "result = new Date();")),
                "flow 'voyages.track'", location(), null, warnings);

        assertEquals(1, warnings.size(), warnings.toString());
        assertTrue(warnings.get(0).startsWith("The script of step 'compute' of flow"
                + " 'voyages.track', which starts on events, reads new Date()"), warnings.get(0));
    }

    @Test
    void firstReadShouldUseTheDefaultLanguageOfAStepWithNone() throws IOException {
        Files.writeString(scripts.resolve("g.js"), "result = Date.now();");
        OperationStepScriptSpec script = new OperationStepScriptSpec("compute", null, null,
                "g.js");

        assertNull(EventScripts.firstRead(script, location(), null), "no language at all");
        assertEquals("Date.now()", EventScripts.firstRead(script, location(), "javascript"));
    }

    @Test
    void firstReadShouldResolveALocationRelativeToTheWorkingDirectory() throws IOException {
        Path working = Path.of(System.getProperty("user.dir"));
        Path relative = Files.createTempDirectory(working.resolve("target"), "event-scripts");
        try {
            Files.writeString(relative.resolve("h.js"), "result = Math.random();");
            String name = working.relativize(relative).toString().replace('\\', '/');
            OperationStepScriptSpec script = new OperationStepScriptSpec("compute",
                    "javascript", null, "h.js");

            assertEquals("Math.random()", EventScripts.firstRead(script, "file:///./" + name));
            assertEquals("Math.random()", EventScripts.firstRead(script, "file://./" + name));
        } finally {
            Files.deleteIfExists(relative.resolve("h.js"));
            Files.deleteIfExists(relative);
        }
    }
}
