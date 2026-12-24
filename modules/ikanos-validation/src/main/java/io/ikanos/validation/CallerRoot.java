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

import java.util.AbstractMap;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * The value the engine puts under {@link Templates#CALLER_ROOT} in template parameters: the
 * caller's validated identity, built by the exposed adapters from the OAuth 2.1 token (#998).
 *
 * <p>A map, so templates read it as {@code {{auth.claims.sub}}}, and a type of its own, so
 * {@link Templates#requireCallerValues} can tell it from anything else that ended up under the same
 * name, such as a step named {@code auth} or a {@code with} key: a template only reads caller
 * values from this type.</p>
 */
public final class CallerRoot extends AbstractMap<String, Object> {

    private final Map<String, Object> content;
    private final Map<String, Object> validatedClaims;

    /** @param content the root's entries, such as {@code claims}; copied, never changed */
    public CallerRoot(Map<String, Object> content) {
        this(content, null);
    }

    /**
     * @param content the root's entries, such as {@code claims}; copied, never changed. An
     *        entry whose key or value is {@code null} is left out (#1556)
     * @param validatedClaims the claims as the token carries them, which {@link #validatedClaims}
     *        returns, or {@code null}; copied, never changed. A claim whose value is {@code null},
     *        such as a JSON {@code null} in the token, is kept, as the token's claims set keeps
     *        it: access control reads a claim of that exact name as present, holding no value,
     *        rather than fall back to a nested path. A claim without a name is left out (#1556)
     */
    public CallerRoot(Map<String, Object> content, Map<String, Object> validatedClaims) {
        Map<String, Object> kept = new HashMap<>();
        content.forEach((key, value) -> {
            if (key != null && value != null) {
                kept.put(key, value);
            }
        });
        this.content = Map.copyOf(kept);
        this.validatedClaims = validatedClaims == null ? null : named(validatedClaims);
    }

    /** An unmodifiable copy of {@code claims} without a claim of {@code null} name. */
    private static Map<String, Object> named(Map<String, Object> claims) {
        Map<String, Object> kept = new LinkedHashMap<>();
        claims.forEach((key, value) -> {
            if (key != null) {
                kept.put(key, value);
            }
        });
        return Collections.unmodifiableMap(kept);
    }

    /**
     * The claims as the token carries them (a list stays a list), not as templates read them
     * ({@code claims}, where a list is one text), which access control checks; {@code null} when
     * the root was not built from validated claims. Not an entry of the map, so no template
     * reads it.
     */
    public Map<String, Object> validatedClaims() {
        return validatedClaims;
    }

    @Override
    public Set<Entry<String, Object>> entrySet() {
        return content.entrySet();
    }

    @Override
    public Object get(Object key) {
        return content.get(key);
    }
}
