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
package org.atmosphere.ai.human;

import org.atmosphere.ai.AiConfig;
import org.atmosphere.ai.AiEnvironment;
import org.atmosphere.cpr.AtmosphereFramework;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * The relayed answer on the channel: what is read back is what was sent,
 * and anything else on the channel is dropped. The relay is installed only
 * when the application turns the cluster relay on.
 */
class ClusterHumanInputRelayTest {

    private static final String ANSWER = "/__approval/hin_" + "a".repeat(24) + "/respond \"yes\"";

    @Test
    void aRelayedAnswerIsReadBackWithItsAnswerer() {
        var answerer = new HumanInputs.Answerer("alice", "conn-b", Set.of("reviewer", "ops"));
        var relayed = ClusterHumanInputRelay.decode(ClusterHumanInputRelay.encode(ANSWER, answerer)).orElseThrow();
        assertEquals(ANSWER, relayed.message());
        assertEquals(answerer, relayed.answerer());

        var pipeline = HumanInputs.Answerer.pipeline(null);
        assertEquals(pipeline, ClusterHumanInputRelay.decode(ClusterHumanInputRelay.encode(ANSWER, pipeline))
                .orElseThrow().answerer());
    }

    @Test
    void anythingElseOnTheChannelIsDropped() {
        assertTrue(ClusterHumanInputRelay.decode(ANSWER).isEmpty(), "a bare answer carries no answerer");
        assertTrue(ClusterHumanInputRelay.decode(42).isEmpty());
        assertTrue(ClusterHumanInputRelay.decode("not json").isEmpty());
        assertTrue(ClusterHumanInputRelay.decode("{\"type\":\"other\",\"message\":\"" + ANSWER.replace("\"", "\\\"")
                + "\"}").isEmpty());
        assertTrue(ClusterHumanInputRelay.decode("{\"type\":\"human-input-relay\",\"message\":\"/__approval/apr_1/approve\"}")
                .isEmpty(), "a tool approval is not a human-input answer");
        assertTrue(ClusterHumanInputRelay.decode("{\"type\":\"human-input-relay\",\"principal\":7,\"message\":\""
                + ANSWER.replace("\"", "\\\"") + "\"}").isEmpty(), "a principal that is not text");
        assertTrue(ClusterHumanInputRelay.decode("{\"type\":\"human-input-relay\",\"roles\":\"admin\",\"message\":\""
                + ANSWER.replace("\"", "\\\"") + "\"}").isEmpty(), "roles that are not a list");
        assertTrue(ClusterHumanInputRelay.decode("x".repeat(ClusterHumanInputRelay.MAX_RELAYED_CHARS + 1)).isEmpty());
    }

    @Test
    void aChannelWithNoClusterTransportIsToldApart() {
        var config = new AtmosphereFramework().getAtmosphereConfig();
        var channel = config.getBroadcasterFactory() != null
                ? config.getBroadcasterFactory().lookup(ClusterHumanInputRelay.CHANNEL, true) : null;
        if (channel == null) {
            var framework = new AtmosphereFramework();
            framework.init();
            config = framework.getAtmosphereConfig();
            channel = config.getBroadcasterFactory().lookup(ClusterHumanInputRelay.CHANNEL, true);
        }
        assertTrue(org.atmosphere.cpr.InternalChannels.isNodeLocal(channel), "the runtime's own broadcaster, alone");

        channel.getBroadcasterConfig().addFilter(new org.atmosphere.cpr.ClusterBroadcastFilter() {
            @Override
            public void setUri(String name) {
            }

            @Override
            public void setBroadcaster(org.atmosphere.cpr.Broadcaster bc) {
            }

            @Override
            public org.atmosphere.cpr.Broadcaster getBroadcaster() {
                return null;
            }

            @Override
            public void init(org.atmosphere.cpr.AtmosphereConfig config) {
            }

            @Override
            public void destroy() {
            }

            @Override
            public BroadcastAction filter(String broadcasterId, Object originalMessage, Object message) {
                return new BroadcastAction(message);
            }
        });
        assertFalse(org.atmosphere.cpr.InternalChannels.isNodeLocal(channel), "with a cluster filter");
    }

    @Test
    void theRelayIsInstalledOnlyWhenTheApplicationTurnsItOn() {
        var off = new AtmosphereFramework().getAtmosphereConfig();
        AiEnvironment.create(off, key -> null);
        assertFalse(ClusterHumanInputRelay.forApplication(off).isPresent());

        var on = new AtmosphereFramework().getAtmosphereConfig();
        AiEnvironment.create(on, key -> AiConfig.APPROVAL_CLUSTER_RELAY_PROPERTY.equals(key) ? "true" : null);
        var relay = ClusterHumanInputRelay.forApplication(on).orElseThrow();
        assertEquals(relay, ClusterHumanInputRelay.forApplication(on).orElseThrow(), "one per application");
        assertFalse(relay.publish("/__approval/apr_1/approve", HumanInputs.Answerer.pipeline("alice")),
                "only a human-input answer is published");
        relay.close();
        assertTrue(relay.isClosed());
        assertFalse(relay.publish(ANSWER, HumanInputs.Answerer.pipeline("alice")), "nothing once closed");
    }
}
