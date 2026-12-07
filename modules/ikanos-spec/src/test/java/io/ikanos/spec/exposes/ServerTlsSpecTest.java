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
package io.ikanos.spec.exposes;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.List;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;
import tools.jackson.databind.ObjectMapper;

/**
 * Unit tests for {@link ServerTlsSpec}, the {@code tls} block of an exposed adapter (#744).
 */
class ServerTlsSpecTest {

    @Test
    void deserializeShouldReadTheTlsBlockOfAnAdapter() throws Exception {
        String yaml = """
                ikanos: "%s"
                capability:
                  exposes:
                    - type: "control"
                      port: 9443
                      tls:
                        serverCertificate: "{{TLS_CERTIFICATE}}"
                        serverPrivateKey: "{{TLS_PRIVATE_KEY}}"
                        minVersion: "1.2"
                        namedGroups: ["x25519", "secp256r1"]
                """.formatted(VersionHelper.getSchemaVersion());

        IkanosSpec spec = IkanosMappers.lenientYaml().readValue(yaml, IkanosSpec.class);

        ServerTlsSpec tls = spec.getCapability().getExposes().get(0).getTls();
        assertEquals("{{TLS_CERTIFICATE}}", tls.getServerCertificate());
        assertEquals("{{TLS_PRIVATE_KEY}}", tls.getServerPrivateKey());
        assertEquals("1.2", tls.getMinVersion());
        assertEquals(List.of("x25519", "secp256r1"), tls.getNamedGroups());
    }

    @Test
    void serializationShouldKeepTheBlockWhenAnAdapterIsCopied() throws Exception {
        ServerTlsSpec tls = new ServerTlsSpec("{{TLS_CERTIFICATE}}", "{{TLS_PRIVATE_KEY}}");
        tls.setNamedGroups(List.of("x25519"));
        ObjectMapper mapper = IkanosMappers.lenientYaml();

        ServerTlsSpec copy =
                mapper.readValue(mapper.writeValueAsString(tls), ServerTlsSpec.class);

        assertEquals(tls, copy);
        assertNull(copy.getMinVersion());
    }

    @Test
    void equalsShouldTreatAnOmittedMinVersionAs13() {
        ServerTlsSpec omitted = new ServerTlsSpec("{{C}}", "{{K}}");
        ServerTlsSpec written = new ServerTlsSpec("{{C}}", "{{K}}");
        written.setMinVersion("1.3");

        assertEquals(omitted, written);
        assertEquals(omitted.hashCode(), written.hashCode());
    }

    @Test
    void equalsShouldTellApartBlocksWithDifferentGroups() {
        ServerTlsSpec first = new ServerTlsSpec("{{C}}", "{{K}}");
        ServerTlsSpec second = new ServerTlsSpec("{{C}}", "{{K}}");
        second.setNamedGroups(List.of("x25519"));

        assertNotEquals(first, second);
    }
}
