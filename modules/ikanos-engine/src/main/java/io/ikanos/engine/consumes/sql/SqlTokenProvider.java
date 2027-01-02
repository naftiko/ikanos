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

/**
 * Cloud login of the {@code sql} adapter: gets the short-lived tokens that a managed database
 * accepts in place of a password ({@code connection.authentication}).
 *
 * <p>The engine holds no cloud library. Each cloud has an optional module with one provider, found
 * with {@link java.util.ServiceLoader}, so a deployment only loads the one it uses.</p>
 */
public interface SqlTokenProvider {

    /** @return the {@code authentication.type} this provider serves */
    String type();

    /**
     * Check, when the capability loads, that a token can be asked for this database. Nothing is
     * sent and no credential is read.
     *
     * @throws IllegalArgumentException when it cannot; the message continues
     *     {@code consumes type sql '<namespace>' connection.authentication <type>}
     */
    void check(SqlTokenRequest request);

    /**
     * Get ready to give tokens, when the adapter starts. No credential is required yet: a cloud
     * that does not answer only fails the logins that need it.
     */
    SqlTokenSource open(SqlTokenRequest request);
}
