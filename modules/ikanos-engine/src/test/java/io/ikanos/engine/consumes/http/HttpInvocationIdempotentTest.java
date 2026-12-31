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
package io.ikanos.engine.consumes.http;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.restlet.Request;
import org.restlet.data.Method;

import io.ikanos.spec.consumes.http.HttpClientOperationSpec;

/**
 * Whether a prepared HTTP call may be sent again after a restart cut it off (#1520): its
 * operation's {@code idempotent}, else its method.
 */
class HttpInvocationIdempotentTest {

    @ParameterizedTest
    @CsvSource({"POST, , false", "POST, true, true", "DELETE, false, false", "PUT, , true"})
    void idempotentShouldFollowTheOperation(String method, Boolean declared, boolean expected) {
        HttpClientOperationSpec operation = new HttpClientOperationSpec(null, method, "op", null);
        operation.setIdempotent(declared);

        HttpInvocation invocation = new HttpInvocation(null, operation,
                new Request(Method.valueOf(method), "http://localhost/op"));

        assertEquals(expected, invocation.idempotent());
    }

    @ParameterizedTest
    @CsvSource({"GET, true", "OPTIONS, true", "POST, false", "PATCH, false"})
    void idempotentShouldFollowTheRequestMethodWithoutAnOperation(String method,
            boolean expected) {
        HttpInvocation invocation = new HttpInvocation(null, null,
                new Request(Method.valueOf(method), "http://localhost/op"));

        assertEquals(expected, invocation.idempotent());
    }
}
