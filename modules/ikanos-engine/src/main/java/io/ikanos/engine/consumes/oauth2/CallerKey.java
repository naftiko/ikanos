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

/**
 * Whose token a {@link OAuth2TokenManager} hands out.
 *
 * <p>Today every consumed {@code oauth2} adapter uses {@code propagation: service}: one token for
 * the adapter, whoever calls, under {@link #SERVICE}. The key exists so that token exchange
 * ({@code propagation: exchange}), which caches one token per caller, needs no change to the
 * token manager's API: its key will be the caller's issuer, subject and authorized party, plus
 * the upstream scopes requested.</p>
 *
 * @param issuer          the caller token's {@code iss}, or {@code null} for {@link #SERVICE}
 * @param subject         the caller token's {@code sub}, or {@code null} for {@link #SERVICE}
 * @param authorizedParty the caller token's {@code azp} or {@code client_id}, or {@code null}
 * @param scopes          the upstream scopes requested for this caller, never {@code null}
 */
public record CallerKey(String issuer, String subject, String authorizedParty,
        List<String> scopes) {

    /** The adapter's own identity, the same for every caller ({@code propagation: service}). */
    public static final CallerKey SERVICE = new CallerKey(null, null, null, List.of());

    public CallerKey {
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }

    /** @return {@code true} for {@link #SERVICE} */
    public boolean isService() {
        return issuer == null && subject == null && authorizedParty == null && scopes.isEmpty();
    }
}
