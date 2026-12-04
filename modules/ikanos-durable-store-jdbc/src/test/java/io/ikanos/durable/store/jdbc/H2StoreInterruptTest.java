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
package io.ikanos.durable.store.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import java.nio.file.Path;
import java.time.Clock;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import io.ikanos.durable.ExecutionId;
import io.ikanos.durable.store.BlobRef;
import io.ikanos.durable.store.Stores;

/**
 * An interrupted thread that uses the H2 store must not close it for the rest of the process:
 * an interrupt during file I/O closes a plain {@code FileChannel}, which H2 would then treat as a
 * closed database.
 */
class H2StoreInterruptTest {

    private static final ExecutionId ID = new ExecutionId("exec-1");

    @TempDir
    Path directory;

    @Test
    void aWriteFromAnInterruptedThreadShouldLeaveTheStoreOpen() throws Exception {
        try (Stores stores = H2StoreProvider.openStores(directory.resolve("durable"),
                Clock.systemUTC())) {
            AtomicReference<Throwable> failure = new AtomicReference<>();
            Thread writer = new Thread(() -> {
                Thread.currentThread().interrupt();
                try {
                    stores.blobs().put(ID, new byte[64 * 1024]);
                } catch (RuntimeException e) {
                    failure.set(e); // the interrupted write may fail; the store must not
                }
            });
            writer.start();
            writer.join();

            BlobRef ref = stores.blobs().put(ID, new byte[] {1, 2, 3});

            assertArrayEquals(new byte[] {1, 2, 3}, stores.blobs().get(ref),
                    "store unusable after an interrupted write: " + failure.get());
        }
    }
}
