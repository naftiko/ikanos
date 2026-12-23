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
package io.ikanos.spec.util;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledOnOs;
import org.junit.jupiter.api.condition.OS;
import org.junit.jupiter.api.io.TempDir;
import tools.jackson.core.exc.StreamReadException;

class SpecDocumentsTest {

    private static byte[] yaml(String text) {
        return text.getBytes(StandardCharsets.UTF_8);
    }

    /** The "billion laughs" document: ten aliases per level, nine levels. */
    public static String billionLaughs() {
        StringBuilder text = new StringBuilder("a: &a [\"lol\",\"lol\",\"lol\",\"lol\",\"lol\"]\n");
        for (char level = 'b'; level <= 'j'; level++) {
            char previous = (char) (level - 1);
            text.append(level).append(": &").append(level).append(" [");
            for (int i = 0; i < 10; i++) {
                text.append(i == 0 ? "" : ",").append('*').append(previous);
            }
            text.append("]\n");
        }
        return text.toString();
    }

    /** A document whose value nests {@code levels} flow sequences. */
    public static String nested(int levels) {
        return "a: " + "[".repeat(levels) + "]".repeat(levels) + "\n";
    }

    @Test
    void checkShouldReturnContentWithinTheLimits() {
        byte[] content = yaml("a: 1\nb:\n  - x\n  - y\n");

        assertSame(content, SpecDocuments.check(content, "capability.yml"));
    }

    @Test
    void checkShouldAcceptAnAnchorThatNoAliasUses() {
        byte[] content = yaml("a: &base\n  x: 1\n");

        assertSame(content, SpecDocuments.check(content, "capability.yml"));
    }

    @Test
    void checkShouldNameTheDocumentTheAliasAndItsLocation() {
        StreamReadException error = assertThrows(StreamReadException.class,
                () -> SpecDocuments.check(yaml("a: &base\n  x: 1\nb: *base\n"), "capability.yml"));

        assertTrue(error.getMessage().startsWith("capability.yml: YAML alias '*base' is not"
                + " supported"), error.getMessage());
        assertTrue(error.getMessage().contains("line: 3, column: 4"), error.getMessage());
    }

    @Test
    void checkShouldFindAnAliasInASequenceAndAMergeKey() {
        assertThrows(StreamReadException.class,
                () -> SpecDocuments.check(yaml("a: &x 1\nb:\n  - *x\n"), "capability.yml"));
        assertThrows(StreamReadException.class, () -> SpecDocuments.check(
                yaml("a: &m\n  x: 1\nb:\n  <<: *m\n  y: 2\n"), "capability.yml"));
    }

    @Test
    void checkShouldRefuseTheBillionLaughsAtItsFirstAlias() {
        StreamReadException error = assertThrows(StreamReadException.class,
                () -> SpecDocuments.check(yaml(billionLaughs()), "bomb.yml"));

        assertTrue(error.getMessage().startsWith("bomb.yml: YAML alias '*a'"), error.getMessage());
        assertFalse(error.getMessage().contains("lol"), error.getMessage());
    }

    @Test
    void checkShouldAcceptTheDeepestNestingAllowed() {
        // the root mapping is the first level
        byte[] content = yaml(nested(SpecDocuments.MAX_NESTING_DEPTH - 1));

        assertSame(content, SpecDocuments.check(content, "capability.yml"));
    }

    @Test
    void checkShouldRefuseADocumentNestedTooDeep() {
        StreamReadException error = assertThrows(StreamReadException.class,
                () -> SpecDocuments.check(yaml(nested(SpecDocuments.MAX_NESTING_DEPTH)),
                        "deep.yml"));

        assertTrue(error.getMessage().startsWith("deep.yml: the document nests mappings and"
                + " lists deeper than 100 levels"), error.getMessage());
        assertTrue(error.getMessage().contains("line: 1"), error.getMessage());
        assertFalse(error.getMessage().contains("[[["), error.getMessage());
    }

    @Test
    void checkJsonShouldRefuseADocumentNestedTooDeep() {
        String json = "{\"a\":" + "[".repeat(200) + "]".repeat(200) + "}";

        StreamReadException error = assertThrows(StreamReadException.class,
                () -> SpecDocuments.checkJson(yaml(json), "deep.json"));

        assertTrue(error.getMessage().startsWith("deep.json: the document nests"),
                error.getMessage());
        assertFalse(error.getMessage().contains("[[["), error.getMessage());
    }

