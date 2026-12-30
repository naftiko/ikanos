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
 * The database a {@link SqlTokenProvider} gives tokens for, from a checked JDBC URL.
 *
 * @param driver the JDBC driver subprotocol: {@code postgresql}, {@code mysql}, {@code mariadb} or
 *     {@code sqlserver}
 * @param host the host name, in lower case
 * @param port the port, the driver's default when the URL names none
 * @param username the database user
 * @param region {@code authentication.region}, or {@code null}
 * @param service {@code authentication.service}, or {@code null}
 * @param clientId {@code authentication.clientId}, or {@code null}
 */
public record SqlTokenRequest(String driver, String host, int port, String username,
        String region, String service, String clientId) {
}
