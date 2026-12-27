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
package org.atmosphere.integrationtests.agent.mcpgate;

import org.atmosphere.agent.annotation.Agent;
import org.atmosphere.ai.StreamingSession;
import org.atmosphere.ai.annotation.AiTool;
import org.atmosphere.ai.annotation.Authorize;
import org.atmosphere.ai.annotation.Param;
import org.atmosphere.ai.annotation.Prompt;
import org.atmosphere.ai.annotation.RequiresApproval;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Test agent whose tools carry the gates an MCP {@code tools/call} must
 * respect: one open tool, one reserved for a role, one that needs an approval.
 */
@Agent(name = "gated-shop", description = "Shop assistant with gated tools")
public class GatedShopAgent {

    /** The tools that ran, by name. */
    public static final List<String> RAN = new CopyOnWriteArrayList<>();

    @Prompt
    public void onPrompt(String message, StreamingSession session) {
        session.complete();
    }

    @AiTool(name = "order_status", description = "Status of an order")
    public String status(@Param(value = "order", description = "order id") String order) {
        RAN.add("order_status");
        return "shipped " + order;
    }

    @AiTool(name = "delete_user", description = "Delete a user")
    @Authorize(roles = "admin")
    public String delete(@Param(value = "user", description = "user name") String user) {
        RAN.add("delete_user");
        return "deleted " + user;
    }

    @AiTool(name = "issue_refund", description = "Refund an order")
    @RequiresApproval("Refund this order?")
    public String refund(@Param(value = "order", description = "order id") String order) {
        RAN.add("issue_refund");
        return "refunded " + order;
    }
}
