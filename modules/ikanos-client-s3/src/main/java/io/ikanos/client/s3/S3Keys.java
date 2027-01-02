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
package io.ikanos.client.s3;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import io.ikanos.engine.util.Resolver;

/**
 * Renders the object key of a {@code type: s3} resource from the call parameters.
 *
 * <p>A placeholder value names one object, never another prefix: it may not be empty, hold
 * {@code /}, {@code \} or a control character, or be {@code .} or {@code ..}. The rendered key
 * is at most 1,024 UTF-8 bytes (the S3 limit), does not start with {@code /}, and is empty only
 * for a {@code list} prefix. No message quotes a value.</p>
 */
final class S3Keys {

    /** Longest key S3 accepts, in UTF-8 bytes. */
    static final int MAX_KEY_BYTES = 1024;

    private S3Keys() {
    }

    /**
     * @param where the operation, for messages ({@code namespace.operation})
     * @param template the key template as declared
     * @param parameters the call parameters
     * @param prefix whether the key is a {@code list} prefix, which may be empty
     * @return the rendered key
     * @throws IllegalArgumentException when a placeholder has no value or a refused one, or the
     *         rendered key is refused
     */
    static String render(String where, String template, Map<String, Object> parameters,
            boolean prefix) {
        String declared = template != null ? template : "";
        List<String> missing = Resolver.missingVariables(declared, parameters);
        if (!missing.isEmpty()) {
            throw new IllegalArgumentException("Unresolved template parameters in the key of "
                    + where + ": " + missing);
        }
        String key = Resolver.resolveMustacheTemplate(declared, parameters,
                value -> checkValue(where, value));
        if (key == null) {
            key = "";
        }
        if (key.isEmpty() && !prefix) {
            throw new IllegalArgumentException("The key of " + where + " is empty");
        }
        if (key.startsWith("/")) {
            throw new IllegalArgumentException("The key of " + where + " starts with '/'");
        }
        if (key.getBytes(StandardCharsets.UTF_8).length > MAX_KEY_BYTES) {
            throw new IllegalArgumentException("The key of " + where + " is longer than "
                    + MAX_KEY_BYTES + " bytes");
        }
        return key;
    }

    /**
     * @return the value unchanged
     * @throws IllegalArgumentException for a value that could name another prefix or break the
     *         request
     */
    static String checkValue(String where, String value) {
        if (value == null || value.isEmpty()) {
            throw new IllegalArgumentException("A key parameter of " + where + " is empty");
        }
        if (".".equals(value) || "..".equals(value)) {
            throw new IllegalArgumentException("A key parameter of " + where
                    + " is '.' or '..'");
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '/' || c == '\\') {
                throw new IllegalArgumentException("A key parameter of " + where
                        + " holds '/' or '\\': write the levels of the key in its template");
            }
            if (Character.isISOControl(c)) {
                throw new IllegalArgumentException("A key parameter of " + where
                        + " holds a control character");
            }
        }
        return value;
    }
}
