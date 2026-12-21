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
package io.ikanos.spec.consumes.kafka;

import com.fasterxml.jackson.annotation.JsonInclude;

/**
 * The SASL authentication of a consumed Kafka adapter: a {@code mechanism} with a user name and
 * a password, both usually templates of bindings.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
public class KafkaAuthenticationSpec {

    /** The SASL mechanisms: PLAIN, which sends the password, so only over TLS. */
    public static final String PLAIN = "PLAIN";
    public static final String SCRAM_SHA_256 = "SCRAM-SHA-256";
    public static final String SCRAM_SHA_512 = "SCRAM-SHA-512";

    private volatile String mechanism;
    private volatile String username;
    private volatile String password;

    public KafkaAuthenticationSpec() {}

    public KafkaAuthenticationSpec(String mechanism, String username, String password) {
        this.mechanism = mechanism;
        this.username = username;
        this.password = password;
    }

    /** @return {@value #PLAIN}, {@value #SCRAM_SHA_256} or {@value #SCRAM_SHA_512} */
    public String getMechanism() { return mechanism; }
    public void setMechanism(String mechanism) { this.mechanism = mechanism; }

    public String getUsername() { return username; }
    public void setUsername(String username) { this.username = username; }

    public String getPassword() { return password; }
    public void setPassword(String password) { this.password = password; }
}
