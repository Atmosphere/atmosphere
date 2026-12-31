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
package org.atmosphere.coordinator.processor;

import org.atmosphere.ai.tool.ToolRegistry;
import org.atmosphere.cpr.AtmosphereFramework;
import org.atmosphere.mcp.registry.McpRegistry;
import org.atmosphere.mcp.runtime.McpAuthorization;
import org.atmosphere.mcp.runtime.McpHandler;
import org.atmosphere.mcp.runtime.McpProtectedResourceHandler;
import org.atmosphere.mcp.runtime.McpProtocolHandler;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;

/**
 * MCP-protocol coordinator registration bridge. Separated from
 * {@link CoordinatorProcessor} so that none of the {@code org.atmosphere.mcp.*}
 * types leak into {@code CoordinatorProcessor}'s bytecode — otherwise samples
 * that pull in {@code atmosphere-coordinator} without the optional
 * {@code atmosphere-mcp} dependency crash during servlet init with
 * {@code NoClassDefFoundError: org/atmosphere/mcp/registry/McpRegistry$ParamEntry}
 * while the classpath scanner walks {@code CoordinatorProcessor}'s synthetic
 * lambda methods.
 *
 * <p>This class is loaded reflectively via {@link Class#forName(String)} from
 * {@link CoordinatorProcessor} only after
 * {@link org.atmosphere.agent.ClasspathDetector#hasMcp()} confirms the MCP
 * module is on the classpath, so the mere presence of this class file does
 * not introduce a hard dependency.</p>
 */
final class McpCoordinatorRegistration {

    private static final Logger logger = LoggerFactory.getLogger(McpCoordinatorRegistration.class);

    private McpCoordinatorRegistration() {
    }

    /**
     * Registers an MCP endpoint that exposes every {@code @AiTool} in the
     * {@link ToolRegistry} as an MCP tool.
     *
     * <p>On success, {@code "mcp"} is appended to {@code protocols}. On any
     * failure a warning is logged and {@code protocols} is left untouched —
     * the caller's other protocol registrations are not affected.</p>
     *
     * @param framework         the Atmosphere framework to add the handler to
     * @param coordinatorName   the coordinator's logical name (used as MCP server name)
     * @param coordinatorVersion the coordinator's semantic version
     * @param toolRegistry      registry of {@code @AiTool} methods to bridge
     * @param mcpPath           path at which to register the MCP handler
     * @param guardrails        optional guardrails list surfaced in MCP capabilities
     * @param protocols         mutable list to which {@code "mcp"} is added on success
     */
    static void register(AtmosphereFramework framework,
                         String coordinatorName,
                         String coordinatorVersion,
                         ToolRegistry toolRegistry,
                         String mcpPath,
                         List<String> guardrails,
                         List<String> protocols) {
        try {
            var mcpRegistry = new McpRegistry();

            // Bridge @AiTool methods (from ToolRegistry) into MCP tools.
            for (var tool : toolRegistry.allTools()) {
                if (tool.executor().needsTurn()) {
                    // An MCP call has no turn: no workspace, plan or fleet, nobody to ask.
                    continue;
                }
                List<McpRegistry.ParamEntry> params = new ArrayList<>();
                for (var p : tool.parameters()) {
                    params.add(new McpRegistry.ParamEntry(
                            p.name(), p.description(), p.required(),
                            jsonSchemaTypeToClass(p.type()), schemaFacets(p)));
                }
                // The gates a model's turn passes: an MCP caller cannot be asked
                // for an approval, so a @RequiresApproval tool is refused; an
                // @Authorize tool runs for a caller whose request carries the
                // role or permission it requires, and is refused for any other.
                mcpRegistry.registerTool(tool.name(), tool.description(), params,
                        (McpRegistry.CallerAwareToolHandler) (args, caller) ->
                                org.atmosphere.ai.tool.ToolExecutionHelper.executeOutsideTurn(
                                        tool, args, caller.roles(), caller.permissions()));
            }

            var protocolHandler = new McpProtocolHandler(
                    coordinatorName,
                    coordinatorVersion,
                    mcpRegistry,
                    framework.getAtmosphereConfig(),
                    guardrails);
            // The MCP protocol is live on this framework — publish its bridge
            // so the admin plane reports reachable protocols (registre#22).
            org.atmosphere.ai.bridge.ProtocolBridgeRegistry.install(
                    framework.getAtmosphereConfig(),
                    new org.atmosphere.mcp.bridge.McpProtocolBridge(framework));

            var handler = new McpHandler(protocolHandler);
            framework.addAtmosphereHandler(mcpPath, handler, new ArrayList<>());
            protocols.add("mcp");
            logger.debug("MCP endpoint registered at {} with {} tools",
                    mcpPath, mcpRegistry.tools().size());

            // When OAuth resource-server authorization is configured, publish the
            // RFC 9728 Protected Resource Metadata at the public well-known path
            // so a challenged client can discover the authorization server.
            var authorization = protocolHandler.authorization();
            if (authorization.enabled()) {
                framework.addAtmosphereHandler(McpAuthorization.WELL_KNOWN_PATH,
                        new McpProtectedResourceHandler(authorization), new ArrayList<>());
                logger.debug("MCP protected-resource metadata published at {}",
                        McpAuthorization.WELL_KNOWN_PATH);
            }
        } catch (Exception e) {
            logger.warn("Failed to register MCP endpoint for coordinator '{}': {}",
                    coordinatorName, e.getMessage());
        }
    }

    private static Class<?> jsonSchemaTypeToClass(String type) {
        return switch (type) {
            case "integer" -> int.class;
            case "number" -> double.class;
            case "boolean" -> boolean.class;
            case "object" -> java.util.Map.class;
            case "array" -> java.util.List.class;
            default -> String.class;
        };
    }

    /**
     * Carry a tool parameter's structural JSON-Schema facets ({@code enum},
     * array {@code items}, nested object {@code properties}) into the MCP
     * registry entry, so a coordinator's tools reach MCP clients with the same
     * fidelity the model sees on the native runtime path.
     * {@code description} is dropped because {@code ParamEntry} carries it
     * separately.
     */
    private static java.util.Map<String, Object> schemaFacets(
            org.atmosphere.ai.tool.ToolParameter parameter) {
        var schema = new java.util.LinkedHashMap<>(
                org.atmosphere.ai.tool.ToolBridgeUtils.parameterSchemaMap(parameter));
        schema.remove("description");
        return schema;
    }
}
