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
package io.ikanos.embedded;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.InOrder;
import io.ikanos.Capability;
import io.ikanos.engine.consumes.ClientAdapter;
import io.ikanos.engine.execution.Durability;

/**
 * Loading, and the lifecycle of client adapters. For the lifecycle, capabilities and adapters are
 * mocks: what matters is which adapter is started or stopped, and in what order.
 */
class EmbeddedCapabilitiesTest {

    private static Capability capability(ClientAdapter... adapters) {
        Capability capability = mock(Capability.class);
        when(capability.getClientAdapters()).thenReturn(List.of(adapters));
        return capability;
    }

    @Test
    void startShouldStartEveryClientAdapter() throws Exception {
        ClientAdapter first = mock(ClientAdapter.class);
        ClientAdapter second = mock(ClientAdapter.class);

        EmbeddedCapabilities.of(capability(first), capability(second)).start();

        verify(first).start();
        verify(second).start();
    }

    @Test
    void startShouldDoNothingWhenAlreadyRunning() throws Exception {
        ClientAdapter adapter = mock(ClientAdapter.class);
        EmbeddedCapabilities caps = EmbeddedCapabilities.of(capability(adapter)).start();

        caps.start();

        verify(adapter, times(1)).start();
    }

    @Test
    void stopShouldStopAdaptersInReverseOrder() throws Exception {
        ClientAdapter first = mock(ClientAdapter.class);
        ClientAdapter second = mock(ClientAdapter.class);
        EmbeddedCapabilities caps = EmbeddedCapabilities.of(capability(first, second)).start();

        caps.stop();

        InOrder order = inOrder(first, second);
        order.verify(second).stop();
        order.verify(first).stop();
        assertFalse(caps.isRunning());
    }

    @Test
    void startShouldStopStartedAdaptersWhenOneFailsToStart() throws Exception {
        ClientAdapter first = mock(ClientAdapter.class);
        ClientAdapter broken = mock(ClientAdapter.class);
        ClientAdapter never = mock(ClientAdapter.class);
        doThrow(new IllegalStateException("bad TLS store")).when(broken).start();
        EmbeddedCapabilities caps = EmbeddedCapabilities.of(capability(first, broken, never));

        IllegalStateException error = assertThrows(IllegalStateException.class, caps::start);

        assertEquals("Failed to start Ikanos client adapters", error.getMessage());
        verify(first).stop();
        verify(never, never()).start();
        assertFalse(caps.isRunning());
    }

    @Test
    void startShouldStopStartedAdaptersAndRethrowWhenAnAdapterThrowsAnError() throws Exception {
        ClientAdapter first = mock(ClientAdapter.class);
        ClientAdapter broken = mock(ClientAdapter.class);
        NoClassDefFoundError missing = new NoClassDefFoundError("io/ikanos/client/Missing");
        doThrow(missing).when(broken).start();
        EmbeddedCapabilities caps = EmbeddedCapabilities.of(capability(first, broken));

        NoClassDefFoundError error = assertThrows(NoClassDefFoundError.class, caps::start);

        assertSame(missing, error);
        verify(first).stop();
        assertFalse(caps.isRunning());
    }

    @Test
    void loadShouldResolveTheCapabilityDirectoryFromTheFile(@TempDir Path dir) throws IOException {
        Path file = dir.resolve("catalog.yml");
        Files.writeString(file, EmbeddedToolCatalogTest.YAML);

        Capability capability = EmbeddedCapabilities.load(file, false);

        assertEquals(dir.toAbsolutePath(), capability.getCapabilityDir().toAbsolutePath());
    }

    @Test
    void loadShouldDeleteTheTemporaryCopyOfAStream() throws IOException {
        Capability capability = EmbeddedCapabilities.load(new ByteArrayInputStream(
                EmbeddedToolCatalogTest.YAML.getBytes(StandardCharsets.UTF_8)), false);

        assertFalse(Files.exists(capability.getCapabilityDir()),
                "the temporary directory must be gone: " + capability.getCapabilityDir());
    }

    @Test
    void stopShouldStopTheOtherAdaptersWhenOneFailsToStop() throws Exception {
        ClientAdapter first = mock(ClientAdapter.class);
        ClientAdapter second = mock(ClientAdapter.class);
        doThrow(new IllegalStateException("already closed")).when(second).stop();
        EmbeddedCapabilities caps = EmbeddedCapabilities.of(capability(first, second)).start();

        caps.stop();

        verify(first).stop();
    }

    @Test
    void startShouldWorkAgainAfterStop() throws Exception {
        ClientAdapter adapter = mock(ClientAdapter.class);
        EmbeddedCapabilities caps = EmbeddedCapabilities.of(capability(adapter)).start();
        caps.stop();

        caps.start();

        verify(adapter, times(2)).start();
        assertTrue(caps.isRunning());
    }

    @Test
    void closeShouldStopAdaptersAndReleaseDurability() throws Exception {
        ClientAdapter adapter = mock(ClientAdapter.class);
        Capability capability = capability(adapter);
        Durability durability = mock(Durability.class);
        when(capability.getDurability()).thenReturn(durability);
        EmbeddedCapabilities caps = EmbeddedCapabilities.of(capability).start();

        caps.close();
        caps.close();

        verify(adapter).stop();
        verify(durability, times(1)).close();
    }

    @Test
    void closeShouldReleaseTheOtherStoresWhenOneFailsToClose() {
        Capability broken = capability();
        Durability brokenStore = mock(Durability.class);
        doThrow(new IllegalStateException("locked")).when(brokenStore).close();
        when(broken.getDurability()).thenReturn(brokenStore);
        Capability healthy = capability();
        Durability healthyStore = mock(Durability.class);
        when(healthy.getDurability()).thenReturn(healthyStore);

        EmbeddedCapabilities.of(broken, healthy).close();

        verify(healthyStore).close();
    }

    @Test
    void startShouldBeRefusedAfterClose() {
        EmbeddedCapabilities caps = EmbeddedCapabilities.of(capability());
        caps.close();

        assertThrows(IllegalStateException.class, caps::start);
    }

    @Test
    void capabilitiesShouldReturnThoseGiven() {
        Capability capability = capability();

        assertSame(capability, EmbeddedCapabilities.of(List.of(capability)).capabilities().get(0));
    }
}
