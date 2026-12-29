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
package org.atmosphere.cpr;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

class InternalChannelsTest {

    private final AtmosphereFramework framework = new AtmosphereFramework();

    @AfterEach
    void destroy() {
        framework.destroy();
    }

    @Test
    void theReservedPrefixIsInternal() {
        assertTrue(InternalChannels.isInternal("/__atmosphere/approvals"));
        assertTrue(InternalChannels.isInternal("/__atmosphere/anything/else"));
        assertFalse(InternalChannels.isInternal(null));
        assertFalse(InternalChannels.isInternal(""));
    }

    /** What is not refused must be another broadcaster, not another way to name the channel. */
    @ParameterizedTest
    @ValueSource(strings = {"//__atmosphere/approvals", "/__ATMOSPHERE/approvals", "/%5F_atmosphere/approvals",
            "__atmosphere/approvals", "/./__atmosphere/approvals", "/atmosphere/room//__atmosphere/approvals"})
    void aVariantIsAnotherBroadcaster(String id) {
        var factory = framework.getBroadcasterFactory();
        assertFalse(InternalChannels.isInternal(id));
        assertNotSame(factory.lookup("/__atmosphere/approvals", true), factory.lookup(id, true));
    }

    @Test
    void theRuntimesOwnBroadcasterIsNodeLocalUntilItHasAClusterFilter() {
        Broadcaster channel = framework.getBroadcasterFactory().lookup("/__atmosphere/approvals", true);
        assertTrue(InternalChannels.isNodeLocal(channel));
        channel.getBroadcasterConfig().addFilter(mock(ClusterBroadcastFilter.class));
        assertFalse(InternalChannels.isNodeLocal(channel));
    }
}
