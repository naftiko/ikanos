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

/**
 * How static header values are checked. The engine provides one, found with
 * {@link java.util.ServiceLoader}, that asks its own HTTP client, so the engine and
 * {@code ikanos validate} refuse exactly the values that client cannot send. Without the engine,
 * {@link RequestHeaders} applies its own grammar, which accepts only values that client can send.
 */
public interface HeaderValues {

    /**
     * @param name a standard header the engine sets through a typed property
     * @param value the value, as written
     * @return {@code null} when the value can be sent, else the reason, which names the header and
     *         never the value
     */
    String valueError(String name, String value);

    /**
     * @param value a {@code Content-Type} value
     * @return its main type and subtype, such as {@code multipart/form-data}, or {@code null}
     *         when it is not a media type
     */
    String mediaTypeName(String value);
}
