/*
 * Copyright 2008-2026 Async-IO.org
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not
 * use this file except in compliance with the License. You may obtain a copy of
 * the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS, WITHOUT
 * WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the
 * License for the specific language governing permissions and limitations under
 * the License.
 */
package org.atmosphere.session.redis;

import io.lettuce.core.RedisClient;
import org.atmosphere.ai.PersistentConversationMemory;
import org.atmosphere.ai.llm.ChatMessage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.testcontainers.DockerClientFactory;
import org.testcontainers.containers.GenericContainer;

import java.time.Duration;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link RedisConversationPersistence} over a real Redis (Testcontainers).
 *
 * <p>Requires Docker. Tests are skipped if Docker is unavailable.</p>
 */
@Tag("redis")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
public class RedisConversationPersistenceTest {

    private static final String PREFIX = "atmosphere:conversation:";

    private GenericContainer<?> redis;
    private String redisUri;

    @SuppressWarnings("resource") // closed in tearDown()
    @BeforeAll
    public void setUp() {
        Assumptions.assumeTrue(isDockerAvailable(), "Docker not available");
        redis = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
        redis.start();
        redisUri = "redis://" + redis.getHost() + ":" + redis.getMappedPort(6379);
    }

    @AfterAll
    public void tearDown() {
        if (redis != null) {
            redis.stop();
        }
    }

    /** The history's expiry starts again with each message: the owner's must too, or it is lost first. */
    @Test
    public void theOwnerExpiresNoSoonerThanTheHistory() throws Exception {
        var persistence = new RedisConversationPersistence(redisUri, Duration.ofSeconds(100));
        var client = RedisClient.create(redisUri);
        try (var connection = client.connect()) {
            var memory = new PersistentConversationMemory(persistence);
            memory.addMessage("conv-1", ChatMessage.user("Hello"), "alice");
            var keys = connection.sync().keys(PREFIX + "*");
            assertEquals(2, keys.size(), "the history and its owner: " + keys);
            for (var key : keys) {
                connection.sync().expire(key, 5);
            }

            memory.addMessage("conv-1", ChatMessage.assistant("Hi"), "alice");

            for (var key : keys) {
                assertTrue(connection.sync().ttl(key) > 5, key + " starts its expiry again");
            }
            var restarted = new PersistentConversationMemory(persistence);
            assertEquals("alice", restarted.stored("conv-1").orElseThrow().owner());
            restarted.clear("conv-1");
            assertEquals(0, connection.sync().keys(PREFIX + "*").size());
        } finally {
            client.shutdown();
            persistence.close();
        }
    }

    @Test
    public void aStoreThatCannotBeReadFailsRatherThanReportNothing() {
        var client = RedisClient.create(redisUri);
        try {
            var connection = client.connect();
            var persistence = new RedisConversationPersistence(connection, Duration.ofSeconds(100));
            assertTrue(persistence.loadOrFail("nonexistent").isEmpty());
            connection.close();

            assertThrows(RuntimeException.class, () -> persistence.loadOrFail("conv-2"));
            assertTrue(persistence.load("conv-2").isEmpty(), "load still reports a failure as no data");
        } finally {
            client.shutdown();
        }
    }

    private static boolean isDockerAvailable() {
        try {
            return DockerClientFactory.instance().isDockerAvailable();
        } catch (Exception e) {
            return false;
        }
    }
}
