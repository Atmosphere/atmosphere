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
package org.atmosphere.ai.tool;

import org.atmosphere.ai.annotation.AiTool;
import org.atmosphere.ai.annotation.Authorize;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * A tool carries its own {@link Authorize} requirement: two tools of one
 * name in two registries (two applications in one JVM, two endpoints with
 * their own tools) are each held to their own, and a copy of a definition
 * keeps it.
 */
class ToolOwnAuthorizationTest {

    /** One application's tool: only an administrator may purge. */
    public static class AdminTools {
        @AiTool(name = "purge", description = "Purge the records")
        @Authorize(roles = "admin")
        public String purge() {
            return "purged by an administrator";
        }
    }

    /** Another application's tool of the same name, open to its support staff. */
    public static class SupportTools {
        @AiTool(name = "purge", description = "Purge the drafts")
        @Authorize(roles = "support")
        public String purge() {
            return "drafts purged";
        }
    }

    /** A third one that asks for nothing. */
    public static class OpenTools {
        @AiTool(name = "purge", description = "Purge the cache")
        public String purge() {
            return "cache purged";
        }
    }

    @AfterEach
    void forgetByNameRequirements() {
        ToolAuthorizationRegistry.unregister("purge");
        ToolAuthorizationRegistry.unregister("renamed_purge");
    }

    @Test
    void twoToolsOfOneNameAreEachHeldToTheirOwnRequirement() throws Exception {
        var admin = scanned(new AdminTools());
        // Scanned afterwards: a requirement kept by name would now be this one's.
        var support = scanned(new SupportTools());
        var open = scanned(new OpenTools());

        assertEquals(Set.of("admin"), admin.authorization().requiredRoles());
        assertEquals(Set.of("support"), support.authorization().requiredRoles());
        assertSame(ToolAuthorization.NONE, open.authorization());

        var refused = assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(admin, Map.of(), Set.of("support"), Set.of()));
        assertTrue(refused.getMessage().contains("insufficient authorization"), refused.getMessage());
        assertEquals("purged by an administrator",
                ToolExecutionHelper.executeOutsideTurn(admin, Map.of(), Set.of("admin"), Set.of()));

        assertEquals("drafts purged",
                ToolExecutionHelper.executeOutsideTurn(support, Map.of(), Set.of("support"), Set.of()));
        assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(support, Map.of(), Set.of("admin"), Set.of()));

        assertEquals("cache purged", ToolExecutionHelper.executeOutsideTurn(open, Map.of()),
                "a tool that asks for nothing is not held to another tool's requirement");
    }

    @Test
    void aRequirementSetOnTheBuilderIsEnforced() throws Exception {
        var tool = ToolDefinition.builder("purge", "Purge the records")
                .executor(args -> "purged")
                .authorization(new ToolAuthorization(Set.of(), Set.of("records:purge")))
                .build();

        assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(tool, Map.of()));
        assertEquals("purged",
                ToolExecutionHelper.executeOutsideTurn(tool, Map.of(), Set.of(), Set.of("records:purge")));
    }

    @Test
    void aDefinitionWithoutARequirementAsksForNone() {
        var built = ToolDefinition.builder("purge", "Purge the records").executor(args -> "purged").build();
        assertSame(ToolAuthorization.NONE, built.authorization());

        var positional = new ToolDefinition("purge", "Purge the records", java.util.List.of(), "string",
                args -> "purged", null, 0L, 0L, ToolKind.OTHER, null);
        assertSame(ToolAuthorization.NONE, positional.authorization());
    }

    @Test
    void aRequirementAttachedByNameStillAppliesToAToolThatCarriesNone() {
        var tool = ToolDefinition.builder("purge", "Purge the records").executor(args -> "purged").build();
        ToolAuthorizationRegistry.register("purge", new ToolAuthorization(Set.of("admin"), Set.of()));

        assertThrows(ToolNotExecutedException.class,
                () -> ToolExecutionHelper.executeOutsideTurn(tool, Map.of()));
    }

    private static ToolDefinition scanned(Object provider) {
        var registry = new DefaultToolRegistry();
        registry.register(provider);
        return registry.getTool("purge").orElseThrow();
    }
}
