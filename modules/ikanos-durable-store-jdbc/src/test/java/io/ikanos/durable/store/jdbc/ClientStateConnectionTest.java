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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

/** Unit tests of the bounded wait of client state for a connection of the pool. */
class ClientStateConnectionTest {

    private final CountDownLatch closed = new CountDownLatch(1);
    private final Connection connection = (Connection) Proxy.newProxyInstance(
            getClass().getClassLoader(), new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
                if ("close".equals(method.getName())) {
                    closed.countDown();
                }
                return "equals".equals(method.getName()) ? proxy == args[0] : null;
            });

    @Test
    void withinShouldGiveTheConnectionThatComesInTime() throws SQLException {
        assertSame(connection, JdbcDatabase.within(Duration.ofSeconds(10), () -> connection));
        assertEquals(1, closed.getCount());
    }

    @Test
    void withinShouldGiveUpOnAPoolThatTakesLongerAndCloseWhatComesLater() throws Exception {
        CountDownLatch pool = new CountDownLatch(1);
        long start = System.nanoTime();

        assertThrows(SQLException.class, () -> JdbcDatabase.within(Duration.ofMillis(200), () -> {
            await(pool);
            return connection;
        }));

        assertTrue(System.nanoTime() - start < 5_000_000_000L);
        pool.countDown();
        assertTrue(closed.await(10, TimeUnit.SECONDS), "the connection goes back to the pool");
    }

    @Test
    void withinShouldReportTheFailureOfThePool() {
        SQLException refused = new SQLException("refused");

        assertSame(refused, assertThrows(SQLException.class,
                () -> JdbcDatabase.within(Duration.ofSeconds(10), () -> {
                    throw refused;
                })));
    }

    private static void await(CountDownLatch latch) {
        try {
            latch.await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
