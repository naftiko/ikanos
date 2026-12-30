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
 * <p>With {@code propagation: service}, the default: one token for the adapter, whoever calls,
 * under {@link #SERVICE}. With {@code propagation: exchange} (#1631), one per token a caller came
 * with: two callers, or two tokens of one caller, never share one.</p>
 *
 * @param issuer          the caller token's {@code iss}, or {@code null} for {@link #SERVICE}
 * @param subject         the caller token's {@code sub}, or {@code null} for {@link #SERVICE}
 * @param authorizedParty the caller token's {@code azp}, {@code client_id} or {@code appid}, or
 *        {@code null}
 * @param scopes          the upstream scopes requested for this caller, never {@code null}
 * @param tokenDigest     the SHA-256 digest of the caller's token, or {@code null} for
 *                        {@link #SERVICE}
 */
public record CallerKey(String issuer, String subject, String authorizedParty,
        List<String> scopes, String tokenDigest) {

    /** The adapter's own identity, the same for every caller ({@code propagation: service}). */
    public static final CallerKey SERVICE = new CallerKey(null, null, null, List.of(), null);

    public CallerKey {
        scopes = scopes == null ? List.of() : List.copyOf(scopes);
    }

    /** Never the digest, nor who the caller is: a key may end in a message. */
    @Override
    public String toString() {
        return isService() ? "CallerKey[service]" : "CallerKey[caller]";
    }

    /** @return {@code true} for {@link #SERVICE} */
    public boolean isService() {
        return issuer == null && subject == null && authorizedParty == null && scopes.isEmpty()
                && tokenDigest == null;
    }
}
