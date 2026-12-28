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
package org.atmosphere.cache;

import jakarta.servlet.http.HttpSession;
import org.atmosphere.cpr.AtmosphereConfig;
import org.atmosphere.cpr.AtmosphereResource;
import org.atmosphere.cpr.AtmosphereResourceFactory;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SessionBroadcasterCacheTest {

    private final AtmosphereResourceFactory resources = mock(AtmosphereResourceFactory.class);
    private SessionBroadcasterCache cache;

    @BeforeEach
    void setUp() {
        var config = mock(AtmosphereConfig.class);
        when(config.properties()).thenReturn(new HashMap<>());
        when(config.resourcesFactory()).thenReturn(resources);
        cache = new SessionBroadcasterCache();
        cache.configure(config);
        connect("client-1");
        connect("client-2");
    }

    @AfterEach
    void tearDown() {
        cache.stop();
    }

    @Test
    void forgetDropsTheTimeKeptInTheSessionOfOneClientOnly() {
        cache.addToCache("b1", "client-1", new BroadcastMessage("1", "seen by one"));
        cache.addToCache("b1", "client-2", new BroadcastMessage("2", "seen by two"));
        cache.addToCache("b1", "null", new BroadcastMessage("3", "missed"));
        assertEquals(List.of("seen by two", "missed"), cache.retrieveFromCache("b1", "client-1"),
                "what was cached since the client's time is replayed");

        cache.forget("b1", "client-1");

        assertTrue(cache.retrieveFromCache("b1", "client-1").isEmpty());
        assertEquals(List.of("missed"), cache.retrieveFromCache("b1", "client-2"));
    }

    /** A connection under {@code uuid} with an HTTP session of its own. */
    private void connect(String uuid) {
        Map<String, Object> attributes = new HashMap<>();
        var session = mock(HttpSession.class);
        when(session.getAttribute(anyString())).thenAnswer(inv -> attributes.get(inv.<String>getArgument(0)));
        doAnswer(inv -> attributes.put(inv.getArgument(0), inv.getArgument(1)))
                .when(session).setAttribute(anyString(), any());
        doAnswer(inv -> attributes.remove(inv.<String>getArgument(0))).when(session).removeAttribute(anyString());
        var resource = mock(AtmosphereResource.class);
        when(resource.session()).thenReturn(session);
        when(resource.session(anyBoolean())).thenReturn(session);
        when(resources.findResource(uuid)).thenReturn(Optional.of(resource));
    }
}
