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
package io.ikanos.engine.observability;

import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The client certificates of the started {@code mtls} consumed adapters (#379), which the
 * {@code ikanos.mtls.certificate.expiry.seconds} gauge of {@link EngineMetrics} reads on every
 * collection, so an operator can alert before a certificate expires.
 *
 * <p>Static, so the gauge sees the adapters whatever the order of telemetry bootstrap and
 * capability start, and across a telemetry re-initialization. An adapter registers when it
 * starts and unregisters when it stops.</p>
 */
public final class MtlsCertificates {

    /** One registered certificate: the adapter's namespace and the certificate's expiry. */
    public record Entry(String namespace, Instant notAfter) {
    }

    private static final Map<Object, Entry> ENTRIES = new ConcurrentHashMap<>();

    private MtlsCertificates() {
    }

    /**
     * @param owner the adapter's material, which {@link #unregister} is given again
     * @param namespace the adapter's namespace
     * @param notAfter when its client certificate expires
     */
    public static void register(Object owner, String namespace, Instant notAfter) {
        ENTRIES.put(owner, new Entry(namespace, notAfter));
    }

    /** @param owner what {@link #register} was given */
    public static void unregister(Object owner) {
        ENTRIES.remove(owner);
    }

    /** @return the registered certificates */
    public static List<Entry> entries() {
        return List.copyOf(ENTRIES.values());
    }
}
