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
package io.ikanos;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.spec.IkanosSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * The engine checks MCP Events (#1465), runs phase 1 of them (#1474), and refuses to load a
 * capability that uses the rest, naming each place.
 */
class CapabilityEventsTest {

    private static final String SECRET = "whsec-test-value-never-echoed";

    @TempDir
    Path folder;

    /** The events fixture, its binding read from a file in {@code folder}. */
    private String document() throws IOException {
        Path secrets = folder.resolve("hooks.yaml");
        Files.writeString(secrets, "REGISTRY_HOOK_URL: \"https://hooks.example/registry\"\n"
                + "REGISTRY_WEBHOOK_SECRET: \"" + SECRET + "\"\n");
        String yaml;
        try (InputStream in = getClass().getResourceAsStream("/events/events-capability.yml")) {
            yaml = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        }
        String binds = "    - namespace: hooks\n";
        assertTrue(yaml.contains(binds));
        return yaml.replace(binds, binds + "      location: \"" + secrets.toUri() + "\"\n");
    }

    private static IllegalArgumentException refusal(String yaml) {
        IkanosSpec spec = IkanosMappers.yaml().readValue(yaml, IkanosSpec.class);
        return assertThrows(IllegalArgumentException.class, () -> new Capability(spec));
    }

    @Test
    void capabilityShouldRefuseToLoadEventsItDoesNotRunNamingEachPlace() throws IOException {
        String message = refusal(document()).getMessage();

        assertTrue(message.startsWith(Capability.EVENTS_NOT_RUN), message);
        for (String place : new String[] {
                "event source 'registry.ship-registered' (poll delivery)",
                "step 'wait-berth' (await) of flow 'voyages.clear-departure'",
                "the events of MCP adapter 'shipyard-events'"}) {
            assertTrue(message.contains(place), place + " in " + message);
        }
        // Phase 1 runs: webhooks, contracts, triggers and emit steps
        for (String place : new String[] {"webhooks", "aggregate 'voyages'", "(on)", "(emit)"}) {
            assertFalse(message.contains(place), place + " in " + message);
        }
        assertTrue(message.contains("`ikanos validate` accepts them"), message);
    }

    @Test
    void capabilityShouldRefuseAnInvalidEventBeforeSayingEventsDoNotRun() throws IOException {
        String message = refusal(document().replace("data.newStatus == 'departed'",
                "data.status == 'departed'")).getMessage();

        assertTrue(message.startsWith("The on.when of flow 'voyages.record-departure'"), message);
    }

    @Test
    void capabilityShouldRefuseAWebhookSecretNoBindingGivesWithoutEchoingSecrets()
            throws IOException {
        String message = refusal(document().replace("{{REGISTRY_WEBHOOK_SECRET}}",
                "{{hooks.OTHER_SECRET}}")).getMessage();

        assertTrue(message.contains("verification secret 1 uses hooks.OTHER_SECRET"), message);
        assertFalse(message.startsWith(Capability.EVENTS_NOT_RUN), message);
        assertFalse(message.contains(SECRET), message);
    }
}
