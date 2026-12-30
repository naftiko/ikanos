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

import java.time.Instant;

/**
 * Callers for the tests of {@code propagation: exchange} (#1631), as an exposed adapter that
 * validated their token binds them. Shared by the consumed adapters' tests through the
 * ikanos-engine test-jar.
 */
public final class LiveCallers {

    private LiveCallers() {
    }

    /** A caller of {@code https://idp.example.com} with a token valid for an hour. */
    public static LiveCaller caller(String subject, String token) {
        return new LiveCaller(token, "https://idp.example.com", subject, "agent",
                Instant.now().plusSeconds(3600));
    }
}
