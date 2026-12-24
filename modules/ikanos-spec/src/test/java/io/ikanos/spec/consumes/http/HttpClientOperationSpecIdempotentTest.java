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
package io.ikanos.spec.consumes.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.ikanos.spec.util.IkanosMappers;
import tools.jackson.databind.ObjectMapper;

/**
 * Whether a consumed HTTP operation may be sent again after a restart cut it off (#1520): its
 * {@code idempotent} when declared, else its method per RFC 9110.
 */
public class HttpClientOperationSpecIdempotentTest {

    private final ObjectMapper mapper = IkanosMappers.lenientYaml();

    @ParameterizedTest
    @CsvSource({"GET, true", "HEAD, true", "OPTIONS, true", "PUT, true", "DELETE, true",
        "POST, false", "PATCH, false", "get, true"})
    void effectiveIdempotentShouldFollowTheMethodWhenNotDeclared(String method, boolean expected) {
        HttpClientOperationSpec operation = new HttpClientOperationSpec(null, method, "op", null);
        assertEquals(expected, operation.effectiveIdempotent());
    }

    @Test
    void isIdempotentMethodShouldRefuseNoMethod() {
        assertFalse(HttpClientOperationSpec.isIdempotentMethod(null));
    }

    @Test
    void effectiveIdempotentShouldDefaultToGetWithoutAMethod() {
        assertTrue(new HttpClientOperationSpec().effectiveIdempotent());
    }

    @Test
    void effectiveIdempotentShouldTakeTheDeclaredValueOverTheMethod() {
        HttpClientOperationSpec post = new HttpClientOperationSpec(null, "POST", "book", null);
        post.setIdempotent(true);
        HttpClientOperationSpec delete =
                new HttpClientOperationSpec(null, "DELETE", "cancel", null);
        delete.setIdempotent(false);

        assertTrue(post.effectiveIdempotent());
        assertFalse(delete.effectiveIdempotent());
    }

    @Test
    void deserializeShouldBindIdempotentAndSerializeItOnlyWhenDeclared() throws Exception {
        HttpClientOperationSpec declared = mapper.readValue(
                "method: POST\nname: book-slot\nidempotent: true\n",
                HttpClientOperationSpec.class);
        HttpClientOperationSpec undeclared = mapper.readValue(
                "method: POST\nname: book-slot\n", HttpClientOperationSpec.class);

        assertEquals(Boolean.TRUE, declared.getIdempotent());
        assertTrue(mapper.writeValueAsString(declared).contains("idempotent: true"));
        assertNull(undeclared.getIdempotent());
        assertFalse(mapper.writeValueAsString(undeclared).contains("idempotent"));
    }
}
