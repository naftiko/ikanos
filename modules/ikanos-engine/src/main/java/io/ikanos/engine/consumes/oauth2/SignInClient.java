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
import io.ikanos.engine.consumes.oauth2.OAuth2Login.Registration;

/**
 * The OAuth client a user signs in with (#1336).
 *
 * @param registration    how it was chosen
 * @param id              its client ID
 * @param secret          its secret, or {@code null} for a public client or one with a private key
 * @param secretExpiresAt when the secret expires, in epoch seconds, or {@code null} for never
 * @param authentication  how it authenticates, a {@code clientAuthentication} value
 * @param scopes          the scopes it was registered with at a sign-in; empty when none were named
 */
public record SignInClient(Registration registration, String id, String secret,
        Long secretExpiresAt, String authentication, List<String> scopes) {

    public SignInClient {
        scopes = List.copyOf(scopes);
    }

    SignInClient(Registration registration, String id, String secret, Long secretExpiresAt,
            String authentication) {
        this(registration, id, secret, secretExpiresAt, authentication, List.of());
    }

    @Override
    public String toString() {
        return "SignInClient[registration=" + registration + ", id=" + id + "]";
    }
}
