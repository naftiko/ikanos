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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.engine.consumes.oauth2.OAuth2Login.Registration;
import io.ikanos.spec.consumes.http.ConsumedOAuth2AuthenticationSpec;

/** The stored login (#1336), and when the engine refuses it. */
class OAuth2LoginTest {

    private static final String ISSUER = "https://idp.example.com";

    private static ConsumedOAuth2AuthenticationSpec spec(String issuer, String clientId) {
        ConsumedOAuth2AuthenticationSpec spec = new ConsumedOAuth2AuthenticationSpec();
        spec.setGrant("authorizationCode");
        spec.setLogin("{{LOGIN}}");
        spec.setIssuer(issuer);
        spec.setClientId(clientId);
        return spec;
    }

    private static String unusable(ConsumedOAuth2AuthenticationSpec spec,
            Registration registration) {
        return OAuth2Login.unusable("crm", spec, Map.of("LOGIN", new OAuth2Login(ISSUER,
                registration, "client", null, null, "none", null, null, null, List.of(), "r3fresh",
                null, null).toJson()));
    }

    @ParameterizedTest
    @ValueSource(strings = {"", "r3fresh", "[]", "{}", "{\"refreshToken\":\"r3fresh\"}",
        "{\"issuer\":\"i\",\"registration\":\"OTHER\",\"clientId\":\"c\","
                + "\"clientAuthentication\":\"none\",\"refreshToken\":\"r3fresh\"}"})
    void parseShouldRefuseAnotherValueWithoutQuotingIt(String value) {
        String message = assertThrows(IllegalArgumentException.class,
                () -> OAuth2Login.parse(value)).getMessage();
        assertFalse(message.contains("r3fresh"), message);
    }

    @Test
    void loginShouldServeTheIssuerAndClientItWasObtainedWith() {
        assertNull(unusable(spec(ISSUER, "client"), Registration.DECLARED));
        assertNull(unusable(spec(null, null), Registration.DYNAMIC));
        assertNull(unusable(spec(null, null), Registration.METADATA_DOCUMENT));
    }

    @Test
    void loginShouldBeRefusedWhenTheIssuerChanged() {
        String message = unusable(spec("https://other.example.com", "client"),
                Registration.DECLARED);
        assertTrue(message.contains(ISSUER) && message.contains("https://other.example.com")
                && message.contains("ikanos auth login <capability file> --namespace crm"),
                message);
        assertFalse(message.contains("r3fresh"), message);
    }

    @Test
    void loginShouldBeRefusedWhenTheClientChanged() {
        assertTrue(unusable(spec(ISSUER, "new"), Registration.DECLARED)
                .contains("another client"));
        assertTrue(unusable(spec(ISSUER, "client"), Registration.DYNAMIC)
                .contains("another client"));
        assertTrue(unusable(spec(ISSUER, null), Registration.DECLARED)
                .contains("another client"));
    }
}
