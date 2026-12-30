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
package io.ikanos.engine.consumes.sql;

/** The tokens of one started {@code sql} adapter. Closed when the adapter stops. */
public interface SqlTokenSource extends AutoCloseable {

    /**
     * Get the token of one login. The pool asks for it right before each new connection, on its
     * own thread, so calls that hold a connection never wait for it.
     *
     * @return a token that stays valid for the time of a login at least; one still valid may be
     *     returned again, and is renewed before it expires
     * @throws SqlTokenException when there is no token to give
     */
    String token() throws SqlTokenException;

    @Override
    void close();
}
