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
/**
 * The JDBC store of the durable engine: the seven storage interfaces over SQL, in an embedded H2
 * file for the {@code local} durability mode, or in a PostgreSQL database that several replicas
 * share for the {@code distributed} mode. Both use the same tables; {@link
 * io.ikanos.durable.store.jdbc.JdbcDialect} holds the SQL that differs.
 */
package io.ikanos.durable.store.jdbc;
