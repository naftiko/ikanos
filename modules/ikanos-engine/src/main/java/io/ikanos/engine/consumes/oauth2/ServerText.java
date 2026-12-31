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
package io.ikanos.engine.consumes.oauth2;

import java.util.List;
import java.util.stream.Collectors;

/**
 * Text an authorization server, an identity provider or an API wrote, made fit for a log or a
 * terminal: it cannot forge a line, move the cursor or flood them.
 */
final class ServerText {

    private static final int MAX_LISTED = 10;
    private static final int MAX_NAME = 64;
    private static final int MAX_LINE = 1000;

    private ServerText() {
    }

    /** {@code text} as printable ASCII, cut after {@code max} characters. */
    static String printable(String text, int max) {
        String clean = (text.length() <= max ? text : text.substring(0, max))
                .replaceAll("[^\\x20-\\x7E]", "?");
        return text.length() <= max ? clean : clean + "...";
    }

    /** A list of names, such as client authentication methods: the first ones, each printable. */
    static String list(List<String> names) {
        return names.stream().limit(MAX_LISTED).map(name -> printable(name, MAX_NAME))
                .collect(Collectors.joining(", ", "[", names.size() > MAX_LISTED ? ", ...]" : "]"));
    }

    /** On one line, bounded and without control characters, for a message that quotes such a text. */
    static String line(String message) {
        String text = message.length() <= MAX_LINE ? message
                : message.substring(0, MAX_LINE) + "...";
        return text.replaceAll("[\\p{Cc}\\p{Cf}\\u2028\\u2029]", "?");
    }
}
