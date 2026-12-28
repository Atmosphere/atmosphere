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
package org.atmosphere.mcp.registry;

import org.atmosphere.ai.annotation.Authorize;
import org.atmosphere.ai.annotation.RequiresApproval;
import org.atmosphere.mcp.annotation.McpParam;
import org.atmosphere.mcp.annotation.McpTool;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * An {@code @McpTool} method that declares an approval or a role requirement
 * is never registered for a direct call, which would apply neither.
 */
class McpGatedToolScanTest {

    static final AtomicInteger RUNS = new AtomicInteger();

    public static class Tools {
        @McpTool(name = "wipe", description = "Wipe the store")
        @RequiresApproval("Wipe everything?")
        public String wipe(@McpParam(name = "store") String store) {
            RUNS.incrementAndGet();
            return "wiped " + store;
        }

        @McpTool(name = "grant", description = "Grant a role")
        @Authorize(roles = "admin")
        public String grant(@McpParam(name = "user") String user) {
            RUNS.incrementAndGet();
            return "granted " + user;
        }

        @McpTool(name = "status", description = "Read the status")
        public String status() {
            return "ok";
        }
    }

    @Test
    void aToolThatDeclaresAnApprovalOrARoleIsListedAndRefused() {
        RUNS.set(0);
        var registry = new McpRegistry();
        registry.scan(new Tools());

        for (var name : new String[] {"wipe", "grant"}) {
            var entry = registry.tool(name).orElseThrow();
            assertNull(entry.method(), name + " must not be callable by reflection");
            assertNotNull(entry.handler());
            assertEquals(1, entry.params().size(), "its parameters are still listed");
            var refused = assertThrows(IllegalStateException.class,
                    () -> entry.handler().execute(Map.of("store", "main", "user", "bob")));
            assertTrue(refused.getMessage().contains("which an MCP call cannot provide"), refused.getMessage());
        }
        assertEquals(0, RUNS.get(), "neither method ran");

        var plain = registry.tool("status").orElseThrow();
        assertNotNull(plain.method(), "a tool with no such requirement is called as before");
        assertNull(plain.handler());
    }

    @Test
    void anEntryAlreadyRegisteredWithAHandlerDecidesTheCall() throws Exception {
        RUNS.set(0);
        var registry = new McpRegistry();
        McpRegistry.ToolHandler gated = arguments -> "decided by the tool gates";
        registry.registerTool("wipe", "Wipe the store", gated);

        registry.scan(new Tools());

        assertSame(gated, registry.tool("wipe").orElseThrow().handler());
        assertEquals("decided by the tool gates", registry.tool("wipe").orElseThrow().handler().execute(Map.of()));
        assertEquals(0, RUNS.get());
    }
}
