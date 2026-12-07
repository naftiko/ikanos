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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;
import io.ikanos.spec.util.VersionHelper;

/** The address an operator sets for every exposed adapter: read, checked and applied. */
class ExposeAddressOverrideTest {

    private static final String SPEC = """
            ikanos: "%s"
            capability:
              exposes:
              - type: mcp
                address: localhost
                port: 3000
                namespace: tools
                tools:
                  hello:
                    description: Say hello
                    outputParameters:
                      greeting:
                        type: string
                        value: Hello
              - type: rest
                port: 8080
                namespace: api
                resources:
                  ping:
                    path: /ping
                    operations:
                      ping:
                        method: GET
                        outputParameters:
                          status:
                            type: string
                            value: ok
              - type: control
                address: 127.0.0.1
                port: 9090
              - type: mcp
                transport: stdio
                namespace: local
                tools:
                  hello:
                    description: Say hello
                    outputParameters:
                      greeting:
                        type: string
                        value: Hello
            """;

    private static IkanosSpec spec() throws Exception {
        return IkanosMappers.lenientYaml().readValue(
                SPEC.formatted(VersionHelper.getSchemaVersion()), IkanosSpec.class);
    }

    @Test
    void fromShouldGiveNothingWhenTheVariableIsUnset() {
        assertEquals(Optional.empty(), ExposeAddressOverride.from(name -> null));
    }

    @Test
    void fromShouldGiveNothingWhenTheVariableIsBlank() {
        assertEquals(Optional.empty(),
                ExposeAddressOverride.from(Map.of(ExposeAddressOverride.VARIABLE, "  ")::get));
    }

    @Test
    void fromShouldGiveTheAddressWithoutSurroundingSpaces() {
        assertEquals(Optional.of("0.0.0.0"),
                ExposeAddressOverride.from(Map.of(ExposeAddressOverride.VARIABLE, " 0.0.0.0\n")::get));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0", "127.0.0.1", "::", "::1", "localhost", "capability.internal"})
    void checkShouldAcceptAnIpAddressOrAHostName(String address) {
        assertEquals(address, ExposeAddressOverride.check(address));
    }

    @Test
    void checkShouldDropTheBracketsOfAnIpv6Address() {
        assertEquals("::", ExposeAddressOverride.check("[::]"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"0.0.0.0:8080", "http://0.0.0.0", "*.example.com", "two words", "-host"})
    void checkShouldRejectWhatIsNeitherAnIpAddressNorAHostName(String address) {
        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> ExposeAddressOverride.check(address));

        assertTrue(error.getMessage().startsWith("The expose address '" + address
                + "' (IKANOS_EXPOSE_ADDRESS or ikanos serve --address)"),
                error.getMessage());
    }

    @Test
    void applyShouldSetTheAddressOfEveryHttpAdapterTheControlPortIncluded() throws Exception {
        IkanosSpec spec = spec();

        assertTrue(ExposeAddressOverride.apply(spec, "0.0.0.0"));

        var exposes = spec.getCapability().getExposes();
        assertEquals("0.0.0.0", exposes.get(0).getAddress(), "mcp over http, was localhost");
        assertEquals("0.0.0.0", exposes.get(1).getAddress(), "rest, had no address");
        assertEquals("0.0.0.0", exposes.get(2).getAddress(), "control, was 127.0.0.1");
    }

    @Test
    void applyShouldLeaveAnMcpAdapterOverStdioWithoutAnAddress() throws Exception {
        IkanosSpec spec = spec();

        ExposeAddressOverride.apply(spec, "0.0.0.0");

        assertNull(spec.getCapability().getExposes().get(3).getAddress());
    }

    @Test
    void applyShouldSayItDoesNotApplyWhenNoAdapterListensOnHttp() throws Exception {
        IkanosSpec spec = spec();
        spec.getCapability().getExposes().subList(0, 3).clear();

        assertFalse(ExposeAddressOverride.apply(spec, "0.0.0.0"));
    }
}
