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
package io.ikanos.engine.exposes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Handler;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.SSLHandshakeException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.restlet.Server;
import io.ikanos.engine.exposes.TlsTestCertificates.Identity;
import io.ikanos.spec.exposes.ServerTlsSpec;

/**
 * Unit tests for {@link TlsFailureLogger}, the logger of an HTTPS listener (#744): a record whose
 * exception chain holds an {@link javax.net.ssl.SSLException} becomes one FINE line naming the
 * exception class, and every other record goes through unchanged.
 */
class TlsFailureLoggerTest {

    private final List<LogRecord> published = new ArrayList<>();

    private Logger delegate;

    private TlsFailureLogger logger;

    @BeforeEach
    void setUp() {
        delegate = Logger.getAnonymousLogger();
        delegate.setUseParentHandlers(false);
        delegate.setLevel(Level.ALL);
        delegate.addHandler(new Handler() {
            @Override
            public void publish(LogRecord record) {
                published.add(record);
            }

            @Override
            public void flush() {}

            @Override
            public void close() {}
        });
        logger = new TlsFailureLogger(delegate);
    }

    @AfterEach
    void tearDown() {
        for (Handler handler : delegate.getHandlers()) {
            delegate.removeHandler(handler);
        }
    }

    @Test
    void tlsFailureShouldBecomeOneFineLineWithoutItsMessage() {
        SSLHandshakeException failure = new SSLHandshakeException("bytes 474554202f");
        logger.log(Level.WARNING, "Unexpected error on HTTP connection",
                new IllegalStateException("wrapped: bytes 474554202f", failure));

        assertEquals(1, published.size());
        LogRecord record = published.get(0);
        assertEquals(Level.FINE, record.getLevel());
        assertTrue(record.getMessage().endsWith(SSLHandshakeException.class.getName()),
                record.getMessage());
        assertFalse(record.getMessage().contains("474554202f"), record.getMessage());
        assertNull(record.getThrown());
    }

    @Test
    void tlsFailureShouldNotBeLoggedWhenFineIsOff() {
        delegate.setLevel(Level.INFO);

        logger.log(Level.WARNING, "Unexpected error on HTTP connection",
                new SSLHandshakeException("bytes"));

        assertTrue(published.isEmpty());
    }

    @Test
    void otherRecordsShouldGoThroughUnchanged() {
        IOException reset = new IOException("Connection reset");
        logger.log(Level.WARNING, "Unexpected error on HTTP connection", reset);
        logger.info("Starting the server");

        assertEquals(2, published.size());
        assertEquals(Level.WARNING, published.get(0).getLevel());
        assertSame(reset, published.get(0).getThrown());
        assertEquals("Starting the server", published.get(1).getMessage());
    }

    @Test
    void tlsFailureShouldBeFoundInACyclicCauseChain() {
        RuntimeException outer = new RuntimeException("outer");
        RuntimeException inner = new RuntimeException("inner", outer);
        outer.initCause(inner);

        assertNull(TlsFailureLogger.tlsFailure(outer));
        assertInstanceOf(SSLHandshakeException.class, TlsFailureLogger.tlsFailure(
                new RuntimeException(new SSLHandshakeException("x"))));
    }

    @Test
    void createServerShouldLogThroughTheFilterOnlyOverHttps() throws Exception {
        Server plain = ServerAdapter.createServer("127.0.0.1", 0, 0, null);
        assertFalse(plain.getContext().getLogger() instanceof TlsFailureLogger);

        Identity identity = TlsTestCertificates.ec();
        ServerTls tls = ServerTls.resolve(
                new ServerTlsSpec("{{TLS_CERTIFICATE}}", "{{TLS_PRIVATE_KEY}}"),
                Map.of("TLS_CERTIFICATE", identity.certificatePem(),
                        "TLS_PRIVATE_KEY", identity.privateKeyPem()),
                "the test adapter");
        Server https = ServerAdapter.createServer("127.0.0.1", 0, 0, tls);
        assertInstanceOf(TlsFailureLogger.class, https.getContext().getLogger());
    }
}
