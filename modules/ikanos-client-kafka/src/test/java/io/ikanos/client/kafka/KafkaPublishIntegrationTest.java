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
package io.ikanos.client.kafka;

import static org.junit.jupiter.api.Assertions.assertEquals;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import javax.security.auth.callback.Callback;
import javax.security.auth.callback.NameCallback;
import javax.security.auth.login.AppConfigurationEntry;
import org.apache.kafka.clients.admin.Admin;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.security.auth.AuthenticateCallbackHandler;
import org.apache.kafka.common.security.auth.SecurityProtocol;
import org.apache.kafka.common.security.plain.PlainAuthenticateCallback;
import org.apache.kafka.common.test.JaasUtils;
import org.apache.kafka.common.test.KafkaClusterTestKit;
import org.apache.kafka.common.test.TestKitNodes;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import io.ikanos.spec.consumes.kafka.KafkaClientSpec;
import io.ikanos.spec.util.IkanosMappers;

/**
 * Publications to a one-node KRaft cluster run in process (no Docker), whose clients authenticate
 * with SASL.
 */
class KafkaPublishIntegrationTest {

    /** Whether the brokers accept the credentials: a user may be created after its first call. */
    private static volatile boolean accepting;

    private static KafkaClusterTestKit cluster;

    /** Accepts any password, except that of the user {@code late} until {@link #accepting}. */
    public static class Credentials implements AuthenticateCallbackHandler {

        @Override
        public void configure(Map<String, ?> configs, String mechanism,
                List<AppConfigurationEntry> entries) {
            // nothing to read
        }

        @Override
        public void handle(Callback[] callbacks) {
            String user = null;
            for (Callback callback : callbacks) {
                if (callback instanceof NameCallback name) {
                    user = name.getDefaultName();
                } else if (callback instanceof PlainAuthenticateCallback password) {
                    password.authenticated(accepting || !"late".equals(user));
                }
            }
        }

        @Override
        public void close() {
            // nothing to release
        }
    }

    @BeforeAll
    static void startCluster() throws Exception {
        // Under target, kept on close: Windows refuses to delete the open segments
        cluster = new KafkaClusterTestKit.Builder(new TestKitNodes.Builder()
                .setCombined(true).setNumBrokerNodes(1).setNumControllerNodes(1)
                .setBrokerSecurityProtocol(SecurityProtocol.SASL_PLAINTEXT)
                .setBaseDirectory(Path.of("target", "kafka-" + UUID.randomUUID()))
                .build()).setDeleteOnClose(false)
                .setConfigProp("allow.everyone.if.no.acl.found", "true")
                .setConfigProp("listener.name.external.plain.sasl.server.callback.handler.class",
                        Credentials.class.getName())
                .build();
        cluster.format();
        cluster.startup();
        cluster.waitForReadyBrokers();
        try (Admin admin = cluster.admin(Map.of("security.protocol", "SASL_PLAINTEXT",
                "sasl.mechanism", "PLAIN", "sasl.jaas.config",
                JaasUtils.plainLoginModule(JaasUtils.KAFKA_PLAIN_ADMIN,
                        JaasUtils.KAFKA_PLAIN_ADMIN_PASSWORD, false, Map.of()).toString()))) {
            admin.createTopics(List.of(new NewTopic("shipped", 1, (short) 1))).all().get();
        }
    }

    @AfterAll
    static void stopCluster() throws Exception {
        if (cluster != null) {
            cluster.close();
        }
    }

    @Test
    void publicationsShouldResumeOnceTheBrokersAcceptTheCredentials() throws Exception {
        KafkaClientAdapter adapter = new KafkaClientAdapter(null, IkanosMappers.yaml().readValue("""
                type: kafka
                namespace: orders
                bootstrapServers: "%s"
                authentication: { mechanism: PLAIN, username: late, password: secret }
                properties: { delivery.timeout.ms: "10000", request.timeout.ms: "5000" }
                operations:
                  publish:
                    description: Publishes
                    topic: shipped
                    value: { order: o1 }
                """.formatted(cluster.bootstrapServers()), KafkaClientSpec.class));
        adapter.start();
        try {
            assertEquals(502, adapter.prepare("publish", Map.of()).invoke().status());
            accepting = true;
            assertEquals(200, adapter.prepare("publish", Map.of()).invoke().status());
        } finally {
            adapter.stop();
        }
    }
}