    @Test
    void checkShouldNameAMalformedDocumentWithoutQuotingIt() {
        StreamReadException yaml = assertThrows(StreamReadException.class,
                () -> SpecDocuments.check(yaml("a: 1\ntoken: \"s3cr3t-value\n"), "a.yml"));
        StreamReadException json = assertThrows(StreamReadException.class,
                () -> SpecDocuments.checkJson(yaml("{\"token\": s3cr3t}"), "a.json"));

        assertTrue(yaml.getMessage().startsWith("a.yml: the document is not well-formed YAML"
                + " (line: "), yaml.getMessage());
        assertTrue(json.getMessage().startsWith("a.json: the document is not well-formed JSON"
                + " (line: 1"), json.getMessage());
        assertFalse(yaml.getMessage().contains("s3cr3t"), yaml.getMessage());
        assertFalse(json.getMessage().contains("s3cr3t"), json.getMessage());
    }

    @Test
    void looksLikeJsonShouldSkipAByteOrderMarkAndWhiteSpace() {
        assertTrue(SpecDocuments.looksLikeJson(yaml("\uFEFF \n\t{\"a\": 1}")));
        assertTrue(SpecDocuments.looksLikeJson(yaml("[1]")));
        assertFalse(SpecDocuments.looksLikeJson(yaml("a: {b: 1}")));
        assertFalse(SpecDocuments.looksLikeJson(yaml("  ")));
    }

    @Test
    void checkJsonShouldReadJsonIndentedWithTabs() {
        byte[] content = yaml("{\n\t\"a\": [\n\t\t1\n\t]\n}\n");

        assertSame(content, SpecDocuments.checkJson(content, "bindings.json"));
    }

    @Test
    void checkShouldRefuseAnOversizedDocumentWithoutQuotingIt() {
        byte[] content = yaml("a: \"" + "x".repeat(SpecDocuments.MAX_DOCUMENT_BYTES) + "\"\n");

        StreamReadException error = assertThrows(StreamReadException.class,
                () -> SpecDocuments.check(content, "large.yml"));

        assertTrue(error.getMessage().startsWith("large.yml: the document is " + content.length
                + " bytes, over the 3145728-byte limit"), error.getMessage());
        assertFalse(error.getMessage().contains("xxx"), error.getMessage());
    }

    @Test
    void checkShouldAcceptALargerDocumentUnderItsOwnLimit() {
        byte[] content = yaml("a: \"" + "x".repeat(SpecDocuments.MAX_DOCUMENT_BYTES) + "\"\n");

        assertSame(content, SpecDocuments.check(content, "contract.yml", 16L * 1024 * 1024));
    }

    @Test
    void readShouldRefuseAnOversizedFileBeforeReadingIt(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("large.yml");
        Files.write(file, new byte[SpecDocuments.MAX_DOCUMENT_BYTES + 1]);

        StreamReadException error = assertThrows(StreamReadException.class,
                () -> SpecDocuments.read(file));

        assertTrue(error.getMessage().startsWith(file + ": the document is"), error.getMessage());
    }

    @Test
    @EnabledOnOs({OS.LINUX, OS.MAC})
    void readShouldStopReadingAFileThatReportsNoSize() {
        // a device reports a size of 0 and never ends
        StreamReadException error = assertThrows(StreamReadException.class,
                () -> SpecDocuments.read(Path.of("/dev/zero")));

        assertTrue(error.getMessage().startsWith("/dev/zero: the document is larger than"),
                error.getMessage());
    }

    @Test
    void readShouldRefuseAnOversizedStream() {
        ByteArrayInputStream in = new ByteArrayInputStream(
                new byte[SpecDocuments.MAX_DOCUMENT_BYTES + 1]);

        StreamReadException error = assertThrows(StreamReadException.class,
                () -> SpecDocuments.read(in, "/large.yml"));

        assertTrue(error.getMessage().startsWith("/large.yml: the document is larger than"),
                error.getMessage());
    }

    @Test
    void readShouldAcceptEveryShippedExample() throws IOException {
        Path examples = Path.of("src/main/resources/schemas/examples");
        try (Stream<Path> files = Files.list(examples)) {
            for (Path file : files.filter(f -> f.toString().endsWith(".yml")).toList()) {
                SpecDocuments.read(file);
            }
        }
    }
}
