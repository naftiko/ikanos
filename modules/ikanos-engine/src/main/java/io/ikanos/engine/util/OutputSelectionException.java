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
 * An output with {@code select: single} whose mapping matched no element, or several (#1104).
 * The message names neither the mapping nor the response, so an adapter can give it to the
 * caller: an MCP tool as an error result, a REST operation with {@code 404} when nothing matched.
 */
public class OutputSelectionException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    private final int matches;

    public OutputSelectionException(int matches) {
        super(matches == 0 ? "No result matches the request"
                : matches + " results match the request where one is expected");
        this.matches = matches;
    }

    /**
     * @return how many elements the mapping matched: 0, or more than 1
     */
    public int getMatches() {
        return matches;
    }
}
