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

/**
 * The line handling of a {@code delimited} dialect that Jackson CSV has no option for (#74):
 * lines skipped before the header ({@code skipLines}), and comment lines that start with any
 * character ({@code comment}; Jackson only knows {@code #}).
 */
final class DelimitedLines {

    private DelimitedLines() {}

    /**
     * Drop the first {@code skipLines} lines, then each line that starts with {@code comment}
     * where a row starts: a line break inside a quoted value does not start a row, so a value
     * that holds a line starting with the comment character is kept.
     *
     * @param text      the delimited text
     * @param skipLines the number of physical lines to drop first
     * @param comment   the comment character, or {@code null}
     * @param quote     the quote character, or {@code null} when quoting is off
     * @param escape    the escape character inside quoted values, or {@code null}
     * @return the text to parse
     */
    static String prepare(String text, int skipLines, Character comment, Character quote,
            Character escape) {
        int start = 0;
        for (int skipped = 0; skipped < skipLines && start < text.length(); skipped++) {
            int end = text.indexOf('\n', start);
            start = end < 0 ? text.length() : end + 1;
        }
        String rest = text.substring(start);
        if (comment == null) {
            return rest;
        }
        StringBuilder out = new StringBuilder(rest.length());
        boolean quoted = false;
        boolean rowStart = true;
        int i = 0;
        while (i < rest.length()) {
            char c = rest.charAt(i);
            if (rowStart && !quoted && c == comment) {
                int end = rest.indexOf('\n', i);
                i = end < 0 ? rest.length() : end + 1;
                continue;
            }
            rowStart = false;
            out.append(c);
            if (quoted && escape != null && c == escape && i + 1 < rest.length()) {
                out.append(rest.charAt(++i));
            } else if (quote != null && c == quote) {
                quoted = !quoted;
            } else if (c == '\n' && !quoted) {
                rowStart = true;
            }
            i++;
        }
        return out.toString();
    }
}
