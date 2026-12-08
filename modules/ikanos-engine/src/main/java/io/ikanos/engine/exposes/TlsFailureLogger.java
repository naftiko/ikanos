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

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.LogRecord;
import java.util.logging.Logger;
import javax.net.ssl.SSLException;

/**
 * The logger of a listener served over HTTPS (#744). Restlet's Netty server logs a connection
 * that fails TLS at WARNING with its exception, and the message of some of these exceptions holds
 * the first bytes the client sent. A record whose exception has an {@link SSLException} in its
 * cause chain is therefore replaced by one FINE line naming the exception class; every other
 * record goes to the wrapped logger unchanged. Restlet fixes this upstream in restlet#1810.
 */
final class TlsFailureLogger extends Logger {

    private final Logger delegate;

    TlsFailureLogger(Logger delegate) {
        super(delegate.getName(), null);
        this.delegate = delegate;
    }

    @Override
    public boolean isLoggable(Level level) {
        return delegate.isLoggable(level);
    }

    @Override
    public void log(LogRecord record) {
        SSLException failure = tlsFailure(record.getThrown());
        if (failure == null) {
            delegate.log(record);
        } else if (delegate.isLoggable(Level.FINE)) {
            delegate.log(Level.FINE, "Closed a connection that failed TLS: "
                    + failure.getClass().getName());
        }
    }

    /** @return the first {@link SSLException} of the cause chain, or null when there is none */
    static SSLException tlsFailure(Throwable thrown) {
        Set<Throwable> seen = Collections.newSetFromMap(new IdentityHashMap<>());
        for (Throwable t = thrown; t != null && seen.add(t); t = t.getCause()) {
            if (t instanceof SSLException ssl) {
                return ssl;
            }
        }
        return null;
    }
}
