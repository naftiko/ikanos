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
import static org.junit.jupiter.api.Assertions.assertNull;
import java.io.IOException;
import java.net.ConnectException;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.Test;
import org.restlet.data.Status;

/** The TLS outcome {@link HttpInvocation} counts for a call of an {@code mtls} adapter (#379). */
class HttpInvocationMtlsOutcomeTest {

    @Test
    void mtlsOutcomeShouldBeOkWhenTheApiAnswered() {
        assertEquals("ok", HttpInvocation.mtlsOutcome(Status.CLIENT_ERROR_FORBIDDEN));
    }

    @Test
    void mtlsOutcomeShouldBeAHandshakeFailureWhenTheConnectorFailedOnTls() {
        Status status = new Status(Status.CONNECTOR_ERROR_COMMUNICATION,
                new IOException("closed", new SSLHandshakeException("certificate_required")));

        assertEquals("handshake_failure", HttpInvocation.mtlsOutcome(status));
    }

    @Test
    void mtlsOutcomeShouldBeAConnectionFailureForAConnectorErrorThatIsNotTls() {
        Status status = new Status(Status.CONNECTOR_ERROR_CONNECTION,
                new ConnectException("Connection refused"));

        assertEquals("connection_failure", HttpInvocation.mtlsOutcome(status));
    }

    @Test
    void mtlsOutcomeShouldBeNullWithoutAStatus() {
        assertNull(HttpInvocation.mtlsOutcome(null));
    }
}
